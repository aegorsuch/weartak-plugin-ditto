// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Binder
import com.weartak.plugin.sdk.ditto.v1.DittoContractV1
import com.weartak.plugin.sdk.ditto.v1.IDittoHostControlV1
import com.weartak.plugin.sdk.dittoruntime.DittoRuntimeResultCode
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSigningInfo
import org.robolectric.shadows.ShadowBinder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class DittoHostTrustTest {
    private val context = RuntimeEnvironment.getApplication()
    private val pm = shadowOf(context.packageManager)
    private val wearSignature = Signature("010203")
    private val trackerSignature = Signature("040506")
    private fun digest(signature: Signature) = MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
    private val trust = DittoHostTrust(
        CommunityHostTrust(context.packageManager, "com.aitech.weartak_civ", digest(wearSignature)),
        TrackerHostTrust(context, digest(trackerSignature)),
    )

    @After fun resetCaller() = ShadowBinder.reset()

    private fun install(name: String, uid: Int, signature: Signature) {
        val signing = SigningInfo()
        Shadow.extract<ShadowSigningInfo>(signing).setSignatures(arrayOf(signature))
        pm.addPackage(PackageInfo().apply {
            packageName = name
            applicationInfo = ApplicationInfo().apply { packageName = name; this.uid = uid }
            signingInfo = signing
        })
        pm.setPackagesForUid(uid, name)
    }

    @Test
    fun `distinct pinned hosts are trusted only with exclusive uid and correct signer`() {
        val wear = "com.aitech.weartak_civ"
        val tracker = DittoContractV1.TRACKER_PACKAGE
        install(wear, 123, wearSignature)
        install(tracker, 456, trackerSignature)
        assertTrue(trust.matches(123))
        assertTrue(trust.matches(456))
        assertFalse(trust.matches(789))
        pm.setPackagesForUid(123, wear, "example.sibling")
        assertFalse(trust.matches(123))
        install(wear, 123, trackerSignature)
        assertFalse(trust.matches(123))
        install(tracker, 456, wearSignature)
        assertFalse(trust.matches(456))
    }

    @Test
    @Config(sdk = [30])
    fun `Android 11 permits pinned WearOS caller but not Tracker`() {
        install("com.aitech.weartak_civ", 123, wearSignature)
        install(DittoContractV1.TRACKER_PACKAGE, 456, trackerSignature)
        assertTrue(trust.matches(123))
        assertFalse(trust.matches(456))
    }

    @Test
    fun `revoked owner signer triggers shutdown while unrelated caller cannot disturb lease`() {
        val wear = "com.aitech.weartak_civ"
        install(wear, 123, wearSignature)
        val calls = mutableListOf<String>()
        val runtime = GuardedRuntime(GuardedRuntimeFactory {
            object : GuardedRuntimeHandle {
                override fun start() = true
                override fun stopWorkersAndJoin(): Boolean { calls += "workers"; return true }
                override fun close(): Boolean { calls += "close"; return true }
            }
        }, RuntimeProvisioning { UnspecifiedRuntimeInputs }, FakeRecoveryFence())
        val owner = TrackerDittoOwnership(trust::matches, runtime)
        val binder = DittoRuntimeBinder(owner, runtime)
        val session = Binder()
        val host = object : IDittoHostControlV1.Stub() {
            override fun quiesceBundledEngine() = true
        }
        ShadowBinder.setCallingUid(123)
        val lease = binder.acquire(session, host)
        assertEquals(DittoContractV1.LEASE_ACQUIRED, lease.status)
        assertEquals(DittoRuntimeResultCode.OK, binder.start(session, lease.generation).code)
        ShadowBinder.setCallingUid(999)
        assertThrows(SecurityException::class.java) { binder.getStatus(session, lease.generation) }
        assertTrue(calls.isEmpty())
        install(wear, 123, trackerSignature)
        ShadowBinder.setCallingUid(123)
        assertThrows(SecurityException::class.java) { binder.getStatus(session, lease.generation) }
        assertEquals(listOf("workers", "close"), calls)
        install(wear, 123, wearSignature)
        assertEquals(DittoRuntimeResultCode.INACTIVE_LEASE, binder.getStatus(session, lease.generation).code)
    }

    @Test
    fun `revoked owner with unproven shutdown fences both hosts`() {
        val tracker = DittoContractV1.TRACKER_PACKAGE
        install(tracker, 456, trackerSignature)
        install("com.aitech.weartak_civ", 123, wearSignature)
        var stops = 0
        val runtime = object : TrackerOwnershipRuntime {
            override fun canAcquireLease() = true
            override fun stopAndProveStopped(): Boolean { stops++; return false }
        }
        val owner = TrackerDittoOwnership(trust::matches, runtime)
        val host = object : IDittoHostControlV1.Stub() {
            override fun quiesceBundledEngine() = true
        }
        ShadowBinder.setCallingUid(456)
        val session = Binder()
        val lease = owner.acquire(session, host)
        assertEquals(DittoContractV1.LEASE_ACQUIRED, lease.status)
        install(tracker, 456, wearSignature)
        assertThrows(SecurityException::class.java) { owner.release(session, lease.generation) }
        assertEquals(1, stops)
        ShadowBinder.setCallingUid(123)
        assertEquals(DittoContractV1.LEASE_UNCERTAIN, owner.acquire(Binder(), host).status)
        assertFalse(owner.available())
    }
}
