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

package com.monkopedia.ksrpc.sockets.internal

import com.monkopedia.ksrpc.KsrpcEnvironment
import com.monkopedia.ksrpc.annotation.KsrpcInternal
import com.monkopedia.ksrpc.packets.internal.CONTENT_LENGTH
import com.monkopedia.ksrpc.packets.internal.MAX_CONTENT_LENGTH
import com.monkopedia.ksrpc.packets.internal.PACKET_JSON
import com.monkopedia.ksrpc.packets.internal.Packet
import com.monkopedia.ksrpc.packets.internal.PacketChannelBase
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.close
import io.ktor.utils.io.errors.IOException
import io.ktor.utils.io.readFully
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer

internal class ReadWritePacketChannel(
    scope: CoroutineScope,
    private val read: ByteReadChannel,
    private val write: ByteWriteChannel,
    env: KsrpcEnvironment<String>
) : PacketChannelBase<String>(scope, env) {
    private val packetSerializer = Packet.serializer(String.serializer())

    init {
        startReceiveLoop()
    }

    override suspend fun sendLocked(packet: Packet<String>) {
        write.send(packet, packetSerializer)
    }

    override suspend fun receiveLocked(): Packet<String> = read.readPacket(packetSerializer)

    override suspend fun close() {
        try {
            super.close()
        } finally {
            // If super.close() is cancelled, still close both sides so the independently
            // launched writer cannot remain waiting forever on an open output.
            try {
                write.close(Throwable())
            } finally {
                read.cancel(Throwable())
            }
        }
    }
}

private suspend fun ByteWriteChannel.send(
    packet: Packet<String>,
    packetSerializer: KSerializer<Packet<String>>
) {
    val content = PACKET_JSON.encodeToString(packetSerializer, packet).encodeToByteArray()
    writeStringUtf8(CONTENT_LENGTH)
    writeStringUtf8(": ")
    writeStringUtf8(content.size.toString())
    writeStringUtf8("\r\n\r\n")
    writeFully(content, 0, content.size)
    flush()
}

private suspend fun ByteReadChannel.readPacket(
    packetSerializer: KSerializer<Packet<String>>
): Packet<String> {
    while (true) {
        val params = readFields()
        val data = readContent(params) ?: continue
        return PACKET_JSON.decodeFromString(packetSerializer, data)
    }
}

// Exposed (internal-marked) rather than private so the length bound below can be
// tested directly, the same way readFields is.
@KsrpcInternal
suspend fun ByteReadChannel.readContent(params: Map<String, String>): String? {
    val raw = params[CONTENT_LENGTH] ?: return null
    // A header that is present but unparseable is not the same as an absent one.
    // toIntOrNull() also returns null above Int.MAX_VALUE, so treating it as
    // absent would let `Content-Length: 99999999999` skip the bound below and
    // leave the caller reading the frame body as though it were header lines.
    val length = raw.toIntOrNull()
        ?: throw IOException("Unparseable $CONTENT_LENGTH: '$raw'")
    if (length < 0 || length > MAX_CONTENT_LENGTH) {
        throw IOException("Refusing $CONTENT_LENGTH of $length (limit $MAX_CONTENT_LENGTH)")
    }
    val byteArray = ByteArray(length)
    readFully(byteArray)
    return byteArray.decodeToString()
}
