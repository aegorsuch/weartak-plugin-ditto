// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
class IdentitySummaryTest {
    @Test
    fun `session renewal advances revision and rejects old callbacks`() {
        val summary = IdentitySummary()
        val initial = checkNotNull(summary.snapshot())
        assertEquals(setOf("version", "revision", "availability"), initial.keySet())
        val first = summary.beginSession("first")
        assertThrows(IllegalStateException::class.java) { summary.beginSession("overlap") }
        assertTrue(summary.publish(first, IdentitySummary.Source.CUSTOM, true, false))
        val active = checkNotNull(summary.snapshot())
        assertEquals(
            setOf("version", "revision", "availability", "sessionId", "source",
                "identitySettingsReady", "diagnosticsReady"),
            active.keySet(),
        )
        assertEquals(1, active.getInt("availability"))
        assertEquals("first", active.getString("sessionId"))
        assertEquals(2, active.getInt("source"))
        assertTrue(active.getBoolean("identitySettingsReady"))
        assertFalse(active.getBoolean("diagnosticsReady"))
        val activeRevision = active.getLong("revision")
        assertTrue(summary.revoke(first))
        val revoked = checkNotNull(summary.snapshot())
        assertEquals(0, revoked.getInt("availability"))
        assertTrue(revoked.getLong("revision") > activeRevision)
        val second = summary.beginSession("second")
        assertFalse(summary.publish(first, IdentitySummary.Source.COMMUNITY, true, true))
        assertFalse(summary.revoke(first))
        assertTrue(summary.publish(second, IdentitySummary.Source.NONE, false, false))
        val renewed = checkNotNull(summary.snapshot())
        assertTrue(renewed.getLong("revision") > revoked.getLong("revision"))
        assertEquals("second", renewed.getString("sessionId"))
        assertEquals(3, renewed.getInt("source"))
    }

    @Test
    fun `unavailable and readiness changes are revisioned but identical reads are stable`() {
        val summary = IdentitySummary()
        val session = summary.beginSession("session")
        assertTrue(summary.publish(session, IdentitySummary.Source.COMMUNITY, false, false))
        val revision = checkNotNull(summary.snapshot()).getLong("revision")
        assertTrue(summary.publish(session, IdentitySummary.Source.COMMUNITY, false, false))
        assertEquals(revision, checkNotNull(summary.snapshot()).getLong("revision"))
        assertTrue(summary.publish(session, IdentitySummary.Source.COMMUNITY, false, true))
        assertTrue(checkNotNull(summary.snapshot()).getLong("revision") > revision)
        assertTrue(summary.unavailable(session))
        val unavailable = checkNotNull(summary.snapshot())
        assertEquals(setOf("version", "revision", "availability"), unavailable.keySet())
        assertEquals(0, unavailable.getInt("availability"))
        assertTrue(summary.publish(session, IdentitySummary.Source.COMMUNITY, false, false))
        assertTrue(checkNotNull(summary.snapshot()).getLong("revision") > unavailable.getLong("revision"))
    }

    @Test
    fun `closed binding fences old session and new instance resets revision`() {
        val old = IdentitySummary()
        val session = old.beginSession("session")
        assertTrue(old.publish(session, IdentitySummary.Source.CUSTOM, false, false))
        old.close()
        assertNull(old.snapshot())
        assertFalse(old.publish(session, IdentitySummary.Source.NONE, true, true))
        assertFalse(old.revoke(session))
        assertThrows(IllegalStateException::class.java) { old.beginSession("later") }
        val next = IdentitySummary()
        assertEquals(1L, checkNotNull(next.snapshot()).getLong("revision"))
        assertFalse(next.publish(session, IdentitySummary.Source.NONE, true, true))
    }

    @Test
    fun `overflow withdraws summary until new binding`() {
        val summary = IdentitySummary(Long.MAX_VALUE - 1)
        val session = summary.beginSession("session")
        assertEquals(Long.MAX_VALUE, checkNotNull(summary.snapshot()).getLong("revision"))
        assertFalse(summary.publish(session, IdentitySummary.Source.COMMUNITY, false, false))
        assertNull(summary.snapshot())
        assertThrows(IllegalStateException::class.java) { summary.beginSession("new") }
        assertNotNull(IdentitySummary().snapshot())
    }

    @Test
    fun `session ID is bounded and well formed`() {
        for (invalid in listOf("", " ", "a\nb", "x".repeat(129), "\uD800", "\uDC00", "\u00e9".repeat(65))) {
            assertThrows(IllegalArgumentException::class.java) { IdentitySummary().beginSession(invalid) }
        }
        IdentitySummary().beginSession("x".repeat(128))
        IdentitySummary().beginSession("\u00e9".repeat(64))
        IdentitySummary().beginSession("\uD83D\uDE00")
    }

    @Test
    fun `late callback cannot publish after session replacement`() {
        val summary = IdentitySummary()
        val first = summary.beginSession("first")
        val release = CountDownLatch(1)
        val result = AtomicBoolean(true)
        val callback = Thread {
            check(release.await(5, TimeUnit.SECONDS))
            result.set(summary.publish(first, IdentitySummary.Source.CUSTOM, true, true))
        }
        callback.start()
        try {
            assertTrue(summary.revoke(first))
            val second = summary.beginSession("second")
            assertTrue(summary.publish(second, IdentitySummary.Source.NONE, false, false))
        } finally {
            release.countDown()
            callback.join(5000)
        }
        assertFalse(callback.isAlive)
        assertFalse(result.get())
        val current = checkNotNull(summary.snapshot())
        assertEquals("second", current.getString("sessionId"))
        assertEquals(3, current.getInt("source"))
    }
}
