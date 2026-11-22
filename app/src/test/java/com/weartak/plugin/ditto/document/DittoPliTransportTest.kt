// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.document

import org.junit.Assert.*
import org.junit.Test

class DittoPliTransportTest {
    private val metadata = DittoPliTransport.Metadata("peer&1", "4.14.7", "Twatch")
    private val detail = "<detail><takv os='35'/><contact endpoint='*:-1:stcp' callsign='A&amp;B'/>" +
        "<uid Droid='watch'/><precisionlocation geopointsrc='GPS' altsrc='GPS'/>" +
        "<__group role='Team Member' name='Cyan'/><status battery='80'/>" +
        "<remarks>filtered</remarks><physiology/><track course='0.0' speed='1.25'/>"

    private fun pli(fix: Long = 1_699_999_998_000L, extra: String = ""): String =
        "<event version='2.0' uid='watch' type='a-f-G-U-C' time='2023-11-14T22:13:20Z' " +
            "start='2023-11-14T22:13:20Z' stale='2023-11-14T22:15:35Z' how='m-g' access='Undefined'>" +
            "<point lat='38.12345678901234' lon='-77.12345678901234' hae='100.0' ce='5.5' le='7.0'/>" +
            detail + extra + "<weartak_location timeMillis='$fix'/></detail></event>"

    @Test
    fun `maps lossless snapshot and live metadata to exact native track`() {
        val actual = DittoPliTransport.encode(pli(), metadata)
        val expected = DittoTrackDocument.encode(DittoTrackDocument.Input(
            deviceUid = "watch", peerKey = "peer&1", callsign = "A&B",
            timeMillis = 1_700_000_000_000L, staleTimeMillis = 1_700_000_135_000L,
            locationTimeMillis = 1_699_999_998_000L, latitude = 38.12345678901234,
            longitude = -77.12345678901234, hae = 100.0, ce = 5.5f, le = 7f, speed = 1.25f,
            detailXml = detail + "<ditto a='peer&amp;1' ip='0.0.0.0' version='4.14.7' " +
                "deviceName='Twatch'/></detail>",
        ))
        assertEquals(expected, actual)
        assertFalse(actual.getValue("r").toString().contains("weartak_location"))
        assertFalse(metadata.toString().contains("peer"))
    }

    @Test
    fun `old fix marker follows metadata only beyond three seconds`() {
        val atBoundary = DittoPliTransport.encode(pli(1_699_999_997_000L), metadata)["r"] as String
        val older = DittoPliTransport.encode(pli(1_699_999_996_999L), metadata)["r"] as String
        assertFalse(atBoundary.contains("weartak_location"))
        assertTrue(older.endsWith(
            "<ditto a='peer&amp;1' ip='0.0.0.0' version='4.14.7' deviceName='Twatch'/>" +
                "<weartak_location timeMillis='1699999996999'/></detail>",
        ))
    }

    @Test
    fun `preserves millisecond timestamps and float backed errors`() {
        val xml = pli(1_699_999_998_123L)
            .replace("2023-11-14T22:13:20Z", "2023-11-14T22:13:20.123Z")
            .replace("2023-11-14T22:15:35Z", "2023-11-14T22:15:35.987Z")
            .replace("ce='5.5'", "ce='${5.1f.toDouble()}'")
        val result = DittoPliTransport.encode(xml, metadata)
        assertEquals(1_700_000_000_123L, result["b"])
        assertEquals(1_700_000_135_987L, result["o"])
        assertEquals(5.1f.toDouble(), result["h"])
    }

