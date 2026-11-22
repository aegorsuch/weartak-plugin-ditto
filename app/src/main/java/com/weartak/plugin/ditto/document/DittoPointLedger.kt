// SPDX-License-Identifier: GPL-3.0-only
// Adapted from WearTAK core DittoPointLedger.kt at 00290203f9a6bb09870c53f2cdac0e110ed88125.
package com.weartak.plugin.ditto.document

import android.content.SharedPreferences
import android.util.Log
import com.weartak.plugin.sdk.point.v1.PointContractV1
import com.weartak.plugin.sdk.point.v1.PointOperationV1
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/** Persistent local ownership and publication intent; shared-key ownership is not a signature. */
internal class DittoPointLedger(preferences: SharedPreferences, internal val access: PointAccessGate = PointAccessGate.process) {
    enum class HostMarker { UNMATCHED, STAGED, ATTEMPT_RECORDED }
    private var revision = 0L
    private val records = access.runtime {
        revision = it
        PointRecordStore(preferences, MAX_ENTRIES, MAX_TOTAL_BYTES, MAX_RECORD_BYTES, ::validateRecord,
            access::poison, access::noteStoreChanged)
            .also {
                noteUncertainDirectAttempts(it)
                access.noteLedgerInstalled()
            }
    }
    private val mutableChanges = MutableStateFlow(0L)
    val changes = mutableChanges.asStateFlow()
    val generation: Long get() = changes.value

    fun hasPending(): Boolean = accessPoint { records.keys().any { records.read(it)!!.optBoolean("pending") } }

    fun hasRetryablePending(): Boolean = accessPoint {
        records.keys().any { records.read(it)!!.let { record ->
            record.optBoolean("pending") && !record.optBoolean("hostHeld") && record.optBoolean("directNeverDispatched")
        } }
    }

    fun owns(uid: String): Boolean = accessPoint { records.contains(DittoCotDocument.digest(uid)) }

    fun historicalPeer(baseline: DittoCotDocument, owner: String): String = accessPoint {
        val record = checkNotNull(records.read(DittoCotDocument.digest(baseline.uid))) {
            "Imported point ownership unavailable"
        }
        require(record.getString("owner") == owner && baseline.author == owner &&
            !record.getBoolean("deleted") && !record.optBoolean("hostHeld") && !record.optBoolean("pending")) {
            "Imported point ownership changed"
        }
        val current = DittoPointIngress.decodePoint(toMap(checkNotNull(record.optJSONObject("document"))))
        require(!current.deleted && current.document.peer == baseline.peer &&
            current.document.time >= baseline.time &&
            (current.document.time != baseline.time || current.document.fingerprint == baseline.fingerprint)) {
            "Imported point baseline changed"
        }
        baseline.peer
    }

    fun created(uid: String, owner: String) = accessPoint {
        access.checkPoint(uid)
        require(uid.isNotBlank() && uid.length <= 512 && uid.none(Char::isISOControl) &&
            !DittoCotXml.containsSensitiveEnrollmentText(uid) &&
            owner.isNotBlank() && owner.length <= 512 && owner.none(Char::isISOControl) &&
            !DittoCotXml.containsSensitiveEnrollmentText(owner)) {
            "Invalid local point identity"
        }
        val key = DittoCotDocument.digest(uid)
        require(!records.contains(key)) { "Ditto point UID already used; create a new UID" }
        records.save(key, JSONObject().put("uid", uid).put("owner", owner).put("deleted", false))
    }

