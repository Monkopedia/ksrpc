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
@file:OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class)

package com.monkopedia.ksrpc.jni

import com.monkopedia.jni.JNIEnvVar
import com.monkopedia.jni.jobject
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.createCleaner
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.invoke
import kotlinx.coroutines.channels.Channel

/**
 * Wraps a java list for as long as this object is reachable.
 *
 * The list is read after the JNI call that supplied it has returned, and on other threads. A local
 * reference is valid in neither case, so this holds a global one.
 */
internal open class NativeListWrapper(list: jobject) : BasicList<jobject?> {
    private val globalRef =
        jni.NewGlobalRef!!.invoke(env, list) ?: error("Could not create global ref to list")
    private val cleaner = createCleaner(globalRef) { UnusedGlobalRefs.add(it) }

    /** Calls [block] with a reference that is only valid until it returns. */
    fun <R> withList(block: (jobject) -> R): R = try {
        block(globalRef)
    } finally {
        // Keeps this object, and so the reference, alive during the block.
        cleaner.hashCode()
    }

    override val asSerialized: JniSerialized
        get() = JniSerialized(this)

    override val size: Int
        get() = withList { JNI.List.size(it) }

    override fun get(index: Int): jobject? = withList { JNI.List.get(it, index) }

    override fun toString(): String = withList { JNI.Obj.toString(it) } ?: "null"
}

internal class NativeMutableListWrapper(
    list: jobject = JNI.ArrayList.new() ?: error("Failed to initialize list")
) : NativeListWrapper(list),
    MutableBasicList<jobject?> {

    override fun set(index: Int, value: jobject?) {
        withList { JNI.ArrayList.set(it, index, value) }
    }

    override fun add(value: jobject?) {
        withList { JNI.ArrayList.add(it, value) }
    }
}

/**
 * Global references that are ready to be deleted. Cleaners run on a thread that is not attached to
 * the JVM, so the dispatcher threads do it for them.
 */
internal object UnusedGlobalRefs {
    private val refs = Channel<jobject>(Channel.UNLIMITED)

    fun add(ref: jobject) {
        refs.trySend(ref)
    }

    fun deleteAll() {
        while (true) {
            val ref = refs.tryReceive().getOrNull() ?: return
            jni.DeleteGlobalRef!!.invoke(env, ref)
        }
    }
}

actual fun <T> newList(): MutableBasicList<T> {
    @Suppress("UNCHECKED_CAST")
    return NativeMutableListWrapper() as MutableBasicList<T>
}

fun JniSerialized.Companion.fromJvm(
    jniEnv: CPointer<JNIEnvVar>,
    serialized: jobject
): JniSerialized {
    JNI.init(jniEnv)
    return NativeListWrapper(JNI.JavaListWrapperKt.toList(serialized)!!).asSerialized
}

fun JniSerialized.toJvm(jniEnv: CPointer<JNIEnvVar>): jobject {
    JNI.init(jniEnv)
    val currentList = list
    val source = (currentList as? SlicedBasicList<*>)?.source
    return when {
        currentList is NativeListWrapper -> currentList.withList(::toSerialized)

        source is NativeListWrapper -> source.withList {
            val end = currentList.offset + currentList.size
            toSerialized(JNI.List.subList(it, currentList.offset, end)!!)
        }

        else -> copyToNativeList(currentList).withList(::toSerialized)
    }
}

private fun toSerialized(list: jobject): jobject = JNI.JavaListWrapperKt.toSerialized(list)!!

private fun copyToNativeList(list: BasicList<*>): NativeListWrapper =
    NativeMutableListWrapper().also { wrapper ->
        @Suppress("UNCHECKED_CAST")
        val typedList = list as BasicList<jobject?>
        for (i in 0 until typedList.size) {
            wrapper.add(typedList[i])
        }
    }
