// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.os.Binder
import android.util.Log
import com.weartak.plugin.ditto.lifecycle.HostCotRejectedException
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
import com.weartak.plugin.sdk.transport.model.TransportMessageParcel
import com.weartak.plugin.sdk.transport.model.TransportResultParcel
import com.weartak.plugin.sdk.transport.model.TransportSendRequestParcel
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.UUID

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
    private val publishHostCot: ((String, String?, String?, () -> Boolean) -> Unit)? = null,
) : AutoCloseable {
    private val lock = Any()
    private var closed = false
    private var registrationAttempted = false
    private var drainUncertain = false
    private var unregistered = false
    private var registrationCalls: BoundedSdkCalls? = null
    private var session: TransportSession? = null
    private var pending: Pending? = null

    private class Pending(val request: TransportSendRequestParcel) {
        var executing = false
        var cancelled = false
        var effectStarted = false
        var retiredBeforeEffect = false
    }

    private val capabilities = TransportCapabilitiesParcel(
        version = TransportContract.VERSION,
        outboundPayloadKinds = listOf(TransportPayloadKind.COT_XML_UTF8),
        inboundPayloadKinds = listOf(TransportPayloadKind.COT_XML_UTF8),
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
                val harmlessRetirement = synchronized(lock) {
                    if (closed && !item.effectStarted) {
                        item.cancelled = true
                        item.retiredBeforeEffect = true
                        if (pending === item) pending = null
                        true
                    } else {
                        if (pending === item) pending = null
                        false
                    }
                }
                if (!harmlessRetirement) fail()
                return result(TransportResultCode.UNAVAILABLE)
            }
            return result(TransportResultCode.ACCEPTED, request.sessionId)
        }

        override fun cancelMessage(sessionId: String?, messageId: String?): TransportResultParcel {
            if (Binder.getCallingUid() != hostUid || !trusted()) return result(TransportResultCode.UNAUTHORIZED)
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
                    (registrationAttempted && session == null)) && connectionValid()
            }
            if (matches) fail()
        }
    }

    fun register(): String {
        synchronized(lock) {
            check(!closed && !registrationAttempted)
            registrationAttempted = true
        }
        val calls = BoundedSdkCalls(5_000)
        synchronized(lock) { registrationCalls = calls }
        val id = try {
            check(connectionValid() && trusted())
            val response = calls.invoke { host.registerTransport(capabilities, callback) }
            val id = response.sessionId
            check(response.code == TransportResultCode.ACCEPTED && id != null && TransportValidator.id(id))
            val installed = synchronized(lock) {
                if (closed || !connectionValid()) false
                else {
                    session = TransportSession(id, hostUid, capabilities, now)
                    true
                }
            }
            if (!installed) {
                unregisterUnclaimedSession(id)
                throw IllegalStateException("Transport session no longer active")
            }
            id
        } catch (error: Exception) {
            synchronized(lock) { if (!unregistered) drainUncertain = true }
            throw error
        } finally {
            calls.shutdown()
        }
        return id
    }

    private fun unregisterUnclaimedSession(sessionId: String) {
        val calls = BoundedSdkCalls(5_000)
        try {
            val result = calls.invoke { host.unregisterTransport(sessionId) }
            check(result.code == TransportResultCode.ACCEPTED) { "Unclaimed transport session cleanup failed" }
            synchronized(lock) {
                unregistered = true
                drainUncertain = false
            }
        } catch (error: Exception) {
            synchronized(lock) { drainUncertain = true }
            if (error is InterruptedException) Thread.currentThread().interrupt()
            throw error
        } finally {
            calls.shutdown()
        }
    }

    /** Returns true only when the host accepted the document for this session; false when it declined it. */
    fun sendCot(
        xml: String,
        senderUid: String,
        senderCallsign: String,
        externalId: String,
        sentAtEpochMillis: Long,
        valid: () -> Boolean,
    ): Boolean {
        require(senderUid.isNotBlank() && senderCallsign.isNotBlank() && externalId.isNotBlank())
        val active = synchronized(lock) {
            check(!closed && connectionValid() && valid()) { "Inactive transport session" }
            checkNotNull(session) { "Transport session unavailable" }
        }
        val bytes = xml.toByteArray(Charsets.UTF_8)
        require(bytes.isNotEmpty() && bytes.size <= TransportContract.MAX_PAYLOAD_BYTES) {
            "Invalid CoT payload"
        }
        val message = TransportMessageParcel(
            UUID.randomUUID().toString(),
            TransportPayloadKind.COT_XML_UTF8,
            bytes,
            senderUid,
            null,
            senderCallsign,
            null,
            externalId,
            sentAtEpochMillis,
        )
        val calls = BoundedSdkCalls(5_000)
        try {
            val result = calls.invoke {
                check(connectionValid() && valid())
                host.receiveMessage(active.sessionId, CHANNEL, message)
            }
            // Host declined this document after its auth/session checks (ignored or unsupported CoT, channel or kind).
            // Not a delivery or session-health claim; later calls still re-check the session, other codes fence it.
            if (result.code == TransportResultCode.UNSUPPORTED) {
                Log.w(TAG, "Host declined Ditto CoT: code=${result.code}")
                return false
            }
            if (result.code != TransportResultCode.ACCEPTED || result.sessionId != active.sessionId) {
                Log.w(TAG, "CoT dispatch rejected: code=${result.code} " +
                    "session=${if (result.sessionId == active.sessionId) "match" else "mismatch"}")
                throw IllegalStateException("CoT dispatch unavailable")
            }
            return true
        } finally {
            calls.shutdown()
        }
    }

    private fun process(item: Pending) {
        var reportAttempted = false
        var effectCompleted = false
        try {
            val shouldPublish = synchronized(lock) {
                if (item.retiredBeforeEffect) return@synchronized false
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
                val mayPublish = synchronized(lock) {
                    if (item.retiredBeforeEffect) false else {
                        check(!closed && pending === item && connectionValid())
                        item.effectStarted = true
                        true
                    }
                }
                if (!mayPublish) return
                val valid = {
                    trusted() && synchronized(lock) {
                        !closed && pending === item && item.executing &&
                            session?.sessionId == item.request.sessionId && connectionValid() &&
                            deadlineError(item.request.deadlineEpochMillis) == null
                    }
                }
                val hostCot = publishHostCot
                if (hostCot == null) publish(xml, valid)
                else hostCot(xml, item.request.message.senderUid, item.request.message.senderCallsign, valid)
                effectCompleted = true
            }
            synchronized(lock) {
                check(!closed && pending === item && session?.sessionId == item.request.sessionId && connectionValid())
                check(deadlineError(item.request.deadlineEpochMillis) == null)
            }
            val stage = if (shouldPublish) TransportDeliveryStage.CHANNEL_SUBMITTED else TransportDeliveryStage.CANCELLED
            reportAttempted = true
            reportDelivery(item, stage)
            synchronized(lock) { if (pending === item) pending = null }
        } catch (error: Exception) {
            val harmlessRetirement = synchronized(lock) {
                item.retiredBeforeEffect && !item.effectStarted
            }
            if (harmlessRetirement) return
            if (error is HostCotRejectedException && !effectCompleted && !reportAttempted && declineBeforeEffect(item, error)) {
                return
            }
            val completedRetirement = synchronized(lock) {
                closed && item.effectStarted && effectCompleted
            }
            if (completedRetirement) {
                synchronized(lock) { if (pending === item) pending = null }
                return
            }
            if (!reportAttempted) {
                try {
                    reportDelivery(item, TransportDeliveryStage.FAILED)
                } catch (reportError: Exception) {
                    error.addSuppressed(reportError)
                    Log.w(TAG, "Transport failure report unavailable")
                }
            }
            synchronized(lock) { drainUncertain = true }
            if (error is InterruptedException) Thread.currentThread().interrupt()
            Log.w(TAG, "PLI transport failed; reconnect required: ${error.javaClass.simpleName}")
            fail()
        }
    }

    /**
     * Validation refused the host document before any write, so the session stays healthy. V1 has no
     * "not applied" stage; FAILED remains ambiguous to the host. Any report problem falls back to fencing.
     */
    private fun declineBeforeEffect(item: Pending, error: HostCotRejectedException): Boolean {
        Log.w(TAG, "Host CoT rejected before effect: stage=${error.stage} " +
            "cause=${error.cause?.javaClass?.simpleName}")
        try {
            reportDelivery(item, TransportDeliveryStage.FAILED)
        } catch (reportError: Exception) {
            error.addSuppressed(reportError)
            if (reportError is InterruptedException) Thread.currentThread().interrupt()
            return false
        }
        synchronized(lock) { if (pending === item) pending = null }
        return true
    }

    /**
     * Every V1 stage reported here is terminal. The host frees its single pending slot inside this call and may
     * dispatch the next message before it returns, so the local slot is released before reporting.
     */
    private fun reportDelivery(item: Pending, stage: Int) {
        val active = synchronized(lock) {
            val current = session
            if (closed || pending !== item || current?.sessionId != item.request.sessionId ||
                !connectionValid()
            ) null else {
                pending = null
                current
            }
        } ?: return
        val calls = BoundedSdkCalls(5_000)
        try {
            val result = calls.invoke {
                host.reportDelivery(
                    active.sessionId,
                    TransportDeliveryParcel(item.request.message.messageId, CHANNEL, 1, stage),
                )
            }
            check(result.code == TransportResultCode.ACCEPTED)
        } finally {
            calls.shutdown()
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
        val notify = synchronized(lock) { !closed } && connectionValid()
        close()
        if (notify) failed()
    }

    override fun close() {
        val sessionId = synchronized(lock) {
            if (closed) return
            closed = true
            val id = session?.sessionId
            if (registrationAttempted && id == null && !unregistered) drainUncertain = true
            if (!registrationAttempted) unregistered = true
            pending?.let {
                if (!it.effectStarted) {
                    it.cancelled = true
                    it.retiredBeforeEffect = true
                }
            }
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

    fun awaitSessionClosed(timeoutMillis: Long): Boolean {
        require(timeoutMillis > 0)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        val terminated = try {
            executor.awaitTermination(remainingMillis(deadline), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
        if (!terminated) return false
        val calls = synchronized(lock) { registrationCalls }
        if (calls != null && !calls.awaitTerminated(remainingMillis(deadline))) return false
        return synchronized(lock) { closed && unregistered && !drainUncertain }
    }

    fun awaitLocalDrain(timeoutMillis: Long): Boolean {
        require(timeoutMillis > 0)
        val terminated = try {
            executor.awaitTermination(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
        return terminated && synchronized(lock) { closed }
    }

    private fun result(code: Int, sessionId: String? = null) =
        TransportResultParcel(code, sessionId, null)

    private fun remainingMillis(deadlineNanos: Long): Long =
        maxOf(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()))

    companion object {
        const val CHANNEL = "ditto-v1"
        private const val TAG = "DittoPluginOnlyPli"
    }
}
