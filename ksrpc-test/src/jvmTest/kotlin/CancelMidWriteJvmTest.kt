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
@file:OptIn(KsrpcInternal::class, InternalAPI::class)

package com.monkopedia.ksrpc

import com.monkopedia.ksrpc.annotation.KsrpcInternal
import com.monkopedia.ksrpc.channels.SingleChannelConnection
import com.monkopedia.ksrpc.jsonrpc.JsonRpcCancellationConvention
import com.monkopedia.ksrpc.jsonrpc.internal.JsonRpcTransformer
import com.monkopedia.ksrpc.jsonrpc.internal.JsonRpcWriterBase
import com.monkopedia.ksrpc.jsonrpc.internal.jsonHeader
import com.monkopedia.ksrpc.jsonrpc.internal.jsonLine
import com.monkopedia.ksrpc.packets.internal.Packet
import com.monkopedia.ksrpc.packets.internal.PacketChannelBase
import com.monkopedia.ksrpc.sockets.asConnection
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.ClosedByteChannelException
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.close
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

/**
 * JVM-only: cancelling a coroutine whose message is partway written leaves the connection
 * usable, and the cancelled caller does not wait for the peer to read (#332).
 *
 * Writes are stalled by not reading the pipe. Pending entries and handler jobs are read by
 * reflection because nothing outside the channels exposes them.
 */
class CancelMidWriteJvmTest {
    private val env = ksrpcEnvironment { errorListener = ErrorListener { } }

    private class Transport(
        val cancelMarker: String,
        val connect: (CoroutineScope, ByteReadChannel, ByteWriteChannel) ->
        SingleChannelConnection<String>
    )

    // The packet type of a cancel frame: the input (1) and cancel (8) bits.
    private val packet = Transport("\"t\":9") { scope, input, output ->
        (input to output).asConnection(scope, env)
    }
    private val header = jsonRpc { it.jsonHeader(env) }
    private val line = jsonRpc { it.jsonLine(env) }

    private fun jsonRpc(
        transformer: (Pair<ByteReadChannel, ByteWriteChannel>) -> JsonRpcTransformer
    ) = Transport("$/cancelRequest") { scope, input, output ->
        JsonRpcWriterBase(
            scope,
            scope.coroutineContext,
            env,
            transformer(input to output),
            JsonRpcCancellationConvention.Lsp
        )
    }

    @Test
    fun packetCallsCancelledMidWrite() = callsCancelledMidWrite(packet)

    @Test
    fun jsonRpcHeaderCallsCancelledMidWrite() = callsCancelledMidWrite(header)

    @Test
    fun jsonRpcLineCallsCancelledMidWrite() = callsCancelledMidWrite(line)

    @Test
    fun packetResponsesCancelledMidWrite() = responsesCancelledMidWrite(packet)

    @Test
    fun jsonRpcHeaderResponsesCancelledMidWrite() = responsesCancelledMidWrite(header)

    @Test
    fun jsonRpcLineResponsesCancelledMidWrite() = responsesCancelledMidWrite(line)

    @Test
    fun jsonRpcHeaderNotificationCancelledMidWrite() =
        notificationCancelledMidWrite(header) { it.jsonHeader(env) }

    @Test
    fun jsonRpcLineNotificationCancelledMidWrite() =
        notificationCancelledMidWrite(line) { it.jsonLine(env) }

    @Test
    fun packetRunningCallsCancelledWhileSendStalled() = runningCallsCancelled(packet)

    @Test
    fun jsonRpcHeaderRunningCallsCancelledWhileSendStalled() = runningCallsCancelled(header)

    @Test
    fun jsonRpcLineRunningCallsCancelledWhileSendStalled() = runningCallsCancelled(line)

    @Test
    fun packetCloseWhileSendStalled() = closeWhileSendStalled(packet)

    @Test
    fun jsonRpcHeaderCloseWhileSendStalled() = closeWhileSendStalled(header)

