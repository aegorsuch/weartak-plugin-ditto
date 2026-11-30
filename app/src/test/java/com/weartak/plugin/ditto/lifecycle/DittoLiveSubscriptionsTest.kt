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
    fun `oversized snapshot is rejected without routing and observation continues`() {
        val backend = Backend()
        val failures = AtomicInteger()
        val routed = CountDownLatch(1)
        val advanced = CountDownLatch(3)
        val live = DittoLiveSubscriptions(
            backend::subscribe, backend::observe,
            { _, documents, _ -> assertEquals(1, documents.size); routed.countDown() },
            { true }, { failures.incrementAndGet() },
        )
        live.start()
        val tooMany = Snapshot(List(4097) { emptyMap() })
        val tooMuchText = Snapshot(listOf(mapOf("msg" to "x".repeat(2 * 1024 * 1024 + 1))))
        val normal = Snapshot(listOf(mapOf("_id" to "synthetic")))
        val alert = checkNotNull(backend.callbacks["alert"])
        alert(tooMany) { advanced.countDown() }
        alert(tooMuchText) { advanced.countDown() }
        alert(normal) { advanced.countDown() }
        assertTrue(advanced.await(5, TimeUnit.SECONDS))
        assertTrue(routed.await(5, TimeUnit.SECONDS))
        assertTrue(tooMany.closed && tooMuchText.closed && normal.closed)
        assertEquals(0, failures.get())
        live.close()
        assertTrue(live.awaitClosed(5_000))
    }

    @Test
    fun `sensitive documents are locally evicted even from rejected snapshots`() {
        val backend = Backend()
        val evicted = java.util.Collections.synchronizedList(mutableListOf<Pair<String, String>>())
        val failures = AtomicInteger()
        val advanced = CountDownLatch(2)
        val routed = mutableListOf<Int>()
        val sensitive = mapOf("_id" to "synthetic-chat", "msg" to "#WearTAKCommand enrollServer synthetic")
        val encoded = mapOf("_id" to 7, "r" to "<detail><remarks>&#35;weartakcommand enrollserver</remarks></detail>")
        val live = DittoLiveSubscriptions(
            backend::subscribe, backend::observe,
            { _, documents, _ -> routed += documents.size },
            { true }, { failures.incrementAndGet() },
            evict = { collection, query ->
                evicted += collection to query
                if (query.contains("7")) throw IllegalStateException("synthetic eviction failure")
            },
        )
        live.start()
        val chat = checkNotNull(backend.callbacks["chat"])
        chat(Snapshot(listOf(sensitive, mapOf("_id" to "benign", "msg" to "hello"), encoded))) { advanced.countDown() }
        chat(Snapshot(List(4097) { mapOf("_id" to "bulk-$it") } + sensitive)) { advanced.countDown() }
        assertTrue(advanced.await(5, TimeUnit.SECONDS))
        live.close()
        assertTrue(live.awaitClosed(5_000))
        assertEquals(
            listOf(
                "chat" to "_id == \"synthetic-chat\"", "chat" to "_id == 7", "chat" to "_id == \"synthetic-chat\"",
            ),
            evicted.toList(),
        )
        assertEquals(listOf(3), routed)
        assertEquals(0, failures.get())
    }

    @Test
    fun `retired observer cannot evict from a queued oversized snapshot`() {
        val backend = Backend()
        val scanning = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val evictions = AtomicInteger()
        val live = DittoLiveSubscriptions(
            backend::subscribe, backend::observe, { _, _, _ -> fail("Unexpected delivery") },
            { true }, { fail("Unexpected failure") },
            evict = { _, _ -> evictions.incrementAndGet() },
        )
        val snapshot = object : DittoLiveSubscriptions.Snapshot {
            override fun documents(): List<Map<String, Any?>> = throw DittoLiveSubscriptions.SnapshotTooLarge()
            override fun scan(valid: () -> Boolean, visit: (Map<String, Any?>) -> Unit) {
                scanning.countDown()
                check(finish.await(5, TimeUnit.SECONDS))
                visit(mapOf("_id" to "synthetic", "msg" to "#WearTAKCommand enrollServer synthetic"))
            }
            override fun close() = Unit
        }
        try {
            live.start()
            checkNotNull(backend.callbacks["chat"])(snapshot) { fail("Retired observer advanced") }
            assertTrue(scanning.await(5, TimeUnit.SECONDS))
            live.close()
            assertFalse(live.awaitClosed(50))
            finish.countDown()
            assertTrue(live.awaitClosed(5_000))
            assertEquals(0, evictions.get())
        } finally {
            finish.countDown()
            live.close()
        }
    }

    @Test
    fun `chat retention evicts locally once per persisted day before subscribing`() {
        val prefs = org.robolectric.RuntimeEnvironment.getApplication()
            .getSharedPreferences("synthetic-retention-${java.util.UUID.randomUUID()}", android.content.Context.MODE_PRIVATE)
        val gate = DittoChatRetentionGate(prefs)
        fun run(now: Long, retention: DittoLiveSubscriptions.Retention): List<String> {
            val backend = Backend()
            val events = mutableListOf<String>()
            val live = DittoLiveSubscriptions(
                { query -> events += "subscribe"; backend.subscribe(query) }, backend::observe,
                { _, _, _ -> }, { true }, { fail("Unexpected failure") }, now = { now },
                evict = { collection, query -> events += "evict $collection $query" },
                retention = retention,
            )
            live.start()
            live.close()
            assertTrue(live.awaitClosed(5_000))
            return events
        }
        val day = 86_400_000L
        val first = run(100 * day, gate)
        assertEquals("evict chat o <= ${100 * day} || b <= ${99 * day}", first.first())
        assertEquals(4, first.count { it == "subscribe" })
        assertTrue(run(100 * day + day - 1, gate).none { it.startsWith("evict") })
        assertEquals(1, run(101 * day, gate).count { it.startsWith("evict") })
        val unpersisted = object : DittoLiveSubscriptions.Retention {
            override fun due(now: Long) = true
            override fun record(now: Long) = false
        }
        assertTrue(run(200 * day, unpersisted).none { it.startsWith("evict") })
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
