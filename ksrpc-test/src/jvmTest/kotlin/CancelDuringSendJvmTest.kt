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
import com.monkopedia.ksrpc.channels.SingleChannelConnection
import com.monkopedia.ksrpc.jsonrpc.JsonRpcCancellationConvention
import com.monkopedia.ksrpc.jsonrpc.internal.JsonRpcTransformer
import com.monkopedia.ksrpc.jsonrpc.internal.JsonRpcWriterBase
import com.monkopedia.ksrpc.jsonrpc.internal.jsonHeader
import com.monkopedia.ksrpc.packets.internal.Packet
import com.monkopedia.ksrpc.packets.internal.PacketChannelBase
import com.monkopedia.ksrpc.sockets.asConnection
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement

private typealias Connect =
    (CoroutineScope, ByteReadChannel, ByteWriteChannel) -> SingleChannelConnection<String>

/**
 * JVM-only: a call whose request is never sent, because it was cancelled while waiting to send
 * or because the send failed, leaves no pending entry in the client's `MultiChannel` (#329).
 *
 * The pending entries and send locks are read by reflection because nothing outside the
 * channels exposes them.
 */
class CancelDuringSendJvmTest {
    private val env = ksrpcEnvironment { errorListener = ErrorListener { } }

    private val packetConnect: Connect = { scope, input, output ->
        (input to output).asConnection(scope, env)
    }
    private val jsonRpcConnect: Connect = { scope, input, output ->
        JsonRpcWriterBase(
            scope,
            scope.coroutineContext,
            env,
            (input to output).jsonHeader(env),
            JsonRpcCancellationConvention.Lsp
        )
    }

    @Test
    fun packetCallsCancelledWhileWaitingToSend() = cancelledWhileWaitingToSend(
        packetConnect,
        PACKET_CANCEL
    ) { field(it, "sendLock") as Mutex }

    @Test
    fun jsonRpcCallsCancelledWhileWaitingToSend() = cancelledWhileWaitingToSend(
        jsonRpcConnect,
        JSON_RPC_CANCEL
    ) { field(field(it, "comm"), "sendLock") as Mutex }

    @Test
    fun packetCallsCancelledAfterSend() = cancelledAfterSend(packetConnect, PACKET_CANCEL)

    @Test
    fun jsonRpcCallsCancelledAfterSend() = cancelledAfterSend(jsonRpcConnect, JSON_RPC_CANCEL)

    @Test
    fun packetCallsWhoseSendFails() = sendFails { scope ->
        object : PacketChannelBase<String>(scope, env) {
            init {
                startReceiveLoop()
            }

            override suspend fun sendLocked(packet: Packet<String>) = error(SEND_FAILURE)

            override suspend fun receiveLocked(): Packet<String> = awaitCancellation()
        }
    }

    @Test
    fun jsonRpcCallsWhoseSendFails() = sendFails { scope ->
        val transformer = object : JsonRpcTransformer() {
            override val isOpen: Boolean = true

            override suspend fun send(message: JsonElement) = error(SEND_FAILURE)

            override suspend fun receive(): JsonElement = awaitCancellation()

            override fun close(cause: Throwable?) = Unit
        }
        JsonRpcWriterBase(scope, scope.coroutineContext, env, transformer)
    }

    /**
     * A large call fills the unread pipe and holds the send lock, and the other calls are
     * cancelled while they wait for it. Nothing reads the pipe until they have all returned,
     * so they cannot be waiting for the lock themselves.
     */
    private fun cancelledWhileWaitingToSend(
        connect: Connect,
        cancelMarker: String,
        sendLock: (Any) -> Mutex
    ) = withScope { scope ->
        val (serverOut, clientIn) = createPipe()
        val (clientOut, serverIn) = createPipe()
        val client = connect(scope, clientIn, clientOut)
        val stub = client.defaultChannel().toStub<CancelTestService, String>()
        val large = scope.async { stub.finishesQuickly("x".repeat(LARGE)) }
        awaitCondition { sendLock(client).isLocked }
        val calls = List(CALLS) { scope.launch { stub.blockForever("x") } }
        awaitCondition { pending(client) == CALLS + 1 }

        cancelAll(calls)
        assertEquals(1, pending(client), "only the large call should still be pending")

        val service = BlockingService()
        val wire = StringBuffer()
        connect(scope, serverIn.recordTo(wire, scope), serverOut)
            .registerDefault(service.serialized(env))
        assertEquals("len:$LARGE", withTimeout(TIMEOUT) { large.await() })
        assertEquals("len:3", withTimeout(TIMEOUT) { stub.finishesQuickly("abc") })
        assertEquals(0, pending(client))
        // Frames are sent in order, so anything the cancelled calls sent is already recorded.
        assertFalse("blockForever" in wire, "a cancelled request was sent")
        assertFalse(cancelMarker in wire, "a cancel was sent for a request that was not")
    }

