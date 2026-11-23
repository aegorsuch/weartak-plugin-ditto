// SPDX-License-Identifier: GPL-3.0-or-later
package com.weartak.plugin.ditto.group

import android.content.Context
import android.content.SharedPreferences
import java.util.Collections
import java.util.IdentityHashMap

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

        const val PREFS_FILE = "ditto-routing"

        fun forApp(context: Context, file: String = PREFS_FILE): CotForwardingSetting =
            Prefs(context.getSharedPreferences(file, Context.MODE_PRIVATE))
    }

    /**
     * A failed `commit()` may already have changed Android's cached in-memory value while the disk
     * value is unknown. Android caches one [SharedPreferences] per file for the process lifetime, so
     * failure poisons that cached instance process-wide, not just this wrapper: binders created on a
     * later rebind share the poison and fail closed until the process restarts and reloads disk.
     * [poisonKey] lets tests wrap the cached instance while keeping its identity.
     */
    class Prefs(
        private val prefs: SharedPreferences,
        private val poisonKey: Any = prefs,
    ) : CotForwardingSetting {
        override fun enabled(): Boolean = synchronized(lock) {
            checkHealthy()
            prefs.getBoolean(GroupSettings.FORWARD_FIELD, CotForwardingSetting.DEFAULT)
        }

        override fun setEnabled(enabled: Boolean): Boolean = synchronized(lock) {
            checkHealthy()
            val saved = try {
                prefs.edit().putBoolean(GroupSettings.FORWARD_FIELD, enabled).commit()
            } catch (error: RuntimeException) {
                poisoned.add(poisonKey)
                throw IllegalStateException("Ditto routing setting unavailable", error)
            }
            if (!saved) poisoned.add(poisonKey)
            saved
        }

        private fun checkHealthy() = check(poisonKey !in poisoned) { "Ditto routing setting unavailable" }

        private companion object {
            val lock = Any()
            val poisoned: MutableSet<Any> = Collections.newSetFromMap(IdentityHashMap())
        }
    }
}
