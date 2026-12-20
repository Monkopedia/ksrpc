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

import com.monkopedia.ksrpc.sockets.asConnection
import io.ktor.utils.io.ByteChannel
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

class ReadWritePacketChannelCloseCancellationTest {
    @Test
    fun cancelledCloseStillClosesBothChannels() = runBlockingUnit {
        val read = ByteChannel(autoFlush = true)
        val write = ByteChannel(autoFlush = true)
        val connection = (read to write).asConnection(ksrpcEnvironment { })

        // Hold the channel's callLock so close() suspends inside super.close() and can be
        // cancelled before it reaches the write/read cleanup below it.
        var cls: Class<*>? = connection.javaClass
        var found: java.lang.reflect.Field? = null
        while (cls != null && found == null) {
            found = runCatching { cls.getDeclaredField("callLock") }.getOrNull()
            cls = cls.superclass
        }
        val lockField = requireNotNull(found)
        lockField.isAccessible = true
        val lock = lockField.get(connection) as Mutex

        lock.lock()
        val closer = launch { connection.close() }
        try {
            delay(100)
            closer.cancelAndJoin()
        } finally {
            lock.unlock()
        }

        assertTrue(
            write.isClosedForWrite,
            "write channel must be closed even when close() is cancelled"
        )
        assertTrue(
            read.isClosedForRead,
            "read channel must be cancelled even when close() is cancelled"
        )
    }
}
