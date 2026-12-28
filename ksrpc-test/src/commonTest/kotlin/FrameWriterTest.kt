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
import com.monkopedia.ksrpc.packets.internal.FrameWriter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

class FrameWriterTest {

    @Test
    fun cancelledWriteIsFinishedInOrder() = runBlockingUnit {
        val connection = CoroutineScope(coroutineContext + Job())
        val writer = FrameWriter(connection)
        val written = mutableListOf<String>()
        val peerReads = CompletableDeferred<Unit>()
        val cancelWritten = CompletableDeferred<Unit>()

        val sendCancel: suspend () -> Unit = {
            writer.write { written += "cancel" }
            cancelWritten.complete(Unit)
        }
        val started = launchNow {
            writer.write(onSentAfterCancel = sendCancel) {
                written += "start"
                peerReads.await()
                written += "end"
            }
        }
        val waiting = launchNow { writer.write { written += "waiting" } }
        // Both return although the first frame cannot be finished yet.
        withTimeout(TIMEOUT) {
            started.cancelAndJoin()
            waiting.cancelAndJoin()
        }
        assertEquals(listOf("start"), written)

        peerReads.complete(Unit)
        withTimeout(TIMEOUT) { cancelWritten.await() }
        writer.write { written += "next" }
        assertEquals(listOf("start", "end", "cancel", "next"), written)
        connection.coroutineContext.job.cancelAndJoin()
    }

    @Test
    fun closeEndsWritesNobodyWaitsFor() = runBlockingUnit {
        val connection = CoroutineScope(coroutineContext + Job())
        val writer = FrameWriter(connection)
        var sentAfterCancel = false
        val started = launchNow {
            writer.write(onSentAfterCancel = { sentAfterCancel = true }) { awaitCancellation() }
        }
        var queuedEnded = false
        writer.launchDetached {
            try {
                writer.write { }
            } finally {
                queuedEnded = true
            }
        }
        withTimeout(TIMEOUT) { started.cancelAndJoin() }

        writer.close()
        withTimeout(TIMEOUT) {
            // Takes its turn after the others, so it returns only if none of them holds the lock.
            writer.write { }
        }
        assertEquals(true, queuedEnded)
        assertEquals(false, sentAfterCancel)
        connection.coroutineContext.job.cancelAndJoin()
    }

    @Test
    fun stalledWriteEndsWithTheScope() = runBlockingUnit {
        val connection = CoroutineScope(coroutineContext + Job())
        val writer = FrameWriter(connection)
        val started = launchNow { writer.write { awaitCancellation() } }
        withTimeout(TIMEOUT) {
            started.cancelAndJoin()
            // The scope does not wait for the write.
            (connection.coroutineContext.job as CompletableJob).complete()
            connection.coroutineContext.job.join()
            writer.write { }
        }
    }

    @Test
    fun failureReachesTheCallerOnly() = runBlockingUnit {
        val connection = CoroutineScope(coroutineContext + Job())
        val writer = FrameWriter(connection)
        val failure = IllegalStateException("failed on purpose")
        assertSame(
            failure,
            assertFailsWith<IllegalStateException> {
                writer.write { throw failure }
            }
        )
        assertEquals(true, connection.coroutineContext.job.isActive)
        var written = false
        writer.write { written = true }
        assertEquals(true, written)
        connection.coroutineContext.job.cancelAndJoin()
    }

    @Test
    fun cancelledCallerGetsTheResultOfAFinishedWrite() = runBlockingUnit {
        val connection = CoroutineScope(coroutineContext + Job())
        val writer = FrameWriter(connection)
        val failure = IllegalStateException("failed on purpose")
        val written = mutableListOf<String>()
        var thrown: Throwable? = null
        val caller = launchNow {
            try {
                awaitCancellation()
            } finally {
                writer.write { written += "first" }
                thrown = runCatching { writer.write { throw failure } }.exceptionOrNull()
                writer.write { written += "last" }
            }
        }
        withTimeout(TIMEOUT) { caller.cancelAndJoin() }
        assertEquals(listOf("first", "last"), written)
        assertSame(failure, thrown)
        connection.coroutineContext.job.cancelAndJoin()
    }

    private fun CoroutineScope.launchNow(block: suspend () -> Unit) =
        launch(start = CoroutineStart.UNDISPATCHED) { block() }

    private companion object {
        const val TIMEOUT = 5_000L
    }
}
