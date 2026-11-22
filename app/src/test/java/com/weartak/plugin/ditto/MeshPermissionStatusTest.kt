// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.content.Context
import android.content.Intent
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
            assertEquals(missing, status.claimAutomaticPrompt())
            assertEquals(MeshPermissionStatus.DECLINED, status.current())
            assertNull(status.claimAutomaticPrompt())
            assertNull(MeshPermissionStatus({ missing }, prefs).claimAutomaticPrompt())
            assertEquals(missing, status.missingForUserRequest())

            missing = emptyList()
            assertNull(status.claimAutomaticPrompt())
            assertEquals(MeshPermissionStatus.GRANTED, status.current())

            missing = listOf("android.permission.NEARBY_WIFI_DEVICES")
            assertEquals(MeshPermissionStatus.MISSING, status.current())
            assertEquals(missing, status.claimAutomaticPrompt())
            assertTrue(notifications >= 3)
        } finally {
            MeshPermissionStatus.removeListener(listener)
        }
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
    }

    @Test
    fun `host prompt activity finishes immediately when permissions are already granted`() {
        missing = emptyList()
        MeshPermissionStatus.factory = { status }
        val controller = Robolectric.buildActivity(MeshPermissionActivity::class.java).setup()
        assertNull(shadowOf(controller.get()).lastRequestedPermission)
        assertTrue(controller.get().isFinishing)
        assertEquals(MeshPermissionStatus.GRANTED, status.current())
    }
}
