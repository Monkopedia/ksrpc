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
import com.monkopedia.ksrpc.packets.internal.Packet
import com.monkopedia.ksrpc.packets.internal.PacketChannelBase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

private class MinimalPacketChannelBase(scope: CoroutineScope, env: KsrpcEnvironment<String>) :
    PacketChannelBase<String>(scope, env) {
    init {
        startReceiveLoop()
    }

    override suspend fun sendLocked(packet: Packet<String>) = Unit

    override suspend fun receiveLocked(): Packet<String> =
        throw CancellationException("test receive loop stop")
}

/** Takes its time to be constructed, while its receive loop can already be running. */
private class SlowPacketChannelBase(
    scope: CoroutineScope,
    env: KsrpcEnvironment<String>,
    private val closed: CompletableDeferred<String?>
) : PacketChannelBase<String>(scope, env) {
    private val transport: String?

    init {
        val start = TimeSource.Monotonic.markNow()
        while (start.elapsedNow() < 50.milliseconds) Unit
        transport = "transport"
        startReceiveLoop()
    }

    override suspend fun sendLocked(packet: Packet<String>) = Unit

    override suspend fun receiveLocked(): Packet<String> = awaitCancellation()

    override suspend fun close() {
        super.close()
        closed.complete(transport)
    }
}

/** Keeps receiving requests until its scope ends, also once it is closing. */
private class QueuePacketChannelBase(scope: CoroutineScope, env: KsrpcEnvironment<String>) :
    PacketChannelBase<String>(scope, env) {
    val requests = Channel<Packet<String>>(Channel.UNLIMITED)

    init {
        startReceiveLoop()
    }

    override suspend fun sendLocked(packet: Packet<String>) = Unit

    override suspend fun receiveLocked(): Packet<String> = requests.receive()
}

private class CallbackService(
    override val env: KsrpcEnvironment<String>,
    private val onCall: suspend () -> Unit = {},
    private val onClosed: suspend () -> Unit = {}
) : SerializedService<String> {
    override suspend fun call(
        endpoint: String,
        input: CallData<String>,
        callId: RpcCallId?
    ): CallData<String> {
        onCall()
        return input
    }

    override suspend fun close() = onClosed()

    override suspend fun onClose(onClose: suspend () -> Unit) = Unit
}

class PacketChannelBaseMinimalTest {
    /** Two shutdown requests, the second of which arrives while the first one is closing. */
    @Test
    fun handlerThatStartsDuringCloseDoesNotHoldUpTimeout() = runBlockingUnit {
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val env = ksrpcEnvironment { }
        val channel = QueuePacketChannelBase(scope, env)
        val closing = CompletableDeferred<Unit>()
        channel.registerDefault(CallbackService(env, onCall = { channel.close() }))
        channel.registerHost(
            CallbackService(env) {
                closing.complete(Unit)
                awaitCancellation()
            }
        )
        fun shutdown(id: String) = channel.requests.trySend(
            Packet(input = true, id = "", messageId = id, endpoint = "shutdown", data = "")
        )
        shutdown("1")
        withTimeout(5_000) { closing.await() }
        shutdown("2")
        delay(100)
        assertEquals(null, withTimeoutOrNull(100) { channel.close() })
        withTimeout(5_000) { channel.close() }
        scope.cancel()
    }

    @Test
    fun channelIsNotClosedBeforeItIsConstructed() = runBlockingUnit {
        val scope = CoroutineScope(Dispatchers.Default + Job()).also { it.cancel() }
        val closed = CompletableDeferred<String?>()
        SlowPacketChannelBase(scope, ksrpcEnvironment { }, closed)
        assertEquals("transport", withTimeout(5_000) { closed.await() })
    }

    @Test
    fun packetChannelBaseCanBeExtendedAndClosed() = runBlockingUnit {
        val env = ksrpcEnvironment { }
        val channel = MinimalPacketChannelBase(this, env)
        var didClose = false
        channel.onClose { didClose = true }

        channel.close()

        assertTrue(didClose)
    }
}