    /** Control: once the server runs the calls, cancelling them does send a cancel message. */
    private fun cancelledAfterSend(connect: Connect, cancelMarker: String) = withScope { scope ->
        val (serverOut, clientIn) = createPipe()
        val (clientOut, serverIn) = createPipe()
        val client = connect(scope, clientIn, clientOut)
        val service = BlockingService()
        val wire = StringBuffer()
        connect(scope, serverIn.recordTo(wire, scope), serverOut)
            .registerDefault(service.serialized(env))
        val stub = client.defaultChannel().toStub<CancelTestService, String>()
        val calls = List(CALLS) { scope.launch { stub.blockForever("x") } }
        awaitCondition { service.started.get() == CALLS }

        cancelAll(calls)
        awaitCondition { service.cancelled.get() == CALLS }
        assertEquals("len:3", withTimeout(TIMEOUT) { stub.finishesQuickly("abc") })
        assertEquals(0, pending(client))
        assertTrue("blockForever" in wire)
        assertTrue(cancelMarker in wire)
    }

    private fun sendFails(connect: (CoroutineScope) -> SingleChannelConnection<String>) =
        withScope { scope ->
            val client = connect(scope)
            val stub = client.defaultChannel().toStub<CancelTestService, String>()
            repeat(CALLS) {
                val failure = assertFailsWith<IllegalStateException> { stub.finishesQuickly("x") }
                assertEquals(SEND_FAILURE, failure.message)
            }
            assertEquals(0, pending(client))
        }

    private class BlockingService : CancelTestService {
        val started = AtomicInteger()
        val cancelled = AtomicInteger()

        override suspend fun blockForever(value: String): String {
            started.incrementAndGet()
            try {
                awaitCancellation()
            } finally {
                cancelled.incrementAndGet()
            }
        }

        override suspend fun finishesQuickly(value: String): String = "len:${value.length}"
    }

    private fun withScope(test: suspend (CoroutineScope) -> Unit) = runBlockingUnit {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            test(scope)
        } finally {
            scope.cancel()
        }
    }

    /** Copies everything read from this channel to [wire] before passing it on. */
    private fun ByteReadChannel.recordTo(
        wire: StringBuffer,
        scope: CoroutineScope
    ): ByteReadChannel {
        val source = this
        val (output, input) = createPipe()
        scope.launch {
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = source.readAvailable(buffer)
                if (count < 0) break
                wire.append(String(buffer, 0, count, Charsets.ISO_8859_1))
                output.writeFully(buffer, 0, count)
                output.flush()
            }
        }
        return input
    }

    private suspend fun cancelAll(calls: List<Job>) {
        calls.forEach { it.cancel() }
        withTimeout(TIMEOUT) { calls.joinAll() }
    }

    private suspend fun awaitCondition(condition: () -> Boolean) = withTimeout(TIMEOUT) {
        while (!condition()) delay(5)
    }

    private fun pending(connection: Any): Int =
        (field(field(connection, "multiChannel"), "pending") as Map<*, *>).size

    private fun field(target: Any, name: String): Any =
        generateSequence<Class<*>>(target.javaClass) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .first { it.name == name }
            .apply { isAccessible = true }
            .get(target)

    private companion object {
        const val CALLS = 100
        const val TIMEOUT = 10_000L

        // Several times what the pipe buffers before a writer has to wait for the reader.
        const val LARGE = 8 * 1024 * 1024
        const val SEND_FAILURE = "send failed on purpose"

        // The packet type of a cancel frame: the input (1) and cancel (8) bits.
        const val PACKET_CANCEL = "\"t\":9"
        const val JSON_RPC_CANCEL = "$/cancelRequest"
    }
}
