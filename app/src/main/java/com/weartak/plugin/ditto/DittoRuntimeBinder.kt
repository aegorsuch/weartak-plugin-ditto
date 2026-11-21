// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.os.IBinder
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
) : IDittoRuntimeV1.Stub() {
    override fun acquire(session: IBinder?, host: IDittoHostControlV1?) = owner.acquire(session, host)
    override fun release(session: IBinder?, generation: Long) = owner.release(session, generation)

    override fun getStatus(session: IBinder?, generation: Long) = guarded(session, generation) { runtime.status() }
    override fun start(session: IBinder?, generation: Long) = guarded(session, generation) { runtime.start(it) }
    override fun stop(session: IBinder?, generation: Long) = guarded(session, generation) { runtime.stop() }
    override fun publishCot(session: IBinder?, generation: Long, cot: DittoCotParcel?) =
        unavailable(session, generation)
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
