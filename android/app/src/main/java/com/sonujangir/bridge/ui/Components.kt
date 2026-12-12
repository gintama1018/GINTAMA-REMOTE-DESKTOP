package com.sonujangir.bridge.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.sonujangir.bridge.*
import com.sonujangir.bridge.ui.theme.BridgeColors
import com.sonujangir.bridge.ui.theme.MonoFont
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

interface BridgeActions {
    fun requestAllowWithBiometrics(rid: String, grantMinutes: Int)
    fun sendDenyDecision(rid: String, denyPrefixPattern: String)
    fun reconnectRelay()
    fun refreshStats()
    fun lockLaptop()
    fun sleepDisplay()
    fun wakeDisplay()
    fun toggleMute()
    fun setVolume(percent: Int)
    fun captureScreenshot()
    fun toggleScreenStream(start: Boolean)
    fun saveImage(bmp: ImageBitmap?)
    fun toggleSentry(arm: Boolean)
    fun toggleCamStream(start: Boolean)
    fun requestCamPeek()
    fun dismissSentryAlert()
    fun fetchClipboard()
    fun sendClipboardToPc(text: String)
    fun copyToPhoneClipboard(text: String)
    fun pickAndSendFile()
    fun fetchPcFiles()
    fun downloadPcFile(name: String)
    fun fetchRunningApps()
    fun closeApp(pid: Int, force: Boolean)
    fun pingRelayHealth()
    fun scanQrCode()
    fun pairFromUri(uri: String)
    fun confirmSasMatch()
    fun abortSasPairing()
    fun revokePairing()
    fun saveRelaySettings(host: String, token: String, devId: String, peerId: String)
    fun setToastMirror(enabled: Boolean)
    fun setPowerMode(mode: String)
    fun requestBatteryExemption()
    fun openOemAutostart()
    fun syncPolicyAndAudit()
    fun addDenyRule(pattern: String)
    fun removeDenyRule(id: String)
    fun revokeGrant(id: String)
    fun searchLocalHistory(query: String)
    fun copyCrashTrace(trace: String)
    fun dismissCrashReport()
    fun vibrate(ms: Int)
}

