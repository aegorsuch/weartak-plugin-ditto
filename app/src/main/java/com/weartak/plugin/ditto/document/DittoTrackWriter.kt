// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.document

import com.weartak.plugin.ditto.group.PrivateGroups
import java.util.Collections
import live.ditto.Ditto
import live.ditto.DittoDocumentId
import live.ditto.DittoWriteTransactionResult

internal data class TrackWriteReceipt(
    val id: DittoDocumentId,
    val results: List<DittoWriteTransactionResult>,
)

internal class InvalidPliException : IllegalArgumentException("Invalid self PLI")

/** Converts PLI to a Ditto document; callers must enforce session validity and authorship. */
internal class DittoTrackWriter(
    private val groups: PrivateGroups,
    private val write: (Map<String, Any?>) -> TrackWriteReceipt,
) {
    fun publish(
        xml: String,
        metadata: DittoPliTransport.Metadata,
        expectedUid: String? = null,
        leaseValid: () -> Boolean = { true },
    ) {
        val input = try {
            DittoPliTransport.parse(xml, metadata)
        } catch (_: IllegalArgumentException) {
            throw InvalidPliException()
        }
        if (expectedUid != null && input.deviceUid != expectedUid) throw InvalidPliException()
        val prepared = groups.prepareTrack(input)
        groups.writePreparedTrack(prepared) { document ->
            check(leaseValid()) { "Inactive ownership lease" }
            writeChecked(COLLECTION, document, write)
        }
    }

    companion object {
        private const val COLLECTION = "track"

        fun forSdk(groups: PrivateGroups, ditto: Ditto): DittoTrackWriter =
            DittoTrackWriter(groups) { document -> sdkWrite(ditto, COLLECTION, document) }
    }
}

internal fun sdkWrite(ditto: Ditto, collection: String, document: Map<String, Any?>): TrackWriteReceipt {
    var id: DittoDocumentId? = null
    val results = ditto.store.write { transaction ->
        check(id == null) { "Ditto transaction invoked more than once" }
        id = transaction.scoped(collection).upsert(document)
    }
    return TrackWriteReceipt(checkNotNull(id) { "Ditto transaction did not run" }, results)
}

internal fun writeChecked(
    collection: String,
    document: Map<String, Any?>,
    write: (Map<String, Any?>) -> TrackWriteReceipt,
) {
    require(document.values.all {
        it == null || it is String || it is Boolean || it is Int || it is Long || it is Float || it is Double
    }) { "Invalid Ditto document" }
    val snapshot = Collections.unmodifiableMap(LinkedHashMap(document))
    val receipt = write(snapshot)
    checkWriteReceipt(collection, snapshot, receipt)
}

internal fun checkWriteReceipt(collection: String, document: Map<String, Any?>, receipt: TrackWriteReceipt) {
    check(document["_id"] == null || receipt.id.value == document["_id"]) {
        "Unexpected Ditto write identifier"
    }
    val result = receipt.results.singleOrNull()
    val matches = when (result) {
        is DittoWriteTransactionResult.Inserted -> result.collection == collection && result.id == receipt.id
        is DittoWriteTransactionResult.Updated -> result.collection == collection && result.id == receipt.id
        else -> false
    }
    check(matches) { "Unexpected Ditto write result" }
}
