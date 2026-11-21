// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.util.Log
import com.weartak.plugin.sdk.dittoruntime.DittoRuntimeResultCode
import com.weartak.plugin.sdk.dittoruntime.DittoRuntimeState
import com.weartak.plugin.sdk.dittoruntime.model.DittoRuntimeResultParcel
import com.weartak.plugin.sdk.dittoruntime.model.DittoRuntimeStatusParcel

internal fun interface RuntimeProvisioning {
    fun available(): Boolean
}

internal fun interface GuardedRuntimeFactory {
    fun open(): GuardedRuntimeHandle
}

internal interface GuardedRuntimeHandle {
    fun start(): Boolean
    fun stopWorkersAndJoin(): Boolean
    fun close(): Boolean
}

internal class GuardedRuntime(
    private val factory: GuardedRuntimeFactory?,
    private val provisioning: RuntimeProvisioning?,
    private val recoveryFence: RecoveryFence,
) : TrackerOwnershipRuntime {
    private enum class State { IDLE, STARTING, READY, STOPPING, STOPPED, UNCERTAIN }

    private var state = State.IDLE
    private var handle: GuardedRuntimeHandle? = null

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
    fun start(leaseValid: () -> Boolean): DittoRuntimeResultParcel {
        if (state != State.IDLE) return unavailable()
        val source = provisioning ?: return unavailable()
        val opener = factory ?: return unavailable()
        if (!recoveryFence.isCurrentAttemptDirty() || !leaseValid()) return unavailable()
        val provisioned = try {
            source.available()
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            Log.w(TAG, "Runtime provisioning check failed")
            return unavailable()
        }
        if (!provisioned || state != State.IDLE || !leaseValid()) return unavailable()
        state = State.STARTING
        val opened = try {
            opener.open().also { handle = it }
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            state = State.UNCERTAIN
            Log.w(TAG, "Runtime creation failed; shutdown cannot be proven")
            return error()
        }
        if (state != State.STARTING || !leaseValid()) {
            val alreadyUncertain = state != State.STARTING
            closeHandle(allowClean = !alreadyUncertain)
            return error()
        }
        val started = try {
            opened.start()
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            Log.w(TAG, "Runtime start failed")
            false
        }
        if (state != State.STARTING || !started || !leaseValid()) {
            val alreadyUncertain = state != State.STARTING
            closeHandle(allowClean = !alreadyUncertain)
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
    fun stop(): DittoRuntimeResultParcel {
        if (state != State.READY && state != State.STOPPED) return unavailable()
        return if (stopAndProveStopped()) {
            DittoRuntimeResultParcel(DittoRuntimeResultCode.OK, DittoRuntimeStatusParcel(DittoRuntimeState.STOPPED))
        } else error()
    }

    @Synchronized
    override fun stopAndProveStopped(): Boolean {
        when (state) {
            State.IDLE -> {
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
