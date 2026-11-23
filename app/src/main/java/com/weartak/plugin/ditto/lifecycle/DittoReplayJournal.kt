// SPDX-License-Identifier: GPL-3.0-only
// Adapted from WearTAK core DittoCotReceiver.kt replay watermarks at b7fc59ebe740dc78d63ddff54be7f69e94d13e48.
package com.weartak.plugin.ditto.lifecycle

import android.content.SharedPreferences
import com.weartak.plugin.ditto.document.DittoCotDocument

/**
 * Persistent per-document replay watermark (`time:retainUntil:fingerprint`), keyed by peer and UID.
 * A revision is recorded only after the host accepted it, so declined or failed deliveries are offered again.
 * Chat is never re-offered at the same time; other types are re-offered once per process when their expiry changes.
 */
internal class DittoReplayJournal(
    private val journal: SharedPreferences,
    private val maxEntries: Int = MAX_ENTRIES,
) {
    private val watermarks: MutableMap<String, String> =
        journal.all.mapNotNull { (key, value) -> (value as? String)?.let { key to it } }.toMap().toMutableMap()
    private val seen = mutableMapOf<String, Boolean>()

    /** Throws [IllegalArgumentException] when the journal is full of unexpired entries. */
    @Synchronized
    fun shouldOffer(document: DittoCotDocument, expired: Boolean, nowMillis: Long): Boolean {
        val key = document.key
        val previous = parse(watermarks[key])
        if (previous != null && (document.time < previous.time ||
                (document.time == previous.time && (previous.fingerprint != document.fingerprint ||
                    seen[key] == expired || document.type == "b-t-f")))) {
            return false
        }
        if (key !in watermarks && watermarks.size >= maxEntries) {
            prune(nowMillis)
            require(watermarks.size < maxEntries) { "Ditto replay journal full" }
        }
        return true
    }

    /** Returns false when the watermark could not be persisted; the revision may then be offered again. */
    @Synchronized
    fun record(document: DittoCotDocument, expired: Boolean): Boolean {
        val key = document.key
        val previous = parse(watermarks[key])
        val retainUntil = maxOf(document.stale, previous?.retainUntil ?: document.stale)
        val watermark = "${document.time}:$retainUntil:${document.fingerprint}"
        if (!journal.edit().putString(key, watermark).commit()) return false
        watermarks[key] = watermark
        seen[key] = expired
        return true
    }

    private fun prune(nowMillis: Long) {
        val expired = watermarks.filterValues { value -> parse(value)?.let { it.retainUntil <= nowMillis } ?: true }.keys
        if (expired.isEmpty()) return
        val editor = journal.edit()
        expired.forEach(editor::remove)
        require(editor.commit()) { "Could not prune Ditto replay journal" }
        expired.forEach { watermarks.remove(it); seen.remove(it) }
    }

    private class Watermark(val time: Long, val retainUntil: Long, val fingerprint: String)

    private fun parse(value: String?): Watermark? {
        val parts = value?.split(':', limit = 3) ?: return null
        val time = parts.getOrNull(0)?.toLongOrNull() ?: return null
        val retainUntil = parts.getOrNull(1)?.toLongOrNull() ?: return null
        return Watermark(time, retainUntil, parts.getOrNull(2) ?: return null)
    }

    companion object {
        const val MAX_ENTRIES = 8192
        const val PREFERENCES = "ditto-replay-journal"
    }
}
