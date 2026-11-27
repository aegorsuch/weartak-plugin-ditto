/*
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * Adapted from WearTAK core WearTAKSettingsActivity.kt and DittoDiagnosticsUi.kt,
 * revision af16f9212ae96fe853eee9811a4ec97c4b1541d0.
 */
package com.weartak.plugin.ditto

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.SelectableChip
import androidx.wear.compose.material.Text
import java.util.concurrent.Executors

class DittoIdentityActivity : ComponentActivity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val settings by lazy { settingsFactory?.invoke() ?: PdlOwnedSettings.forApp(applicationContext) }
    private val meshStatus by lazy { MeshPermissionStatus.forApp(applicationContext) }
    private var view by mutableStateOf<PdlSettingsView?>(null)
    private var busy by mutableStateOf(true)
    private var editingCustom by mutableStateOf(false)
    private var meshMissing by mutableStateOf(false)
    private var meshBlocked = false
    private var permissionRequestInFlight = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                if (editingCustom) {
                    CustomPdlEntryPage(
                        hasSaved = view?.hasCustom == true,
                        enabled = !busy && view != null,
                        onCancel = { editingCustom = false },
                        onConfirm = ::confirmCustom,
                    )
                } else {
                    DittoIdentityPage(
                        view = view,
                        enabled = !busy && view != null,
                        onCommunity = { applySettings(null) { selectCommunity() } },
                        onCustom = { editingCustom = true },
                        onGroups = { startActivity(Intent(this, GroupActivity::class.java)) },
                        meshMissing = meshMissing,
                        onMeshPermissions = ::requestMeshByUser,
                        onBack = ::finish,
                    )
                }
            }
        }
        applySettings(null, read = true) { snapshot() }
    }

    override fun onResume() {
        super.onResume()
        if (permissionRequestInFlight) return
        // Shared persistent one-shot: the first open (or host launch) prompts; later opens only
        // surface the recoverable "allow" chip. Recomputed from Android's actual grants.
        worker.execute {
            val automatic = meshStatus.claimAutomaticPrompt()
            val missing = (automatic as? MeshPermissionStatus.AutomaticPrompt.Show)?.permissions
                ?: meshStatus.missingForUserRequest()
            runOnUiThread {
                if (isFinishing || isDestroyed || permissionRequestInFlight) {
                    // Claimed but never shown: re-arm so the one-shot is not silently lost.
                    if (automatic is MeshPermissionStatus.AutomaticPrompt.Show) releaseAutomaticPrompt()
                    return@runOnUiThread
                }
                // Unknown grant state stays recoverable instead of looking like "nothing missing".
                meshMissing = missing?.isNotEmpty() ?: true
                if (automatic is MeshPermissionStatus.AutomaticPrompt.Show) requestMesh(automatic.permissions, automatic = true)
            }
        }
    }

    private fun releaseAutomaticPrompt() {
        Thread({ meshStatus.releaseAutomaticPrompt() }, "ditto-mesh-permission-release").start()
    }

    private fun confirmCustom(input: String) {
        val value = input.trim()
        if (value.isEmpty() && view?.hasCustom != true) {
            toast(R.string.invalid_pdl)
            return
        }
        applySettings(R.string.pdl_saved) { if (value.isEmpty()) selectCustom() else saveCustom(value) }
    }

    private fun publishMode(read: Boolean, token: Long, source: IdentitySummary.Source?) {
        if (read) PdlModeStatus.updateIfCurrent(token, source) else PdlModeStatus.update(source)
    }

    private fun applySettings(
        success: Int?,
        read: Boolean = false,
        operation: PdlOwnedSettings.() -> PdlSettingsView,
    ) {
        busy = true
        val token = PdlModeStatus.readToken()
        worker.execute {
            val result = try {
                Result.success(settings.operation())
            } catch (error: Exception) {
                if (error !is IllegalArgumentException) {
                    Log.w(TAG, "Identity settings failed: ${error.javaClass.simpleName}")
                }
                Result.failure(error)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                busy = false
                result.onSuccess {
                    view = it
                    publishMode(read, token, it.identitySummarySource())
                    if (success != null) {
                        editingCustom = false
                        toast(success)
                    }
                }.onFailure {
                    if (it is IllegalArgumentException) {
                        toast(R.string.invalid_pdl)
                    } else {
                        if (view == null) publishMode(read, token, null)
                        toast(R.string.identity_unavailable)
                    }
                }
            }
        }
    }

    private fun requestMeshByUser() {
        if (permissionRequestInFlight) return
        if (meshBlocked) {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            } catch (_: ActivityNotFoundException) {
                toast(R.string.mesh_permissions_settings_unavailable)
            }
            return
        }
        worker.execute {
            val missing = meshStatus.missingForUserRequest()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (missing == null) {
                    meshMissing = true
                    toast(R.string.mesh_permissions_unavailable)
                    return@runOnUiThread
                }
                meshMissing = missing.isNotEmpty()
                if (missing.isNotEmpty() && !permissionRequestInFlight) requestMesh(missing)
            }
        }
    }

    private fun requestMesh(missing: List<String>, automatic: Boolean = false) {
        permissionRequestInFlight = true
        try {
            requestPermissions(missing.toTypedArray(), REQUEST_MESH_PERMISSIONS)
        } catch (error: RuntimeException) {
            permissionRequestInFlight = false
            Log.w(TAG, "Mesh permission request unavailable: ${error.javaClass.simpleName}")
            if (automatic) releaseAutomaticPrompt()
            toast(R.string.mesh_permissions_unavailable)
        }
    }

    @Deprecated("Android permission result callback")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_MESH_PERMISSIONS) return
        permissionRequestInFlight = false
        val denied = permissions.filterIndexed { index, _ -> grantResults.getOrNull(index) != PackageManager.PERMISSION_GRANTED }
        // Android no longer shows its dialog once a permission is denied without rationale.
        meshBlocked = denied.isNotEmpty() && denied.none(::shouldShowRequestPermissionRationale)
        meshMissing = denied.isNotEmpty()
        worker.execute { meshStatus.changed() }
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }

    private fun toast(message: Int) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    internal companion object {
        private const val TAG = "DittoSettings"
        private const val REQUEST_MESH_PERMISSIONS = 102
        internal var settingsFactory: (() -> PdlOwnedSettings)? = null
    }
}

