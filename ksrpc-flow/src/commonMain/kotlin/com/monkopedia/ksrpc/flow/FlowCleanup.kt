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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Runs the calls that tear down a remote collection, ignoring their failures.
 *
 * In an active coroutine, they run in place. In a cancelled one, a call that has to suspend
 * before it is written would throw without sending anything, and waiting for the replies
 * would hold the cancelled caller for as long as the peer takes to answer, or forever if
 * it has stopped answering. So the calls are started on [cleanupScope] instead, which is
 * never cancelled, and the caller does not wait for them. They end when the peer answers
 * or the connection closes.
 */
internal suspend fun runCleanup(block: suspend () -> Unit) {
    if (currentCoroutineContext().isActive) {
        ignoreFailure(block)
    } else {
        // UNDISPATCHED so the calls start, in order, before the caller moves on.
        cleanupScope.launch(start = CoroutineStart.UNDISPATCHED) { ignoreFailure(block) }
    }
}

private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

private suspend fun ignoreFailure(block: suspend () -> Unit) {
    try {
        block()
    } catch (_: Throwable) {
        // best effort — the connection may already be gone
    }
}
