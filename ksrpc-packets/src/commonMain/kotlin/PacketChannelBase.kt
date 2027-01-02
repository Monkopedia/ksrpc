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

import com.monkopedia.ksrpc.KsrpcEnvironment
import com.monkopedia.ksrpc.annotation.KsrpcInternal
import com.monkopedia.ksrpc.channels.CallData
import com.monkopedia.ksrpc.channels.CancellationSupport
import com.monkopedia.ksrpc.channels.ChannelHost
import com.monkopedia.ksrpc.channels.ChannelId
import com.monkopedia.ksrpc.channels.Connection
import com.monkopedia.ksrpc.channels.RpcBinaryData
import com.monkopedia.ksrpc.channels.RpcCallId
import com.monkopedia.ksrpc.channels.SerializedService
import com.monkopedia.ksrpc.channels.WireContextMap
import com.monkopedia.ksrpc.channels.awaitRequestCancellable
import com.monkopedia.ksrpc.internal.ClientChannelContext
import com.monkopedia.ksrpc.internal.HostChannelContext
import com.monkopedia.ksrpc.internal.HostSerializedChannelImpl
import com.monkopedia.ksrpc.internal.MultiChannel
import com.monkopedia.ksrpc.internal.SubserviceChannel
import com.monkopedia.ksrpc.internal.randomUuid
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ByteArraySerializer
import kotlinx.serialization.builtins.serializer

private const val DEFAULT_MAX_SIZE = 16 * 1024L
private const val RECEIVE_LOOP_START_GRACE_MS = 500L

