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
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sonujangir.bridge.BridgeUiState
import com.sonujangir.bridge.ui.theme.BridgeColors
import com.sonujangir.bridge.ui.theme.MonoFont

@Composable
fun TunnelsScreen(
    state: BridgeUiState,
    actions: BridgeActions,
    onClearLogs: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("ACTIVE RELAY TOPOLOGY", fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, color = BridgeColors.PrimaryTerracotta)
                Text("Tunnels & Console", fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
            }
            Surface(shape = CircleShape, color = if (state.relayConnected) BridgeColors.RiskLowBg else BridgeColors.RiskHighBg) {
                Text(
                    if (state.relayConnected) "ONLINE" else "OFFLINE",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (state.relayConnected) BridgeColors.RiskLowFg else BridgeColors.RiskHighFg,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                )
            }
        }

        // Outbound Topology Card
        BridgeCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Surface(shape = CircleShape, color = BridgeColors.PrimaryFixed) {
                    Icon(Icons.Rounded.Hub, null, tint = BridgeColors.PrimaryTerracotta, modifier = Modifier.padding(10.dp).size(20.dp))
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(state.pairing.desktopName.ifEmpty { "Laptop Companion" }, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    Text(
                        "Outbound WSS TLS -> Cloud Relay -> 127.0.0.1:48484",
                        fontFamily = MonoFont,
                        fontSize = 11.sp,
                        color = BridgeColors.MutedWarm
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                TopologyStatChip("E2EE", if (state.pairing.e2ee) "XChaCha20" else "ECDSA", Modifier.weight(1f))
                TopologyStatChip("Relay RTT", state.relayRttMs?.let { "${it} ms" } ?: "--", Modifier.weight(1f))
                TopologyStatChip("Queues", "${state.approvalQueue.size} active", Modifier.weight(1f))
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = { actions.pingRelayHealth() }, shape = CircleShape, modifier = Modifier.weight(1f)) {
                    Text("Ping /healthz", fontSize = 12.sp)
                }
                Button(onClick = { actions.reconnectRelay() }, shape = CircleShape, modifier = Modifier.weight(1f)) {
                    Text("Reconnect WS", fontSize = 12.sp)
                }
            }
        }

        // Diagnostic Console Output
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("LIVE TELEMETRY LOG", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = BridgeColors.MutedWarm)
                TextButton(onClick = onClearLogs) {
                    Text("Flush", fontSize = 11.sp)
                }
            }
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = BridgeColors.TerminalBg,
                border = BorderStroke(1.dp, BridgeColors.TerminalBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    state.terminalLogs.takeLast(30).forEach { line ->
                        Text(
                            text = line,
                            fontFamily = MonoFont,
                            fontSize = 11.sp,
                            color = if (line.startsWith("> Approval") || line.startsWith("> SENTRY")) Color(0xFFFFB86C)
                            else if (line.startsWith("> PC Error")) Color(0xFFFF5555)
                            else BridgeColors.TerminalText,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TopologyStatChip(label: String, value: String, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = BridgeColors.ContainerLow,
        modifier = modifier
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Text(label.uppercase(), fontSize = 9.sp, fontWeight = FontWeight.Bold, color = BridgeColors.MutedWarm)
            Text(value, fontFamily = MonoFont, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
