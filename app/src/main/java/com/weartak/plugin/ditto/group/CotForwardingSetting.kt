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

    /** Returns false when the value could not be persisted. */
    fun setEnabled(enabled: Boolean): Boolean

    companion object {
        const val DEFAULT = true

        fun forApp(context: Context): CotForwardingSetting =
            Prefs(context.getSharedPreferences("ditto-routing", Context.MODE_PRIVATE))
    }

    class Prefs(private val prefs: SharedPreferences) : CotForwardingSetting {
        override fun enabled() = prefs.getBoolean(GroupSettings.FORWARD_FIELD, CotForwardingSetting.DEFAULT)
        override fun setEnabled(enabled: Boolean) =
            prefs.edit().putBoolean(GroupSettings.FORWARD_FIELD, enabled).commit()
    }
}
