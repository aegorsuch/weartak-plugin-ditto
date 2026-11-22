// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.document

import com.weartak.plugin.sdk.point.v1.PointOperationV1
import com.weartak.plugin.sdk.point.v1.PointContractV1
import java.util.concurrent.atomic.AtomicBoolean
import live.ditto.Ditto

/**
 * Inactive native transaction source. Admission must prove authenticated binding, import exclusion,
 * ordered cutover, and receipt isolation (including remote queries). Results are local observations,
 * not a wire receipt, proof of power-loss durability, or peer delivery.
 */
internal class PointNativeTransaction(
    private val transaction: ((Query) -> Outcome) -> Outcome,
    private val keys: () -> PointReceiptCipher.Keys,
    internal val access: PointAccessGate = PointAccessGate.process,
) {
    internal fun interface Query {
        fun execute(dql: String, args: Map<String, Any?>): List<Map<String, Any?>>
    }

    enum class Outcome { LOCAL_APPLIED, LOCAL_REJECTED, CONFLICT, ABSENT }

    fun applyUpsert(
        domain: String,
        cutoverId: String,
        operation: PointOperationV1,
        payload: ByteArray,
        localOwner: String,
        localPeer: String,
        withAdmission: ((() -> Unit) -> Unit),
    ): Outcome {
        require(payload.size <= DittoCotDocument.MAX_PAYLOAD_BYTES) { "Point payload exceeds limit" }
        val bytes = payload.copyOf()
        return apply(domain, cutoverId, operation, bytes, localOwner, localPeer, withAdmission) { query ->
            val document = PointCotMaterializer.materialize(operation, bytes, localOwner, localPeer)
            val decoded = DittoCotDocument.decode(document)
            val previous = selectPoint(query, decoded.uid)
            val accepted = previous?.let { raw ->
                val point = ownedPoint(raw, decoded.uid, localOwner, localPeer)
                !point.deleted && decoded.time >= point.document.time &&
                    (decoded.time != point.document.time || decoded.fingerprint == point.document.fingerprint)
            } ?: true
            if (accepted) {
                val metadata = mapOf(
                    "version" to 1, "owner" to localOwner,
                    "revision" to decoded.fingerprint, "deleted" to false,
                )
                query.execute(UPSERT_POINT, mapOf("document" to (document + (DittoPointLedger.METADATA to metadata))))
            }
            accepted
        }
    }

    fun applyDelete(
        domain: String,
        cutoverId: String,
        operation: PointOperationV1,
        payload: ByteArray,
        localOwner: String,
        localPeer: String,
        withAdmission: ((() -> Unit) -> Unit),
    ): Outcome {
        require(payload.size <= PointContractV1.MAX_POINT_RECORD_BYTES) {
            "Point deletion payload exceeds limit"
        }
        val bytes = payload.copyOf()
        return apply(domain, cutoverId, operation, bytes, localOwner, localPeer, withAdmission) { query ->
            val requested = PointDeleteMaterializer.materialize(operation, bytes, localOwner, localPeer)
            val raw = checkNotNull(selectPoint(query, requested.document.uid)) {
                "Native point baseline unavailable"
            }
            val previous = ownedPoint(raw, requested.document.uid, localOwner, localPeer)
            val accepted = previous.document.time == requested.document.time &&
                previous.document.fingerprint == requested.document.fingerprint &&
                (!previous.deleted || previous.deletedAt == requested.deletedAt)
            if (accepted && !previous.deleted) {
                val metadata = mapOf(
                    "version" to 1, "owner" to localOwner, "revision" to previous.document.fingerprint,
                    "deleted" to true, "deletedAt" to checkNotNull(requested.deletedAt),
                )
                val tombstone = (raw - "_c") + mapOf(
                    "_r" to true, "visible" to false, "f" to false, DittoPointLedger.METADATA to metadata,
                )
                query.execute(UPSERT_POINT, mapOf("document" to tombstone))
            }
            accepted
        }
    }

    fun lookup(
        domain: String,
        cutoverId: String,
        operation: PointOperationV1,
        payload: ByteArray,
        localOwner: String,
        localPeer: String,
        withAdmission: ((() -> Unit) -> Unit),
    ): Outcome {
        require(payload.size <= PointContractV1.MAX_POINT_RECORD_BYTES) {
            "Point payload exceeds limit"
        }
        val bytes = payload.copyOf()
        val operationKey = PointOperationInbox.operationKey(domain, cutoverId, operation)
        val digest = PointOperationInbox.requestDigest(operation, bytes)
        val binding = binding(operation, localOwner, localPeer)
        return admitted(withAdmission) {
            val cipher = PointReceiptCipher(keys())
            val id = cipher.id(operationKey)
            transaction { query ->
                checkSentinel(query, cipher)
                selectReceipt(query, id)?.let { existing(it, id, digest, binding, cipher) } ?: Outcome.ABSENT
            }
        }
    }

    private fun apply(
        domain: String,
        cutoverId: String,
        operation: PointOperationV1,
        payload: ByteArray,
        localOwner: String,
        localPeer: String,
        withAdmission: ((() -> Unit) -> Unit),
        effect: (Query) -> Boolean,
    ): Outcome {
        val operationKey = PointOperationInbox.operationKey(domain, cutoverId, operation)
        val digest = PointOperationInbox.requestDigest(operation, payload)
        val binding = binding(operation, localOwner, localPeer)
        return admitted(withAdmission) {
            access.checkTransactionWrite(operation.pointUid)
            val cipher = PointReceiptCipher(keys())
            val id = cipher.id(operationKey)
            transaction { query ->
                checkSentinel(query, cipher)
                selectReceipt(query, id)?.let { existing(it, id, digest, binding, cipher) } ?: run {
                    check(query.execute(COUNT_RECEIPTS, emptyMap()).size < MAX_RECEIPTS + 1) {
                        "Native point receipt capacity reached"
                    }
                    val outcome = if (effect(query)) Outcome.LOCAL_APPLIED else Outcome.LOCAL_REJECTED
                    query.execute(INSERT_RECEIPT, mapOf("document" to mapOf(
                        "_id" to id,
                        "sealed" to cipher.sealReceipt(id, PointReceiptCipher.Receipt(digest, binding, outcome)),
                    )))
                    outcome
                }
            }
        }
    }

    private fun selectPoint(query: Query, uid: String): Map<String, Any?>? {
        val rows = query.execute(SELECT_POINT, mapOf("id" to uid))
        check(rows.size <= 1) { "Ambiguous native point" }
        return rows.singleOrNull()
    }

    private fun ownedPoint(raw: Map<String, Any?>, uid: String, owner: String, peer: String): DittoPointIngress.Point {
        val point = DittoPointIngress.decodePoint(raw)
        require(point.document.uid == uid && point.document.author == owner && point.document.peer == peer) {
            "Native point ownership mismatch"
        }
        return point
    }

    private fun selectReceipt(query: Query, id: String): Map<String, Any?>? {
        val rows = query.execute(SELECT_RECEIPT, mapOf("id" to id))
        check(rows.size <= 1) { "Ambiguous native point receipt" }
        return rows.singleOrNull()
    }

    private fun checkSentinel(query: Query, cipher: PointReceiptCipher) {
        val sentinel = checkNotNull(selectReceipt(query, PointReceiptCipher.SENTINEL_ID)) {
            "Native point receipt key continuity unavailable"
        }
        check(sentinel["_id"] == PointReceiptCipher.SENTINEL_ID && sentinel["sealed"] is String) {
            "Invalid native receipt key sentinel"
        }
        cipher.checkSentinel(sentinel["sealed"] as String)
    }

    private fun binding(operation: PointOperationV1, owner: String, peer: String): String {
        require(operation.owner == owner && owner.isNotBlank() && peer.isNotBlank() &&
            owner.length <= 512 && peer.length <= 512 &&
            owner.none(Char::isISOControl) && peer.none(Char::isISOControl) &&
            Charsets.UTF_8.newEncoder().canEncode(owner) && Charsets.UTF_8.newEncoder().canEncode(peer)) {
            "Invalid native point binding"
        }
        return DittoCotDocument.digest("$owner\u0000$peer")
    }

    private fun existing(
        record: Map<String, Any?>, id: String, digest: String, binding: String, cipher: PointReceiptCipher,
    ): Outcome {
        check(record["_id"] == id && record["sealed"] is String) {
            "Invalid native point receipt"
        }
        val receipt = cipher.openReceipt(id, record["sealed"] as String)
        check(receipt.binding == binding) { "Native point binding changed" }
        return if (receipt.digest == digest) receipt.outcome else Outcome.CONFLICT
    }

    private fun admitted(withAdmission: ((() -> Unit) -> Unit), action: () -> Outcome): Outcome = access.runtime {
        val active = AtomicBoolean(true)
        val caller = Thread.currentThread()
        var entered = false
        var result: Outcome? = null
        var failure: Exception? = null
        try {
            withAdmission {
                check(active.get() && Thread.currentThread() === caller && !entered) { "Invalid native point admission" }
                entered = true
                try {
                    access.claimNative()
                    result = action()
                } catch (error: Exception) {
                    failure = error
                    throw error
                }
            }
        } finally {
            active.set(false)
        }
        failure?.let { throw it }
        check(entered) { "Native point admission unavailable" }
        checkNotNull(result)
    }

    companion object {
        private const val MAX_RECEIPTS = 4096
        private const val SELECT_RECEIPT = "SELECT * FROM weartak_point_receipts WHERE _id = :id LIMIT 2"
        private const val COUNT_RECEIPTS = "SELECT _id FROM weartak_point_receipts LIMIT 4097"
        private const val INSERT_RECEIPT = "INSERT INTO weartak_point_receipts DOCUMENTS (:document)"
        private const val SELECT_POINT = "SELECT * FROM mapitem WHERE _id = :id LIMIT 2"
        private const val UPSERT_POINT = "INSERT INTO mapitem DOCUMENTS (:document) ON ID CONFLICT DO UPDATE"

        fun forSdk(ditto: Ditto, keys: () -> PointReceiptCipher.Keys): PointNativeTransaction = PointNativeTransaction({ action ->
            ditto.store.transactionBlocking<Outcome>(hint = "point operation") { tx ->
                action(Query { dql, args ->
                    tx.executeBlocking(dql, args).use { result ->
                        result.items.map { it.value.toMap() }
                    }
                })
            }
        }, keys)
    }
}
