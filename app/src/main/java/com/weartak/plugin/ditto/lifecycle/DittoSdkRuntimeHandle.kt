// SPDX-License-Identifier: GPL-3.0-or-later
package com.weartak.plugin.ditto.lifecycle

import live.ditto.Ditto

internal interface DittoRuntimeHandle : SyncStartCall, SyncStopCall {
    fun isSyncActive(): Boolean = false
    /** Re-reads Android grants so permission-gated transports start without restarting sync. */
    fun refreshPermissions() = Unit
    fun close()
}

internal class DittoSdkRuntimeHandle(internal val ditto: Ditto) : DittoRuntimeHandle {
    override fun startSync() {
        ditto.startSync()
    }

    override fun isSyncActive(): Boolean = ditto.isSyncActive

    override fun refreshPermissions() {
        ditto.refreshPermissions()
    }

    override fun stopSync() {
        ditto.stopSync()
    }

    override fun close() {
        ditto.close()
    }
}
