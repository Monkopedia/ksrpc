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
import com.monkopedia.ksrpc.jsonrpc.JsonRpcCancellationConvention
import com.monkopedia.ksrpc.jsonrpc.internal.JsonRpcRequest
import com.monkopedia.ksrpc.jsonrpc.internal.JsonRpcTransformer
import com.monkopedia.ksrpc.jsonrpc.internal.JsonRpcWriterBase
import com.monkopedia.ksrpc.packets.internal.Packet
import com.monkopedia.ksrpc.packets.internal.PacketChannelBase
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.builtins.ByteArraySerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement

/**
 * JVM-only: a cancel message that directly follows its request stops the handler, although the
 * handler has not started yet (#332, #336).
 *
 * Everything runs on one thread. The messages are queued without suspending, so the receive loop
 * reads all of them before any handler can start.
 */
class CancelBeforeHandlerStartJvmTest {
    private val env = ksrpcEnvironment { errorListener = ErrorListener { } }

    @Test
    fun packetCancelDirectlyBehindRequest() = onOneThread { scope ->
        val service = Service()
        val server = QueuedPacketChannel(scope).apply { registerDefault(service.serialized(env)) }
        repeat(CALLS) {
            server.incoming.trySend(request("$it", BLOCK, encode("x")))
            server.incoming.trySend(cancel("$it"))
        }
        server.incoming.trySend(request("last", QUICK, encode("x")))

        withTimeout(TIMEOUT) { service.quickCall.await() }
        assertEquals(0, service.running, "handlers still running after their cancel message")
        awaitEmpty(server, "handlers")
    }

    @Test
    fun jsonRpcCancelDirectlyBehindRequest() = onOneThread { scope ->
        val service = Service()
        val comm = QueuedTransformer()
        val server = jsonRpc(scope, comm)
        server.registerDefault(service.serialized(env))
        repeat(CALLS) {
            comm.incoming.trySend(jsonRequest(BLOCK, JsonPrimitive("x"), JsonPrimitive(it)))
            comm.incoming.trySend(
                jsonRequest("$/cancelRequest", buildJsonObject { put("id", JsonPrimitive(it)) })
            )
        }
        comm.incoming.trySend(jsonRequest(QUICK, JsonPrimitive("x"), JsonPrimitive(CALLS)))

        withTimeout(TIMEOUT) { service.quickCall.await() }
        assertEquals(0, service.running, "handlers still running after their cancel message")
        awaitEmpty(server, "handlers")
    }

    /** The input is still open after the close, so the request is read but must not run. */
    @Test
    fun jsonRpcRequestReadAfterClose() = onOneThread { scope ->
        val service = Service()
        val comm = QueuedTransformer()
        val server = jsonRpc(scope, comm)
        server.registerDefault(service.serialized(env))
        server.close()
        comm.incoming.trySend(jsonRequest(BLOCK, JsonPrimitive("x"), JsonPrimitive(1)))
        // A notification is still handled, which shows that the request has been read.
        comm.incoming.trySend(jsonRequest(QUICK, JsonPrimitive("x")))

        withTimeout(TIMEOUT) { service.quickCall.await() }
        assertEquals(0, service.running, "a handler was started after the close")
        awaitEmpty(server, "handlers")
    }

    /** The data of a binary call is released although its handler never ran to claim it. */
    @Test
    fun packetBinaryDataOfCancelledCallIsReleased() = onOneThread { scope ->
        val service = Service()
        val server = QueuedPacketChannel(scope).apply { registerDefault(service.serialized(env)) }
        repeat(CALLS) {
            server.incoming.trySend(request("$it", BLOCK, encode("binary$it"), startBinary = true))
            server.incoming.trySend(cancel("$it"))
            server.incoming.trySend(data("binary$it", 0, ByteArray(16)))
            server.incoming.trySend(data("binary$it", 1, ByteArray(0)))
        }
        server.incoming.trySend(request("last", QUICK, encode("x")))

        withTimeout(TIMEOUT) { service.quickCall.await() }
        awaitEmpty(server, "binaryChannels")
    }

