// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.pdl

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PermissionInfo
import android.os.Binder
import android.os.IBinder
import android.os.RemoteException
import com.weartak.plugin.sdk.dittopdl.v1.DittoPdlApplyResultV1
import com.weartak.plugin.sdk.dittopdl.v1.DittoPdlContractV1
import com.weartak.plugin.sdk.dittopdl.v1.DittoPdlSessionResultV1
import com.weartak.plugin.sdk.dittopdl.v1.DittoPdlStatusV1
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class DittoPdlControlTest {
    private class Token : Binder() {
        private var recipient: IBinder.DeathRecipient? = null
        private var alive = true
        var rejectDeathRegistration = false
        override fun isBinderAlive() = alive
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
            if (rejectDeathRegistration) throw RemoteException("unavailable")
            this.recipient = recipient
        }
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean {
            if (this.recipient !== recipient) return false
            this.recipient = null
            return true
        }
        fun die() {
            alive = false
            recipient?.binderDied()
        }
        fun deathCallback() = checkNotNull(recipient)
    }

    @Test
    fun `service requires signature permission and expected action`() {
        val context = RuntimeEnvironment.getApplication()
        val info = context.packageManager.getServiceInfo(ComponentName(context, DittoPdlServiceV1::class.java), 0)
        assertTrue(info.exported)
        assertEquals(DittoPdlContractV1.BIND_PERMISSION, info.permission)
        assertEquals(
            PermissionInfo.PROTECTION_SIGNATURE,
            context.packageManager.getPermissionInfo(DittoPdlContractV1.BIND_PERMISSION, 0).protection,
        )
        val service = Robolectric.buildService(DittoPdlServiceV1::class.java).create()
        try {
            assertNull(service.get().onBind(Intent("unexpected")))
            assertNotNull(service.get().onBind(Intent(DittoPdlContractV1.ACTION)))
            service.get().onUnbind(Intent(DittoPdlContractV1.ACTION))
        } finally {
            service.destroy()
        }
    }

    @Test
    fun `live authorized session reports unavailable without retaining identity`() {
        var caller = 123
        var authorized = true
        val control = DittoPdlControl({ caller }, { it == 123 && authorized })
        val token = Token()
        val other = Token()
        assertEquals(DittoPdlSessionResultV1.OK, control.openSession(token))
        assertEquals(DittoPdlSessionResultV1.BUSY, control.openSession(other))
        assertEquals(DittoPdlContractV1.VERSION, control.getVersion(token))
        assertEquals(DittoPdlApplyResultV1.INVALID_ARGUMENT, control.applyCustomPdl(token, "", "identity"))
        assertEquals(DittoPdlApplyResultV1.UNAVAILABLE, control.applyCustomPdl(token, "operation-1", "identity"))
        assertEquals(DittoPdlStatusV1.UNKNOWN, control.getApplyStatus(token, "operation-1"))
        caller = 456
        assertEquals(DittoPdlApplyResultV1.UNAUTHORIZED, control.applyCustomPdl(token, "operation-1", "identity"))
        assertEquals(DittoPdlContractV1.VERSION_UNAVAILABLE, control.getVersion(token))
        caller = 123
        authorized = false
        assertEquals(DittoPdlSessionResultV1.UNAUTHORIZED, control.closeSession(token))
        authorized = true
        assertEquals(DittoPdlSessionResultV1.OK, control.closeSession(token))
        assertEquals(DittoPdlStatusV1.INACTIVE_SESSION, control.getApplyStatus(token, "operation-1"))
        control.close()
        assertEquals(DittoPdlSessionResultV1.UNAVAILABLE, control.openSession(other))
    }

    @Test
    fun `session death invalidates token and allows a new session`() {
        val control = DittoPdlControl({ 123 }, { it == 123 })
        val first = Token()
        val second = Token()
        assertEquals(DittoPdlSessionResultV1.OK, control.openSession(first))
        first.die()
        assertEquals(DittoPdlApplyResultV1.INACTIVE_SESSION, control.applyCustomPdl(first, "op-1", "identity"))
        assertEquals(DittoPdlSessionResultV1.OK, control.openSession(second))
        assertEquals(DittoPdlContractV1.VERSION, control.getVersion(second))
        control.close()
    }

    @Test
    fun `failed death registration cannot establish session`() {
        val control = DittoPdlControl({ 123 }, { it == 123 })
        val token = Token().apply { rejectDeathRegistration = true }
        assertEquals(DittoPdlSessionResultV1.UNAVAILABLE, control.openSession(token))
        assertEquals(DittoPdlContractV1.VERSION_UNAVAILABLE, control.getVersion(token))
        control.close()
    }

    @Test
    fun `delayed old death callback cannot revoke replacement session`() {
        val control = DittoPdlControl({ 123 }, { it == 123 })
        val token = Token()
        assertEquals(DittoPdlSessionResultV1.OK, control.openSession(token))
        val oldDeath = token.deathCallback()
        assertEquals(DittoPdlSessionResultV1.OK, control.closeSession(token))
        assertEquals(DittoPdlSessionResultV1.OK, control.openSession(token))
        oldDeath.binderDied()
        assertEquals(DittoPdlContractV1.VERSION, control.getVersion(token))
        control.close()
    }
}
