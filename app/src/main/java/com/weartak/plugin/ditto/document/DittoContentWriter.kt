// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.document

import com.weartak.plugin.ditto.group.PrivateGroups
import live.ditto.Ditto

/** Callers must authenticate the host, fence the session and authorize local authorship. */
internal class DittoContentWriter(
    private val groups: PrivateGroups,
    private val write: (String, Map<String, Any?>) -> TrackWriteReceipt,
) {
    fun publishChat(xml: String, peer: String, localUid: String, valid: () -> Boolean) {
        require(localUid.isNotBlank() && DittoChatDocument.encode(xml, peer)["d"] == localUid) {
            "Invalid local chat author"
        }
        val prepared = groups.prepareChat(xml, peer)
        groups.writePreparedChat(prepared) { document ->
            check(valid()) { "Inactive Ditto session" }
            writeChecked("chat", document) { write("chat", it) }
        }
    }

    fun publishAlert(input: DittoMapDocument.Input, localUid: String, valid: () -> Boolean) {
        require(localUid.isNotBlank() && input.authorUid == localUid &&
            input.collection == DittoMapDocument.Collection.ALERT) { "Invalid local alert author" }
        val prepared = groups.prepareAlert(input)
        groups.writePreparedMap(prepared) { document ->
            check(valid()) { "Inactive Ditto session" }
            writeChecked("alert", document) { write("alert", it) }
        }
    }

    companion object {
        fun forSdk(groups: PrivateGroups, ditto: Ditto) =
            DittoContentWriter(groups) { collection, document -> sdkWrite(ditto, collection, document) }
    }
}
