// SPDX-License-Identifier: GPL-3.0-or-later
package com.weartak.plugin.ditto

import android.content.Context
import live.ditto.transports.DittoSyncPermissions

internal fun interface MeshPermissionProbe {
    fun missingPermissions(): List<String>
}

internal class DittoMeshPermissionProbe(context: Context) : MeshPermissionProbe {
    private val appContext = context.applicationContext

    override fun missingPermissions(): List<String> {
        val permissions = DittoSyncPermissions(appContext)
        return permissions.missingPermissions(permissions.requiredPermissions()).toList()
    }
}
