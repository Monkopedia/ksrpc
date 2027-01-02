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
@file:OptIn(KsrpcInternal::class, DelicateCoroutinesApi::class)

package com.monkopedia.ksrpc

import com.monkopedia.ksrpc.annotation.KsMethod
import com.monkopedia.ksrpc.annotation.KsService
import com.monkopedia.ksrpc.annotation.KsrpcInternal
import com.monkopedia.ksrpc.channels.Connection
import com.monkopedia.ksrpc.channels.registerDefault
import com.monkopedia.ksrpc.jni.JniConnection
import com.monkopedia.ksrpc.jni.JniSerialization
import com.monkopedia.ksrpc.jni.JniSerialized
import com.monkopedia.ksrpc.jni.KsrpcNativeHost
import com.monkopedia.ksrpc.jni.NativeUtils
import com.monkopedia.ksrpc.jsonrpc.asJsonRpcConnection
import com.monkopedia.ksrpc.ktor.websocket.asWebsocketConnection
import com.monkopedia.ksrpc.ktor.websocket.internal.WebsocketPacketChannel
import com.monkopedia.ksrpc.sockets.asConnection
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.ServerSocket
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

@KsService
interface PeerCloseJvmService : RpcService {
    /** Signals the test that it is running, waits for it, then returns a long answer. */
    @KsMethod("/gated")
    suspend fun gated(value: String): String
}

/** What each JVM transport does when the peer ends the connection (#277). */
class PeerCloseTransportsJvmTest {
    private val env = ksrpcEnvironment { errorListener = ErrorListener { } }
    private val started = CompletableDeferred<Unit>()
    private val gate = CompletableDeferred<Unit>()
    private val handlerEnd = CompletableDeferred<Throwable?>()
    private val closed = CompletableDeferred<Unit>()

    private val service = object : PeerCloseJvmService {
        override suspend fun gated(value: String): String {
            started.complete(Unit)
            try {
                gate.await()
            } catch (t: Throwable) {
                handlerEnd.complete(t)
                throw t
            }
            handlerEnd.complete(null)
            return "gated:" + value.repeat(ANSWER_LENGTH)
        }
    }

    /** Like `printf request | server`: the whole answer arrives, then the output ends. */
    @Test
    fun streamsAnswerHalfClosedPeer() = runBlockingUnit {
        val output = RecordingOutputStream()
        val input = packetFrame("gated", "x").byteInputStream()
        host((input to output).asConnection(env))
        withTimeout(TIMEOUT) { started.await() }
        delay(50)
        assertTrue(!closed.isCompleted, "closed before the request was answered")
        gate.complete(Unit)
        withTimeout(TIMEOUT) { closed.await() }
        assertTrue(output.closed, "the output is still open")
        assertTrue(ANSWER in output.toString(), "the answer was cut short")
    }

    /**
     * Closing the input stream of a [Socket] closes the socket, and that happens at the end of
     * the input, so this peer can't be answered. The connection still ends once the handler has.
     */
    @Test
    fun socketClosesAfterRequestOfHalfClosedPeer() = withSockets { peer ->
        peer.getOutputStream().write(packetFrame("gated", "x").encodeToByteArray())
        peer.shutdownOutput()
        withTimeout(TIMEOUT) { started.await() }
        delay(50)
        assertTrue(!closed.isCompleted, "closed before the request was finished")
        gate.complete(Unit)
        withTimeout(TIMEOUT) { closed.await() }
    }

    @Test
    fun socketObserversRunWhenPeerCloses() = withSockets { peer ->
        peer.close()
        withTimeout(TIMEOUT) { closed.await() }
    }

