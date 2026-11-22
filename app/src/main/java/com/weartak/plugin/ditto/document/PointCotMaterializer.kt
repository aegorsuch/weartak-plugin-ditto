// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.document

import com.weartak.plugin.sdk.point.v1.PointContractV1
import com.weartak.plugin.sdk.point.v1.PointOperationV1
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.DateTimeException
import java.time.Instant
import java.util.ArrayDeque
import org.w3c.dom.Element
import org.w3c.dom.Node

/** Inactive marker profile; ownership and peer identity must come from the authenticated runtime. */
internal object PointCotMaterializer {
    fun materialize(
        operation: PointOperationV1,
        payload: ByteArray,
        localOwner: String,
        localPeer: String,
    ): Map<String, Any?> {
        require(operation.kind == PointContractV1.UPSERT &&
            operation.payloadKind == PointContractV1.PAYLOAD_COT_UTF8 &&
            operation.owner == localOwner && payload.size <= DittoCotDocument.MAX_PAYLOAD_BYTES) {
            "Invalid point upsert"
        }
        val xml = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(payload)).toString()
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw IllegalArgumentException("Invalid point UTF-8")
        }
        val event = DittoCotXml.parseEvent(xml)
        validateTreeBounds(event)
        require(!DittoCotXml.containsSensitiveEnrollment(xml, event) &&
            event.getAttribute("version") == "2.0" &&
            event.getAttribute("uid") == operation.pointUid &&
            event.getAttribute("how") == "h-g-i-g-o" &&
            event.getAttribute("access") == "Undefined" &&
            DittoCotDocument.isMarkerType(event.getAttribute("type"))) { "Invalid marker event" }
        val allowed = setOf("version", "uid", "type", "time", "start", "stale", "how", "access", "pks")
        require((0 until event.attributes.length).all { event.attributes.item(it).nodeName in allowed }) {
            "Unsupported marker event attribute"
        }
        if (event.hasAttribute("pks")) require(event.getAttribute("pks") == localPeer) { "Invalid point origin" }
        val time = timestamp(event, "time")
        require(time == operation.eventTimeMillis && timestamp(event, "start") == time) { "Invalid point time" }
        val stale = timestamp(event, "stale")
        val children = elements(event)
        require(children.size == 2 && children[0].tagName == "point" && children[1].tagName == "detail") {
            "Invalid marker structure"
        }
        val point = children[0]
        val expected = setOf("lat", "lon", "hae", "ce", "le")
        require(point.attributes.length == expected.size &&
            (0 until point.attributes.length).all { point.attributes.item(it).nodeName in expected } &&
            elements(point).isEmpty()) { "Invalid marker location" }
        val detail = children[1]
        val contacts = detail.getElementsByTagName("contact")
        require(contacts.length == 1) { "Invalid marker contact" }
        val contact = contacts.item(0) as Element
        require(contact.parentNode === detail && contact.hasAttribute("callsign") &&
            contact.getAttribute("callsign").isNotBlank()) { "Invalid marker contact" }
        val detailXml = DittoCotXml.eventDetail(xml)
        val document = DittoMapDocument.encode(DittoMapDocument.Input(
            collection = DittoMapDocument.Collection.MAPITEM,
            uid = operation.pointUid,
            authorUid = localOwner,
            authorCallsign = checkNotNull(operation.authorCallsign),
            eventCallsign = contact.getAttribute("callsign"),
            peerKey = localPeer,
            timeMillis = time,
            staleMillis = stale,
            latitude = number(point, "lat"),
            longitude = number(point, "lon"),
            hae = number(point, "hae"),
            ce = number(point, "ce"),
            le = number(point, "le"),
            how = event.getAttribute("how"),
            access = event.getAttribute("access"),
            detailXml = detailXml,
            type = event.getAttribute("type"),
        ))
        require(operation.revision == null || operation.revision == DittoCotDocument.decode(document).fingerprint) {
            "Point revision does not match reconstructed CoT"
        }
        return document
    }

    private fun timestamp(event: Element, attribute: String): Long {
        val instant = try {
            Instant.parse(event.getAttribute(attribute))
        } catch (_: DateTimeException) {
            throw IllegalArgumentException("Invalid marker timestamp")
        }
        require(instant.nano % 1_000_000 == 0) { "Invalid marker timestamp precision" }
        return try {
            instant.toEpochMilli()
        } catch (_: ArithmeticException) {
            throw IllegalArgumentException("Invalid marker timestamp")
        }
    }

    private fun number(point: Element, name: String): Double =
        point.getAttribute(name).toDoubleOrNull()?.takeIf(Double::isFinite)
            ?: throw IllegalArgumentException("Invalid marker coordinate")

    private fun elements(parent: Element): List<Element> {
        val result = mutableListOf<Element>()
        val children = parent.childNodes
        for (index in 0 until children.length) {
            val child = children.item(index)
            when (child.nodeType) {
                Node.ELEMENT_NODE -> result.add(child as Element)
                Node.TEXT_NODE, Node.CDATA_SECTION_NODE ->
                    require(child.nodeValue.isNullOrBlank()) { "Unexpected marker text" }
            }
        }
        return result
    }

    private fun validateTreeBounds(root: Element) {
        val nodes = ArrayDeque<Pair<Node, Int>>()
        nodes.add(root to 1)
        var count = 0
        while (nodes.isNotEmpty()) {
            val (node, depth) = nodes.removeLast()
            require(++count <= 4096 && depth <= 64) { "Marker XML structure exceeds limits" }
            val children = node.childNodes
            for (index in 0 until children.length) nodes.add(children.item(index) to depth + 1)
        }
    }
}
