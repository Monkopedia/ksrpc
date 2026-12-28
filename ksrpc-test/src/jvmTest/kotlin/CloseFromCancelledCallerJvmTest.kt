/*
 * Copyright (C) 2026 Jason Monk <monkopedia@gmail.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
@file:OptIn(KsrpcInternal::class)

package com.monkopedia.ksrpc

import com.monkopedia.ksrpc.annotation.KsrpcInternal
import com.monkopedia.ksrpc.channels.registerDefault
import com.monkopedia.ksrpc.packets.internal.Packet
import com.monkopedia.ksrpc.packets.internal.PacketChannelBase
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

/**
 * JVM-only: a sub-service closed by a cancelled caller is closed on the server (#332).
 *
 * Client and server run on one thread and are joined by queues, so the order of messages does
 * not depend on timing. A send always suspends, and does not finish while the connection is
 * stalled.
 */
class CloseFromCancelledCallerJvmTest {
    private val env = ksrpcEnvironment { errorListener = ErrorListener { } }

    @Test
    fun useCancelledDuringCall() = withConnection {
        repeat(SERVICES) {
            val caller = scope.launch { root.subservice("x").use { it.fail("x") } }
            awaitCondition { running == 1 }
            caller.cancel()
            withTimeout(TIMEOUT) { caller.join() }
            settle()
        }
        assertEquals(SERVICES, closed, "services closed on the server")
        assertEquals(0, running, "calls still running")
    }

    @Test
    fun useInsideWithTimeout() = withConnection {
        repeat(SERVICES) {
            val sub = root.subservice("x")
            withTimeoutOrNull(20) { sub.use { it.fail("x") } }
        }
        settle()
        assertEquals(SERVICES, closed, "services closed on the server")
        assertEquals(0, running, "calls still running")
    }

    @Test
    fun useCancelledBehindStalledSend() = withConnection {
        repeat(SERVICES) {
            val caller = scope.launch { root.subservice("x").use { it.fail("x") } }
            awaitCondition { running == 1 }
            val other = stallBehindOtherCall()
            caller.cancel()
            settle()

            client.open.value = true
            withTimeout(TIMEOUT) { listOf(caller, other).joinAll() }
            settle()
        }
        assertEquals(SERVICES, closed, "services closed on the server")
        assertEquals(0, running, "calls still running")
    }

    /** The caller does not wait for the stalled send, and the close stays behind the cancel. */
    @Test
    fun closeIsQueuedBehindStalledSend() = withConnection {
        val caller = scope.launch { root.subservice("x").use { it.fail("x") } }
        awaitCondition { running == 1 }
        val other = stallBehindOtherCall()
        caller.cancel()
        withTimeout(TIMEOUT) { caller.join() }
        val before = client.sent.size

        client.open.value = true
        withTimeout(TIMEOUT) { other.join() }
        settle()
        assertEquals(
            listOf("request", "cancel", "close"),
            client.sent.drop(before).map { it.kind }
        )
        assertEquals(1, closed, "services closed on the server")
    }

    /** The caller is active when it starts to close, and is cancelled while it waits to send. */
    @Test
    fun closeCancelledWhileWaitingToSend() = withConnection {
        val sub = root.subservice("x")
        val other = stallBehindOtherCall()
        val caller = scope.launch { sub.close() }
        settle()
        caller.cancel()
        withTimeout(TIMEOUT) { caller.join() }

        client.open.value = true
        withTimeout(TIMEOUT) { other.join() }
        settle()
        assertEquals(1, closed, "services closed on the server")
        assertEquals(1, client.sent.count { it.kind == "close" })
    }

    @Test
    fun queuedCloseIsDroppedWhenConnectionCloses() = withConnection {
        val caller = scope.launch { root.subservice("x").use { it.fail("x") } }
        awaitCondition { running == 1 }
        stallBehindOtherCall()
        caller.cancel()
        withTimeout(TIMEOUT) { caller.join() }
        withTimeout(TIMEOUT) { client.close() }

        client.open.value = true
        settle()
        assertEquals(0, client.sent.count { it.kind == "close" })
    }

