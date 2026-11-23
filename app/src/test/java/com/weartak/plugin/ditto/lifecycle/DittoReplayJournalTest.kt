package com.weartak.plugin.ditto.lifecycle

import android.content.Context
import android.content.SharedPreferences
import com.weartak.plugin.ditto.document.DittoCotDocument
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DittoReplayJournalTest {
    private val now = 1_700_000_000_000L

    private fun preferences(): SharedPreferences = RuntimeEnvironment.getApplication()
        .getSharedPreferences("synthetic-replay-${UUID.randomUUID()}", Context.MODE_PRIVATE)

    private fun document(uid: String = "synthetic-1", time: Long = now, xml: String = "<event uid='$uid'/>",
                         type: String = "a-f-G", stale: Long = now + 60_000L) =
        DittoCotDocument(uid, "synthetic-peer", "synthetic-author", time, stale, type, xml)

    private fun chat(time: Long = now, id: String = "synthetic-msg", peer: String = "remote-peer",
                     sender: String = "remote-author") = mapOf<String, Any?>(
        "_id" to id, "_v" to 2, "_r" to false, "d" to sender, "e" to "REMOTE", "a" to peer, "room" to "All Chat Rooms",
        "roomId" to "All Chat Rooms", "parent" to "RootContactGroup", "msg" to "synthetic hello",
        "b" to time, "authorType" to "a-f-G-U-C", "authorLoc" to "38.0,-77.0",
    )

    @Test
    fun acceptedRevisionIsNotOfferedAgainAcrossRestart() {
        val prefs = preferences()
        val journal = DittoReplayJournal(prefs)
        val chat = document(type = "b-t-f")
        assertTrue(journal.shouldOffer(chat, false, now))
        journal.record(chat, false)
        assertFalse(journal.shouldOffer(chat, false, now))
        val restarted = DittoReplayJournal(prefs)
        assertFalse(restarted.shouldOffer(chat, false, now))
        assertFalse(restarted.shouldOffer(chat.copy(time = now - 1), false, now))
        assertTrue(restarted.shouldOffer(chat.copy(time = now + 1), false, now))
    }

    @Test
    fun unrecordedRevisionIsOfferedAgain() {
        val journal = DittoReplayJournal(preferences())
        val event = document()
        assertTrue(journal.shouldOffer(event, false, now))
        assertTrue(journal.shouldOffer(event, false, now))
    }

    @Test
    fun sameTimeNonChatIsReofferedOnlyWhenExpiryStateChanges() {
        val journal = DittoReplayJournal(preferences())
        val event = document()
        journal.record(event, false)
        assertFalse(journal.shouldOffer(event, false, now))
        assertTrue(journal.shouldOffer(event, true, now))
        journal.record(event, true)
        assertFalse(journal.shouldOffer(event, true, now))
        assertFalse(journal.shouldOffer(event.copy(xml = "<event uid='changed'/>"), true, now))
    }

    @Test
    fun fullJournalPrunesExpiredEntriesAndRejectsWhenStillFull() {
        val journal = DittoReplayJournal(preferences(), maxEntries = 2)
        journal.record(document("a", stale = now - 1), false)
        journal.record(document("b", stale = now + 60_000L), false)
        assertTrue(journal.shouldOffer(document("c"), false, now))
        journal.record(document("c"), false)
        assertThrows(IllegalArgumentException::class.java) { journal.shouldOffer(document("d"), false, now) }
    }

    @Test
    fun failedCommitFailsClosedAndLatchesStoreForProcess() {
        val prefs = preferences()
        val failing = object : SharedPreferences by prefs {
            // Simulates Android's in-memory update with a failed disk write: memory holds the value, commit fails.
            override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor by prefs.edit() {
                private val real = prefs.edit()
                override fun putString(key: String?, value: String?) = also { real.putString(key, value).apply() }
                override fun commit() = false
            }
        }
        val journal = DittoReplayJournal(failing)
        val event = document()
        assertThrows(IllegalStateException::class.java) { journal.record(event, false) }
        assertThrows(IllegalStateException::class.java) { journal.shouldOffer(event, false, now) }
        assertThrows(IllegalStateException::class.java) { journal.record(document("other"), false) }
        assertThrows(IllegalStateException::class.java) { DittoReplayJournal(failing) }
    }

    @Test
    fun commitExceptionFailsClosed() {
        val prefs = preferences()
        val throwing = object : SharedPreferences by prefs {
            override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor by prefs.edit() {
                override fun commit(): Boolean = throw RuntimeException("synthetic")
            }
        }
        val journal = DittoReplayJournal(throwing)
        assertThrows(IllegalStateException::class.java) { journal.record(document(), false) }
        assertThrows(IllegalStateException::class.java) { journal.shouldOffer(document(), false, now) }
    }

    @Test
    fun corruptOrWrongTypeEntriesBlockTheirKeyAndAreNeverPruned() {
        val prefs = preferences()
        val malformed = document("malformed")
        val wrongType = document("wrong-type")
        prefs.edit().putString(malformed.key, "not-a-watermark").putLong(wrongType.key, 7L).commit()
        val journal = DittoReplayJournal(prefs, maxEntries = 3)
        assertFalse(journal.shouldOffer(malformed.copy(time = now + 1), false, now))
        assertFalse(journal.shouldOffer(wrongType.copy(time = now + 1), false, now))
        assertThrows(IllegalStateException::class.java) { journal.record(malformed, false) }
        journal.record(document("a", stale = now - 1), false)
        assertTrue(journal.shouldOffer(document("b"), false, now))
        journal.record(document("b"), false)
        assertThrows(IllegalArgumentException::class.java) { journal.shouldOffer(document("c"), false, now) }
        assertEquals("not-a-watermark", prefs.getString(malformed.key, null))
        assertEquals(7L, prefs.all[wrongType.key])
    }

    @Test
    fun egressSkipsSelfExpiredAndReplayedChatAndRejectsFutureChat() {
        val journal = DittoReplayJournal(preferences())
        fun prepare(document: Map<String, Any?>, at: Long = now + 1_000L) =
            DittoPluginEngine.prepareCot("chat", document, "local-owner", "local-peer", journal, at)

        assertNull(prepare(chat(peer = "local-peer")))
        assertNull(prepare(chat(sender = "local-owner")))
        assertNull(prepare(chat(), at = now + DittoChatDocumentTtl + 1))
        assertThrows(IllegalArgumentException::class.java) {
            prepare(chat(time = now + DittoPluginEngine.MAX_FUTURE_MILLIS + 2_000L))
        }
        val fresh = prepare(chat())!!
        assertEquals("remote-author", fresh.document.author)
        assertFalse(fresh.expired)
        journal.record(fresh.document, fresh.expired)
        assertNull(prepare(chat()))
        assertTrue(prepare(chat(time = now + 1)) != null)
    }

    private val DittoChatDocumentTtl = com.weartak.plugin.ditto.document.DittoChatDocument.TTL_MILLIS
}
