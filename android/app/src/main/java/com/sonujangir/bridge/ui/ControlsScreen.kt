package com.sonujangir.bridge.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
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
fun ControlsScreen(
    state: BridgeUiState,
    screenshotBitmap: ImageBitmap?,
    screenStreamBitmap: ImageBitmap?,
    camBitmap: ImageBitmap?,
    actions: BridgeActions
) {
    var clipDraft by remember { mutableStateOf("") }
    var filesDrawerOpen by remember { mutableStateOf(false) }
    var screenLightboxOpen by remember { mutableStateOf(false) }
    var camModalOpen by remember { mutableStateOf(false) }
    var volumeSlider by remember(state.stats.volumePct) { mutableFloatStateOf(state.stats.volumePct.toFloat()) }

    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    val activeScreenBmp = if (state.screenStreaming) (screenStreamBitmap ?: screenshotBitmap) else screenshotBitmap

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Workstation Host Banner
        BridgeCard(containerColor = BridgeColors.ContainerLow) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Surface(shape = CircleShape, color = BridgeColors.ContainerHigh) {
                        Icon(Icons.Rounded.Laptop, null, tint = BridgeColors.PrimaryTerracotta, modifier = Modifier.padding(9.dp).size(20.dp))
                    }
                    Column {
                        Text(state.stats.hostname.ifEmpty { "Target Workstation" }, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                        Text(
                            if (state.desktopConnected) "Online · E2EE Verified" else "Waiting for Desktop",
                            fontSize = 11.sp,
                            color = BridgeColors.MutedWarm
                        )
                    }
                }
                val batText = state.stats.batteryPct?.let { pct ->
                    "$pct%${if (state.stats.isCharging) " ⚡" else ""}"
                } ?: "Active"
                Surface(shape = CircleShape, color = BridgeColors.CardWhite, border = BorderStroke(1.dp, BridgeColors.OutlineWarm)) {
                    Text(batText, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp))
                }
            }
            Spacer(Modifier.height(10.dp))
            HorizontalDivider(color = BridgeColors.OutlineWarm.copy(alpha = 0.5f))
            Spacer(Modifier.height(8.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("RAM ${state.stats.usedMb}/${state.stats.totalMb} MB (${state.stats.usedPct}%)", fontFamily = MonoFont, fontSize = 11.sp, color = BridgeColors.MutedWarm)
                Text("${state.stats.cpuCores} Cores", fontFamily = MonoFont, fontSize = 11.sp, color = BridgeColors.PrimaryTerracotta)
            }
        }

        // Sentry Guard & Stealth Cam Tile
        BridgeCard(containerColor = BridgeColors.ContainerLow) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
                    Surface(shape = CircleShape, color = BridgeColors.PrimaryFixed) {
                        Icon(Icons.Rounded.Shield, null, tint = BridgeColors.PrimaryTerracotta, modifier = Modifier.padding(8.dp).size(18.dp))
                    }
                    Column {
                        Text("Sentry & Stealth Cam", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Text("Anti-Trespass Proximity Lock", fontSize = 11.sp, color = BridgeColors.MutedWarm)
                    }
                }
                if (state.capabilities.camera == false) {
                    CapabilityDisabledPill()
                } else {
                    Surface(
                        shape = CircleShape,
                        color = if (state.sentryArmed) BridgeColors.RiskLowBg else BridgeColors.ContainerHigh
                    ) {
                        Text(
                            if (state.sentryArmed) "ARMED" else "DISARMED",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (state.sentryArmed) BridgeColors.RiskLowFg else BridgeColors.MutedWarm,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = { actions.toggleSentry(!state.sentryArmed) },
                    shape = CircleShape,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.Security, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (state.sentryArmed) "Disarm" else "Arm Sentry", fontSize = 12.sp)
                }
                Button(
                    onClick = {
                        camModalOpen = true
                        actions.toggleCamStream(true)
                    },
                    shape = CircleShape,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.Videocam, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Stealth Cam", fontSize = 12.sp)
                }
            }
        }

        // Laptop Alerts & Notification Mirror Feed
        BridgeCard(containerColor = BridgeColors.ContainerLow) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Rounded.NotificationsActive, null, tint = BridgeColors.PrimaryTerracotta, modifier = Modifier.size(18.dp))
                    Text("Laptop Alerts & Mirror", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                }
                val badge = state.lockBadgeKind.ifEmpty { "MONITORING" }
                Surface(
                    shape = CircleShape,
                    color = when (badge) {
                        "UNLOCKED" -> BridgeColors.RiskLowBg
                        "LOCKED" -> BridgeColors.RiskMedBg
                        else -> BridgeColors.ContainerHigh
                    }
                ) {
                    Text(
                        badge,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = when (badge) {
                            "UNLOCKED" -> BridgeColors.RiskLowFg
                            "LOCKED" -> BridgeColors.RiskMedFg
                            else -> BridgeColors.MutedWarm
                        },
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            if (state.laptopEvents.isEmpty()) {
                Text(
                    "Real-time unlock, power, and Windows Action Center alerts appear here.",
                    fontSize = 11.sp,
                    color = BridgeColors.MutedWarm
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    state.laptopEvents.take(6).forEach { ev ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = BridgeColors.CardWhite,
                            border = BorderStroke(1.dp, BridgeColors.OutlineWarm.copy(alpha = 0.45f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(ev.title, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (ev.body.isNotEmpty()) {
                                        Text(ev.body, fontSize = 10.sp, color = BridgeColors.MutedWarm, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                Text(timeFmt.format(Date(ev.tsMs)), fontFamily = MonoFont, fontSize = 9.sp, color = BridgeColors.MutedWarm)
                            }
                        }
                    }
                }
            }
        }

        // Immediate Hardware Actions
        BridgeCard(containerColor = BridgeColors.ContainerLow) {
            Text("Immediate Actions", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            Spacer(Modifier.height(10.dp))
            Button(
                onClick = { actions.lockLaptop() },
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().height(48.dp)
            ) {
                Icon(Icons.Rounded.Lock, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Lock Workstation PC (Win32)", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = { actions.sleepDisplay() }, shape = RoundedCornerShape(16.dp), modifier = Modifier.weight(1f)) {
                    Icon(Icons.Rounded.DarkMode, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("Sleep Screen", fontSize = 12.sp)
                }
                OutlinedButton(onClick = { actions.wakeDisplay() }, shape = RoundedCornerShape(16.dp), modifier = Modifier.weight(1f)) {
                    Icon(Icons.Rounded.WbSunny, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("Wake Screen", fontSize = 12.sp)
                }
            }
            Spacer(Modifier.height(10.dp))
            Surface(
                shape = CircleShape,
                color = BridgeColors.CardWhite,
                border = BorderStroke(1.dp, BridgeColors.OutlineWarm.copy(alpha = 0.6f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    IconButton(onClick = { actions.toggleMute() }, modifier = Modifier.size(32.dp)) {
                        Icon(
                            if (state.stats.isMuted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                            null,
                            tint = BridgeColors.PrimaryTerracotta
                        )
                    }
                    Slider(
                        value = volumeSlider,
                        onValueChange = { volumeSlider = it },
                        onValueChangeFinished = { actions.setVolume(volumeSlider.toInt()) },
                        valueRange = 0f..100f,
                        modifier = Modifier.weight(1f)
                    )
                    Text("${volumeSlider.toInt()}%", fontFamily = MonoFont, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }
        }

        // Live Desktop Display & E2EE Video Stream
        BridgeCard(containerColor = BridgeColors.ContainerLow) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Rounded.CameraAlt, null, tint = BridgeColors.PrimaryTerracotta, modifier = Modifier.size(18.dp))
                    Text("Live Desktop Display", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                }
                if (state.capabilities.screenshot == false && state.capabilities.streamScreen == false) {
                    CapabilityDisabledPill()
                } else if (state.screenStreaming) {
                    Surface(shape = CircleShape, color = Color(0xFFDC2626)) {
                        Text("LIVE · ${state.screenFps} FPS", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp))
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = BridgeColors.ContainerHigh,
                border = BorderStroke(1.dp, BridgeColors.OutlineWarm),
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 10f)
                    .clickable { if (activeScreenBmp != null || state.screenStreaming) screenLightboxOpen = true }
            ) {
                Box(contentAlignment = Alignment.Center) {
                    if (activeScreenBmp != null) {
                        Image(
                            bitmap = activeScreenBmp,
                            contentDescription = "Desktop View",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(Icons.Rounded.DesktopWindows, null, tint = BridgeColors.PrimaryTerracotta, modifier = Modifier.size(34.dp))
                            Text("Tap Capture or Live Stream", fontSize = 12.sp, color = BridgeColors.MutedWarm)
                        }
                    }
                    Surface(
                        shape = CircleShape,
                        color = Color.Black.copy(alpha = 0.6f),
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(8.dp)
                    ) {
                        Row(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(Icons.Rounded.Fullscreen, null, tint = Color.White, modifier = Modifier.size(14.dp))
                            Text("Expand", color = Color.White, fontSize = 10.sp)
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Button(onClick = { actions.captureScreenshot() }, shape = CircleShape, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Rounded.CameraAlt, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("Capture Frame", fontSize = 12.sp)
                }
                val streamOn = state.screenStreaming
                Button(
                    onClick = { actions.toggleScreenStream(!streamOn) },
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (streamOn) Color(0xFFDC2626) else BridgeColors.ContainerHigh,
                        contentColor = if (streamOn) Color.White else BridgeColors.InkEspresso
                    ),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.Videocam, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(if (streamOn) "Stop Stream" else "Live Stream", fontSize = 12.sp)
                }
            }
        }

        // Universal Clipboard Sync
        BridgeCard(containerColor = BridgeColors.ContainerLow) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Rounded.ContentPaste, null, tint = BridgeColors.PrimaryTerracotta, modifier = Modifier.size(18.dp))
                    Text("Universal Clipboard", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                }
                if (state.capabilities.clipboard == false) CapabilityDisabledPill()
            }
            Spacer(Modifier.height(10.dp))
            Surface(shape = RoundedCornerShape(12.dp), color = BridgeColors.CardWhite, modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = state.pcClipboardText.ifEmpty { "(No PC clipboard text fetched yet)" },
                    fontFamily = MonoFont,
                    fontSize = 11.sp,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(10.dp)
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = { actions.fetchClipboard() }, shape = CircleShape, modifier = Modifier.weight(1f)) {
                    Text("Fetch PC", fontSize = 11.sp)
                }
                Button(
                    onClick = { if (state.pcClipboardText.isNotEmpty()) actions.copyToPhoneClipboard(state.pcClipboardText) },
                    shape = CircleShape,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Copy to Phone", fontSize = 11.sp)
                }
            }
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = clipDraft,
                onValueChange = { clipDraft = it },
                placeholder = { Text("Send text or URL to PC clipboard...", fontSize = 12.sp) },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                singleLine = true
            )
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = {
                    if (clipDraft.isNotBlank()) {
                        actions.sendClipboardToPc(clipDraft.trim())
                        clipDraft = ""
                    }
                },
                shape = CircleShape,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Send to PC Clipboard", fontSize = 12.sp)
            }
        }

        // Lightning File Transfer
        BridgeCard(containerColor = BridgeColors.ContainerLow) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Rounded.CloudUpload, null, tint = BridgeColors.PrimaryTerracotta, modifier = Modifier.size(18.dp))
                    Text("File Transfer", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                }
                if (state.capabilities.files == false) CapabilityDisabledPill()
            }
            state.transferProgress?.let { (fname, pct) ->
                Spacer(Modifier.height(8.dp))
                Text("$fname ($pct%)", fontSize = 11.sp, fontFamily = MonoFont)
                LinearProgressIndicator(progress = { pct / 100f }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = {
                        filesDrawerOpen = true
                        actions.fetchPcFiles()
                    },
                    shape = CircleShape,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.Download, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("Browse PC", fontSize = 12.sp)
                }
                Button(onClick = { actions.pickAndSendFile() }, shape = CircleShape, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Rounded.CloudUpload, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("Send File", fontSize = 12.sp)
                }
            }

            if (filesDrawerOpen) {
                Spacer(Modifier.height(10.dp))
                if (state.pcFiles.isEmpty()) {
                    Text("No files fetched yet (requires files capability ON).", fontSize = 11.sp, color = BridgeColors.MutedWarm)
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        state.pcFiles.take(15).forEach { f ->
                            Surface(shape = RoundedCornerShape(12.dp), color = BridgeColors.CardWhite, modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(f.name, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text("${f.sizeMb} MB", fontSize = 10.sp, fontFamily = MonoFont, color = BridgeColors.MutedWarm)
                                    }
                                    TextButton(onClick = { actions.downloadPcFile(f.name) }) {
                                        Text("Pull", fontSize = 11.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (screenLightboxOpen) {
        FullscreenMediaDialog(
            title = "Workstation Desktop View",
            bitmap = activeScreenBmp,
            fpsText = if (state.screenStreaming) "LIVE · ${state.screenFps} FPS" else null,
            onSave = { actions.saveImage(activeScreenBmp) },
            onRefresh = { actions.captureScreenshot() },
            onDismiss = { screenLightboxOpen = false }
        )
    }

    if (camModalOpen) {
        FullscreenMediaDialog(
            title = "Stealth Cam · Live Video",
            bitmap = camBitmap,
            fpsText = if (state.camStreaming) "LIVE · ${state.camFps} FPS" else "SNAPSHOT",
            onSave = { actions.saveImage(camBitmap) },
            onRefresh = { actions.requestCamPeek() },
            onDismiss = {
                camModalOpen = false
                actions.toggleCamStream(false)
            }
        )
    }
}