    fun publish(document: Map<String, Any?>, write: (Map<String, Any?>) -> Unit): Boolean = accessPoint {
        val decoded = DittoCotDocument.decode(document)
        access.checkPoint(decoded.uid)
        val key = DittoCotDocument.digest(decoded.uid)
        val record = records.read(key) ?: return@accessPoint false
        check(!record.optBoolean("hostHeld")) { "Point held for host reconciliation" }
        require(record.getString("owner") == decoded.author) { "Ditto local point owner mismatch" }
        if (record.getBoolean("deleted")) return@accessPoint false
        require(DittoCotDocument.isMarkerType(decoded.type)) { "Not a supported Ditto point" }
        val previous = record.optJSONObject("document")
        if (previous != null) {
            val prior = DittoCotDocument.decode(toMap(previous))
            require(decoded.peer == prior.peer) { "Ditto point origin changed; create a new UID" }
            if (decoded.time < prior.time) return@accessPoint false
            require(decoded.time != prior.time || decoded.fingerprint == prior.fingerprint) {
                "Conflicting equal-time local point revision"
            }
        }
        val metadata = mapOf(
            "version" to 1, "owner" to decoded.author,
            "revision" to decoded.fingerprint, "deleted" to false,
        )
        val doc = document + (METADATA to metadata)
        record.remove("hostProcessedTag")
        record.put("document", JSONObject(doc)).put("pending", true).put("directNeverDispatched", true)
        records.save(key, record)
        mutableChanges.value++
        flush(key, record, write)
        true
    }

    fun delete(uid: String, owner: String, now: Long) = accessPoint {
        access.checkPoint(uid)
        val key = DittoCotDocument.digest(uid)
        val record = records.read(key) ?: return@accessPoint
        check(!record.optBoolean("hostHeld")) { "Point held for host reconciliation" }
        require(record.getString("owner") == owner) { "Cannot delete another local point owner" }
        if (record.getBoolean("deleted")) return@accessPoint
        val document = record.optJSONObject("document")
        if (document != null) {
            val metadata = document.getJSONObject(METADATA)
            metadata.put("deleted", true).put("deletedAt", maxOf(now, document.getLong("b")))
            document.put("_r", true).put("visible", false).put("f", false)
            record.put("pending", true).put("directNeverDispatched", true)
        }
        record.put("deleted", true)
        record.remove("hostProcessedTag")
        records.save(key, record)
        mutableChanges.value++
    }

    fun retry(write: (Map<String, Any?>) -> Unit, onError: (Exception) -> Unit) = accessPoint {
        records.keys().forEach { key ->
            try {
                val record = requireNotNull(records.read(key))
                if (record.optBoolean("pending") && !record.optBoolean("hostHeld")) {
                    access.checkPoint(record.getString("uid"))
                    flush(key, record, write)
                }
            } catch (error: Exception) {
                onError(error)
            }
        }
    }

    /** First cutover only: original records must still exactly match before any native effect. */
    fun hydrateOriginal(
        original: Map<String, String>,
        begin: () -> Unit,
        write: (Map<String, Any?>) -> Unit,
        complete: () -> Unit,
    ) = accessPoint {
        check(records.snapshot() == original) { "Imported point state changed before hydration" }
        val entries = original.keys.sorted().map { key ->
            val record = checkNotNull(records.read(key))
            check(!record.optBoolean("pending") && !record.optBoolean("hostHeld")) {
                "Pending point hydration unavailable"
            }
            access.checkPoint(record.getString("uid"))
            key to record
        }
        access.beginHydration()
        begin()
        entries.forEach { (key, record) ->
            if (record.has("document")) {
                record.put("pending", true).put("directNeverDispatched", true)
                records.save(key, record)
                flush(key, record, write)
            }
        }
        complete()
        access.completeHydration()
    }

