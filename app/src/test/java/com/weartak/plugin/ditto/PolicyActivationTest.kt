// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.os.Bundle
import com.weartak.plugin.sdk.activation.v1.ITransportReadinessV1
import com.weartak.plugin.sdk.activation.v1.TransportReadinessContractV1
import com.weartak.plugin.sdk.enablepolicy.v1.EnablePolicyContractV1
import com.weartak.plugin.sdk.enablepolicy.v1.IEnablePolicyHostV1
import com.weartak.plugin.sdk.enablepolicy.v1.IEnablePolicyListenerV1
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PolicyActivationTest {
    private class Fixture {
        val events = mutableListOf<String>()
        var desired = true
        var applied = true
        var reportCode = EnablePolicyContractV1.OK
        var promotionCode = TransportReadinessContractV1.READY
        var ready = true
        var live = true
        val policy = object : IEnablePolicyHostV1.Stub() {
            override fun register(sessionId: String?, listener: IEnablePolicyListenerV1?) = EnablePolicyContractV1.OK
            override fun read(sessionId: String?): Bundle {
                events += "read"
                return Bundle().apply {
                    putInt(EnablePolicyContractV1.KEY_CODE, EnablePolicyContractV1.OK)
                    putLong(EnablePolicyContractV1.KEY_REVISION, 1)
                    putBoolean(EnablePolicyContractV1.KEY_DESIRED_ENABLED, desired)
                    putBoolean(EnablePolicyContractV1.KEY_LOCAL_ENABLE_BLOCKED, false)
                    putBoolean(EnablePolicyContractV1.KEY_MENU_NAVIGATION_BLOCKED, false)
                    putInt(EnablePolicyContractV1.KEY_APPLICATION, EnablePolicyContractV1.PENDING)
                }
            }
            override fun requestEnabled(sessionId: String?, revision: Long, enabled: Boolean) =
                EnablePolicyContractV1.REQUEST_UNAVAILABLE
            override fun reportApplied(sessionId: String?, revision: Long, application: Int): Int {
                assertEquals(1L, revision)
                events += if (application == EnablePolicyContractV1.APPLIED) "applied" else "failed"
                return reportCode
            }
        }
        val readiness = object : ITransportReadinessV1.Stub() {
            override fun promote(sessionId: String?): Int {
                events += "promote"
                return promotionCode
            }
        }
        fun activation() = PolicyActivation(
            "session", policy, readiness, { live }, { it() },
            { enabled -> events += "apply:$enabled"; applied },
            { ready },
            { live = false; events += "revoke" }, LocalRetirementBarrier(),
        )
    }

    @Test
    fun `promotes only after proven enabled state and revision acknowledgment`() {
        val fixture = Fixture()
        fixture.activation().applyAndPromote()
        assertEquals(listOf("read", "apply:true", "applied", "promote"), fixture.events)
    }

    @Test
    fun `disabled policy is applied without promoting transport`() {
        val fixture = Fixture().apply { desired = false }
        fixture.activation().applyAndPromote()
        assertEquals(listOf("read", "apply:false", "applied"), fixture.events)
    }

    @Test
    fun `failed application and stale acknowledgment cannot promote`() {
        val failed = Fixture().apply { applied = false }
        assertThrows(IllegalStateException::class.java) { failed.activation().applyAndPromote() }
        assertEquals(listOf("read", "apply:true", "failed", "revoke"), failed.events)
        val stale = Fixture().apply { reportCode = EnablePolicyContractV1.STALE }
        assertThrows(IllegalStateException::class.java) { stale.activation().applyAndPromote() }
        assertEquals(listOf("read", "apply:true", "applied", "revoke"), stale.events)
    }

    @Test
    fun `unavailable promotion revokes binding`() {
        val fixture = Fixture().apply { promotionCode = TransportReadinessContractV1.UNAVAILABLE }
        assertThrows(IllegalStateException::class.java) { fixture.activation().applyAndPromote() }
        assertEquals(listOf("read", "apply:true", "applied", "promote", "revoke"), fixture.events)
    }

    @Test
    fun `successful policy application alone cannot promote`() {
        val fixture = Fixture().apply { ready = false }
        assertThrows(IllegalStateException::class.java) { fixture.activation().applyAndPromote() }
        assertEquals(listOf("read", "apply:true", "applied", "revoke"), fixture.events)
    }
}
