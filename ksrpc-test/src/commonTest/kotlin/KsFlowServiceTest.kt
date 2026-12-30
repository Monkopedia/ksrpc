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

import com.monkopedia.ksrpc.annotation.KsrpcInternal
import com.monkopedia.ksrpc.channels.Connection
import com.monkopedia.ksrpc.flow.AutoClosingFlow
import com.monkopedia.ksrpc.flow.KsCollectionToken
import com.monkopedia.ksrpc.flow.KsFlowCollector
import com.monkopedia.ksrpc.flow.KsFlowService
import com.monkopedia.ksrpc.flow.asKsFlow
import com.monkopedia.ksrpc.sockets.asConnection
import io.ktor.utils.io.close
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * End-to-end tests for the KsFlowService sub-service protocol. Exercises the
 * compiler-generated `RpcObject` / `Stub` / `Obj` for generic `@KsService`
 * interfaces containing generic sub-services in method signatures
 * (`KsFlowService<T>.startCollection(KsFlowCollector<T>): KsCollectionToken`).
 *
 * Uses a bidirectional pipe transport since flow support requires
 * bidirectional channels (the server needs to call back into the collector
 * sub-service).
 */
class KsFlowServiceTest {

    /**
     * Protocol test: items flow from server to client through the sub-service
     * protocol over a bidirectional pipe.
     */
    @Test
    fun testBasicFlowCollection() = executePipe(
        serviceJob = { c ->
            val flowService = flow {
                emit("a")
                emit("b")
                emit("c")
            }.asKsFlow()
            c.registerDefault(flowService.serialized<KsFlowService<String>, String>(c.env))
        },
        clientJob = { c ->
            val stub = c.defaultChannel().toStub<KsFlowService<String>, String>()
            val items = stub.toList()
            assertEquals(listOf("a", "b", "c"), items)
        }
    )

    /**
     * AutoClosingFlow: closes the sub-service after collection completes.
     */
    @OptIn(KsrpcInternal::class)
    @Test
    fun testAutoClosingFlow() = executePipe(
        serviceJob = { c ->
            val flowService = flow {
                emit("x")
                emit("y")
            }.asKsFlow()
            c.registerDefault(flowService.serialized<KsFlowService<String>, String>(c.env))
        },
        clientJob = { c ->
            val stub = c.defaultChannel().toStub<KsFlowService<String>, String>()
            val autoClosing = AutoClosingFlow(stub)
            val items = autoClosing.toList()
            assertEquals(listOf("x", "y"), items)
        }
    )

    /**
     * Multi-collection: the raw `KsFlowService` allows multiple sequential
     * collections without auto-closing between them.
     */
    @Test
    fun testMultipleCollections() = executePipe(
        serviceJob = { c ->
            val backing = object : KsFlowService<String> {
                private var counter = 0
                override suspend fun startCollection(
                    collector: KsFlowCollector<String>
                ): KsCollectionToken {
                    val batch = counter++
                    return flow {
                        emit("batch$batch-1")
                        emit("batch$batch-2")
                    }.asKsFlow().startCollection(collector)
                }

                override suspend fun close() = Unit
            }
            c.registerDefault(backing.serialized<KsFlowService<String>, String>(c.env))
        },
        clientJob = { c ->
            val stub = c.defaultChannel().toStub<KsFlowService<String>, String>()
            val first = stub.toList()
            assertEquals(listOf("batch0-1", "batch0-2"), first)
            val second = stub.toList()
            assertEquals(listOf("batch1-1", "batch1-2"), second)
        }
    )

    /**
     * Error propagation: server-side flow throws, onError fires, client-side
     * collect throws an [RpcException].
     */
    @Test
    fun testErrorPropagation() = executePipe(
        serviceJob = { c ->
            val flowService = flow<String> {
                emit("ok")
                throw RuntimeException("test error from server")
            }.asKsFlow()
            c.registerDefault(flowService.serialized<KsFlowService<String>, String>(c.env))
        },
        clientJob = { c ->
            val stub = c.defaultChannel().toStub<KsFlowService<String>, String>()
            val items = mutableListOf<String>()
            val exception = assertFailsWith<RpcException> {
                stub.collect { item ->
                    items.add(item)
                }
            }
            assertEquals(listOf("ok"), items)
            assertTrue(
                exception.message.contains("test error from server"),
                "expected exception to propagate server message; got ${exception.message}"
            )
        }
    )