    /**
     * Caller must authenticate localOwner/localPeer and validate the original operation payload.
     * Held records cannot publish until a separate cutover reconciliation protocol releases them.
     */
    fun stageHostUpsert(document: Map<String, Any?>, localOwner: String, localPeer: String, receiptTag: String): Boolean = accessPoint {
        require(hash.matches(receiptTag)) { "Invalid point receipt tag" }
        val decoded = DittoCotDocument.decode(document)
        access.checkHostStage(decoded.uid, receiptTag)
        require(decoded.author == localOwner && decoded.peer == localPeer &&
            DittoCotDocument.isMarkerType(decoded.type)) { "Invalid local point author or origin" }
        val key = DittoCotDocument.digest(decoded.uid)
        val record = records.read(key) ?: JSONObject()
            .put("uid", decoded.uid).put("owner", localOwner).put("deleted", false)
        require(record.getString("owner") == localOwner) { "Ditto local point owner mismatch" }
        check(!record.optBoolean("hostHeld")) { "Point held for host reconciliation" }
        if (record.getBoolean("deleted")) return@accessPoint false
        val prior = record.optJSONObject("document")?.let { DittoCotDocument.decode(toMap(it)) }
        if (prior != null) {
            require(prior.peer == localPeer) { "Ditto point origin changed; create a new UID" }
            if (decoded.time < prior.time) return@accessPoint false
            require(decoded.time != prior.time || decoded.fingerprint == prior.fingerprint) {
                "Conflicting equal-time local point revision"
            }
        }
        val metadata = mapOf("version" to 1, "owner" to localOwner, "revision" to decoded.fingerprint, "deleted" to false)
        record.remove("hostProcessedTag")
        record.remove("directNeverDispatched")
        record.put("document", JSONObject(document + (METADATA to metadata)))
            .put("pending", true).put("hostHeld", true).put("hostReceiptTag", receiptTag)
        records.save(key, record)
        mutableChanges.value++
        true
    }

    fun stageHostDelete(uid: String, owner: String, localPeer: String, revision: String, eventTime: Long, deletedAt: Long, receiptTag: String): Boolean =
        accessPoint {
            require(hash.matches(receiptTag)) { "Invalid point receipt tag" }
            access.checkHostStage(uid, receiptTag)
            val key = DittoCotDocument.digest(uid)
            val record = records.read(key) ?: return@accessPoint false
            require(record.getString("owner") == owner) { "Cannot delete another local point owner" }
            check(!record.optBoolean("hostHeld")) { "Point held for host reconciliation" }
            val document = record.optJSONObject("document") ?: return@accessPoint false
            val point = DittoPointIngress.decodePoint(toMap(document))
            require(point.document.peer == localPeer) { "Ditto point origin changed; create a new UID" }
            if (point.document.time != eventTime || point.document.fingerprint != revision) return@accessPoint false
            require(deletedAt >= eventTime && deletedAt <= MAX_TIMESTAMP) { "Invalid point deletion time" }
            if (record.getBoolean("deleted")) return@accessPoint false
            document.getJSONObject(METADATA).put("deleted", true).put("deletedAt", deletedAt)
            document.put("_r", true).put("visible", false).put("f", false)
            record.remove("hostProcessedTag")
            record.remove("directNeverDispatched")
            record.put("document", document).put("deleted", true).put("pending", true)
                .put("hostHeld", true).put("hostReceiptTag", receiptTag)
            records.save(key, record)
            mutableChanges.value++
            true
        }

    /** Local marker only; neither state proves a native outcome or authorizes another attempt. */
    fun hostMarker(uid: String, receiptTag: String): HostMarker = accessPoint {
        val record = records.read(DittoCotDocument.digest(uid))
        if (record == null || !record.optBoolean("hostHeld") || record.optString("hostReceiptTag") != receiptTag) {
            HostMarker.UNMATCHED
        } else if (record.optBoolean("hostNativeAttempted")) {
            HostMarker.ATTEMPT_RECORDED
        } else {
            HostMarker.STAGED
        }
    }

