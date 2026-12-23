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

import com.github.ajalt.clikt.core.main
import com.monkopedia.ksrpc.annotation.KsMethod
import com.monkopedia.ksrpc.annotation.KsService
import com.monkopedia.ksrpc.channels.SerializedService
import com.monkopedia.ksrpc.server.ServiceApp
import com.monkopedia.ksrpc.sockets.asConnection
import java.net.ConnectException
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

@KsService
interface ServiceAppPingService : RpcService {
    @KsMethod("/ping")
    suspend fun ping(value: String): String
}

/**
 * Regression test for issue #316: connections accepted by `ServiceApp --port` never answered
 * a call, because the dispatcher their receive loop ran on was closed as soon as the
 * connection had been set up.
 */
class ServiceAppSocketJvmTest {

    @Test
    fun portConnectionAnswersCalls() = runBlockingUnit {
        val env = ksrpcEnvironment { }
        val app = object : ServiceApp("ping") {
            override val env: KsrpcEnvironment<String> = env

            override fun createChannel(): SerializedService<String> =
                object : ServiceAppPingService {
                    override suspend fun ping(value: String): String = "pong:$value"
                }.serialized<ServiceAppPingService, String>(env)
        }
        val port = ServerSocket(0).use { it.localPort }
        thread(isDaemon = true) { app.main(arrayOf("-p", "$port")) }

        val socket = withTimeout(10_000) { connect(port) }
        try {
            val stub = (socket.getInputStream() to socket.getOutputStream())
                .asConnection(env)
                .defaultChannel()
                .toStub<ServiceAppPingService, String>()
            // More than one call, so the receive loop has to resume after the first.
            for (i in 1..3) {
                val result = withTimeoutOrNull(5_000) { stub.ping("x$i") }
                assertEquals("pong:x$i", result, "call $i got no response within 5s")
            }
        } finally {
            socket.close()
        }
    }

    private suspend fun connect(port: Int): Socket {
        while (true) {
            try {
                return Socket("localhost", port)
            } catch (_: ConnectException) {
                delay(50)
            }
        }
    }
}
