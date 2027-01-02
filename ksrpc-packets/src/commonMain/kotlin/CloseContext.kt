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

package com.monkopedia.ksrpc.packets.internal

import com.monkopedia.ksrpc.annotation.KsrpcInternal
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Present in code that the closing of a connection waits for: hosted services being closed and
 * `onClose` observers. Such code must not wait for a running close in turn. That holds for every
 * connection, not only the one being closed, because two connections can be closing each other.
 */
internal object DuringClose : AbstractCoroutineContextElement(DuringCloseKey)

private object DuringCloseKey : CoroutineContext.Key<DuringClose>

internal val CoroutineContext.isDuringClose: Boolean
    get() = this[DuringCloseKey] != null

/** Present in the handlers of requests that [connection] received. */
internal class HandlerOf(val connection: PacketChannelBase<*>) :
    AbstractCoroutineContextElement(HandlerOf) {
    companion object Key : CoroutineContext.Key<HandlerOf>
}
