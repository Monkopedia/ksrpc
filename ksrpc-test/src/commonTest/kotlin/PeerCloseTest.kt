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
import com.monkopedia.ksrpc.channels.Connection
import com.monkopedia.ksrpc.channels.registerDefault
import com.monkopedia.ksrpc.channels.registerHost
import com.monkopedia.ksrpc.internal.PeerDrivenService
import com.monkopedia.ksrpc.packets.internal.PACKET_JSON
import com.monkopedia.ksrpc.packets.internal.Packet
import com.monkopedia.ksrpc.sockets.asConnection
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.toByteArray
import io.ktor.utils.io.writeStringUtf8
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.serializer

@KsService
interface PeerCloseChild : RpcService {
    @KsMethod("/ping")
    suspend fun ping(value: String): String
}

@KsService
interface PeerCloseService : RpcBidiService {
    @KsMethod("/ping")
    suspend fun ping(value: String): String

    /** Signals the test that it is running, then waits for it. */
    @KsMethod("/gated")
    suspend fun gated(value: String): String

    @KsMethod("/child")
    suspend fun child(value: String): PeerCloseChild

    @KsMethod("/watch")
    suspend fun watch(value: String): Flow<String>

    @KsMethod("/consume")
    suspend fun consume(values: Flow<String>): String

    @KsMethod("/data")
    suspend fun data(value: String): ByteReadChannel

    /** As [gated], and then calls the service that [child] returned last. */
    @KsMethod("/use_child")
    suspend fun useChild(value: String): String

    @KsMethod("/close")
    suspend fun closeConnection(value: String): String
}

/** When the peer ends the connection, this side is torn down as if it had closed it (#277). */
class PeerCloseTest {

    @Test
    fun observersRunWhenPeerCloses() = withPipes {
        client.close()
        withTimeout(TIMEOUT) { serverClosed.await() }
    }

    @Test
    fun observersRunWhenPipeEnds() = withPipes {
        clientOut.flushAndClose()
        withTimeout(TIMEOUT) { serverClosed.await() }
        // The server closes its own side in turn.
        withTimeout(TIMEOUT) { clientClosed.await() }
    }

    @Test
    fun observersRunAfterReceiveError() = withPipes {
        clientOut.writeStringUtf8("Content-Length: nonsense\r\n\r\n")
        // Fails if the server has already read that and closed the pipe.
        runCatching { clientOut.flush() }
        withTimeout(TIMEOUT) { serverClosed.await() }
    }

    @Test
    fun observersRunWhenScopeIsCancelled() = withPipes {
        root.child("x")
        scope.cancel()
        withTimeout(TIMEOUT) { serverClosed.await() }
        withTimeout(TIMEOUT) { clientClosed.await() }
        assertEquals(1, childrenClosed.value)
    }

    @Test
    fun observerAddedAfterPeerClosedStillRuns() = withPipes {
        client.close()
        withTimeout(TIMEOUT) { serverClosed.await() }
        val late = CompletableDeferred<Unit>()
        server.onClose { late.complete(Unit) }
        withTimeout(TIMEOUT) { late.await() }
    }

    @Test
    fun hostedServicesCloseWhenPeerCloses() = withPipes {
        val first = root.child("x")
        root.child("y")
        assertEquals("x:1", first.ping("1"))
        client.close()
        withTimeout(TIMEOUT) { serverClosed.await() }
        assertEquals(2, childrenClosed.value)
    }

    @Test
    fun collectEndsWhenServerCloses() = collectEnds { server.close() }

    @Test
    fun collectEndsWhenPipesEnd() = collectEnds {
        clientOut.flushAndClose()
        serverOut.flushAndClose()
    }

    private fun collectEnds(disconnect: suspend Fixture.() -> Unit) = withPipes {
        val first = CompletableDeferred<Unit>()
        val collection = scope.async {
            assertFailsWith<RpcException> {
                root.watch("x").collect { first.complete(Unit) }
            }
        }
        withTimeout(TIMEOUT) { first.await() }
        // Lets startCollection return, so that the collection itself is what has to end.
        delay(50)
        disconnect()
        withTimeout(TIMEOUT) { collection.await() }
        withTimeout(TIMEOUT) { flowEnded.await() }
    }

    /** The handler is itself waiting for something that only the teardown ends. */
    @Test
    fun handlerCollectingPeerFlowEndsWhenPeerCloses() = withPipes {
        val started = CompletableDeferred<Unit>()
        val call = scope.launch {
            assertFails {
                root.consume(
                    flow {
                        emit("a")
                        started.complete(Unit)
                        awaitCancellation()
                    }
                )
            }
        }
        withTimeout(TIMEOUT) { started.await() }
        delay(50)
        client.close()
        withTimeout(TIMEOUT) { serverClosed.await() }
        withTimeout(TIMEOUT) { call.join() }
    }

