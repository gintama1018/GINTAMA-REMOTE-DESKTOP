package com.sonujangir.bridge.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sonujangir.bridge.BridgeUiState
import com.sonujangir.bridge.ui.theme.BridgeColors
import com.sonujangir.bridge.ui.theme.MonoFont

@Composable
fun AppsScreen(
    state: BridgeUiState,
    actions: BridgeActions,
    onSearchChange: (String) -> Unit,
    onFilterChange: (String) -> Unit
) {
    val processDisabled = state.capabilities.processControl == false
    val query = state.appSearch.trim().lowercase()
    val filtered = state.apps.filter { app ->
        val matchesQuery = query.isEmpty() ||
            app.name.lowercase().contains(query) ||
            app.pid.toString().contains(query) ||
            (app.title ?: "").lowercase().contains(query)
        val nameLower = app.name.lowercase()
        val matchesCat = when (state.appFilter) {
            "agent" -> listOf("antigravity", "node", "python", "code").any { nameLower.contains(it) }
            "browser" -> listOf("chrome", "edge", "firefox", "brave").any { nameLower.contains(it) }
            "terminal" -> listOf("cmd", "powershell", "bash", "terminal", "wt").any { nameLower.contains(it) }
            else -> true
        }
        matchesQuery && matchesCat
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("REMOTE PROCESSES", fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, color = BridgeColors.PrimaryTerracotta)
                Text("Running Apps", fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
            }
            FilledTonalButton(
                onClick = {
                    actions.vibrate(15)
                    actions.fetchRunningApps()
                },
                shape = CircleShape
            ) {
                Icon(Icons.Rounded.Refresh, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(5.dp))
                Text("Reload", fontSize = 12.sp)
            }
        }

        if (processDisabled) {
            CapabilityDisabledBanner(
                title = "Process Control Disabled on Desktop Host",
                detail = "process_control is turned off on your PC. Right-click BridgeTray -> Capabilities Policy... on Windows to enable Running Apps live."
            )
        }

        OutlinedTextField(
            value = state.appSearch,
            onValueChange = onSearchChange,
            placeholder = { Text("Filter by app name or PID...", fontSize = 12.sp) },
            leadingIcon = { Icon(Icons.Rounded.Search, null, modifier = Modifier.size(18.dp)) },
            singleLine = true,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        )

        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val pills = listOf("all" to "All", "agent" to "Agents", "browser" to "Browsers", "terminal" to "Terminals")
            pills.forEach { (key, label) ->
                FilterChip(
                    selected = state.appFilter == key,
                    onClick = {
                        actions.vibrate(10)
                        onFilterChange(key)
                    },
                    label = { Text(label, fontSize = 12.sp) },
                    shape = CircleShape
                )
            }
        }

        if (filtered.isEmpty()) {
            BridgeCard(containerColor = BridgeColors.ContainerLow) {
                Text(
                    text = if (processDisabled) "Process listing is gated off on desktop."
                    else "Tap Reload above to scan active processes on laptop.",
                    fontSize = 12.sp,
                    color = BridgeColors.MutedWarm
                )
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                filtered.forEach { app ->
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = BridgeColors.CardWhite,
                        border = BorderStroke(1.dp, BridgeColors.OutlineWarm.copy(alpha = 0.6f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                modifier = Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Surface(shape = RoundedCornerShape(12.dp), color = BridgeColors.Container) {
                                    Icon(
                                        Icons.Rounded.Terminal,
                                        null,
                                        tint = BridgeColors.PrimaryTerracotta,
                                        modifier = Modifier.padding(8.dp).size(18.dp)
                                    )
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(app.name, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        "PID ${app.pid} · ${app.memoryMb} MB",
                                        fontFamily = MonoFont,
                                        fontSize = 11.sp,
                                        color = BridgeColors.MutedWarm
                                    )
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            Button(
                                onClick = {
                                    actions.vibrate(50)
                                    actions.closeApp(app.pid, true)
                                },
                                shape = CircleShape,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = BridgeColors.RiskHighBg,
                                    contentColor = BridgeColors.RiskHighFg
                                ),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text("Terminate", fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        }
    }
}
