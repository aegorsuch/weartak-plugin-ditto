// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.document

import android.util.JsonReader
import android.util.JsonToken
import com.weartak.plugin.sdk.point.v1.PointContractV1
import com.weartak.plugin.sdk.point.v1.PointOperationV1
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** Source-only DELETE profile; no unpublished or historical record is reconstructed. */
internal object PointDeleteMaterializer {
    fun materialize(
        operation: PointOperationV1,
        payload: ByteArray,
        localOwner: String,
        localPeer: String,
    ): DittoPointIngress.Point {
        require(payload.size <= PointContractV1.MAX_POINT_RECORD_BYTES &&
            operation.kind == PointContractV1.DELETE &&
            operation.payloadKind == PointContractV1.PAYLOAD_POINT_RECORD_JSON_V1 &&
            operation.owner == localOwner) { "Invalid point deletion" }
        PointOperationInbox.requestDigest(operation, payload)
        val text = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(payload)).toString()
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw IllegalArgumentException("Invalid point deletion UTF-8")
        }
        val root = JsonReader(StringReader(text)).use { reader ->
            reader.isLenient = false
            val parsed = Parser(reader).value(0)
            require(reader.peek() == JsonToken.END_DOCUMENT) { "Trailing point deletion data" }
            parsed
        } as? Map<*, *> ?: throw IllegalArgumentException("Invalid point deletion envelope")
        require(root.keys == setOf("version", "document") && root["version"] == 1L) {
            "Unsupported point deletion envelope"
        }
        val raw = root["document"] as? Map<*, *> ?: throw IllegalArgumentException("Missing point deletion document")
        require(raw.keys.all { it is String }) { "Invalid point deletion document" }
        @Suppress("UNCHECKED_CAST")
        val document = raw as Map<String, Any?>
        require(document["_r"] == true && document["visible"] == false && document["f"] == false &&
            document["d"] == localOwner &&
            (!document.containsKey("AuthorId") || document["AuthorId"] == localOwner)) {
            "Invalid point deletion lifecycle or author"
        }
        val point = DittoPointIngress.decodePoint(document)
        require(point.deleted && point.document.uid == operation.pointUid &&
            point.document.author == localOwner && point.document.peer == localPeer &&
            point.document.fingerprint == operation.revision &&
            point.document.time == operation.eventTimeMillis && point.deletedAt == operation.deletedAtMillis) {
            "Point deletion does not match operation"
        }
        return point
    }

    private class Parser(private val reader: JsonReader) {
        private var count = 0

        fun value(depth: Int): Any? {
            require(depth <= 16 && ++count <= 8192) { "Point deletion JSON exceeds limits" }
            return when (reader.peek()) {
                JsonToken.BEGIN_OBJECT -> {
                    val result = linkedMapOf<String, Any?>()
                    reader.beginObject()
                    while (reader.hasNext()) {
                        val name = reader.nextName()
                        require(Charsets.UTF_8.newEncoder().canEncode(name)) { "Invalid point deletion key" }
                        require(!result.containsKey(name)) { "Duplicate point deletion key" }
                        result[name] = value(depth + 1)
                    }
                    reader.endObject()
                    result
                }
                JsonToken.BEGIN_ARRAY -> {
                    val result = mutableListOf<Any?>()
                    reader.beginArray()
                    while (reader.hasNext()) result.add(value(depth + 1))
                    reader.endArray()
                    result
                }
                JsonToken.STRING -> reader.nextString().also {
                    require(Charsets.UTF_8.newEncoder().canEncode(it)) { "Invalid point deletion text" }
                }
                JsonToken.NUMBER -> {
                    val text = reader.nextString()
                    text.toLongOrNull() ?: text.toDoubleOrNull()?.takeIf(Double::isFinite)
                        ?: throw IllegalArgumentException("Invalid point deletion number")
                }
                JsonToken.BOOLEAN -> reader.nextBoolean()
                JsonToken.NULL -> { reader.nextNull(); null }
                else -> throw IllegalArgumentException("Invalid point deletion JSON")
            }
        }
    }
}