    /** close() is not held up by a peer that has ended its writing and does not read. */
    @Test
    fun closeReturnsWhileAnswerIsStalled() = runBlockingUnit {
        val stalled = CompletableDeferred<Unit>()
        val unread = PipedInputStream(16)
        val pipe = PipedOutputStream(unread)
        val output = object : OutputStream() {
            override fun write(b: Int) = error("unused")

            override fun write(b: ByteArray, off: Int, len: Int) {
                stalled.complete(Unit)
                pipe.write(b, off, len)
            }
        }
        gate.complete(Unit)
        val connection = (packetFrame("gated", "x").byteInputStream() to output).asConnection(env)
        host(connection)
        withTimeout(TIMEOUT) { stalled.await() }
        delay(50)
        assertTrue(!closed.isCompleted, "closed before the answer was written")
        withTimeout(TIMEOUT) {
            GlobalScope.launch(Dispatchers.Default) { connection.close() }.join()
        }
        withTimeout(TIMEOUT) { closed.await() }
        unread.close()
    }

    /** A process can still be finishing its work after it has closed its output. */
    @Test
    fun processThatEndsItsOutputIsLeftToExit() = runBlockingUnit {
        val marker = File.createTempFile("ksrpc", "marker").also { it.delete() }
        val connection = ProcessBuilder("sh", "-c", "exec 1>&-; sleep 1; touch '$marker'")
            .asConnection(env)
        connection.onClose { closed.complete(Unit) }
        withTimeout(TIMEOUT) { closed.await() }
        withTimeout(TIMEOUT) { while (!marker.exists()) delay(20) }
        marker.delete()
    }

    @Test
    fun closeDestroysProcessThatEndedItsOutput() = runBlockingUnit {
        val before = ProcessHandle.current().children().toList()
        val connection = ProcessBuilder("sh", "-c", "exec 1>&-; exec sleep 60").asConnection(env)
        val process = ProcessHandle.current().children().toList().single { it !in before }
        connection.onClose { closed.complete(Unit) }
        withTimeout(TIMEOUT) { closed.await() }
        assertTrue(process.isAlive, "the process was destroyed when it ended its output")
        connection.close()
        withTimeout(TIMEOUT) { while (process.isAlive) delay(20) }
    }

    @Test
    fun jsonRpcStreamsAnswerHalfClosedPeer() = runBlockingUnit {
        val content = """{"jsonrpc":"2.0","method":"gated","params":"x","id":1}"""
        val input = "Content-Length: ${content.length}\r\n\r\n$content".byteInputStream()
        val output = RecordingOutputStream()
        gate.complete(Unit)
        (input to output).asJsonRpcConnection(env)
            .registerDefault<PeerCloseJvmService, String>(service)
        withTimeout(TIMEOUT) {
            while (ANSWER !in output.toString()) delay(10)
        }
    }

    @Test
    fun websocketObserversRunWhenClientCloses() = withWebsocket { client, _ ->
        client.close()
        withTimeout(TIMEOUT) { closed.await() }
    }

    @Test
    fun websocketObserversRunWhenServerCloses() = withWebsocket { client, server ->
        val clientClosed = CompletableDeferred<Unit>()
        client.onClose { clientClosed.complete(Unit) }
        server.close()
        withTimeout(TIMEOUT) { clientClosed.await() }
    }

    /** A websocket peer cannot be answered after it closes, but its request is still finished. */
    @Test
    fun websocketRequestIsFinishedAfterClientCloses() = withWebsocket { client, _ ->
        val stub = client.defaultChannel().toStub<PeerCloseJvmService, String>()
        val call = GlobalScope.launch { assertFails { stub.gated("x") } }
        withTimeout(TIMEOUT) { started.await() }
        client.close()
        withTimeout(TIMEOUT) { call.join() }
        delay(200)
        gate.complete(Unit)
        assertEquals(null, withTimeout(TIMEOUT) { handlerEnd.await() })
        withTimeout(TIMEOUT) { closed.await() }
    }

    /** Both ends of a JNI connection close together, whichever is closed. */
    @Test
    fun jniScopeCancelRunsObservers() = runBlockingUnit {
        NativeUtils.loadLibraryFromJar("/libs/libksrpc_test.so")
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val connection = scope.async {
            KsrpcNativeHost.connect(scope, TestNativeHost::initialize)
        }.await()
        connection.onClose { closed.complete(Unit) }
        val stub = connection.defaultChannel().toStub<JniTestInterface, JniSerialized>()
        assertEquals("pong", stub.ping("ping"))
        scope.cancel()
        withTimeout(TIMEOUT) { closed.await() }
        withTimeout(TIMEOUT) { scope.coroutineContext[Job]!!.join() }
    }

