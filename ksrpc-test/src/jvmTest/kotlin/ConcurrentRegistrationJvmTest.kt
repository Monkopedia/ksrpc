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
import com.monkopedia.ksrpc.channels.CallData
import com.monkopedia.ksrpc.channels.CancellationSupport
import com.monkopedia.ksrpc.channels.registerDefault
import com.monkopedia.ksrpc.internal.HostSerializedChannelImpl
import com.monkopedia.ksrpc.jsonrpc.JsonRpcCancellationConvention
import com.monkopedia.ksrpc.jsonrpc.internal.JsonRpcWriterBase
import com.monkopedia.ksrpc.jsonrpc.internal.jsonHeader
import com.monkopedia.ksrpc.packets.internal.PacketCallId
import com.monkopedia.ksrpc.sockets.asConnection
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.fail
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.serializer

@KsService
interface ConcurrentRegistrationEcho : RpcService {
    @KsMethod("/echo")
    suspend fun echo(value: String): String
}

@KsService
interface ConcurrentRegistrationBlocking : RpcService {
    @KsMethod("/block")
    suspend fun block(value: String): String
}

/**
 * Regression tests for issue #319: handlers run on the connection's dispatcher, so on a
 * multi-threaded dispatcher sub-service registrations and handler registrations happen from
 * several threads at once. Neither map may lose an entry.
 *
 * An unguarded HashMap written from several threads can also corrupt its tree bins and spin
 * forever, so the writers run on daemon threads and the test fails on a timeout instead of
 * hanging.
 */
class ConcurrentRegistrationJvmTest {

    /**
     * Runs [body] on its own daemon threads and fails if it has not finished within
     * [TIMEOUT_MS]. The scope is not a child of the test, because a writer spinning inside a
     * corrupt map cannot be cancelled and a child scope would wait for it.
     */
    private fun bounded(body: suspend CoroutineScope.() -> Unit) = runBlockingUnit {
        val pool = Executors.newFixedThreadPool(WORKERS + 1) { r ->
            Thread(r, "registration-worker").apply { isDaemon = true }
        }
        try {
            val scope = CoroutineScope(pool.asCoroutineDispatcher() + SupervisorJob())
            val result = scope.async { body() }
            withTimeoutOrNull(TIMEOUT_MS) { result.await() }
                ?: fail("concurrent registration did not finish within ${TIMEOUT_MS}ms")
        } finally {
            pool.shutdownNow()
        }
    }

    /** Runs [block] once per worker, all at once, and returns every result. */
    private suspend fun <R> CoroutineScope.onWorkers(
        block: suspend (worker: Int) -> List<R>
    ): List<R> = (0 until WORKERS).map { async { block(it) } }.awaitAll().flatten()

    @Test
    fun concurrentRegisterHostKeepsEveryService() = bounded {
        val env = ksrpcEnvironment { errorListener = ErrorListener { } }
        val channel = HostSerializedChannelImpl(env)
        val service = object : ConcurrentRegistrationEcho {
            override suspend fun echo(value: String): String = value
        }.serialized<ConcurrentRegistrationEcho, String>(env)
        val ids = onWorkers { List(PER_WORKER) { channel.registerHost(service) } }

        val input = env.serialization.createCallData(String.serializer(), "x")
        val unreachable = ids.count { id ->
            channel.call(id, "echo", input, callId = null) is CallData.Error
        }
        assertEquals(0, unreachable, "registered services not found out of ${ids.size}")
    }

    @Test
    fun concurrentRegisterHandlerKeepsEveryHandler() = bounded {
        val env = ksrpcEnvironment { errorListener = ErrorListener { } }
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val (out, inp) = createPipe()
        val connection = (inp to out).asConnection(scope, env)
        val support = connection as CancellationSupport
        try {
            val jobs = onWorkers { worker ->
                List(PER_WORKER) { i ->
                    val job = Job()
                    support.registerHandler(PacketCallId("c", "$worker-$i"), job)
                    "$worker-$i" to job
                }
            }

            // A handler lost from the map cannot be cancelled by an incoming cancel frame.
            jobs.forEach { (id, _) -> support.cancelHandler(PacketCallId("c", id), null) }
            val notCancelled = jobs.count { (_, job) -> !job.isCancelled }
            assertEquals(0, notCancelled, "handlers not cancelled out of ${jobs.size}")
            connection.close()
        } finally {
            scope.cancel()
        }
    }