    @Test
    fun responseToClosedPeerIsNotUncaught() = withPipes {
        val call = scope.launch { assertFails { root.gated("x") } }
        withTimeout(TIMEOUT) { handlerStarted.await() }
        client.close()
        withTimeout(TIMEOUT) { call.join() }
        handlerGate.complete(Unit)
        withTimeout(TIMEOUT) { serverClosed.await() }
        assertHealthyScope()
    }

    /** As above, with the response written before this side has seen the end of the input. */
    @Test
    fun responseToPeerThatStoppedReadingIsNotUncaught() = withPipes {
        val (rawOut, rawIn) = connectRawPeer()
        rawOut.writeStringUtf8(packetFrame("gated", "x"))
        rawOut.flush()
        withTimeout(TIMEOUT) { handlerStarted.await() }
        rawIn.cancel(null)
        handlerGate.complete(Unit)
        withTimeout(TIMEOUT) { handlerEnded.await() }
        delay(50)
        rawOut.flushAndClose()
        withTimeout(TIMEOUT) { rawClosed.await() }
        assertHealthyScope()
    }

    /** A peer that only ends its own writing, like `printf request | server`. */
    @Test
    fun halfClosedPeerGetsItsResponse() = withPipes {
        val (rawOut, rawIn) = connectRawPeer()
        rawOut.writeStringUtf8(packetFrame("gated", "x"))
        rawOut.flushAndClose()
        withTimeout(TIMEOUT) { handlerStarted.await() }
        delay(50)
        assertTrue(!rawClosed.isCompleted, "closed before the request was answered")
        handlerGate.complete(Unit)

        // Ends only because the server closes its side once it has answered.
        val response = withTimeout(TIMEOUT) { rawIn.toByteArray().decodeToString() }
        assertTrue("gated:x" in response, "no answer in '$response'")
        withTimeout(TIMEOUT) { rawClosed.await() }
    }

    /** The same with a ksrpc peer, whose response is directly followed by the server's close. */
    @Test
    fun halfClosedConnectionGetsItsResponse() = runBlockingUnit {
        repeat(ROUNDS) {
            fixture {
                val call = scope.async { root.gated("x") }
                withTimeout(TIMEOUT) { handlerStarted.await() }
                clientOut.flushAndClose()
                handlerGate.complete(Unit)
                assertEquals("gated:x", withTimeout(TIMEOUT) { call.await() })
                withTimeout(TIMEOUT) { clientClosed.await() }
            }
        }
    }

    @Test
    fun binaryDataOfClosedPeerFails() = withPipes {
        val (rawOut, hostIn) = pipe()
        val (hostOut, rawIn) = pipe()
        val stub = (hostIn to hostOut).asConnection(scope, env)
            .defaultChannel().toStub<PeerCloseService, String>()
        val call = scope.async { runCatching { stub.data("x").toByteArray() } }
        withTimeout(TIMEOUT) { rawIn.awaitContent() }
        // A response whose data was to follow.
        rawOut.writeStringUtf8(
            packetFrame(
                Packet(
                    startBinary = true,
                    id = "",
                    messageId = "1",
                    endpoint = "data",
                    data = "\"stream\""
                )
            )
        )
        rawOut.flushAndClose()
        assertTrue(withTimeout(TIMEOUT) { call.await() }.isFailure)
    }

    /** close() does not wait for the requests that a half-closed peer is still owed. */
    @Test
    fun closeEndsRequestsOfHalfClosedPeer() = withPipes {
        val call = scope.launch { assertFails { root.gated("x") } }
        withTimeout(TIMEOUT) { handlerStarted.await() }
        clientOut.flushAndClose()
        delay(50)
        withTimeout(TIMEOUT) { server.close() }
        withTimeout(TIMEOUT) { serverClosed.await() }
        withTimeout(TIMEOUT) { handlerEnded.await() }
        withTimeout(TIMEOUT) { call.join() }
        assertEquals(1, serverCloses.value)
    }

    @Test
    fun closeAfterPeerClosedReturns() = withPipes {
        client.close()
        withTimeout(TIMEOUT) { serverClosed.await() }
        withTimeout(TIMEOUT) { server.close() }
        withTimeout(TIMEOUT) { server.close() }
        assertEquals(1, serverCloses.value)
    }

    @Test
    fun closeFromObserverReturns() = withPipes {
        val returned = CompletableDeferred<Unit>()
        server.onClose {
            server.close()
            returned.complete(Unit)
        }
        client.close()
        withTimeout(TIMEOUT) { returned.await() }
        assertEquals(1, serverCloses.value)
    }

