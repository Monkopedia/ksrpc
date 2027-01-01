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
import com.monkopedia.ksrpc.sockets.internal.swallow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch

class SocketPacketUtilsSwallowTest {
    @Test
    fun swallowSuppressesThrownExceptions() {
        var executed = false

        swallow {
            executed = true
            error("expected")
        }

        assertTrue(executed)
    }

    @Test
    fun swallowRunsNonThrowingBlock() {
        var value = 0

        swallow {
            value = 5
        }

        assertEquals(5, value)
    }

    @Test
    fun swallowRethrowsCancellationAndDoesNotContinueTheCoroutine() = runBlockingUnit {
        val entered = CompletableDeferred<Unit>()
        var continuedAfterSwallow = false
        val job = launch {
            swallow {
                entered.complete(Unit)
                awaitCancellation()
            }
            continuedAfterSwallow = true
        }
        entered.await()
        job.cancelAndJoin()
        assertFalse(continuedAfterSwallow)
    }
}