    /** The caller of a service close is often cancelled, but the service must be closed. */
    @Test
    fun packetServiceCloseRunsDespiteCancel() = onOneThread { scope ->
        val service = Service()
        val server = QueuedPacketChannel(scope).apply { registerDefault(service.serialized(env)) }
        repeat(CALLS) {
            val id = server.registerHost(service.serialized(env)).id
            server.incoming.trySend(request("$it", "", "{}", id = id))
            server.incoming.trySend(cancel("$it", id = id))
        }
        server.incoming.trySend(request("last", QUICK, encode("x")))

        withTimeout(TIMEOUT) { service.quickCall.await() }
        awaitEmpty(server, "handlers")
        assertEquals(CALLS, service.closed, "services closed")
    }

    private inner class QueuedPacketChannel(scope: CoroutineScope) :
        PacketChannelBase<String>(scope, env) {
        val incoming = Channel<Packet<String>>(Channel.UNLIMITED)

        init {
            startReceiveLoop()
        }

        override suspend fun sendLocked(packet: Packet<String>) = Unit

        override suspend fun receiveLocked(): Packet<String> = incoming.receive()
    }

    private class QueuedTransformer : JsonRpcTransformer() {
        val incoming = Channel<JsonElement>(Channel.UNLIMITED)

        override val isOpen: Boolean = true

        override suspend fun send(message: JsonElement) = Unit

        override suspend fun receive(): JsonElement = incoming.receive()

        override fun close(cause: Throwable?) = Unit
    }

    private class Service : CancelTestService {
        var running = 0
        var closed = 0
        val quickCall = CompletableDeferred<Unit>()

        override suspend fun blockForever(value: String): String {
            running++
            try {
                awaitCancellation()
            } finally {
                running--
            }
        }

        override suspend fun finishesQuickly(value: String): String {
            quickCall.complete(Unit)
            return value
        }

        override suspend fun close() {
            closed++
        }
    }

    private fun jsonRpc(scope: CoroutineScope, comm: JsonRpcTransformer) = JsonRpcWriterBase(
        scope,
        scope.coroutineContext,
        env,
        comm,
        JsonRpcCancellationConvention.Lsp
    )

    private fun jsonRequest(method: String, params: JsonElement, id: JsonPrimitive? = null) =
        Json.encodeToJsonElement(JsonRpcRequest(method = method, params = params, id = id))

    private fun request(
        messageId: String,
        endpoint: String,
        data: String,
        startBinary: Boolean = false,
        id: String = ""
    ) = Packet(
        input = true,
        startBinary = startBinary,
        id = id,
        messageId = messageId,
        endpoint = endpoint,
        data = data
    )

    private fun cancel(messageId: String, id: String = "") = Packet(
        input = true,
        cancel = true,
        id = id,
        messageId = messageId,
        endpoint = "",
        data = "{}"
    )

    private fun data(binaryChannel: String, index: Int, bytes: ByteArray) = Packet(
        input = true,
        binary = true,
        id = binaryChannel,
        messageId = "$index",
        endpoint = BLOCK,
        data = Json.encodeToString(ByteArraySerializer(), bytes)
    )

    private fun encode(value: String) = Json.encodeToString(String.serializer(), value)

    private suspend fun awaitEmpty(connection: Any, mapName: String) {
        val map = field(connection, mapName) as Map<*, *>
        // Everything runs on this thread, so a few turns let the started coroutines finish.
        repeat(SETTLE_TURNS) { yield() }
        assertEquals(0, map.size, "entries left in $mapName")
    }

    private fun onOneThread(test: suspend (CoroutineScope) -> Unit) = runBlockingUnit {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            val scope = CoroutineScope(dispatcher + SupervisorJob())
            try {
                withContext(dispatcher) { test(scope) }
            } finally {
                scope.cancel()
            }
        }
    }

    private fun field(target: Any, name: String): Any =
        generateSequence<Class<*>>(target.javaClass) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .first { it.name == name }
            .apply { isAccessible = true }
            .get(target)

    private companion object {
        const val CALLS = 200
        const val SETTLE_TURNS = 100
        const val TIMEOUT = 10_000L
        const val BLOCK = "blockForever"
        const val QUICK = "finishesQuickly"
    }
}
