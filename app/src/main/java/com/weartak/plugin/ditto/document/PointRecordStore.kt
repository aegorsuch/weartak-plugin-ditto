// SPDX-License-Identifier: GPL-3.0-only
// Adapted from WearTAK core DittoPointIngress.kt and DittoPointLedger.kt
// at 00290203f9a6bb09870c53f2cdac0e110ed88125.
package com.weartak.plugin.ditto.document

import android.content.SharedPreferences
import org.json.JSONException
import org.json.JSONObject

internal class PointRecordStore(
    private val preferences: SharedPreferences,
    private val maxEntries: Int,
    private val maxBytes: Int,
    private val maxRecordBytes: Int,
    private val validate: (String, JSONObject) -> Unit,
    private val poison: () -> Unit,
    private val changed: () -> Unit,
) {
    private val records = mutableMapOf<String, String>()
    private var failedKey: String? = null

    init {
        reload()
    }

    fun reload() {
        check(failedKey == null) { "Unacknowledged point state requires recovery" }
        records.clear()
        preferences.all.forEach { (key, value) ->
            check(value is String) { "Invalid point storage value" }
            records[key] = value
        }
        check(records.size <= maxEntries) { "Point storage entry capacity exceeded" }
        check(records.values.sumOf { it.toByteArray(Charsets.UTF_8).size.toLong() } <= maxBytes) {
            "Point storage byte capacity exceeded"
        }
        records.forEach { (key, value) -> validateRecord(key, value) }
    }

    val size: Int get() = records.size
    fun keys(): List<String> = records.keys.toList()
    fun contains(key: String): Boolean = records.containsKey(key)
    fun snapshot(): Map<String, String> {
        check(failedKey == null) { "Unacknowledged point state requires recovery" }
        return records.toMap()
    }
    fun read(key: String): JSONObject? {
        check(failedKey == null) { "Unacknowledged point state requires recovery" }
        return records[key]?.let { parse(it) }
    }

    fun save(key: String, record: JSONObject) {
        check(failedKey == null) { "Unacknowledged point state requires recovery" }
        val value = record.toString()
        validateRecord(key, value)
        val bytes = value.toByteArray(Charsets.UTF_8).size
        val oldSize = records[key]?.toByteArray(Charsets.UTF_8)?.size ?: 0
        val total = records.values.sumOf { it.toByteArray(Charsets.UTF_8).size.toLong() }
        check(key in records || records.size < maxEntries) { "Point storage entry capacity reached" }
        check(total - oldSize + bytes <= maxBytes) { "Point storage byte capacity reached" }
        val saved = try {
            preferences.edit().putString(key, value).commit()
        } catch (error: RuntimeException) {
            failedKey = key
            poison()
            throw error
        }
        if (!saved) {
            failedKey = key
            poison()
            throw IllegalStateException("Could not persist point state")
        }
        records[key] = value
        changed()
    }

    private fun validateRecord(key: String, value: String) {
        validateValue(key, value, maxRecordBytes, validate)
    }

    companion object {
        fun validateSnapshot(
            snapshot: Map<String, String>,
            maxEntries: Int,
            maxBytes: Int,
            maxRecordBytes: Int,
            validate: (String, JSONObject) -> Unit,
        ) {
            check(snapshot.size <= maxEntries) { "Point storage entry capacity exceeded" }
            var total = 0L
            snapshot.forEach { (key, value) ->
                total += value.toByteArray(Charsets.UTF_8).size
                check(total <= maxBytes) { "Point storage byte capacity exceeded" }
                validateValue(key, value, maxRecordBytes, validate)
            }
        }

        private fun validateValue(
            key: String,
            value: String,
            maxRecordBytes: Int,
            validate: (String, JSONObject) -> Unit,
        ) {
            check(value.toByteArray(Charsets.UTF_8).size <= maxRecordBytes) { "Point record too large" }
            try {
                validate(key, parse(value))
            } catch (_: JSONException) {
                throw IllegalStateException("Invalid persisted point record")
            } catch (_: IllegalArgumentException) {
                throw IllegalStateException("Invalid persisted point record")
            }
        }

        private fun parse(value: String): JSONObject = try {
            JSONObject(value)
        } catch (_: JSONException) {
            throw IllegalStateException("Invalid persisted point record")
        }
    }
}
