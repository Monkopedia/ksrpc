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
package com.monkopedia.ksrpc

import com.monkopedia.ksrpc.channels.Connection
import com.monkopedia.ksrpc.channels.registerDefault
import com.monkopedia.ksrpc.sockets.asConnection
import io.ktor.utils.io.close
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * JVM-only: a cancelled call leaves nothing behind in the client's `MultiChannel`. The server
 * sends no response to a call whose handler it cancelled, so any entry that waits for one
 * stays until the connection closes (#309).
 *
 * The sizes are read by reflection because nothing outside the channel exposes them.
 */
class PacketCancellationStateJvmTest {

    @Test
    fun honouredCancellationsLeaveNoClientState() = runBlockingUnit {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val (serverOut, clientIn) = createPipe()
        val (clientOut, serverIn) = createPipe()
        val env = ksrpcEnvironment { }
        val server = (serverIn to serverOut).asConnection(scope, env)
        val client = (clientIn to clientOut).asConnection(scope, env)
        val started = Channel<Unit>(Channel.UNLIMITED)
        val cancelled = Channel<Unit>(Channel.UNLIMITED)
        server.registerDefault<CancelTestService, String>(object : CancelTestService {
            override suspend fun blockForever(value: String): String {
                started.send(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.trySend(Unit)
                }
            }

            override suspend fun finishesQuickly(value: String): String = "echo:$value"
        })
        try {
            val stub = client.defaultChannel().toStub<CancelTestService, String>()
            repeat(CANCELLATIONS) {
                val call = scope.launch { stub.blockForever("x") }
                withTimeout(5000) { started.receive() }
                withTimeout(5000) { call.cancelAndJoin() }
                withTimeout(5000) { cancelled.receive() }
                assertEquals("echo:x", stub.finishesQuickly("x"))
            }
            assertEquals(
                0,
                multiChannelEntries(client),
                "entries left in the client's MultiChannel after $CANCELLATIONS cancelled calls"
            )
        } finally {
            client.close()
            server.close()
            serverOut.close(null)
            clientOut.close(null)
            scope.cancel()
        }
    }

    /** Total size of every collection the client's `MultiChannel` holds, whatever its name. */
    private fun multiChannelEntries(connection: Connection<String>): Int {
        val multiChannel = generateSequence<Class<*>>(connection.javaClass) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .first { it.name == "multiChannel" }
            .apply { isAccessible = true }
            .get(connection)
        val sizes = multiChannel.javaClass.declaredFields.mapNotNull { field ->
            field.isAccessible = true
            when (val value = field.get(multiChannel)) {
                is Map<*, *> -> value.size
                is Collection<*> -> value.size
                else -> null
            }
        }
        check(sizes.isNotEmpty()) { "MultiChannel no longer holds its pending calls in a map" }
        return sizes.sum()
    }

    private companion object {
        const val CANCELLATIONS = 100
    }
}