@Composable
fun BridgeTopBar(
    relayConnected: Boolean,
    desktopConnected: Boolean,
    onPillClick: () -> Unit,
    onSettingsClick: () -> Unit,
    onTunnelsClick: () -> Unit
) {
    val dotColor by animateColorAsState(
        when {
            relayConnected && desktopConnected -> BridgeColors.RiskLowFg
            relayConnected -> BridgeColors.RiskMedFg
            else -> BridgeColors.RiskHighFg
        },
        label = "statusDot"
    )
    val label = when {
        relayConnected && desktopConnected -> "Bridge · Online"
        relayConnected -> "Relay On · PC Offline"
        else -> "Bridge · Offline"
    }

    Surface(
        color = BridgeColors.SurfaceWarm,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 18.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Surface(
                    shape = CircleShape,
                    color = BridgeColors.ContainerLow,
                    border = BorderStroke(1.dp, BridgeColors.OutlineWarm.copy(alpha = 0.6f)),
                    modifier = Modifier.clickable { onPillClick() }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(dotColor)
                        )
                        Text(
                            text = label.uppercase(),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.6.sp,
                            color = BridgeColors.InkEspresso
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    IconButton(
                        onClick = onTunnelsClick,
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(BridgeColors.Container)
                    ) {
                        Icon(
                            Icons.Rounded.Terminal,
                            contentDescription = "Console",
                            tint = BridgeColors.InkEspresso,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    IconButton(
                        onClick = onSettingsClick,
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(BridgeColors.PrimaryTerracotta)
                    ) {
                        Icon(
                            Icons.Rounded.Settings,
                            contentDescription = "Settings",
                            tint = Color.White,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
            HorizontalDivider(color = BridgeColors.OutlineWarm.copy(alpha = 0.5f), thickness = 1.dp)
        }
    }
}

@Composable
fun BridgeCard(
    modifier: Modifier = Modifier,
    containerColor: Color = BridgeColors.CardWhite,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = containerColor,
        border = BorderStroke(1.dp, BridgeColors.OutlineWarm.copy(alpha = 0.55f)),
        shadowElevation = 1.dp
    ) {
        Column(modifier = Modifier.padding(18.dp), content = content)
    }
}

@Composable
fun CapabilityDisabledPill(text: String = "Disabled on PC") {
    Surface(
        shape = CircleShape,
        color = BridgeColors.RiskMedBg,
        border = BorderStroke(1.dp, BridgeColors.RiskMedFg.copy(alpha = 0.35f))
    ) {
        Text(
            text = text,
            color = BridgeColors.RiskMedFg,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

@Composable
fun CapabilityDisabledBanner(title: String, detail: String) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = BridgeColors.RiskMedBg,
        border = BorderStroke(1.dp, BridgeColors.RiskMedFg.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(Icons.Rounded.Warning, contentDescription = null, tint = BridgeColors.RiskMedFg, modifier = Modifier.size(18.dp))
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = BridgeColors.RiskMedFg)
                Text(detail, fontSize = 11.sp, color = BridgeColors.InkEspresso, lineHeight = 16.sp)
            }
        }
    }
}

@Composable
fun RiskBadgePill(level: String) {
    val (bg, fg, label) = when (level.lowercase()) {
        "high" -> Triple(BridgeColors.RiskHighBg, BridgeColors.RiskHighFg, "HIGH RISK")
        "medium" -> Triple(BridgeColors.RiskMedBg, BridgeColors.RiskMedFg, "MEDIUM")
        else -> Triple(BridgeColors.RiskLowBg, BridgeColors.RiskLowFg, "LOW RISK")
    }
    Surface(
        shape = CircleShape,
        color = bg,
        border = BorderStroke(1.dp, fg.copy(alpha = 0.35f))
    ) {
        Text(
            text = label,
            color = fg,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
        )
    }
}

fun buildHighlightedCommand(command: String, highlights: List<String>): AnnotatedString {
    if (highlights.isEmpty()) return AnnotatedString(command)
    return buildAnnotatedString {
        append(command)
        val lower = command.lowercase()
        for (token in highlights) {
            if (token.isBlank()) continue
            val tLower = token.lowercase()
            var start = 0
            while (start < lower.length && start < command.length) {
                val idx = lower.indexOf(tLower, start)
                if (idx < 0 || idx >= command.length) break
                val safeEnd = (idx + tLower.length).coerceIn(idx, command.length)
                if (safeEnd > idx) {
                    addStyle(
                        SpanStyle(
                            background = BridgeColors.RiskHighBg,
                            color = BridgeColors.RiskHighFg,
                            fontWeight = FontWeight.Bold
                        ),
                        idx,
                        safeEnd
                    )
                }
                start = (idx + tLower.length).coerceAtLeast(idx + 1)
            }
        }
    }
}

@Composable
fun SlideToAuthorizeBar(
    enabled: Boolean,
    statusOverride: String?,
    onAuthorized: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val thumbOffsetPx = remember { Animatable(0f) }
    var trackWidthPx by remember { mutableFloatStateOf(0f) }
    val density = LocalDensity.current
    val thumbSizeDp = 46.dp
    val padPx = with(density) { 6.dp.toPx() }
    val thumbPx = with(density) { thumbSizeDp.toPx() }
    val maxSlide = (trackWidthPx - thumbPx - padPx * 2f).coerceAtLeast(1f)
    var triggered by remember(enabled, statusOverride) { mutableStateOf(false) }

    LaunchedEffect(enabled, statusOverride) {
        if (statusOverride == null) {
            triggered = false
            thumbOffsetPx.animateTo(0f, spring())
        }
    }

    val promptText = when {
        statusOverride != null -> statusOverride
        !enabled -> "No Active Request"
        else -> "Slide to Authorize"
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(58.dp)
            .clip(CircleShape)
            .background(BridgeColors.Container)
            .border(1.dp, BridgeColors.OutlineWarm.copy(alpha = 0.7f), CircleShape)
            .onSizeChanged { trackWidthPx = it.width.toFloat() },
        contentAlignment = Alignment.CenterStart
    ) {
        val fillFraction = if (trackWidthPx > 0f) ((thumbOffsetPx.value + thumbPx) / trackWidthPx).coerceIn(0f, 1f) else 0f
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .fillMaxWidth(fillFraction)
                .background(BridgeColors.PrimaryFixed)
        )

        Text(
            text = promptText.uppercase(),
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp,
            color = if (statusOverride != null) BridgeColors.PrimaryTerracotta else BridgeColors.MutedWarm,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 48.dp)
        )

        Box(
            modifier = Modifier
                .padding(start = 6.dp)
                .offset { IntOffset(thumbOffsetPx.value.roundToInt(), 0) }
                .size(thumbSizeDp)
                .clip(CircleShape)
                .background(if (enabled) BridgeColors.PrimaryTerracotta else BridgeColors.MutedWarm.copy(alpha = 0.55f))
                .pointerInput(enabled, maxSlide, triggered) {
                    if (!enabled || triggered) return@pointerInput
                    detectHorizontalDragGestures(
                        onHorizontalDrag = { _, dragAmount ->
                            scope.launch {
                                val next = (thumbOffsetPx.value + dragAmount).coerceIn(0f, maxSlide)
                                thumbOffsetPx.snapTo(next)
                            }
                        },
                        onDragEnd = {
                            scope.launch {
                                if (thumbOffsetPx.value >= maxSlide * 0.88f) {
                                    triggered = true
                                    thumbOffsetPx.animateTo(maxSlide, spring())
                                    onAuthorized()
                                } else {
                                    thumbOffsetPx.animateTo(0f, spring())
                                }
                            }
                        },
                        onDragCancel = {
                            scope.launch { thumbOffsetPx.animateTo(0f, spring()) }
                        }
                    )
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = when {
                    statusOverride != null -> Icons.Rounded.Fingerprint
                    !enabled -> Icons.Rounded.HourglassEmpty
                    else -> Icons.AutoMirrored.Rounded.ArrowForward
                },
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
fun InspectPayloadDialog(approval: ApprovalUi, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(26.dp),
            color = BridgeColors.CardWhite,
            border = BorderStroke(1.dp, BridgeColors.OutlineWarm)
        ) {
            Column(
                modifier = Modifier
                    .padding(20.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.VerifiedUser, null, tint = BridgeColors.PrimaryTerracotta)
                        Text("Payload Blast Radius", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                    }
                    RiskBadgePill(approval.risk.level)
                }

                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = BridgeColors.ContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    val details = buildString {
                        appendLine("tool: ${approval.tool}")
                        appendLine("command: ${approval.command}")
                        appendLine("cwd: ${approval.cwd.ifEmpty { "-" }}")
                        appendLine("workspace: ${approval.workspace.ifEmpty { "-" }}")
                        appendLine("outsideWorkspace: ${approval.risk.outsideWorkspace}")
                        appendLine("riskSignals: ${approval.risk.reasons.joinToString(", ").ifEmpty { "None" }}")
                        append("sha256_digest: ${approval.digest.ifEmpty { "-" }}")
                    }
                    Text(
                        text = details,
                        fontFamily = MonoFont,
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        color = BridgeColors.InkEspresso,
                        modifier = Modifier.padding(12.dp)
                    )
                }

                Button(
                    onClick = onDismiss,
                    shape = CircleShape,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Close")
                }
            }
        }
    }
}

