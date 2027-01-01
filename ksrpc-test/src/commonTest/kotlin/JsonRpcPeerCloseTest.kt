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

import com.monkopedia.ksrpc.annotation.KsMethod
import com.monkopedia.ksrpc.annotation.KsService
import com.monkopedia.ksrpc.annotation.KsrpcInternal
import com.monkopedia.ksrpc.channels.SingleChannelConnection
import com.monkopedia.ksrpc.channels.registerDefault
import com.monkopedia.ksrpc.jsonrpc.internal.JsonRpcWriterBase
import com.monkopedia.ksrpc.jsonrpc.internal.jsonLine
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readUTF8Line
import io.ktor.utils.io.writeStringUtf8
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

@KsService
interface JsonRpcPeerCloseService : RpcService {
    /** Signals the test that it is running, then waits for it. */
    @KsMethod("gated")
    suspend fun gated(value: String): String
}

/** The JSON-RPC counterpart of [PeerCloseTest] (#277). */
class JsonRpcPeerCloseTest {

    @Test
    fun pendingCallEndsWhenPeerCloses() = withPeer {
        val stub = connection.defaultChannel().toStub<JsonRpcPeerCloseService, String>()
        val call = scope.launch { assertFails { stub.gated("x") } }
        withTimeout(TIMEOUT) { peerIn.awaitContent() }
        peerOut.flushAndClose()
        withTimeout(TIMEOUT) { call.join() }
        assertHealthyScope()
    }

    @Test
    fun callAfterPeerClosedFails() = withPeer {
        peerOut.flushAndClose()
        val stub = connection.defaultChannel().toStub<JsonRpcPeerCloseService, String>()
        withTimeout(TIMEOUT) { assertFails { stub.gated("x") } }
        assertHealthyScope()
    }

    /** A peer that only ends its own writing, like `printf request | server`. */
    @Test
    fun halfClosedPeerGetsItsResponse() = withPeer {
        peerOut.writeStringUtf8(REQUEST)
        peerOut.flushAndClose()
        withTimeout(TIMEOUT) { handlerStarted.await() }
        delay(50)
        handlerGate.complete(Unit)
        val response = withTimeout(TIMEOUT) { peerIn.readUTF8Line() }
        assertTrue("gated:x" in response.orEmpty(), "no answer in '$response'")
    }

    @Test
    fun responseToPeerThatStoppedReadingIsNotUncaught() = withPeer {
        peerOut.writeStringUtf8(REQUEST)
        peerOut.flush()
        withTimeout(TIMEOUT) { handlerStarted.await() }
        peerIn.cancel(null)
        handlerGate.complete(Unit)
        delay(100)
        peerOut.flushAndClose()
        delay(100)
        assertHealthyScope()
    }

    private class Fixture(
        val scope: CoroutineScope,
        private val uncaught: List<Throwable>,
        val peerOut: ByteWriteChannel,
        val peerIn: ByteReadChannel,
        val connection: SingleChannelConnection<String>
    ) {
        val handlerStarted = CompletableDeferred<Unit>()
        val handlerGate = CompletableDeferred<Unit>()

        suspend fun host() {
            connection.registerDefault<JsonRpcPeerCloseService, String>(
                object : JsonRpcPeerCloseService {
                    override suspend fun gated(value: String): String {
                        handlerStarted.complete(Unit)
                        handlerGate.await()
                        return "gated:$value"
                    }
                }
            )
        }

        fun assertHealthyScope() {
            assertEquals(emptyList(), uncaught.toList(), "uncaught exceptions")
            assertTrue(scope.isActive, "the connection's scope was cancelled")
        }
    }

    private fun withPeer(test: suspend Fixture.() -> Unit) = runBlockingUnit {
        val uncaught = mutableListOf<Throwable>()
        // A plain Job, as in an application's own scope: an uncaught exception cancels it.
        val scope = CoroutineScope(
            Dispatchers.Default + Job() + CoroutineExceptionHandler { _, t -> uncaught.add(t) }
        )
        val env = ksrpcEnvironment { errorListener = ErrorListener { } }
        val (output, peerIn) = createPipe()
        val (peerOut, input) = createPipe()
        val connection = JsonRpcWriterBase(
            scope,
            scope.coroutineContext,
            env,
            (input to output).jsonLine(env)
        )
        try {
            Fixture(scope, uncaught, peerOut, peerIn, connection).apply { host() }.test()
        } finally {
            scope.cancel()
            output.cancel(null)
            peerOut.cancel(null)
        }
    }

    private companion object {
        const val TIMEOUT = 5_000L
        const val REQUEST = """{"jsonrpc":"2.0","method":"gated","params":"x","id":1}""" + "\n"
    }
}
