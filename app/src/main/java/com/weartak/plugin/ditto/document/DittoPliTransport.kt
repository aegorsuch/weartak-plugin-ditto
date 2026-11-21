// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.document

import java.time.Instant
import java.time.format.DateTimeParseException
import org.w3c.dom.Element
import org.w3c.dom.Node

/**
 * Private, inactive host-to-plugin PLI profile, not a general CoT decoder.
 * Do not expose it through a runtime endpoint until compatibility is established.
 * The transport-only location marker is the final detail child.
 */
internal object DittoPliTransport {
    const val MAX_INPUT_BYTES = 32_700

    data class Metadata(val peerKey: String, val sdkVersion: String, val deviceName: String) {
        override fun toString(): String = "Metadata(redacted)"
    }

    fun encode(xml: String, metadata: Metadata): Map<String, Any?> =
        DittoTrackDocument.encode(parse(xml, metadata))

    fun parse(xml: String, metadata: Metadata): DittoTrackDocument.Input {
        require(xml.length <= MAX_INPUT_BYTES && xml.toByteArray(Charsets.UTF_8).size <= MAX_INPUT_BYTES) {
            "Oversized PLI"
        }
        val event = DittoCotXml.parseEvent(xml)
        require(event.attributes.hasExactly("version", "uid", "type", "time", "start", "stale", "how", "access"))
        require(event.getAttribute("version") == "2.0" && event.getAttribute("type") == "a-f-G-U-C" &&
            event.getAttribute("how") == "m-g" && event.getAttribute("access") == "Undefined")
        val eventTime = timestamp(event.getAttribute("time"))
        require(timestamp(event.getAttribute("start")) == eventTime)
        val staleTime = timestamp(event.getAttribute("stale"))
        val children = event.directElements()
        require(children.size == 2 && children[0].tagName == "point" && children[1].tagName == "detail")
        val point = children[0]
        require(point.attributes.hasExactly("lat", "lon", "hae", "ce", "le") && point.directElements().isEmpty())
        val detail = children[1]
        require(detail.descendantsNamed("ditto").isEmpty())
        val location = detail.uniqueDirect("weartak_location")
        require(location.attributes.hasExactly("timeMillis") && location.directElements().isEmpty())
        val fixText = location.getAttribute("timeMillis")
        val fixTime = fixText.toLongOrNull() ?: throw IllegalArgumentException("Invalid PLI fix time")
        require(fixTime.toString() == fixText)
        val contact = detail.uniqueDirect("contact")
        val uid = detail.oneDirect("uid")
        val track = detail.uniqueDirect("track")
        val deviceUid = event.getAttribute("uid")
        require(uid.getAttribute("Droid") == deviceUid)
        require(contact.hasAttribute("callsign") && track.hasAttribute("speed"))

        listOf(metadata.peerKey, metadata.sdkVersion, metadata.deviceName).forEach {
            require(it.isNotBlank() && it.length <= 512 && it.none(Char::isISOControl) &&
                !DittoCotXml.containsSensitiveEnrollmentText(it)) { "Invalid PLI metadata" }
        }
        val marker = "<weartak_location timeMillis='$fixText'/></detail></event>"
        require(xml.endsWith(marker)) { "Invalid PLI location marker" }
        val detailStart = xml.indexOf("<detail>")
        require(detailStart >= 0)
        val baseDetail = xml.substring(detailStart, xml.length - marker.length) + "</detail>"
        DittoCotXml.parseDetail(baseDetail)
        val ditto = DittoCotXml.element("ditto", listOf(
            "a" to DittoCotXml.escape(metadata.peerKey), "ip" to "0.0.0.0",
            "version" to DittoCotXml.escape(metadata.sdkVersion),
            "deviceName" to DittoCotXml.escape(metadata.deviceName),
        ))
        val fullDetail = baseDetail.removeSuffix("</detail>") + ditto + "</detail>"
        val input = DittoTrackDocument.Input(
            deviceUid = deviceUid,
            peerKey = metadata.peerKey,
            callsign = contact.getAttribute("callsign"),
            timeMillis = eventTime,
            staleTimeMillis = staleTime,
            locationTimeMillis = fixTime,
            latitude = number(point, "lat"),
            longitude = number(point, "lon"),
            hae = number(point, "hae"),
            ce = floatAsDouble(point, "ce"),
            le = floatAsDouble(point, "le"),
            speed = floatNumber(track, "speed"),
            detailXml = fullDetail,
        )
        DittoTrackDocument.encode(input)
        return input
    }

    private fun timestamp(value: String): Long {
        val instant = try {
            Instant.parse(value)
        } catch (_: DateTimeParseException) {
            throw IllegalArgumentException("Invalid PLI timestamp")
        }
        require(instant.nano % 1_000_000 == 0) { "Invalid PLI timestamp precision" }
        return try {
            instant.toEpochMilli()
        } catch (_: ArithmeticException) {
            throw IllegalArgumentException("Invalid PLI timestamp")
        }
    }

    private fun number(element: Element, attribute: String): Double =
        element.getAttribute(attribute).toDoubleOrNull()?.takeIf(Double::isFinite)
            ?: throw IllegalArgumentException("Invalid PLI number")

    private fun floatNumber(element: Element, attribute: String): Float =
        element.getAttribute(attribute).toFloatOrNull()?.takeIf(Float::isFinite)
            ?: throw IllegalArgumentException("Invalid PLI number")

    private fun floatAsDouble(element: Element, attribute: String): Float {
        val value = number(element, attribute)
        val result = value.toFloat()
        require(result.isFinite() && result.toDouble() == value) { "Invalid PLI float precision" }
        return result
    }

    private fun org.w3c.dom.NamedNodeMap.hasExactly(vararg names: String): Boolean =
        length == names.size && names.all { getNamedItem(it) != null }

    private fun Element.directElements(): List<Element> {
        val result = mutableListOf<Element>()
        val nodes = childNodes
        for (i in 0 until nodes.length) {
            val child = nodes.item(i)
            if (child.nodeType == Node.ELEMENT_NODE) result.add(child as Element)
            else if ((child.nodeType == Node.TEXT_NODE || child.nodeType == Node.CDATA_SECTION_NODE) &&
                !child.nodeValue.isNullOrBlank()
            ) throw IllegalArgumentException("Unexpected PLI text")
        }
        return result
    }

    private fun Element.uniqueDirect(name: String): Element {
        val all = descendantsNamed(name)
        require(all.size == 1)
        val child = all.single()
        require(child.tagName == name && child.parentNode === this)
        return child
    }

    private fun Element.oneDirect(name: String): Element {
        val matches = directElements().filter { it.tagName == name || it.localName == name }
        require(matches.size == 1 && matches.single().tagName == name)
        return matches.single()
    }

    private fun Element.descendantsNamed(name: String): List<Element> {
        val all = getElementsByTagName("*")
        return (0 until all.length).map { all.item(it) as Element }.filter {
            it.tagName == name || it.localName == name
        }
    }
}
