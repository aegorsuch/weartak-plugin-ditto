// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.util.Log
import com.weartak.plugin.ditto.lifecycle.DittoRuntimeHandle
import com.weartak.plugin.ditto.lifecycle.DittoRuntimeInstanceFactory

internal class SdkGuardedRuntimeFactory(
    private val factory: DittoRuntimeInstanceFactory,
) : GuardedRuntimeFactory {
    override fun open(): GuardedRuntimeHandle = SdkGuardedRuntimeHandle(factory.create())
}

// SDK calls alone do not prove readiness or that native transport workers have stopped.
internal class SdkGuardedRuntimeHandle(private val handle: DittoRuntimeHandle) : GuardedRuntimeHandle {
    override fun start(): Boolean {
        handle.startSync()
        Log.w(TAG, "SDK start returned without readiness proof")
        return false
    }

    override fun stopWorkersAndJoin(): Boolean {
        handle.stopSync()
        Log.w(TAG, "SDK stop returned without worker termination proof")
        return false
    }

    override fun close(): Boolean {
        handle.close()
        return true
    }

    private companion object {
        const val TAG = "SdkGuardedRuntime"
    }
}
