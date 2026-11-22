// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import com.weartak.plugin.sdk.DeviceStatusContract
import com.weartak.plugin.sdk.WearTakPluginContract
import com.weartak.plugin.sdk.aidl.IWearTakMapLayerControl
import com.weartak.plugin.sdk.aidl.IWearTakPluginControl
import com.weartak.plugin.sdk.community.v1.CommunityIdentityContract
import com.weartak.plugin.sdk.community.v1.ICommunityIdentityControlV1
import com.weartak.plugin.sdk.ditto.v1.DittoContractV1
import com.weartak.plugin.sdk.ditto.v1.IDittoHostControlV1
import com.weartak.plugin.sdk.lifecycle.PluginLifecycleEvent
import com.weartak.plugin.sdk.lifecycle.PluginLifecycleMachine
import com.weartak.plugin.sdk.model.*
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.DeflaterOutputStream
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowBinder

@RunWith(RobolectricTestRunner::class)
class CommunityRuntimeIntegrationTest {
    private val hostUid = 12345
    private val hostPackage = "example.host"
    private val host = object : IDittoHostControlV1.Stub() {
        override fun quiesceBundledEngine() = true
    }

    private class Control : IWearTakPluginControl.Stub() {
        var uid = "synthetic-watch"
        var reads = 0
        var beforeRead: () -> Unit = {}
        override fun getDeviceStatus(): DeviceStatusParcel {
            reads++
            beforeRead()
            return DeviceStatusParcel(false, "identity", Bundle().apply {
                putString(DeviceStatusContract.KEY_TAK_UID, uid)
            })
        }
        override fun requestCotDispatch(request: CotRequestParcel?) = Unit
        override fun requestAlert(request: AlertRequestParcel?) = Unit
        override fun requestToast(request: ToastRequestParcel?) = Unit
        override fun requestMarkerPublish(request: MarkerParcel?) = Unit
        override fun requestMarkerUpdate(request: MarkerParcel?) = Unit
        override fun requestMarkerClear(request: MarkerParcel?) = Unit
        override fun registerCepRules(a: String?, b: String?, c: String?) = Unit
        override fun unregisterCepRules(a: String?, b: String?) = Unit
        override fun applyCepRuleEvent(event: CepRuleEventParcel?) = Unit
        override fun isCotConnected() = false
        override fun getHostCapabilities(): HostCapabilitiesParcel? = null
        override fun getMapLayerControl(): IWearTakMapLayerControl? = null
    }

