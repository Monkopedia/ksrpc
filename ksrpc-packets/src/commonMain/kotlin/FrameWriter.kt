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
package com.monkopedia.ksrpc.packets.internal

import com.monkopedia.ksrpc.annotation.KsrpcInternal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

/**
 * Writes the frames of one connection, one at a time and in the order [write] was called.
 *
 * Each frame is written in the context of [scope], the connection's scope, while the caller
 * waits for it. Cancelling the caller only ends the wait, so it cannot leave part of a frame on
 * the wire (#332).
 */
@KsrpcInternal
class FrameWriter(private val scope: CoroutineScope) {
    private val sendLock = Mutex()

    // Neither of these is a child of the scope's job: the scope must be able to complete while a
    // write that nobody waits for is stalled, for example after the peer has gone. A write whose
    // caller is still waiting continues after the scope has completed.
    private val frames = CoroutineScope(scope.coroutineContext + SupervisorJob())

    // Runs the work that no caller waits for, so that [close] can end it.
    private val detached = CoroutineScope(scope.coroutineContext + SupervisorJob())

    val isClosed: Boolean
        get() = !detached.isActive

    /**
     * Runs [frame] once every earlier frame is written, and throws whatever it throws.
     *
     * A caller cancelled before its turn writes nothing. If it is cancelled later, the frame is
     * still finished, and [onSentAfterCancel] runs if that succeeds.
     */
    suspend fun write(onSentAfterCancel: suspend () -> Unit = {}, frame: suspend () -> Unit) {
        sendLock.lock()
        var failure: Throwable? = null
        // Undispatched, so that a write that does not suspend never leaves this thread, and so
        // that the lock is released even if the scope is already cancelled.
        val job = frames.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                frame()
            } catch (t: Throwable) {
                // Kept for the caller; thrown here it would be an uncaught exception.
                failure = t
            } finally {
                sendLock.unlock()
            }
        }
        try {
            // Joining throws in a cancelled caller even if the write is done, which would stop
            // cleanup code after its first message.
            if (!job.isCompleted) job.join()
        } catch (t: CancellationException) {
            launchDetached {
                try {
                    job.join()
                } finally {
                    // Only has an effect if [close] or the end of the scope ended the wait.
                    job.cancel()
                }
                if (failure == null) onSentAfterCancel()
            }
            throw t
        }
        failure?.let { throw it }
    }

    /**
     * Runs [block] without the caller waiting for it. It starts on this thread, so a [write] in
     * it takes its place in the order before this returns. It ends when the scope does.
     */
    fun launchDetached(block: suspend () -> Unit) {
        val job = detached.launch(start = CoroutineStart.UNDISPATCHED) { block() }
        if (!job.isCompleted) {
            val scopeEnd = scope.coroutineContext[Job]?.invokeOnCompletion { job.cancel() }
            job.invokeOnCompletion { scopeEnd?.dispose() }
        }
    }

    /**
     * Ends the writes and other work that no caller is waiting for. A write whose caller is
     * still waiting is left to fail when the transport closes, with the transport's exception.
     */
    fun close() {
        detached.cancel()
    }
}
