// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.runtime

import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.os.IBinder
import com.weartak.plugin.ditto.DittoOwnershipRegistry
import com.weartak.plugin.ditto.DittoRuntimeBinder
import com.weartak.plugin.sdk.dittoruntime.DittoRuntimeContract

class DittoRuntimeServiceV1 : Service() {
    private val binder by lazy {
        val registry = DittoOwnershipRegistry.get(applicationContext)
        DittoRuntimeBinder(registry.ownership, registry.runtime, registry.pliProfile::matches)
    }

    override fun onBind(intent: Intent?): IBinder? {
        if (intent?.action != DittoRuntimeContract.RUNTIME_ACTION ||
            intent.component != ComponentName(DittoRuntimeContract.PLUGIN_PACKAGE, DittoRuntimeContract.RUNTIME_SERVICE)
        ) return null
        return binder
    }
}