    fun locallyProcessed(
        operation: PointOperationV1,
        payload: ByteArray,
        receiptTag: String,
        expectedPeer: String,
        baseline: DittoCotDocument?,
    ): Boolean = accessPoint {
        val record = records.read(DittoCotDocument.digest(operation.pointUid)) ?: return@accessPoint false
        if (record.optBoolean("pending") || record.optBoolean("hostHeld") ||
            record.optString("hostProcessedTag") != receiptTag || record.optString("owner") != operation.owner) {
            return@accessPoint false
        }
        val stored = checkNotNull(record.optJSONObject("document"))
        val point = DittoPointIngress.decodePoint(toMap(stored))
        if (point.document.peer != expectedPeer ||
            baseline != null && (baseline.uid != point.document.uid || baseline.author != point.document.author ||
                point.document.time < baseline.time || point.document.time == baseline.time &&
                point.document.fingerprint != baseline.fingerprint)) return@accessPoint false
        try {
            when (operation.kind) {
                PointContractV1.UPSERT -> {
                    val expected = DittoCotDocument.decode(
                        PointCotMaterializer.materialize(operation, payload, operation.owner, point.document.peer),
                    )
                    !point.deleted && point.document.uid == operation.pointUid &&
                        point.document.author == operation.owner && point.document.fingerprint == expected.fingerprint &&
                        stored.optString("authorCs") == operation.authorCallsign &&
                        stored.optString("e") == operation.authorCallsign
                }
                PointContractV1.DELETE -> {
                    val expected = PointDeleteMaterializer.materialize(operation, payload, operation.owner, point.document.peer)
                    point.deleted && point.document.uid == expected.document.uid &&
                        point.document.author == expected.document.author &&
                        point.document.fingerprint == expected.document.fingerprint && point.deletedAt == expected.deletedAt
                }
                else -> false
            }
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    /**
     * Admission must synchronously exclude revocation and prove ordered cutover reconciliation.
     * syncLedger must prove the attempt marker is durable before invoking native code.
     * An attempt is never automatically repeated. Optional acknowledgment records only local
     * processing after the write returns and ledger state is persisted.
     */
    fun attemptHeldWrite(
        uid: String,
        receiptTag: String,
        withAdmission: ((() -> Unit) -> Unit),
        syncLedger: () -> Unit,
        acknowledgeLocalWrite: Boolean = false,
        write: (Map<String, Any?>) -> Unit,
    ) = accessPoint {
        access.checkHostAttempt(uid, receiptTag)
        var entered = false
        var failure: Exception? = null
        val active = AtomicBoolean(true)
        val caller = Thread.currentThread()
        try {
            withAdmission {
                check(active.get() && Thread.currentThread() === caller && !entered) { "Invalid point admission" }
                entered = true
                try {
                    val key = DittoCotDocument.digest(uid)
                    val record = checkNotNull(records.read(key)) { "Held point unavailable" }
                    check(record.optBoolean("hostHeld") && record.optBoolean("pending") &&
                        record.optString("hostReceiptTag") == receiptTag &&
                        !record.optBoolean("hostNativeAttempted")) { "Held point write unavailable" }
                    record.put("hostNativeAttempted", true)
                    records.save(key, record)
                    mutableChanges.value++
                    syncLedger()
                    write(toMap(record.getJSONObject("document")))
                    if (acknowledgeLocalWrite) {
                        syncLedger()
                        record.put("pending", false)
                        record.remove("hostHeld")
                        record.remove("hostReceiptTag")
                        record.remove("hostNativeAttempted")
                        record.put("hostProcessedTag", receiptTag)
                        records.save(key, record)
                        mutableChanges.value++
                    }
                } catch (error: Exception) {
                    failure = error
                    throw error
                }
            }
        } finally {
            active.set(false)
        }
        failure?.let { throw it }
        check(entered) { "Point admission unavailable" }
    }

    private fun <T> accessPoint(block: () -> T): T = access.runtime { current ->
        if (revision != current) {
            records.reload()
            noteUncertainDirectAttempts(records)
            access.noteLedgerInstalled()
            revision = current
        }
        block()
    }

    private fun flush(key: String, record: JSONObject, write: (Map<String, Any?>) -> Unit) {
        val uid = record.getString("uid")
        check(record.optBoolean("directNeverDispatched")) { "Point dispatch provenance unavailable" }
        record.remove("directNeverDispatched")
        record.put("directNativeAttempted", true)
        records.save(key, record)
        access.noteUncertainDirect(uid)
        access.directAttempt(uid) { write(toMap(record.getJSONObject("document"))) }
        record.put("pending", false)
        record.remove("directNativeAttempted")
        records.save(key, record)
        access.acknowledgeDirect(uid)
        mutableChanges.value++
    }

    private fun noteUncertainDirectAttempts(store: PointRecordStore) {
        store.keys().forEach { key ->
            val record = checkNotNull(store.read(key))
            if (record.optBoolean("pending") && !record.optBoolean("hostHeld") &&
                !record.optBoolean("directNeverDispatched")) {
                access.noteUncertainDirect(record.getString("uid"))
                Log.w("DittoPointLedger", "Pending point has uncertain native outcome")
            }
        }
    }

    companion object {
        const val METADATA = "weartakPoint"
        const val MAX_ENTRIES = 4096
        const val MAX_RECORD_BYTES = 384 * 1024
        const val MAX_TOTAL_BYTES = 8 * 1024 * 1024
        private const val MAX_TIMESTAMP = 253402300799999L
        private val hash = Regex("[0-9a-f]{64}")

        fun validateSnapshot(snapshot: Map<String, String>) =
            PointRecordStore.validateSnapshot(snapshot, MAX_ENTRIES, MAX_TOTAL_BYTES, MAX_RECORD_BYTES, ::validateRecord)

        fun importedBaseline(snapshot: Map<String, String>, uid: String, owner: String): DittoCotDocument? {
            val raw = snapshot[DittoCotDocument.digest(uid)] ?: return null
            val record = JSONObject(raw)
            require(record.getString("uid") == uid && record.getString("owner") == owner) {
                "Imported point owner mismatch"
            }
            if (record.getBoolean("deleted")) return null
            val document = record.optJSONObject("document") ?: return null
            val point = DittoPointIngress.decodePoint(toMap(document))
            require(!point.deleted && point.document.uid == uid && point.document.author == owner) {
                "Imported point baseline mismatch"
            }
            return point.document
        }

        private fun validateRecord(key: String, record: JSONObject) {
            val uid = record.get("uid") as? String
            val owner = record.get("owner") as? String
            val deleted = record.get("deleted") as? Boolean
            val pending = if (record.has("pending")) record.get("pending") as? Boolean else false
            val hostHeld = if (record.has("hostHeld")) record.get("hostHeld") as? Boolean else false
            val hostNativeAttempted = if (record.has("hostNativeAttempted")) record.get("hostNativeAttempted") as? Boolean else false
            val hostReceiptTag = if (record.has("hostReceiptTag")) record.get("hostReceiptTag") as? String else null
            val hostProcessedTag = if (record.has("hostProcessedTag")) record.get("hostProcessedTag") as? String else null
            val directNativeAttempted = if (record.has("directNativeAttempted")) record.get("directNativeAttempted") as? Boolean else false
            val directNeverDispatched = if (record.has("directNeverDispatched")) record.get("directNeverDispatched") as? Boolean else false
            check(uid != null && uid.isNotBlank() && uid.length <= 512 && uid.none(Char::isISOControl) &&
                !DittoCotXml.containsSensitiveEnrollmentText(uid) && key == DittoCotDocument.digest(uid) &&
                owner != null && owner.isNotBlank() && owner.length <= 512 &&
                owner.none(Char::isISOControl) && !DittoCotXml.containsSensitiveEnrollmentText(owner) &&
                deleted != null && pending != null && hostHeld != null && hostNativeAttempted != null &&
                directNativeAttempted != null && (!directNativeAttempted || pending && !hostHeld) &&
                directNeverDispatched != null &&
                (!directNeverDispatched || pending && !hostHeld && !directNativeAttempted) &&
                (!hostHeld || pending && hostReceiptTag != null && hash.matches(hostReceiptTag)) &&
                (!hostNativeAttempted || hostHeld) && (hostHeld || hostReceiptTag == null) &&
                (!record.has("hostProcessedTag") || hostProcessedTag != null &&
                    hash.matches(hostProcessedTag) && !hostHeld && !pending && record.has("document"))
            ) { "Invalid persisted local point" }
            if (!record.has("document")) {
                check(!pending) { "Invalid pending point without document" }
                return
            }
            val raw = record.get("document") as? JSONObject
            check(raw != null) { "Invalid persisted local point document" }
            val point = DittoPointIngress.decodePoint(toMap(raw))
            check(point.document.uid == uid && point.document.author == owner && point.deleted == deleted) {
                "Invalid persisted local point ownership"
            }
        }

        private fun toMap(json: JSONObject): Map<String, Any?> = json.keys().asSequence().associateWith {
            when (val value = json.get(it)) {
                is JSONObject -> toMap(value)
                JSONObject.NULL -> null
                else -> value
            }
        }
    }
}