@Composable
fun SasVerificationDialog(sas: SasModalUi, onConfirm: () -> Unit, onAbort: () -> Unit) {
    Dialog(onDismissRequest = onAbort) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = BridgeColors.CardWhite,
            border = BorderStroke(1.dp, BridgeColors.OutlineWarm)
        ) {
            Column(
                modifier = Modifier.padding(22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(BridgeColors.PrimaryFixed),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.VerifiedUser, null, tint = BridgeColors.PrimaryTerracotta)
                }
                Text("Verify Security Code", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                Text(
                    "Confirm this exact 6-digit SAS matches ${sas.desktopName.ifEmpty { sas.desktopId }}:",
                    fontSize = 12.sp,
                    color = BridgeColors.MutedWarm,
                    textAlign = TextAlign.Center
                )
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = BridgeColors.ContainerLow,
                    border = BorderStroke(1.dp, BridgeColors.OutlineWarm),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    val formatted = if (sas.sasCode.length == 6) "${sas.sasCode.take(3)} ${sas.sasCode.drop(3)}" else sas.sasCode
                    Text(
                        text = formatted,
                        fontFamily = MonoFont,
                        fontWeight = FontWeight.Bold,
                        fontSize = 28.sp,
                        letterSpacing = 4.sp,
                        color = BridgeColors.PrimaryTerracotta,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(vertical = 14.dp)
                    )
                }
                Text(
                    "Desktop Key FP: ${sas.desktopFp.take(18)}...",
                    fontFamily = MonoFont,
                    fontSize = 10.sp,
                    color = BridgeColors.MutedWarm
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = onAbort, shape = CircleShape, modifier = Modifier.weight(1f)) {
                        Text("Abort")
                    }
                    Button(onClick = onConfirm, shape = CircleShape, modifier = Modifier.weight(1f)) {
                        Text("Confirm Matches")
                    }
                }
            }
        }
    }
}

