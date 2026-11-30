package com.weartak.plugin.ditto

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Binder
import android.os.Bundle
import android.util.Log
import com.weartak.plugin.ditto.group.CotForwardingSetting
import com.weartak.plugin.ditto.group.GroupSettings
import com.weartak.plugin.ditto.group.PrivateGroups
import com.weartak.plugin.ditto.lifecycle.DittoCloseResult
import com.weartak.plugin.ditto.lifecycle.DittoRuntimeOwner
import com.weartak.plugin.ditto.lifecycle.DittoRuntimeReleaseResult
import com.weartak.plugin.ditto.lifecycle.StartSyncResult
import com.weartak.plugin.ditto.lifecycle.StopSyncResult
import com.weartak.plugin.sdk.WearTakPluginContract
import com.weartak.plugin.sdk.aidl.IWearTakHostCallback
import com.weartak.plugin.sdk.aidl.IWearTakPlugin
import com.weartak.plugin.sdk.aidl.IWearTakPluginControl
import com.weartak.plugin.sdk.lifecycle.PluginLifecycleEvent
import com.weartak.plugin.sdk.lifecycle.PluginLifecycleMachine
import com.weartak.plugin.sdk.lifecycle.PluginLifecycleTransition
import com.weartak.plugin.sdk.model.HostSettingsParcel
import com.weartak.plugin.sdk.model.PluginCapabilitiesParcel
import com.weartak.plugin.sdk.model.PluginInfoParcel
import com.weartak.plugin.sdk.model.PluginInitParcel
import com.weartak.plugin.sdk.model.PluginMainUiSchemaParcel
import com.weartak.plugin.sdk.model.PluginStatusParcel
import com.weartak.plugin.sdk.model.SettingsApplyResultParcel
import com.weartak.plugin.sdk.model.SettingsSchemaParcel
import com.weartak.plugin.sdk.v2.aidl.IWearTakPluginHostControlV2
import com.weartak.plugin.sdk.v3.aidl.IWearTakPluginHostControlV3
import com.weartak.plugin.sdk.validation.ContractValidationResult
import com.weartak.plugin.sdk.validation.PluginMetadataValidator
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

