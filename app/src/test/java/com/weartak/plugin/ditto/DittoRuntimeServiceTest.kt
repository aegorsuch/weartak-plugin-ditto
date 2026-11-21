// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Binder
import com.weartak.plugin.ditto.runtime.DittoRuntimeServiceV1
import com.weartak.plugin.sdk.ditto.v1.DittoContractV1
import com.weartak.plugin.sdk.ditto.v1.IDittoHostControlV1
import com.weartak.plugin.sdk.dittoruntime.DittoRuntimeContract
import com.weartak.plugin.sdk.dittoruntime.DittoRuntimeResultCode
import com.weartak.plugin.sdk.dittoruntime.aidl.IDittoRuntimeListenerV1
import com.weartak.plugin.sdk.dittoruntime.aidl.IDittoRuntimeV1
import com.weartak.plugin.sdk.dittoruntime.model.DittoChatParcel
import com.weartak.plugin.sdk.dittoruntime.model.DittoCotParcel
import com.weartak.plugin.sdk.dittoruntime.model.DittoRuntimeStatusParcel
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class DittoRuntimeServiceTest {
    private val component = ComponentName(DittoRuntimeContract.PLUGIN_PACKAGE, DittoRuntimeContract.RUNTIME_SERVICE)
    private val host = object : IDittoHostControlV1.Stub() {
        override fun quiesceBundledEngine(): Boolean = true
    }

    @After fun resetCaller() = ShadowBinder.reset()

    @Test
    fun `service remains disabled and accepts only explicit intended bind`() {
        val info = RuntimeEnvironment.getApplication().packageManager
            .getServiceInfo(component, PackageManager.MATCH_DISABLED_COMPONENTS)
        assertFalse(info.enabled)
        assertFalse(info.exported)
        assertEquals(DittoRuntimeContract.BIND_PERMISSION, info.permission)
        val permission = RuntimeEnvironment.getApplication().packageManager
            .getPermissionInfo(DittoRuntimeContract.BIND_PERMISSION, 0)
        assertEquals(PermissionInfo.PROTECTION_SIGNATURE, permission.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE)
        assertTrue(permission.protectionLevel and 0x08000000 != 0)
        val controller = Robolectric.buildService(DittoRuntimeServiceV1::class.java).create()
        try {
            val service = controller.get()
            val intent = Intent(DittoRuntimeContract.RUNTIME_ACTION)
            assertNull(service.onBind(null))
            assertNull(service.onBind(intent))
            assertNull(service.onBind(Intent("wrong").setComponent(component)))
            assertEquals(
                IDittoRuntimeV1.Stub.DESCRIPTOR,
                checkNotNull(service.onBind(intent.setComponent(component))).interfaceDescriptor,
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `disabled runtime and invalid lease fail closed for both trusted hosts`() {
        val binder = DittoRuntimeBinder(
            TrackerDittoOwnership({ it == 123 || it == 456 }, null),
            GuardedRuntime(null, null, FakeRecoveryFence(false)),
        )
        for (uid in listOf(123, 456)) {
            ShadowBinder.setCallingUid(uid)
            val session = Binder()
            assertEquals(DittoContractV1.LEASE_UNAVAILABLE, binder.acquire(session, host).status)
            assertEquals(DittoContractV1.LEASE_STALE, binder.release(session, 1).status)
            val responses = listOf(
                binder.getStatus(session, 1), binder.start(session, 1), binder.stop(session, 1),
                binder.publishCot(session, 1, null), binder.sendChat(session, 1, null),
                binder.registerListener(session, 1, null), binder.unregisterListener(session, 1, null),
            )
            responses.forEach {
                assertEquals(DittoRuntimeResultCode.INACTIVE_LEASE, it.code)
                assertNull(it.status)
            }
        }
    }

    @Test
    fun `all methods reject unauthorized callers`() {
        ShadowBinder.setCallingUid(999)
        val binder = DittoRuntimeBinder(TrackerDittoOwnership({ false }, null), GuardedRuntime(null, null, FakeRecoveryFence(false)))
        val session = Binder()
        assertThrows(SecurityException::class.java) { binder.acquire(session, host) }
        assertThrows(SecurityException::class.java) { binder.release(session, 1) }
        assertThrows(SecurityException::class.java) { binder.getStatus(session, 1) }
        assertThrows(SecurityException::class.java) { binder.start(session, 1) }
        assertThrows(SecurityException::class.java) { binder.stop(session, 1) }
        assertThrows(SecurityException::class.java) { binder.publishCot(session, 1, null) }
        assertThrows(SecurityException::class.java) { binder.sendChat(session, 1, null) }
        assertThrows(SecurityException::class.java) { binder.registerListener(session, 1, null) }
        assertThrows(SecurityException::class.java) { binder.unregisterListener(session, 1, null) }
    }

    @Test
    fun `both hosts share one lease while runtime remains not ready`() {
        val runtime = object : TrackerOwnershipRuntime {
            override fun canAcquireLease() = true
            override fun stopAndProveStopped() = true
        }
        val binder = DittoRuntimeBinder(
            TrackerDittoOwnership({ it == 123 || it == 456 }, runtime),
            GuardedRuntime(null, null, FakeRecoveryFence(false)),
        )
        val session = Binder()
        ShadowBinder.setCallingUid(123)
        val lease = binder.acquire(session, host)
        assertEquals(DittoContractV1.LEASE_ACQUIRED, lease.status)
        assertEquals(DittoRuntimeResultCode.NOT_READY, binder.start(session, lease.generation).code)
        val listener = object : IDittoRuntimeListenerV1.Stub() {
            override fun onStatus(session: android.os.IBinder?, generation: Long, status: DittoRuntimeStatusParcel?) = Unit
            override fun onCot(session: android.os.IBinder?, generation: Long, cot: DittoCotParcel?) = Unit
            override fun onChat(session: android.os.IBinder?, generation: Long, chat: DittoChatParcel?) = Unit
        }
        listOf(
            binder.publishCot(session, lease.generation, DittoCotParcel("<event/>")),
            binder.sendChat(session, lease.generation, DittoChatParcel("room", "id", "message", 1)),
            binder.registerListener(session, lease.generation, listener),
            binder.unregisterListener(session, lease.generation, listener),
        ).forEach {
            assertEquals(DittoRuntimeResultCode.NOT_READY, it.code)
            assertNull(it.status)
        }
        assertNull(binder.stop(session, lease.generation).status)
        assertEquals(DittoRuntimeResultCode.INACTIVE_LEASE, binder.getStatus(session, lease.generation + 1).code)
        ShadowBinder.setCallingUid(456)
        assertEquals(DittoContractV1.LEASE_BUSY, binder.acquire(Binder(), host).status)
        assertEquals(DittoRuntimeResultCode.INACTIVE_LEASE, binder.getStatus(session, lease.generation).code)
        assertEquals(DittoContractV1.LEASE_STALE, binder.release(session, lease.generation).status)
        ShadowBinder.setCallingUid(123)
        assertEquals(DittoContractV1.LEASE_STOPPED, binder.release(session, lease.generation).status)
    }

    @Test
    fun `unsupported sensitive chats and commands never report success or echo content`() {
        val runtime = object : TrackerOwnershipRuntime {
            override fun canAcquireLease() = true
            override fun stopAndProveStopped() = true
        }
        val binder = DittoRuntimeBinder(
            TrackerDittoOwnership({ it == 123 }, runtime),
            GuardedRuntime(null, null, FakeRecoveryFence(false)),
        )
        ShadowBinder.setCallingUid(123)
        val session = Binder()
        val lease = binder.acquire(session, host)
        assertEquals(DittoContractV1.LEASE_ACQUIRED, lease.status)
        for (text in listOf("private synthetic message", "x".repeat(36 * 1024), "#weartakcommand enrollserver synthetic")) {
            val result = binder.sendChat(session, lease.generation, DittoChatParcel("room", "id", text, 1))
            assertEquals(DittoRuntimeResultCode.NOT_READY, result.code)
            assertNull(result.status)
            assertFalse(result.toString().contains(text))
        }
        assertEquals(DittoContractV1.LEASE_STOPPED, binder.release(session, lease.generation).status)
    }
}
