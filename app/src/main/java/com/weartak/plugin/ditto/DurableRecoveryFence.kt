// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.content.SharedPreferences
import android.util.Log

internal interface RecoveryFence {
    fun canBegin(): Boolean
    fun markDirty(): Boolean
    fun isCurrentAttemptDirty(): Boolean
    fun markCleanAfterLocalShutdown(): Boolean
}

internal class DurableRecoveryFence(private val preferences: SharedPreferences) : RecoveryFence {
    private var ownedDirty = false
    private var poisoned = false

    @Synchronized
    override fun canBegin(): Boolean = !poisoned && readState() == CLEAN && !ownedDirty

    @Synchronized
    override fun markDirty(): Boolean {
        if (!canBegin()) return false
        if (!writeState(DIRTY)) return false
        ownedDirty = true
        return true
    }

    @Synchronized
    override fun isCurrentAttemptDirty(): Boolean =
        !poisoned && ownedDirty && readState() == DIRTY

    @Synchronized
    override fun markCleanAfterLocalShutdown(): Boolean {
        if (!isCurrentAttemptDirty()) return false
        if (!writeState(CLEAN)) return false
        ownedDirty = false
        return true
    }

    private fun readState(): String? = try {
        preferences.getString(KEY, null)
    } catch (error: RuntimeException) {
        poisoned = true
        Log.w(TAG, "Recovery fence read failed", error)
        null
    }

    private fun writeState(state: String): Boolean = try {
        val written = preferences.edit().putString(KEY, state).commit()
        val valid = written && readState() == state
        if (!valid) {
            poisoned = true
            Log.w(TAG, "Recovery fence write failed")
        }
        valid
    } catch (error: RuntimeException) {
        poisoned = true
        Log.w(TAG, "Recovery fence write failed", error)
        false
    }

    private companion object {
        const val TAG = "DittoRecoveryFence"
        const val KEY = "runtime_ownership_state"
        const val CLEAN = "clean"
        const val DIRTY = "dirty"
    }
}
