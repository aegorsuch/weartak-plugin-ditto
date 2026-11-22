// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.document

import com.weartak.plugin.sdk.point.v1.PointOperationV1
import com.weartak.plugin.sdk.point.v1.PointContractV1

/**
 * Inactive marker-CoT subset. The caller must authenticate the host, bind the owner
 * and peer to this runtime, exclude binding revocation, and establish cutover ordering.
 * Staging is not native application and never grants publication or a durable-commit receipt.
 */
internal class PointHostIngress(
    private val inbox: PointOperationInbox,
    private val ledger: DittoPointLedger,
    private val historicalBaseline: ((String, String, String) -> DittoCotDocument?)? = null,
    private val acknowledgmentProven: (String) -> Boolean = { false },
) {
    init {
        require(inbox.access === ledger.access) { "Point stores require one access gate" }
    }

    data class Reconciliation(
        val outcome: PointOperationInbox.Outcome,
        val marker: DittoPointLedger.HostMarker,
    )

    data class NativeReconciliation(
        val outcome: PointOperationInbox.Outcome,
        val marker: DittoPointLedger.HostMarker,
        val observation: PointNativeTransaction.Outcome?,
    )

    /** Recovers local processing only from the exact scoped post-write ledger acknowledgment. */
    fun recoverLocal(
        domain: String,
        cutoverId: String,
        operation: PointOperationV1,
        payload: ByteArray,
        localOwner: String,
        localPeer: String,
        withBinding: ((() -> Unit) -> Unit),
    ): PointOperationInbox.Outcome {
        require(operation.owner == localOwner) { "Invalid point owner" }
        val bytes = payload.copyOf()
        return inbox.recoverLocal(domain, cutoverId, operation, bytes, withBinding) { tag ->
            val baseline = historicalBaseline?.invoke(cutoverId, operation.pointUid, localOwner)
            acknowledgmentProven(tag) &&
                ledger.locallyProcessed(operation, bytes, tag, baseline?.peer ?: localPeer, baseline)
        }
    }

    fun processedRevision(
        cutoverId: String,
        operation: PointOperationV1,
        payload: ByteArray,
        localOwner: String,
        localPeer: String,
    ): String {
        require(operation.owner == localOwner) { "Invalid point owner" }
        val baseline = historicalBaseline?.invoke(cutoverId, operation.pointUid, localOwner)
        val document = PointCotMaterializer.materialize(operation, payload, localOwner, baseline?.peer ?: localPeer)
        return DittoCotDocument.decode(document).fingerprint
    }

    /**
     * Source-only one-attempt path. The caller must prove binding, ordered cutover and ledger sync.
     * Native observations never promote the file inbox to a durable receipt.
     */
    fun applyNative(
        domain: String,
        cutoverId: String,
        operation: PointOperationV1,
        payload: ByteArray,
        localOwner: String,
        localPeer: String,
        withBinding: ((() -> Unit) -> Unit),
        syncLedger: () -> Unit,
        native: PointNativeTransaction,
    ): PointOperationInbox.Outcome {
        require(inbox.access === native.access) { "Point stores require one access gate" }
        return applyOnce(domain, cutoverId, operation, payload, localOwner, localPeer, withBinding, syncLedger, false) {
            request, data, _ ->
            if (request.kind == PointContractV1.UPSERT) {
                native.applyUpsert(domain, cutoverId, request, data, localOwner, localPeer) { it() }
            } else {
                native.applyDelete(domain, cutoverId, request, data, localOwner, localPeer) { it() }
            }
        }
    }

    /** A successful incumbent write and ledger acknowledgment are local processing only. */
    fun applyIncumbent(
        domain: String,
        cutoverId: String,
        operation: PointOperationV1,
        payload: ByteArray,
        localOwner: String,
        localPeer: String,
        withBinding: ((() -> Unit) -> Unit),
        syncLedger: () -> Unit,
        writer: DittoPointWriter,
    ): PointOperationInbox.Outcome {
        require(inbox.access === writer.access) { "Point writer requires one access gate" }
        return applyOnce(domain, cutoverId, operation, payload, localOwner, localPeer, withBinding, syncLedger, true) {
            _, _, document -> writer.write(document)
        }
    }

    private fun applyOnce(
        domain: String,
        cutoverId: String,
        operation: PointOperationV1,
        payload: ByteArray,
        localOwner: String,
        localPeer: String,
        withBinding: ((() -> Unit) -> Unit),
        syncLedger: () -> Unit,
        acknowledgeLocalWrite: Boolean,
        write: (PointOperationV1, ByteArray, Map<String, Any?>) -> Unit,
    ): PointOperationInbox.Outcome {
        var upsert: Map<String, Any?>? = null
        var deletion: DittoPointIngress.Point? = null
        var selectedPeer = localPeer
        return inbox.apply(domain, cutoverId, operation, payload, withBinding, { request, bytes ->
            if (acknowledgeLocalWrite) {
                historicalBaseline?.invoke(cutoverId, request.pointUid, localOwner)?.let {
                    selectedPeer = ledger.historicalPeer(it, localOwner)
                }
            }
            when (request.kind) {
                PointContractV1.UPSERT ->
                    upsert = PointCotMaterializer.materialize(request, checkNotNull(bytes), localOwner, selectedPeer)
                PointContractV1.DELETE ->
                    deletion = PointDeleteMaterializer.materialize(request, checkNotNull(bytes), localOwner, selectedPeer)
                else -> throw IllegalArgumentException("Unsupported native point operation")
            }
        }) { request, bytes ->
            val data = checkNotNull(bytes)
            val tag = PointOperationInbox.receiptTag(domain, cutoverId, request, data)
            val staged = if (upsert != null) {
                ledger.stageHostUpsert(checkNotNull(upsert), localOwner, selectedPeer, tag)
            } else {
                val point = checkNotNull(deletion)
                ledger.stageHostDelete(point.document.uid, localOwner, selectedPeer, point.document.fingerprint,
                    point.document.time, checkNotNull(point.deletedAt), tag)
            }
            if (staged) {
                ledger.attemptHeldWrite(request.pointUid, tag, { it() }, syncLedger, acknowledgeLocalWrite) { document ->
                    inbox.access.claimNative()
                    write(request, data, document)
                }
                if (acknowledgeLocalWrite) {
                    PointOperationInbox.ProvenEffect.LOCAL_PROCESSED
                } else {
                    PointOperationInbox.ProvenEffect.STAGED
                }
            } else if (acknowledgeLocalWrite) {
                PointOperationInbox.ProvenEffect.REJECTED
            } else {
                PointOperationInbox.ProvenEffect.STAGED
            }
        }
    }

    /** A native observation does not prove receipt-set continuity or release an uncertain intent. */
    fun reconcileNative(
        domain: String,
        cutoverId: String,
        operation: PointOperationV1,
        payload: ByteArray,
        localOwner: String,
        localPeer: String,
        withBinding: ((() -> Unit) -> Unit),
        native: PointNativeTransaction,
    ): NativeReconciliation {
        require(inbox.access === native.access) { "Point stores require one access gate" }
        val bytes = payload.copyOf()
        val tag = PointOperationInbox.receiptTag(domain, cutoverId, operation, bytes)
        var marker = DittoPointLedger.HostMarker.UNMATCHED
        var observation: PointNativeTransaction.Outcome? = null
        var failure: Exception? = null
        val outcome = inbox.lookup(domain, cutoverId, operation, bytes) { inspect ->
            withBinding {
                inspect()
                try {
                    marker = ledger.hostMarker(operation.pointUid, tag)
                    if (marker == DittoPointLedger.HostMarker.ATTEMPT_RECORDED) {
                        observation = native.lookup(domain, cutoverId, operation, bytes, localOwner, localPeer) { it() }
                    }
                } catch (error: Exception) {
                    failure = error
                    throw error
                }
            }
        }
        failure?.let { throw it }
        return if (outcome == PointOperationInbox.Outcome.UNCERTAIN) {
            NativeReconciliation(outcome, marker, observation)
        } else {
            NativeReconciliation(outcome, DittoPointLedger.HostMarker.UNMATCHED, null)
        }
    }

    fun stageUpsert(
        domain: String,
        cutoverId: String,
        operation: PointOperationV1,
        payload: ByteArray,
        localOwner: String,
        localPeer: String,
        withBinding: ((() -> Unit) -> Unit),
    ): PointOperationInbox.Outcome {
        var document: Map<String, Any?>? = null
        return inbox.apply(domain, cutoverId, operation, payload, withBinding, { request, bytes ->
            document = PointCotMaterializer.materialize(request, checkNotNull(bytes), localOwner, localPeer)
        }) { request, bytes ->
            val tag = PointOperationInbox.receiptTag(domain, cutoverId, request, bytes)
            if (ledger.stageHostUpsert(checkNotNull(document), localOwner, localPeer, tag)) {
                PointOperationInbox.ProvenEffect.STAGED
            } else {
                PointOperationInbox.ProvenEffect.REJECTED
            }
        }
    }

    /** Reports local records only; no marker proves native commit or permits a retry. */
    fun reconcile(
        domain: String,
        cutoverId: String,
        operation: PointOperationV1,
        payload: ByteArray,
        withBinding: ((() -> Unit) -> Unit),
    ): Reconciliation {
        var marker = DittoPointLedger.HostMarker.UNMATCHED
        var failure: Exception? = null
        val bytes = payload.copyOf()
        val tag = PointOperationInbox.receiptTag(domain, cutoverId, operation, bytes)
        val outcome = inbox.lookup(domain, cutoverId, operation, bytes) { inspect ->
            withBinding {
                inspect()
                try {
                    marker = ledger.hostMarker(operation.pointUid, tag)
                } catch (error: Exception) {
                    failure = error
                    throw error
                }
            }
        }
        failure?.let { throw it }
        return Reconciliation(outcome, if (outcome == PointOperationInbox.Outcome.UNCERTAIN) marker
            else DittoPointLedger.HostMarker.UNMATCHED)
    }
}
