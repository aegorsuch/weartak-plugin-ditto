// SPDX-License-Identifier: GPL-3.0-only
// Adapted from WearTAK core DittoCotReceiver.kt replay watermarks at b7fc59ebe740dc78d63ddff54be7f69e94d13e48.
package com.weartak.plugin.ditto.lifecycle

import android.content.SharedPreferences
import android.util.Log
import com.weartak.plugin.ditto.document.DittoCotDocument
import java.util.Collections
import java.util.WeakHashMap

/**
 * Persistent per-document replay watermark (`time:retainUntil:fingerprint`), keyed by peer and UID.
 * A revision is recorded only after the host accepted it, so declined or failed deliveries are offered again.
 * Chat is never re-offered at the same time; other types are re-offered once per process when their expiry changes.
 *
 * Fails closed: a corrupt or wrong-type persisted entry blocks its document key and is never pruned, and a failed
 * commit latches the store unusable for the process, because SharedPreferences may already hold the uncommitted
 * value in memory and would otherwise report it as durable to a later journal.
 */
internal class DittoReplayJournal(
    private val journal: SharedPreferences,
    private val maxEntries: Int = MAX_ENTRIES,
) {
    private val watermarks = mutableMapOf<String, String>()
    private val corrupt = mutableSetOf<String>()
    private val seen = mutableMapOf<String, Boolean>()

    init {
        requireUsable()
        journal.all.forEach { (key, value) ->
            if (value is String && parse(value) != null) watermarks[key] = value else corrupt += key
        }
        if (corrupt.isNotEmpty()) Log.w(TAG, "Ditto replay journal has ${corrupt.size} unreadable entries; blocking them")
    }

    /** Throws [IllegalArgumentException] when the journal is full of unexpired entries. */
    @Synchronized
    fun shouldOffer(document: DittoCotDocument, expired: Boolean, nowMillis: Long): Boolean {
        requireUsable()
        val key = document.key
        if (key in corrupt) return false
        val previous = parse(watermarks[key])
        if (previous != null && (document.time < previous.time ||
                (document.time == previous.time && (previous.fingerprint != document.fingerprint ||
                    seen[key] == expired || document.type == "b-t-f")))) {
            return false
        }
        if (key !in watermarks && watermarks.size + corrupt.size >= maxEntries) {
            prune(nowMillis)
            require(watermarks.size + corrupt.size < maxEntries) { "Ditto replay journal full" }
        }
        return true
    }

    /** Throws [IllegalStateException] and latches the store unusable when the watermark cannot be persisted. */
    @Synchronized
    fun record(document: DittoCotDocument, expired: Boolean) {
        requireUsable()
        val key = document.key
        check(key !in corrupt) { "Ditto replay journal entry unreadable" }
        val previous = parse(watermarks[key])
        val retainUntil = maxOf(document.stale, previous?.retainUntil ?: document.stale)
        val watermark = "${document.time}:$retainUntil:${document.fingerprint}"
        commit { putString(key, watermark) }
        watermarks[key] = watermark
        seen[key] = expired
    }

    private fun prune(nowMillis: Long) {
        val expired = watermarks.filterValues { value -> parse(value)!!.retainUntil <= nowMillis }.keys.toList()
        if (expired.isEmpty()) return
        commit { expired.forEach { remove(it) } }
        expired.forEach { watermarks.remove(it); seen.remove(it) }
    }

    private fun requireUsable() = check(!failedStores.contains(journal)) { "Ditto replay journal unavailable" }

    private fun commit(edit: SharedPreferences.Editor.() -> Unit) {
        val committed = try {
            val editor = journal.edit()
            editor.edit()
            editor.commit()
        } catch (error: RuntimeException) {
            false
        }
        if (!committed) {
            failedStores.add(journal)
            throw IllegalStateException("Ditto replay watermark not persisted")
        }
    }

    private class Watermark(val time: Long, val retainUntil: Long, val fingerprint: String)

    private fun parse(value: String?): Watermark? {
        val parts = value?.split(':', limit = 3) ?: return null
        val time = parts.getOrNull(0)?.toLongOrNull() ?: return null
        val retainUntil = parts.getOrNull(1)?.toLongOrNull() ?: return null
        return Watermark(time, retainUntil, parts.getOrNull(2) ?: return null)
    }

    companion object {
        private const val TAG = "DittoReplayJournal"
        private val failedStores: MutableSet<SharedPreferences> = Collections.synchronizedSet(
            Collections.newSetFromMap(WeakHashMap()))
        const val MAX_ENTRIES = 8192
        const val PREFERENCES = "ditto-replay-journal"
    }
}
