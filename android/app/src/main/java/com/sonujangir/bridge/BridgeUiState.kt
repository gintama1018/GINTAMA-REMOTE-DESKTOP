package com.sonujangir.bridge

import android.os.SystemClock

enum class BottomTab(val label: String) {
    AUTHORIZE("Authorize"),
    CONTROLS("Controls"),
    APPS("Apps"),
    TUNNELS("Tunnels"),
    SETTINGS("Settings")
}

data class RiskUi(
    val level: String = "low",
    val score: Int = 10,
    val reasons: List<String> = emptyList(),
    val highlights: List<String> = emptyList(),
    val outsideWorkspace: Boolean = false,
    val grantEligible: Boolean = false,
    val grantPrefix: String = ""
)

data class ApprovalUi(
    val rid: String,
    val tool: String,
    val command: String,
    val argsJson: String,
    val cwd: String,
    val workspace: String,
    val digest: String,
    val initialRemainingMs: Long,
    val receivedElapsedMs: Long = SystemClock.elapsedRealtime(),
    val expMs: Long,
    val risk: RiskUi = RiskUi()
) {
    fun currentRemainingMs(): Long {
        val elapsed = SystemClock.elapsedRealtime() - receivedElapsedMs
        return (initialRemainingMs - elapsed).coerceAtLeast(0L)
    }
}

data class CapabilitiesUi(
    val approvals: Boolean = true,
    val lock: Boolean = true,
    val systemStats: Boolean = true,
    val notifications: Boolean = true,
    val screenshot: Boolean? = null,
    val streamScreen: Boolean? = null,
    val camera: Boolean? = null,
    val clipboard: Boolean? = null,
    val clipboardAutosync: Boolean? = null,
    val files: Boolean? = null,
    val processControl: Boolean? = null,
    val displayAudio: Boolean? = null,
    val toastMirror: Boolean? = null
)

data class DesktopStatsUi(
    val hostname: String = "",
    val cpuCores: Int = 0,
    val usedMb: Int = 0,
    val totalMb: Int = 0,
    val usedPct: Int = 0,
    val batteryPct: Int? = null,
    val isCharging: Boolean = false,
    val volumePct: Int = 65,
    val isMuted: Boolean = false
)

data class LaptopEventUi(
    val kind: String,
    val title: String,
    val body: String,
    val tsMs: Long
)

data class DesktopFileUi(
    val name: String,
    val sizeMb: String
)

data class GrantUi(
    val id: String,
    val pattern: String,
    val scope: String,
    val minutes: Int,
    val expiresAt: Long,
    val usesCount: Int
)

data class DenyRuleUi(
    val id: String,
    val pattern: String,
    val matchType: String
)

data class AuditEntryUi(
    val seq: Int,
    val ts: String,
    val outcome: String,
    val risk: String,
    val summary: String
)

data class PairingUi(
    val paired: Boolean = false,
    val e2ee: Boolean = false,
    val deviceId: String = "",
    val desktopId: String = "",
    val desktopName: String = "",
    val relayHost: String = "",
    val authToken: String = "",
    val authFp: String = "",
    val desktopFp: String = "",
    val powerMode: String = "balanced",
    val batteryExempt: Boolean = false
)

data class SasModalUi(
    val ticket: String,
    val desktopId: String,
    val desktopName: String,
    val desktopFp: String,
    val sasCode: String
)

data class SentryAlertUi(
    val timestampMs: Long,
    val imageBytes: ByteArray?
)

data class BridgeUiState(
    val activeTab: BottomTab = BottomTab.AUTHORIZE,
    val relayConnected: Boolean = false,
    val desktopConnected: Boolean = false,
    val approvalQueue: List<ApprovalUi> = emptyList(),
    val selectedApprovalRid: String? = null,
    val countdownSecs: Int = 0,
    val grantMinutesSelected: Int = 0,
    val sliderStatusText: String? = null,
    val stats: DesktopStatsUi = DesktopStatsUi(),
    val capabilities: CapabilitiesUi = CapabilitiesUi(),
    val laptopEvents: List<LaptopEventUi> = emptyList(),
    val lockBadgeKind: String = "",
    val sentryArmed: Boolean = false,
    val screenStreaming: Boolean = false,
    val screenFps: Int = 0,
    val camStreaming: Boolean = false,
    val camFps: Int = 0,
    val pcClipboardText: String = "",
    val pcClipboardAge: String = "Waiting for PC sync...",
    val pcFiles: List<DesktopFileUi> = emptyList(),
    val transferProgress: Pair<String, Int>? = null,
    val apps: List<AppItem> = emptyList(),
    val appFilter: String = "all",
    val appSearch: String = "",
    val pairing: PairingUi = PairingUi(),
    val sasModal: SasModalUi? = null,
    val sentryAlertModal: SentryAlertUi? = null,
    val grants: List<GrantUi> = emptyList(),
    val denyRules: List<DenyRuleUi> = emptyList(),
    val remoteAuditEntries: List<AuditEntryUi> = emptyList(),
    val auditChainOk: Boolean = true,
    val auditChainCount: Int = 0,
    val localHistory: List<LocalHistoryRecord> = emptyList(),
    val toastMirrorEnabled: Boolean = true,
    val relayRttMs: Int? = null,
    val terminalLogs: List<String> = listOf(
        "// Bridge Remote Native Trust Core",
        "> E2EE KeyStore & WebSocket transport active"
    ),
    val snackbarMessage: String? = null,
    val lastCrashTrace: String? = null
) {
    val activeApproval: ApprovalUi?
        get() = approvalQueue.firstOrNull { it.rid == selectedApprovalRid } ?: approvalQueue.lastOrNull()
}
