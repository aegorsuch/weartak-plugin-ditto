// SPDX-License-Identifier: GPL-3.0-only
// Adapted from WearTAK core DittoChatRetention.kt at 00290203f9a6bb09870c53f2cdac0e110ed88125.
package com.weartak.plugin.ditto.lifecycle

import android.content.SharedPreferences
import com.weartak.plugin.ditto.document.DittoChatRetentionPolicy

/** A backwards wall clock cannot defer cleanup forever; the attempt, not success, is persisted. */
internal class DittoChatRetentionGate(private val preferences: SharedPreferences) : DittoLiveSubscriptions.Retention {
    override fun due(now: Long): Boolean = DittoChatRetentionPolicy.initialDelayMillis(
        preferences.getLong(CUTOFF_KEY, 0).takeIf { it in 0..MAX_TIMESTAMP } ?: 0, now,
    ) == 0L

    override fun record(now: Long): Boolean = preferences.edit().putLong(CUTOFF_KEY, now).commit()

    companion object {
        const val PREFERENCES = "ditto-chat-retention"
        private const val CUTOFF_KEY = "chat-retention-cutoff-v1"
        private const val MAX_TIMESTAMP = 253402300799999L
    }
}
