// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import java.util.concurrent.CopyOnWriteArraySet

/**
 * Process-wide, non-secret PDL selection mode published to the host as
 * [KEY] (1 = Community, 2 = Private, 3 = Not configured). Absent means unknown.
 */
internal object PdlModeStatus {
    const val KEY = "com.weartak.plugin.ditto.pdlMode.v1"

    private val lock = Any()
    private var mode: Int? = null
    private var generation = 0L
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    fun current(): Int? = synchronized(lock) { mode }

    /** Token for a background read; publish with [updateIfCurrent]. */
    fun readToken(): Long = synchronized(lock) { generation }

    /** Authoritative update after a settings operation completes. */
    fun update(source: IdentitySummary.Source?) {
        publish(source, null)
    }

    /** Publishes a read result unless a newer update occurred since [token]. */
    fun updateIfCurrent(token: Long, source: IdentitySummary.Source?) {
        publish(source, token)
    }

    private fun publish(source: IdentitySummary.Source?, token: Long?) {
        val next = source?.wireValue
        val changed = synchronized(lock) {
            if (token != null && token != generation) return
            generation++
            (mode != next).also { mode = next }
        }
        if (changed) listeners.forEach { it() }
    }

    fun addListener(listener: () -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: () -> Unit) {
        listeners -= listener
    }
}
