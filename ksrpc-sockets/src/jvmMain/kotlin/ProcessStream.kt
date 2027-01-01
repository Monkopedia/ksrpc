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

package com.monkopedia.ksrpc.sockets

import com.monkopedia.ksrpc.KsrpcEnvironment
import com.monkopedia.ksrpc.annotation.KsrpcInternal
import com.monkopedia.ksrpc.channels.Connection
import com.monkopedia.ksrpc.sockets.internal.swallow
import java.io.FilterInputStream
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

actual suspend inline fun withStdInOut(
    ksrpcEnvironment: KsrpcEnvironment<String>,
    withConnection: (Connection<String>) -> Unit
) {
    val input = System.`in`
    val output = System.out
    val connection = (input to output).asConnection(ksrpcEnvironment)
    try {
        withConnection(connection)
    } finally {
        swallow { connection.close() }
    }
}

/**
 * Create a [Connection] that starts the process and uses the
 * [Process.getInputStream] and [Process.getOutputStream] as the streams for communication.
 *
 * Closing the connection destroys the process. If the process ends its output first, the
 * connection closes but the process is left to exit by itself.
 */
suspend fun ProcessBuilder.asConnection(env: KsrpcEnvironment<String>): Connection<String> {
    val process = redirectInput(ProcessBuilder.Redirect.PIPE)
        .redirectOutput(ProcessBuilder.Redirect.PIPE)
        .start()
    val input = EndTrackingInputStream(process.inputStream)
    val output = process.outputStream
    val connection = (input to output).asConnection(env)
    connection.onClose {
        withContext(Dispatchers.IO) {
            swallow { input.close() }
            swallow { output.close() }
        }
        if (!input.hasEnded) process.destroyForcibly()
    }
    return object : Connection<String> by connection {
        override suspend fun close() {
            try {
                connection.close()
            } finally {
                // The observer above does not do this if the process ended the connection.
                process.destroyForcibly()
            }
        }
    }
}

private class EndTrackingInputStream(input: InputStream) : FilterInputStream(input) {
    @Volatile
    var hasEnded = false
        private set

    override fun read(): Int = super.read().also { if (it < 0) hasEnded = true }

    override fun read(b: ByteArray, off: Int, len: Int): Int =
        super.read(b, off, len).also { if (it < 0) hasEnded = true }
}