    @Test
    fun closeFromObserverOfLocalCloseReturns() = withPipes {
        val returned = CompletableDeferred<Unit>()
        server.onClose {
            server.close()
            returned.complete(Unit)
        }
        scope.launch { server.close() }
        withTimeout(TIMEOUT) { returned.await() }
        assertEquals(1, serverCloses.value)
    }

    /** Two connections that close each other, as in a proxy. */
    @Test
    fun connectionsClosingEachOtherReturn() = withPipes {
        client.onClose { server.close() }
        server.onClose { client.close() }
        val closes = listOf(scope.launch { client.close() }, scope.launch { server.close() })
        withTimeout(TIMEOUT) { closes.joinAll() }
        withTimeout(TIMEOUT) { clientClosed.await() }
        withTimeout(TIMEOUT) { serverClosed.await() }
    }

    @Test
    fun closeFromHandlerRunsObservers() = withPipes {
        root.child("x")
        val call = scope.launch { assertFails { root.closeConnection("x") } }
        withTimeout(TIMEOUT) { serverClosed.await() }
        withTimeout(TIMEOUT) { clientClosed.await() }
        withTimeout(TIMEOUT) { call.join() }
        assertEquals(1, childrenClosed.value)
        assertHealthyScope()
    }

    /** Nothing that close() promises may still be running when it returns. */
    @Test
    fun closeWaitsForCloseStartedByPeer() = withPipes {
        val gate = CompletableDeferred<Unit>()
        onChildClose = { gate.await() }
        root.child("x")
        client.close()
        withTimeout(TIMEOUT) { childClosing.await() }
        val close = scope.launch { server.close() }
        delay(50)
        assertTrue(close.isActive, "returned before the service was closed")
        gate.complete(Unit)
        withTimeout(TIMEOUT) { close.join() }
        assertEquals(1, childrenClosed.value)
        assertEquals(1, serverCloses.value)
    }

    @Test
    fun closeWaitsForOtherLocalClose() = withPipes {
        val gate = CompletableDeferred<Unit>()
        onChildClose = { gate.await() }
        root.child("x")
        val first = scope.launch { server.close() }
        withTimeout(TIMEOUT) { childClosing.await() }
        val second = scope.launch { server.close() }
        delay(50)
        assertTrue(second.isActive, "returned before the service was closed")
        gate.complete(Unit)
        withTimeout(TIMEOUT) { listOf(first, second).joinAll() }
        assertEquals(1, childrenClosed.value)
        assertEquals(1, serverCloses.value)
    }

    /** A program that closes the connection and exits because its call has failed. */
    @Test
    fun closeAfterFailedCallWaitsForServices() = runBlockingUnit {
        repeat(ROUNDS) { round ->
            fixture {
                onChildClose = { delay(5) }
                client.registerHost<PeerCloseChild, String>(service.child("x"))
                val call = scope.launch {
                    assertFails { root.gated("x") }
                    client.close()
                    assertEquals(1, childrenClosed.value, "services closed, round $round")
                    assertEquals(1, clientCloses.value, "observers run, round $round")
                }
                withTimeout(TIMEOUT) { handlerStarted.await() }
                serverOut.flushAndClose()
                withTimeout(TIMEOUT) { call.join() }
                assertHealthyScope()
            }
        }
    }

    /** The peer has ended its writing, and is owed an answer when this side closes. */
    @Test
    fun closeDuringHalfCloseKeepsItsOrder() = withPipes {
        val events = MutableStateFlow(emptyList<String>())
        onChildClose = {
            delay(100)
            events.update { it + "service" }
        }
        server.onClose { events.update { it + "observer" } }
        root.child("x")
        val call = scope.launch { assertFails { root.gated("x") } }
        withTimeout(TIMEOUT) { handlerStarted.await() }
        clientOut.flushAndClose()
        delay(50)
        withTimeout(TIMEOUT) { server.close() }
        events.update { it + "returned" }
        assertEquals(listOf("service", "observer", "returned"), events.value)
        withTimeout(TIMEOUT) { call.join() }
    }

    /** The same for a service that is closed before the peer's requests are finished. */
    @Test
    fun closeWaitsForServiceThatIsClosingEarly() = withPipes {
        val events = MutableStateFlow(emptyList<String>())
        val closing = CompletableDeferred<Unit>()
        val early = object : PeerCloseChild, PeerDrivenService {
            override suspend fun ping(value: String): String = value

            override suspend fun close() {
                closing.complete(Unit)
                delay(100)
                events.update { it + "service" }
            }
        }
        server.registerHost<PeerCloseChild, String>(early)
        server.onClose { events.update { it + "observer" } }
        val call = scope.launch { assertFails { root.gated("x") } }
        withTimeout(TIMEOUT) { handlerStarted.await() }
        clientOut.flushAndClose()
        withTimeout(TIMEOUT) { closing.await() }
        withTimeout(TIMEOUT) { server.close() }
        events.update { it + "returned" }
        assertEquals(listOf("service", "observer", "returned"), events.value)
        withTimeout(TIMEOUT) { call.join() }
    }

