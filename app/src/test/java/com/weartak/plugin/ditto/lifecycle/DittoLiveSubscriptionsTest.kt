// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.lifecycle

import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DittoLiveSubscriptionsTest {
    private class Snapshot(private val entries: List<Map<String, Any?>>) : DittoLiveSubscriptions.Snapshot {
        @Volatile var closed = false
        override fun documents() = entries
        override fun close() { closed = true }
    }

    private class Backend {
        val queries = mutableListOf<String>()
        val observerQueries = mutableListOf<String>()
        val callbacks = mutableMapOf<String, (DittoLiveSubscriptions.Snapshot, () -> Unit) -> Unit>()
        val closes = AtomicInteger()
        fun subscribe(query: String): Closeable {
            queries += query
            return Closeable { closes.incrementAndGet() }
        }
        fun observe(query: String, callback: (DittoLiveSubscriptions.Snapshot, () -> Unit) -> Unit): Closeable {
            observerQueries += query
            callbacks[query.removePrefix("SELECT * FROM ").substringBefore(' ')] = callback
            return Closeable { closes.incrementAndGet() }
        }
    }

    @Test
    fun `native query profiles and observer completion follow receiver`() {
        val backend = Backend()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val next = CountDownLatch(1)
        val received = mutableListOf<String>()
        val live = DittoLiveSubscriptions(
            backend::subscribe, backend::observe,
            { collection, documents, valid ->
                assertTrue(valid())
                received += collection
                assertEquals("hello", documents.single()["msg"])
                entered.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
            },
            { true }, { fail("Unexpected failure") }, now = { 100_000_000L },
        )
        try {
            live.start()
            assertEquals(
                listOf(
                    "SELECT * FROM track WHERE o > 100000000 OR b > 99400000",
                    "SELECT * FROM mapitem WHERE o > 100000000 OR b > 13600000",
                    "SELECT * FROM alert WHERE o > 100000000 OR b > 13600000",
                    "SELECT * FROM chat WHERE (o IS MISSING OR o IS NULL OR o > 100000000) AND b > 13600000",
                ), backend.queries,
            )
            assertEquals(
                listOf("track", "mapitem", "alert", "chat").map {
                    "SELECT * FROM $it WHERE format IS MISSING OR format IS NULL OR format != 'weartak-private-2'"
                }, backend.observerQueries,
            )
            val snapshot = Snapshot(listOf(mapOf("msg" to "hello")))
            checkNotNull(backend.callbacks["chat"])(snapshot) { next.countDown() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(1, next.count)
            assertFalse(snapshot.closed)
            release.countDown()
            assertTrue(next.await(5, TimeUnit.SECONDS))
            assertTrue(snapshot.closed)
            assertEquals(listOf("chat"), received)
        } finally {
            release.countDown()
            live.close()
        }
        assertTrue(live.awaitClosed(5_000))
        assertEquals(8, backend.closes.get())
    }

    @Test
    fun `closing rejects late callback and drains active receiver`() {
        val backend = Backend()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val live = DittoLiveSubscriptions(
            backend::subscribe, backend::observe,
            { _, _, valid ->
                calls.incrementAndGet()
                entered.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
                assertFalse(valid())
            }, { true }, { fail("Unexpected failure") },
        )
        live.start()
        val first = Snapshot(emptyList())
        val late = Snapshot(emptyList())
        checkNotNull(backend.callbacks["track"])(first) { fail("Closed observer advanced") }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        live.close()
        checkNotNull(backend.callbacks["track"])(late) { fail("Late observer advanced") }
        assertTrue(late.closed)
        assertFalse(live.awaitClosed(50))
        release.countDown()
        assertTrue(live.awaitClosed(5_000))
        assertTrue(first.closed)
        assertEquals(1, calls.get())
    }

    @Test
    fun `oversized snapshot fails closed without routing`() {
        val backend = Backend()
        val failure = CountDownLatch(1)
        val live = DittoLiveSubscriptions(
            backend::subscribe, backend::observe,
            { _, _, _ -> fail("Oversized snapshot routed") },
            { true }, { failure.countDown() },
        )
        live.start()
        val snapshot = Snapshot(List(4097) { emptyMap() })
        checkNotNull(backend.callbacks["alert"])(snapshot) { fail("Oversized snapshot advanced") }
        assertTrue(failure.await(5, TimeUnit.SECONDS))
        assertFalse(live.awaitClosed(5_000))
        assertTrue(snapshot.closed)
    }

    @Test
    fun `failure summary locates stage without exception message`() {
        val error = IllegalArgumentException("secret-callsign payload")
        error.stackTrace = arrayOf(
            StackTraceElement("java.lang.Foo", "bar", "Foo.java", 1),
            StackTraceElement("com.weartak.plugin.ditto.document.DittoChatDocument", "decode", "DittoChatDocument.kt", 42),
        )
        val summary = DittoLiveSubscriptions.failureSummary(error, "receive", "chat")
        assertEquals(
            "Ditto subscriptions failed: stage=receive collection=chat error=IllegalArgumentException " +
                "at=DittoChatDocument.kt:42",
            summary,
        )
        assertFalse(summary.contains("secret"))
    }
}