    @Test
    fun jniCloseFromNativeSideClosesBoth() = withJni { connection, _ ->
        val stub = connection.defaultChannel().toStub<JniTestInterface, JniSerialized>()
        // The connection can close before the answer is sent.
        runCatching { stub.ping("close") }
        withTimeout(TIMEOUT) { closed.await() }
        withTimeout(TIMEOUT) { connection.close() }
    }

    @Test
    fun jniCloseFromJvmObserverReturns() = withJni { connection, _ ->
        val returned = CompletableDeferred<Unit>()
        connection.onClose {
            connection.close()
            returned.complete(Unit)
        }
        withTimeout(TIMEOUT) { connection.close() }
        withTimeout(TIMEOUT) { returned.await() }
    }

    /** The native side has to answer the close although its scope has ended as well. */
    @Test
    fun jniCloseAfterScopeCancelReturns() = withJni { connection, scope ->
        scope.cancel()
        withTimeout(TIMEOUT) { scope.coroutineContext[Job]!!.join() }
        withTimeout(TIMEOUT) { GlobalScope.launch { connection.close() }.join() }
        withTimeout(TIMEOUT) { closed.await() }
    }

    /** Before the native side is attached there is nothing that could answer the close. */
    @Test
    fun jniCloseBeforeAttachReturns() = runBlockingUnit {
        NativeUtils.loadLibraryFromJar("/libs/libksrpc_test.so")
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val connection = JniConnection(scope, ksrpcEnvironment(JniSerialization()) {})
        withTimeout(TIMEOUT) { GlobalScope.launch { connection.close() }.join() }
        scope.cancel()
    }

    private fun withJni(test: suspend (JniConnection, CoroutineScope) -> Unit) = runBlockingUnit {
        NativeUtils.loadLibraryFromJar("/libs/libksrpc_test.so")
        val scope = CoroutineScope(Dispatchers.Default + Job())
        try {
            val connection = scope.async {
                KsrpcNativeHost.connect(scope, TestNativeHost::initialize)
            }.await()
            connection.onClose { closed.complete(Unit) }
            test(connection, scope)
        } finally {
            scope.cancel()
        }
    }

    private suspend fun host(connection: Connection<String>) {
        connection.onClose { closed.complete(Unit) }
        connection.registerDefault<PeerCloseJvmService, String>(service)
    }

    private fun withSockets(test: suspend (Socket) -> Unit) = runBlockingUnit {
        ServerSocket(0).use { listener ->
            Socket("localhost", listener.localPort).use { peer ->
                listener.accept().use { socket ->
                    host((socket.getInputStream() to socket.getOutputStream()).asConnection(env))
                    test(peer)
                }
            }
        }
    }

    private fun withWebsocket(
        test: suspend (client: Connection<String>, server: Connection<String>) -> Unit
    ) = runBlockingUnit {
        val server = CompletableDeferred<Connection<String>>()
        httpTest(
            serve = {
                webSocket("/rpc") {
                    coroutineScope {
                        val connection = WebsocketPacketChannel(this, this@webSocket, env)
                        host(connection)
                        server.complete(connection)
                    }
                }
            },
            test = { port ->
                HttpClient { install(WebSockets) }.use { http ->
                    test(
                        http.asWebsocketConnection("http://localhost:$port/rpc", env),
                        server.await()
                    )
                }
            },
            isWebsocket = true
        )
    }

    private class RecordingOutputStream : ByteArrayOutputStream() {
        @Volatile
        var closed = false

        override fun close() {
            closed = true
        }
    }

    private companion object {
        const val TIMEOUT = 5_000L
        const val ANSWER_LENGTH = 300_000
        val ANSWER = "gated:" + "x".repeat(ANSWER_LENGTH)
    }
}
