// SPDX-License-Identifier: GPL-3.0-only
package com.weartak.plugin.ditto.syntheticfixture

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import com.weartak.plugin.sdk.aidl.IWearTakHostCallback
import com.weartak.plugin.sdk.aidl.IWearTakPlugin
import com.weartak.plugin.sdk.aidl.IWearTakPluginControl
import com.weartak.plugin.sdk.model.*
import com.weartak.plugin.sdk.v2.aidl.IWearTakPluginHostControlV2
import com.weartak.plugin.sdk.v3.aidl.IWearTakPluginHostControlV3

class RuntimeService : Service() {
    override fun onBind(intent: Intent?): IBinder? =
        if (intent?.action == "com.weartak.plugin.ditto.syntheticfixture.RUNTIME")
            (application as FixtureApplication).fixture.binder else null
}

class LifecycleService : Service() {
    private val fixture get() = (application as FixtureApplication).fixture
    private val binder = object : IWearTakPlugin.Stub() {
        override fun getStatus(): PluginStatusParcel {
            val pair = fixture.acknowledged()
            val extras = Bundle()
            if (pair != null) {
                extras.putInt(PROFILE, 1)
                extras.putBinder(SESSION, pair.first)
                extras.putLong(GENERATION, pair.second)
            }
            return PluginStatusParcel(PluginLifecycleState.BOUND, "Synthetic fixture", 0, extras)
        }

        override fun initializePluginV2(init: PluginInitParcel?, control: IWearTakPluginControl?, controlV2: IWearTakPluginHostControlV2?) {
            fixture.requireHost()
            if (init?.hostPackageName != HOST || init.hostUid != android.os.Binder.getCallingUid()) {
                fixture.setProfile(null, 0, 0)
                return
            }
            val extras = init.hostExtras
            fixture.setProfile(extras.getBinder(SESSION), extras.getLong(GENERATION, 0), extras.getInt(PROFILE, 0))
        }

        private fun unsupported(): Nothing {
            fixture.requireHost()
            throw UnsupportedOperationException("Synthetic fixture method unavailable")
        }
        override fun getPluginInfo(): PluginInfoParcel = unsupported()
        override fun getCapabilities(): PluginCapabilitiesParcel = unsupported()
        override fun getApiVersion(): Int = unsupported()
        override fun initializePlugin(init: PluginInitParcel?, control: IWearTakPluginControl?) = unsupported()
        override fun startPlugin() = unsupported()
        override fun stopPlugin() = unsupported()
        override fun shutdownPlugin() = unsupported()
        override fun registerHostCallback(callback: IWearTakHostCallback?) = unsupported()
        override fun unregisterHostCallback(callback: IWearTakHostCallback?) = unsupported()
        override fun getSettingsSchema(): SettingsSchemaParcel = unsupported()
        override fun getSettingsValues(): Bundle = unsupported()
        override fun applySettings(settings: Bundle?) = unsupported()
        override fun applySettingsWithResult(settings: Bundle?, requestId: Int): SettingsApplyResultParcel = unsupported()
        override fun onHostSettingsChanged(settings: HostSettingsParcel?) = unsupported()
        override fun getMainUiSchema(): PluginMainUiSchemaParcel = unsupported()
        override fun getMainUiState(): Bundle = unsupported()
        override fun invokeMainUiAction(action: String?, args: Bundle?) = unsupported()
        override fun initializePluginV3(init: PluginInitParcel?, control: IWearTakPluginControl?, controlV2: IWearTakPluginHostControlV2?, controlV3: IWearTakPluginHostControlV3?) = unsupported()
    }
    override fun onBind(intent: Intent?): IBinder? =
        if (intent?.action == "com.weartak.plugin.ditto.syntheticfixture.LIFECYCLE") binder else null
}
