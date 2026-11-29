// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.lifecycle

import android.util.Log
import com.weartak.plugin.ditto.document.DittoChatRetentionPolicy
import com.weartak.plugin.ditto.document.DittoCotXml
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import live.ditto.Ditto
import live.ditto.DittoQueryResult
import org.json.JSONObject

/**
 * Inactive until the lifecycle supplies a live authenticated session and a draining receiver.
 * The receiver must fence its own side effects against [valid].
 */
internal class DittoLiveSubscriptions(
    private val subscribe: (String) -> Closeable,
    private val observe: (String, (Snapshot, () -> Unit) -> Unit) -> Closeable,
    private val receive: (String, List<Map<String, Any?>>, () -> Boolean) -> Unit,
    private val valid: () -> Boolean,
    private val failed: () -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    /** Local-only eviction by legacy query; never a replicated delete. */
    private val evict: (collection: String, query: String) -> Unit = { _, _ -> },
    private val retention: Retention? = null,
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor {
        Thread(it, "ditto-observers").apply { isDaemon = true }
    },
) : AutoCloseable {
    internal interface Snapshot : Closeable {
        fun documents(): List<Map<String, Any?>>

        /** Unbounded per-document visit used only for local sensitive cleanup of rejected snapshots. */
        fun scan(valid: () -> Boolean, visit: (Map<String, Any?>) -> Unit) {
            for (document in documents()) {
                if (!valid()) return
                visit(document)
            }
        }
    }

    /** Persisted daily gate; the attempt is recorded before eviction so failures cannot loop. */
    internal interface Retention {
        fun due(now: Long): Boolean
        fun record(now: Long): Boolean
    }

    private val lock = Any()
    private val observers = mutableListOf<Closeable>()
    private var subscriptions = emptyList<Closeable>()
    private var started = false
    private var starting = false
    private var closed = false
    private var clean = true
    private var failureReported = false

    fun start() {
        synchronized(lock) {
            check(!started && !closed && valid()) { "Ditto observer session unavailable" }
            started = true
            starting = true
        }
        try {
            val cutoff = now()
            require(cutoff in 1..MAX_TIMESTAMP) { "Invalid subscription time" }
            retainChat(cutoff)
            val initial = newSubscriptions(cutoff)
            val installed = synchronized(lock) {
                if (closed) false else {
                    subscriptions = initial
                    true
                }
            }
            if (!installed) {
                initial.forEach { it.close() }
                error("Ditto observer session unavailable")
            }
            for (collection in COLLECTIONS) {
                check(active()) { "Ditto observer session unavailable" }
                val observer = observe(
                    "SELECT * FROM $collection WHERE format IS MISSING OR format IS NULL " +
                        "OR format != 'weartak-private-2'",
                ) { result, next ->
                    deliver(collection, result, next)
                }
                val accepted = synchronized(lock) {
                    if (closed) false else { observers += observer; true }
                }
                if (!accepted) {
                    observer.close()
                    error("Ditto observer session unavailable")
                }
            }
            executor.scheduleWithFixedDelay({
                try {
                    refresh()
                } catch (error: Exception) {
                    fail(error, "refresh")
                }
            }, REFRESH_MILLIS, REFRESH_MILLIS, TimeUnit.MILLISECONDS)
        } catch (error: Exception) {
            synchronized(lock) { clean = false }
            close()
            throw error
        } finally {
            synchronized(lock) { starting = false }
        }
    }

    private fun newSubscriptions(cutoff: Long): List<Closeable> {
        val created = mutableListOf<Closeable>()
        try {
            for (collection in COLLECTIONS) {
                check(active()) { "Ditto observer session unavailable" }
                val query = when (collection) {
                    "chat" -> DittoChatRetentionPolicy.subscriptionQuery(cutoff)
                    else -> {
                        val age = if (collection == "track") TRACK_AGE_MILLIS else OTHER_AGE_MILLIS
                        "SELECT * FROM $collection WHERE o > $cutoff OR b > ${cutoff - age}"
                    }
                }
                created += subscribe(query)
            }
            return created
        } catch (error: Exception) {
            created.asReversed().forEach {
                try {
                    it.close()
                } catch (closeError: Exception) {
                    error.addSuppressed(closeError)
                }
            }
            throw error
        }
    }

    private fun refresh() {
        if (synchronized(lock) { closed }) return
        check(active()) { "Ditto observer session unavailable" }
        val cutoff = now()
        require(cutoff in 1..MAX_TIMESTAMP) { "Invalid subscription time" }
        retainChat(cutoff)
        check(active()) { "Ditto observer session unavailable" }
        val replacement = newSubscriptions(cutoff)
        val previous = synchronized(lock) {
            if (closed) null else subscriptions.also { subscriptions = replacement }
        }
        if (previous == null) replacement.forEach { it.close() }
        else previous.forEach { it.close() }
    }

    /**
     * Legacy Core parity: V4 eviction resets replication epochs, so the chat subscription is closed
     * first and eviction runs at most once per persisted day. Inbox history is host-owned and kept.
     */
    private fun retainChat(cutoff: Long) {
        val gate = retention ?: return
        check(active()) { "Ditto observer session unavailable" }
        if (!gate.due(cutoff)) return
        check(active()) { "Ditto observer session unavailable" }
        if (!gate.record(cutoff)) {
            Log.w(TAG, "Chat retention gate unavailable; eviction deferred")
            return
        }
        val index = COLLECTIONS.indexOf("chat")
        val chat = synchronized(lock) {
            if (closed) return
            subscriptions.getOrNull(index)?.also {
                subscriptions = subscriptions.toMutableList().also { list -> list[index] = Closeable {} }
            }
        }
        chat?.close()
        try {
            check(active()) { "Ditto observer session unavailable" }
            evict("chat", DittoChatRetentionPolicy.expiredQuery(cutoff))
        } catch (error: Exception) {
            Log.w(TAG, "Chat retention eviction failed: ${error.javaClass.simpleName}")
        }
    }

    /** Local-only cleanup; failures retry on the next snapshot. Never logs document content. */
    private fun scrubSensitive(collection: String, document: Map<String, Any?>) {
        try {
            if (!active()) return
            if (!DittoCotXml.containsSensitiveDocument(document)) return
            if (!active()) return
            evict(collection, "_id == ${idLiteral(document["_id"])}")
        } catch (error: Exception) {
            Log.w(TAG, "Sensitive Ditto cleanup failed; retrying on the next snapshot")
        }
    }

    private fun deliver(collection: String, snapshot: Snapshot, next: () -> Unit) {
        val rejected = synchronized(lock) {
            if (closed || !valid()) return@synchronized true
            try {
                executor.execute {
                    var failure: Exception? = null
                    var stage = "documents"
                    try {
                        if (active()) {
                            val documents = snapshot.documents()
                            if (documents.size > MAX_DOCUMENTS) throw SnapshotTooLarge()
                            var textUnits = 0L
                            for (document in documents) {
                                textUnits += (document["r"] as? String)?.length ?: 0
                                textUnits += (document["msg"] as? String)?.length ?: 0
                                if (textUnits > MAX_TEXT_UNITS) throw SnapshotTooLarge()
                            }
                            check(active()) { "Ditto observer session unavailable" }
                            documents.forEach { scrubSensitive(collection, it) }
                            stage = "receive"
                            receive(collection, documents, ::active)
                        }
                    } catch (_: SnapshotTooLarge) {
                        // Legacy Core parity: reject this snapshot only and keep observing; limits stay enforced.
                        Log.w(TAG, "Ditto snapshot rejected: collection=$collection reason=too-large")
                        try {
                            if (active()) snapshot.scan(::active) { scrubSensitive(collection, it) }
                        } catch (_: Exception) {
                            Log.w(TAG, "Could not inspect rejected Ditto snapshot for cleanup")
                        }
                    } catch (error: Exception) {
                        failure = error
                    } finally {
                        try {
                            snapshot.close()
                        } catch (error: Exception) {
                            val first = failure
                            if (first == null) {
                                failure = error
                                stage = "close"
                            } else first.addSuppressed(error)
                        }
                        if (failure == null && active()) {
                            try {
                                next()
                            } catch (error: Exception) {
                                failure = error
                                stage = "next"
                            }
                        }
                        failure?.let { fail(it, stage, collection) }
                    }
                }
                false
            } catch (error: RejectedExecutionException) {
                true
            }
        }
        if (rejected) {
            try {
                snapshot.close()
            } catch (error: Exception) {
                fail(error, "close", collection)
                return
            }
            if (!synchronized(lock) { closed }) {
                fail(IllegalStateException("Ditto observer session unavailable"), "rejected", collection)
            }
        }
    }

    private fun active(): Boolean = synchronized(lock) { !closed && valid() }

    private fun fail(error: Exception, stage: String, collection: String? = null) {
        Log.w(TAG, failureSummary(error, stage, collection))
        val report = synchronized(lock) {
            clean = false
            if (failureReported) false else { failureReported = true; true }
        }
        close()
        if (report) failed()
    }

    override fun close() {
        val handles = synchronized(lock) {
            if (closed) return
            closed = true
            (observers + subscriptions).also {
                observers.clear()
                subscriptions = emptyList()
            }
        }
        handles.asReversed().forEach {
            try {
                it.close()
            } catch (error: Exception) {
                synchronized(lock) { clean = false }
                Log.w(TAG, "Ditto subscription close failed: ${error.javaClass.simpleName}")
            }
        }
        executor.shutdown()
    }

    fun awaitClosed(timeoutMillis: Long): Boolean {
        require(timeoutMillis > 0)
        val terminated = try {
            executor.awaitTermination(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        return terminated && synchronized(lock) { closed && !starting && clean }
    }

    /** Bounded per-snapshot rejection; never thrown for IPC or lifecycle failures. */
    internal class SnapshotTooLarge : IllegalStateException("Ditto snapshot too large")

    companion object {
        private val COLLECTIONS = listOf("track", "mapitem", "alert", "chat")
        private const val TRACK_AGE_MILLIS = 600_000L
        private const val OTHER_AGE_MILLIS = 86_400_000L
        private const val REFRESH_MILLIS = 3_600_000L
        private const val MAX_TIMESTAMP = 253402300799999L
        private const val MAX_DOCUMENTS = 4096
        private const val MAX_TEXT_UNITS = 2L * 1024 * 1024
        private const val TAG = "DittoSubscriptions"

        internal fun idLiteral(id: Any?): String = when (id) {
            is String -> JSONObject.quote(id)
            is Map<*, *> -> JSONObject(id).toString()
            is Number, is Boolean -> id.toString()
            else -> throw IllegalArgumentException("Unsupported Ditto document ID")
        }

        /** Non-secret diagnostics: stage, collection, exception class and first plugin frame only. */
        internal fun failureSummary(error: Exception, stage: String, collection: String?): String {
            val frame = error.stackTrace.firstOrNull { it.className.startsWith("com.weartak.plugin.ditto") }
                ?.let { "${it.fileName}:${it.lineNumber}" } ?: "unknown"
            return "Ditto subscriptions failed: stage=$stage collection=${collection ?: "-"} " +
                "error=${error.javaClass.simpleName} at=$frame"
        }

        fun forSdk(
            ditto: Ditto,
            receive: (String, List<Map<String, Any?>>, () -> Boolean) -> Unit,
            valid: () -> Boolean,
            failed: () -> Unit,
            retention: Retention?,
        ) = DittoLiveSubscriptions(
            subscribe = { ditto.sync.registerSubscription(it) },
            observe = { query, callback ->
                ditto.store.registerObserver(query, emptyMap()) { result: DittoQueryResult, next: () -> Unit ->
                    callback(object : Snapshot {
                        override fun documents(): List<Map<String, Any?>> =
                            result.items.let { items ->
                                if (items.size > MAX_DOCUMENTS) throw SnapshotTooLarge()
                                var textUnits = 0L
                                items.map { item ->
                                    item.value.toMap().also { document ->
                                        textUnits += (document["r"] as? String)?.length ?: 0
                                        textUnits += (document["msg"] as? String)?.length ?: 0
                                        if (textUnits > MAX_TEXT_UNITS) throw SnapshotTooLarge()
                                    }
                                }
                            }
                        override fun scan(valid: () -> Boolean, visit: (Map<String, Any?>) -> Unit) {
                            for (item in result.items) {
                                if (!valid()) return
                                try {
                                    visit(item.value.toMap())
                                } catch (_: Exception) {
                                    Log.w(TAG, "Could not inspect Ditto document for cleanup")
                                }
                            }
                        }
                        override fun close() = result.close()
                    }, next)
                }
            },
            receive = receive,
            valid = valid,
            failed = failed,
            evict = { collection, query ->
                @Suppress("DEPRECATION")
                ditto.store.collection(collection).find(query).evict()
            },
            retention = retention,
        )
    }
}