@KsrpcInternal
abstract class PacketChannelBase<T>(
    protected val scope: CoroutineScope,
    final override val env: KsrpcEnvironment<T>
) : PacketChannel<T>,
    Connection<T>,
    ChannelHost<T>,
    CancellationSupport {
    private val writer = FrameWriter(scope)
    private val receiveLock = Mutex()

    // Set as soon as the connection starts to close, whichever side ended it.
    private val isClosed = atomic(false)

    // Completes when the connection has closed: services are closed and observers have run.
    private val closed = Job()

    // Calls of [close] that are waiting, in order. The first one can cut the close short, as if
    // it ran in that caller. Guarded by [observersLock].
    private val waitingCloses = mutableListOf<Any>()
    private val serviceCloses = Job()
    private val observerCalls = Job()
    private val handlerCancellation by lazy { CancellationException("PacketChannel closed") }

    // Held while services are closed ahead of the others, which [close] has to wait for.
    private val earlyCloseLock = Mutex()

    // Set when the transport refuses a frame, after which the connection is of no more use.
    private val hasWriteFailed = atomic(false)

    // Set once a response has been sent, which the output may still be buffering.
    private val hasAnswered = atomic(false)

    /**
     * Size at which **outgoing** frames are chunked. Every use is on the send path.
     *
     * This bounds nothing inbound. A peer's frames are bounded by
     * [MAX_CONTENT_LENGTH] on length-prefixed transports and by nothing at all on the
     * inbound chunk channel — see issue #263 — so do not read this as an inbound
     * frame limit.
     */
    protected open val maxSize: Long = DEFAULT_MAX_SIZE

    @Suppress("LeakingThis")
    override val context: CoroutineContext =
        ClientChannelContext(this) + HostChannelContext(this) + env.coroutineExceptionHandler

    private val serviceChannel by lazy {
        HostSerializedChannelImpl(env, this.context)
    }

    // The connection can end on any thread at any time, so both of these hold [observersLock].
    private val observersLock = SynchronizedObject()
    private val onCloseObservers = mutableSetOf<suspend () -> Unit>()
    private var hasNotifiedObservers = false

    private val binaryChannelLock = Mutex()
    private val binaryChannels = mutableMapOf<String, BinaryChannel<T>>()

    // Set once no more binary data can arrive, so that a channel asked for later is closed too.
    private var hasBinaryEnded = false
    private var binaryEndCause: Throwable? = null

    private val multiChannel = MultiChannel<Packet<T>>()
    private val receiveLoopStart = CompletableDeferred<Unit>()

    // Incoming handler jobs, keyed by the remote-supplied (channelId, messageId). Populated
    // when the server receives a call, before its handler starts; removed on completion (via
    // [unregisterHandler]) or on incoming cancel (via [cancelHandler]).
    //
    // Completion-side removes run in the handler coroutines, which run on several threads at
    // once on a multi-threaded dispatcher, so every access holds [handlersLock] (#319). Jobs
    // are cancelled outside the lock.
    private val handlersLock = SynchronizedObject()
    private val handlers = mutableMapOf<PacketCallId, Job>()

    // Every handler job until it completes, with the id of the service that it runs in, also
    // guarded by [handlersLock]. Unlike [handlers] this includes incoming service closes. A
    // cancel frame does not stop those: the caller of a close is often cancelled already, so one
    // directly follows the close, but the service must be closed anyway. Closing the connection
    // does.
    private val runningHandlers = mutableMapOf<Job, String>()

    init {
        startReceiving()
    }

    // ATOMIC, so that a connection whose scope is cancelled before this runs is closed too.
    @OptIn(DelicateCoroutinesApi::class)
    private fun startReceiving() {
        val job = scope.launch(start = CoroutineStart.ATOMIC) {
            try {
                withContext(context) {
                    val hasStarted = withTimeoutOrNull(RECEIVE_LOOP_START_GRACE_MS) {
                        receiveLoopStart.await()
                    } != null
                    if (!hasStarted) {
                        env.logger.warn(
                            "PacketChannel",
                            "startReceiveLoop() was not called within " +
                                "${RECEIVE_LOOP_START_GRACE_MS}ms. " +
                                "Falling back to legacy startup behavior; " +
                                "explicit startup will be required in a future release."
                        )
                    }
                    executeReceive(this)
                    if (!isClosed.value) finishRequests()
                }
            } finally {
                if (!isClosed.value) closeAfterReceiveLoop()
            }
        }
        // The first observer, so that the scope can complete before the others have run. They may
        // be waiting for that.
        synchronized(observersLock) { onCloseObservers.add { job.cancel() } }
    }

    /**
     * Closes after the peer or the scope has ended the connection. The scope does not complete
     * before the services are closed, unless it is cancelled.
     */
    private suspend fun closeAfterReceiveLoop() {
        val isCancelled = !coroutineContext.job.isActive
        val close = launchClose()
        // A cancelled scope completes without waiting, and the services are closed after that.
        if (isCancelled) return
        try {
            close.join()
        } catch (t: CancellationException) {
            // Cancelled while closing. That is either the observer above, or it stops a service
            // that is taking too long.
            if (!synchronized(observersLock) { hasNotifiedObservers }) close.cancel()
            throw t
        }
    }

    /**
     * Closes this connection without the caller waiting. This is not part of [scope], which may
     * be cancelled, and which an observer may be waiting for.
     */
    private fun launchClose(): Job =
        CoroutineScope((scope.coroutineContext + context).minusKey(Job) + DuringClose(closed))
            .launch(start = CoroutineStart.UNDISPATCHED) {
                // Until this, a subclass may not be constructed far enough to be closed.
                withTimeoutOrNull(RECEIVE_LOOP_START_GRACE_MS) { receiveLoopStart.await() }
                try {
                    close()
                } catch (t: Throwable) {
                    env.logger.warn("PacketChannel", "Exception while closing ended connection", t)
                }
            }

    /**
     * Waits for the handlers of requests that were received before the connection ended, then
     * for their responses to be written. The peer may have ended only its own writing and still
     * be reading. [close] does not wait for this.
     */
    private suspend fun finishRequests() {
        while (true) {
            val running = synchronized(handlersLock) { runningHandlers.toMap() }
            if (running.isEmpty()) break
            // A handler that collects a flow of the peer waits for more calls until this.
            earlyCloseLock.withLock {
                serviceChannel.closePeerDrivenExcept(running.values.toSet())
            }
            select { running.keys.forEach { job -> job.onJoin { } } }
        }
        // Nothing to flush. A peer that never read a request would hold this up forever.
        if (!hasAnswered.value) return
        try {
            writer.write { finishOutput() }
        } catch (t: Throwable) {
            env.logger.debug("PacketChannel", "Ignoring failure finishing output", t)
        }
    }

    /**
     * Called when the peer has ended the connection and its requests have been answered, before
     * [close]. A transport that buffers its output waits here until it is written.
     */
    protected open suspend fun finishOutput() = Unit

    private suspend fun executeReceive(coroutineScope: CoroutineScope) {
        val serviceChannel = serviceChannel
        try {
            while (true) {
                val p = receive()
                if (p.cancel) {
                    // Cancel frames carry no payload and resolve to the running handler job
                    // registered under (id, messageId). Client side also receives cancel
                    // frames in the future direction — currently unused but symmetric.
                    cancelHandler(PacketCallId(p.id, p.messageId))
                    continue
                }
                if (p.input && !p.binary) {
                    coroutineScope.launchHandler(p)
                    continue
                }
                coroutineScope.launch {
                    if (p.binary) {
                        val channel = getBinaryChannel(p.id)
                        binaryChannelLock.lock()
                        try {
                            channel.handlePacket(p)
                        } finally {
                            binaryChannelLock.unlock()
                        }
                        removeBinaryChannelIfDone(channel)
                    } else {
                        multiChannel.send(p.messageId, p)
                    }
                }
            }
        } catch (t: Throwable) {
            // Once close() has flipped isClosed, the peer is gone by definition — the read
            // path will see a closed channel and surface IOException ("closed for reading"
            // from PacketUtils.readFields, or framework-equivalent). That's normal teardown,
            // not a failure: downgrade the local log to debug AND close the multiChannel /
            // binaryChannels cleanly so consumers awaiting on them see a normal close
            // instead of a CancellationException wrapping the IOException. Mirrors the
            // close-during-write handling in ksrpc-sockets/InputOutputStreams.copyToAndFlush
            // (#169 / PR #172). #187's PR #188 only quieted the ksrpc-internal log; the
            // CancellationException was still propagating to consumers (konstructor's
            // ScriptManager surfaced it at WARN with the IOException cause attached).
            //
            // Otherwise the peer ended the connection, or the scope was cancelled. Calls that
            // wait for the peer fail here; the rest is closed by [startReceiving].
            withContext(NonCancellable) {
                if (isClosed.value) {
                    env.logger.debug("MultiChannel", "Receive loop ended after close", t)
                    closeBinaryChannels(null)
                    multiChannel.close()
                } else {
                    env.logger.warn("MultiChannel", "Exception in multichannel", t)
                    // A response can be directly followed by the end of the connection.
                    awaitDeliveries(coroutineScope)
                    closeBinaryChannels(t)
                    multiChannel.close(CancellationException("Multi-channel failure", t))
                }
            }
        }
    }

    /** Waits until every packet that was received has reached the call that it belongs to. */
    private suspend fun awaitDeliveries(coroutineScope: CoroutineScope) {
        val running = synchronized(handlersLock) { runningHandlers.keys.toSet() }
        coroutineScope.coroutineContext.job.children
            .filter { it !in running }
            .toList()
            .joinAll()
    }

    private suspend fun closeBinaryChannels(cause: Throwable?) = binaryChannelLock.withLock {
        if (!hasBinaryEnded) {
            hasBinaryEnded = true
            binaryEndCause = cause
        }
        binaryChannels.values.forEach { it.closeWithError(cause) }
    }

    private suspend fun CoroutineScope.launchHandler(p: Packet<T>) {
        val callId = PacketCallId(p.id, p.messageId)
        // Resolved before the handler starts: a handler cancelled before that would never claim
        // its binary channel, and the data sent to it would be kept until the connection closes.
        val callData = getCallData(p)
        // Registered before it starts, because a cancel frame can directly follow the request.
        val handlerJob = launch(start = CoroutineStart.LAZY) {
            try {
                // Strip the channel's Job so the handler coroutine's Job stays
                // the parent — an incoming cancel frame cancels the handler and
                // the cancellation must flow through into serviceChannel.call.
                // The CurrentRpcCallElement is installed centrally in
                // RpcMethod.call via the callId we pass through here.
                // Install WireContextMap from the packet so RpcMethod.call can
                // decode @KsContext bindings into real coroutine-context elements.
                val wireCtx = p.contextMap?.let { WireContextMap(it) }
                val handlerContext = if (wireCtx != null) {
                    context.minusKey(Job) + wireCtx
                } else {
                    context.minusKey(Job)
                }
                val response = withContext(handlerContext) {
                    serviceChannel.call(ChannelId(p.id), p.endpoint, callData, callId)
                }

                closingOnWriteFailure {
                    sendPacket(false, p.id, p.messageId, p.endpoint, response)
                    hasAnswered.value = true
                }
            } finally {
                unregisterHandler(callId)
            }
        }
        synchronized(handlersLock) { runningHandlers[handlerJob] = p.id }
        // If [close] is past cancelling the handlers that it found, it did not see this one.
        if (isClosed.value) handlerJob.cancel(handlerCancellation)
        handlerJob.invokeOnCompletion {
            synchronized(handlersLock) { runningHandlers.remove(handlerJob) }
        }
        if (!p.isServiceClose) registerHandler(callId, handlerJob)
        handlerJob.start()
    }

    /**
     * Runs [block], which sends something that no caller waits for. If it fails because the
     * transport can no longer be written to, such as when the peer closes at that moment, the
     * connection is closed. Thrown here it would be an uncaught exception instead.
     */
    private inline fun closingOnWriteFailure(block: () -> Unit) {
        try {
            block()
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            if (!hasWriteFailed.value) throw t
            env.logger.warn("PacketChannel", "Closing after failed write", t)
            launchClose()
        }
    }

    private fun CoroutineScope.launchSend(block: suspend () -> Unit) = launch {
        closingOnWriteFailure { block() }
    }

    /**
     * Starts the receive loop for this packet channel.
     *
     * Subclasses should call this from their own initialization once their state is ready.
     */
    protected fun startReceiveLoop() {
        receiveLoopStart.complete(Unit)
    }

    private suspend fun CoroutineScope.sendPacket(
        input: Boolean,
        id: String,
        messageId: String,
        endpoint: String,
        response: CallData<T>,
        contextMap: Map<String, String>? = null,
        onSentAfterCancel: suspend () -> Unit = {}
    ) {
        if (response.isBinary) {
            val binaryChannel = randomUuid()
            env.logger.debug(
                "SerializedChannel",
                "Beginning binary packetization for $binaryChannel"
            )
            send(
                Packet(
                    input = input,
                    binary = false,
                    startBinary = true,
                    id = id,
                    messageId = messageId,
                    endpoint = endpoint,
                    data = env.serialization.createCallData(
                        String.serializer(),
                        binaryChannel
                    ).readSerialized(),
                    contextMap = contextMap
                ),
                onSentAfterCancel
            )
            launchSend {
                val binaryData = response.readBinary()
                var id = 0
                val packetMax = maxSize.toInt().coerceAtLeast(1)
                binaryData.transferTo { bytes, offset, length ->
                    if (length <= 0) return@transferTo
                    // Re-chunk the incoming sink buffer into packets bounded by
                    // [maxSize]. The upstream transport guarantees nothing about
                    // per-call sizes, so split here.
                    var remaining = length
                    var cursor = offset
                    while (remaining > 0) {
                        val take = if (remaining > packetMax) packetMax else remaining
                        // Avoid a copy when the chunk is already exactly the right
                        // slice — common for small payloads that fit in one packet.
                        val packet = if (cursor == 0 && take == bytes.size) {
                            bytes
                        } else {
                            bytes.copyOfRange(cursor, cursor + take)
                        }
                        send(
                            Packet(
                                input = input,
                                binary = true,
                                startBinary = false,
                                id = binaryChannel,
                                messageId = id++.toString(),
                                endpoint = endpoint,
                                data = env.serialization.createCallData(
                                    ByteArraySerializer(),
                                    packet
                                ).readSerialized()
                            )
                        )
                        cursor += take
                        remaining -= take
                    }
                }
                send(
                    Packet(
                        input = input,
                        binary = true,
                        startBinary = false,
                        id = binaryChannel,
                        messageId = id.toString(),
                        endpoint = endpoint,
                        data = env.serialization.createCallData(
                            ByteArraySerializer(),
                            ByteArray(0)
                        ).readSerialized()
                    )
                )
                env.logger.debug(
                    "SerializedChannel",
                    "Completed binary packetization for $binaryChannel"
                )
            }
        } else if (response is CallData.Error<T>) {
            // Error frame: errorCode + errorMessage travel in dedicated Packet fields,
            // and the optional typed payload (already wire-encoded as T) rides in the
            // existing data slot. When no payload is attached we send a Unit-encoded
            // placeholder so the wire schema's non-null `data` field stays satisfied;
            // the receiver discriminates on errorCode != null and constructs
            // CallData.Error(..., errorData = null).
            val payload = response.errorData
                ?: env.serialization
                    .createCallData(Unit.serializer(), Unit)
                    .readSerialized()
            send(
                Packet(
                    input = input,
                    binary = false,
                    startBinary = false,
                    id = id,
                    messageId = messageId,
                    endpoint = endpoint,
                    data = payload,
                    errorCode = response.errorCode,
                    errorMessage = response.errorMessage
                )
            )
        } else {
            send(
                Packet(
                    input = input,
                    binary = false,
                    startBinary = false,
                    id = id,
                    messageId = messageId,
                    endpoint = endpoint,
                    data = response.readSerialized(),
                    contextMap = contextMap
                ),
                onSentAfterCancel
            )
        }
    }

    private suspend fun getCallData(packet: Packet<T>): CallData<T> = if (packet.isError) {
        // The payload-less encode path uses a Unit-encoded placeholder in the data slot —
        // we keep it as the errorData T, and the routing-layer decoder (RpcMethod.decodeError)
        // ignores it because no @KsError binding will resolve to Unit. Distinguishing the
        // placeholder from a real payload here would require a separate flag bit; the
        // placeholder is harmless and the cost of always passing it through is one
        // synthetic decode attempt that returns null.
        CallData.Error(
            errorCode = packet.errorCode!!,
            errorMessage = packet.errorMessage ?: "",
            errorData = packet.data
        )
    } else if (packet.startBinary) {
        val callData = CallData.create(packet.data)
        val decoded = env.serialization.decodeCallData(String.serializer(), callData)
        CallData.createBinary(getBinaryData(decoded))
    } else if (packet.binary) {
        error("Unexpected binary packet")
    } else {
        CallData.create(packet.data)
    }

    private suspend fun removeBinaryChannelIfDone(channel: BinaryChannel<T>) {
        if (!channel.isDone) {
            return
        }
        env.logger.debug("SerializedChannel", "Removing complete channel ${channel.id}")
        binaryChannelLock.lock()
        try {
            binaryChannels.remove(channel.id)
        } finally {
            binaryChannelLock.unlock()
        }
    }

    private suspend fun getBinaryChannel(id: String): BinaryChannel<T> {
        binaryChannelLock.lock()
        try {
            return binaryChannels.getOrPut(id) {
                env.logger.info("SerializedChannel", "Creating binary channel $id")
                BinaryChannel(id, env).also {
                    if (hasBinaryEnded) it.closeWithError(binaryEndCause)
                }
            }
        } finally {
            binaryChannelLock.unlock()
        }
    }

    private suspend fun getBinaryData(data: String): RpcBinaryData {
        val binaryChannel = getBinaryChannel(data)
        return binaryChannel.getBinaryData().also {
            removeBinaryChannelIfDone(binaryChannel)
        }
    }

    override suspend fun wrapChannel(channelId: ChannelId): SerializedService<T> {
        env.logger.debug("SerializedChannel", "Wrapping channel ${channelId.id}")
        return SubserviceChannel(this, channelId)
    }

    override suspend fun call(
        channelId: ChannelId,
        endpoint: String,
        data: CallData<T>,
        callId: RpcCallId?
    ): CallData<T> {
        val (messageId, response) = if (endpoint.isEmpty()) {
            // A service close is sent even if its caller is already cancelled.
            withContext(NonCancellable) { multiChannel.allocateReceiveString() }
        } else {
            multiChannel.allocateReceiveString()
        }
        val wireCallId = PacketCallId(channelId.id, messageId)
        env.logger.debug(
            "SerializedChannel",
            "Sending call ${channelId.id}/$endpoint -  $messageId"
        )
        val wireCtx = coroutineContext[WireContextMap]?.values
        val packet = try {
            // A call cancelled before its request starts being written sends nothing, unless it
            // closes a service. Once it has started, the request is finished and then followed
            // by a cancel frame.
            scope.sendPacket(
                true,
                channelId.id,
                messageId,
                endpoint,
                data,
                contextMap = wireCtx,
                onSentAfterCancel = { sendCancel(wireCallId) }
            )
            awaitRequestCancellable(wireCallId, response)
        } catch (t: Throwable) {
            // Cleanup the pending entry, whether the send or the wait failed. The parent may
            // be cancelled, so this must use NonCancellable or Mutex.withLock would
            // immediately rethrow.
            withContext(NonCancellable) {
                multiChannel.cancelPending(messageId)
            }
            throw t
        }
        return getCallData(packet)
    }

    override suspend fun close(id: ChannelId) {
        val serviceChannel = serviceChannel
        serviceChannel.close(id)
        env.logger.info("SerializedChannel", "Closing channel ${id.id}")
        call(id, "", env.serialization.createCallData(Unit.serializer(), Unit), callId = null)
    }

    override suspend fun registerDefault(service: SerializedService<T>) {
        val serviceChannel = serviceChannel
        serviceChannel.registerDefault(service)
    }

    override suspend fun registerHost(service: SerializedService<T>): ChannelId {
        val serviceChannel = serviceChannel
        return serviceChannel.registerHost(service)
    }

    /**
     * Closes the registered services, then runs the [onClose] observers, and returns when both
     * are done. If this connection is already closing, waits for that instead, unless this is
     * called by something that is itself part of closing a connection.
     *
     * Cancelling the caller also cancels what it is waiting for, unless another call has been
     * waiting for longer. If that is a service, the observers still run. If it is an observer,
     * the remaining ones are skipped.
     */
    override suspend fun close() {
        val caller = coroutineContext
        // The call from [launchClose], which gives way to any other.
        val isLaunched = caller[DuringClose]?.closed === closed
        val call = Any()
        val isFirst = synchronized(observersLock) {
            val isFirst = isClosed.compareAndSet(expect = false, update = true)
            if (!isFirst && caller.isDuringClose) return
            if (!isLaunched) waitingCloses.add(call)
            isFirst
        }
        var failure: Throwable? = null
        try {
            if (isFirst) {
                // Separate from the caller, which can be a handler that this cancels.
                CoroutineScope(caller.minusKey(Job) + DuringClose(closed))
                    .launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            runClose()
                        } catch (t: Throwable) {
                            failure = t
                        } finally {
                            closed.complete()
                        }
                    }
            }
            // Joining throws in a cancelled caller even if there is nothing to wait for.
            if (!closed.isCompleted) closed.join()
        } catch (t: CancellationException) {
            val (isNext, isObserver) = synchronized(observersLock) {
                ((waitingCloses.firstOrNull() ?: call) === call) to hasNotifiedObservers
            }
            // A handler of this connection is cancelled by the close itself.
            val isOwnCancellation = generateSequence<Throwable>(t) { it.cause }
                .any { it === handlerCancellation }
            if (isNext && !isOwnCancellation) {
                if (isObserver && !isLaunched) observerCalls.cancel(t) else serviceCloses.cancel(t)
            }
            throw t
        } finally {
            synchronized(observersLock) { waitingCloses.remove(call) }
        }
        failure?.let { throw it }
    }

    private suspend fun runClose() {
        writer.close()
        multiChannel.close()
        val handlerJobs = synchronized(handlersLock) {
            (handlers.values + runningHandlers.keys).also { handlers.clear() }
        }
        handlerJobs.forEach { it.cancel(handlerCancellation) }
        closeBinaryChannels(null)
        try {
            earlyCloseLock.withLock { runCancellable(serviceCloses) { serviceChannel.close() } }
        } finally {
            val observers = synchronized(observersLock) {
                hasNotifiedObservers = true
                onCloseObservers.toList()
            }
            runCancellable(observerCalls) { observers.forEach { it.invoke() } }
        }
    }

    /**
     * Runs [block] so that cancelling [job] cancels it. Unlike with [withContext], it still starts
     * if [job] is cancelled already, so that whatever does not suspend is closed.
     */
    private suspend fun runCancellable(job: Job, block: suspend () -> Unit) =
        CoroutineScope(coroutineContext + job)
            .async(start = CoroutineStart.UNDISPATCHED) { block() }
            .await()

    /** Whether the caller is part of closing a connection, and so must not wait for a close. */
    protected suspend fun isDuringClose(): Boolean = coroutineContext.isDuringClose

    /** Runs [onClose] when the connection closes, or now if it already has. */
    override suspend fun onClose(onClose: suspend () -> Unit) {
        val isLate = synchronized(observersLock) {
            if (!hasNotifiedObservers) onCloseObservers.add(onClose)
            hasNotifiedObservers
        }
        if (isLate) onClose()
    }

    // region CancellationSupport

    override suspend fun sendCancel(callId: RpcCallId) {
        if (callId !is PacketCallId) return
        if (isClosed.value) return
        // Cancel frames carry no payload; we only encode a placeholder Unit because the wire
        // schema requires a non-null `data` of type T. Receivers must not inspect the data
        // field on cancel frames (handled by the early-return in the receive loop).
        val emptyData = env.serialization.createCallData(Unit.serializer(), Unit).readSerialized()
        // Another call's frame may be holding up the queue, and the cancelled caller must not
        // wait for it.
        sendDetached(
            Packet(
                input = true,
                cancel = true,
                id = callId.channelId,
                messageId = callId.messageId,
                endpoint = "",
                data = emptyData
            )
        )
    }

    override fun registerHandler(callId: RpcCallId, job: Job) {
        if (callId !is PacketCallId) return
        synchronized(handlersLock) { handlers[callId] = job }
    }

    override fun unregisterHandler(callId: RpcCallId) {
        if (callId !is PacketCallId) return
        synchronized(handlersLock) { handlers.remove(callId) }
    }

    override fun cancelHandler(callId: RpcCallId, cause: CancellationException?) {
        if (callId !is PacketCallId) return
        synchronized(handlersLock) { handlers.remove(callId) }
            ?.cancel(cause ?: CancellationException("Remote cancellation"))
    }

    // endregion

    /**
     * Bridges inbound binary packets onto the transport-agnostic [RpcBinaryData]
     * surface consumed by `ksrpc-core`. Uses a [Channel] of `ByteArray` chunks
     * rather than a ktor `ByteChannel` so `ksrpc-packets` does not need the
     * ktor-io dependency — the ktor-io adapter now lives in the dedicated
     * `ksrpc-binary-ktor` module.
     */
    private class BinaryChannel<T>(
        val id: String,
        val env: KsrpcEnvironment<T>,
        private val chunks: Channel<ByteArray> = Channel(Channel.UNLIMITED),
        var currentPacket: Int = 0,
        var pending: MutableMap<Int, Packet<T>> = mutableMapOf()
    ) {
        private var hasClosedChannel: Boolean = false
        private var hasGottenChannel: Boolean = false
        val isDone: Boolean
            get() = hasClosedChannel && hasGottenChannel

        suspend fun handlePacket(packet: Packet<T>): Boolean {
            val packetId = packet.messageId.toInt()
            if (packetId != currentPacket) {
                pending[packetId] = packet
                return false
            }

            var nextPacket: Packet<T>? = packet
            while (nextPacket != null) {
                currentPacket++
                val data = env.serialization.decodeCallData(
                    ByteArraySerializer(),
                    CallData.create(nextPacket.data)
                )
                if (data.isEmpty()) {
                    chunks.close()
                    hasClosedChannel = true
                    return true
                }
                chunks.send(data)
                nextPacket = if (pending.isEmpty()) null else pending.remove(currentPacket)
            }
            return false
        }

        fun getBinaryData(): RpcBinaryData {
            hasGottenChannel = true
            return ChannelBinaryData(chunks)
        }

        fun closeWithError(cause: Throwable?) {
            chunks.close(cause)
        }
    }

    /**
     * Adapter that drains a [Channel] of `ByteArray` chunks into the
     * [RpcBinaryData.transferTo] sink.
     */
    private class ChannelBinaryData(private val chunks: Channel<ByteArray>) : RpcBinaryData {
        override suspend fun transferTo(
            sink: suspend (bytes: ByteArray, offset: Int, length: Int) -> Unit
        ) {
            try {
                while (true) {
                    val chunk = chunks.receive()
                    if (chunk.isNotEmpty()) sink(chunk, 0, chunk.size)
                }
            } catch (_: ClosedReceiveChannelException) {
                // Normal end-of-stream.
            }
        }

        override suspend fun toByteArray(): ByteArray {
            val collected = mutableListOf<ByteArray>()
            var total = 0
            try {
                while (true) {
                    val chunk = chunks.receive()
                    if (chunk.isNotEmpty()) {
                        collected.add(chunk)
                        total += chunk.size
                    }
                }
            } catch (_: ClosedReceiveChannelException) {
                // Normal end-of-stream.
            }
            if (collected.size == 1) return collected[0]
            val out = ByteArray(total)
            var pos = 0
            for (chunk in collected) {
                chunk.copyInto(out, pos)
                pos += chunk.size
            }
            return out
        }

        override suspend fun close() {
            chunks.cancel()
        }
    }

    suspend fun send(packet: Packet<T>) = send(packet, onSentAfterCancel = {})

    private suspend fun send(packet: Packet<T>, onSentAfterCancel: suspend () -> Unit) {
        var started = false
        try {
            writer.write(onSentAfterCancel) {
                started = true
                try {
                    sendLocked(packet)
                } catch (t: Throwable) {
                    hasWriteFailed.value = true
                    throw t
                }
            }
        } catch (t: CancellationException) {
            // The caller was cancelled before its turn. A service close is queued instead of
            // dropped, or the service would stay registered until the connection closes.
            if (!started && packet.isServiceClose) sendDetached(packet)
            throw t
        }
    }

    /** Queues [packet] without waiting for it. It is dropped if the connection closes first. */
    private fun sendDetached(packet: Packet<T>) = writer.launchDetached {
        try {
            writer.write { sendLocked(packet) }
        } catch (t: Throwable) {
            env.logger.debug("PacketChannel", "Ignoring failure sending detached packet", t)
        }
    }

    private val Packet<T>.isServiceClose: Boolean
        get() = input && !binary && !cancel && endpoint.isEmpty()

    suspend fun receive(): Packet<T> = receiveLock.withLock {
        receiveLocked()
    }
}
