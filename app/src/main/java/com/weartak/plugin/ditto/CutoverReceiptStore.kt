// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.content.Context
import com.weartak.plugin.ditto.group.AtomicGroupBlobStore
import com.weartak.plugin.ditto.group.GroupBlobStore
import java.io.File

/** Callers must prove both original imports and ACKs within the current authenticated binding. */
internal class CutoverReceiptStore(private val storage: GroupBlobStore) {
    enum class PointHydrationPhase { STARTED, COMPLETE }

    @Synchronized
    fun read(): String? = state()?.first

    private fun state(): Pair<String, PointHydrationPhase?>? {
        val bytes = storage.read() ?: return null
        val text = bytes.toString(Charsets.US_ASCII)
        val parts = text.split(':')
        val id = parts.first()
        val phase = when {
            parts.size == 1 -> null
            parts.size == 2 && parts[1] == "points-started" -> PointHydrationPhase.STARTED
            parts.size == 2 && parts[1] == "points-complete" -> PointHydrationPhase.COMPLETE
            else -> throw IllegalStateException("Invalid cutover receipt")
        }
        check(valid(id) && bytes.contentEquals(text.toByteArray(Charsets.US_ASCII))) {
            "Invalid cutover receipt"
        }
        return id to phase
    }

    @Synchronized
    fun recordAfterImports(id: String) {
        require(valid(id)) { "Invalid cutover ID" }
        val existing = read()
        check(existing == null || existing == id) { "Different cutover receipt already exists" }
        if (existing != null) return
        storage.write(id.toByteArray(Charsets.US_ASCII))
        check(read() == id) { "Cutover receipt readback failed" }
    }

    @Synchronized
    fun beginPointHydration(id: String) {
        check(state() == (id to null)) { "Point hydration already attempted or cutover unavailable" }
        storage.write("$id:points-started".toByteArray(Charsets.US_ASCII))
        check(state() == (id to PointHydrationPhase.STARTED)) { "Point hydration marker unavailable" }
    }

    @Synchronized
    fun completePointHydration(id: String) {
        check(state() == (id to PointHydrationPhase.STARTED)) { "Point hydration attempt unavailable" }
        storage.write("$id:points-complete".toByteArray(Charsets.US_ASCII))
        check(state() == (id to PointHydrationPhase.COMPLETE)) { "Point hydration completion unavailable" }
    }

    @Synchronized
    fun pointHydrationPhase(id: String): PointHydrationPhase? {
        val current = state() ?: return null
        check(current.first == id) { "Cutover receipt mismatch" }
        return current.second
    }

    companion object {
        private val pattern = Regex("[0-9a-f]{32}")
        private var instance: CutoverReceiptStore? = null

        fun valid(id: String): Boolean = pattern.matches(id)

        @Synchronized
        fun forApp(context: Context): CutoverReceiptStore = instance ?: CutoverReceiptStore(
            AtomicGroupBlobStore(File(context.applicationContext.noBackupFilesDir, "ditto-cutover-receipt-v1.bin"), ::syncDirectory),
        ).also { instance = it }
    }
}