    @Test
    fun jsonRpcLineCloseWhileSendStalled() = closeWhileSendStalled(line)

    @Test
    fun packetScopeCompletesWhileSendStalled() = scopeCompletesWhileSendStalled(packet)

    @Test
    fun jsonRpcHeaderScopeCompletesWhileSendStalled() = scopeCompletesWhileSendStalled(header)

    @Test
    fun jsonRpcLineScopeCompletesWhileSendStalled() = scopeCompletesWhileSendStalled(line)

    @Test
    fun jsonRpcHeaderWaitingWriteOutlivesTheScope() =
        waitingWriteOutlivesTheScope(header) { it.jsonHeader(env) }

    @Test
    fun jsonRpcLineWaitingWriteOutlivesTheScope() =
        waitingWriteOutlivesTheScope(line) { it.jsonLine(env) }

    @Test
    fun jsonRpcHeaderWaitingCallerFailsOnScopeCancel() = withScope {
        assertIs<ClosedByteChannelException>(failureOnScopeCancel(header, it))
    }

    @Test
    fun jsonRpcLineWaitingCallerFailsOnScopeCancel() = withScope {
        assertIs<ClosedByteChannelException>(failureOnScopeCancel(line, it))
    }

    @Test
    fun packetMessagesSentWhileCancelled() = messagesSentWhileCancelled(packet) { client, name ->
        @Suppress("UNCHECKED_CAST")
        (client as PacketChannelBase<String>).send(
            Packet(input = true, id = "", messageId = name, endpoint = name, data = "{}")
        )
    }

    @Test
    fun jsonRpcHeaderMessagesSentWhileCancelled() = messagesSentWhileCancelled(header, ::notify)

    @Test
    fun jsonRpcLineMessagesSentWhileCancelled() = messagesSentWhileCancelled(line, ::notify)

    @Test
    fun packetWaitingCallerGetsTransportFailureOnClose() = waitingCallerOnClose(packet)

    @Test
    fun jsonRpcHeaderWaitingCallerGetsTransportFailureOnClose() = waitingCallerOnClose(header)

    @Test
    fun jsonRpcLineWaitingCallerGetsTransportFailureOnClose() = waitingCallerOnClose(line)

    /**
     * A large call is cancelled in its own write, and then a second call is cancelled too.
     * Nothing reads the pipe until both have returned.
     */
    private fun callsCancelledMidWrite(transport: Transport) = withScope { scope ->
        val (serverOut, clientIn) = createPipe()
        val (clientOut, serverIn) = createPipe()
        val client = transport.connect(scope, clientIn, clientOut)
        val stub = client.defaultChannel().toStub<CancelTestService, String>()

        val large = scope.launch { stub.blockForever(LARGE) }
        awaitCondition { clientOut.isFull }
        cancelAll(listOf(large))
        val second = scope.launch { stub.blockForever("y") }
        awaitCondition { pending(client) == 1 }
        cancelAll(listOf(second))
        assertEquals(0, pending(client))

        val service = Service()
        val wire = StringBuffer()
        val server = transport.connect(scope, serverIn.passThrough(scope, wire), serverOut)
        server.registerDefault(service.serialized(env))
        assertEquals("len:3", withTimeout(TIMEOUT) { stub.finishesQuickly("abc") })
        // The large request had started, so it is delivered, and followed by its cancel message.
        // The second one had not. The cancel message may stop the handler before it runs.
        assertEquals(1, wire.count("blockForever"))
        assertEquals(1, wire.count(transport.cancelMarker))
        awaitCondition { handlers(server).isEmpty() }
        assertEquals(service.started.get(), service.stopped.get())
        assertEquals(0, pending(client))
    }

