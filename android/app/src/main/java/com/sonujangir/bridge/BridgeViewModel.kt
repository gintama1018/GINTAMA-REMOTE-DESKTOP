package com.sonujangir.bridge

import android.app.Application
import android.content.Context
import android.graphics.BitmapFactory
import android.os.PowerManager
import android.util.Base64
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single source of truth for Bridge Remote Jetpack Compose screens.
 * Receives service callbacks, manages E2EE frame decoding, countdowns, and SQLite audit history.
 */
class BridgeViewModel(app: Application) : AndroidViewModel(app) {

    private val historyDb = BridgeHistoryDb(app)
    private val dbExecutor = Executors.newSingleThreadExecutor()
    private val dbDispatcher = dbExecutor.asCoroutineDispatcher()
    private val pingHttp = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).build()

    private val _uiState = MutableStateFlow(BridgeUiState())
    val uiState: StateFlow<BridgeUiState> = _uiState.asStateFlow()

    private val _screenshotBitmap = MutableStateFlow<ImageBitmap?>(null)
    val screenshotBitmap: StateFlow<ImageBitmap?> = _screenshotBitmap.asStateFlow()

    private val _screenStreamBitmap = MutableStateFlow<ImageBitmap?>(null)
    val screenStreamBitmap: StateFlow<ImageBitmap?> = _screenStreamBitmap.asStateFlow()

    private val _camBitmap = MutableStateFlow<ImageBitmap?>(null)
    val camBitmap: StateFlow<ImageBitmap?> = _camBitmap.asStateFlow()

    private val screenDecodeBusy = AtomicBoolean(false)
    private val camDecodeBusy = AtomicBoolean(false)

    init {
        refreshLocalHistory()
        viewModelScope.launch {
            while (true) {
                delay(500)
                tickActiveCountdown()
            }
        }
    }

    private fun tickActiveCountdown() {
        val st = _uiState.value
        val active = st.activeApproval
        if (active == null) {
            if (st.countdownSecs != 0) _uiState.update { it.copy(countdownSecs = 0) }
            return
        }
        val remMs = active.currentRemainingMs()
        val secs = ((remMs + 999L) / 1000L).toInt().coerceAtLeast(0)
        if (remMs <= 0L) {
            onApprovalExpired(active.rid)
        } else if (secs != st.countdownSecs) {
            _uiState.update { it.copy(countdownSecs = secs) }
        }
    }

    fun selectTab(tab: BottomTab) {
        _uiState.update { it.copy(activeTab = tab) }
    }

    fun clearSnackbar() {
        _uiState.update { it.copy(snackbarMessage = null) }
    }

    fun postNotice(msg: String) {
        _uiState.update { it.copy(snackbarMessage = msg) }
        appendLog("> $msg")
    }

    fun appendLog(line: String) {
        _uiState.update { st ->
            st.copy(terminalLogs = (st.terminalLogs + line).takeLast(120))
        }
    }

    fun clearLogs() {
        _uiState.update { it.copy(terminalLogs = listOf("// Console buffer cleared")) }
    }

    fun setAppFilter(filter: String) {
        _uiState.update { it.copy(appFilter = filter) }
    }

    fun setAppSearch(query: String) {
        _uiState.update { it.copy(appSearch = query) }
    }

    fun toggleGrantMinutes() {
        val active = _uiState.value.activeApproval ?: return
        if (!active.risk.grantEligible || active.risk.level == "high" || active.risk.outsideWorkspace) {
            _uiState.update { it.copy(grantMinutesSelected = 0) }
            return
        }
        _uiState.update { st ->
            st.copy(grantMinutesSelected = if (st.grantMinutesSelected > 0) 0 else 10)
        }
    }

    fun resetSliderStatus() {
        _uiState.update { it.copy(sliderStatusText = null) }
    }

    fun setSliderPendingText(text: String) {
        _uiState.update { it.copy(sliderStatusText = text) }
    }

    fun focusApproval(rid: String) {
        if (rid.isEmpty()) return
        _uiState.update { st ->
            st.copy(
                selectedApprovalRid = rid,
                grantMinutesSelected = 0,
                sliderStatusText = null,
                activeTab = BottomTab.AUTHORIZE
            )
        }
    }

    override fun onCleared() {
        dbDispatcher.close()
        dbExecutor.shutdown()
        super.onCleared()
    }

    fun loadLastCrash(context: Context) {
        viewModelScope.launch(dbDispatcher) {
            val trace = BridgeCrashRecorder.getLastCrash(context)
            _uiState.update { it.copy(lastCrashTrace = trace) }
        }
    }

    fun dismissLastCrash(context: Context) {
        viewModelScope.launch(dbDispatcher) {
            BridgeCrashRecorder.clearLastCrash(context)
            _uiState.update { it.copy(lastCrashTrace = null) }
        }
    }

    fun recordLocalDecision(rid: String, outcome: String) {
        if (rid.isEmpty()) return
        viewModelScope.launch(dbDispatcher) {
            historyDb.updateOutcomeByRid(rid, outcome)
            val rows = historyDb.queryRecent("", 50)
            _uiState.update { it.copy(localHistory = rows) }
        }
    }

    fun cycleApprovalQueue() {
        _uiState.update { st ->
            if (st.approvalQueue.size <= 1) return@update st
            val idx = st.approvalQueue.indexOfFirst { it.rid == st.activeApproval?.rid }.coerceAtLeast(0)
            val next = st.approvalQueue[(idx + 1) % st.approvalQueue.size]
            st.copy(selectedApprovalRid = next.rid, grantMinutesSelected = 0, sliderStatusText = null)
        }
    }

    fun refreshLocalHistory(filter: String = "") {
        viewModelScope.launch(dbDispatcher) {
            val rows = historyDb.queryRecent(filter, 50)
            _uiState.update { it.copy(localHistory = rows) }
        }
    }

    fun syncFromService(context: Context) {
        val svc = BridgeService.getInstance()
        val client = svc?.bridgeClient
        val prefs = context.getSharedPreferences("bridge_prefs", Context.MODE_PRIVATE)
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val batteryExempt = pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false

        var authFp = ""
        try {
            authFp = Phase1Crypto.keyFingerprintHex(Phase1Crypto.getAuthPublicKeyPem())
        } catch (_: Exception) {
        }
        var desktopFp = ""
        try {
            val dPub = client?.pairedDesktopPubPem ?: ""
            if (dPub.isNotEmpty() && dPub != "pinned") {
                desktopFp = Phase1Crypto.keyFingerprintHex(dPub)
            }
        } catch (_: Exception) {
        }

        val pendingItems = svc?.pendingApprovalsSnapshot?.map { it.toUi() } ?: emptyList()
        val recentEvs = parseRecentEvents(svc?.recentLaptopEventsJson ?: "[]")

        _uiState.update { st ->
            st.copy(
                relayConnected = client?.isConnected ?: false,
                desktopConnected = client?.isDesktopConnected ?: false,
                approvalQueue = pendingItems,
                selectedApprovalRid = st.selectedApprovalRid ?: pendingItems.lastOrNull()?.rid,
                laptopEvents = recentEvs,
                toastMirrorEnabled = svc?.isToastMirrorEnabled ?: prefs.getBoolean("mirror_pc_toasts", true),
                pairing = PairingUi(
                    paired = client?.isPaired ?: false,
                    e2ee = client?.isE2eeActive ?: false,
                    deviceId = client?.deviceId ?: prefs.getString("device_id", "") ?: "",
                    desktopId = client?.peerDesktopId ?: prefs.getString("paired_desktop_id", "") ?: "",
                    desktopName = client?.pairedDesktopName ?: "",
                    relayHost = client?.relayHost ?: prefs.getString("relay_host", "") ?: "",
                    authToken = prefs.getString("relay_auth_token", "") ?: "",
                    authFp = authFp,
                    desktopFp = desktopFp,
                    powerMode = client?.powerMode ?: "balanced",
                    batteryExempt = batteryExempt
                )
            )
        }
        client?.latestCapabilities?.let { onCapabilitiesUpdated(it) }
    }

    fun onConnectionStateChanged(relayConnected: Boolean, desktopConnected: Boolean) {
        _uiState.update { it.copy(relayConnected = relayConnected, desktopConnected = desktopConnected) }
    }

    fun onApprovalRequest(item: ApprovalItem) {
        val ui = item.toUi()
        _uiState.update { st ->
            val filtered = st.approvalQueue.filterNot { it.rid == ui.rid } + ui
            st.copy(
                approvalQueue = filtered,
                selectedApprovalRid = ui.rid,
                grantMinutesSelected = 0,
                sliderStatusText = null,
                activeTab = BottomTab.AUTHORIZE
            )
        }
        appendLog("> Approval [${ui.rid.take(12)}] (${ui.risk.level.uppercase()}): ${ui.command}")
        viewModelScope.launch(dbDispatcher) {
            historyDb.recordDecision(ui.rid, ui.tool, ui.command, ui.risk.level, "pending", ui.digest)
            val rows = historyDb.queryRecent("", 50)
            _uiState.update { it.copy(localHistory = rows) }
        }
    }

    fun onApprovalAck(rid: String, state: String) {
        val outcome = if (state == "accepted") "accepted" else "rejected_$state"
        _uiState.update { st ->
            val remaining = st.approvalQueue.filterNot { it.rid == rid }
            st.copy(
                approvalQueue = remaining,
                selectedApprovalRid = remaining.lastOrNull()?.rid,
                sliderStatusText = if (state == "accepted") "Confirmed by Desktop" else "Rejected ($state)",
                grantMinutesSelected = 0
            )
        }
        appendLog("> Decision ACK [${rid.take(12)}]: $state")
        viewModelScope.launch(dbDispatcher) {
            historyDb.updateOutcomeByRid(rid, outcome)
            val rows = historyDb.queryRecent("", 50)
            _uiState.update { it.copy(localHistory = rows) }
        }
        viewModelScope.launch {
            delay(900)
            _uiState.update { it.copy(sliderStatusText = null) }
        }
    }

    fun onApprovalExpired(rid: String) {
        _uiState.update { st ->
            val remaining = st.approvalQueue.filterNot { it.rid == rid }
            st.copy(
                approvalQueue = remaining,
                selectedApprovalRid = remaining.lastOrNull()?.rid,
                sliderStatusText = null,
                grantMinutesSelected = 0
            )
        }
        appendLog("> Request ${rid.take(12)} expired & reverted locally")
        viewModelScope.launch(dbDispatcher) {
            historyDb.updateOutcomeByRid(rid, "expired")
            val rows = historyDb.queryRecent("", 50)
            _uiState.update { it.copy(localHistory = rows) }
        }
    }

    fun onAppsListReceived(apps: List<AppItem>) {
        _uiState.update { it.copy(apps = apps) }
        appendLog("> Received ${apps.size} active workstation apps")
    }

    fun onSystemStatsData(s: JSONObject) {
        val mem = s.optJSONObject("memory")
        val bat = s.optJSONObject("battery")
        val aud = s.optJSONObject("audio")
        _uiState.update { st ->
            st.copy(
                stats = DesktopStatsUi(
                    hostname = s.optString("hostname", st.stats.hostname),
                    cpuCores = s.optInt("cpuCount", st.stats.cpuCores),
                    usedMb = mem?.optInt("usedMb", st.stats.usedMb) ?: st.stats.usedMb,
                    totalMb = mem?.optInt("totalMb", st.stats.totalMb) ?: st.stats.totalMb,
                    usedPct = mem?.optInt("usedPct", st.stats.usedPct) ?: st.stats.usedPct,
                    batteryPct = if (bat != null && !bat.isNull("percentage")) bat.optInt("percentage") else null,
                    isCharging = bat?.optBoolean("isCharging", false) ?: false,
                    volumePct = aud?.optInt("volumePct", st.stats.volumePct) ?: st.stats.volumePct,
                    isMuted = aud?.optBoolean("isMuted", st.stats.isMuted) ?: st.stats.isMuted
                )
            )
        }
        s.optJSONObject("capabilities")?.let { onCapabilitiesUpdated(it) }
    }

    fun onCapabilitiesUpdated(caps: JSONObject) {
        fun optBoolOrNull(k: String): Boolean? = if (caps.has(k)) caps.optBoolean(k) else null
        _uiState.update { st ->
            st.copy(
                capabilities = CapabilitiesUi(
                    approvals = caps.optBoolean("approvals", true),
                    lock = caps.optBoolean("lock", true),
                    systemStats = caps.optBoolean("system_stats", true),
                    notifications = caps.optBoolean("notifications", true),
                    screenshot = optBoolOrNull("screenshot"),
                    streamScreen = optBoolOrNull("stream_screen"),
                    camera = optBoolOrNull("camera"),
                    clipboard = optBoolOrNull("clipboard"),
                    clipboardAutosync = optBoolOrNull("clipboard_autosync"),
                    files = optBoolOrNull("files"),
                    processControl = optBoolOrNull("process_control"),
                    displayAudio = optBoolOrNull("display_audio"),
                    toastMirror = optBoolOrNull("toast_mirror")
                )
            )
        }
    }

    fun onScreenshotReceived(bytes: ByteArray) {
        viewModelScope.launch(Dispatchers.Default) {
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            if (bmp != null) _screenshotBitmap.value = bmp
        }
        appendLog("> Snapshot received (${bytes.size / 1024} KB)")
    }

    fun onCamPeekReceived(bytes: ByteArray) {
        viewModelScope.launch(Dispatchers.Default) {
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            if (bmp != null) _camBitmap.value = bmp
        }
    }

    fun onStreamFrame(streamType: Int, bytes: ByteArray) {
        val gate = if (streamType == LocalMjpegServer.STREAM_CAMERA) camDecodeBusy else screenDecodeBusy
        if (!gate.compareAndSet(false, true)) return
        viewModelScope.launch(Dispatchers.Default) {
            try {
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                if (bmp != null) {
                    if (streamType == LocalMjpegServer.STREAM_CAMERA) _camBitmap.value = bmp
                    else _screenStreamBitmap.value = bmp
                }
            } catch (_: Exception) {
            } finally {
                gate.set(false)
            }
        }
    }

    fun onStreamStats(stream: String, fps: Int) {
        _uiState.update { st ->
            if (stream == "camera") st.copy(camFps = fps) else st.copy(screenFps = fps)
        }
    }

    fun setStreamActive(stream: String, active: Boolean) {
        _uiState.update { st ->
            if (stream == "camera") st.copy(camStreaming = active, camFps = if (active) st.camFps else 0)
            else st.copy(screenStreaming = active, screenFps = if (active) st.screenFps else 0)
        }
    }

    fun onClipboardReceived(text: String) {
        _uiState.update { it.copy(pcClipboardText = text, pcClipboardAge = "Synced just now") }
        appendLog("> Clipboard synced (${text.length} chars)")
    }

    fun onPcFilesList(files: JSONArray) {
        val out = mutableListOf<DesktopFileUi>()
        for (i in 0 until files.length()) {
            val o = files.optJSONObject(i) ?: continue
            out.add(DesktopFileUi(o.optString("name", "file"), o.optString("sizeMb", "0")))
        }
        _uiState.update { it.copy(pcFiles = out) }
    }

    fun setTransferProgress(filename: String, pct: Int?) {
        _uiState.update { it.copy(transferProgress = if (pct == null) null else (filename to pct)) }
    }

    fun onLaptopEvent(ev: JSONObject) {
        val kind = ev.optString("kind", "")
        val item = LaptopEventUi(
            kind = kind,
            title = ev.optString("title", "Workstation Alert"),
            body = ev.optString("body", ""),
            tsMs = ev.optLong("ts", System.currentTimeMillis())
        )
        _uiState.update { st ->
            val nextBadge = when (kind) {
                "unlocked", "awake", "remote_connect" -> "UNLOCKED"
                "locked", "sleeping" -> "LOCKED"
                else -> st.lockBadgeKind
            }
            st.copy(
                lockBadgeKind = nextBadge,
                laptopEvents = (listOf(item) + st.laptopEvents).take(25)
            )
        }
    }

    fun onWindowsToast(toast: JSONObject) {
        val item = LaptopEventUi(
            kind = "windows_toast",
            title = "${toast.optString("app", "Windows")}: ${toast.optString("title", "")}",
            body = toast.optString("body", ""),
            tsMs = toast.optLong("ts", System.currentTimeMillis())
        )
        _uiState.update { st ->
            st.copy(laptopEvents = (listOf(item) + st.laptopEvents).take(25))
        }
    }

    fun onSentryStateChanged(armed: Boolean, msg: String) {
        _uiState.update { it.copy(sentryArmed = armed, snackbarMessage = msg) }
        appendLog("> Sentry: $msg")
    }

    fun onSentryAlert(alertData: JSONObject) {
        val b64 = alertData.optString("imageBase64", "")
        val bytes = if (b64.isNotEmpty()) Base64.decode(b64, Base64.DEFAULT) else null
        _uiState.update {
            it.copy(sentryAlertModal = SentryAlertUi(System.currentTimeMillis(), bytes))
        }
        appendLog("> SENTRY INTRUDER ALERT! Workstation locked.")
    }

    fun dismissSentryAlert() {
        _uiState.update { it.copy(sentryAlertModal = null) }
    }

    fun onActionError(err: String) {
        val capMatch = Regex("""Capability\s+"([a-z0-9_]+)"\s+disabled""", RegexOption.IGNORE_CASE).find(err)
        if (capMatch != null) {
            val key = capMatch.groupValues[1]
            _uiState.update { st ->
                val c = st.capabilities
                val patched = when (key) {
                    "process_control" -> c.copy(processControl = false)
                    "camera" -> c.copy(camera = false)
                    "clipboard" -> c.copy(clipboard = false)
                    "files" -> c.copy(files = false)
                    "screenshot" -> c.copy(screenshot = false)
                    "stream_screen" -> c.copy(streamScreen = false)
                    else -> c
                }
                st.copy(capabilities = patched, snackbarMessage = err)
            }
        } else {
            _uiState.update { it.copy(snackbarMessage = err) }
        }
        appendLog("> PC Error: $err")
    }

    fun onPairingSasReady(ticket: String, desktopId: String, desktopName: String, desktopPubPem: String, sasCode: String) {
        var fp = ""
        try {
            fp = Phase1Crypto.keyFingerprintHex(desktopPubPem)
        } catch (_: Exception) {
        }
        _uiState.update {
            it.copy(sasModal = SasModalUi(ticket, desktopId, desktopName, fp, sasCode))
        }
        appendLog("> SAS verification ready ($sasCode) for $desktopName")
    }

    fun clearSasModal() {
        _uiState.update { it.copy(sasModal = null) }
    }

    fun onPolicyData(body: JSONObject) {
        body.optJSONObject("capabilities")?.let { onCapabilitiesUpdated(it) }
        val pol = body.optJSONObject("policy") ?: return
        val gArr = pol.optJSONArray("grants")
        val dArr = pol.optJSONArray("denyRules")
        val grants = mutableListOf<GrantUi>()
        if (gArr != null) {
            for (i in 0 until gArr.length()) {
                val g = gArr.optJSONObject(i) ?: continue
                grants.add(
                    GrantUi(
                        id = g.optString("id"),
                        pattern = g.optString("pattern"),
                        scope = g.optString("scope", "prefix"),
                        minutes = g.optInt("minutes", 10),
                        expiresAt = g.optLong("expiresAt", 0L),
                        usesCount = g.optInt("usesCount", 0)
                    )
                )
            }
        }
        val denies = mutableListOf<DenyRuleUi>()
        if (dArr != null) {
            for (i in 0 until dArr.length()) {
                val r = dArr.optJSONObject(i) ?: continue
                denies.add(DenyRuleUi(r.optString("id"), r.optString("pattern"), r.optString("matchType", "prefix")))
            }
        }
        _uiState.update { it.copy(grants = grants, denyRules = denies) }
    }

    fun onAuditData(body: JSONObject) {
        val audit = body.optJSONObject("audit") ?: return
        val ver = audit.optJSONObject("verification")
        val ok = ver?.optBoolean("ok", true) ?: true
        val count = ver?.optInt("count", 0) ?: 0
        val arr = audit.optJSONArray("entries")
        val entries = mutableListOf<AuditEntryUi>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                entries.add(
                    AuditEntryUi(
                        seq = e.optInt("seq", 0),
                        ts = e.optString("ts", ""),
                        outcome = e.optString("outcome", ""),
                        risk = e.optString("risk", ""),
                        summary = e.optString("summary", "")
                    )
                )
            }
        }
        _uiState.update { it.copy(auditChainOk = ok, auditChainCount = count, remoteAuditEntries = entries) }
    }

    fun pingRelayHealth(host: String) {
        val trimmed = host.trim()
        if (trimmed.isEmpty()) {
            postNotice("Configure Relay Host in Settings first")
            return
        }
        val base = when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed.trimEnd('/')
            trimmed.contains("127.0.0.1") || trimmed.contains("localhost") -> "http://$trimmed"
            else -> "https://$trimmed"
        }
        viewModelScope.launch(Dispatchers.IO) {
            val t0 = System.nanoTime()
            try {
                val req = Request.Builder().url("$base/healthz").build()
                pingHttp.newCall(req).execute().use { resp ->
                    val rtt = ((System.nanoTime() - t0) / 1_000_000L).toInt()
                    _uiState.update { it.copy(relayRttMs = rtt) }
                    appendLog("> Relay RTT: ${rtt}ms (HTTP ${resp.code})")
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(relayRttMs = null) }
                appendLog("> Relay /healthz unreachable: ${e.message}")
            }
        }
    }

    private fun parseRecentEvents(rawJson: String): List<LaptopEventUi> {
        val out = mutableListOf<LaptopEventUi>()
        try {
            val arr = JSONArray(rawJson)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    LaptopEventUi(
                        kind = o.optString("kind", ""),
                        title = o.optString("title", "Event"),
                        body = o.optString("body", ""),
                        tsMs = o.optLong("ts", 0L)
                    )
                )
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun ApprovalItem.toUi(): ApprovalUi {
        val r = this.risk
        val riskUi = if (r != null) {
            RiskUi(
                level = r.level,
                score = r.score,
                reasons = r.reasons.toList(),
                highlights = r.highlights.toList(),
                outsideWorkspace = r.outsideWorkspace,
                grantEligible = r.grantEligible,
                grantPrefix = r.grantPrefix
            )
        } else {
            RiskUi()
        }
        return ApprovalUi(
            rid = this.rid ?: "",
            tool = this.tool ?: "run_command",
            command = this.command ?: "",
            argsJson = this.argsJson ?: "{}",
            cwd = this.cwd ?: "",
            workspace = this.workspace ?: "",
            digest = this.localDigest ?: "",
            initialRemainingMs = this.currentRemainingMs,
            expMs = this.expMs,
            risk = riskUi
        )
    }
}
