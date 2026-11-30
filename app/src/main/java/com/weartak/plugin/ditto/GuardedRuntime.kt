// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.util.Log
import com.weartak.plugin.ditto.document.InvalidPliException
import com.weartak.plugin.sdk.dittoruntime.DittoRuntimeResultCode
import com.weartak.plugin.sdk.dittoruntime.DittoRuntimeState
import com.weartak.plugin.sdk.dittoruntime.model.DittoRuntimeResultParcel
import com.weartak.plugin.sdk.dittoruntime.model.DittoRuntimeStatusParcel

internal fun interface RuntimeProvisioning {
    // Read-only: recheck the captured lease before and after every outbound read.
    fun prepare(lease: TrackerDittoOwnership.LeaseSnapshot): PreparedRuntime?
}

internal interface PreparedRuntime {
    fun valid(): Boolean
}

internal object UnspecifiedRuntimeInputs : PreparedRuntime {
    override fun valid() = true
}

internal fun interface GuardedRuntimeFactory {
    fun open(prepared: PreparedRuntime): GuardedRuntimeHandle
}

internal interface GuardedRuntimeHandle {
    fun start(): Boolean
    fun locallyReady(): Boolean = false
    fun stopWorkersAndJoin(): Boolean
    fun close(): Boolean
}

internal interface GuardedPliRuntimeHandle : GuardedRuntimeHandle {
    fun publishPli(xml: String, leaseValid: () -> Boolean): Boolean
}

internal class GuardedRuntime(
    private val factory: GuardedRuntimeFactory?,
    private val provisioning: RuntimeProvisioning?,
    private val recoveryFence: RecoveryFence,
) : TrackerOwnershipRuntime {
    private enum class State { IDLE, PREPARING, STARTING, READY, STOPPING, STOPPED, UNCERTAIN }

    private var state = State.IDLE
    private var handle: GuardedRuntimeHandle? = null

    /** Immutable production wiring cannot open a legacy runtime, even through a new lease. */
    internal fun isPermanentlyInert(): Boolean = factory == null && provisioning == null

    @Synchronized
    override fun canAcquireLease() =
        factory != null && provisioning != null && state == State.IDLE && recoveryFence.canBegin()

    @Synchronized
    override fun prepareLease(): Boolean = canAcquireLease() && recoveryFence.markDirty()

    @Synchronized
    override fun canCompleteLease(): Boolean =
        state == State.IDLE && recoveryFence.isCurrentAttemptDirty()

    @Synchronized
    override fun abortAcquisition(): Boolean = stopAndProveStopped()

    @Synchronized
    fun beginPreparation(leaseValid: () -> Boolean): RuntimeProvisioning? {
        if (state != State.IDLE || factory == null || !recoveryFence.isCurrentAttemptDirty() || !leaseValid()) return null
        val source = provisioning ?: return null
        state = State.PREPARING
        return source
    }

    @Synchronized
    fun finishPreparation(prepared: PreparedRuntime?, failed: Boolean, leaseValid: () -> Boolean): DittoRuntimeResultParcel {
        if (state != State.PREPARING || !leaseValid()) return unavailable()
        if (prepared == null || failed || !prepared.valid()) {
            state = State.IDLE
            return if (failed) error() else unavailable()
        }
        val opener = factory ?: return unavailable()
        state = State.STARTING
        val opened = try {
            opener.open(prepared).also { handle = it }
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            state = State.UNCERTAIN
            Log.w(TAG, "Runtime creation failed; shutdown cannot be proven")
            return error()
        }
        if (state != State.STARTING || !leaseValid() || !prepared.valid()) {
            val alreadyUncertain = state != State.STARTING
            closeHandle(allowClean = !alreadyUncertain && leaseValid())
            return error()
        }
        val started = try {
            opened.start()
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            Log.w(TAG, "Runtime start failed")
            false
        }
        if (state != State.STARTING || !started || !leaseValid() || !prepared.valid()) {
            val alreadyUncertain = state != State.STARTING
            closeHandle(allowClean = !alreadyUncertain && leaseValid())
            return error()
        }
        state = State.READY
        return DittoRuntimeResultParcel(
            DittoRuntimeResultCode.OK,
            DittoRuntimeStatusParcel(DittoRuntimeState.READY),
        )
    }

    @Synchronized
    fun status() = if (state == State.READY) {
        DittoRuntimeResultParcel(DittoRuntimeResultCode.OK, DittoRuntimeStatusParcel(DittoRuntimeState.READY))
    } else {
        unavailable()
    }

    @Synchronized
    fun publishPli(xml: String?, leaseValid: () -> Boolean): DittoRuntimeResultParcel {
        if (state != State.READY || !leaseValid()) return unavailable()
        val active = handle as? GuardedPliRuntimeHandle ?: return unavailable()
        if (xml == null) return DittoRuntimeResultParcel(DittoRuntimeResultCode.INVALID_ARGUMENT, null)
        return try {
            if (active.publishPli(xml, leaseValid)) {
                DittoRuntimeResultParcel(DittoRuntimeResultCode.OK, null)
            } else {
                unavailable()
            }
        } catch (_: InvalidPliException) {
            DittoRuntimeResultParcel(DittoRuntimeResultCode.INVALID_ARGUMENT, null)
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            Log.w(TAG, "PLI publication failed")
            error()
        }
    }

    @Synchronized
    fun stop(): DittoRuntimeResultParcel {
        if (state != State.READY && state != State.STOPPED) return unavailable()
        return if (stopAndProveStopped()) {
            DittoRuntimeResultParcel(DittoRuntimeResultCode.OK, DittoRuntimeStatusParcel(DittoRuntimeState.STOPPED))
        } else error()
    }

    @Synchronized
    override fun stopAndProveStopped(): Boolean {
        when (state) {
            State.IDLE, State.PREPARING -> {
                val clean = recoveryFence.markCleanAfterLocalShutdown()
                state = if (clean) State.STOPPED else State.UNCERTAIN
                return clean
            }
            State.STOPPED -> return true
            State.STARTING, State.STOPPING, State.UNCERTAIN -> {
                state = State.UNCERTAIN
                return false
            }
            State.READY -> Unit
        }
        return closeHandle()
    }

    private fun closeHandle(allowClean: Boolean = true): Boolean {
        state = State.STOPPING
        val active = handle ?: run {
            state = State.UNCERTAIN
            return false
        }
        val stopped = try {
            active.stopWorkersAndJoin()
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            Log.w(TAG, "Runtime worker shutdown failed")
            false
        }
        val closed = try {
            active.close()
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            Log.w(TAG, "Runtime close failed")
            false
        }
        val clean = allowClean && stopped && closed && recoveryFence.markCleanAfterLocalShutdown()
        state = if (clean) State.STOPPED else State.UNCERTAIN
        return state == State.STOPPED
    }

    private fun unavailable() = DittoRuntimeResultParcel(DittoRuntimeResultCode.NOT_READY, null)
    private fun error() = DittoRuntimeResultParcel(DittoRuntimeResultCode.INTERNAL_ERROR, null)

    companion object {
        private const val TAG = "GuardedDittoRuntime"
    }
}
