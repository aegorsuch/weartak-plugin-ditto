// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import java.util.concurrent.CopyOnWriteArraySet

/**
 * Process-wide, non-secret PDL selection mode published to the host as
 * [KEY] (1 = Community, 2 = Private, 3 = Not configured). Absent means unknown.
 */
internal object PdlModeStatus {
    const val KEY = "com.weartak.plugin.ditto.pdlMode.v1"

    @Volatile
    private var mode: Int? = null
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    fun current(): Int? = mode

    fun update(source: IdentitySummary.Source?) {
        val next = source?.wireValue
        if (mode == next) return
        mode = next
        listeners.forEach { it() }
    }

    fun addListener(listener: () -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: () -> Unit) {
        listeners -= listener
    }
}
