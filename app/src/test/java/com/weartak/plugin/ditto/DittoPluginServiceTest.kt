package com.weartak.plugin.ditto

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.content.pm.Signature
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.RemoteException
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.Switch
import com.weartak.plugin.ditto.group.CotForwardingSetting
import com.weartak.plugin.ditto.group.GroupBlobStore
import com.weartak.plugin.ditto.group.GroupSettings
import com.weartak.plugin.ditto.group.PrivateGroups
import com.weartak.plugin.ditto.lifecycle.DittoRuntimeActivationGate
import com.weartak.plugin.ditto.lifecycle.DittoRuntimeOwner
import com.weartak.plugin.sdk.WearTakPluginContract
import com.weartak.plugin.sdk.aidl.IWearTakHostCallback
import com.weartak.plugin.sdk.lifecycle.PluginLifecycleEvent
import com.weartak.plugin.sdk.lifecycle.PluginLifecycleMachine
import com.weartak.plugin.sdk.model.PluginInitParcel
import com.weartak.plugin.sdk.model.PluginLifecycleState
import com.weartak.plugin.sdk.model.SettingsApplyMode
import com.weartak.plugin.sdk.model.SettingsFieldTypes
import com.weartak.plugin.sdk.ditto.v1.DittoContractV1
import com.weartak.plugin.sdk.ditto.v1.IDittoHostControlV1
import com.weartak.plugin.sdk.routestatus.RouteConnectionState
import com.weartak.plugin.sdk.routestatus.RouteStatusContract
import com.weartak.plugin.sdk.routestatus.RouteStatusResultCode
import com.weartak.plugin.sdk.routestatus.aidl.IPluginRouteStatusControlV1
import com.weartak.plugin.sdk.routestatus.model.PluginRouteStatusParcel
import com.weartak.plugin.sdk.validation.ContractValidationResult
import com.weartak.plugin.sdk.validation.SettingsSchemaContractValidator
import org.junit.Assert.*
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowBinder
import java.io.IOException
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
class DittoPluginServiceTest {
    private val hostUid = 12345
    private val otherUid = 12346
    private val hostPackage = "example.host"
    private val serviceBindings = mutableListOf<DittoPluginBinder>()

    private fun boundBinder(groups: PrivateGroups? = null, forwarding: CotForwardingSetting? = null): DittoPluginBinder {
        if (groups != null) {
            val lifecycle = PluginLifecycleMachine()
            lifecycle.dispatch(PluginLifecycleEvent.BIND_ATTACHED)
            val app = RuntimeEnvironment.getApplication()
            return DittoPluginBinder(
                app,
                lifecycle,
                groupFactory = { groups },
                cotForwarding = { forwarding ?: CotForwardingSetting.forApp(app) },
            )
        }
        val service = Robolectric.buildService(DittoPluginService::class.java).create().get()
        return (service.onBind(Intent(WearTakPluginContract.ACTION_PLUGIN_SERVICE)) as DittoPluginBinder)
            .also(serviceBindings::add)
    }

    private class TestGroupStorage : GroupBlobStore {
        private var value: ByteArray? = null
        override fun read(): ByteArray? = value?.copyOf()
        override fun write(bytes: ByteArray) { value = bytes.copyOf() }
    }

    @Suppress("DEPRECATION")
    private fun installCaller(
        name: String,
        uid: Int,
        signed: Boolean = true,
        granted: Boolean = true,
    ) {
        val app = RuntimeEnvironment.getApplication()
        val pm = shadowOf(app.packageManager)
        val signature = Signature("010203")
        pm.getInternalMutablePackageInfo(app.packageName).signatures = arrayOf(signature)
        pm.addPackage(PackageInfo().apply {
            packageName = name
            applicationInfo = ApplicationInfo().apply { packageName = name; this.uid = uid }
            signatures = arrayOf(if (signed) signature else Signature("040506"))
            requestedPermissions = arrayOf(WearTakPluginContract.PERMISSION_BIND_PLUGIN)
            requestedPermissionsFlags = intArrayOf(if (granted) PackageInfo.REQUESTED_PERMISSION_GRANTED else 0)
        })
        pm.setPackagesForUid(uid, name)
    }

    private fun init(uid: Int = hostUid, name: String = hostPackage) =
        PluginInitParcel(name, uid, BuildConfig.APPLICATION_ID)