    @Test
    fun `maps actual host fixture including nested physiology uid`() {
        val xml = "<?xml version='1.0' encoding='UTF-8' standalone='yes'?>" +
            "<event version='2.0' uid='watch&amp;1' type='a-f-G-U-C' time='2023-11-14T22:13:20.123Z' " +
            "start='2023-11-14T22:13:20.123Z' stale='2023-11-14T22:14:05.123Z' how='m-g' access='Undefined'>" +
            "<point lat='41.123456789123' lon='-87.987654321987' hae='123.456789' " +
            "ce='5.123456001281738' le='8.65432071685791'/>" +
            "<detail><takv os='34' version='5.8.4' device='robolectric robolectric' platform='WearTAK'/>" +
            "<contact endpoint='*:-1:stcp' callsign='A&amp;Bé'/><uid Droid='watch&amp;1'/>" +
            "<precisionlocation altsrc='FUSED' geopointsrc='FUSED'/><__group role='Medic' name='Blue'/>" +
            "<status battery='80'/><remarks>ready &lt;safe&gt;</remarks>" +
            "<physiology><device><model>WEAROS</model><uid>watch&amp;1</uid><bat>80</bat></device></physiology>" +
            "<track course='90.75' speed='3.125'/><weartak_location timeMillis='1700000000123'/></detail></event>"
        val expectedDetail = xml.substringAfter("<detail>").substringBefore("<weartak_location")
        val result = DittoPliTransport.encode(xml, metadata)
        assertEquals("watch&1", result["_id"])
        assertEquals("A&Bé", result["c"])
        assertEquals(1_700_000_000_123L, result["b"])
        assertEquals(1_700_000_045_123L, result["o"])
        assertEquals(5.123456f.toDouble(), result["h"])
        assertEquals(
            "<detail>" + expectedDetail +
                "<ditto a='peer&amp;1' ip='0.0.0.0' version='4.14.7' deviceName='Twatch'/></detail>",
            result["r"],
        )
    }

    @Test
    fun `rejects malformed or ambiguous profile and forged metadata`() {
        val valid = pli()
        val invalid = listOf(
            valid.replace("type='a-f-G-U-C'", "type='b-a-o'"),
            valid.replace("start='2023-11-14T22:13:20Z'", "start='2023-11-14T22:13:21Z'"),
            valid.replace("time='2023-11-14T22:13:20Z'", "time='2023-11-14T22:13:20.0001Z'"),
            valid.replace("Droid='watch'", "Droid='different'"),
            valid.replace("ce='5.5'", "ce='5.1'"),
            valid.replace("lat='38.12345678901234'", "lat='NaN'"),
            valid.replace("<track ", "<contact callsign='other'/><track "),
            valid.replace("<track ", "<ditto a='forged'/><track "),
            valid.replace("<track ", "<x:ditto xmlns:x='urn:test'/><track "),
            valid.replace("<track ", "<weartak_location timeMillis='1'/><track "),
            valid.replace("<track ", "<nested><weartak_location timeMillis='1'/></nested><track "),
            valid.replace("timeMillis='1699999998000'", "timeMillis='01699999998000'"),
            valid.replace("<weartak_location", "<!--comment--><weartak_location").replace(
                "/></detail></event>", "/> </detail></event>",
            ),
            valid.replace("<detail>", "<detail><remarks>&#35;weartakcommand enrollserver</remarks>"),
        )
        invalid.forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) { DittoPliTransport.encode(bad, metadata) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            DittoPliTransport.encode(valid, metadata.copy(peerKey = ""))
        }
    }

    @Test
    fun `enforces input byte limit including multibyte characters`() {
        val empty = pli(extra = "<remarks></remarks>")
        val padding = DittoPliTransport.MAX_INPUT_BYTES - empty.toByteArray(Charsets.UTF_8).size
        val atLimit = pli(extra = "<remarks>${"x".repeat(padding)}</remarks>")
        assertEquals(DittoPliTransport.MAX_INPUT_BYTES, atLimit.toByteArray(Charsets.UTF_8).size)
        DittoPliTransport.encode(atLimit, metadata)
        assertThrows(IllegalArgumentException::class.java) {
            DittoPliTransport.encode(atLimit.replaceFirst("x", "\u00e9"), metadata)
        }
    }
}
