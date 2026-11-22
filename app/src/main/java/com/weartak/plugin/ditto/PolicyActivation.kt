// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import com.weartak.plugin.sdk.activation.v1.ITransportReadinessV1
import com.weartak.plugin.sdk.activation.v1.TransportReadinessContractV1
import com.weartak.plugin.sdk.enablepolicy.v1.EnablePolicyContractV1
import com.weartak.plugin.sdk.enablepolicy.v1.IEnablePolicyHostV1
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [apply] returns true only after applying the requested network policy with prerequisite
 * application workers healthy. This is not native retirement or transport health proof.
 */
internal class PolicyActivation(
    private val sessionId: String,
    private val policy: IEnablePolicyHostV1,
    private val readiness: ITransportReadinessV1,
    private val valid: () -> Boolean,
    private val guard: ((() -> Unit) -> Unit),
    private val apply: (Boolean) -> Boolean,
    private val proveReadiness: () -> Boolean,
    private val revoke: () -> Unit,
    private val retirement: LocalRetirementBarrier,
    private val timeoutMillis: Long = 5_000,
) {
    private val attempted = AtomicBoolean(false)

    fun applyAndPromote() {
        check(attempted.compareAndSet(false, true)) { "Policy activation already attempted" }
        val calls = BoundedSdkCalls(timeoutMillis, retirement)
        try {
            val state = calls.invoke {
                check(valid()) { "Policy binding unavailable" }
                checkNotNull(policy.read(sessionId))
            }
            check(valid() && EnablePolicyContractV1.isValidReadResult(state) &&
                state.getInt(EnablePolicyContractV1.KEY_CODE) == EnablePolicyContractV1.OK
            ) { "Policy state unavailable" }
            val revision = state.getLong(EnablePolicyContractV1.KEY_REVISION)
            val desired = state.getBoolean(EnablePolicyContractV1.KEY_DESIRED_ENABLED)
            val applied = guarded { apply(desired) }
            val report = calls.invoke {
                check(valid()) { "Policy binding unavailable" }
                policy.reportApplied(
                    sessionId, revision,
                    if (applied) EnablePolicyContractV1.APPLIED else EnablePolicyContractV1.FAILED,
                )
            }
            check(report == EnablePolicyContractV1.OK && valid()) { "Policy acknowledgment unavailable" }
            check(applied) { "Policy application unproven" }
            if (desired) {
                check(guarded(proveReadiness)) { "Transport readiness unproven" }
                val promotion = calls.invoke {
                    check(valid()) { "Policy binding unavailable" }
                    readiness.promote(sessionId)
                }
                check(promotion == TransportReadinessContractV1.READY && valid()) {
                    "Transport promotion unavailable"
                }
            }
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            revoke()
            throw error
        } finally {
            calls.shutdown()
        }
    }

    private fun guarded(operation: () -> Boolean): Boolean {
        var entered = false
        var result = false
        val active = AtomicBoolean(true)
        val caller = Thread.currentThread()
        try {
            guard {
                check(active.get() && Thread.currentThread() === caller && !entered && valid()) {
                    "Policy binding unavailable"
                }
                entered = true
                result = operation()
                check(valid()) { "Policy binding unavailable" }
            }
        } finally {
            active.set(false)
        }
        check(entered && valid()) { "Policy binding unavailable" }
        return result
    }
}
