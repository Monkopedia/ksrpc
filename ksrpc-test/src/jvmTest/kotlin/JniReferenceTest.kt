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
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Runs calls in a JVM with `-Xcheck:jni`, which ends the process as soon as native code uses a JNI
 * reference that is not valid on its thread. Without the flag such a use only crashes by chance.
 */
class JniReferenceTest {

    @Test
    fun testReferencesAreValidOnOneDispatcherThread() = runChecked(threads = 1)

    @Test
    fun testReferencesAreValidOnSeveralDispatcherThreads() = runChecked(threads = 4)

    private fun runChecked(threads: Int) {
        val log = File.createTempFile("jni-reference-test", ".log")
        try {
            val process = ProcessBuilder(
                File(System.getProperty("java.home"), "bin/java").path,
                "-Xcheck:jni",
                "-Xmx256m",
                "-XX:-CreateCoredumpOnCrash",
                "-XX:ErrorFile=${log.path}.hs_err",
                "-cp",
                System.getProperty("java.class.path"),
                JniReferenceTestMain::class.java.name,
                threads.toString()
            ).redirectErrorStream(true).redirectOutput(log).start()
            val exited = process.waitFor(2, TimeUnit.MINUTES)
            if (!exited) process.destroyForcibly().waitFor()
            val output = log.readText()
            // The warnings about unchecked exceptions and the number of references are expected.
            assertFalse("FATAL ERROR" in output, output.take(4000))
            assertTrue(exited, "Timed out: ${output.take(4000)}")
            assertEquals(0, process.exitValue(), output.take(4000))
            assertTrue(JniReferenceTestMain.DONE in output, output.take(4000))
        } finally {
            log.delete()
            File("${log.path}.hs_err").delete()
        }
    }
}

object JniReferenceTestMain {
    const val DONE = "All calls completed"

    @JvmStatic
    fun main(args: Array<String>) {
        val isLinux = NativeUtils::class.java.getResource("/libs/libksrpc_test.so") != null
        NativeUtils.loadLibraryFromJar("/libs/libksrpc_test.${if (isLinux) "so" else "dylib"}")
        JNIControl.initJniDispatcher(args[0].toInt())
        runBlocking(Dispatchers.Default) {
            val connectionScope = CoroutineScope(Dispatchers.Default + Job())
            val connection = KsrpcNativeHost.connect(connectionScope, TestNativeHost::initialize)
            val stub = connection.defaultChannel().toStub<JniTestInterface, JniSerialized>()
            repeat(4) { caller ->
                launch {
                    repeat(25) { assertEquals("$caller $it", stub.rpc("$caller" to "$it")) }
                }
            }
        }
        println(DONE)
        Runtime.getRuntime().halt(0)
    }
}