    /**
     * The client gets the exception's message and NOT the server's stack trace.
     *
     * `asString` is the full `printStackTrace` output on JVM and the message
     * plus frames on Native, and the collector it is handed to belongs to the
     * remote peer — so using it put server file names, line numbers and library
     * frames on the wire, while the ordinary `@KsMethod` error path sent only
     * `t.message` (#250).
     */
    @Test
    fun testErrorDoesNotLeakServerStackTrace() = executePipe(
        serviceJob = { c ->
            val flowService = flow<String> {
                throw RuntimeException("boom-from-server")
            }.asKsFlow()
            c.registerDefault(flowService.serialized<KsFlowService<String>, String>(c.env))
        },
        clientJob = { c ->
            val stub = c.defaultChannel().toStub<KsFlowService<String>, String>()
            val exception = assertFailsWith<RpcException> { stub.toList() }
            val message = exception.message
            assertTrue(
                message.contains("boom-from-server"),
                "expected the server message to survive; got $message"
            )
            // A stack trace names the throwing frame. Asserting on the package
            // rather than on "at " keeps this from passing for the wrong reason
            // on a platform whose frames are formatted differently.
            assertTrue(
                !message.contains("com.monkopedia.ksrpc.flow"),
                "server stack frames reached the client: $message"
            )
            assertTrue(
                !message.contains("RuntimeException"),
                "server exception class reached the client: $message"
            )
        }
    )

    /**
     * Cancellation: client calls `cancelCollection`, server-side collection
     * job is cancelled.
     */
    @Test
    fun testCancellation() = executePipe(
        serviceJob = { c ->
            val serverCancelled = CompletableDeferred<Boolean>()
            val flowService = flow<String> {
                try {
                    emit("1")
                    emit("2")
                    delay(10_000)
                    emit("3")
                } catch (e: kotlinx.coroutines.CancellationException) {
                    serverCancelled.complete(true)
                    throw e
                }
            }.asKsFlow()
            c.registerDefault(flowService.serialized<KsFlowService<String>, String>(c.env))
            withTimeout(5000) {
                assertTrue(serverCancelled.await())
            }
        },
        clientJob = { c ->
            val stub = c.defaultChannel().toStub<KsFlowService<String>, String>()
            val items = mutableListOf<String>()
            val collectorImpl = object : KsFlowCollector<String> {
                override suspend fun onItem(item: String) {
                    items.add(item)
                }

                override suspend fun onError(error: RpcFailure) = Unit

                override suspend fun onComplete() = Unit

                override suspend fun close() = Unit
            }
            val token = stub.startCollection(collectorImpl)
            delay(500)
            token.cancelCollection()
            assertEquals(listOf("1", "2"), items)
        }
    )

    /**
     * Back-pressure: server blocks on `onItem` until the client processes
     * each item (since `onItem` is a suspend call over the sub-service).
     */
    @Test
    fun testBackPressure() = executePipe(
        serviceJob = { c ->
            val flowService = flow {
                emit("fast-1")
                emit("fast-2")
                emit("fast-3")
            }.asKsFlow()
            c.registerDefault(flowService.serialized<KsFlowService<String>, String>(c.env))
        },
        clientJob = { c ->
            val stub = c.defaultChannel().toStub<KsFlowService<String>, String>()
            val items = mutableListOf<String>()
            val processOrder = mutableListOf<String>()
            stub.collect { item ->
                processOrder.add("start-$item")
                delay(100)
                processOrder.add("end-$item")
                items.add(item)
            }
            assertEquals(listOf("fast-1", "fast-2", "fast-3"), items)
            assertEquals(
                listOf(
                    "start-fast-1",
                    "end-fast-1",
                    "start-fast-2",
                    "end-fast-2",
                    "start-fast-3",
                    "end-fast-3"
                ),
                processOrder
            )
        }
    )

    /**
     * A hot source must be subscribed by the time `startCollection` returns.
     * If the collection is only scheduled, everything the source emits between
     * the token returning and the collection starting is dropped and the
     * collector waits out its timeout instead (#247).
     *
     * Repeated because a scheduled collection can still win the race by luck —
     * it subscribed in time in roughly 6% of rounds when this was measured, so
     * a single round would let the regression through about that often.
     */
    @Test
    fun testStartCollectionSubscribesBeforeReturning() = runBlockingUnit {
        repeat(100) { round ->
            val source = MutableSharedFlow<String>(replay = 0)
            val flowService = source.asKsFlow()
            val received = CompletableDeferred<String>()
            val collector = object : KsFlowCollector<String> {
                override suspend fun onItem(item: String) {
                    received.complete(item)
                }

                override suspend fun onError(error: RpcFailure) = Unit

                override suspend fun onComplete() = Unit

                override suspend fun close() = Unit
            }
            flowService.startCollection(collector)
            assertEquals(
                1,
                source.subscriptionCount.value,
                "round $round: startCollection returned before subscribing to the source"
            )
            source.emit("emitted-right-after-token")
            withTimeout(5000) {
                assertEquals("emitted-right-after-token", received.await())
            }
            flowService.close()
        }
    }

