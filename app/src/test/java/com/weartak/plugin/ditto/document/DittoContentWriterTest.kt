// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.document

import com.weartak.plugin.ditto.group.GroupBlobStore
import com.weartak.plugin.ditto.group.PrivateContentKind
import com.weartak.plugin.ditto.group.PrivateEnvelope
import com.weartak.plugin.ditto.group.PrivateGroups
import javax.crypto.spec.SecretKeySpec
import live.ditto.DittoDocumentId
import live.ditto.DittoWriteTransactionResult
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DittoContentWriterTest {
    private class Storage : GroupBlobStore {
        var value: ByteArray? = null
        override fun read(): ByteArray? = value?.copyOf()
        override fun write(bytes: ByteArray) { value = bytes.copyOf() }
    }

    private fun groups() = PrivateGroups.open(Storage(), SecretKeySpec(ByteArray(32), "AES"))
    private val chat =
        "<event version='2.0' uid='custom-event' type='b-t-f' how='h-g-i-g-o' access='Restricted' " +
            "time='2023-11-14T22:13:20Z' start='2023-11-14T22:13:21Z' stale='2023-11-14T22:14:20Z'>" +
            "<point lat='41' lon='-87' hae='156' ce='19' le='3'/>" +
            "<detail><__chat id='team' chatroom='Team' senderCallsign='ALICE' " +
            "messageId='message-1' parent='Group'><chatgrp id='team' uid0='alice' uid1='bob'/></__chat>" +
            "<link uid='alice' type='a-f-G-E' relation='p-p'/><remarks to='team'>Hello</remarks>" +
            "</detail></event>"
    private val alert = DittoMapDocument.Input(
        DittoMapDocument.Collection.ALERT, "alert", "alice", "ALICE", null, "peer",
        1_700_000_000_000, 1_700_000_060_000, 38.0, -77.0, 100.0, 5.0, 7.0,
        "m-g", "Undefined", "<detail><emergency/></detail>", "b-a-g",
    )

    @Test
    fun `chat and alert write into their native collections with verified receipts`() {
        val groups = groups()
        val collections = mutableListOf<String>()
        val writer = DittoContentWriter(groups) { collection, document ->
            collections += collection
            val id = DittoDocumentId(checkNotNull(document["_id"]) as String)
            TrackWriteReceipt(id, listOf(DittoWriteTransactionResult.Inserted(id, collection)))
        }
        writer.publishChat(chat, "peer", "alice") { true }
        writer.publishAlert(alert, "alice") { true }
        assertEquals(listOf("chat", "alert"), collections)
    }

    @Test
    fun `private chat and alert stay encrypted and revoked or foreign input cannot write`() {
        val groups = groups()
        groups.importMembership("private", ByteArray(16) { 1 }, ByteArray(32) { 2 }, select = true)
        var writes = 0
        val writer = DittoContentWriter(groups) { collection, document ->
            writes++
            val envelope = PrivateEnvelope.fromDocument(document)
            val kind = if (collection == "chat") PrivateContentKind.CHAT else PrivateContentKind.MAP
            assertEquals(kind, envelope.kind)
            val plaintext = groups.decrypt(envelope, kind)
            try {
                assertTrue(String(plaintext).contains(if (kind == PrivateContentKind.CHAT) "Hello" else "emergency"))
            } finally {
                plaintext.fill(0)
            }
            val id = DittoDocumentId("generated")
            TrackWriteReceipt(id, listOf(DittoWriteTransactionResult.Inserted(id, collection)))
        }
        writer.publishChat(chat, "peer", "alice") { true }
        writer.publishAlert(alert, "alice") { true }
        assertThrows(IllegalArgumentException::class.java) { writer.publishChat(chat, "peer", "bob") { true } }
        assertThrows(IllegalArgumentException::class.java) { writer.publishAlert(alert, "bob") { true } }
        assertThrows(IllegalStateException::class.java) { writer.publishChat(chat, "peer", "alice") { false } }
        assertEquals(2, writes)
    }

    @Test
    fun `incorrect receipt cannot report success`() {
        val writer = DittoContentWriter(groups()) { _, _ ->
            val id = DittoDocumentId("message-1")
            TrackWriteReceipt(id, listOf(DittoWriteTransactionResult.Inserted(id, "track")))
        }
        assertThrows(IllegalStateException::class.java) { writer.publishChat(chat, "peer", "alice") { true } }
    }
}