    /** The server's handlers are cancelled while their responses are being written. */
    private fun responsesCancelledMidWrite(transport: Transport) = withScope { scope ->
        val (serverOut, clientIn) = createPipe()
        val (clientOut, serverIn) = createPipe()
        val open = MutableStateFlow(false)
        val client = transport.connect(scope, clientIn.passThrough(scope, open = open), clientOut)
        val service = Service()
        val server = transport.connect(scope, serverIn, serverOut)
        server.registerDefault(service.serialized(env))
        val stub = client.defaultChannel().toStub<CancelTestService, String>()

        val large = scope.launch { stub.finishesQuickly(RETURN_LARGE) }
        awaitCondition { serverOut.isFull }
        val largeHandler = handlers(server).single()
        cancelAll(listOf(large))
        withTimeout(TIMEOUT) { largeHandler.join() }
        val second = scope.launch { stub.finishesQuickly("y") }
        awaitCondition { service.returned.get() == 2 }
        val secondHandler = handlers(server).single()
        cancelAll(listOf(second))
        withTimeout(TIMEOUT) { secondHandler.join() }

        open.value = true
        assertEquals("len:3", withTimeout(TIMEOUT) { stub.finishesQuickly("abc") })
    }

    /** Notifications sent one after another arrive whole and in order after a cancelled one. */
    private fun notificationCancelledMidWrite(
        transport: Transport,
        reader: (Pair<ByteReadChannel, ByteWriteChannel>) -> JsonRpcTransformer
    ) = withScope { scope ->
        val (serverOut, clientIn) = createPipe()
        val (clientOut, serverIn) = createPipe()
        val client = transport.connect(scope, clientIn, clientOut) as JsonRpcWriterBase
        val large = scope.launch { client.execute("n0", JsonPrimitive(LARGE), true, null) }
        awaitCondition { clientOut.isFull }
        cancelAll(listOf(large))
        scope.launch { repeat(5) { client.execute("n${it + 1}", JsonPrimitive(it), true, null) } }

        val received = reader(serverIn to serverOut)
        val methods = withTimeout(TIMEOUT) {
            List(6) { (received.receive() as JsonObject).getValue("method").jsonPrimitive.content }
        }
        assertEquals(List(6) { "n$it" }, methods)
    }