    /**
     * Regression test for issue #333: JSON-RPC requests that arrive together register their
     * handlers from several threads, and a handler lost from the map keeps running after its
     * caller cancels. Repeated because a single round often loses none.
     */
    @Test
    fun jsonRpcCancelReachesEveryConcurrentHandler() = bounded {
        val env = ksrpcEnvironment { errorListener = ErrorListener { } }
        repeat(CANCEL_ROUNDS) { round ->
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val (serverOut, clientIn) = createPipe()
            val (clientOut, serverIn) = createPipe()
            val (server, client) = listOf(serverIn to serverOut, clientIn to clientOut).map {
                JsonRpcWriterBase(
                    scope,
                    scope.coroutineContext,
                    env,
                    it.jsonHeader(env),
                    JsonRpcCancellationConvention.Lsp
                )
            }
            val started = AtomicInteger()
            val allStarted = CompletableDeferred<Unit>()
            val stopped = AtomicInteger()
            server.registerDefault<ConcurrentRegistrationBlocking, String>(
                object : ConcurrentRegistrationBlocking {
                    override suspend fun block(value: String): String {
                        if (started.incrementAndGet() == IN_FLIGHT) allStarted.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            stopped.incrementAndGet()
                        }
                    }
                }
            )
            val stub = client.defaultChannel().toStub<ConcurrentRegistrationBlocking, String>()
            try {
                val calls = List(IN_FLIGHT) { i -> scope.launch { stub.block("$i") } }
                allStarted.await()
                calls.forEach { it.cancel() }
                withTimeoutOrNull(CANCEL_TIMEOUT_MS) {
                    while (stopped.get() != IN_FLIGHT) delay(1)
                }
                val running = IN_FLIGHT - stopped.get()
                assertEquals(0, running, "round $round: handlers still running after cancel")
            } finally {
                scope.cancel()
            }
        }
    }

    /**
     * Regression test for issue #308: closing a connection with many handlers in flight
     * cancels them, and each one unregisters itself from another thread while close() is
     * still cancelling the rest. close() must neither throw nor stop partway.
     */
    @Test
    fun closeWithManyInFlightHandlersDoesNotThrow() = bounded {
        repeat(CLOSE_ROUNDS) { round ->
            val env = ksrpcEnvironment { errorListener = ErrorListener { } }
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val callers = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val (serverOut, clientIn) = createPipe()
            val (clientOut, serverIn) = createPipe()
            val server = (serverIn to serverOut).asConnection(scope, env)
            val client = (clientIn to clientOut).asConnection(scope, env)
            val started = AtomicInteger()
            val allStarted = CompletableDeferred<Unit>()
            server.registerDefault<ConcurrentRegistrationBlocking, String>(
                object : ConcurrentRegistrationBlocking {
                    override suspend fun block(value: String): String {
                        if (started.incrementAndGet() == IN_FLIGHT) allStarted.complete(Unit)
                        awaitCancellation()
                    }
                }
            )
            val stub = client.defaultChannel().toStub<ConcurrentRegistrationBlocking, String>()
            try {
                repeat(IN_FLIGHT) { i -> callers.launch { runCatching { stub.block("$i") } } }
                allStarted.await()
                val closeFailure = runCatching { server.close() }.exceptionOrNull()
                assertNull(closeFailure, "round $round: server.close() threw $closeFailure")
            } finally {
                callers.cancel()
                runCatching { client.close() }
                scope.cancel()
            }
        }
    }

    private companion object {
        const val WORKERS = 8
        const val PER_WORKER = 20_000
        const val TIMEOUT_MS = 10_000L
        const val IN_FLIGHT = 300
        const val CLOSE_ROUNDS = 5
        const val CANCEL_ROUNDS = 30
        const val CANCEL_TIMEOUT_MS = 2_000L
    }
}
