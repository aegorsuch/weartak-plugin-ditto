// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.os.IBinder
import android.util.Log
import com.weartak.plugin.sdk.ditto.v1.IDittoHostControlV1
import com.weartak.plugin.sdk.dittoruntime.DittoRuntimeResultCode
import com.weartak.plugin.sdk.dittoruntime.aidl.IDittoRuntimeListenerV1
import com.weartak.plugin.sdk.dittoruntime.aidl.IDittoRuntimeV1
import com.weartak.plugin.sdk.dittoruntime.model.DittoChatParcel
import com.weartak.plugin.sdk.dittoruntime.model.DittoCotParcel
import com.weartak.plugin.sdk.dittoruntime.model.DittoRuntimeResultParcel

internal class DittoRuntimeBinder(
    private val owner: TrackerDittoOwnership,
    private val runtime: GuardedRuntime,
    private val compatiblePli: (IBinder?, Long) -> Boolean = { _, _ -> false },
) : IDittoRuntimeV1.Stub() {
    override fun acquire(session: IBinder?, host: IDittoHostControlV1?) = owner.acquire(session, host)
    override fun release(session: IBinder?, generation: Long) = owner.release(session, generation)

    override fun getStatus(session: IBinder?, generation: Long) = guarded(session, generation) { runtime.status() }
    override fun start(session: IBinder?, generation: Long): DittoRuntimeResultParcel {
        val lease = owner.captureLease(session, generation)
            ?: return DittoRuntimeResultParcel(DittoRuntimeResultCode.INACTIVE_LEASE, null)
        val source = lease.withLease { runtime.beginPreparation(it) }
            ?: return if (lease.valid()) {
                DittoRuntimeResultParcel(DittoRuntimeResultCode.NOT_READY, null)
            } else {
                DittoRuntimeResultParcel(DittoRuntimeResultCode.INACTIVE_LEASE, null)
            }
        var failed = false
        val prepared = try {
            source.prepare(lease)
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            Log.w("GuardedDittoRuntime", "Runtime provisioning check failed")
            failed = true
            null
        }
        return lease.withLease { runtime.finishPreparation(prepared, failed, it) }
            ?: DittoRuntimeResultParcel(DittoRuntimeResultCode.INACTIVE_LEASE, null)
    }
    override fun stop(session: IBinder?, generation: Long) = guarded(session, generation) { runtime.stop() }
    override fun publishCot(session: IBinder?, generation: Long, cot: DittoCotParcel?) =
        guarded(session, generation) {
            if (compatiblePli(session, generation)) {
                runtime.publishPli(cot?.xml) { it() && compatiblePli(session, generation) }
            }
            else DittoRuntimeResultParcel(DittoRuntimeResultCode.NOT_READY, null)
        }
    override fun sendChat(session: IBinder?, generation: Long, chat: DittoChatParcel?) =
        unavailable(session, generation)
    override fun registerListener(session: IBinder?, generation: Long, listener: IDittoRuntimeListenerV1?) =
        unavailable(session, generation)
    override fun unregisterListener(session: IBinder?, generation: Long, listener: IDittoRuntimeListenerV1?) =
        unavailable(session, generation)

    private fun unavailable(session: IBinder?, generation: Long) =
        guarded(session, generation) { DittoRuntimeResultParcel(DittoRuntimeResultCode.NOT_READY, null) }

    private fun guarded(
        session: IBinder?,
        generation: Long,
        operation: (() -> Boolean) -> DittoRuntimeResultParcel,
    ) = owner.withActiveLease(session, generation, operation)
        ?: DittoRuntimeResultParcel(DittoRuntimeResultCode.INACTIVE_LEASE, null)
}
