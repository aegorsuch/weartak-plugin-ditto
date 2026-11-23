// SPDX-License-Identifier: GPL-3.0-or-later
package com.weartak.plugin.ditto.group

import android.content.Context
import android.content.SharedPreferences

/**
 * Wearer's Ditto route switch in Core Network Preferences (`forwardOutboundCot`). Ditto power and
 * consent stay with Core's Ditto enable policy; this only selects whether Core routes outbound
 * chat, alerts and markers through Ditto. Defaults on: former Core sent these over Ditto whenever
 * Ditto was enabled, with no separate route switch.
 */
internal interface CotForwardingSetting {
    fun enabled(): Boolean

    /** Returns false when the value could not be persisted; the setting then stays unavailable. */
    fun setEnabled(enabled: Boolean): Boolean

    companion object {
        const val DEFAULT = true

        fun forApp(context: Context): CotForwardingSetting =
            Prefs(context.getSharedPreferences("ditto-routing", Context.MODE_PRIVATE))
    }

    /**
     * A failed `commit()` may already have changed the in-memory value while the disk value is
     * unknown, so any failure poisons this instance (like [PrivateGroups]) until the process restarts
     * and reloads the persisted value. Reads then throw instead of reporting an unproven value.
     */
    class Prefs(private val prefs: SharedPreferences) : CotForwardingSetting {
        private var failed = false

        @Synchronized
        override fun enabled(): Boolean {
            checkHealthy()
            return prefs.getBoolean(GroupSettings.FORWARD_FIELD, CotForwardingSetting.DEFAULT)
        }

        @Synchronized
        override fun setEnabled(enabled: Boolean): Boolean {
            checkHealthy()
            val saved = try {
                prefs.edit().putBoolean(GroupSettings.FORWARD_FIELD, enabled).commit()
            } catch (error: RuntimeException) {
                failed = true
                throw IllegalStateException("Ditto routing setting unavailable", error)
            }
            if (!saved) failed = true
            return saved
        }

        private fun checkHealthy() = check(!failed) { "Ditto routing setting unavailable" }
    }
}
