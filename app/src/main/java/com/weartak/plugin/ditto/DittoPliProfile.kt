// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.os.Bundle
import android.os.IBinder
import android.util.Log

internal class DittoPliProfile(private val owner: TrackerDittoOwnership) {
    private val lock = Any()
    private var accepted: Pair<IBinder, Long>? = null

    fun initialize(extras: Bundle) {
        clear()
        if (extras.getInt(PROFILE, 0) != VERSION) return
        val session = extras.getBinder(SESSION) ?: return
        val generation = extras.getLong(GENERATION, 0)
        if (generation <= 0) return
        try {
            owner.withActiveLease(session, generation) { valid ->
                if (valid()) synchronized(lock) { accepted = session to generation }
            }
        } catch (_: SecurityException) {
            Log.w(TAG, "PLI profile host not authorized")
        }
    }

    fun matches(session: IBinder?, generation: Long): Boolean =
        synchronized(lock) { accepted?.let { it.first == session && it.second == generation } == true }

    fun acknowledgment(): Bundle? {
        val candidate = synchronized(lock) { accepted } ?: return null
        return try {
            owner.withActiveLease(candidate.first, candidate.second) { valid ->
                if (!valid() || !matches(candidate.first, candidate.second)) null
                else Bundle().apply {
                    putInt(PROFILE, VERSION)
                    putBinder(SESSION, candidate.first)
                    putLong(GENERATION, candidate.second)
                }
            }
        } catch (_: SecurityException) {
            Log.w(TAG, "PLI profile acknowledgment not authorized")
            null
        }
    }

    fun clear() {
        val selected = synchronized(lock) { accepted }
        val pending = selected?.let { owner.beginNativeDependencyChange(it.first, it.second) }
        try {
            owner.serializeLeaseState {
                synchronized(lock) {
                    val actual = accepted
                    val change = actual?.let { owner.beginNativeDependencyChange(it.first, it.second) }
                    try {
                        accepted = null
                    } finally {
                        change?.close()
                    }
                }
            }
        } finally {
            pending?.close()
        }
    }

    companion object {
        const val PROFILE = "com.weartak.plugin.ditto.pli.profile"
        const val SESSION = "com.weartak.plugin.ditto.pli.session"
        const val GENERATION = "com.weartak.plugin.ditto.pli.generation"
        const val VERSION = 1
        private const val TAG = "DittoPliProfile"
    }
}
