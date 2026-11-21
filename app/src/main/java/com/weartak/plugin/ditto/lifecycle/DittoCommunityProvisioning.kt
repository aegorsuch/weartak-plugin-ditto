// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.lifecycle

import android.util.JsonReader
import android.util.JsonToken
import com.weartak.plugin.ditto.CommunityPdlEncoding
import java.io.IOException
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.zip.DataFormatException
import java.util.zip.Inflater
import org.json.JSONException
import org.json.JSONObject

/**
 * Inactive parser for the Community SharedKey v2 PDL. Callers must authenticate the
 * source and hold exclusive runtime ownership before using the returned provisioning.
 */
internal object DittoCommunityProvisioning {
    private const val MAX_INFLATED_BYTES = 65_536
    fun parse(encoded: String, nowMillis: Long): DittoSharedKeyProvisioning {
        val compressed = CommunityPdlEncoding.decode(encoded)
        val inflater = Inflater()
        val inflated = ByteArray(MAX_INFLATED_BYTES + 1)
        try {
            inflater.setInput(compressed)
            var size = 0
            while (!inflater.finished()) {
                if (size == inflated.size) throw IllegalArgumentException("Invalid Community PDL")
                val count = inflater.inflate(inflated, size, inflated.size - size)
                size += count
                if (count == 0 && !inflater.finished()) {
                    throw IllegalArgumentException("Invalid Community PDL")
                }
            }
            require(size <= MAX_INFLATED_BYTES && inflater.remaining == 0) { "Invalid Community PDL" }
            val json = try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(inflated, 0, size)).toString()
            } catch (_: CharacterCodingException) {
                throw IllegalArgumentException("Invalid Community PDL")
            }
            return parseJson(json, nowMillis)
        } catch (_: DataFormatException) {
            throw IllegalArgumentException("Invalid Community PDL")
        } finally {
            inflater.end()
            compressed.fill(0)
            inflated.fill(0)
        }
    }

    private fun parseJson(json: String, nowMillis: Long): DittoSharedKeyProvisioning {
        try {
            JsonReader(StringReader(json)).use { reader ->
                reader.isLenient = false
                reader.beginObject()
                val seen = mutableSetOf<String>()
                while (reader.hasNext()) {
                    val name = reader.nextName()
                    require(seen.add(name)) { "Invalid Community PDL" }
                    reader.skipValue()
                }
                reader.endObject()
                require(reader.peek() == JsonToken.END_DOCUMENT) { "Invalid Community PDL" }
                val objectValue = JSONObject(json)
                require(objectValue.optInt("v", -1) == 2 && objectValue.optString("it") == "SK") {
                    "Invalid Community PDL"
                }
                require(!objectValue.isNull("a") && !objectValue.isNull("s") && !objectValue.isNull("t")) {
                    "Invalid Community PDL"
                }
                val result = DittoSharedKeyProvisioning(
                    objectValue.optString("a"), objectValue.optString("s"),
                    objectValue.optString("t"), objectValue.optLong("e", 0), null,
                )
                result.requireValidAt(nowMillis)
                return result
            }
        } catch (_: IOException) {
            throw IllegalArgumentException("Invalid Community PDL")
        } catch (_: IllegalStateException) {
            throw IllegalArgumentException("Invalid Community PDL")
        } catch (_: NumberFormatException) {
            throw IllegalArgumentException("Invalid Community PDL")
        } catch (_: JSONException) {
            throw IllegalArgumentException("Invalid Community PDL")
        }
    }
}
