// SPDX-License-Identifier: GPL-3.0-or-later
package com.weartak.plugin.ditto.lifecycle

import live.ditto.Ditto

internal interface DittoRuntimeHandle : SyncStartCall, SyncStopCall {
    fun isSyncActive(): Boolean = false
    fun close()
}

internal class DittoSdkRuntimeHandle(internal val ditto: Ditto) : DittoRuntimeHandle {
    override fun startSync() {
        ditto.startSync()
    }

    override fun isSyncActive(): Boolean = ditto.isSyncActive

    override fun stopSync() {
        ditto.stopSync()
    }

    override fun close() {
        ditto.close()
    }
}
