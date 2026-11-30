// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.document

import android.content.SharedPreferences
import com.weartak.plugin.ditto.group.GroupBlobStore
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.MessageDigest

internal class PointSnapshotImporter(
    private val snapshots: PointSnapshotStore,
    private val marker: GroupBlobStore,
    private val local: SharedPreferences,
    private val watermarks: SharedPreferences,
    private val syncPreferences: () -> Unit,
    private val valid: () -> Boolean,
    private val withExclusiveImport: (() -> Unit) -> Unit,
    private val access: PointAccessGate = PointAccessGate.process,
) {
    @Synchronized
    fun verifyOriginalImport() {
        verifiedSnapshot()
    }

    @Synchronized
    fun originalLocalSnapshot(): Map<String, String> = verifiedSnapshot().local.toMap()

    @Synchronized
    fun originalSnapshotEmpty(): Boolean = verifiedSnapshot().let {
        it.local.isEmpty() && it.watermarks.isEmpty()
    }

    fun ownedLedger(): DittoPointLedger = DittoPointLedger(local, access)

    /** Caller must also prove this import belongs to its current completed cutover binding. */
    @Synchronized
    fun historicalBaseline(uid: String, owner: String): DittoCotDocument? {
        val snapshot = verifiedSnapshot()
        return DittoPointLedger.importedBaseline(snapshot.local, uid, owner)
    }

    private fun verifiedSnapshot(): PointSnapshot {
        val snapshot = checkNotNull(snapshots.read()) { "Point snapshot missing" }
        val expected = "complete:${digest(snapshot)}".toByteArray(Charsets.US_ASCII)
        check(marker.read()?.contentEquals(expected) == true) { "Point import receipt unavailable" }
        check(valid()) { "Point import session unavailable" }
        return snapshot
    }

    @Synchronized
    fun import() {
        var finished = false
        access.import {
            withExclusiveImport {
                check(!finished && valid()) { "Point import session unavailable" }
                val snapshot = checkNotNull(snapshots.read()) { "Point snapshot missing" }
                check(snapshot.local.values.none { JSONObject(it).optBoolean("directNeverDispatched") }) {
                    "Imported point dispatch provenance is not established"
                }
                val digest = digest(snapshot)
                val pending = "pending:$digest".toByteArray(Charsets.US_ASCII)
                val complete = "complete:$digest".toByteArray(Charsets.US_ASCII)
                val state = marker.read()
                check(state == null || state.contentEquals(pending) || state.contentEquals(complete)) {
                    "Different point snapshot already imported or pending"
                }
                if (state?.contentEquals(complete) == true) {
                    syncPreferences()
                    val savedLocal = existing(local)
                    val savedWatermarks = existing(watermarks)
                    DittoPointLedger.validateSnapshot(savedLocal)
                    DittoPointIngress.validateSnapshot(savedWatermarks)
                    check(valid() && snapshot.local.all { savedLocal[it.key] == it.value } &&
                        snapshot.watermarks.all { savedWatermarks[it.key] == it.value }) {
                        "Point import readback failed"
                    }
                    finished = true
                    return@withExclusiveImport
                }

                val mergedLocal = merge(existing(local), snapshot.local)
                val mergedWatermarks = merge(existing(watermarks), snapshot.watermarks)
                DittoPointLedger.validateSnapshot(mergedLocal)
                DittoPointIngress.validateSnapshot(mergedWatermarks)
                if (state == null) writeMarker(pending)
                check(valid()) { "Point import session unavailable" }
                writeMissing(local, snapshot.local)
                check(valid()) { "Point import session unavailable" }
                writeMissing(watermarks, snapshot.watermarks)
                syncPreferences()
                check(valid() && existing(local) == mergedLocal && existing(watermarks) == mergedWatermarks) {
                    "Point import readback failed"
                }
                writeMarker(complete)
                check(valid()) { "Point import session unavailable" }
                finished = true
            }
            check(finished) { "Point import session unavailable" }
        }
    }

    private fun existing(preferences: SharedPreferences): Map<String, String> =
        preferences.all.mapValues { (_, value) ->
            check(value is String) { "Invalid point storage value" }
            value
        }

    private fun merge(existing: Map<String, String>, incoming: Map<String, String>): Map<String, String> {
        incoming.forEach { (key, value) ->
            check(key !in existing || existing[key] == value) { "Conflicting point import record" }
        }
        return existing + incoming
    }

    private fun writeMissing(preferences: SharedPreferences, incoming: Map<String, String>) {
        val before = existing(preferences)
        val editor = preferences.edit()
        incoming.forEach { (key, value) ->
            check(key !in before || before[key] == value) { "Conflicting point import record" }
            if (key !in before) editor.putString(key, value)
        }
        check(editor.commit()) { "Point import persistence failed" }
    }

    private fun writeMarker(value: ByteArray) {
        marker.write(value)
        check(marker.read()?.contentEquals(value) == true) { "Point import marker readback failed" }
    }

    private fun digest(snapshot: PointSnapshot): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun number(value: Int) = digest.update(ByteBuffer.allocate(4).putInt(value).array())
        fun text(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            number(bytes.size)
            digest.update(bytes)
        }
        fun records(values: Map<String, String>) {
            number(values.size)
            values.toSortedMap().forEach { (key, value) -> text(key); text(value) }
        }
        records(snapshot.local)
        records(snapshot.watermarks)
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
