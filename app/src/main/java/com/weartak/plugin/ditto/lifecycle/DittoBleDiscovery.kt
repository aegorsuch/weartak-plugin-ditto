// SPDX-License-Identifier: GPL-3.0-only
// Adapted from WearTAK core DittoBleDiscovery.kt at b7fc59ebe740dc78d63ddff54be7f69e94d13e48.
package com.weartak.plugin.ditto.lifecycle

import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal enum class BleDiscoveryReason {
    STARTUP, GATED, CLOSED, RETRY, RADIO_ON, RADIO_OFF, BLE_LINK_LOST, ENABLE_FAILED, STOP_FAILED,
    WINDOW_EXPIRED, NO_LINK_TIMEOUT, PRESENCE, RETRY_NOW,
}

internal enum class BleDiscoveryAction { START, STOP, BACKOFF }

/** Anonymous transition: counts, reasons and timings only, never peer identity. */
internal data class BleDiscoveryRecord(
    val action: BleDiscoveryAction,
    val reason: BleDiscoveryReason,
    val bleConnections: Int,
    val radioAvailable: Boolean,
    val delayMs: Long = 0L,
    val backoffLevel: Int = 0,
)

/**
 * Legacy Core bounded BLE discovery: Ditto's BLE transport starts disabled and is enabled only in
 * [WINDOW_MS] windows while no direct BLE link exists, with jittered idle retries of nominal 30/60/90/120 s.
 * It stays enabled while a direct BLE link exists. Zero direct links for [NO_LINK_BUDGET_MS] of eligible
 * discovery stops automatic recovery until a direct link, an explicit [retryNow], or a new session.
 * Adapter OFF, missing Bluetooth permissions, gates and close cancel all work. A rejected config write
 * never updates state and is retried on the same ladder. Unlike Core, the budget is not persisted: the
 * plugin has no Retry-now UI, so each runtime session starts a fresh budget.
 */
