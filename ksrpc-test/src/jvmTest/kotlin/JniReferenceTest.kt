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

import com.monkopedia.ksrpc.jni.JNIControl
import com.monkopedia.ksrpc.jni.JniSerialized
import com.monkopedia.ksrpc.jni.KsrpcNativeHost
import com.monkopedia.ksrpc.jni.NativeUtils
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readRemaining
import io.ktor.utils.io.readText
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Runs calls in a separate JVM, because a mistake with a JNI reference can end the process. */
class JniReferenceTest {

    @Test
    fun testReferencesAreValidOnOneDispatcherThread() = runValidityCheck(threads = 1)

    @Test
    fun testReferencesAreValidOnSeveralDispatcherThreads() = runValidityCheck(threads = 4)

    /**
     * `-Xcheck:jni` ends the process as soon as native code uses a reference that is not valid on
     * its thread. Without the flag such a use only crashes by chance.
     */
    private fun runValidityCheck(threads: Int) {
        val output = runInJvm(listOf("-Xcheck:jni", "-Xmx256m"), "calls", threads)
        // The warnings about unchecked exceptions and the number of references are expected.
        assertFalse("FATAL ERROR" in output, output.take(MAX_OUTPUT))
    }

    /**
     * The calls transfer about 200 MB in total, which does not fit if the JVM has to keep what
     * earlier calls used.
     */
    @Test
    fun testReferencesDoNotAccumulate() {
        runInJvm(listOf("-XX:+ExitOnOutOfMemoryError", "-Xmx128m"), "large", threads = 1)
    }

    private fun runInJvm(flags: List<String>, mode: String, threads: Int): String {
        val log = File.createTempFile("jni-reference-test", ".log")
        try {
            val command = listOf(File(System.getProperty("java.home"), "bin/java").path) +
                flags +
                listOf(
                    "-XX:-CreateCoredumpOnCrash",
                    "-XX:ErrorFile=${log.path}.hs_err",
                    "-cp",
                    System.getProperty("java.class.path"),
                    JniReferenceTestMain::class.java.name,
                    mode,
                    threads.toString()
                )
            val process =
                ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log).start()
            val exited = process.waitFor(2, TimeUnit.MINUTES)
            if (!exited) process.destroyForcibly().waitFor()
            val output = log.readText()
            assertTrue(exited, "Timed out: ${output.takeLast(MAX_OUTPUT)}")
            assertEquals(0, process.exitValue(), output.takeLast(MAX_OUTPUT))
            assertTrue(JniReferenceTestMain.DONE in output, output.takeLast(MAX_OUTPUT))
            return output
        } finally {
            log.delete()
            File("${log.path}.hs_err").delete()
        }
    }

    private companion object {
        const val MAX_OUTPUT = 4000
    }
}

object JniReferenceTestMain {
    const val DONE = "All calls completed"

    @JvmStatic
    fun main(args: Array<String>) {
        // Returning or throwing would not end the process, because the dispatcher threads go on.
        val exitCode = try {
            runBlocking(Dispatchers.Default) {
                withTimeout(90.seconds) { runCalls(args[0], args[1].toInt()) }
            }
            println(DONE)
            0
        } catch (t: Throwable) {
            t.printStackTrace()
            1
        }
        System.out.flush()
        Runtime.getRuntime().halt(exitCode)
    }

    private suspend fun runCalls(mode: String, threads: Int) {
        val isLinux = NativeUtils::class.java.getResource("/libs/libksrpc_test.so") != null
        NativeUtils.loadLibraryFromJar("/libs/libksrpc_test.${if (isLinux) "so" else "dylib"}")
        JNIControl.initJniDispatcher(threads)
        val connectionScope = CoroutineScope(Dispatchers.Default + Job())
        val connection = KsrpcNativeHost.connect(connectionScope, TestNativeHost::initialize)
        val stub = connection.defaultChannel().toStub<JniTestInterface, JniSerialized>()
        if (mode == "large") {
            // Each packet of these creates many more references than a local frame reserves.
            val response = stub.binaryRpc("Long" to "").readRemaining().readText()
            assertEquals(jniTestContent, response)
            val request = ByteReadChannel(jniTestContent.encodeToByteArray())
            assertEquals("Input: $jniTestContent", stub.inputRpc(request))
            stub.echoAll(callsPerCaller = 100, suffix = "x".repeat(250_000))
        } else {
            stub.echoAll(callsPerCaller = 25, suffix = "")
        }
    }

    private suspend fun JniTestInterface.echoAll(callsPerCaller: Int, suffix: String) =
        coroutineScope {
            repeat(4) { caller ->
                launch {
                    repeat(callsPerCaller) {
                        assertTrue("$caller $it$suffix" == rpc("$caller" to "$it$suffix"))
                    }
                }
            }
        }
}
