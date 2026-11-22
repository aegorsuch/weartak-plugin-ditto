// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto

import android.text.InputType
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import com.weartak.plugin.ditto.group.GroupBlobStore
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class GroupActivityIdentityTest {
    private class Storage : GroupBlobStore {
        private var value: ByteArray? = null
        override fun read(): ByteArray? = value?.copyOf()
        override fun write(bytes: ByteArray) { value = bytes.copyOf() }
    }

    @Test
    fun `standalone identity settings work without migration coordinator`() {
        val store = PdlMigrationStore(Storage(), SecretKeySpec(ByteArray(32) { 5 }, "AES"))
            .also { it.initializeStandalone("") }
        val controller = Robolectric.buildActivity(GroupActivity::class.java)
        controller.get().identitySettingsProvider = { PdlOwnedSettings.local({ store }, { "" }) }
        controller.setup()
        try {
            val activity = controller.get()
            val views = descendants(activity.window.decorView)
            val loading = activity.getString(R.string.identity_loading)
            val identityStatuses = listOf(
                R.string.identity_loading,
                R.string.identity_community,
                R.string.identity_custom,
                R.string.identity_not_configured,
                R.string.identity_unavailable,
                R.string.identity_invalid,
            ).map(activity::getString)
            val identityStatus = views.filterIsInstance<TextView>().single { it.text in identityStatuses }
            val input = views.filterIsInstance<EditText>()
                .single { it.hint == activity.getString(R.string.identity_custom_hint) }
            val buttons = views.filterIsInstance<Button>()
            val community = buttons.single { it.text == activity.getString(R.string.identity_use_community) }
            val custom = buttons.single { it.text == activity.getString(R.string.identity_use_custom) }
            val save = buttons.single { it.text == activity.getString(R.string.identity_save_custom) }

            val deadline = System.currentTimeMillis() + 5_000
            while (identityStatus.text == loading && System.currentTimeMillis() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertTrue("Encrypted standalone settings failed: ${identityStatus.text}", save.isEnabled)
            assertTrue(input.isEnabled)
            assertEquals(BuildConfig.DITTO_COMMUNITY_IDENTITY.isNotBlank(), community.isEnabled)
            assertFalse(custom.isEnabled)
            assertFalse(input.isSaveEnabled)
            assertEquals(InputType.TYPE_TEXT_VARIATION_PASSWORD,
                input.inputType and InputType.TYPE_MASK_VARIATION)
            assertNotEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun descendants(view: View): List<View> =
        listOf(view) + if (view is ViewGroup) {
            (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) }
        } else emptyList()
}
