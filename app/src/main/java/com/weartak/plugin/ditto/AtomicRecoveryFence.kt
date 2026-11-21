// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.system.ErrnoException
import android.util.Log
import com.weartak.plugin.ditto.group.GroupBlobStore
import java.io.IOException

internal class AtomicRecoveryFence(
    private val legacy: RecoveryFence,
    private val storage: GroupBlobStore,
) : RecoveryFence {
    private var ownedDirty = false
    private var poisoned = false

    @Synchronized
    override fun canBegin(): Boolean =
        !poisoned && !ownedDirty && readState() == CLEAN && legacy.canBegin()

    @Synchronized
    override fun markDirty(): Boolean {
        if (!canBegin() || !writeState(DIRTY)) return false
        if (!legacy.markDirty()) {
            poisoned = true
            return false
        }
        ownedDirty = true
        return true
    }

    @Synchronized
    override fun isCurrentAttemptDirty(): Boolean =
        !poisoned && ownedDirty && readState() == DIRTY && legacy.isCurrentAttemptDirty()

    @Synchronized
    override fun markCleanAfterLocalShutdown(): Boolean {
        if (!isCurrentAttemptDirty() || !legacy.markCleanAfterLocalShutdown()) return false
        if (!writeState(CLEAN)) return false
        ownedDirty = false
        return true
    }

    private fun readState(): String? = storageCall {
        val bytes = storage.read() ?: return@storageCall null
        when {
            bytes.contentEquals(CLEAN_BYTES) -> CLEAN
            bytes.contentEquals(DIRTY_BYTES) -> DIRTY
            else -> null
        }
    }

    private fun writeState(state: String): Boolean = storageCall {
        val bytes = if (state == CLEAN) CLEAN_BYTES else DIRTY_BYTES
        storage.write(bytes)
        check(storage.read()?.contentEquals(bytes) == true) { "Recovery fence readback failed" }
        true
    } ?: false

    private inline fun <T> storageCall(action: () -> T): T? = try {
        action()
    } catch (_: IOException) {
        unavailable()
        null
    } catch (_: ErrnoException) {
        unavailable()
        null
    } catch (_: SecurityException) {
        unavailable()
        null
    } catch (_: IllegalStateException) {
        unavailable()
        null
    }

    private fun unavailable() {
        poisoned = true
        Log.w(TAG, "Atomic recovery fence unavailable")
    }

    private companion object {
        const val TAG = "DittoRecoveryFence"
        const val CLEAN = "clean"
        const val DIRTY = "dirty"
        val CLEAN_BYTES = CLEAN.toByteArray(Charsets.US_ASCII)
        val DIRTY_BYTES = DIRTY.toByteArray(Charsets.US_ASCII)
    }
}