@Composable
private fun DittoIdentityPage(
    view: PdlSettingsView?,
    enabled: Boolean,
    onCommunity: () -> Unit,
    onCustom: () -> Unit,
    onGroups: () -> Unit,
    meshMissing: Boolean,
    onMeshPermissions: () -> Unit,
    onBack: () -> Unit,
) {
    var showHelp by remember { mutableStateOf(false) }
    val selected = view?.identitySummarySource()
    val listState = rememberScalingLazyListState()
    Scaffold(positionIndicator = { PositionIndicator(scalingLazyListState = listState) }) {
        Box(
            modifier = Modifier.fillMaxSize().background(MaterialTheme.colors.background).padding(horizontal = 7.dp),
            contentAlignment = Alignment.Center,
        ) {
            ScalingLazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().padding(bottom = 60.dp).align(Alignment.TopCenter),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                item {
                    Text(
                        stringResource(R.string.ditto_identity),
                        fontSize = 15.sp,
                        textAlign = TextAlign.Center,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 10.dp).padding(bottom = 8.dp),
                    )
                }
                item {
                    SelectableChip(
                        modifier = Modifier.fillMaxWidth().testTag("ditto-pdl-community"),
                        selected = selected == IdentitySummary.Source.COMMUNITY,
                        onClick = { onCommunity() },
                        enabled = enabled && view?.hasCommunity == true,
                        label = { Text(stringResource(R.string.community_pdl), maxLines = 3, overflow = TextOverflow.Ellipsis) },
                        secondaryLabel = {
                            Text(
                                stringResource(if (view?.hasCommunity == true) R.string.community_pdl else R.string.community_pdl_unavailable),
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        shape = RoundedCornerShape(20.dp, 20.dp, 0.dp, 0.dp),
                    )
                }
                item {
                    SelectableChip(
                        modifier = Modifier.fillMaxWidth().testTag("ditto-pdl-custom"),
                        selected = selected == IdentitySummary.Source.CUSTOM,
                        onClick = { onCustom() },
                        enabled = enabled,
                        label = { Text(stringResource(R.string.custom_pdl), maxLines = 3, overflow = TextOverflow.Ellipsis) },
                        secondaryLabel = {
                            Text(
                                stringResource(if (view?.hasCustom == true) R.string.custom_pdl_saved else R.string.no_custom_pdl_saved),
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        shape = RoundedCornerShape(0.dp, 0.dp, 20.dp, 20.dp),
                    )
                }
                if (meshMissing) {
                    item { Spacer(modifier = Modifier.height(8.dp)) }
                    item {
                        Chip(
                            modifier = Modifier.fillMaxWidth().testTag("ditto-mesh-permissions"),
                            onClick = onMeshPermissions,
                            label = { Text(stringResource(R.string.mesh_permissions_needed)) },
                            secondaryLabel = {
                                Text(stringResource(R.string.mesh_permissions_needed_summary), maxLines = 2, overflow = TextOverflow.Ellipsis)
                            },
                            colors = ChipDefaults.primaryChipColors(),
                        )
                    }
                }
                item { Spacer(modifier = Modifier.height(8.dp)) }
                item {
                    Chip(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { showHelp = true },
                        label = { Text(stringResource(R.string.pdl_help)) },
                        secondaryLabel = {
                            Text(stringResource(R.string.pdl_help_summary), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        },
                        icon = {
                            Icon(Icons.Filled.Info, stringResource(R.string.pdl_help),
                                modifier = Modifier.size(18.dp), tint = Color.LightGray)
                        },
                        colors = ChipDefaults.chipColors(
                            backgroundColor = Color.DarkGray,
                            contentColor = Color.White,
                            secondaryContentColor = Color.LightGray,
                        ),
                    )
                }
                item { DiagnosticValue(stringResource(R.string.ditto_peers)) }
                item { DiagnosticValue(stringResource(R.string.ditto_recovery_unavailable)) }
                item {
                    Chip(
                        modifier = Modifier.fillMaxWidth().testTag("ditto-groups"),
                        onClick = onGroups,
                        label = { Text(stringResource(R.string.group_title)) },
                        colors = ChipDefaults.secondaryChipColors(),
                    )
                }
            }
            Button(
                onClick = onBack,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp).size(width = 80.dp, height = 48.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color.Gray, contentColor = Color.Red),
            ) {
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, stringResource(R.string.back), modifier = Modifier.size(24.dp))
            }
        }
    }
    if (showHelp) PdlHelpDialog { showHelp = false }
}

@Composable
private fun CustomPdlEntryPage(
    hasSaved: Boolean,
    enabled: Boolean,
    onCancel: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var value by remember { mutableStateOf("") }
    Box(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colors.background)
            .padding(bottom = 16.dp).padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        OutlinedTextField(
            value = value,
            onValueChange = { value = it.take(com.weartak.plugin.sdk.community.v1.CommunityIdentityContract.MAX_IDENTITY_LENGTH) },
            label = { Text(stringResource(R.string.custom_pdl)) },
            placeholder = { if (hasSaved) Text(stringResource(R.string.custom_pdl_keep_saved)) },
            singleLine = true,
            enabled = enabled,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = Color.White,
                unfocusedTextColor = Color.White,
                focusedLabelColor = Color.White,
                unfocusedLabelColor = Color.LightGray,
                focusedBorderColor = Color.White,
                unfocusedBorderColor = Color.LightGray,
            ),
            modifier = Modifier.fillMaxWidth().testTag("ditto-custom-pdl-input"),
        )
        Row(modifier = Modifier.align(Alignment.BottomCenter)) {
            IconButton(
                onClick = onCancel,
                modifier = Modifier.testTag("form_cancel").size(50.dp).border(1.dp, Color.Black, CircleShape),
                colors = IconButtonDefaults.iconButtonColors(contentColor = Color.Red, containerColor = Color.DarkGray),
            ) { Icon(Icons.Filled.Close, stringResource(R.string.cancel)) }
            Spacer(modifier = Modifier.width(20.dp))
            IconButton(
                onClick = { onConfirm(value) },
                enabled = enabled,
                modifier = Modifier.testTag("form_confirm").size(50.dp).border(1.dp, Color.Black, CircleShape),
                colors = IconButtonDefaults.iconButtonColors(
                    contentColor = Color.Black,
                    containerColor = MaterialTheme.colors.primary,
                ),
            ) { Icon(Icons.Filled.Check, stringResource(R.string.confirm), tint = Color.Black) }
        }
    }
}

@Composable
private fun PdlHelpDialog(onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Card(
            modifier = Modifier.fillMaxSize().padding(8.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colors.background),
            shape = androidx.compose.material3.MaterialTheme.shapes.large,
        ) {
            Box(modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 8.dp)) {
                Icon(Icons.Filled.Info, null, modifier = Modifier.align(Alignment.TopCenter).size(22.dp), tint = Color.LightGray)
                Text(
                    stringResource(R.string.pdl_help_instructions),
                    modifier = Modifier.fillMaxSize().padding(top = 32.dp, bottom = 56.dp).verticalScroll(rememberScrollState()),
                    fontSize = 12.sp,
                    lineHeight = 15.sp,
                )
                Button(
                    onClick = onDismiss,
                    modifier = Modifier.align(Alignment.BottomCenter).width(112.dp).height(40.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color.Gray),
                ) { Text(stringResource(R.string.dismiss), maxLines = 1, softWrap = false) }
            }
        }
    }
}

@Composable
private fun DiagnosticValue(value: String) {
    Text(
        text = value,
        style = MaterialTheme.typography.body2,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
    )
}
