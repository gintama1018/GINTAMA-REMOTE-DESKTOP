package com.sonujangir.bridge.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sonujangir.bridge.BridgeUiState
import com.sonujangir.bridge.ui.theme.BridgeColors
import com.sonujangir.bridge.ui.theme.MonoFont

@Composable
fun AuthorizeScreen(
    state: BridgeUiState,
    actions: BridgeActions,
    onToggleGrant: () -> Unit,
    onCycleQueue: () -> Unit
) {
    val active = state.activeApproval
    var drawerExpanded by remember { mutableStateOf(false) }
    var specsExpanded by remember { mutableStateOf(false) }
    var inspectVisible by remember { mutableStateOf(false) }
    var blockOnDeny by remember(active?.rid) { mutableStateOf(false) }

    val hostLabel = state.stats.hostname.ifEmpty {
        state.pairing.desktopName.ifEmpty { "Waiting for Workstation..." }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        val crashTrace = state.lastCrashTrace
        if (!crashTrace.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = BridgeColors.RiskHighBg,
                border = BorderStroke(1.dp, BridgeColors.RiskHighFg.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Rounded.Warning, null, tint = BridgeColors.RiskHighFg, modifier = Modifier.size(18.dp))
                        Text(
                            "Last Crash Trace Captured",
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            color = BridgeColors.RiskHighFg
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = BridgeColors.CardWhite,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = crashTrace,
                            fontFamily = MonoFont,
                            fontSize = 10.sp,
                            lineHeight = 14.sp,
                            color = BridgeColors.InkEspresso,
                            maxLines = 7,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        Button(
                            onClick = { actions.copyCrashTrace(crashTrace) },
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(containerColor = BridgeColors.RiskHighFg),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Copy Trace", fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = { actions.dismissCrashReport() },
                            shape = CircleShape,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Dismiss", fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        // Collapsible Workstation Security Capsule
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = BridgeColors.ContainerLow,
            border = BorderStroke(1.dp, BridgeColors.OutlineWarm.copy(alpha = 0.6f)),
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    actions.vibrate(10)
                    drawerExpanded = !drawerExpanded
                }
        ) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.Laptop, null, tint = BridgeColors.PrimaryTerracotta, modifier = Modifier.size(18.dp))
                        Text(hostLabel, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Icon(
                        if (drawerExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null,
                        tint = BridgeColors.MutedWarm
                    )
                }

                AnimatedVisibility(visible = drawerExpanded) {
                    Column(
                        modifier = Modifier.padding(top = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        HorizontalDivider(color = BridgeColors.OutlineWarm.copy(alpha = 0.5f))
                        MetaRow("Relay Host", state.pairing.relayHost.ifEmpty { "Not configured" })
                        MetaRow("Crypto Mode", if (state.pairing.e2ee) "X25519 + XChaCha20" else "Hardware ECDSA")
                        MetaRow("Fail-Safe", "Defers on 8s / 120s timeout", valueColor = BridgeColors.PrimaryTerracotta)
                    }
                }
            }
        }

        // Main Approval Card
        BridgeCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(shape = CircleShape, color = BridgeColors.Container) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(Icons.Rounded.Security, null, tint = BridgeColors.PrimaryTerracotta, modifier = Modifier.size(14.dp))
                        Text(active?.tool ?: "Standby", fontSize = 11.sp, fontWeight = FontWeight.Medium)
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (active != null) {
                        RiskBadgePill(active.risk.level)
                    }
                    if (state.approvalQueue.size > 1) {
                        val idx = state.approvalQueue.indexOfFirst { it.rid == active?.rid }.coerceAtLeast(0)
                        Surface(
                            shape = CircleShape,
                            color = BridgeColors.PrimaryFixed,
                            modifier = Modifier.clickable { onCycleQueue() }
                        ) {
                            Text(
                                "${idx + 1}/${state.approvalQueue.size} ↻",
                                color = BridgeColors.PrimaryTerracotta,
                                fontFamily = MonoFont,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }
                    val urgent = active != null && state.countdownSecs <= 15
                    Surface(
                        shape = CircleShape,
                        color = if (urgent) BridgeColors.RiskHighBg else BridgeColors.Container
                    ) {
                        Text(
                            text = if (active == null) "Idle" else "${state.countdownSecs}s",
                            fontFamily = MonoFont,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (urgent) BridgeColors.RiskHighFg else BridgeColors.InkEspresso,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            Text(
                text = if (active == null) "Standby Mode" else "Terminal Command",
                fontSize = 24.sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                text = if (active == null) "No pending workstation execution requests."
                else "Agent requested permission to run a command on your laptop.",
                fontSize = 12.sp,
                color = BridgeColors.MutedWarm,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 14.dp)
            )

            // Command Box with Safe Token Highlighting
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = BridgeColors.ContainerLow,
                border = BorderStroke(1.dp, BridgeColors.OutlineWarm),
                modifier = Modifier.fillMaxWidth()
            ) {
                val cmdText = active?.command ?: "Waiting for Antigravity request..."
                val annotated = remember(cmdText, active?.risk?.highlights) {
                    buildHighlightedCommand(cmdText, active?.risk?.highlights ?: emptyList())
                }
                Text(
                    text = annotated,
                    fontFamily = MonoFont,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    color = BridgeColors.InkEspresso,
                    modifier = Modifier.padding(14.dp)
                )
            }

            // Risk Signal Chips
            if (active != null && active.risk.reasons.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(top = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    active.risk.reasons.forEach { reason ->
                        Surface(
                            shape = CircleShape,
                            color = BridgeColors.Container,
                            border = BorderStroke(1.dp, BridgeColors.OutlineWarm)
                        ) {
                            Text(
                                text = reason,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = BridgeColors.InkEspresso,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
            }

            // Time-Boxed Scoped Trust Bar (strictly hidden on HIGH risk / outside workspace)
            if (active != null && active.risk.grantEligible && active.risk.level != "high" && !active.risk.outsideWorkspace) {
                Spacer(Modifier.height(10.dp))
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = BridgeColors.ContainerLow,
                    border = BorderStroke(1.dp, BridgeColors.OutlineWarm),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("TIME-BOXED SCOPED TRUST", fontSize = 9.sp, fontWeight = FontWeight.Bold, color = BridgeColors.PrimaryTerracotta)
                            Text(
                                text = if (state.grantMinutesSelected > 0) "Trust \"${active.risk.grantPrefix}\" (${state.grantMinutesSelected}m · workspace)"
                                else "Prefix: \"${active.risk.grantPrefix}\" (Once only)",
                                fontFamily = MonoFont,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        val grantOn = state.grantMinutesSelected > 0
                        FilterChip(
                            selected = grantOn,
                            onClick = {
                                actions.vibrate(15)
                                onToggleGrant()
                            },
                            label = { Text(if (grantOn) "10m ON" else "10m OFF", fontSize = 11.sp) }
                        )
                    }
                }
            }

            // Metadata Expand Toggle
            TextButton(
                onClick = {
                    actions.vibrate(10)
                    specsExpanded = !specsExpanded
                },
                modifier = Modifier.align(Alignment.CenterHorizontally)
            ) {
                Text(if (specsExpanded) "Hide request metadata" else "Reveal request metadata", fontSize = 12.sp)
                Icon(if (specsExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, modifier = Modifier.size(16.dp))
            }

            AnimatedVisibility(visible = specsExpanded && active != null) {
                if (active != null) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = BridgeColors.ContainerLow,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            MetaRow("Request ID", active.rid.take(18))
                            MetaRow("Working Dir", active.cwd.ifEmpty { active.workspace.ifEmpty { "-" } })
                            MetaRow("SHA-256", active.digest.take(24) + "...")
                        }
                    }
                }
            }
        }

        // Native Slide-to-Authorize Biometric Track
        SlideToAuthorizeBar(
            enabled = active != null,
            statusOverride = state.sliderStatusText,
            onAuthorized = {
                if (active != null) {
                    actions.vibrate(60)
                    actions.requestAllowWithBiometrics(active.rid, state.grantMinutesSelected)
                }
            }
        )

        // Secondary Actions Row
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OutlinedButton(
                onClick = { if (active != null) inspectVisible = true },
                enabled = active != null,
                shape = CircleShape,
                modifier = Modifier
                    .weight(1f)
                    .height(46.dp)
            ) {
                Icon(Icons.Rounded.Terminal, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Inspect Diff", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }

            Button(
                onClick = {
                    if (active != null) {
                        actions.vibrate(75)
                        val pat = if (blockOnDeny) active.risk.grantPrefix else ""
                        actions.sendDenyDecision(active.rid, pat)
                    }
                },
                enabled = active != null,
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = BridgeColors.RiskHighBg,
                    contentColor = BridgeColors.RiskHighFg
                ),
                modifier = Modifier
                    .weight(1f)
                    .height(46.dp)
            ) {
                Icon(Icons.Rounded.Close, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Decline", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        if (active != null && active.risk.grantPrefix.isNotEmpty()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.clickable { blockOnDeny = !blockOnDeny }
            ) {
                Checkbox(checked = blockOnDeny, onCheckedChange = { blockOnDeny = it })
                Text(
                    "Always auto-deny \"${active.risk.grantPrefix}\" on Decline",
                    fontSize = 11.sp,
                    color = BridgeColors.MutedWarm
                )
            }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(top = 4.dp)
        ) {
            Icon(Icons.Rounded.Lock, null, tint = BridgeColors.PrimaryTerracotta, modifier = Modifier.size(14.dp))
            Text(
                "Hardware ECDSA KeyStore · E2EE PreToolUse Checkpoint",
                fontSize = 11.sp,
                color = BridgeColors.MutedWarm
            )
        }
    }

    if (inspectVisible && active != null) {
        InspectPayloadDialog(approval = active, onDismiss = { inspectVisible = false })
    }
}

@Composable
private fun MetaRow(label: String, value: String, valueColor: Color = BridgeColors.InkEspresso) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, fontSize = 11.sp, color = BridgeColors.MutedWarm)
        Spacer(Modifier.width(12.dp))
        Text(
            text = value,
            fontFamily = MonoFont,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