    /**
     * Closing the connection ends a collection that is still waiting for the
     * remote flow, instead of leaving `collect` suspended. Only the remote side
     * sends `onComplete` or `onError`; once the connection is gone neither can
     * arrive (#317).
     */
    @Test
    fun testCollectEndsWhenConnectionCloses() = executePipe(
        serviceJob = { c ->
            val flowService = flow {
                emit("first")
                awaitCancellation()
            }.asKsFlow()
            c.registerDefault(flowService.serialized<KsFlowService<String>, String>(c.env))
        },
        clientJob = { c ->
            val stub = c.defaultChannel().toStub<KsFlowService<String>, String>()
            val firstItem = CompletableDeferred<Unit>()
            val outcome = CompletableDeferred<Result<Unit>>()
            val job = GlobalScope.launch(Dispatchers.Default) {
                outcome.complete(runCatching { stub.collect { firstItem.complete(Unit) } })
            }
            withTimeout(5000) { firstItem.await() }
            c.close()
            val result = withTimeoutOrNull(5000) { outcome.await() }
            job.cancel()
            assertNotNull(result, "collect was still suspended 5s after the connection closed")
            val failure = result.exceptionOrNull()
            assertIs<RpcException>(
                failure,
                "expected collect to fail with RpcException; got $result"
            )
        }
    )

    /**
     * Cancelling a collection returns promptly even when the peer never answers the cleanup
     * calls that follow it. The calls to cancel the collection and close the token and the
     * flow service are still sent, but the cancelled caller does not wait on their replies,
     * so a timeout around `collect` still works against a peer that has stopped answering.
     */
    // `release` holds every cleanup call until the test is done, so the peer never answers
    // them while it matters, and the connections can still close afterwards. Written as an
    // expression so the JS test can return its promise.
    @OptIn(KsrpcInternal::class)
    @Test
    fun testCancelDoesNotWaitForUnansweredCleanup() = CompletableDeferred<Unit>().let { release ->
        executePipe(
            serviceJob = { c ->
                val backing = object : KsFlowService<String> {
                    override suspend fun startCollection(
                        collector: KsFlowCollector<String>
                    ): KsCollectionToken {
                        // After the token has been returned, so the client is collecting.
                        GlobalScope.launch(Dispatchers.Default) {
                            delay(50)
                            collector.onItem("only")
                        }
                        return object : KsCollectionToken {
                            override suspend fun cancelCollection() = release.await()

                            override suspend fun close() = release.await()
                        }
                    }

                    override suspend fun close() = release.await()
                }
                c.registerDefault(backing.serialized<KsFlowService<String>, String>(c.env))
            },
            clientJob = { c ->
                try {
                    val stub = c.defaultChannel().toStub<KsFlowService<String>, String>()
                    val firstItem = CompletableDeferred<Unit>()
                    val job = GlobalScope.launch(Dispatchers.Default) {
                        AutoClosingFlow(stub).collect { firstItem.complete(Unit) }
                    }
                    withTimeout(5000) { firstItem.await() }
                    val returned = withTimeoutOrNull(2000) { job.cancelAndJoin() } != null
                    assertTrue(
                        returned,
                        "cancelling the collection was still waiting on the peer after 2s"
                    )
                } finally {
                    release.complete(Unit)
                }
            }
        )
    }

    private fun executePipe(
        serviceJob: suspend (Connection<String>) -> Unit,
        clientJob: suspend (Connection<String>) -> Unit
    ) = runBlockingUnit {
        val (output, input) = createPipe()
        val (so, si) = createPipe()
        val serviceChannel = (si to output).asConnection(
            ksrpcEnvironment {
                errorListener = ErrorListener { }
            }
        )
        val clientChannel = (input to so).asConnection(
            ksrpcEnvironment {
                errorListener = ErrorListener { }
            }
        )
        val bgJob = GlobalScope.launch(Dispatchers.Default) {
            serviceJob(serviceChannel)
        }
        try {
            clientJob(clientChannel)
        } finally {
            try {
                clientChannel.close()
            } catch (_: Throwable) {}
            try {
                serviceChannel.close()
            } catch (_: Throwable) {}
            try {
                input.cancel(null)
            } catch (_: Throwable) {}
            try {
                si.cancel(null)
            } catch (_: Throwable) {}
            output.close(null)
            so.close(null)
            bgJob.join()
        }
    }
}
