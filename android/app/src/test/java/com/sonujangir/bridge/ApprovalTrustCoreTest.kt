package com.sonujangir.bridge

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalTrustCoreTest {

    @Test
    fun riskClassifierFlagsChainedAndDestructiveCommands() {
        val low = CommandRiskClassifier.analyze(
            "run_command",
            "git status",
            "C:\\Users\\demo\\repo",
            "C:\\Users\\demo\\repo"
        )
        assertEquals("low", low.level)
        assertTrue(low.grantEligible)
        assertEquals("git status", low.grantPrefix)
        assertFalse(low.outsideWorkspace)

        val med = CommandRiskClassifier.analyze(
            "run_command",
            "Select-String -Path a.txt; Get-Content b.txt",
            "C:\\Users\\demo\\repo",
            "C:\\Users\\demo\\repo"
        )
        assertEquals("medium", med.level)
        assertFalse(med.grantEligible)
        assertTrue(med.reasons.isNotEmpty())
        assertTrue(med.highlights.contains(";"))

        val high = CommandRiskClassifier.analyze(
            "run_command",
            "rm -rf /etc/important",
            "C:\\Users\\demo\\repo",
            "C:\\Users\\demo\\repo"
        )
        assertEquals("high", high.level)
        assertFalse(high.grantEligible)

        val nulByte = CommandRiskClassifier.analyze(
            "run_command",
            "git status\u0000whoami",
            "C:\\Users\\demo\\repo",
            "C:\\Users\\demo\\repo"
        )
        assertEquals("", nulByte.grantPrefix)
        assertFalse(nulByte.grantEligible)
    }

    @Test
    fun approvalItemDigestVerifiesAndDetectsTampering() {
        val args = JSONObject().put("CommandLine", "Write-Output \"Bridge Compose Live Verification\"")
        val cwd = "C:\\Users\\demo\\repo"
        val workspace = "C:\\Users\\demo\\repo"
        val rid = "req_2f26a527"
        val expectedDigest = Phase1Crypto.computeDecisionDigest("run_command", args, cwd, workspace, rid)

        val validItem = ApprovalItem(
            rid,
            "run_command",
            "Write-Output \"Bridge Compose Live Verification\"",
            args.toString(),
            cwd,
            workspace,
            "conv_1",
            120000L,
            System.currentTimeMillis() + 120000L,
            expectedDigest
        )
        assertTrue(validItem.digestMatches)
        assertEquals(expectedDigest, validItem.localDigest)
        assertEquals("low", validItem.risk.level)

        val tampered = ApprovalItem(
            rid,
            "run_command",
            "Write-Output \"Bridge Compose Live Verification\"",
            args.toString(),
            cwd,
            workspace,
            "conv_1",
            120000L,
            System.currentTimeMillis() + 120000L,
            "0000bad0000"
        )
        assertFalse(tampered.digestMatches)
    }

    @Test
    fun uiStateSelectsRequestedOrLatestApproval() {
        val a1 = ApprovalUi("req_1", "run_command", "git status", "{}", "", "", "d1", 60000L, 0L, 0L)
        val a2 = ApprovalUi("req_2", "run_command", "git diff", "{}", "", "", "d2", 60000L, 0L, 0L)
        val st = BridgeUiState(approvalQueue = listOf(a1, a2), selectedApprovalRid = "req_1")
        assertEquals("req_1", st.activeApproval?.rid)

        val fallback = st.copy(selectedApprovalRid = "missing")
        assertEquals("req_2", fallback.activeApproval?.rid)
    }
}