    private class QueuedExecutor : AbstractExecutorService() {
        private val tasks = ArrayDeque<Runnable>()
        private var stopped = false
        override fun execute(command: Runnable) { check(!stopped); tasks.addLast(command) }
        fun runAll() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }
        override fun shutdown() { stopped = true }
        override fun shutdownNow(): MutableList<Runnable> {
            stopped = true
            return tasks.toMutableList().also { tasks.clear() }
        }
        override fun isShutdown() = stopped
        override fun isTerminated() = stopped && tasks.isEmpty()
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = isTerminated
    }

    private class RouteControl : IPluginRouteStatusControlV1.Stub() {
        val reports = mutableListOf<PluginRouteStatusParcel>()
        val removals = mutableListOf<String>()
        var result = RouteStatusResultCode.OK
        var rejectDeathRegistration = false
        private var recipient: IBinder.DeathRecipient? = null
        private var alive = true
        override fun isBinderAlive() = alive
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
            if (rejectDeathRegistration) throw RemoteException("host unavailable")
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
            recipient = null
        }
        override fun getContractVersion() = RouteStatusContract.CONTRACT_VERSION
        override fun reportRouteStatus(status: PluginRouteStatusParcel): Int {
            reports.add(status)
            return result
        }
        override fun removeRoute(routeId: String): Int {
            removals.add(routeId)
            return result
        }
        override fun clearRoutes() = result
    }

    private fun routeInit(control: RouteControl, enabled: Boolean = true) = init().copy(
        hostExtras = Bundle().apply {
            putBoolean(RouteStatusContract.EXTRA_CAPABILITY, enabled)
            putBinder(RouteStatusContract.EXTRA_CONTROL, control)
        },
    )

    private fun binderWithExecutor(executor: QueuedExecutor): DittoPluginBinder {
        val lifecycle = PluginLifecycleMachine()
        lifecycle.dispatch(PluginLifecycleEvent.BIND_ATTACHED)
        return DittoPluginBinder(RuntimeEnvironment.getApplication(), lifecycle, executor)
    }

    @After
    fun resetCaller() {
        serviceBindings.forEach { it.close() }
        ShadowBinder.reset()
    }

    @Test
    fun `preactivation does not start legacy runtime when controls are missing`() {
        installCaller(hostPackage, hostUid)
        ShadowBinder.setCallingUid(hostUid)
        val lifecycle = PluginLifecycleMachine()
        lifecycle.dispatch(PluginLifecycleEvent.BIND_ATTACHED)
        var creations = 0
        val owner = DittoRuntimeOwner(
            runtimeFactory = { creations++; error("native runtime must not start") },
            activationGate = DittoRuntimeActivationGate { true },
        )
        val preactivation = PluginPreactivation(
            { true }, { _, _ -> true }, FakeRecoveryFence(), PreactivationProcessGate(), {},
        )
        val binder = DittoPluginBinder(
            RuntimeEnvironment.getApplication(), lifecycle, runtimeOwner = owner, preactivation = preactivation,
        )
        try {
            binder.initializePluginV2(init(), null, null)
            binder.startPlugin()
            assertEquals(0, creations)
            assertEquals(PluginPreactivation.State.UNAVAILABLE, preactivation.state())
        } finally {
            binder.close()
        }
    }

    @Test
    fun `service requires expected action and signature permission`() {
        val service = Robolectric.buildService(DittoPluginService::class.java).create().get()
        assertNull(service.onBind(Intent("unexpected")))
        val app = RuntimeEnvironment.getApplication()
        val info = app.packageManager.getServiceInfo(
            ComponentName(app, DittoPluginService::class.java),
            PackageManager.GET_META_DATA,
        )
        assertTrue(info.exported)
        assertEquals(WearTakPluginContract.PERMISSION_BIND_PLUGIN, info.permission)
        val groups = app.packageManager.getActivityInfo(
            ComponentName(app, GroupActivity::class.java), 0,
        )
        assertFalse(groups.exported)
        val identityActivity = app.packageManager.getActivityInfo(
            ComponentName(app, DittoIdentityActivity::class.java), 0,
        )
        assertTrue(identityActivity.enabled)
        assertTrue(identityActivity.exported)
        assertEquals(WearTakPluginContract.PERMISSION_BIND_PLUGIN, identityActivity.permission)
        val meshPrompt = app.packageManager.getActivityInfo(
            ComponentName(app, MeshPermissionActivity::class.java), 0,
        )
        assertTrue(meshPrompt.exported)
        assertEquals(WearTakPluginContract.PERMISSION_BIND_PLUGIN, meshPrompt.permission)
        assertEquals(
            listOf(MeshPermissionActivity::class.java.name),
            app.packageManager.queryIntentActivities(
                Intent(MeshPermissionStatus.ACTION_REQUEST).setPackage(app.packageName), 0,
            ).map { it.activityInfo.name },
        )
        val launch = app.packageManager.getLaunchIntentForPackage(app.packageName)
        assertNotNull(launch)
        assertEquals(Intent.ACTION_MAIN, launch!!.action)
        assertEquals(DittoIdentityActivity::class.java.name, launch.component?.className)
        assertEquals(R.drawable.ic_integration_ditto, app.applicationInfo.icon)
        val permission = app.packageManager.getPermissionInfo(info.permission, 0)
        assertEquals(
            PermissionInfo.PROTECTION_SIGNATURE,
            permission.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE,
        )
        val packageInfo = app.packageManager.getPackageInfo(
            app.packageName,
            PackageManager.GET_META_DATA or PackageManager.GET_PERMISSIONS,
        )
        assertTrue(packageInfo.applicationInfo!!.metaData.getBoolean("com.google.android.wearable.standalone"))
        val dittoLicense = app.assets.open("licenses/ditto-binary-license.txt")
            .bufferedReader()
            .use { it.readText() }
        assertTrue(dittoLicense.startsWith("Ditto Binary License"))
        val dittoPermissions = mutableSetOf(
            "android.permission.BLUETOOTH_ADVERTISE",
            "android.permission.BLUETOOTH_CONNECT",
            "android.permission.BLUETOOTH_SCAN",
            "android.permission.INTERNET",
            "android.permission.ACCESS_WIFI_STATE",
            "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.CHANGE_NETWORK_STATE",
            "android.permission.CHANGE_WIFI_MULTICAST_STATE",
            "android.permission.CHANGE_WIFI_STATE",
            "android.permission.NEARBY_WIFI_DEVICES",
        )
        if (Build.VERSION.SDK_INT <= 30) {
            dittoPermissions += "android.permission.BLUETOOTH"
            dittoPermissions += "android.permission.BLUETOOTH_ADMIN"
            dittoPermissions += "android.permission.ACCESS_COARSE_LOCATION"
        }

        if (Build.VERSION.SDK_INT <= 32) dittoPermissions += "android.permission.ACCESS_FINE_LOCATION"
        val requestedPermissions = packageInfo.requestedPermissions.orEmpty().toSet()
        assertEquals(
            dittoPermissions + "${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
            requestedPermissions,
        )
    }

    @Test
    fun `plugin and launcher show edge sync title`() {
        val app = RuntimeEnvironment.getApplication()
        val binder = boundBinder()
        try {
            assertEquals("Ditto Edge Sync", binder.pluginInfo.displayName)
            val summary = checkNotNull(binder.status.extras.getBundle(DittoPluginBinder.IDENTITY_SUMMARY_V1))
            assertEquals(setOf("version", "revision", "availability"), summary.keySet())
            assertEquals(1, summary.getInt("version"))
            assertEquals(1L, summary.getLong("revision"))
            assertEquals(0, summary.getInt("availability"))
            assertEquals("Ditto Edge Sync", app.packageManager.getApplicationLabel(app.applicationInfo).toString())
        } finally {
            binder.close()
        }
    }

    @Test
    fun `summary follows binder closure and a new binder has a fresh epoch`() {
        installCaller(hostPackage, hostUid)
        ShadowBinder.setCallingUid(hostUid)
        val lifecycle = PluginLifecycleMachine()
        lifecycle.dispatch(PluginLifecycleEvent.BIND_ATTACHED)
        val summary = IdentitySummary()
        val binder = DittoPluginBinder(RuntimeEnvironment.getApplication(), lifecycle, identitySummary = summary)
        binder.initializePlugin(init(), null)
        val session = summary.beginSession("test-session")
        assertTrue(summary.publish(session, IdentitySummary.Source.CUSTOM, false, false))
        val active = checkNotNull(binder.status.extras.getBundle(DittoPluginBinder.IDENTITY_SUMMARY_V1))
        assertEquals("test-session", active.getString("sessionId"))
        binder.close()
        assertFalse(summary.publish(session, IdentitySummary.Source.NONE, true, true))
        assertThrows(SecurityException::class.java) { binder.status }

        val next = boundBinder()
        try {
            val fresh = checkNotNull(next.status.extras.getBundle(DittoPluginBinder.IDENTITY_SUMMARY_V1))
            assertEquals(1L, fresh.getLong("revision"))
            assertEquals(0, fresh.getInt("availability"))
        } finally {
            next.close()
        }
    }

    @Test
    fun `group screen allows screenshots and exposes local controls`() {
        val restored = Bundle().apply {
            putString("pendingImportName", "Lake")
            putString("waitingForExport", "a".repeat(32))
        }
        val controller = Robolectric.buildActivity(GroupActivity::class.java).create(restored)
        try {
            val activity = controller.get()
            assertEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
            fun buttons(view: View): List<String> = when (view) {
                is Button -> listOf(view.text.toString())
                is ViewGroup -> (0 until view.childCount).flatMap { buttons(view.getChildAt(it)) }
                else -> emptyList()
            }
            val labels = buttons(activity.findViewById(android.R.id.content))
            assertTrue(labels.contains(activity.getString(R.string.group_create)))
            assertTrue(labels.contains(activity.getString(R.string.group_import)))
            assertTrue(labels.contains(activity.getString(R.string.group_export)))
            fun switches(view: View): Int = when (view) {
                is Switch -> 1
                is ViewGroup -> (0 until view.childCount).sumOf { switches(view.getChildAt(it)) }
                else -> 0
            }
            assertEquals(0, switches(activity.findViewById(android.R.id.content)))
            assertTrue(activity.getString(R.string.group_inactive_notice).contains("Other routes are not private"))
            val saved = Bundle()
            controller.saveInstanceState(saved)
            assertEquals("Lake", saved.getString("pendingImportName"))
            assertEquals("a".repeat(32), saved.getString("waitingForExport"))
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `valid host initialization never starts unavailable transport`() {
        installCaller(hostPackage, hostUid)
        ShadowBinder.setCallingUid(hostUid)
        val binder = boundBinder()
        assertEquals("com.weartak.plugin.ditto", RuntimeEnvironment.getApplication().packageName)
        assertEquals(BuildConfig.APPLICATION_ID, binder.getPluginInfo().pluginId)
        assertEquals(BuildConfig.APPLICATION_ID, binder.getPluginInfo().packageName)
        assertTrue(binder.getCapabilities().externalSettingsActivity)
        assertFalse(binder.getCapabilities().hostedMainUi)
        binder.initializePluginV3(init(), null, null, null)
        binder.startPlugin()
        assertEquals(PluginLifecycleState.READY, binder.getStatus().state)
        assertEquals(DittoPluginBinder.UNAVAILABLE, binder.getStatus().message)
        binder.shutdownPlugin()
        binder.initializePluginV2(init(), null, null)
        assertEquals(PluginLifecycleState.SHUTDOWN, binder.getStatus().state)
    }

    @Test
    fun `lifecycle acknowledges only negotiated live lease and clears on stop`() {
        installCaller(hostPackage, hostUid)
        ShadowBinder.setCallingUid(hostUid)
        val owner = TrackerDittoOwnership({ it == hostUid }, object : TrackerOwnershipRuntime {
            override fun canAcquireLease() = true
            override fun stopAndProveStopped() = true
        })
        val profile = DittoPliProfile(owner)
        val lifecycle = PluginLifecycleMachine()
        lifecycle.dispatch(PluginLifecycleEvent.BIND_ATTACHED)
        val binder = DittoPluginBinder(RuntimeEnvironment.getApplication(), lifecycle, pliProfile = profile)
        val session = Binder()
        val control = object : IDittoHostControlV1.Stub() {
            override fun quiesceBundledEngine() = true
        }
        try {
            binder.initializePluginV2(init(), null, null)
            assertFalse(binder.getStatus().extras.containsKey(DittoPliProfile.PROFILE))
            val lease = owner.acquire(session, control)
            assertEquals(DittoContractV1.LEASE_ACQUIRED, lease.status)
            val request = init().copy(hostExtras = Bundle().apply {
                putInt(DittoPliProfile.PROFILE, 1)
                putBinder(DittoPliProfile.SESSION, session)
                putLong(DittoPliProfile.GENERATION, lease.generation)
            })
            binder.initializePluginV2(request, null, null)
            val extras = binder.getStatus().extras
            assertEquals(1, extras.getInt(DittoPliProfile.PROFILE))
            assertSame(session, extras.getBinder(DittoPliProfile.SESSION))
            assertEquals(lease.generation, extras.getLong(DittoPliProfile.GENERATION))
            binder.stopPlugin()
            assertFalse(binder.getStatus().extras.containsKey(DittoPliProfile.PROFILE))
            assertEquals(DittoContractV1.LEASE_STOPPED, owner.release(session, lease.generation).status)
        } finally {
            binder.close()
        }
    }

    @Test
    fun `authenticated route reports unavailable and retries rejected report with increasing sequence`() {
        installCaller(hostPackage, hostUid)
        installCaller("example.other", otherUid)
        val executor = QueuedExecutor()
        val binder = binderWithExecutor(executor)
        val control = RouteControl()
        ShadowBinder.setCallingUid(otherUid)
        assertThrows(SecurityException::class.java) {
            binder.initializePluginV2(routeInit(control), null, null)
        }
        executor.runAll()
        assertTrue(control.reports.isEmpty())
        ShadowBinder.setCallingUid(hostUid)
        binder.initializePluginV2(routeInit(control, enabled = false), null, null)
        executor.runAll()
        assertTrue(control.reports.isEmpty())
        control.result = RouteStatusResultCode.INACTIVE_SESSION
        binder.initializePluginV2(routeInit(control), null, null)
        assertTrue(control.reports.isEmpty())
        executor.runAll()
        control.result = RouteStatusResultCode.OK
        binder.initializePluginV3(routeInit(control), null, null, null)
        executor.runAll()
        assertEquals(2, control.reports.size)
        assertEquals(control.reports.first().sequence + 1, control.reports.last().sequence)
        control.reports.forEach {
            assertEquals(DittoRouteStatus.ROUTE_ID, it.routeId)
            assertEquals("Ditto", it.label)
            assertEquals(RouteConnectionState.DISCONNECTED, it.state)
            assertEquals("Runtime unavailable", it.statusText)
        }
        binder.shutdownPlugin()
        executor.runAll()
        assertEquals(listOf(DittoRouteStatus.ROUTE_ID), control.removals)
        binder.close()
    }

    @Test
    fun `stale route updates are fenced on replacement death and close`() {
        installCaller(hostPackage, hostUid)
        ShadowBinder.setCallingUid(hostUid)
        val executor = QueuedExecutor()
        val binder = binderWithExecutor(executor)
        val old = RouteControl()
        val replacement = RouteControl()
        binder.initializePluginV2(routeInit(old), null, null)
        binder.initializePluginV2(routeInit(replacement), null, null)
        executor.runAll()
        assertTrue(old.reports.isEmpty())
        assertEquals(1, replacement.reports.size)
        binder.initializePluginV2(routeInit(replacement), null, null)
        replacement.die()
        executor.runAll()
        assertEquals(1, replacement.reports.size)
        val reconnected = RouteControl()
        binder.initializePluginV2(routeInit(reconnected), null, null)
        executor.runAll()
        assertEquals(RouteConnectionState.DISCONNECTED, reconnected.reports.single().state)
        assertTrue(reconnected.reports.single().sequence > replacement.reports.single().sequence)
        binder.initializePluginV2(routeInit(reconnected), null, null)
        binder.close()
        executor.runAll()
        assertEquals(1, reconnected.reports.size)
    }

    @Test
    fun `capability withdrawal removes route and failed death registration does not report`() {
        installCaller(hostPackage, hostUid)
        ShadowBinder.setCallingUid(hostUid)
        val executor = QueuedExecutor()
        val binder = binderWithExecutor(executor)
        val control = RouteControl()
        binder.initializePluginV2(routeInit(control), null, null)
        executor.runAll()
        binder.initializePluginV2(routeInit(control, enabled = false), null, null)
        executor.runAll()
        assertEquals(listOf(DittoRouteStatus.ROUTE_ID), control.removals)
        val unavailable = RouteControl().apply { rejectDeathRegistration = true }
        binder.initializePluginV2(routeInit(unavailable), null, null)
        executor.runAll()
        assertTrue(unavailable.reports.isEmpty())
        unavailable.rejectDeathRegistration = false
        binder.initializePluginV2(routeInit(unavailable), null, null)
        executor.runAll()
        assertEquals(RouteConnectionState.DISCONNECTED, unavailable.reports.single().state)
        binder.close()
    }

    @Test
    fun `core initialization sequence accepts v2 and v3 without starting runtime`() {
        installCaller(hostPackage, hostUid)
        ShadowBinder.setCallingUid(hostUid)
        for (v3 in listOf(false, true)) {
            val binder = boundBinder()
            assertEquals(BuildConfig.APPLICATION_ID, binder.getPluginInfo().pluginId)
            assertEquals(WearTakPluginContract.CONTRACT_API_VERSION, binder.getApiVersion())
            if (v3) {
                binder.initializePluginV3(init(), null, null, null)
            } else {
                binder.initializePluginV2(init(), null, null)
            }
            binder.registerHostCallback(IWearTakHostCallback.Stub.asInterface(Binder()))
            binder.startPlugin()
            assertEquals(PluginLifecycleState.READY, binder.getStatus().state)
            assertEquals(DittoPluginBinder.UNAVAILABLE, binder.getStatus().message)
            binder.close()
        }
    }

    @Test
    fun `ordinary host initialization does not adopt community identity control`() {
        installCaller(hostPackage, hostUid)
        ShadowBinder.setCallingUid(hostUid)
        val lifecycle = PluginLifecycleMachine()
        lifecycle.dispatch(PluginLifecycleEvent.BIND_ATTACHED)
        val candidate = CommunityControlCandidate(trustHost = { uid, name -> uid == hostUid && name == hostPackage })
        val binder = DittoPluginBinder(RuntimeEnvironment.getApplication(), lifecycle, communityControl = candidate)
        val control = RouteControl()
        val init = init().copy(hostExtras = Bundle().apply {
            putInt("com.weartak.plugin.ditto.community.version", 1)
            putBinder("com.weartak.plugin.ditto.community.v1", control)
        })
        assertFalse(candidate.hasCandidate)
        binder.initializePluginV2(init, null, null)
        assertFalse(candidate.hasCandidate)
        assertEquals(DittoPluginBinder.UNAVAILABLE, binder.getStatus().message)
        binder.stopPlugin()
        assertFalse(candidate.hasCandidate)
        binder.close()
    }

    @Test
    fun `invalid initialization and settings fail closed`() {
        installCaller(hostPackage, hostUid)
        ShadowBinder.setCallingUid(hostUid)
        val groups = PrivateGroups.open(TestGroupStorage(), SecretKeySpec(ByteArray(32) { 2 }, "AES"))
        val binder = boundBinder(groups)
        assertThrows(SecurityException::class.java) { binder.initializePluginV2(null, null, null) }
        assertThrows(SecurityException::class.java) {
            binder.initializePluginV2(PluginInitParcel(hostPackage, hostUid, ""), null, null)
        }
        assertThrows(SecurityException::class.java) {
            binder.initializePluginV2(PluginInitParcel(hostPackage, hostUid, "wrong.package"), null, null)
        }
        assertThrows(SecurityException::class.java) { binder.startPlugin() }
        assertEquals(PluginLifecycleState.BOUND, binder.getStatus().state)
        assertTrue(binder.getSettingsSchema().fields.isEmpty())
        assertThrows(SecurityException::class.java) {
            binder.applySettingsWithResult(Bundle(), SettingsApplyMode.PARTIAL_PATCH)
        }
        binder.initializePluginV2(init(), null, null)
        val result = binder.applySettingsWithResult(
            Bundle().apply { putString(GroupSettings.GROUP_FIELD, "unknown") },
            SettingsApplyMode.PARTIAL_PATCH,
        )
        assertFalse(result.success)
        assertEquals("INVALID_SETTINGS", result.errors.single().code)
        assertEquals("community", binder.getSettingsValues().getString(GroupSettings.GROUP_FIELD))
    }

    @Test
    fun `authenticated hosted selection persists and never exposes membership key`() {
        installCaller(hostPackage, hostUid)
        installCaller("example.other", otherUid)
        ShadowBinder.setCallingUid(hostUid)
        val storage = TestGroupStorage()
        val wrappingKey = SecretKeySpec(ByteArray(32) { 2 }, "AES")
        val groups = PrivateGroups.open(storage, wrappingKey)
        groups.importMembership("SpringLake", ByteArray(16) { 1 }, ByteArray(32) { 3 })
        val groupId = groups.options().last().id
        val binder = boundBinder(groups)
        binder.initializePluginV2(init(), null, null)
        val schema = binder.getSettingsSchema()
        assertTrue(SettingsSchemaContractValidator.validate(schema) is ContractValidationResult.Ok)
        assertEquals(
            setOf("community", groupId),
            schema.fields.single { it.fieldId == GroupSettings.GROUP_FIELD }.options.map { it.value }.toSet(),
        )
        val result = binder.applySettingsWithResult(
            Bundle().apply { putString(GroupSettings.GROUP_FIELD, groupId) },
            SettingsApplyMode.PARTIAL_PATCH,
        )
        assertTrue(result.success)
        assertEquals(setOf(GroupSettings.GROUP_FIELD, GroupSettings.FORWARD_FIELD), result.values.keySet())
        assertEquals(groupId, PrivateGroups.open(storage, wrappingKey).selected())
        ShadowBinder.setCallingUid(otherUid)
        assertThrows(SecurityException::class.java) {
            binder.applySettingsWithResult(
                Bundle().apply { putString(GroupSettings.GROUP_FIELD, "community") },
                SettingsApplyMode.PARTIAL_PATCH,
            )
        }
        assertEquals(groupId, groups.selected())
    }

    @Test
    fun `hosted settings declare forwardOutboundCot toggle that Core requires for Ditto routes`() {
        installCaller(hostPackage, hostUid)
        ShadowBinder.setCallingUid(hostUid)
        val storage = TestGroupStorage()
        val wrappingKey = SecretKeySpec(ByteArray(32) { 2 }, "AES")
        val groups = PrivateGroups.open(storage, wrappingKey)
        groups.importMembership("SpringLake", ByteArray(16) { 1 }, ByteArray(32) { 3 })
        val groupId = groups.options().last().id
        groups.select(groupId)
        val binder = boundBinder(groups)
        binder.initializePluginV2(init(), null, null)
        val schema = binder.getSettingsSchema()
        assertTrue(SettingsSchemaContractValidator.validate(schema) is ContractValidationResult.Ok)
        val toggle = schema.fields.single { it.fieldId == GroupSettings.FORWARD_FIELD }
        assertEquals(SettingsFieldTypes.TOGGLE, toggle.fieldType)
        assertEquals("true", toggle.defaultValueLiteral)
        assertTrue(binder.getSettingsValues().getBoolean(GroupSettings.FORWARD_FIELD, false))

        val off = binder.applySettingsWithResult(
            Bundle().apply { putBoolean(GroupSettings.FORWARD_FIELD, false) },
            SettingsApplyMode.PARTIAL_PATCH,
        )
        assertTrue(off.success)
        assertTrue(off.anyValueChanged)
        assertFalse(off.values.getBoolean(GroupSettings.FORWARD_FIELD, true))
        assertEquals(groupId, off.values.getString(GroupSettings.GROUP_FIELD))
        assertEquals(groupId, PrivateGroups.open(storage, wrappingKey).selected())
        assertFalse(CotForwardingSetting.forApp(RuntimeEnvironment.getApplication()).enabled())

        val groupOnly = binder.applySettingsWithResult(
            Bundle().apply { putString(GroupSettings.GROUP_FIELD, "community") },
            SettingsApplyMode.PARTIAL_PATCH,
        )
        assertTrue(groupOnly.success)
        assertFalse(groupOnly.values.getBoolean(GroupSettings.FORWARD_FIELD, true))

        val missingToggle = binder.applySettingsWithResult(
            Bundle().apply { putString(GroupSettings.GROUP_FIELD, "community") },
            SettingsApplyMode.FULL_REPLACEMENT,
        )
        assertFalse(missingToggle.success)
        val wrongType = binder.applySettingsWithResult(
            Bundle().apply { putString(GroupSettings.FORWARD_FIELD, "true") },
            SettingsApplyMode.PARTIAL_PATCH,
        )
        assertFalse(wrongType.success)
        assertEquals("INVALID_SETTINGS", wrongType.errors.single().code)
        val full = binder.applySettingsWithResult(
            Bundle().apply {
                putString(GroupSettings.GROUP_FIELD, groupId)
                putBoolean(GroupSettings.FORWARD_FIELD, true)
            },
            SettingsApplyMode.FULL_REPLACEMENT,
        )
        assertTrue(full.success)
        assertTrue(full.values.getBoolean(GroupSettings.FORWARD_FIELD, false))
        assertEquals(groupId, full.values.getString(GroupSettings.GROUP_FIELD))
    }

    /** Real prefs whose commit still updates memory, like Android, but reports the scripted disk result. */
    private class CommitResultPrefs(
        private val real: SharedPreferences,
        private val results: ArrayDeque<Boolean>,
    ) : SharedPreferences by real {
        override fun edit(): SharedPreferences.Editor = ScriptedEditor(real.edit(), results)
    }

    private class ScriptedEditor(
        private val delegate: SharedPreferences.Editor,
        private val results: ArrayDeque<Boolean>,
    ) : SharedPreferences.Editor by delegate {
        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor =
            apply { delegate.putBoolean(key, value) }

        override fun commit(): Boolean {
            delegate.commit()
            return results.removeFirst()
        }
    }

    private class FailingGroupStorage : GroupBlobStore {
        private var value: ByteArray? = null
        var failWrites = false
        override fun read(): ByteArray? = value?.copyOf()
        override fun write(bytes: ByteArray) {
            if (failWrites) throw IOException("disk full")
            value = bytes.copyOf()
        }
    }

    private fun routingPrefs(file: String): SharedPreferences =
        RuntimeEnvironment.getApplication().getSharedPreferences(file, Context.MODE_PRIVATE)

    @Test
    fun `failed forwardOutboundCot commit fails closed instead of reporting unproven value`() {
        installCaller(hostPackage, hostUid)
        ShadowBinder.setCallingUid(hostUid)
        val groups = PrivateGroups.open(TestGroupStorage(), SecretKeySpec(ByteArray(32) { 2 }, "AES"))
        val real = routingPrefs("ditto-routing-commit-test")
        val setting = CotForwardingSetting.Prefs(CommitResultPrefs(real, ArrayDeque(listOf(false))), poisonKey = real)
        val binder = boundBinder(groups, setting)
        binder.initializePluginV2(init(), null, null)
        val result = binder.applySettingsWithResult(
            Bundle().apply { putBoolean(GroupSettings.FORWARD_FIELD, false) },
            SettingsApplyMode.PARTIAL_PATCH,
        )
        assertFalse(result.success)
        assertEquals(GroupSettings.FORWARD_FIELD, result.errors.single().fieldId)
        assertEquals("SETTINGS_STORAGE_UNAVAILABLE", result.errors.single().code)
        // Android already changed the in-memory value; the setting must not report it.
        assertFalse(real.getBoolean(GroupSettings.FORWARD_FIELD, true))
        assertThrows(IllegalStateException::class.java) { setting.enabled() }
        assertThrows(IllegalStateException::class.java) { binder.getSettingsValues() }
        val retry = binder.applySettingsWithResult(
            Bundle().apply { putBoolean(GroupSettings.FORWARD_FIELD, true) },
            SettingsApplyMode.PARTIAL_PATCH,
        )
        assertFalse(retry.success)
        assertEquals("GROUP_STORAGE_UNAVAILABLE", retry.errors.single().code)
        // A rebind creates a fresh binder and setting over Android's process-cached prefs; poison must survive.
        val app = RuntimeEnvironment.getApplication()
        val rebound = DittoPluginBinder(
            app,
            PluginLifecycleMachine().apply { dispatch(PluginLifecycleEvent.BIND_ATTACHED) },
            groupFactory = { groups },
            cotForwarding = { CotForwardingSetting.forApp(app, "ditto-routing-commit-test") },
        )
        rebound.initializePluginV2(init(), null, null)
        assertThrows(IllegalStateException::class.java) { rebound.getSettingsValues() }
        assertFalse(
            rebound.applySettingsWithResult(
                Bundle().apply { putBoolean(GroupSettings.FORWARD_FIELD, true) },
                SettingsApplyMode.PARTIAL_PATCH,
            ).success,
        )
        assertThrows(IllegalStateException::class.java) {
            CotForwardingSetting.forApp(app, "ditto-routing-commit-test").enabled()
        }
    }

    @Test
    fun `rollback that reports unsaved or throws is attached to the group failure`() {
        for (rollback in listOf<Boolean?>(false, null)) {
            val storage = FailingGroupStorage()
            val groups = PrivateGroups.open(storage, SecretKeySpec(ByteArray(32) { 2 }, "AES"))
            groups.importMembership("SpringLake", ByteArray(16) { 1 }, ByteArray(32) { 3 })
            val groupId = groups.options().last().id
            val forwarding = object : CotForwardingSetting {
                var value = true
                override fun enabled() = value
                override fun setEnabled(enabled: Boolean): Boolean {
                    if (enabled) return rollback ?: throw IllegalStateException("rollback threw")
                    value = enabled
                    return true
                }
            }
            storage.failWrites = true
            val error = assertThrows(IllegalStateException::class.java) {
                GroupSettings(groups, forwarding).apply(
                    Bundle().apply {
                        putString(GroupSettings.GROUP_FIELD, groupId)
                        putBoolean(GroupSettings.FORWARD_FIELD, false)
                    },
                    SettingsApplyMode.PARTIAL_PATCH,
                )
            }
            val expected = if (rollback == false) "Ditto routing rollback not saved" else "rollback threw"
            assertEquals(expected, error.suppressed.single().message)
        }
    }

    @Test
    fun `group write failure rolls forwardOutboundCot back or fails closed when rollback fails`() {
        installCaller(hostPackage, hostUid)
        ShadowBinder.setCallingUid(hostUid)
        for (rollbackSaved in listOf(true, false)) {
            val storage = FailingGroupStorage()
            val groups = PrivateGroups.open(storage, SecretKeySpec(ByteArray(32) { 2 }, "AES"))
            groups.importMembership("SpringLake", ByteArray(16) { 1 }, ByteArray(32) { 3 })
            val groupId = groups.options().last().id
            val real = routingPrefs("ditto-routing-rollback-$rollbackSaved")
            val setting = CotForwardingSetting.Prefs(
                CommitResultPrefs(real, ArrayDeque(listOf(true, rollbackSaved))),
                poisonKey = real,
            )
            val binder = boundBinder(groups, setting)
            binder.initializePluginV2(init(), null, null)
            storage.failWrites = true
            val result = binder.applySettingsWithResult(
                Bundle().apply {
                    putString(GroupSettings.GROUP_FIELD, groupId)
                    putBoolean(GroupSettings.FORWARD_FIELD, false)
                },
                SettingsApplyMode.PARTIAL_PATCH,
            )
            assertFalse(result.success)
            assertEquals("GROUP_STORAGE_UNAVAILABLE", result.errors.single().code)
            assertTrue(real.getBoolean(GroupSettings.FORWARD_FIELD, false))
            if (rollbackSaved) {
                assertTrue(setting.enabled())
            } else {
                assertThrows(IllegalStateException::class.java) { setting.enabled() }
            }
            assertThrows(IllegalStateException::class.java) { binder.getSettingsValues() }
        }
    }

    @Test
    fun `initialization rejects spoofed uid package signature and permission`() {
        installCaller(hostPackage, hostUid)
        installCaller("example.unsigned", otherUid, signed = false)
        ShadowBinder.setCallingUid(hostUid)
        val binder = boundBinder()
        assertThrows(SecurityException::class.java) { binder.initializePluginV2(init(otherUid), null, null) }
        assertThrows(SecurityException::class.java) {
            binder.initializePluginV2(init(name = "example.unsigned"), null, null)
        }
        ShadowBinder.setCallingUid(otherUid)
        assertThrows(SecurityException::class.java) {
            binder.initializePluginV2(init(otherUid, "example.unsigned"), null, null)
        }
        installCaller("example.denied", otherUid, granted = false)
        assertThrows(SecurityException::class.java) {
            binder.initializePluginV2(init(otherUid, "example.denied"), null, null)
        }
        assertEquals(PluginLifecycleState.BOUND, binder.getStatus().state)
    }

    @Test
    fun `relayed binder cannot control or read authenticated session`() {
        installCaller(hostPackage, hostUid)
        installCaller("example.other", otherUid)
        ShadowBinder.setCallingUid(hostUid)
        val binder = boundBinder()
        val callback = IWearTakHostCallback.Stub.asInterface(Binder())
        binder.registerHostCallback(callback)
        binder.initializePluginV2(init(), null, null)
        ShadowBinder.setCallingUid(otherUid)
        assertThrows(SecurityException::class.java) { binder.initializePluginV2(init(otherUid, "example.other"), null, null) }
        assertThrows(SecurityException::class.java) { binder.startPlugin() }
        assertThrows(SecurityException::class.java) { binder.stopPlugin() }
        assertThrows(SecurityException::class.java) { binder.shutdownPlugin() }
        assertThrows(SecurityException::class.java) { binder.registerHostCallback(null) }
        assertThrows(SecurityException::class.java) { binder.unregisterHostCallback(null) }
        assertThrows(SecurityException::class.java) { binder.onHostSettingsChanged(null) }
        assertThrows(SecurityException::class.java) { binder.applySettings(Bundle()) }
        assertThrows(SecurityException::class.java) { binder.applySettingsWithResult(Bundle(), 0) }
        assertThrows(SecurityException::class.java) { binder.invokeMainUiAction("x", Bundle()) }
        assertThrows(SecurityException::class.java) { binder.getStatus() }
        assertThrows(SecurityException::class.java) { binder.getPluginInfo() }
        assertThrows(SecurityException::class.java) { binder.getCapabilities() }
        assertThrows(SecurityException::class.java) { binder.getApiVersion() }
        assertThrows(SecurityException::class.java) { binder.getSettingsSchema() }
        assertThrows(SecurityException::class.java) { binder.getSettingsValues() }
        assertThrows(SecurityException::class.java) { binder.getMainUiSchema() }
        assertThrows(SecurityException::class.java) { binder.getMainUiState() }
        ShadowBinder.setCallingUid(hostUid)
        assertEquals(PluginLifecycleState.READY, binder.getStatus().state)
        binder.shutdownPlugin()
        assertEquals(PluginLifecycleState.SHUTDOWN, binder.getStatus().state)
    }

    @Test
    fun `host snapshots are fenced by lifecycle and permission changes`() {
        installCaller(hostPackage, hostUid)
        ShadowBinder.setCallingUid(hostUid)
        val registry = PluginBindingRegistry()
        val binder = binderWithExecutor(QueuedExecutor())
        try {
            assertTrue(binder.registerBinding(registry))
            assertNull(registry.hostSnapshot(hostUid))
            binder.initializePluginV2(init(), null, null)
            assertNull(registry.hostSnapshot(otherUid))
            val initialized = checkNotNull(registry.hostSnapshot(hostUid))
            assertFalse(initialized.runtimeRequested)
            assertTrue(registry.isCurrent(initialized))

            binder.startPlugin()
            assertFalse(registry.isCurrent(initialized))
            val started = checkNotNull(registry.hostSnapshot(hostUid))
            assertTrue(started.runtimeRequested)
            binder.stopPlugin()
            assertFalse(registry.isCurrent(started))
            val stopped = checkNotNull(registry.hostSnapshot(hostUid))
            assertFalse(stopped.runtimeRequested)
            installCaller(hostPackage, hostUid, granted = false)
            assertFalse(registry.isCurrent(stopped))
            assertNull(registry.hostSnapshot(hostUid))
            installCaller(hostPackage, hostUid)
            assertFalse(registry.isCurrent(stopped))
            binder.shutdownPlugin()
            assertFalse(registry.isCurrent(stopped))
            assertNull(registry.hostSnapshot(hostUid))
        } finally {
            binder.close()
        }
    }

    @Test
    fun `registry fences binding replacement until close finishes`() {
        val registry = PluginBindingRegistry()
        val first = binderWithExecutor(QueuedExecutor())
        val second = binderWithExecutor(QueuedExecutor())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closeStarted = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            assertNull(registry.withCurrentBinding { it })
            assertTrue(first.registerBinding(registry))
            assertFalse(second.registerBinding(registry))
            val observation = pool.submit<DittoPluginBinder?> {
                registry.withCurrentBinding {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    it
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val close = pool.submit {
                closeStarted.countDown()
                first.close()
            }
            assertTrue(closeStarted.await(5, TimeUnit.SECONDS))
            assertFalse(close.isDone)
            assertFalse(second.registerBinding(registry))
            release.countDown()
            assertSame(first, observation.get(5, TimeUnit.SECONDS))
            close.get(5, TimeUnit.SECONDS)
            assertNull(registry.withCurrentBinding { it })
            assertTrue(second.registerBinding(registry))
            assertSame(second, registry.withCurrentBinding { it })
            first.close()
            assertSame(second, registry.withCurrentBinding { it })
        } finally {
            release.countDown()
            pool.shutdownNow()
            first.close()
            second.close()
        }
    }

    @Test
    fun `competing service cannot replace a live binding`() {
        val firstService = Robolectric.buildService(DittoPluginService::class.java).create().get()
        val secondService = Robolectric.buildService(DittoPluginService::class.java).create().get()
        val intent = Intent(WearTakPluginContract.ACTION_PLUGIN_SERVICE)
        try {
            val first = firstService.onBind(intent)
            assertNotNull(first)
            assertNull(secondService.onBind(intent))
            firstService.onUnbind(intent)
            val second = secondService.onBind(intent)
            assertNotNull(second)
            assertNotSame(first, second)
        } finally {
            firstService.onDestroy()
            secondService.onDestroy()
        }
    }

    @Test
    fun `unbind and destruction invalidate old handles and new binding requires initialization`() {
        installCaller(hostPackage, hostUid)
        ShadowBinder.setCallingUid(hostUid)
        val service = Robolectric.buildService(DittoPluginService::class.java).create().get()
        val intent = Intent(WearTakPluginContract.ACTION_PLUGIN_SERVICE)
        val old = service.onBind(intent) as DittoPluginBinder
        assertSame(old, service.onBind(intent))
        old.initializePluginV2(init(), null, null)
        service.onUnbind(intent)
        assertThrows(SecurityException::class.java) { old.getPluginInfo() }
        assertThrows(SecurityException::class.java) { old.initializePluginV2(init(), null, null) }
        assertThrows(SecurityException::class.java) { old.shutdownPlugin() }
        val fresh = service.onBind(intent) as DittoPluginBinder
        assertNotSame(old, fresh)
        assertEquals(PluginLifecycleState.BOUND, fresh.getStatus().state)
        assertThrows(SecurityException::class.java) { fresh.startPlugin() }
        fresh.initializePluginV2(init(), null, null)
        service.onDestroy()
        assertThrows(SecurityException::class.java) { fresh.startPlugin() }
    }

    @Test
    fun `permission revocation invalidates existing session`() {
        installCaller(hostPackage, hostUid)
        ShadowBinder.setCallingUid(hostUid)
        val binder = boundBinder()
        binder.initializePluginV2(init(), null, null)
        installCaller(hostPackage, hostUid, granted = false)
        assertThrows(SecurityException::class.java) { binder.stopPlugin() }
    }

    @Test
    fun `only inert getters are available before initialization`() {
        installCaller(hostPackage, hostUid)
        installCaller("example.denied", otherUid, granted = false)
        val binder = boundBinder()
        ShadowBinder.setCallingUid(otherUid)
        assertEquals(BuildConfig.APPLICATION_ID, binder.getPluginInfo().pluginId)
        assertEquals(PluginLifecycleState.BOUND, binder.getStatus().state)
        assertTrue(binder.getSettingsValues().isEmpty)
        assertTrue(binder.getMainUiState().isEmpty)
        assertThrows(SecurityException::class.java) { binder.registerHostCallback(null) }
        assertThrows(SecurityException::class.java) { binder.shutdownPlugin() }
        ShadowBinder.setCallingUid(hostUid)
        binder.registerHostCallback(IWearTakHostCallback.Stub.asInterface(Binder()))
        binder.initializePluginV2(init(), null, null)
        assertEquals(PluginLifecycleState.READY, binder.getStatus().state)
    }

    @Test
    fun `pdl mode is exposed only to authenticated host and changes notify host callback`() {
        installCaller(hostPackage, hostUid)
        ShadowBinder.setCallingUid(hostUid)
        PdlModeStatus.update(null)
        val lifecycle = PluginLifecycleMachine()
        lifecycle.dispatch(PluginLifecycleEvent.BIND_ATTACHED)
        val modeExecutor = QueuedExecutor()
        val binder = DittoPluginBinder(
            RuntimeEnvironment.getApplication(),
            lifecycle,
            pdlModeReader = { IdentitySummary.Source.CUSTOM },
            modeExecutor = modeExecutor,
            meshPermissions = { MeshPermissionStatus.MISSING },
        )
        var notifications = 0
        val callbackBinder = object : Binder() {
            override fun onTransact(code: Int, data: android.os.Parcel, reply: android.os.Parcel?, flags: Int): Boolean {
                if (code in FIRST_CALL_TRANSACTION..LAST_CALL_TRANSACTION) notifications++
                return true
            }
        }
        try {
            binder.registerHostCallback(IWearTakHostCallback.Stub.asInterface(callbackBinder))
            assertFalse(binder.getStatus().extras.containsKey(PdlModeStatus.KEY))
            assertFalse(binder.getStatus().extras.containsKey(MeshPermissionStatus.KEY))
            assertFalse(binder.getStatus().extras.containsKey(DittoPluginBinder.RUNTIME_STATE_V1))
            binder.initializePluginV2(init(), null, null)
            assertFalse(binder.getStatus().extras.containsKey(PdlModeStatus.KEY))
            assertEquals(MeshPermissionStatus.MISSING, binder.getStatus().extras.getInt(MeshPermissionStatus.KEY))
            notifications = 0
            modeExecutor.runAll()
            assertEquals(1, notifications)
            val extras = binder.getStatus().extras
            assertEquals(IdentitySummary.Source.CUSTOM.wireValue, extras.getInt(PdlModeStatus.KEY))
            PdlModeStatus.update(IdentitySummary.Source.COMMUNITY)
            assertEquals(1, notifications)
            modeExecutor.runAll()
            assertEquals(2, notifications)
            assertEquals(IdentitySummary.Source.COMMUNITY.wireValue, binder.getStatus().extras.getInt(PdlModeStatus.KEY))
            PdlModeStatus.update(IdentitySummary.Source.COMMUNITY)
            modeExecutor.runAll()
            assertEquals(2, notifications)

            fun runtimeState() = binder.getStatus().extras.getInt(DittoPluginBinder.RUNTIME_STATE_V1)
            assertEquals(DittoPluginBinder.RUNTIME_STOPPED, runtimeState())
            binder.startPlugin()
            modeExecutor.runAll()
            val afterStart = notifications
            assertTrue(afterStart > 2)
            // Requested but unavailable runtime (and missing grants) stays requested, never STOPPED.
            assertEquals(DittoPluginBinder.RUNTIME_FAILED, runtimeState())
            binder.stopPlugin()
            modeExecutor.runAll()
            assertTrue(notifications > afterStart)
            assertEquals(DittoPluginBinder.RUNTIME_STOPPED, runtimeState())
        } finally {
            binder.close()
            PdlModeStatus.update(null)
        }
    }

    @Test
    fun `authenticated binder publishes production granted missing and declined mesh permissions`() {
        installCaller(hostPackage, hostUid)
        ShadowBinder.setCallingUid(hostUid)
        val app = RuntimeEnvironment.getApplication()
        val required = arrayOf(
            "android.permission.BLUETOOTH_ADVERTISE",
            "android.permission.BLUETOOTH_CONNECT",
            "android.permission.BLUETOOTH_SCAN",
        )
        app.getSharedPreferences("ditto_mesh_permission_prompt", Context.MODE_PRIVATE).edit().clear().commit()
        MeshPermissionStatus.resetForTest()
        shadowOf(app).denyPermissions(*required)
        val lifecycle = PluginLifecycleMachine()
        lifecycle.dispatch(PluginLifecycleEvent.BIND_ATTACHED)
        val binder = DittoPluginBinder(app, lifecycle, modeExecutor = QueuedExecutor())
        var notified = 0
        val listener: () -> Unit = { notified++ }
        MeshPermissionStatus.addListener(listener)
        fun published() = binder.getStatus().extras.let {
            if (it.containsKey(MeshPermissionStatus.KEY)) it.getInt(MeshPermissionStatus.KEY) else null
        }
        try {
            assertNull(published())
            binder.initializePluginV2(init(), null, null)
            assertEquals(MeshPermissionStatus.MISSING, published())
            val claim = MeshPermissionStatus.forApp(app).claimAutomaticPrompt()
            assertEquals(MeshPermissionStatus.AutomaticPrompt.Show(required.toList()), claim)
            assertEquals(MeshPermissionStatus.DECLINED, published())
            // Granted in Android Settings; host reads status directly with no plugin screen.
            val beforeExternalGrant = notified
            shadowOf(app).grantPermissions(*required)
            assertEquals(MeshPermissionStatus.GRANTED, published())
            assertEquals(beforeExternalGrant + 1, notified)
            assertEquals(MeshPermissionStatus.GRANTED, published())
            assertEquals(beforeExternalGrant + 1, notified)
        } finally {
            MeshPermissionStatus.removeListener(listener)
            binder.close()
            MeshPermissionStatus.resetForTest()
        }
    }

    @Test
    fun `stale pdl mode read cannot overwrite newer saved selection`() {
        installCaller(hostPackage, hostUid)
        ShadowBinder.setCallingUid(hostUid)
        PdlModeStatus.update(null)
        val lifecycle = PluginLifecycleMachine()
        lifecycle.dispatch(PluginLifecycleEvent.BIND_ATTACHED)
        val modeExecutor = QueuedExecutor()
        val binder = DittoPluginBinder(
            RuntimeEnvironment.getApplication(),
            lifecycle,
            pdlModeReader = { IdentitySummary.Source.CUSTOM },
            modeExecutor = modeExecutor,
        )
        try {
            binder.initializePluginV2(init(), null, null)
            PdlModeStatus.update(IdentitySummary.Source.COMMUNITY)
            modeExecutor.runAll()
            assertEquals(IdentitySummary.Source.COMMUNITY.wireValue, PdlModeStatus.current())
            assertEquals(IdentitySummary.Source.COMMUNITY.wireValue, binder.getStatus().extras.getInt(PdlModeStatus.KEY))
        } finally {
            binder.close()
            PdlModeStatus.update(null)
        }
    }

    @Test
    fun `same uid cannot replace claimed session package`() {
        installCaller(hostPackage, hostUid)
        installCaller("example.sibling", hostUid)
        shadowOf(RuntimeEnvironment.getApplication().packageManager)
            .setPackagesForUid(hostUid, hostPackage, "example.sibling")
        ShadowBinder.setCallingUid(hostUid)
        val binder = boundBinder()
        binder.initializePluginV2(init(), null, null)
        assertThrows(SecurityException::class.java) {
            binder.initializePluginV2(init(name = "example.sibling"), null, null)
        }
        assertEquals(PluginLifecycleState.READY, binder.getStatus().state)
    }

    @Test
    fun `permission definition must be signature protected and trusted`() {
        installCaller(hostPackage, hostUid)
        installCaller("example.unsigned", otherUid, signed = false)
        ShadowBinder.setCallingUid(hostUid)
        val app = RuntimeEnvironment.getApplication()
        val pm = shadowOf(app.packageManager)
        val original = app.packageManager.getPermissionInfo(WearTakPluginContract.PERMISSION_BIND_PLUGIN, 0)
        val binder = boundBinder()
        pm.addPermissionInfo(PermissionInfo(original).apply { protectionLevel = PermissionInfo.PROTECTION_NORMAL })
        assertThrows(SecurityException::class.java) { binder.initializePluginV2(init(), null, null) }
        pm.addPermissionInfo(PermissionInfo(original).apply { packageName = "example.unsigned" })
        assertThrows(SecurityException::class.java) { binder.initializePluginV2(init(), null, null) }
        pm.addPermissionInfo(original)
        binder.initializePluginV2(init(), null, null)
        assertEquals(PluginLifecycleState.READY, binder.getStatus().state)
    }
}