    /** A cancel message does not interrupt a close that is running, but the connection does. */
    @Test
    fun runningCloseEndsWithConnection() = withConnection {
        blockClose = true
        val sub = root.subservice("x")
        val caller = scope.launch { sub.close() }
        awaitCondition { closing == 1 }
        caller.cancel()
        withTimeout(TIMEOUT) { caller.join() }
        settle()
        assertTrue(client.sent.last().cancel)
        assertEquals(1, closing, "the cancel message stopped the close")

        withTimeout(TIMEOUT) { server.close() }
        settle()
        assertEquals(0, closing, "the close is still running")
    }

    private val Packet<String>.kind: String
        get() = if (cancel) {
            "cancel"
        } else if (endpoint.isEmpty()) {
            "close"
        } else {
            "request"
        }

    private inner class LinkedPacketChannel(
        scope: CoroutineScope,
        private val incoming: Channel<Packet<String>>,
        private val outgoing: Channel<Packet<String>>
    ) : PacketChannelBase<String>(scope, env) {
        val open = MutableStateFlow(true)
        val sent = mutableListOf<Packet<String>>()

        /** True while a send waits for [open]. */
        var isStalled = false

        init {
            startReceiveLoop()
        }

        // Like a transport that cannot interrupt a send.
        override suspend fun sendLocked(packet: Packet<String>) = withContext(NonCancellable) {
            isStalled = !open.value
            open.first { it }
            isStalled = false
            yield()
            sent.add(packet)
            outgoing.trySend(packet)
            Unit
        }

        override suspend fun receiveLocked(): Packet<String> = incoming.receive()
    }

    private inner class Fixture(val scope: CoroutineScope) {
        private val toServer = Channel<Packet<String>>(Channel.UNLIMITED)
        private val toClient = Channel<Packet<String>>(Channel.UNLIMITED)
        val server = LinkedPacketChannel(scope, toServer, toClient)
        val client = LinkedPacketChannel(scope, toClient, toServer)
        lateinit var root: LeakTestRootInterface
        var blockClose = false
        var running = 0
        var closing = 0
        var closed = 0

        suspend fun connect() {
            server.registerDefault<LeakTestRootInterface, String>(object : LeakTestRootInterface {
                override suspend fun subservice(prefix: String): LeakTestSubInterface = Sub()
            })
            root = client.defaultChannel().toStub<LeakTestRootInterface, String>()
        }

        /** Stalls the client with the request of another call, which is returned. */
        suspend fun stallBehindOtherCall(): Job {
            client.open.value = false
            return scope.launch { root.subservice("other") }
                .also { awaitCondition { client.isStalled } }
        }

        // Everything runs on this thread, so some turns let the queued work finish.
        suspend fun settle() = repeat(SETTLE_TURNS) { yield() }

        private inner class Sub : LeakTestSubInterface {
            override suspend fun ping(value: String): String = value

            override suspend fun fail(value: String): String {
                running++
                try {
                    awaitCancellation()
                } finally {
                    running--
                }
            }

            override suspend fun close() {
                closing++
                try {
                    if (blockClose) awaitCancellation()
                    closed++
                } finally {
                    closing--
                }
            }
        }
    }

    private suspend fun awaitCondition(condition: () -> Boolean) = withTimeout(TIMEOUT) {
        while (!condition()) yield()
    }

    private fun withConnection(test: suspend Fixture.() -> Unit) = runBlockingUnit {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            val scope = CoroutineScope(dispatcher + SupervisorJob())
            try {
                withContext(dispatcher) {
                    Fixture(scope).apply { connect() }.test()
                }
            } finally {
                scope.cancel()
            }
        }
    }

    private companion object {
        const val SERVICES = 20
        const val SETTLE_TURNS = 1000
        const val TIMEOUT = 10_000L
    }
}
