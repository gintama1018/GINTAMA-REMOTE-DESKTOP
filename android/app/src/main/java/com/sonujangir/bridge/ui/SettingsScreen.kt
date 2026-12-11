package com.sonujangir.bridge.ui

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sonujangir.bridge.BridgeUiState
import com.sonujangir.bridge.ui.theme.BridgeColors
import com.sonujangir.bridge.ui.theme.MonoFont
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SettingsScreen(
    state: BridgeUiState,
    actions: BridgeActions
) {
    var manualUri by remember { mutableStateOf("") }
    var hostInput by remember(state.pairing.relayHost) { mutableStateOf(state.pairing.relayHost) }
    var tokenInput by remember(state.pairing.authToken) { mutableStateOf(state.pairing.authToken) }
    var devIdInput by remember(state.pairing.deviceId) { mutableStateOf(state.pairing.deviceId) }
    var peerIdInput by remember(state.pairing.desktopId) { mutableStateOf(state.pairing.desktopId) }
    var showToken by remember { mutableStateOf(false) }
    var newDenyPattern by remember { mutableStateOf("") }
    var auditSearch by remember { mutableStateOf("") }
    var showLocalHistory by remember { mutableStateOf(false) }

    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Column {
            Text("CRYPTOGRAPHIC TRUST", fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, color = BridgeColors.PrimaryTerracotta)
            Text("Workstation & Policy", fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
        }

        // QR Pairing & Key Fingerprints
        BridgeCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        if (state.pairing.paired) state.pairing.desktopName.ifEmpty { "Paired Workstation" }
                        else "No workstation paired",
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp
                    )
                    Text(
                        if (state.pairing.paired) state.pairing.desktopId else "Scan desktop QR to bind keys",
                        fontFamily = MonoFont,
                        fontSize = 11.sp,
                        color = BridgeColors.MutedWarm
                    )
                }
                Surface(
                    shape = CircleShape,
                    color = if (state.pairing.paired) BridgeColors.RiskLowBg else BridgeColors.ContainerHigh
                ) {
                    Text(
                        text = when {
                            state.pairing.paired && state.pairing.e2ee -> "PAIRED · E2EE"
                            state.pairing.paired -> "PAIRED"
                            else -> "UNPAIRED"
                        },
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (state.pairing.paired) BridgeColors.RiskLowFg else BridgeColors.MutedWarm,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
            Surface(shape = RoundedCornerShape(14.dp), color = BridgeColors.ContainerLow, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Phone Key FP:   ${state.pairing.authFp.ifEmpty { "-" }}", fontFamily = MonoFont, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("Desktop Key FP: ${state.pairing.desktopFp.ifEmpty { "-" }}", fontFamily = MonoFont, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Button(onClick = { actions.scanQrCode() }, shape = CircleShape, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Rounded.QrCodeScanner, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("Scan QR", fontSize = 12.sp)
                }
                Button(
                    onClick = { actions.revokePairing() },
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = BridgeColors.RiskHighBg, contentColor = BridgeColors.RiskHighFg),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.LinkOff, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("Revoke", fontSize = 12.sp)
                }
            }

            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = manualUri,
                    onValueChange = { manualUri = it },
                    placeholder = { Text("bridge://pair?v=1&...", fontSize = 11.sp) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f)
                )
                FilledTonalButton(
                    onClick = {
                        if (manualUri.isNotBlank()) {
                            actions.pairFromUri(manualUri.trim())
                            manualUri = ""
                        }
                    },
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text("Pair", fontSize = 12.sp)
                }
            }
        }

        // Phase 3 Policy, Scoped Grants & Verified Audit Trail
        BridgeCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("POLICY & AUDIT TRAIL", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = BridgeColors.PrimaryTerracotta)
                    Text("Grants, Rules & Log", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                }
                FilledTonalButton(onClick = { actions.syncPolicyAndAudit() }, shape = CircleShape) {
                    Text("Sync", fontSize = 11.sp)
                }
            }
            Spacer(Modifier.height(10.dp))

            Text("Active Time-Boxed Grants", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = BridgeColors.MutedWarm)
            Spacer(Modifier.height(6.dp))
            if (state.grants.isEmpty()) {
                Text("No active temporary grants.", fontSize = 11.sp, color = BridgeColors.MutedWarm)
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val now = System.currentTimeMillis()
                    state.grants.forEach { g ->
                        val remMins = ((g.expiresAt - now + 59_999L) / 60_000L).coerceAtLeast(1L)
                        Surface(shape = RoundedCornerShape(12.dp), color = BridgeColors.ContainerLow, modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(g.pattern, fontFamily = MonoFont, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                    Text("${remMins}m left · uses: ${g.usesCount}", fontSize = 10.sp, color = BridgeColors.MutedWarm)
                                }
                                TextButton(onClick = { actions.revokeGrant(g.id) }) {
                                    Text("Revoke", color = BridgeColors.RiskHighFg, fontSize = 11.sp)
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            HorizontalDivider(color = BridgeColors.OutlineWarm.copy(alpha = 0.5f))
            Spacer(Modifier.height(10.dp))

            Text("Auto-Deny Prefix Rules", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = BridgeColors.MutedWarm)
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = newDenyPattern,
                    onValueChange = { newDenyPattern = it },
                    placeholder = { Text("e.g. npm publish", fontSize = 11.sp) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = {
                        if (newDenyPattern.trim().length >= 2) {
                            actions.addDenyRule(newDenyPattern.trim())
                            newDenyPattern = ""
                        }
                    },
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = BridgeColors.RiskHighBg, contentColor = BridgeColors.RiskHighFg)
                ) {
                    Text("Block", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }
            if (state.denyRules.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    state.denyRules.forEach { r ->
                        Surface(shape = RoundedCornerShape(12.dp), color = BridgeColors.ContainerLow, modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("[${r.matchType}] ${r.pattern}", fontFamily = MonoFont, fontSize = 11.sp, modifier = Modifier.weight(1f))
                                IconButton(onClick = { actions.removeDenyRule(r.id) }, modifier = Modifier.size(28.dp)) {
                                    Icon(Icons.Rounded.Delete, null, tint = BridgeColors.RiskHighFg, modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            HorizontalDivider(color = BridgeColors.OutlineWarm.copy(alpha = 0.5f))
            Spacer(Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = !showLocalHistory, onClick = { showLocalHistory = false }, label = { Text("PC Audit", fontSize = 11.sp) })
                    FilterChip(
                        selected = showLocalHistory,
                        onClick = {
                            showLocalHistory = true
                            actions.searchLocalHistory(auditSearch)
                        },
                        label = { Text("Phone DB", fontSize = 11.sp) }
                    )
                }
                if (!showLocalHistory) {
                    Surface(
                        shape = CircleShape,
                        color = if (state.auditChainOk) BridgeColors.RiskLowBg else BridgeColors.RiskHighBg
                    ) {
                        Text(
                            if (state.auditChainOk) "Chain OK (${state.auditChainCount})" else "TAMPERED",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (state.auditChainOk) BridgeColors.RiskLowFg else BridgeColors.RiskHighFg,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }
            }

            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                value = auditSearch,
                onValueChange = {
                    auditSearch = it
                    if (showLocalHistory) actions.searchLocalHistory(it)
                },
                placeholder = { Text("Filter audit entries...", fontSize = 11.sp) },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))

            val filterNeedle = auditSearch.trim().lowercase()
            if (showLocalHistory) {
                if (state.localHistory.isEmpty()) {
                    Text("No on-device approval records yet.", fontSize = 11.sp, color = BridgeColors.MutedWarm)
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        state.localHistory.take(15).forEach { rec ->
                            Surface(shape = RoundedCornerShape(12.dp), color = BridgeColors.ContainerLow, modifier = Modifier.fillMaxWidth()) {
                                Column(modifier = Modifier.padding(10.dp)) {
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text("${rec.outcome.uppercase()} · ${rec.riskLevel.uppercase()}", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = BridgeColors.PrimaryTerracotta)
                                        Text(timeFmt.format(Date(rec.tsMs)), fontFamily = MonoFont, fontSize = 9.sp, color = BridgeColors.MutedWarm)
                                    }
                                    Text(rec.command, fontFamily = MonoFont, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            } else {
                val filteredAudit = state.remoteAuditEntries.filter { e ->
                    filterNeedle.isEmpty() ||
                        e.summary.lowercase().contains(filterNeedle) ||
                        e.outcome.lowercase().contains(filterNeedle) ||
                        e.risk.lowercase().contains(filterNeedle)
                }
                if (filteredAudit.isEmpty()) {
                    Text("Tap Sync above to pull verified SHA-256 audit log from PC.", fontSize = 11.sp, color = BridgeColors.MutedWarm)
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        filteredAudit.take(15).forEach { e ->
                            Surface(shape = RoundedCornerShape(12.dp), color = BridgeColors.ContainerLow, modifier = Modifier.fillMaxWidth()) {
                                Column(modifier = Modifier.padding(10.dp)) {
                                    Text("#${e.seq} · ${e.outcome.uppercase()}", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = BridgeColors.PrimaryTerracotta)
                                    Text(e.summary, fontFamily = MonoFont, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
        }

        // Relay Settings & Device Identity
        BridgeCard {
            Text("Relay & Identity", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = hostInput,
                onValueChange = { hostInput = it },
                label = { Text("Cloud Relay Host (WSS)") },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = tokenInput,
                onValueChange = { tokenInput = it },
                label = { Text("Relay Auth Token") },
                singleLine = true,
                visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(onClick = { showToken = !showToken }) {
                        Text(if (showToken) "Hide" else "Show", fontSize = 11.sp)
                    }
                },
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = devIdInput,
                    onValueChange = { devIdInput = it },
                    label = { Text("Phone ID") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = peerIdInput,
                    onValueChange = { peerIdInput = it },
                    label = { Text("Laptop ID") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f)
                )
            }
            Spacer(Modifier.height(10.dp))
            Button(
                onClick = { actions.saveRelaySettings(hostInput, tokenInput, devIdInput, peerIdInput) },
                shape = CircleShape,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Rounded.Sync, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Save & Reconnect", fontSize = 12.sp)
            }
        }

        // Notification Mirror & Power Profile
        BridgeCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Mirror Windows Notifications", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    Text("Forward Windows Action Center toasts to phone", fontSize = 11.sp, color = BridgeColors.MutedWarm)
                }
                Switch(checked = state.toastMirrorEnabled, onCheckedChange = { actions.setToastMirror(it) })
            }

            Spacer(Modifier.height(12.dp))
            HorizontalDivider(color = BridgeColors.OutlineWarm.copy(alpha = 0.5f))
            Spacer(Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Battery & Power Profile", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Surface(
                    shape = CircleShape,
                    color = if (state.pairing.batteryExempt) BridgeColors.RiskLowBg else BridgeColors.RiskHighBg
                ) {
                    Text(
                        if (state.pairing.batteryExempt) "Unrestricted" else "OS Restricted",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (state.pairing.batteryExempt) BridgeColors.RiskLowFg else BridgeColors.RiskHighFg,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                val modes = listOf("balanced" to "Balanced", "instant" to "Instant", "battery_saver" to "Manual")
                modes.forEach { (id, lbl) ->
                    FilterChip(
                        selected = state.pairing.powerMode == id,
                        onClick = { actions.setPowerMode(id) },
                        label = { Text(lbl, fontSize = 11.sp) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = { actions.requestBatteryExemption() }, shape = CircleShape, modifier = Modifier.weight(1f)) {
                    Text("Battery Exempt", fontSize = 11.sp)
                }
                OutlinedButton(onClick = { actions.openOemAutostart() }, shape = CircleShape, modifier = Modifier.weight(1f)) {
                    Text("OEM Autostart", fontSize = 11.sp)
                }
            }
        }
    }
}
