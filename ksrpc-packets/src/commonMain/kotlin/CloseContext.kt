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

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Job

/**
 * Present in code that the closing of a connection waits for: hosted services being closed and
 * `onClose` observers. Such code must not wait for a running close in turn. That holds for every
 * connection, not only the one being closed, because two connections can be closing each other.
 *
 * A coroutine can keep this context for longer, so it only counts until [closed] completes.
 */
internal class DuringClose(val closed: Job) : AbstractCoroutineContextElement(DuringClose) {
    companion object Key : CoroutineContext.Key<DuringClose>
}

internal val CoroutineContext.isDuringClose: Boolean
    get() = this[DuringClose]?.closed?.isCompleted == false
