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

/**
 * Inactive composition. A caller must hold the authenticated live lease and satisfy
 * lifecycle and private-profile compatibility gates; this does not establish them.
 */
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
            require(document.values.all {
                it == null || it is String || it is Boolean || it is Int || it is Long ||
                    it is Float || it is Double
            }) { "Invalid track document" }
            val snapshot = Collections.unmodifiableMap(LinkedHashMap(document))
            val receipt = write(snapshot)
            check(snapshot["_id"] == null || receipt.id.value == snapshot["_id"]) {
                "Unexpected track write identifier"
            }
            val result = receipt.results.singleOrNull()
            val matches = when (result) {
                is DittoWriteTransactionResult.Inserted -> result.collection == COLLECTION && result.id == receipt.id
                is DittoWriteTransactionResult.Updated -> result.collection == COLLECTION && result.id == receipt.id
                else -> false
            }
            check(matches) { "Unexpected track write result" }
        }
    }

    companion object {
        private const val COLLECTION = "track"

        fun forSdk(groups: PrivateGroups, ditto: Ditto): DittoTrackWriter =
            DittoTrackWriter(groups) { document ->
                var id: DittoDocumentId? = null
                val results = ditto.store.write { transaction ->
                    check(id == null) { "Track transaction invoked more than once" }
                    id = transaction.scoped(COLLECTION).upsert(document)
                }
                TrackWriteReceipt(checkNotNull(id) { "Track transaction did not run" }, results)
            }
    }
}
