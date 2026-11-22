// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.document

import live.ditto.Ditto

/** Native return is not durable commit or peer delivery. Caller must fence and journal attempts. */
internal class DittoPointWriter(
    internal val access: PointAccessGate = PointAccessGate.process,
    private val writeNative: (Map<String, Any?>) -> TrackWriteReceipt,
) {
    fun write(document: Map<String, Any?>) {
        access.runtime {
            val point = DittoPointIngress.decodePoint(document)
            access.checkNativeWrite(point.document.uid)
            val receipt = writeNative(document)
            checkWriteReceipt("mapitem", document, receipt)
        }
    }

    companion object {
        fun forSdk(ditto: Ditto): DittoPointWriter =
            DittoPointWriter { document -> sdkWrite(ditto, "mapitem", document) }
    }
}
