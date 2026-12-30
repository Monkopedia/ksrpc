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
package com.monkopedia.ksrpc.flow

import com.monkopedia.ksrpc.RpcFailure
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.launch

/**
 * Wrap a standard [Flow] in a [KsFlowService] implementation suitable for
 * hosting over ksrpc.
 *
 * Each call to [KsFlowService.startCollection] launches a new coroutine that
 * collects from this flow, forwarding items to the provided
 * [KsFlowCollector]. The returned [KsCollectionToken] can cancel that
 * collection.
 *
 * The collection is subscribed to this flow before `startCollection` returns,
 * so a hot source (a `SharedFlow` with no replay, for instance) can emit as
 * soon as the caller holds the token without those emissions being missed.
 *
 * The [KsFlowService] does NOT auto-close on collection completion — it
 * stays alive until [KsFlowService.close] is called.
 *
 * If the flow throws, the collector receives the exception's message. The stack
 * trace is not sent, matching what a `@KsMethod` call does with a server-side
 * failure.
 */
fun <T> Flow<T>.asKsFlow(): KsFlowService<T> = KsFlowServiceImpl(this)

private class KsFlowServiceImpl<T>(private val source: Flow<T>) : KsFlowService<T> {
    private val parentJob = SupervisorJob()

    override suspend fun startCollection(collector: KsFlowCollector<T>): KsCollectionToken {
        val scope = CoroutineScope(coroutineContext + parentJob)
        // UNDISPATCHED so the collection subscribes to [source] before this call
        // returns; a plain launch only schedules the body, and a hot source drops
        // everything emitted between the token returning and the body running.
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                source.collect { item ->
                    collector.onItem(item)
                }
                collector.onComplete()
            } catch (e: CancellationException) {
                // Collection was cancelled — don't send onError for cancellation.
                throw e
            } catch (e: Throwable) {
                // Message only, never `asString`: on JVM and Native that is the
                // full stack trace, and this collector is the remote peer's, so
                // it would put server file names, line numbers and library
                // frames on the wire. Matches RpcMethod.encodeError and
                // HostSerializedServiceImpl, which both send `t.message` and
                // keep the stack server-side (#250).
                collector.onError(RpcFailure(e.message ?: e.toString()))
            }
        }
        return object : KsCollectionToken {
            override suspend fun cancelCollection() {
                job.cancel()
            }

            // The caller closes the token once its collection has ended. The
            // collector is registered on the caller's side and nothing else
            // closes it, so close it here. An onItem already on its way can then
            // reach the caller after the collector is gone; it fails there and
            // shows up as one "Cannot find service" report to its errorListener.
            override suspend fun close() {
                job.cancel()
                try {
                    collector.close()
                } catch (_: Throwable) {
                    // best effort — the connection may already be gone
                }
            }
        }
    }

    // Server-side collect delegates to the original flow. Only exercised if the
    // server-side implementation is asked to collect locally (rare); the wire
    // path uses startCollection.
    override suspend fun collect(collector: FlowCollector<T>) {
        source.collect(collector)
    }

    override suspend fun close() {
        parentJob.cancel()
    }
}
