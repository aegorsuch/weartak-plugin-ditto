// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.syntheticfixture

import android.app.Application
import android.os.Binder
import android.os.IBinder
import android.os.Bundle
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import com.weartak.plugin.sdk.aidl.IWearTakPlugin
import com.weartak.plugin.sdk.model.PluginInitParcel
import com.weartak.plugin.sdk.ditto.v1.DittoContractV1
import com.weartak.plugin.sdk.ditto.v1.IDittoHostControlV1
import com.weartak.plugin.sdk.dittoruntime.DittoRuntimeResultCode
import com.weartak.plugin.sdk.dittoruntime.model.DittoCotParcel
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowBinder

@RunWith(RobolectricTestRunner::class)
class FixtureTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val host = object : IDittoHostControlV1.Stub() {
        override fun quiesceBundledEngine() = true
    }
    private val xml = "<event version='2.0' uid='synthetic-watch' type='a-f-G-U-C' time='2023-11-14T22:13:20Z' " +
        "start='2023-11-14T22:13:20Z' stale='2023-11-14T22:14:20Z' how='m-g' access='Undefined'>" +
        "<point lat='0.0' lon='0.0' hae='100.0' ce='5.0' le='7.0'/>" +
        "<detail><contact callsign='TEST'/><uid Droid='synthetic-watch'/><track speed='0.0'/>" +
        "<weartak_location timeMillis='1700000000000'/></detail></event>"

    @After fun reset() = ShadowBinder.reset()

    @Test fun leaseProfileAndPliAreFenced() {
        val fixture = Fixture(app, testTrust = { it == 123 })
        ShadowBinder.setCallingUid(456)
        assertThrows(SecurityException::class.java) { fixture.binder.acquire(Binder(), host) }
        ShadowBinder.setCallingUid(123)
        val session = Binder()
        val lease = fixture.binder.acquire(session, host)
        assertEquals(DittoContractV1.LEASE_ACQUIRED, lease.status)
        assertEquals(DittoContractV1.LEASE_BUSY, fixture.binder.acquire(Binder(), host).status)
        assertEquals(DittoRuntimeResultCode.OK, fixture.binder.start(session, lease.generation).code)
        assertEquals(DittoRuntimeResultCode.NOT_READY, fixture.binder.publishCot(session, lease.generation, DittoCotParcel(xml)).code)
        fixture.setProfile(session, lease.generation, 2)
        assertNull(fixture.acknowledged())
        fixture.setProfile(session, lease.generation + 1, 1)
        assertNull(fixture.acknowledged())
        fixture.setProfile(session, lease.generation, 1)
        assertEquals(session to lease.generation, fixture.acknowledged())
        assertEquals(DittoRuntimeResultCode.OK, fixture.binder.publishCot(session, lease.generation, DittoCotParcel(xml)).code)
        assertEquals(DittoRuntimeResultCode.INVALID_ARGUMENT, fixture.binder.publishCot(session, lease.generation, DittoCotParcel(xml.replace("lat='0.0'", "lat='1.0'"))).code)
        assertEquals(DittoRuntimeResultCode.INACTIVE_LEASE, fixture.binder.publishCot(session, lease.generation + 1, DittoCotParcel(xml)).code)
        assertEquals(DittoContractV1.LEASE_STOPPED, fixture.binder.release(session, lease.generation).status)
        assertNull(fixture.acknowledged())
        assertEquals(DittoRuntimeResultCode.INACTIVE_LEASE, fixture.binder.publishCot(session, lease.generation, DittoCotParcel(xml)).code)
    }

    @Test fun syntheticUnknownInitialStateFailsClosed() {
        ShadowBinder.setCallingUid(123)
        val fixture = Fixture(app, initiallyClean = false, testTrust = { it == 123 })
        assertEquals(DittoContractV1.LEASE_UNAVAILABLE, fixture.binder.acquire(Binder(), host).status)
    }

    @Test fun failedQuiescenceAndSessionDeathNeverLeaveAcknowledgment() {
        ShadowBinder.setCallingUid(123)
        val fixture = Fixture(app, testTrust = { it == 123 })
        val refusal = object : IDittoHostControlV1.Stub() {
            override fun quiesceBundledEngine() = false
        }
        assertEquals(DittoContractV1.LEASE_UNAVAILABLE, fixture.binder.acquire(Binder(), refusal).status)
        val second = Fixture(app, testTrust = { it == 123 })
        val session = object : Binder() {
            private var recipient: IBinder.DeathRecipient? = null
            private var alive = true
            override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) { this.recipient = recipient }
            override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int) = true
            override fun isBinderAlive() = alive
            fun die() { alive = false; recipient?.binderDied() }
        }
        val lease = second.binder.acquire(session, host)
        assertEquals(DittoContractV1.LEASE_ACQUIRED, lease.status)
        second.setProfile(session, lease.generation, 1)
        session.die()
        assertNull(second.acknowledged())
        assertEquals(DittoRuntimeResultCode.INACTIVE_LEASE, second.binder.start(session, lease.generation).code)
    }

    @Test fun lifecycleAcknowledgmentRequiresMatchingInitialization() {
        ShadowBinder.setCallingUid(123)
        val fixtureApp = app as FixtureApplication
        fixtureApp.fixture = Fixture(app, testTrust = { it == 123 })
        val runtime = fixtureApp.fixture.binder
        val session = Binder()
        val lease = runtime.acquire(session, host)
        val lifecycle = IWearTakPlugin.Stub.asInterface(
            Robolectric.buildService(LifecycleService::class.java).create().get().onBind(
                Intent("com.weartak.plugin.ditto.syntheticfixture.LIFECYCLE"),
            ),
        )
        val extras = Bundle().apply {
            putBinder(SESSION, session)
            putLong(GENERATION, lease.generation)
            putInt(PROFILE, 1)
        }
        lifecycle.initializePluginV2(PluginInitParcel(HOST, 123, "synthetic", extras), null, null)
        val status = lifecycle.status.extras
        assertEquals(1, status.getInt(PROFILE))
        assertSame(session, status.getBinder(SESSION))
        assertEquals(lease.generation, status.getLong(GENERATION))
        runtime.release(session, lease.generation)
        assertFalse(lifecycle.status.extras.containsKey(PROFILE))
    }

    @Test fun authorizationRequiresDebugHostSameSignerAndExclusiveUid() {
        val pm = shadowOf(app.packageManager)
        val signature = Signature("010203")
        val own = app.applicationInfo
        pm.addPackage(PackageInfo().apply {
            packageName = app.packageName
            applicationInfo = own
            signatures = arrayOf(signature)
        })
        fun hostInfo(signer: Signature, debuggable: Boolean) = PackageInfo().apply {
            packageName = HOST
            applicationInfo = ApplicationInfo().apply {
                packageName = HOST
                uid = 123
                flags = if (debuggable) ApplicationInfo.FLAG_DEBUGGABLE else 0
            }
            signatures = arrayOf(signer)
        }
        pm.addPackage(hostInfo(signature, true))
        pm.setPackagesForUid(123, HOST)
        ShadowBinder.setCallingUid(123)
        val fixture = Fixture(app)
        fixture.requireHost()
        pm.setPackagesForUid(123, HOST, "other.package")
        assertThrows(SecurityException::class.java) { fixture.requireHost() }
        pm.setPackagesForUid(123, HOST)
        pm.addPackage(hostInfo(Signature("040506"), true))
        assertThrows(SecurityException::class.java) { fixture.requireHost() }
        pm.addPackage(hostInfo(signature, false))
        assertThrows(SecurityException::class.java) { fixture.requireHost() }
    }
}