    @Test
    fun closeFromHostedServiceCloseReturns() = withPipes {
        onChildClose = { server.close() }
        root.child("x")
        client.close()
        withTimeout(TIMEOUT) { serverClosed.await() }
        assertEquals(1, childrenClosed.value)
        assertEquals(1, serverCloses.value)
    }

    /** Services that close each other's connection, each ended by its own peer. */
    @Test
    fun servicesClosingEachOthersConnectionReturn() = runBlockingUnit {
        repeat(ROUNDS) { round ->
            fixture {
                val first = this
                fixture {
                    val second = this
                    first.onChildClose = {
                        delay(1)
                        second.server.close()
                    }
                    second.onChildClose = {
                        delay(1)
                        first.server.close()
                    }
                    first.root.child("x")
                    second.root.child("x")
                    val closes = listOf(
                        scope.launch { first.client.close() },
                        scope.launch { second.client.close() },
                        scope.launch { if (round % 2 == 0) first.server.close() },
                        scope.launch { if (round % 3 == 0) second.server.close() }
                    )
                    withTimeout(TIMEOUT) { closes.joinAll() }
                    withTimeout(TIMEOUT) { first.serverClosed.await() }
                    withTimeout(TIMEOUT) { second.serverClosed.await() }
                    assertEquals(1, first.childrenClosed.value)
                    assertEquals(1, second.childrenClosed.value)
                }
            }
        }
    }

    @Test
    fun hangingServiceCanTimeOut() = hangingServiceEnds(peerClosesFirst = false) {
        assertEquals(null, withTimeoutOrNull(100) { server.close() })
    }

    @Test
    fun hangingServiceCanTimeOutAfterPeerClosed() = hangingServiceEnds(peerClosesFirst = true) {
        assertEquals(null, withTimeoutOrNull(100) { server.close() })
    }

    @Test
    fun cancelledCallerEndsHangingService() = hangingServiceEnds(peerClosesFirst = false) {
        closeCancelled()
    }

    @Test
    fun cancelledCallerEndsHangingServiceAfterPeerClosed() =
        hangingServiceEnds(peerClosesFirst = true) { closeCancelled() }

    @Test
    fun hangingServiceCanTimeOutAfterScopeCancel() = withPipes {
        val interrupted = hang { onChildClose = it }
        root.child("x")
        scope.cancel()
        withTimeout(TIMEOUT) { childClosing.await() }
        assertEquals(null, withTimeoutOrNull(100) { server.close() })
        withTimeout(TIMEOUT) { interrupted.await() }
        withTimeout(TIMEOUT) { server.close() }
        assertEquals(1, serverCloses.value)
    }

    private fun hangingServiceEnds(peerClosesFirst: Boolean, close: suspend Fixture.() -> Unit) =
        withPipes {
            val interrupted = hang { onChildClose = it }
            root.child("x")
            if (peerClosesFirst) {
                client.close()
                withTimeout(TIMEOUT) { childClosing.await() }
            }
            withTimeout(TIMEOUT) { close() }
            withTimeout(TIMEOUT) { interrupted.await() }
            // Nothing is left that would hold up another close.
            withTimeout(TIMEOUT) { server.close() }
            assertEquals(1, serverCloses.value)
        }

    private suspend fun Fixture.closeCancelled() = coroutineScope {
        launch {
            currentCoroutineContext().cancel()
            server.close()
        }.join()
    }

    /** Passes a block that hangs until it is cancelled, and returns what then completes. */
    private fun hang(use: (suspend () -> Unit) -> Unit): CompletableDeferred<Unit> {
        val interrupted = CompletableDeferred<Unit>()
        use {
            try {
                awaitCancellation()
            } finally {
                interrupted.complete(Unit)
            }
        }
        return interrupted
    }

    @Test
    fun onlyFirstWaitingCallerEndsService() = onlyFirstWaitingCallerEndsService(false)

    @Test
    fun onlyFirstWaitingCallerEndsServiceAfterPeerClosed() = onlyFirstWaitingCallerEndsService(true)

