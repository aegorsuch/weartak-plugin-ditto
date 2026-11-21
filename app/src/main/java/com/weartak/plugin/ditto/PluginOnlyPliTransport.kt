// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.os.Binder
import android.util.Log
import com.weartak.plugin.sdk.transport.TransportContract
import com.weartak.plugin.sdk.transport.TransportDeliveryStage
import com.weartak.plugin.sdk.transport.TransportPayloadKind
import com.weartak.plugin.sdk.transport.TransportResultCode
import com.weartak.plugin.sdk.transport.TransportSession
import com.weartak.plugin.sdk.transport.TransportValidator
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportCallbackV1
import com.weartak.plugin.sdk.transport.aidl.IPluginTransportHostV1
import com.weartak.plugin.sdk.transport.model.TransportCapabilitiesParcel
import com.weartak.plugin.sdk.transport.model.TransportDeliveryParcel
import com.weartak.plugin.sdk.transport.model.TransportResultParcel
import com.weartak.plugin.sdk.transport.model.TransportSendRequestParcel
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

internal class PluginOnlyPliTransport(
    private val host: IPluginTransportHostV1,
    private val hostUid: Int,
    private val trusted: () -> Boolean,
    private val connectionValid: () -> Boolean,
    private val publish: (String, () -> Boolean) -> Unit,
    private val failed: () -> Unit,
    private val executor: ExecutorService = Executors.newSingleThreadExecutor {
        Thread(it, "ditto-pli-transport").apply { isDaemon = true }
    },
    private val now: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    private val lock = Any()
    private var closed = false
    private var registrationAttempted = false
    private var drainUncertain = false
    private var unregistered = false
    private var session: TransportSession? = null
    private var pending: Pending? = null

    private class Pending(val request: TransportSendRequestParcel) {
        var executing = false
        var cancelled = false
    }

    private val capabilities = TransportCapabilitiesParcel(
        version = TransportContract.VERSION,
        outboundPayloadKinds = listOf(TransportPayloadKind.COT_XML_UTF8),
        inboundPayloadKinds = emptyList(),
        channelIds = listOf(CHANNEL),
        maxPayloadBytes = TransportContract.MAX_PAYLOAD_BYTES,
        maxPendingMessages = 1,
        runtimeAvailable = true,
        deviceReceipts = false,
        recipientReceipts = false,
    )

    val callback = object : IPluginTransportCallbackV1.Stub() {
        override fun sendMessage(request: TransportSendRequestParcel?): TransportResultParcel {
            if (!authorized()) return result(TransportResultCode.UNAUTHORIZED)
            if (request == null) return result(TransportResultCode.INVALID_REQUEST)
            val deadlineError = deadlineError(request.deadlineEpochMillis)
            if (deadlineError != null) return result(deadlineError)
            if (request.message.payload.size > TransportContract.MAX_PAYLOAD_BYTES) {
                return result(TransportResultCode.INVALID_REQUEST)
            }
            val snapshot = request.copy(message = request.message.copy(payload = request.message.payload.copyOf()))
            lateinit var item: Pending
            val rejection = synchronized(lock) {
                val active = session ?: return result(TransportResultCode.INACTIVE_SESSION)
                if (closed || !connectionValid()) return result(TransportResultCode.INACTIVE_SESSION)
                if (pending != null) return result(TransportResultCode.LIMIT_EXCEEDED)
                val admission = active.admitInbound(
                    snapshot.sessionId, snapshot.channelId, snapshot.message, Binder.getCallingUid(),
                )
                if (admission.code != TransportResultCode.ACCEPTED) {
                    admission
                } else {
                    item = Pending(snapshot).also { pending = it }
                    null
                }
            }
            if (rejection != null) {
                if (rejection.code == TransportResultCode.LIMIT_EXCEEDED) fail()
                return rejection
            }
            try {
                executor.execute { process(item) }
            } catch (_: RejectedExecutionException) {
                synchronized(lock) { if (pending === item) pending = null }
                fail()
                return result(TransportResultCode.UNAVAILABLE)
            }
            return result(TransportResultCode.ACCEPTED, request.sessionId)
        }

        override fun cancelMessage(sessionId: String?, messageId: String?): TransportResultParcel {
            if (!authorized()) return result(TransportResultCode.UNAUTHORIZED)
            synchronized(lock) {
                val active = session ?: return result(TransportResultCode.INACTIVE_SESSION)
                if (closed || sessionId != active.sessionId || !connectionValid()) {
                    return result(TransportResultCode.INACTIVE_SESSION)
                }
                val item = pending
                if (item == null || item.request.message.messageId != messageId) {
                    return result(TransportResultCode.UNKNOWN_MESSAGE)
                }
                if (item.executing) return result(TransportResultCode.UNAVAILABLE)
                item.cancelled = true
                return result(TransportResultCode.ACCEPTED, active.sessionId)
            }
        }

        override fun onSessionClosed(sessionId: String?, reason: Int) {
            if (!authorized()) return
            val matches = synchronized(lock) {
                !closed && (session?.sessionId == sessionId ||
                    (registrationAttempted && session == null))
            }
            if (matches) fail()
        }
    }

    fun register() {
        synchronized(lock) {
            check(!closed && !registrationAttempted)
            registrationAttempted = true
        }
        val calls = BoundedSdkCalls(5_000)
        try {
            check(connectionValid() && trusted())
            val response = calls.invoke { host.registerTransport(capabilities, callback) }
            val id = response.sessionId
            check(response.code == TransportResultCode.ACCEPTED && id != null && TransportValidator.id(id))
            val localCapabilities = capabilities.copy(
                outboundPayloadKinds = emptyList(),
                inboundPayloadKinds = listOf(TransportPayloadKind.COT_XML_UTF8),
            )
            synchronized(lock) {
                check(!closed && connectionValid())
                session = TransportSession(id, hostUid, localCapabilities, now)
            }
        } catch (error: Exception) {
            synchronized(lock) { drainUncertain = true }
            throw error
        } finally {
            calls.shutdown()
        }
    }

    private fun process(item: Pending) {
        try {
            val shouldPublish = synchronized(lock) {
                check(!closed && pending === item && session?.sessionId == item.request.sessionId && connectionValid())
                if (item.cancelled) false else {
                    check(deadlineError(item.request.deadlineEpochMillis) == null)
                    item.executing = true
                    true
                }
            }
            if (shouldPublish) {
                val decoder = Charsets.UTF_8.newDecoder()
                val xml = decoder.decode(java.nio.ByteBuffer.wrap(item.request.message.payload)).toString()
                publish(xml) {
                    trusted() && synchronized(lock) {
                        !closed && pending === item && item.executing &&
                            session?.sessionId == item.request.sessionId && connectionValid() &&
                            deadlineError(item.request.deadlineEpochMillis) == null
                    }
                }
            }
            val active = synchronized(lock) {
                check(!closed && pending === item && session?.sessionId == item.request.sessionId && connectionValid())
                check(deadlineError(item.request.deadlineEpochMillis) == null)
                checkNotNull(session)
            }
            val stage = if (shouldPublish) TransportDeliveryStage.CHANNEL_SUBMITTED else TransportDeliveryStage.CANCELLED
            val calls = BoundedSdkCalls(5_000)
            try {
                val receipt = calls.invoke {
                    host.reportDelivery(
                        active.sessionId,
                        TransportDeliveryParcel(item.request.message.messageId, CHANNEL, 1, stage),
                    )
                }
                check(receipt.code == TransportResultCode.ACCEPTED)
            } finally {
                calls.shutdown()
            }
            synchronized(lock) { if (pending === item) pending = null }
        } catch (error: Exception) {
            synchronized(lock) { drainUncertain = true }
            if (error is InterruptedException) Thread.currentThread().interrupt()
            Log.w(TAG, "PLI transport failed; reconnect required")
            fail()
        }
    }

    private fun authorized(): Boolean =
        Binder.getCallingUid() == hostUid && trusted() && connectionValid()

    private fun deadlineError(deadline: Long): Int? {
        val current = now()
        if (current < 0) return TransportResultCode.UNAVAILABLE
        if (deadline <= current) return TransportResultCode.EXPIRED
        if (deadline - current > TransportContract.MAX_DEADLINE_MS) return TransportResultCode.INVALID_REQUEST
        return null
    }

    private fun fail() {
        close()
        failed()
    }

    override fun close() {
        val sessionId = synchronized(lock) {
            if (closed) return
            closed = true
            val id = session?.sessionId
            if (registrationAttempted && id == null) drainUncertain = true
            if (!registrationAttempted) unregistered = true
            session?.close()
            session = null
            pending = null
            id
        }
        if (sessionId != null) {
            try {
                executor.execute {
                    val calls = BoundedSdkCalls(5_000)
                    try {
                        val result = calls.invoke { host.unregisterTransport(sessionId) }
                        synchronized(lock) {
                            if (result.code == TransportResultCode.ACCEPTED) unregistered = true
                            else {
                                drainUncertain = true
                                Log.w(TAG, "PLI transport unregister rejected")
                            }
                        }
                    } catch (error: Exception) {
                        synchronized(lock) { drainUncertain = true }
                        if (error is InterruptedException) Thread.currentThread().interrupt()
                        Log.w(TAG, "PLI transport unregister failed")
                    } finally {
                        calls.shutdown()
                    }
                }
            } catch (_: RejectedExecutionException) {
                synchronized(lock) { drainUncertain = true }
                Log.w(TAG, "PLI transport unregister could not be scheduled")
            }
        }
        executor.shutdown()
    }

    fun awaitClosed(timeoutMillis: Long): Boolean {
        require(timeoutMillis > 0)
        val terminated = try {
            executor.awaitTermination(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
        return terminated && synchronized(lock) { closed && unregistered && !drainUncertain }
    }

    private fun result(code: Int, sessionId: String? = null) =
        TransportResultParcel(code, sessionId, null)

    companion object {
        const val CHANNEL = "ditto-pli-v1"
        private const val TAG = "DittoPluginOnlyPli"
    }
}
