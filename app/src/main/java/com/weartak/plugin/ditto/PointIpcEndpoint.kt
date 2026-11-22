// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.os.ParcelFileDescriptor
import android.util.Log
import com.weartak.plugin.ditto.document.DittoPointWriter
import com.weartak.plugin.ditto.document.PointHostIngress
import com.weartak.plugin.ditto.document.PointOperationInbox
import com.weartak.plugin.sdk.point.v1.IPointEndpointV1
import com.weartak.plugin.sdk.point.v1.PointContractV1
import com.weartak.plugin.sdk.point.v1.PointOperationV1
import com.weartak.plugin.sdk.point.v1.PointResultV1
import java.io.DataInputStream
import java.io.IOException

/** Dormant endpoint: caller supplies the authenticated original session and its runtime. */
internal class PointIpcEndpoint(
    private val session: PluginPreactivation.Session,
    private val cutoverId: String,
    private val ingress: PointHostIngress,
    private val writer: DittoPointWriter,
    private val domain: String,
    private val owner: String,
    private val peer: String,
    private val ready: () -> Boolean,
    private val authorized: () -> Boolean,
    private val syncLedger: () -> Unit,
    private val describe: (ParcelFileDescriptor) -> PointDescriptorInfo = ::describePointDescriptor,
) : IPointEndpointV1.Stub() {
    override fun apply(sessionId: String?, operation: PointOperationV1?, payload: ParcelFileDescriptor?): PointResultV1 {
        val token = session.retirement.enter(LocalRetirementBarrier.Kind.CALLBACK)
        try {
            if (token == null || !authorized() || sessionId != session.id || !session.valid() || !ready()) {
                return PointResultV1(PointContractV1.UNKNOWN, null)
            }
            if (operation == null || operation.direction != PointContractV1.HOST_TO_PLUGIN ||
                !PointContractV1.isValidOperation(operation, payload != null) || payload == null
            ) return PointResultV1(PointContractV1.REJECTED, null)
            val info = describe(payload)
            require(info.regular && info.readOnly && info.offset == 0L && info.length == operation.payloadLength.toLong()) {
                "Invalid point descriptor"
            }
            val bytes = ByteArray(operation.payloadLength)
            DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(payload)).use {
                it.readFully(bytes)
                check(it.read() == -1) { "Invalid point descriptor length" }
            }
            var result: PointResultV1? = null
            session.guard {
                check(ready()) { "Point runtime unavailable" }
                val outcome = ingress.applyIncumbent(
                    domain, cutoverId, operation, bytes, owner, peer, session.guard, syncLedger, writer,
                )
                check(ready()) { "Point runtime unavailable" }
                val code = when (outcome) {
                    PointOperationInbox.Outcome.LOCAL_PROCESSED -> PointContractV1.LOCAL_PROCESSED
                    PointOperationInbox.Outcome.REJECTED, PointOperationInbox.Outcome.CONFLICT -> PointContractV1.REJECTED
                    else -> PointContractV1.UNKNOWN
                }
                val revision = if (code == PointContractV1.LOCAL_PROCESSED &&
                    operation.kind == PointContractV1.UPSERT) {
                    ingress.processedRevision(cutoverId, operation, bytes, owner, peer)
                } else null
                result = PointResultV1(code, revision)
                check(PointContractV1.isValidResult(operation, result)) { "Invalid point result" }
            }
            return checkNotNull(result)
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            Log.w("DittoPointEndpoint", "Point operation unavailable")
            return PointResultV1(PointContractV1.UNKNOWN, null)
        } finally {
            try {
                payload?.close()
            } catch (_: IOException) {
                Log.w("DittoPointEndpoint", "Point descriptor close failed")
            }
            token?.close()
        }
    }
}