    private class Community : ICommunityIdentityControlV1.Stub() {
        var reads = 0
        var encoded = pdl()
        var beforeRead: () -> Unit = {}
        @Volatile private var alive = true
        @Volatile var death: IBinder.DeathRecipient? = null
        override fun isBinderAlive() = alive
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) { death = recipient }
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean {
            if (death !== recipient) return false
            death = null
            return true
        }
        fun die() {
            alive = false
            death?.binderDied()
        }
        override fun getVersion() = CommunityIdentityContract.VERSION
        override fun readCommunityIdentity(): Bundle {
            reads++
            beforeRead()
            return Bundle().apply {
                putString(CommunityIdentityContract.KEY_STATUS, CommunityIdentityContract.OK)
                putString(CommunityIdentityContract.KEY_IDENTITY, encoded)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun installCaller() {
        val app = RuntimeEnvironment.getApplication()
        val pm = shadowOf(app.packageManager)
        val signature = Signature("010203")
        pm.getInternalMutablePackageInfo(app.packageName).signatures = arrayOf(signature)
        pm.addPackage(PackageInfo().apply {
            packageName = hostPackage
            applicationInfo = ApplicationInfo().apply { packageName = hostPackage; uid = hostUid }
            signatures = arrayOf(signature)
            requestedPermissions = arrayOf(WearTakPluginContract.PERMISSION_BIND_PLUGIN)
            requestedPermissionsFlags = intArrayOf(PackageInfo.REQUESTED_PERMISSION_GRANTED)
        })
        pm.setPackagesForUid(hostUid, hostPackage)
    }

    @After fun resetCaller() = ShadowBinder.reset()

    @Test
    fun `ordinary initialization never imports host PDL or UID`() {
        installCaller()
        ShadowBinder.setCallingUid(hostUid)
        lateinit var candidate: CommunityControlCandidate
        var opens = 0
        val runtime = GuardedRuntime(
            GuardedRuntimeFactory { opens++; error("Ordinary startup must not reach legacy runtime") },
            RuntimeProvisioning { candidate.prepare(it) },
            FakeRecoveryFence(),
        )
        val owner = TrackerDittoOwnership({ it == hostUid }, runtime)
        val profile = DittoPliProfile(owner)
        candidate = CommunityControlCandidate({ uid, pkg -> uid == hostUid && pkg == hostPackage }, owner = owner, profile = profile)
        val plugin = DittoPluginBinder(
            RuntimeEnvironment.getApplication(),
            PluginLifecycleMachine().apply { dispatch(PluginLifecycleEvent.BIND_ATTACHED) },
            communityControl = candidate, pliProfile = profile,
        )
        val community = Community()
        val control = Control()
        try {
            val init = PluginInitParcel(hostPackage, hostUid, BuildConfig.APPLICATION_ID).copy(
                hostExtras = Bundle().apply {
                    putInt(CommunityIdentityContract.EXTRA_VERSION, CommunityIdentityContract.VERSION)
                    putBinder(CommunityIdentityContract.EXTRA_CONTROL, community)
                },
            )
            plugin.initializePluginV2(init, control, null)
            plugin.startPlugin()
            assertFalse(candidate.hasCandidate)
            assertEquals(0, community.reads)
            assertEquals(0, control.reads)
            assertEquals(0, opens)
        } finally {
            plugin.close()
        }
    }

    @Test
    fun `profile replacement invalidates prepared inputs without invalidating fresh lease snapshot`() {
        ShadowBinder.setCallingUid(hostUid)
        val recovery = FakeRecoveryFence()
        val runtime = GuardedRuntime(GuardedRuntimeFactory { error("unused") }, RuntimeProvisioning { null }, recovery)
        val owner = TrackerDittoOwnership({ it == hostUid }, runtime)
        val profile = DittoPliProfile(owner)
        val candidate = CommunityControlCandidate({ uid, pkg -> uid == hostUid && pkg == hostPackage }, owner = owner, profile = profile)
        val session = Binder()
        val lease = owner.acquire(session, host)
        val community = Community()
        val extras = Bundle().apply {
            putInt(DittoPliProfile.PROFILE, 1)
            putBinder(DittoPliProfile.SESSION, session)
            putLong(DittoPliProfile.GENERATION, lease.generation)
            putInt(CommunityIdentityContract.EXTRA_VERSION, CommunityIdentityContract.VERSION)
            putBinder(CommunityIdentityContract.EXTRA_CONTROL, community)
        }
        try {
            profile.initialize(extras)
            candidate.initialize(hostUid, hostPackage, extras, Control())
            val stale = candidate.prepare(checkNotNull(owner.captureLease(session, lease.generation)))
                as CommunityControlCandidate.Inputs
            profile.initialize(extras)
            assertThrows(IllegalStateException::class.java) { stale.withNativeAdmission { fail("stale admission") } }
            val oldDeath = checkNotNull(community.death)
            candidate.initialize(hostUid, hostPackage, Bundle(extras).apply {
                putBinder(CommunityIdentityContract.EXTRA_CONTROL, Community())
            }, Control())
            oldDeath.binderDied()
            val fresh = candidate.prepare(checkNotNull(owner.captureLease(session, lease.generation)))
            assertNotNull(fresh)
            assertEquals(DittoContractV1.LEASE_STOPPED, owner.release(session, lease.generation).status)
        } finally {
            candidate.close()
        }
    }

    @Test
    fun `profile and control invalidation fence already admitted native work`() {
        for (scenario in listOf("profile", "replacement", "death")) {
            ShadowBinder.setCallingUid(hostUid)
            val recovery = FakeRecoveryFence()
            val runtime = GuardedRuntime(GuardedRuntimeFactory { error("unused") }, RuntimeProvisioning { null }, recovery)
            val owner = TrackerDittoOwnership({ it == hostUid }, runtime)
            val profile = DittoPliProfile(owner)
            val candidate = CommunityControlCandidate({ uid, pkg -> uid == hostUid && pkg == hostPackage }, owner = owner, profile = profile)
            val session = Binder()
            val lease = owner.acquire(session, host)
            val community = Community()
            val control = Control()
            val extras = Bundle().apply {
                putInt(DittoPliProfile.PROFILE, 1)
                putBinder(DittoPliProfile.SESSION, session)
                putLong(DittoPliProfile.GENERATION, lease.generation)
                putInt(CommunityIdentityContract.EXTRA_VERSION, CommunityIdentityContract.VERSION)
                putBinder(CommunityIdentityContract.EXTRA_CONTROL, community)
            }
            val entered = CountDownLatch(1)
            val proceed = CountDownLatch(1)
            val locked = CountDownLatch(1)
            val unlock = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(3)
            try {
                profile.initialize(extras)
                candidate.initialize(hostUid, hostPackage, extras, control)
                val inputs = candidate.prepare(checkNotNull(owner.captureLease(session, lease.generation)))
                    as CommunityControlCandidate.Inputs
                val admitted = pool.submit {
                    inputs.withNativeAdmission {
                        entered.countDown()
                        check(proceed.await(5, TimeUnit.SECONDS))
                    }
                }
                assertTrue(scenario, entered.await(5, TimeUnit.SECONDS))
                val holder = if (scenario == "death") pool.submit {
                    owner.serializeLeaseState {
                        locked.countDown()
                        check(unlock.await(5, TimeUnit.SECONDS))
                    }
                } else null
                if (holder != null) assertTrue(locked.await(5, TimeUnit.SECONDS))
                pool.submit {
                    when (scenario) {
                        "profile" -> profile.clear()
                        "replacement" -> candidate.initialize(hostUid, hostPackage, Bundle(extras).apply {
                            putBinder(CommunityIdentityContract.EXTRA_CONTROL, Community())
                        }, control)
                        else -> community.die()
                    }
                }.get(1, TimeUnit.SECONDS)
                assertThrows(IllegalStateException::class.java) { inputs.withNativeAdmission { fail("late admission") } }
                unlock.countDown()
                holder?.get(5, TimeUnit.SECONDS)
                assertEquals(DittoContractV1.LEASE_UNCERTAIN, owner.release(session, lease.generation).status)
                proceed.countDown()
                admitted.get(5, TimeUnit.SECONDS)
                assertFalse(owner.available())
                assertFalse(recovery.canBegin())
            } finally {
                unlock.countDown()
                proceed.countDown()
                pool.shutdownNow()
                candidate.close()
            }
        }
    }

    companion object {
        private fun pdl(): String {
            val expiry = System.currentTimeMillis() + 60_000
            val json = """{"v":2,"it":"SK","a":"synthetic-app","s":"synthetic-key","t":"synthetic-token","e":$expiry}"""
            val bytes = ByteArrayOutputStream()
            DeflaterOutputStream(bytes).use { it.write(json.toByteArray()) }
            return Base64.getUrlEncoder().encodeToString(bytes.toByteArray())
        }
    }
}
