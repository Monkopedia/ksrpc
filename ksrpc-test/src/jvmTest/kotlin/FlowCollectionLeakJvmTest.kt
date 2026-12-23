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
@file:OptIn(DelicateCoroutinesApi::class)

package com.monkopedia.ksrpc

import com.monkopedia.ksrpc.annotation.KsMethod
import com.monkopedia.ksrpc.annotation.KsService
import com.monkopedia.ksrpc.channels.Connection
import com.monkopedia.ksrpc.channels.registerDefault
import com.monkopedia.ksrpc.sockets.asConnection
import io.ktor.utils.io.close
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

@KsService
interface FlowLeakJvmService : RpcBidiService {
    @KsMethod("/items")
    suspend fun items(prefix: String): Flow<String>

    @KsMethod("/failing")
    suspend fun failing(prefix: String): Flow<String>

    @KsMethod("/endless")
    suspend fun endless(prefix: String): Flow<String>
}

/**
 * JVM-only: once a remote `Flow` collection ends, the sub-services it registered on both
 * sides of the connection are gone. A collection registers three: the flow service, the
 * collector the client hosts for the server's callbacks, and the token the server hosts so
 * the client can cancel. An entry left in either side's service map keeps its service, and
 * whatever that service captured, until the connection closes (#318).
 *
 * The map sizes are read by reflection because nothing outside the channel exposes them.
 */
class FlowCollectionLeakJvmTest {

    @Test
    fun completedCollectionsLeaveNothingRegistered() = withPipes { client, server, stub ->
        repeat(COLLECTIONS) {
            assertEquals(listOf("xa", "xb"), stub.items("x").toList())
        }
        assertDrained(client, server)
    }

    @Test
    fun failedCollectionsLeaveNothingRegistered() = withPipes { client, server, stub ->
        repeat(COLLECTIONS) {
            assertFailsWith<RpcException> { stub.failing("x").toList() }
        }
        assertDrained(client, server)
    }

    @Test
    fun cancelledCollectionsLeaveNothingRegistered() = withPipes { client, server, stub ->
        repeat(COLLECTIONS) {
            val firstItem = CompletableDeferred<Unit>()
            val job = GlobalScope.launch(Dispatchers.Default) {
                stub.endless("x").collect { firstItem.complete(Unit) }
            }
            withTimeout(5000) { firstItem.await() }
            withTimeout(5000) { job.cancelAndJoin() }
        }
        assertDrained(client, server)
    }

    private suspend fun assertDrained(client: Connection<String>, server: Connection<String>) {
        // Teardown runs over the wire, so give it a moment rather than reading once.
        withTimeoutOrNull(5000) {
            while (serviceMapSize(client) + serviceMapSize(server) != 0) delay(10)
        }
        assertEquals(
            "client=0 server=0",
            "client=${serviceMapSize(client)} server=${serviceMapSize(server)}",
            "sub-services still registered after $COLLECTIONS collections ended"
        )
    }

    private fun withPipes(
        test: suspend (Connection<String>, Connection<String>, FlowLeakJvmService) -> Unit
    ) = runBlockingUnit {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val (serverOut, clientIn) = createPipe()
        val (clientOut, serverIn) = createPipe()
        val env = ksrpcEnvironment { errorListener = ErrorListener { } }
        val server = (serverIn to serverOut).asConnection(scope, env)
        val client = (clientIn to clientOut).asConnection(scope, env)
        server.registerDefault<FlowLeakJvmService, String>(object : FlowLeakJvmService {
            override suspend fun items(prefix: String): Flow<String> = flow {
                emit(prefix + "a")
                emit(prefix + "b")
            }

            override suspend fun failing(prefix: String): Flow<String> = flow {
                emit(prefix + "a")
                throw IllegalStateException("failing on purpose")
            }

            override suspend fun endless(prefix: String): Flow<String> = flow {
                // Lets startCollection return its token before the first item, so
                // the client is cancelled during the collection and not during the
                // startCollection call itself.
                delay(50)
                emit(prefix + "a")
                awaitCancellation()
            }
        })
        try {
            test(client, server, client.defaultChannel().toStub<FlowLeakJvmService, String>())
        } finally {
            client.close()
            server.close()
            serverOut.close(null)
            clientOut.close(null)
            scope.cancel()
        }
    }

    private fun field(obj: Any, name: String): Any? {
        var type: Class<*>? = obj.javaClass
        while (type != null) {
            type.declaredFields.firstOrNull { it.name == name }?.let { f ->
                f.isAccessible = true
                val value = f.get(obj)
                return if (value is Lazy<*>) value.value else value
            }
            type = type.superclass
        }
        error("no field $name on ${obj.javaClass}")
    }

    private fun serviceMapSize(connection: Connection<String>): Int {
        val serviceChannel = field(connection, "serviceChannel\$delegate")!!
        return (field(serviceChannel, "serviceMap\$delegate") as Map<*, *>).size
    }

    private companion object {
        const val COLLECTIONS = 10
    }
}