    /** A caller that gives up must not cut short a close that another one is waiting for. */
    private fun onlyFirstWaitingCallerEndsService(peerClosesFirst: Boolean) = withPipes {
        val interrupted = hang { onChildClose = it }
        root.child("x")
        if (peerClosesFirst) {
            client.close()
            withTimeout(TIMEOUT) { childClosing.await() }
        }
        // Undispatched, so that they wait in this order.
        val closes = List(3) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { server.close() }
        }
        closes[1].cancelAndJoin()
        delay(50)
        assertTrue(!interrupted.isCompleted, "ended by a later caller")
        closes[0].cancelAndJoin()
        withTimeout(TIMEOUT) { interrupted.await() }
        withTimeout(TIMEOUT) { closes[2].join() }
        assertTrue(!closes[2].isCancelled)
        assertEquals(1, serverCloses.value)
    }

    /** The scope no longer matters once a caller that is not part of it waits. */
    @Test
    fun cancelledScopeLeavesServiceToWaitingCaller() = withPipes {
        val gate = CompletableDeferred<Unit>()
        onChildClose = { gate.await() }
        root.child("x")
        client.close()
        withTimeout(TIMEOUT) { childClosing.await() }
        coroutineScope {
            val close = launch(start = CoroutineStart.UNDISPATCHED) { server.close() }
            withTimeout(TIMEOUT) { scope.coroutineContext[Job]!!.cancelAndJoin() }
            delay(50)
            assertEquals(0, serverCloses.value)
            gate.complete(Unit)
            withTimeout(TIMEOUT) { close.join() }
        }
        assertEquals(1, childrenClosed.value)
        assertEquals(1, serverCloses.value)
    }

    @Test
    fun hangingObserverCanTimeOut() = hangingObserverCanTimeOut(peerClosesFirst = false)

    @Test
    fun hangingObserverCanTimeOutAfterPeerClosed() =
        hangingObserverCanTimeOut(peerClosesFirst = true)

    private fun hangingObserverCanTimeOut(peerClosesFirst: Boolean) = withPipes {
        var observer: suspend () -> Unit = {}
        val interrupted = hang { observer = it }
        server.onClose { observer() }
        if (peerClosesFirst) {
            client.close()
            withTimeout(TIMEOUT) { serverClosed.await() }
        }
        assertEquals(null, withTimeoutOrNull(100) { server.close() })
        withTimeout(TIMEOUT) { interrupted.await() }
        withTimeout(TIMEOUT) { server.close() }
    }

    /** The caller that gave up on the service does not count for the observer anymore. */
    @Test
    fun hangingServiceAndObserverCanTimeOut() = withPipes {
        var observer: suspend () -> Unit = {}
        val serviceEnded = hang { onChildClose = it }
        val observerEnded = hang { observer = it }
        server.onClose { observer() }
        root.child("x")
        assertEquals(null, withTimeoutOrNull(100) { server.close() })
        withTimeout(TIMEOUT) { serviceEnded.await() }
        assertEquals(null, withTimeoutOrNull(100) { server.close() })
        withTimeout(TIMEOUT) { observerEnded.await() }
        withTimeout(TIMEOUT) { server.close() }
    }

    @Test
    fun outputStaysOpenWhileObserversRun() = withPipes {
        val closedEarly = CompletableDeferred<Boolean>()
        server.onClose {
            delay(50)
            closedEarly.complete(clientClosed.isCompleted)
        }
        clientOut.flushAndClose()
        assertEquals(false, withTimeout(TIMEOUT) { closedEarly.await() })
        withTimeout(TIMEOUT) { clientClosed.await() }
    }

    /** The close cancels the handler that started it, which does not end the service. */
    @Test
    fun hangingServiceCanTimeOutAfterHandlerClosed() = withPipes {
        val interrupted = hang { onChildClose = it }
        root.child("x")
        scope.launch { runCatching { root.closeConnection("x") } }
        withTimeout(TIMEOUT) { childClosing.await() }
        delay(50)
        assertTrue(!interrupted.isCompleted)
        assertEquals(null, withTimeoutOrNull(100) { server.close() })
        withTimeout(TIMEOUT) { interrupted.await() }
        withTimeout(TIMEOUT) { server.close() }
        assertEquals(1, serverCloses.value)
    }

    /** The one that started the close comes first, even if the other calls before it waits. */
    @Test
    fun callerDuringStartOfCloseDoesNotEndService() = withPipes {
        val second = CompletableDeferred<Job>()
        val interrupted = hang { block ->
            onChildClose = {
                second.complete(
                    scope.launch(start = CoroutineStart.UNDISPATCHED) { server.close() }
                )
                block()
            }
        }
        root.child("x")
        val first = scope.launch { server.close() }
        withTimeout(TIMEOUT) { second.await() }.cancelAndJoin()
        delay(50)
        assertTrue(!interrupted.isCompleted, "ended by a later caller")
        first.cancelAndJoin()
        withTimeout(TIMEOUT) { interrupted.await() }
    }

    /** Here something else holds up the close at first, so that it has not reached them yet. */
    @Test
    fun callerCancelledBeforeServicesCloseStillClosesThem() = withPipes {
        val closing = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val early = object : PeerCloseChild, PeerDrivenService {
            override suspend fun ping(value: String): String = value

            override suspend fun close() {
                closing.complete(Unit)
                gate.await()
            }
        }
        server.registerHost<PeerCloseChild, String>(early)
        root.child("x")
        root.child("y")
        val call = scope.launch { assertFails { root.gated("x") } }
        withTimeout(TIMEOUT) { handlerStarted.await() }
        clientOut.flushAndClose()
        withTimeout(TIMEOUT) { closing.await() }
        closeCancelled()
        gate.complete(Unit)
        withTimeout(TIMEOUT) { server.close() }
        assertEquals(2, childrenClosed.value)
        assertEquals(1, serverCloses.value)
        withTimeout(TIMEOUT) { call.join() }
    }

    /** Such as one that says goodbye to the peer, which fails if the peer has gone. */
    @Test
    fun throwingServiceDoesNotKeepOthersOpen() = withPipes {
        onChildClose = { if (childrenThrown.incrementAndGet() == 1) error("first") else error("x") }
        repeat(3) { root.child("x") }
        val failure = assertFailsWith<IllegalStateException> { server.close() }
        assertEquals("first", failure.message)
        assertEquals(3, childrenThrown.value)
        assertEquals(1, serverCloses.value)
    }

    @Test
    fun throwingServiceDoesNotKeepOthersOpenAfterPeerClosed() = withPipes {
        onChildClose = { if (childrenThrown.incrementAndGet() == 1) error("first") }
        repeat(3) { root.child("x") }
        client.close()
        withTimeout(TIMEOUT) { serverClosed.await() }
        assertEquals(2, childrenClosed.value)
        withTimeout(TIMEOUT) { server.close() }
        assertHealthyScope()
    }

    /** A reconnect loop that an observer starts with its own context. */
    @Test
    fun closeInContextOfFinishedObserverWaits() = withPipes {
        val context = CompletableDeferred<CoroutineContext>()
        server.onClose { context.complete(currentCoroutineContext().minusKey(Job)) }
        client.close()
        withTimeout(TIMEOUT) { server.close() }
        fixture {
            onChildClose = { delay(50) }
            root.child("x")
            client.close()
            withTimeout(TIMEOUT) { childClosing.await() }
            withTimeout(TIMEOUT) {
                scope.launch(context.await()) { server.close() }.join()
            }
            assertEquals(1, childrenClosed.value)
            assertEquals(1, serverCloses.value)
        }
    }

    /** As in a finally block, where throwing again would skip the rest of it. */
    @Test
    fun cancelledCallerReturnsFromFinishedClose() = withPipes {
        withTimeout(TIMEOUT) { server.close() }
        var returned = false
        scope.launch {
            currentCoroutineContext().cancel()
            server.close()
            returned = true
        }.join()
        assertTrue(returned)
    }

    @Test
    fun scopeCanBeCancelledWhileServiceCloseHangs() = withPipes {
        val interrupted = hang { onChildClose = it }
        root.child("x")
        client.close()
        withTimeout(TIMEOUT) { childClosing.await() }
        withTimeout(TIMEOUT) { scope.coroutineContext[Job]!!.cancelAndJoin() }
        withTimeout(TIMEOUT) { interrupted.await() }
        withTimeout(TIMEOUT) { serverClosed.await() }
    }

    /** A program that ends with its scope has closed its services by then. */
    @Test
    fun scopeCompletesAfterServicesClose() = withPipes {
        val (rawOut, hostIn) = pipe()
        val (hostOut, _) = pipe()
        val hostJob = Job()
        onChildClose = { delay(100) }
        (hostIn to hostOut).asConnection(CoroutineScope(Dispatchers.Default + hostJob), env)
            .registerHost<PeerCloseChild, String>(service.child("x"))
        rawOut.flushAndClose()
        hostJob.complete()
        withTimeout(TIMEOUT) { hostJob.join() }
        assertEquals(1, childrenClosed.value)
    }

    /** An application that stops when its connection does, from an observer. */
    @Test
    fun observerCanWaitForScope() = withPipes {
        val (rawOut, hostIn) = pipe()
        val (hostOut, _) = pipe()
        val hostJob = Job()
        val hostScope = CoroutineScope(Dispatchers.Default + hostJob)
        val host = (hostIn to hostOut).asConnection(hostScope, env)
        host.onClose {
            hostJob.complete()
            hostJob.join()
        }
        host.onClose { rawClosed.complete(Unit) }
        rawOut.flushAndClose()
        withTimeout(TIMEOUT) { rawClosed.await() }
    }

    @Test
    fun observerCanCancelAndJoinScope() = withPipes {
        val done = CompletableDeferred<Unit>()
        server.onClose { scope.coroutineContext[Job]!!.cancelAndJoin() }
        server.onClose { done.complete(Unit) }
        client.close()
        withTimeout(TIMEOUT) { done.await() }
    }

    /** The peer has ended its writing, but the handler is not done with what it registered. */
    @Test
    fun handlerCanUseServiceAfterPeerStoppedWriting() = withPipes {
        root.child("x")
        val call = scope.async { root.useChild("1") }
        withTimeout(TIMEOUT) { handlerStarted.await() }
        clientOut.flushAndClose()
        delay(50)
        handlerGate.complete(Unit)
        assertEquals("x:1", withTimeout(TIMEOUT) { call.await() })
        withTimeout(TIMEOUT) { serverClosed.await() }
        assertEquals(1, childrenClosed.value)
    }

    @Test
    fun connectionInCancelledScopeCloses() = withPipes {
        val (_, hostIn) = pipe()
        val (hostOut, _) = pipe()
        val cancelled = CoroutineScope(Dispatchers.Default + Job()).also { it.cancel() }
        val host = (hostIn to hostOut).asConnection(cancelled, env)
        host.onClose { rawClosed.complete(Unit) }
        withTimeout(TIMEOUT) { rawClosed.await() }
    }

    /** Closing cancels the handler that called close(), which must not stop the close. */
    @Test
    fun closeFromHandlerFinishesServices() = withPipes {
        val observed = CompletableDeferred<Unit>()
        onChildClose = { delay(20) }
        server.onClose {
            delay(20)
            observed.complete(Unit)
        }
        root.child("x")
        root.child("y")
        val call = scope.launch { assertFails { root.closeConnection("x") } }
        withTimeout(TIMEOUT) { observed.await() }
        withTimeout(TIMEOUT) { clientClosed.await() }
        withTimeout(TIMEOUT) { call.join() }
        assertEquals(2, childrenClosed.value)
    }

    /** As for a remote service that is closed by a cancelled caller itself. */
    @Test
    fun cancelledCallerStillClosesRemoteServices() = withPipes {
        val remote = this
        val remoteChild = root.child("x")
        fixture {
            onChildClose = { remoteChild.close() }
            root.child("y")
            val caller = scope.launch {
                try {
                    awaitCancellation()
                } finally {
                    server.close()
                }
            }
            delay(20)
            withTimeout(TIMEOUT) { caller.cancelAndJoin() }
            withTimeout(TIMEOUT) { remote.childClosing.await() }
            withTimeout(TIMEOUT) { serverClosed.await() }
        }
    }

    /** The request that the peer does not read would hold up the flush of the output. */
    @Test
    fun peerThatNeverReadRequestCanClose() = withPipes {
        val (rawOut, hostIn) = pipe()
        val (hostOut, _) = pipe()
        val host = (hostIn to hostOut).asConnection(scope, env)
        host.onClose { rawClosed.complete(Unit) }
        val stub = host.defaultChannel().toStub<PeerCloseService, String>()
        val call = scope.launch { assertFails { stub.ping("x".repeat(LARGE)) } }
        delay(100)
        rawOut.flushAndClose()
        withTimeout(TIMEOUT) { rawClosed.await() }
        withTimeout(TIMEOUT) { call.join() }
    }

    @Test
    fun observersRunOnceWhenBothSidesClose() = runBlockingUnit {
        repeat(RACES) { round ->
            fixture {
                root.child("x")
                val pending = List(4) { scope.launch { runCatching { root.ping("$it") } } }
                val closes = listOf(
                    scope.launch { client.close() },
                    scope.launch { server.close() },
                    scope.launch { if (round % 2 == 0) clientOut.flushAndClose() }
                )
                withTimeout(TIMEOUT) { closes.joinAll() }
                withTimeout(TIMEOUT) { clientClosed.await() }
                withTimeout(TIMEOUT) { serverClosed.await() }
                withTimeout(TIMEOUT) { pending.joinAll() }
                assertHealthyScope()
                // Nothing is left running after this, so no count can still change.
                withTimeout(TIMEOUT) { scope.coroutineContext[Job]!!.cancelAndJoin() }
                assertEquals(1, clientCloses.value, "client observers, round $round")
                assertEquals(1, serverCloses.value, "server observers, round $round")
                assertEquals(1, childrenClosed.value, "child closes, round $round")
            }
        }
    }

    private class Fixture(val scope: CoroutineScope, private val uncaught: List<Throwable>) {
        val env = ksrpcEnvironment { errorListener = ErrorListener { } }
        val clientCloses = atomic(0)
        val serverCloses = atomic(0)
        val childrenClosed = atomic(0)
        val childrenThrown = atomic(0)
        val clientClosed = CompletableDeferred<Unit>()
        val serverClosed = CompletableDeferred<Unit>()
        val rawClosed = CompletableDeferred<Unit>()
        val handlerStarted = CompletableDeferred<Unit>()
        val handlerGate = CompletableDeferred<Unit>()
        val handlerEnded = CompletableDeferred<Unit>()
        val flowEnded = CompletableDeferred<Unit>()
        val childClosing = CompletableDeferred<Unit>()
        var onChildClose: suspend () -> Unit = {}
        private var lastChild: PeerCloseChild? = null

        private val pipes = mutableListOf<Pair<ByteWriteChannel, ByteReadChannel>>()
        lateinit var clientOut: ByteWriteChannel
        lateinit var serverOut: ByteWriteChannel
        lateinit var client: Connection<String>
        lateinit var server: Connection<String>
        lateinit var root: PeerCloseService

        val service = object : PeerCloseService {
            override suspend fun ping(value: String): String = value

            override suspend fun gated(value: String): String {
                handlerStarted.complete(Unit)
                try {
                    handlerGate.await()
                } finally {
                    handlerEnded.complete(Unit)
                }
                return "gated:$value"
            }

            override suspend fun child(value: String) = object : PeerCloseChild {
                private val prefix = value
                private val isClosed = atomic(false)

                override suspend fun ping(value: String): String {
                    check(!isClosed.value) { "The service is closed" }
                    return "$prefix:$value"
                }

                override suspend fun close() {
                    isClosed.value = true
                    childClosing.complete(Unit)
                    onChildClose()
                    childrenClosed.incrementAndGet()
                }
            }.also { lastChild = it }

            override suspend fun useChild(value: String): String {
                gated(value)
                return lastChild!!.ping(value)
            }

            override suspend fun watch(value: String): Flow<String> = flow {
                try {
                    emit(value)
                    awaitCancellation()
                } finally {
                    flowEnded.complete(Unit)
                }
            }

            override suspend fun consume(values: Flow<String>): String {
                values.collect { }
                return "done"
            }

            override suspend fun data(value: String): ByteReadChannel =
                ByteReadChannel(value.encodeToByteArray())

            override suspend fun closeConnection(value: String): String {
                server.close()
                return value
            }
        }

        suspend fun connect() {
            val (serverOut, clientIn) = pipe()
            val (clientOut, serverIn) = pipe()
            this.serverOut = serverOut
            this.clientOut = clientOut
            server = (serverIn to serverOut).asConnection(scope, env)
            client = (clientIn to clientOut).asConnection(scope, env)
            server.onClose {
                serverCloses.incrementAndGet()
                serverClosed.complete(Unit)
            }
            client.onClose {
                clientCloses.incrementAndGet()
                clientClosed.complete(Unit)
            }
            server.registerDefault<PeerCloseService, String>(service)
            root = client.defaultChannel().toStub<PeerCloseService, String>()
        }

        /** Connects another host of [service], and returns the peer's ends of its pipes. */
        suspend fun connectRawPeer(): Pair<ByteWriteChannel, ByteReadChannel> {
            val (hostOut, rawIn) = pipe()
            val (rawOut, hostIn) = pipe()
            val host = (hostIn to hostOut).asConnection(scope, env)
            host.onClose { rawClosed.complete(Unit) }
            host.registerDefault<PeerCloseService, String>(service)
            return rawOut to rawIn
        }

        fun assertHealthyScope() {
            assertEquals(emptyList(), uncaught.toList(), "uncaught exceptions")
            assertTrue(scope.isActive, "the connection's scope was cancelled")
        }

        fun cancelPipes() = pipes.forEach { (output, _) -> output.cancel(null) }

        fun pipe() = createPipe().also { pipes.add(it) }
    }

    private fun withPipes(test: suspend Fixture.() -> Unit) = runBlockingUnit { fixture(test) }

    private suspend fun fixture(test: suspend Fixture.() -> Unit) {
        val uncaught = mutableListOf<Throwable>()
        // A plain Job, as in an application's own scope: an uncaught exception cancels it.
        val scope = CoroutineScope(
            Dispatchers.Default + Job() + CoroutineExceptionHandler { _, t -> uncaught.add(t) }
        )
        val fixture = Fixture(scope, uncaught)
        try {
            fixture.connect()
            fixture.test()
        } finally {
            scope.cancel()
            fixture.cancelPipes()
        }
    }

    private companion object {
        const val TIMEOUT = 5_000L
        const val RACES = 100
        const val ROUNDS = 50
        const val LARGE = 3_000_000
    }
}

/** One request on the default channel, as written by a peer that is not ksrpc. */
internal fun packetFrame(endpoint: String, argument: String): String = packetFrame(
    Packet(input = true, id = "", messageId = "1", endpoint = endpoint, data = "\"$argument\"")
)

private fun packetFrame(packet: Packet<String>): String {
    val content = PACKET_JSON.encodeToString(Packet.serializer(String.serializer()), packet)
    return "Content-Length: ${content.encodeToByteArray().size}\r\n\r\n$content"
}
