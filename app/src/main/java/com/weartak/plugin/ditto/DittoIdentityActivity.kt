/*
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * Adapted from WearTAK core WearTAKSettingsActivity.kt and DittoDiagnosticsUi.kt,
 * revision af16f9212ae96fe853eee9811a4ec97c4b1541d0.
 */
package com.weartak.plugin.ditto

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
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

class DittoIdentityActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent { DittoIdentityPage(onBack = ::finish) }
    }
}

@Composable
private fun DittoIdentityPage(onBack: () -> Unit) {
    var showHelp by remember { mutableStateOf(false) }
    MaterialTheme {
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
                            modifier = Modifier.fillMaxWidth(),
                            selected = false,
                            onClick = {},
                            enabled = false,
                            label = { Text(stringResource(R.string.community_pdl), maxLines = 3, overflow = TextOverflow.Ellipsis) },
                            secondaryLabel = { Text(stringResource(R.string.community_pdl), maxLines = 3, overflow = TextOverflow.Ellipsis) },
                            shape = RoundedCornerShape(20.dp, 20.dp, 0.dp, 0.dp),
                        )
                    }
                    item {
                        SelectableChip(
                            modifier = Modifier.fillMaxWidth(),
                            selected = false,
                            onClick = {},
                            enabled = false,
                            label = { Text(stringResource(R.string.custom_pdl), maxLines = 3, overflow = TextOverflow.Ellipsis) },
                            secondaryLabel = { Text(stringResource(R.string.ditto_status_unavailable)) },
                            shape = RoundedCornerShape(0.dp, 0.dp, 20.dp, 20.dp),
                        )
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
        if (showHelp) {
            Dialog(onDismissRequest = { showHelp = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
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
                            onClick = { showHelp = false },
                            modifier = Modifier.align(Alignment.BottomCenter).width(112.dp).height(40.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color.Gray),
                        ) { Text(stringResource(R.string.dismiss), maxLines = 1, softWrap = false) }
                    }
                }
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
