// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.os.Binder
import android.os.ParcelFileDescriptor
import android.util.Log
import com.weartak.plugin.sdk.point.v1.IPointEndpointV1
import com.weartak.plugin.sdk.point.v1.IPointHostV1
import com.weartak.plugin.sdk.point.v1.PointContractV1
import com.weartak.plugin.sdk.point.v1.PointOperationV1
import com.weartak.plugin.sdk.point.v1.PointResultV1
import java.io.IOException
import java.util.concurrent.TimeUnit

internal class PluginOnlyPointSession(
    private val host: IPointHostV1,
    private val sessionId: String,
    private val hostUid: Int,
    private val trusted: () -> Boolean,
    private val connectionValid: () -> Boolean,
    private val timeoutMillis: Long = 5_000,
) : AutoCloseable {
    private val lock = Any()
    private var registrationAttempted = false
    private var registrationUncertain = false
    private var registered = false
    private var closed = false

    private val endpoint = object : IPointEndpointV1.Stub() {
        override fun apply(
            sessionId: String?,
            operation: PointOperationV1?,
            payload: ParcelFileDescriptor?,
        ): PointResultV1 {
            try {
                if (Binder.getCallingUid() != hostUid || !trusted()) {
                    return PointResultV1(PointContractV1.UNKNOWN, null)
                }
                val active = synchronized(lock) {
                    !closed && registered && sessionId == this@PluginOnlyPointSession.sessionId &&
                        connectionValid()
                }
                if (!active) return PointResultV1(PointContractV1.UNKNOWN, null)
                if (operation == null || operation.direction != PointContractV1.HOST_TO_PLUGIN ||
                    !PointContractV1.isValidOperation(operation, payload != null)
                ) return PointResultV1(PointContractV1.REJECTED, null)
                return PointResultV1(PointContractV1.REJECTED, null)
            } finally {
                try {
                    payload?.close()
                } catch (_: IOException) {
                    Log.w(TAG, "Point payload close failed")
                }
            }
        }
    }

    fun register() = synchronized(lock) {
        check(!closed && !registrationAttempted) { "Point session unavailable" }
        check(trusted() && connectionValid()) { "Point session unavailable" }
        registrationAttempted = true
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        var result: Int
        while (true) {
            check(trusted() && connectionValid()) { "Point session unavailable" }
            val remaining = deadline - System.nanoTime()
            check(remaining > 0) { "Point registration remained busy" }
            val remainingMillis = maxOf(1L, TimeUnit.NANOSECONDS.toMillis(remaining))
            result = registerRemote(endpoint, remainingMillis)
            if (result != PointContractV1.REGISTER_BUSY) break
            val pauseMillis = minOf(50L, remainingMillis)
            try {
                Thread.sleep(pauseMillis)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw error
            }
        }
        check(result == PointContractV1.REGISTERED) { "Point registration unavailable" }
        registered = true
        check(trusted() && connectionValid()) { "Point session unavailable" }
    }

    fun revoke(): Boolean = synchronized(lock) {
        if (closed) return@synchronized !registrationUncertain
        closed = true
        registered = false
        !registrationUncertain
    }

    override fun close() {
        revoke()
    }

    private fun registerRemote(endpoint: IPointEndpointV1?, callTimeoutMillis: Long): Int {
        val calls = BoundedSdkCalls(callTimeoutMillis)
        return try {
            registrationUncertain = true
            calls.invoke { host.register(sessionId, endpoint) }.also {
                registrationUncertain = false
            }
        } finally {
            calls.shutdown()
        }
    }

    private companion object {
        const val TAG = "DittoPluginPoint"
    }
}
