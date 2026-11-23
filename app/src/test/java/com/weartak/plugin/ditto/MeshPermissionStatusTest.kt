// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import com.weartak.plugin.ditto.MeshPermissionStatus.AutomaticPrompt.AlreadyUsed
import com.weartak.plugin.ditto.MeshPermissionStatus.AutomaticPrompt.Granted
import com.weartak.plugin.ditto.MeshPermissionStatus.AutomaticPrompt.Show
import com.weartak.plugin.ditto.MeshPermissionStatus.AutomaticPrompt.Unavailable
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class MeshPermissionStatusTest {
    private var missing = listOf("android.permission.BLUETOOTH_SCAN")
    private val prefs = RuntimeEnvironment.getApplication()
        .getSharedPreferences("mesh-status-test", Context.MODE_PRIVATE)
        .also { it.edit().clear().commit() }
    private val status = MeshPermissionStatus({ missing }, prefs)

    private companion object {
        val REQUIRED = arrayOf(
            "android.permission.BLUETOOTH_ADVERTISE",
            "android.permission.BLUETOOTH_CONNECT",
            "android.permission.BLUETOOTH_SCAN",
        )
    }

    @After
    fun reset() {
        MeshPermissionStatus.factory = null
        MeshPermissionStatus.resetForTest()
    }

    @Test
    fun `automatic prompt is persistent one shot and rearms only after grant`() {
        var notifications = 0
        val listener: () -> Unit = { notifications++ }
        MeshPermissionStatus.addListener(listener)
        try {
            assertEquals(MeshPermissionStatus.MISSING, status.current())
            assertEquals(Show(missing), status.claimAutomaticPrompt())
            assertEquals(MeshPermissionStatus.DECLINED, status.current())
            assertSame(AlreadyUsed, status.claimAutomaticPrompt())
            assertSame(AlreadyUsed, MeshPermissionStatus({ missing }, prefs).claimAutomaticPrompt())
            assertEquals(missing, status.missingForUserRequest())

            missing = emptyList()
            assertSame(Granted, status.claimAutomaticPrompt())
            assertEquals(MeshPermissionStatus.GRANTED, status.current())

            missing = listOf("android.permission.NEARBY_WIFI_DEVICES")
            assertEquals(MeshPermissionStatus.MISSING, status.current())
            assertEquals(Show(missing), status.claimAutomaticPrompt())
            assertTrue(notifications >= 3)
        } finally {
            MeshPermissionStatus.removeListener(listener)
        }
    }

    @Test
    fun `partial grant signals grant listeners without changing published status`() {
        var statusChanges = 0
        var grantChanges = 0
        val statusListener: () -> Unit = { statusChanges++ }
        val grantListener: () -> Unit = { grantChanges++ }
        missing = listOf("android.permission.BLUETOOTH_SCAN", "android.permission.NEARBY_WIFI_DEVICES")
        MeshPermissionStatus.addListener(statusListener)
        MeshPermissionStatus.addGrantListener(grantListener)
        try {
            assertEquals(MeshPermissionStatus.MISSING, status.observe())
            status.claimAutomaticPrompt()
            assertEquals(MeshPermissionStatus.DECLINED, status.observe())
            val before = statusChanges to grantChanges

            missing = listOf("android.permission.NEARBY_WIFI_DEVICES")
            assertEquals(MeshPermissionStatus.DECLINED, status.observe())
            assertEquals(before.first, statusChanges)
            assertEquals(before.second + 1, grantChanges)

            assertEquals(MeshPermissionStatus.DECLINED, status.observe())
            assertEquals(before.second + 1, grantChanges)
        } finally {
            MeshPermissionStatus.removeListener(statusListener)
            MeshPermissionStatus.removeGrantListener(grantListener)
        }
    }

    @Test
    fun `unreadable grants report unknown and never consume the automatic prompt`() {
        val failing = MeshPermissionStatus({ throw SecurityException("hidden") }, prefs)
        assertNull(failing.current())
        assertNull(failing.missingForUserRequest())
        assertSame(Unavailable, failing.claimAutomaticPrompt())
        assertEquals(MeshPermissionStatus.MISSING, status.current())
    }

    @Test
    fun `production probe reports actual Android grants`() {
        val app = RuntimeEnvironment.getApplication()
        val probe = DittoMeshPermissionProbe(app)
        val shadow = shadowOf(app)
        shadow.denyPermissions(*REQUIRED)
        assertEquals(REQUIRED.toList(), probe.missingPermissions())
        shadow.grantPermissions(*REQUIRED)
        assertEquals(emptyList<String>(), probe.missingPermissions())
    }

    @Test
    fun `failed marker commit is unavailable rather than already used`() {
        val failing = MeshPermissionStatus({ missing }, NonCommittingPrefs(prefs))
        assertSame(Unavailable, failing.claimAutomaticPrompt())
        assertEquals(MeshPermissionStatus.MISSING, failing.current())
        assertEquals(Show(missing), status.claimAutomaticPrompt())
    }

    @Test
    fun `claimed prompt that was never shown is released for retry`() {
        assertEquals(Show(missing), status.claimAutomaticPrompt())
        status.releaseAutomaticPrompt()
        assertEquals(MeshPermissionStatus.MISSING, status.current())
        assertEquals(Show(missing), status.claimAutomaticPrompt())
    }

    @Test
    fun `host prompt activity returns unknown result when grants are unreadable`() {
        MeshPermissionStatus.factory = { MeshPermissionStatus({ throw SecurityException("hidden") }, prefs) }
        val controller = Robolectric.buildActivity(MeshPermissionActivity::class.java).setup()
        val shadow = shadowOf(controller.get())
        assertNull(shadow.lastRequestedPermission)
        assertTrue(controller.get().isFinishing)
        assertEquals(Activity.RESULT_CANCELED, shadow.resultCode)
        assertFalse(checkNotNull(shadow.resultIntent).hasExtra(MeshPermissionStatus.KEY))
        assertFalse(prefs.getBoolean("autoPromptConsumed", false))
    }

    @Test
    fun `host prompt activity requests once and duplicate launch finishes without prompting`() {
        MeshPermissionStatus.factory = { status }
        val intent = Intent(MeshPermissionStatus.ACTION_REQUEST).setPackage(RuntimeEnvironment.getApplication().packageName)
        val first = Robolectric.buildActivity(MeshPermissionActivity::class.java, intent).setup()
        val request = checkNotNull(shadowOf(first.get()).lastRequestedPermission)
        assertArrayEquals(missing.toTypedArray(), request.requestedPermissions)
        assertFalse(first.get().isFinishing)

        val duplicate = Robolectric.buildActivity(MeshPermissionActivity::class.java, intent).setup()
        assertNull(shadowOf(duplicate.get()).lastRequestedPermission)
        assertTrue(duplicate.get().isFinishing)

        first.get().onRequestPermissionsResult(request.requestCode, request.requestedPermissions, intArrayOf(-1))
        assertTrue(first.get().isFinishing)
        assertEquals(MeshPermissionStatus.DECLINED, status.current())
        assertEquals(Activity.RESULT_CANCELED, shadowOf(first.get()).resultCode)
        assertEquals(MeshPermissionStatus.DECLINED, shadowOf(first.get()).resultIntent.getIntExtra(MeshPermissionStatus.KEY, 0))
    }

    @Test
    fun `host prompt activity finishes immediately when permissions are already granted`() {
        missing = emptyList()
        MeshPermissionStatus.factory = { status }
        val controller = Robolectric.buildActivity(MeshPermissionActivity::class.java).setup()
        assertNull(shadowOf(controller.get()).lastRequestedPermission)
        assertTrue(controller.get().isFinishing)
        assertEquals(MeshPermissionStatus.GRANTED, status.current())
        assertEquals(Activity.RESULT_OK, shadowOf(controller.get()).resultCode)
    }

    private class NonCommittingPrefs(private val delegate: SharedPreferences) : SharedPreferences by delegate {
        override fun edit(): SharedPreferences.Editor = NonCommittingEditor(delegate.edit())
    }

    private class NonCommittingEditor(private val delegate: SharedPreferences.Editor) : SharedPreferences.Editor by delegate {
        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { delegate.putBoolean(key, value) }
        override fun remove(key: String?): SharedPreferences.Editor = apply { delegate.remove(key) }
        override fun commit(): Boolean = false
    }
}
