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
package com.monkopedia.ksrpc.internal

import com.monkopedia.ksrpc.annotation.KsrpcInternal
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@KsrpcInternal
class MultiChannel<T> {

    private var isClosed: Boolean = false
    private var closeException: Throwable? = null
    private val lock = Mutex()
    private val pending = mutableMapOf<String, CompletableDeferred<T>>()
    private val id = atomic(1)

    // Highest id passed to [cancelPending]. Ids are issued in increasing order from 1 (until
    // the counter overflows), so every id from 1 up to this one has been issued. One number,
    // rather than a set of cancelled ids: a remote that honours a cancellation sends no
    // response, so nothing would clear the set.
    private var highestCancelled = 0

    private fun checkClosed() {
        if (isClosed) {
            throw IllegalStateException("MultiChannel ($this) is closed", closeException)
        }
    }

    suspend fun send(id: String, response: T) {
        lock.withLock {
            if (isClosed) {
                return@withLock
            }
            val pendingItem = pending.remove(id)
            if (pendingItem == null) {
                // A response to a call that was cancelled is late, not an error. This also
                // drops any duplicate response at or below [highestCancelled], which cannot
                // be told apart from a late one.
                if (id.toIntOrNull() in 1..highestCancelled) {
                    return@withLock
                }
                error("No pending receiver for $id and $response")
            }
            pendingItem.complete(response)
        }
    }

    /**
     * Drop the pending receiver registered under [id] if still present, completing it with
     * [cause] so any lingering awaiter wakes up. Future late `send()` calls for the same id
     * will be silently ignored (treated as a cancelled response).
     */
    suspend fun cancelPending(
        id: String,
        cause: CancellationException = CancellationException("Pending call cancelled")
    ) {
        lock.withLock {
            pending.remove(id)?.completeExceptionally(cause)
            // Recorded even if nothing was pending: a response can arrive just before this
            // runs, and the remote may still answer the cancellation with a second one.
            highestCancelled = maxOf(highestCancelled, id.toInt())
        }
    }

    suspend fun allocateReceive(): Pair<Int, Deferred<T>> {
        lock.withLock {
            checkClosed()
            val id = this.id.getAndIncrement()
            val idString = id.toString()
            val completable = CompletableDeferred<T>()
            pending[idString] = completable
            return id to completable
        }
    }

    suspend fun allocateReceiveString(): Pair<String, Deferred<T>> {
        lock.withLock {
            checkClosed()
            val id = this.id.getAndIncrement().toString()
            val completable = CompletableDeferred<T>()
            pending[id] = completable
            return id to completable
        }
    }

    suspend fun close(t: CancellationException? = null) {
        lock.withLock {
            if (isClosed) {
                return@withLock
            }
            isClosed = true
            closeException = t
            pending.values.forEach {
                it.completeExceptionally(t ?: CancellationException("Closing MultiChannel"))
            }
            pending.clear()
        }
    }
}