internal class DittoBleDiscovery(
    private val scope: CoroutineScope,
    private val setEnabled: (Boolean) -> Boolean,
    private val record: (BleDiscoveryRecord) -> Unit,
    private val elapsedClock: () -> Long,
    private val jitter: () -> Double = { Random.nextDouble() },
) : AutoCloseable {
    private enum class Timer { WINDOW, RETRY, STOP }

    private var allowed = false
    private var radioAvailable = true
    private var closed = false
    private var enabled = false
    private var timedOut = false
    private var bleConnections = 0
    private var topology: Set<String>? = null
    private var timer: Job? = null
    private var timerKind: Timer? = null
    private var generation = 0L
    private var topologyNotBefore = Long.MIN_VALUE
    private var retryLevel = 0
    private var budgetUsedMs = 0L
    private var budgetSince: Long? = null
    private var budgetJob: Job? = null
    private var budgetGeneration = 0L

    private val eligible get() = !closed && allowed && radioAvailable
    private val active get() = eligible && !timedOut

    @Synchronized
    fun isEnabled(): Boolean = enabled

    @Synchronized
    fun setAllowed(value: Boolean) {
        if (closed || allowed == value) return
        allowed = value
        if (value) request(BleDiscoveryReason.STARTUP) else disable(BleDiscoveryReason.GATED)
        updateBudget()
    }

    /** Adapter ON plus runtime Bluetooth permissions; false cancels all discovery work. */
    @Synchronized
    fun setRadioAvailable(value: Boolean) {
        if (closed || radioAvailable == value) return
        radioAvailable = value
        if (value) request(BleDiscoveryReason.RADIO_ON) else disable(BleDiscoveryReason.RADIO_OFF)
        updateBudget()
    }

    /** Explicit user action (for example a new Bluetooth permission grant): fresh budget and window. */
    @Synchronized
    fun retryNow() {
        if (closed) return
        resetBudget()
        retryLevel = 0
        if (eligible) {
            if (timerKind == Timer.WINDOW) cancelTimer()
            open(BleDiscoveryReason.RETRY_NOW)
        }
        updateBudget()
    }

    @Synchronized
    fun request(reason: BleDiscoveryReason) {
        if (!active) return
        if (reason == BleDiscoveryReason.PRESENCE && !enabled && elapsedClock() < topologyNotBefore) return
        if (reason in RESETTING) retryLevel = 0
        open(reason)
    }

    @Synchronized
    fun peersChanged(connections: Set<String>, localBleConnections: Int) {
        if (closed) return
        val previous = topology
        val previousBle = bleConnections
        topology = connections
        bleConnections = localBleConnections
        if (bleConnections > 0 && (previousBle == 0 || timedOut)) resetBudget()
        when {
            bleConnections > 0 -> if (eligible) {
                if (timerKind != null) cancelTimer()
                retryLevel = 0
                open(BleDiscoveryReason.PRESENCE)
            }
            previousBle > 0 -> request(BleDiscoveryReason.BLE_LINK_LOST)
            previous != null && previous != connections -> request(BleDiscoveryReason.PRESENCE)
        }
        updateBudget()
    }

    private fun resetBudget() {
        budgetGeneration++
        budgetJob?.cancel()
        budgetJob = null
        budgetSince = null
        budgetUsedMs = 0L
        timedOut = false
    }

    /** Budget is consumed only while discovery is active with zero direct BLE links; ineligibility freezes it. */
    private fun updateBudget() {
        val counting = active && bleConnections == 0
        val since = budgetSince
        if (counting && since == null) {
            budgetSince = elapsedClock()
            val current = ++budgetGeneration
            val remaining = (NO_LINK_BUDGET_MS - budgetUsedMs).coerceAtLeast(0L)
            budgetJob = scope.launch {
                delay(remaining)
                budgetExpired(current)
            }
        } else if (!counting && since != null) {
            budgetUsedMs += (elapsedClock() - since).coerceAtLeast(0L)
            budgetSince = null
            budgetGeneration++
            budgetJob?.cancel()
            budgetJob = null
        }
    }

    @Synchronized
    private fun budgetExpired(current: Long) {
        if (closed || current != budgetGeneration) return
        budgetJob = null
        budgetSince = null
        budgetUsedMs = NO_LINK_BUDGET_MS
        timedOut = true
        disable(BleDiscoveryReason.NO_LINK_TIMEOUT)
        updateBudget()
    }

    private fun open(reason: BleDiscoveryReason) {
        if (timerKind == Timer.WINDOW) return
        if (timerKind != null) cancelTimer()
        if (!changeEnabled(true, reason)) {
            scheduleRetry(BleDiscoveryReason.ENABLE_FAILED)
            return
        }
        if (bleConnections == 0) schedule(Timer.WINDOW, WINDOW_MS, ::expire)
    }

    private fun expire() {
        if (!active || bleConnections > 0) return
        if (changeEnabled(false, BleDiscoveryReason.WINDOW_EXPIRED)) {
            topologyNotBefore = elapsedClock() + TOPOLOGY_BACKOFF_MS
            scheduleRetry(BleDiscoveryReason.WINDOW_EXPIRED)
        } else {
            scheduleStop(BleDiscoveryReason.WINDOW_EXPIRED)
        }
    }

    private fun disable(reason: BleDiscoveryReason) {
        cancelTimer()
        if (!changeEnabled(false, reason)) scheduleStop(reason)
    }

    private fun scheduleRetry(reason: BleDiscoveryReason) {
        val level = retryLevel
        val delayMs = nextDelay()
        record(BleDiscoveryRecord(BleDiscoveryAction.BACKOFF, reason, bleConnections, radioAvailable, delayMs, level))
        // A jittered retry landing at or past the budget end would only be cancelled by the timeout.
        if (delayMs >= remainingBudgetMs()) return
        schedule(Timer.RETRY, delayMs) { if (active) open(BleDiscoveryReason.RETRY) }
    }

    private fun remainingBudgetMs(): Long {
        val running = budgetSince?.let { (elapsedClock() - it).coerceAtLeast(0L) } ?: 0L
        return NO_LINK_BUDGET_MS - budgetUsedMs - running
    }

    private fun scheduleStop(reason: BleDiscoveryReason) {
        val level = retryLevel
        val delayMs = nextDelay()
        record(BleDiscoveryRecord(BleDiscoveryAction.BACKOFF, BleDiscoveryReason.STOP_FAILED,
            bleConnections, radioAvailable, delayMs, level))
        schedule(Timer.STOP, delayMs) {
            when {
                !active -> disable(reason)
                bleConnections == 0 -> expire()
            }
        }
    }

    private fun nextDelay(): Long {
        val base = RETRY_DELAYS_MS[retryLevel]
        retryLevel = minOf(retryLevel + 1, RETRY_DELAYS_MS.lastIndex)
        val spread = jitter().coerceIn(0.0, 1.0) * 2.0 - 1.0
        return (base * (1.0 + RETRY_JITTER * spread)).toLong().coerceAtMost(RETRY_MAX_DELAY_MS)
    }

    private fun schedule(kind: Timer, delayMs: Long, action: () -> Unit) {
        cancelTimer()
        val current = generation
        timerKind = kind
        timer = scope.launch {
            delay(delayMs)
            fire(current, action)
        }
    }

    @Synchronized
    private fun fire(current: Long, action: () -> Unit) {
        if (closed || current != generation) return
        timer = null
        timerKind = null
        action()
    }

    private fun cancelTimer() {
        generation++
        timer?.cancel()
        timer = null
        timerKind = null
    }

    private fun changeEnabled(value: Boolean, reason: BleDiscoveryReason): Boolean {
        if (enabled == value) return true
        if (!setEnabled(value)) return false
        enabled = value
        record(BleDiscoveryRecord(
            if (value) BleDiscoveryAction.START else BleDiscoveryAction.STOP,
            reason, bleConnections, radioAvailable, if (value && bleConnections == 0) WINDOW_MS else 0L, retryLevel,
        ))
        return true
    }

    /**
     * Stops all discovery work without a final config write: the runtime's stopSync/close that follows
     * ends every transport, and a close-time write could wait on native admission held by the closer.
     */
    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        allowed = false
        cancelTimer()
        budgetJob?.cancel()
        budgetJob = null
        budgetSince = null
        record(BleDiscoveryRecord(BleDiscoveryAction.STOP, BleDiscoveryReason.CLOSED, bleConnections, radioAvailable))
    }

    companion object {
        const val WINDOW_MS = 30_000L
        const val TOPOLOGY_BACKOFF_MS = 300_000L
        const val RETRY_JITTER = 0.1
        const val RETRY_MAX_DELAY_MS = 120_000L
        const val NO_LINK_BUDGET_MS = 30 * 60 * 1_000L
        val RETRY_DELAYS_MS = longArrayOf(30_000L, 60_000L, 90_000L, RETRY_MAX_DELAY_MS)
        private val RESETTING = setOf(
            BleDiscoveryReason.STARTUP, BleDiscoveryReason.RADIO_ON, BleDiscoveryReason.BLE_LINK_LOST,
        )
    }
}
