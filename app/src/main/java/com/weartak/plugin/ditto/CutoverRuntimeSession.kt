// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.util.Log
import com.weartak.plugin.ditto.lifecycle.DittoSharedKeyProvisioning

/** Inactive WearOS composition. External host retirement is not yet proven. */
internal class CutoverRuntimeSession(
    private val cutover: CutoverBinderCoordinator,
    private val recovery: RecoveryFence,
    private val hydrate: ((GuardedRuntimeHandle) -> Boolean)? = null,
    private val startupAdmission: ((() -> Unit) -> Unit)? = null,
    private val requireStartupAdmission: Boolean = false,
    private val create: (DittoSharedKeyProvisioning) -> GuardedRuntimeHandle,
) {
    enum class State { IDLE, STARTING, ACTIVE, CLOSED, UNCERTAIN }
    data class LocalShutdown(val workersStopped: Boolean, val nativeClosed: Boolean)

    private val lock = Any()
    private var state = State.IDLE
    private var handle: GuardedRuntimeHandle? = null
    private var shutdown: LocalShutdown? = null
    private var hydrated = false

    fun state(): State = synchronized(lock) { state }
    fun localShutdown(): LocalShutdown? = synchronized(lock) { shutdown }

    fun start(): Boolean = start(null)

    fun startIn(session: PluginPreactivation.Session): Boolean = start(session)

    private fun start(session: PluginPreactivation.Session?): Boolean {
        synchronized(lock) {
            check(state == State.IDLE) { "Runtime already attempted" }
            state = State.STARTING
        }
        var dirtyAttempted = false
        var opened: GuardedRuntimeHandle? = null
        var token: AutoCloseable? = null
        try {
            token = cutover.retainCompletedWork()
            val provisioning = synchronized(recovery) {
                check(starting()) { "Runtime recovery unavailable" }
                if (session == null) {
                    check(recovery.canBegin()) { "Runtime recovery unavailable" }
                } else {
                    check(cutover.matches(session) && recovery.isCurrentAttemptDirty()) {
                        "Preactivation recovery unavailable"
                    }
                    dirtyAttempted = true
                }
                val prepared = cutover.prepareRuntime(requireEnabled = true)
                check(starting()) { "Runtime admission closed" }
                if (session == null) {
                    dirtyAttempted = true
                    check(recovery.markDirty()) { "Runtime recovery fence unavailable" }
                }
                prepared
            }
            requireBinding()
            check(!requireStartupAdmission || startupAdmission != null) {
                "Host retirement admission unavailable"
            }
            val admission = startupAdmission
            val admissionCaller = Thread.currentThread()
            val admissionActive = java.util.concurrent.atomic.AtomicBoolean(true)
            var admissionEntered = false
            var admissionFailure: Exception? = null
            var hydratedNow = false
            val startup = {
                check(admissionActive.get() && Thread.currentThread() === admissionCaller && !admissionEntered) {
                    "Host retirement admission unavailable"
                }
                admissionEntered = true
                try {
                    opened = create(provisioning)
                    requireBinding()
                    hydratedNow = hydrate?.invoke(checkNotNull(opened)) ?: false
                    requireBinding()
                    check(checkNotNull(opened).start()) { "Runtime readiness unproven" }
                    requireBinding()
                    synchronized(lock) {
                        check(state == State.STARTING) { "Runtime admission closed" }
                        handle = opened
                        hydrated = hydratedNow
                        state = State.ACTIVE
                    }
                    opened = null
                } catch (error: Exception) {
                    admissionFailure = error
                    throw error
                }
            }
            try {
                if (admission == null) startup() else admission(startup)
            } finally {
                admissionActive.set(false)
            }
            admissionFailure?.let { throw it }
            check(admissionEntered) { "Host retirement admission unavailable" }
            if (!ready()) {
                stop()
                return false
            }
            return true
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            val published = synchronized(lock) {
                val current = handle
                handle = null
                state = if (dirtyAttempted || state != State.STARTING) State.UNCERTAIN else State.IDLE
                current
            }
            opened?.let { closeHandle(it) }
            if (published != null && published !== opened) closeHandle(published)
            throw error
        } finally {
            token?.close()
        }
    }

    /** Local sync readiness only; imported point hydration and promotion remain unproven. */
    fun ready(): Boolean {
        val active = synchronized(lock) { handle?.takeIf { state == State.ACTIVE } } ?: return false
        try {
            cutover.withCompletedBinding { }
            if (!active.locallyReady()) return false
            cutover.withCompletedBinding { }
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            Log.w("DittoCutoverRuntime", "Runtime binding unavailable")
            return false
        }
        return synchronized(lock) { state == State.ACTIVE && handle === active }
    }

    fun dataReady(): Boolean {
        val active = synchronized(lock) { handle?.takeIf { state == State.ACTIVE && hydrated } } ?: return false
        if (!ready()) return false
        return synchronized(lock) { state == State.ACTIVE && hydrated && handle === active }
    }

    /** Local close alone cannot prove host retirement or permit another owner. */
    fun stop(): Boolean {
        val active = synchronized(lock) {
            val current = handle
            handle = null
            hydrated = false
            state = if (state == State.IDLE || state == State.CLOSED) State.CLOSED else State.UNCERTAIN
            current
        }
        if (active != null) closeHandle(active)
        return false
    }

    private fun starting() = synchronized(lock) { state == State.STARTING }

    private fun requireBinding() {
        check(starting()) { "Runtime admission closed" }
        cutover.withCompletedBinding { }
        check(starting()) { "Runtime admission closed" }
    }

    private fun closeHandle(active: GuardedRuntimeHandle) {
        val stopped = try {
            active.stopWorkersAndJoin()
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            Log.w("DittoCutoverRuntime", "Runtime worker shutdown failed")
            false
        }
        val closed = try {
            active.close()
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            Log.w("DittoCutoverRuntime", "Runtime close failed")
            false
        }
        synchronized(lock) { shutdown = LocalShutdown(stopped, closed) }
    }
}