    /** A cancelled coroutine sends two small messages from its `finally` block. */
    private fun messagesSentWhileCancelled(
        transport: Transport,
        send: suspend (SingleChannelConnection<String>, String) -> Unit
    ) = withScope { scope ->
        val (_, clientIn) = createPipe()
        val (clientOut, serverIn) = createPipe()
        val client = transport.connect(scope, clientIn, clientOut)
        var finished = false
        val caller = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                send(client, "shutdown")
                send(client, "exit")
                finished = true
            }
        }
        cancelAll(listOf(caller))

        val wire = StringBuffer()
        serverIn.passThrough(scope, wire)
        awaitCondition { wire.count("shutdown") > 0 }
        assertTrue(finished, "the rest of the finally block was skipped")
        awaitCondition { wire.count("exit") > 0 }
    }

    private suspend fun notify(client: SingleChannelConnection<String>, method: String) {
        (client as JsonRpcWriterBase).execute(method, JsonPrimitive(1), true, null)
    }

    /**
     * Calls that the server is running are cancelled while another call's send is stalled. They
     * return at once, and their cancel messages are sent when the peer reads again.
     */
    private fun runningCallsCancelled(transport: Transport) = withScope { scope ->
        val (serverOut, clientIn) = createPipe()
        val (clientOut, serverIn) = createPipe()
        val client = transport.connect(scope, clientIn, clientOut)
        val service = Service()
        val wire = StringBuffer()
        val open = MutableStateFlow(true)
        transport.connect(scope, serverIn.passThrough(scope, wire, open), serverOut)
            .registerDefault(service.serialized(env))
        val stub = client.defaultChannel().toStub<CancelTestService, String>()
        val running = List(CALLS) { scope.launch { stub.blockForever("x") } }
        awaitCondition { service.started.get() == CALLS }

        open.value = false
        // Two calls, because a read that was already waiting can still take the first one.
        val large = List(2) { scope.async { stub.finishesQuickly(LARGE) } }
        awaitCondition { pending(client) == CALLS + 2 && clientOut.isFull }
        cancelAll(running)
        assertEquals(2, pending(client), "only the large calls should still be pending")
        assertEquals(0, service.stopped.get())

        open.value = true
        assertEquals(List(2) { "len:${LARGE.length}" }, withTimeout(TIMEOUT) { large.awaitAll() })
        awaitCondition { service.stopped.get() == CALLS }
        assertEquals(CALLS, wire.count(transport.cancelMarker))
    }

    /** Closing returns behind a stalled write, and ends the write and the queued messages. */
    private fun closeWhileSendStalled(transport: Transport) = withScope { scope ->
        val (serverOut, clientIn) = createPipe()
        val (clientOut, serverIn) = createPipe()
        val client = transport.connect(scope, clientIn, clientOut)
        val service = Service()
        val open = MutableStateFlow(true)
        transport.connect(scope, serverIn.passThrough(scope, open = open), serverOut)
            .registerDefault(service.serialized(env))
        val stub = client.defaultChannel().toStub<CancelTestService, String>()
        val running = List(CALLS) { scope.launch { stub.blockForever("x") } }
        awaitCondition { service.started.get() == CALLS }
        open.value = false
        // Two calls, because a read that was already waiting can still take the first one.
        val large = List(2) { scope.launch { stub.finishesQuickly(LARGE) } }
        awaitCondition { pending(client) == CALLS + 2 && clientOut.isFull }
        cancelAll(running + large)

        withTimeout(TIMEOUT) { (client as SuspendCloseable).close() }
        val sendLock = field(field(client, "writer"), "sendLock") as Mutex
        awaitCondition { !sendLock.isLocked }
    }

    /**
     * The peer ends its output without reading, and the connection is never closed. A cancelled
     * write that is still stalled does not keep the connection's scope from completing.
     */
    private fun scopeCompletesWhileSendStalled(transport: Transport) = withScope { scope ->
        withTimeout(TIMEOUT) {
            coroutineScope {
                val (serverOut, clientIn) = createPipe()
                val (clientOut, _) = createPipe()
                val client = transport.connect(this, clientIn, clientOut)
                val stub = client.defaultChannel().toStub<CancelTestService, String>()
                val large = scope.launch { stub.blockForever(LARGE) }
                awaitCondition { clientOut.isFull }
                cancelAll(listOf(large))
                serverOut.close(null)
            }
        }
    }

    /**
     * The peer ends its output but still reads, so the connection's scope completes. A caller
     * outside it that is still waiting for its write is not affected.
     */
    private fun waitingWriteOutlivesTheScope(
        transport: Transport,
        reader: (Pair<ByteReadChannel, ByteWriteChannel>) -> JsonRpcTransformer
    ) = withScope { scope ->
        val clientJob = Job()
        val (serverOut, clientIn) = createPipe()
        val (clientOut, serverIn) = createPipe()
        val client = transport.connect(
            CoroutineScope(Dispatchers.Default + clientJob),
            clientIn,
            clientOut
        ) as JsonRpcWriterBase
        val sending = scope.async {
            client.execute("n0", JsonPrimitive(LARGE), true, null)
            client.execute("n1", JsonPrimitive(1), true, null)
        }
        awaitCondition { clientOut.isFull }
        serverOut.close(null)
        clientJob.complete()
        withTimeout(TIMEOUT) { clientJob.join() }

        val received = reader(serverIn to serverOut)
        val methods = withTimeout(TIMEOUT) {
            List(2) { (received.receive() as JsonObject).getValue("method").jsonPrimitive.content }
        }
        assertEquals(listOf("n0", "n1"), methods)
        withTimeout(TIMEOUT) { sending.await() }
    }

    /** The connection's scope is cancelled while a caller outside it waits for its write. */
    private suspend fun failureOnScopeCancel(transport: Transport, scope: CoroutineScope): Any? {
        val clientScope = CoroutineScope(Dispatchers.Default + Job())
        val (_, clientIn) = createPipe()
        val (clientOut, _) = createPipe()
        val stub = transport.connect(clientScope, clientIn, clientOut).defaultChannel()
            .toStub<CancelTestService, String>()
        val large = scope.async {
            runCatching { stub.finishesQuickly(LARGE) }.exceptionOrNull()
        }
        awaitCondition { clientOut.isFull }
        clientScope.cancel()
        return withTimeout(TIMEOUT) { large.await() }
    }

    /** Control: a caller still waiting for its write sees the exception of the closed pipe. */
    private fun waitingCallerOnClose(transport: Transport) = withScope { scope ->
        val (_, clientIn) = createPipe()
        val (clientOut, _) = createPipe()
        val client = transport.connect(scope, clientIn, clientOut)
        val stub = client.defaultChannel().toStub<CancelTestService, String>()
        val large = scope.async {
            runCatching { stub.finishesQuickly(LARGE) }.exceptionOrNull()
        }
        awaitCondition { clientOut.isFull }

        withTimeout(TIMEOUT) { (client as SuspendCloseable).close() }
        assertIs<ClosedByteChannelException>(withTimeout(TIMEOUT) { large.await() })
    }

    private class Service : CancelTestService {
        val started = AtomicInteger()
        val stopped = AtomicInteger()
        val returned = AtomicInteger()

        override suspend fun blockForever(value: String): String {
            started.incrementAndGet()
            try {
                awaitCancellation()
            } finally {
                stopped.incrementAndGet()
            }
        }

        override suspend fun finishesQuickly(value: String): String {
            returned.incrementAndGet()
            return if (value == RETURN_LARGE) LARGE else "len:${value.length}"
        }
    }

    private fun withScope(test: suspend (CoroutineScope) -> Unit) = runBlockingUnit {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            test(scope)
        } finally {
            scope.cancel()
        }
    }

    /** Copies this channel while [open], adding everything read to [wire]. */
    private fun ByteReadChannel.passThrough(
        scope: CoroutineScope,
        wire: StringBuffer = StringBuffer(),
        open: MutableStateFlow<Boolean> = MutableStateFlow(true)
    ): ByteReadChannel {
        val source = this
        val (output, input) = createPipe()
        scope.launch {
            val buffer = ByteArray(64 * 1024)
            while (true) {
                open.first { it }
                val count = source.readAvailable(buffer)
                if (count < 0) break
                wire.append(String(buffer, 0, count, Charsets.ISO_8859_1))
                output.writeFully(buffer, 0, count)
                output.flush()
            }
        }
        return input
    }

    /** True once a writer has to wait for the reader. */
    private val ByteWriteChannel.isFull: Boolean
        get() = !(this as ByteChannel).hasFreeSpace

    private fun StringBuffer.count(marker: String) = split(marker).size - 1

    private suspend fun cancelAll(calls: List<Job>) {
        calls.forEach { it.cancel() }
        withTimeout(TIMEOUT) { calls.joinAll() }
    }

    private suspend fun awaitCondition(condition: () -> Boolean) = withTimeout(TIMEOUT) {
        while (!condition()) delay(5)
    }

    private fun pending(connection: Any): Int =
        (field(field(connection, "multiChannel"), "pending") as Map<*, *>).size

    private fun handlers(connection: Any): List<Job> =
        (field(connection, "handlers") as Map<*, *>).values.map { it as Job }

    private fun field(target: Any, name: String): Any =
        generateSequence<Class<*>>(target.javaClass) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .first { it.name == name }
            .apply { isAccessible = true }
            .get(target)

    private companion object {
        const val CALLS = 10
        const val TIMEOUT = 10_000L

        // Several times what the pipe buffers before a writer has to wait for the reader.
        val LARGE = "x".repeat(8 * 1024 * 1024)
        const val RETURN_LARGE = "return a large response"
    }
}
