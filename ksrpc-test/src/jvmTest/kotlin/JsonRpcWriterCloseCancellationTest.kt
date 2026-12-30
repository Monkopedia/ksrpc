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
import com.monkopedia.ksrpc.channels.CallData
import com.monkopedia.ksrpc.channels.RpcCallId
import com.monkopedia.ksrpc.channels.SerializedService
import com.monkopedia.ksrpc.jsonrpc.internal.JsonRpcChannel
import com.monkopedia.ksrpc.jsonrpc.internal.JsonRpcRequest
import com.monkopedia.ksrpc.jsonrpc.internal.JsonRpcSerializedChannel
import com.monkopedia.ksrpc.jsonrpc.internal.JsonRpcTransformer
import com.monkopedia.ksrpc.jsonrpc.internal.JsonRpcWriterBase
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

class JsonRpcWriterCloseCancellationTest {
    @Test
    fun cancelledCloseStillCancelsRegisteredHandlers() = runBlockingUnit {
        val request = Json.encodeToJsonElement(
            JsonRpcRequest.serializer(),
            JsonRpcRequest(
                method = "hang",
                params = null,
                id = JsonPrimitive(1)
            )
        )
        val writerScope = CoroutineScope(coroutineContext + SupervisorJob())
        val writer = JsonRpcWriterBase(
            scope = writerScope,
            context = coroutineContext,
            env = ksrpcEnvironment { },
            comm = SingleRequestTransformer(request)
        )

        val handlerStarted = CompletableDeferred<Unit>()
        val handlerCancelled = CompletableDeferred<Unit>()
        writer.registerDefault(
            object : SerializedService<String> {
                override val env = ksrpcEnvironment { }
                override val context: CoroutineContext = EmptyCoroutineContext

                override suspend fun call(
                    endpoint: String,
                    input: CallData<String>,
                    callId: RpcCallId?
                ): CallData<String> {
                    handlerStarted.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        handlerCancelled.complete(Unit)
                    }
                }

                override suspend fun close() {}
                override suspend fun onClose(onClose: suspend () -> Unit) {}
            }
        )
        withTimeout(2_000) { handlerStarted.await() }

        // Hold the MultiChannel mutex so multiChannel.close() suspends inside close().
        val multiChannelField = JsonRpcWriterBase::class.java.getDeclaredField("multiChannel")
        multiChannelField.isAccessible = true
        val multiChannel = multiChannelField.get(writer)!!
        val lockField = multiChannel.javaClass.getDeclaredField("lock")
        lockField.isAccessible = true
        val lock = lockField.get(multiChannel) as Mutex

        lock.lock()
        val closer = launch { writer.close() }
        try {
            // Give close() time to reach the mutex wait.
            delay(100)
            closer.cancelAndJoin()
        } finally {
            lock.unlock()
        }

        // Even though close() was cancelled before reaching its cleanup, the handler
        // must still be cancelled.
        withTimeout(2_000) { handlerCancelled.await() }
        writerScope.cancel()
    }

    @Test
    fun cancelledSerializedChannelCloseStillRunsCallbacks() = runBlockingUnit {
        val channel = object : JsonRpcChannel {
            override val env = ksrpcEnvironment { }
            override suspend fun execute(
                method: String,
                message: JsonElement?,
                isNotify: Boolean,
                id: JsonPrimitive?
            ): JsonElement? = null

            override suspend fun close() {
                throw CancellationException("cancelled serialized channel close")
            }
        }
        val serialized = JsonRpcSerializedChannel(
            context = coroutineContext,
            channel = channel,
            env = ksrpcEnvironment { }
        )
        var callbackRan = false
        serialized.onClose { callbackRan = true }

        val result = runCatching { serialized.close() }

        assertTrue(result.exceptionOrNull() is CancellationException)
        assertTrue(callbackRan, "onClose callback must run when channel.close() cancels")
    }

    private class SingleRequestTransformer(private val request: JsonElement) :
        JsonRpcTransformer() {
        private var delivered = false

        override val isOpen: Boolean
            get() = !delivered

        override suspend fun send(message: JsonElement) {}

        override suspend fun receive(): JsonElement? {
            if (delivered) return null
            delivered = true
            return request
        }

        override fun close(cause: Throwable?) {}
    }
}
