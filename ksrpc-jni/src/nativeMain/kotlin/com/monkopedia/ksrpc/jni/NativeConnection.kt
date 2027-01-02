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
@file:OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class, KsrpcInternal::class)

package com.monkopedia.ksrpc.jni

import com.monkopedia.jni.JNIEnvVar
import com.monkopedia.jni.jlong
import com.monkopedia.jni.jobject
import com.monkopedia.ksrpc.KsrpcEnvironment
import com.monkopedia.ksrpc.annotation.KsrpcInternal
import com.monkopedia.ksrpc.channels.CallData
import com.monkopedia.ksrpc.packets.internal.Packet
import com.monkopedia.ksrpc.packets.internal.PacketChannelBase
import kotlin.coroutines.suspendCoroutine
import kotlin.experimental.ExperimentalNativeApi
import kotlinx.cinterop.CPointed
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.invoke
import kotlinx.cinterop.toCPointer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

class NativeConnection(
    scope: CoroutineScope,
    private val objectRef: jobject,
    env: KsrpcEnvironment<JniSerialized>
) : PacketChannelBase<JniSerialized>(scope, env) {
    private val receiveChannel = Channel<Packet<JniSerialized>>()
    private val typeConverter = newTypeConverter<Any?>()

    // On the dispatcher of the connection's scope, but not cancelled with it.
    private val unscoped = CoroutineScope(scope.coroutineContext.minusKey(Job))

    init {
        startReceiveLoop()
    }

    override suspend fun sendLocked(packet: Packet<JniSerialized>) {
        val serialized = env.serialization.createCallData(
            Packet.serializer(JniSerialized),
            packet
        )
        suspendCoroutine<Int> {
            JNI.JniConnection.sendFromNative(
                objectRef,
                serialized.readSerialized().toJvm(threadEnv),
                NativeJniContinuationConverter<Int>(threadEnv).convertFrom(
                    it.withConverter(typeConverter.int)
                )
            )
        }
    }

    override suspend fun receiveLocked(): Packet<JniSerialized> = receiveChannel.receive()

    /** Closes both sides. The JVM side closes first, and then closes this one. */
    override suspend fun close() {
        if (isDuringClose()) {
            // The JVM side may be waiting for what is calling this.
            closeThisSide()
            unscoped.launch { closeThroughJvm() }
        } else {
            closeThroughJvm()
        }
    }

    private suspend fun closeThroughJvm() {
        // [objectRef] is weak, and the JVM side can be gone once it has closed.
        val jvmSide = threadJni.NewLocalRef!!.invoke(threadEnv, objectRef)
            ?: return closeThisSide()
        suspendCoroutine {
            JNI.JniConnection.closeFromNative(
                jvmSide,
                NativeJniContinuationConverter<Int>(threadEnv).convertFrom(
                    it.withConverter(typeConverter.int)
                )
            )
            threadJni.DeleteLocalRef!!.invoke(threadEnv, jvmSide)
        }
    }

    private suspend fun closeThisSide() {
        try {
            super.close()
        } finally {
            receiveChannel.close()
        }
    }

    // Not in [scope], because the JVM side waits for the continuation even if that is cancelled.
    internal fun closeFromJvm(continuation: JavaJniContinuation<Int>) {
        unscoped.launch {
            val result = runCatching {
                closeThisSide()
                0
            }
            continuation.resumeWith(typeConverter.int, result)
        }
    }

    fun sendFromJvm(packet: JniSerialized, continuation: JavaJniContinuation<Int>) {
        scope.launch {
            val result = runCatching {
                val p = env.serialization.decodeCallData(
                    Packet.serializer(JniSerialized),
                    CallData.create(packet)
                )
                receiveChannel.send(p)
                0
            }
            continuation.resumeWith(typeConverter.int, result)
        }
    }

    companion object : Converter<jobject, NativeConnection> {
        override fun convertTo(rawValue: jobject?): NativeConnection {
            val ptr = JNI.JniConnection.getNativeConnection(rawValue!!)
            val connection = ptr.toCPointer<CPointed>()?.asStableRef<NativeConnection>()
            return connection?.get() ?: error("No connection found")
        }

        override fun convertFrom(value: NativeConnection): jobject = value.objectRef
    }
}

@OptIn(ExperimentalForeignApi::class)
@CName("Java_com_monkopedia_ksrpc_jni_JniConnection_finalize")
fun jniConnectionFinalize(env: CPointer<JNIEnvVar>, clazz: jobject, nativeObject: jlong) {
    initThread(env)
    try {
        nativeObject.toCPointer<CPointed>()?.asStableRef<NativeConnection>()?.dispose()
    } catch (t: Throwable) {
        t.printStackTrace()
    }
}

@OptIn(ExperimentalForeignApi::class)
@CName("Java_com_monkopedia_ksrpc_jni_JniConnection_close")
fun jniConnectionClose(
    env: CPointer<JNIEnvVar>,
    clazz: jobject,
    nativeObject: jlong,
    continuation: jobject
) {
    initThread(env)
    try {
        val connection = nativeObject.toCPointer<CPointed>()?.asStableRef<NativeConnection>()?.get()
            ?: return
        val continuation = JavaJniContinuationConverter<Int>(env).convertTo(continuation)
        connection.closeFromJvm(continuation)
    } catch (t: Throwable) {
        t.printStackTrace()
    }
}

@OptIn(ExperimentalForeignApi::class)
@CName("Java_com_monkopedia_ksrpc_jni_JniConnection_sendSerialized")
fun jniConnectionSendSerialized(
    env: CPointer<JNIEnvVar>,
    clazz: jobject,
    nativeObject: jlong,
    packet: jobject,
    continuation: jobject
) {
    initThread(env)
    try {
        val connection = nativeObject.toCPointer<CPointed>()?.asStableRef<NativeConnection>()?.get()
            ?: return
        val continuation = JavaJniContinuationConverter<Int>(env).convertTo(continuation)
        val packet = JniSerialized.fromJvm(env, packet)
        connection.sendFromJvm(packet, continuation)
    } catch (t: Throwable) {
        t.printStackTrace()
    }
}