@Composable
fun SentryEmergencyDialog(alert: SentryAlertUi, onDismiss: () -> Unit, onOpenCam: () -> Unit) {
    val bmp = remember(alert.imageBytes) {
        if (alert.imageBytes != null && alert.imageBytes.isNotEmpty()) {
            android.graphics.BitmapFactory.decodeByteArray(alert.imageBytes, 0, alert.imageBytes.size)?.asImageBitmap()
        } else null
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            shape = RoundedCornerShape(28.dp),
            color = Color(0xFF1A0C0C),
            border = BorderStroke(2.dp, Color(0xFFEF4444))
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(Icons.Rounded.Warning, null, tint = Color(0xFFEF4444), modifier = Modifier.size(38.dp))
                Text("TRESPASSING DETECTED", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 19.sp)
                Text(
                    "Close-range motion triggered automatic Win32 workstation lock.",
                    color = Color.White.copy(alpha = 0.75f),
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center
                )
                if (bmp != null) {
                    Image(
                        bitmap = bmp,
                        contentDescription = "Intruder Frame",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 220.dp)
                            .clip(RoundedCornerShape(14.dp))
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = onDismiss, shape = CircleShape, modifier = Modifier.weight(1f)) {
                        Text("Acknowledge", color = Color.White)
                    }
                    Button(
                        onClick = onOpenCam,
                        shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626)),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Live Stealth Cam")
                    }
                }
            }
        }
    }
}

@Composable
fun FullscreenMediaDialog(
    title: String,
    bitmap: ImageBitmap?,
    fpsText: String?,
    onSave: () -> Unit,
    onRefresh: (() -> Unit)?,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = Color(0xFF14110F)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(16.dp),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(title, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        if (fpsText != null) {
                            Text(fpsText, color = Color(0xFF34D399), fontSize = 11.sp, fontFamily = MonoFont)
                        }
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close", tint = Color.White)
                    }
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(vertical = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap,
                            contentDescription = title,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(RoundedCornerShape(14.dp))
                        )
                    } else {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            CircularProgressIndicator(color = BridgeColors.PrimaryTerracotta)
                            Text("Waiting for encrypted stream frames...", color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(onClick = onSave, shape = CircleShape, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Rounded.Download, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Save Frame")
                    }
                    if (onRefresh != null) {
                        OutlinedButton(onClick = onRefresh, shape = CircleShape, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Rounded.Refresh, null, tint = Color.White, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Refresh", color = Color.White)
                        }
                    }
                }
            }
        }
    }
}