internal class DittoPluginBinder(
    private val context: Context,
    private val lifecycle: PluginLifecycleMachine,
    routeExecutor: ExecutorService = Executors.newSingleThreadExecutor(),
    private val communityControl: CommunityControlCandidate =
        CommunityControlCandidate(CommunityHostTrust(context.packageManager)::matches),
    private val runtimeOwner: DittoRuntimeOwner = DittoRuntimeOwner(),
    private val pliProfile: DittoPliProfile? = null,
    private val pluginOnly: PluginOnlyStartup = PluginOnlyStartup.production(context),
    private val identitySummary: IdentitySummary = IdentitySummary(),
    private val preactivation: PluginPreactivation? = null,
    groupFactory: () -> PrivateGroups = { PrivateGroups.forApp(context) },
    cotForwarding: () -> CotForwardingSetting = { CotForwardingSetting.forApp(context) },
    private val pdlModeReader: () -> IdentitySummary.Source? = { readPdlMode(context) },
    private val modeExecutor: ExecutorService = Executors.newSingleThreadExecutor(),
    private val meshPermissions: () -> Int? = { MeshPermissionStatus.forApp(context).observe() },
) : IWearTakPlugin.Stub() {
    private val lock = Any()
    private var closed = false
    private var bindingRegistry: PluginBindingRegistry? = null
    @Volatile private var host: Host? = null
    private var hostCallback: IWearTakHostCallback? = null
    private val routeStatus = DittoRouteStatus(routeExecutor)
    private val groupSettings by lazy { GroupSettings(groupFactory(), cotForwarding()) }
    private val modeListener: () -> Unit = { runOnModeExecutor(::notifyStatusChanged) }
    // Grant listeners may fire inside a host status read (binder lock held); defer off that thread.
    private val grantListener: () -> Unit = { runOnModeExecutor { pluginOnly.refreshPermissions() } }
    /** Host asked for the mesh runtime (startPlugin) and has not stopped/shut it down since. */
    private var runtimeRequested = false
    private var hostGeneration: Any? = null

    init {
        pluginOnly.setStateListener {
            routeStatus.update(it)
            if (host != null) modeListener()
        }
        PdlModeStatus.addListener(modeListener)
        MeshPermissionStatus.addListener(modeListener)
        MeshPermissionStatus.addGrantListener(grantListener)
    }

    private data class Host(val uid: Int, val packageName: String)

    override fun getPluginInfo() = bootstrapRead {
        PluginInfoParcel(
            pluginId = BuildConfig.APPLICATION_ID,
            displayName = context.getString(R.string.app_name),
            versionName = BuildConfig.VERSION_NAME,
            packageName = BuildConfig.APPLICATION_ID,
            description = context.getString(R.string.plugin_description),
        )
    }

    override fun getCapabilities() = bootstrapRead {
        PluginCapabilitiesParcel(externalSettingsActivity = true)
    }
    override fun getApiVersion() = bootstrapRead { WearTakPluginContract.CONTRACT_API_VERSION }
    override fun getStatus() = bootstrapRead { statusLocked() }

    private fun statusLocked(): PluginStatusParcel {
        val extras = if (host != null) pliProfile?.acknowledgment() else null
        val message = when (preactivation?.state() ?: PluginPreactivation.State.UNAVAILABLE) {
            PluginPreactivation.State.PENDING -> "Ditto preactivation pending"
            PluginPreactivation.State.UNCERTAIN -> "Ditto preactivation state uncertain"
            PluginPreactivation.State.UNAVAILABLE -> when (pluginOnly.state()) {
                PluginOnlyStartup.State.UNAVAILABLE -> UNAVAILABLE
                PluginOnlyStartup.State.STARTING -> "Ditto startup in progress"
                PluginOnlyStartup.State.STARTED -> "Ditto routes registered; peer delivery not confirmed"
                PluginOnlyStartup.State.UNCERTAIN -> "Ditto runtime state uncertain"
            }
        }
        val statusExtras = extras?.let { Bundle(it) } ?: Bundle()
        identitySummary.snapshot()?.let { statusExtras.putBundle(IDENTITY_SUMMARY_V1, it) }
        if (host != null) {
            PdlModeStatus.current()?.let { statusExtras.putInt(PdlModeStatus.KEY, it) }
            statusExtras.putInt(RUNTIME_STATE_V1, runtimeStateLocked())
            // Absent extra = unknown; host must not prompt or infer grants from it.
            try {
                meshPermissions()?.let { statusExtras.putInt(MeshPermissionStatus.KEY, it) }
            } catch (error: RuntimeException) {
                Log.w(TAG, "Mesh permission status unavailable: ${error.javaClass.simpleName}")
            }
        }
        return PluginStatusParcel(lifecycle.snapshot(), message, extras = statusExtras)
    }

    /**
     * Requested-vs-stopped comes from host lifecycle calls, not from sync success, so missing
     * Android grants or a failed start still read as requested (FAILED/UNCERTAIN, not STOPPED).
     */
    private fun runtimeStateLocked(): Int {
        val state = pluginOnly.state()
        if (state == PluginOnlyStartup.State.UNCERTAIN) return RUNTIME_UNCERTAIN
        if (!runtimeRequested) return RUNTIME_STOPPED
        return when (state) {
            PluginOnlyStartup.State.STARTING -> RUNTIME_STARTING
            PluginOnlyStartup.State.STARTED -> RUNTIME_RUNNING
            PluginOnlyStartup.State.UNAVAILABLE -> RUNTIME_FAILED
            PluginOnlyStartup.State.UNCERTAIN -> RUNTIME_UNCERTAIN
        }
    }

    override fun initializePlugin(init: PluginInitParcel?, control: IWearTakPluginControl?) {
        initialize(init, control, false)
    }

    override fun initializePluginV2(
        init: PluginInitParcel?,
        control: IWearTakPluginControl?,
        controlV2: IWearTakPluginHostControlV2?,
    ) {
        initialize(init, control, true)
    }

    override fun initializePluginV3(
        init: PluginInitParcel?,
        control: IWearTakPluginControl?,
        controlV2: IWearTakPluginHostControlV2?,
        controlV3: IWearTakPluginHostControlV3?,
    ) {
        initialize(init, control, true)
    }

    private fun initialize(init: PluginInitParcel?, control: IWearTakPluginControl?, acceptsProfile: Boolean) = synchronized(lock) {
        checkOpen()
        val uid = Binder.getCallingUid()
        if (init == null || init.pluginIdExpected != BuildConfig.APPLICATION_ID ||
            PluginMetadataValidator.validateInitAgainstPlugin(init, BuildConfig.APPLICATION_ID)
            is ContractValidationResult.Err || init.hostUid != uid ||
            !isTrustedPackage(uid, init.hostPackageName)
        ) {
            throw SecurityException("Plugin initialization rejected")
        }
        val proposed = Host(uid, init.hostPackageName)
        if (host != null && host != proposed) {
            throw SecurityException("Plugin host session mismatch")
        }
        val transition = lifecycle.dispatch(PluginLifecycleEvent.INITIALIZED)
        if (transition is PluginLifecycleTransition.Rejected) {
            Log.w(TAG, "Plugin initialization rejected: ${transition.reason}")
        } else {
            host = proposed
            hostGeneration = Any()
            routeStatus.initialize(init, pluginOnly.state())
            if (acceptsProfile) pliProfile?.initialize(init.hostExtras) else pliProfile?.clear()
            pluginOnly.initialize(uid, init.hostPackageName, init.hostExtras, control)
            refreshPdlMode()
        }
    }

    override fun startPlugin() = withHost {
        hostGeneration = Any()
        runtimeRequested = true
        modeListener()
        pluginOnly.start()
        if (pluginOnly.state() == PluginOnlyStartup.State.UNAVAILABLE) Log.w(TAG, UNAVAILABLE)
        Unit
    }

    override fun stopPlugin() = withHost {
        hostGeneration = Any()
        runtimeRequested = false
        modeListener()
        pliProfile?.clear()
        pluginOnly.stop()
        releaseRuntime()
        dispatch(PluginLifecycleEvent.HOST_STOPPED)
    }

    override fun shutdownPlugin() = withHost {
        hostGeneration = null
        runtimeRequested = false
        modeListener()
        pliProfile?.clear()
        pluginOnly.invalidate()
        releaseRuntime()
        dispatch(PluginLifecycleEvent.HOST_SHUTDOWN)
        routeStatus.shutdown()
    }

    override fun registerHostCallback(callback: IWearTakHostCallback?) = synchronized(lock) {
        checkOpen()
        if (host == null) {
            val uid = Binder.getCallingUid()
            val packages = context.packageManager.getPackagesForUid(uid).orEmpty()
            if (packages.none { isTrustedPackage(uid, it) }) {
                throw SecurityException("Plugin caller not authorized")
            }
        } else {
            requireHost()
        }
        if (callback != null) {
            hostCallback = callback
            dispatch(PluginLifecycleEvent.HOST_CALLBACK_REGISTERED)
        }
    }

    override fun unregisterHostCallback(callback: IWearTakHostCallback?) = withHost {
        if (callback != null && hostCallback?.asBinder() == callback.asBinder()) hostCallback = null
    }
    override fun getSettingsSchema() = bootstrapRead {
        if (host == null) SettingsSchemaParcel() else readGroupSettings { it.schema() }
    }
    override fun getSettingsValues() = bootstrapRead {
        if (host == null) Bundle() else readGroupSettings { it.values() }
    }
    override fun onHostSettingsChanged(hostSettings: HostSettingsParcel?) = withHost { Unit }

    override fun applySettings(values: Bundle?) = withHost {
        if (!applyGroupSettings(values, com.weartak.plugin.sdk.model.SettingsApplyMode.PARTIAL_PATCH).success) {
            Log.w(TAG, "Group settings could not be applied")
        }
        Unit
    }

    override fun applySettingsWithResult(values: Bundle?, applyMode: Int) = withHost {
        applyGroupSettings(values, applyMode)
    }

    override fun getMainUiSchema() = bootstrapRead { PluginMainUiSchemaParcel() }
    override fun getMainUiState() = bootstrapRead { Bundle() }

    override fun invokeMainUiAction(actionId: String?, args: Bundle?) = withHost {
        Log.w(TAG, "Main UI unavailable")
        Unit
    }

    internal fun registerBinding(registry: PluginBindingRegistry): Boolean = synchronized(lock) {
        check(!closed && bindingRegistry == null) { "Plugin binding unavailable" }
        if (!registry.register(this)) return@synchronized false
        bindingRegistry = registry
        true
    }

    internal fun <T> withRegisteredBinding(
        registry: PluginBindingRegistry,
        action: (DittoPluginBinder) -> T,
    ): T? = synchronized(lock) {
        if (closed || bindingRegistry !== registry || !registry.isCurrent(this)) return@synchronized null
        val result = action(this)
        if (closed || bindingRegistry !== registry || !registry.isCurrent(this)) null else result
    }

    /** Host-requested state is not proof of native shutdown or identity activation. */
    internal fun hostSnapshot(uid: Int): PluginBindingRegistry.HostSnapshot? = synchronized(lock) {
        val session = host ?: return@synchronized null
        val generation = hostGeneration ?: return@synchronized null
        if (closed || session.uid != uid) return@synchronized null
        if (!isTrustedPackage(uid, session.packageName)) {
            hostGeneration = null
            return@synchronized null
        }
        PluginBindingRegistry.HostSnapshot(this, generation, uid, runtimeRequested)
    }

    internal fun isCurrentHostSnapshot(snapshot: PluginBindingRegistry.HostSnapshot): Boolean = synchronized(lock) {
        val session = host ?: return@synchronized false
        if (closed || snapshot.binding !== this || snapshot.generation !== hostGeneration ||
            snapshot.uid != session.uid
        ) return@synchronized false
        if (!isTrustedPackage(session.uid, session.packageName)) {
            hostGeneration = null
            return@synchronized false
        }
        true
    }

    internal fun <T : Any> withStoppedPdlOwner(
        snapshot: PluginBindingRegistry.HostSnapshot,
        operation: () -> T,
    ): T? = synchronized(lock) {
        if (!isCurrentHostSnapshot(snapshot)) return@synchronized null
        // Preactivation owns a separate admission domain; absence is required for this path.
        if (runtimeRequested || preactivation != null) return@synchronized null
        if (!DittoOwnershipRegistry.get(context).runtime.isPermanentlyInert()) return@synchronized null
        runtimeOwner.withNeverAdmittedRuntime {
            pluginOnly.tryWithProvenStoppedRuntime(1) {
                operation()
            }
        }
    }

    /** Validity recheck only; the caller must already hold [withStoppedPdlOwner]'s reservation. */
    internal fun stoppedPdlOwnerIsCurrent(snapshot: PluginBindingRegistry.HostSnapshot): Boolean = synchronized(lock) {
        isCurrentHostSnapshot(snapshot) && !runtimeRequested && pluginOnly.stoppedHostIsLive()
    }

    internal fun close() = synchronized(lock) {
        if (closed) return@synchronized
        closed = true
        hostGeneration = null
        host = null
        hostCallback = null
        PdlModeStatus.removeListener(modeListener)
        MeshPermissionStatus.removeListener(modeListener)
        MeshPermissionStatus.removeGrantListener(grantListener)
        modeExecutor.shutdown()
        identitySummary.close()
        pliProfile?.clear()
        pluginOnly.close()
        releaseRuntime()
        routeStatus.close()
        lifecycle.dispatch(PluginLifecycleEvent.RESET)
        bindingRegistry?.unregister(this)
        bindingRegistry = null
    }

    private fun releaseRuntime() {
        val result = runtimeOwner.releaseLocalResources()
        if (result is DittoRuntimeReleaseResult.CallsCompleted &&
            (result.stopSync is StopSyncResult.CallFailed ||
                result.close is DittoCloseResult.CallFailed)
        ) {
            Log.w(TAG, "Ditto runtime cleanup failed")
        }
    }

    private fun checkOpen() {
        if (closed) throw SecurityException("Plugin binding closed")
    }

    private fun requireHost() {
        checkOpen()
        val session = host ?: throw SecurityException("Plugin host not initialized")
        val uid = Binder.getCallingUid()
        if (uid != session.uid) {
            throw SecurityException("Plugin caller not authorized")
        }
        if (!isTrustedPackage(uid, session.packageName)) {
            hostGeneration = null
            throw SecurityException("Plugin caller not authorized")
        }
    }

    private fun isTrustedPackage(uid: Int, packageName: String): Boolean {
        val pm = context.packageManager
        if (packageName !in pm.getPackagesForUid(uid).orEmpty()) return false
        if (pm.checkPermission(WearTakPluginContract.PERMISSION_BIND_PLUGIN, packageName) !=
            PackageManager.PERMISSION_GRANTED
        ) return false
        if (pm.checkSignatures(packageName, context.packageName) != PackageManager.SIGNATURE_MATCH) return false
        val permission = try {
            pm.getPermissionInfo(WearTakPluginContract.PERMISSION_BIND_PLUGIN, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            return false
        }
        return permission.protection == PermissionInfo.PROTECTION_SIGNATURE &&
            pm.checkSignatures(permission.packageName, context.packageName) == PackageManager.SIGNATURE_MATCH
    }

    private inline fun <T> bootstrapRead(block: () -> T): T = synchronized(lock) {
        checkOpen()
        if (host != null) requireHost()
        block()
    }

    private inline fun <T> withHost(block: () -> T): T = synchronized(lock) {
        requireHost()
        block()
    }

    private fun applyGroupSettings(values: Bundle?, mode: Int): SettingsApplyResultParcel = try {
        groupSettings.apply(values, mode)
    } catch (_: GeneralSecurityException) {
        GroupSettings.failure(mode, "GROUP_STORAGE_UNAVAILABLE", "Private group storage unavailable")
    } catch (_: IOException) {
        GroupSettings.failure(mode, "GROUP_STORAGE_UNAVAILABLE", "Private group storage unavailable")
    } catch (_: IllegalStateException) {
        GroupSettings.failure(mode, "GROUP_STORAGE_UNAVAILABLE", "Private group storage unavailable")
    } catch (_: SecurityException) {
        GroupSettings.failure(mode, "GROUP_STORAGE_UNAVAILABLE", "Private group storage unavailable")
    }

    private inline fun <T> readGroupSettings(block: (GroupSettings) -> T): T = try {
        block(groupSettings)
    } catch (_: GeneralSecurityException) {
        throw IllegalStateException("Private group storage unavailable")
    } catch (_: IOException) {
        throw IllegalStateException("Private group storage unavailable")
    } catch (_: IllegalStateException) {
        throw IllegalStateException("Private group storage unavailable")
    } catch (_: SecurityException) {
        throw IllegalStateException("Private group storage unavailable")
    }

    private fun refreshPdlMode() {
        val token = PdlModeStatus.readToken()
        runOnModeExecutor { PdlModeStatus.updateIfCurrent(token, pdlModeReader()) }
    }

    private fun runOnModeExecutor(task: () -> Unit) {
        try {
            modeExecutor.execute(task)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            Log.w(TAG, "PDL mode work unavailable")
        }
    }

    private fun notifyStatusChanged() {
        val (callback, status) = synchronized(lock) {
            if (closed || host == null) return
            (hostCallback ?: return) to statusLocked()
        }
        try {
            callback.onPluginStatusChanged(status)
        } catch (_: android.os.RemoteException) {
            Log.w(TAG, "Host status callback unavailable")
        } catch (_: RuntimeException) {
            Log.w(TAG, "Host status callback failed")
        }
    }

    private fun dispatch(event: PluginLifecycleEvent) {
        val transition = lifecycle.dispatch(event)
        if (transition is PluginLifecycleTransition.Rejected) {
            Log.w(TAG, "Lifecycle event $event rejected: ${transition.reason}")
        }
    }

    companion object {
        internal const val IDENTITY_SUMMARY_V1 = "com.weartak.plugin.ditto.identitySummary.v1"
        internal const val RUNTIME_STATE_V1 = "com.weartak.plugin.ditto.runtimeState.v1"
        internal const val RUNTIME_STOPPED = 1
        internal const val RUNTIME_STARTING = 2
        internal const val RUNTIME_RUNNING = 3
        internal const val RUNTIME_FAILED = 4
        internal const val RUNTIME_UNCERTAIN = 5
        private const val TAG = "DittoPlugin"
        internal const val UNAVAILABLE = "Ditto runtime inactive; check identity settings and host lifecycle"

        private fun readPdlMode(context: Context): IdentitySummary.Source? = try {
            PdlOwnedSettings.forApp(context).snapshot().identitySummarySource()
        } catch (error: Exception) {
            Log.w(TAG, "PDL mode unavailable: ${error.javaClass.simpleName}")
            null
        }
    }
}
