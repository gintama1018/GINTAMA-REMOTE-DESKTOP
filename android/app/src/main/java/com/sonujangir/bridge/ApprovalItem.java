package com.sonujangir.bridge;

import android.os.SystemClock;

import org.json.JSONObject;

public class ApprovalItem {
    public String rid;
    public String tool;
    public String command;
    public String argsJson;
    public String cwd;
    public String workspace;
    public String conversation;
    public long remainingMs;
    public long expMs;
    public long receivedElapsedMs;
    public String localDigest;
    public String remoteDigest;
    public boolean digestMatches;
    public CommandRiskClassifier.RiskResult risk;

    public ApprovalItem(String rid, String tool, String command, String cwd, String workspace, String conversation, long remainingMs) {
        this(rid, tool, command, "{}", cwd, workspace, conversation, remainingMs, System.currentTimeMillis() + remainingMs, "");
    }

    public ApprovalItem(
            String rid,
            String tool,
            String command,
            String argsJson,
            String cwd,
            String workspace,
            String conversation,
            long remainingMs,
            long expMs,
            String remoteDigest) {
        this.rid = rid;
        this.tool = tool;
        this.command = command;
        this.argsJson = (argsJson != null && !argsJson.isEmpty()) ? argsJson : "{}";
        this.cwd = cwd != null ? cwd : "";
        this.workspace = workspace != null ? workspace : "";
        this.conversation = conversation != null ? conversation : "";
        this.remainingMs = Math.max(0L, remainingMs);
        this.expMs = expMs;
        this.receivedElapsedMs = SystemClock.elapsedRealtime();
        this.remoteDigest = remoteDigest != null ? remoteDigest : "";
        this.risk = CommandRiskClassifier.analyze(this.tool, this.command, this.cwd, this.workspace);

        try {
            JSONObject parsedArgs = new JSONObject(this.argsJson);
            this.localDigest = Phase1Crypto.computeDecisionDigest(this.tool, parsedArgs, this.cwd, this.workspace, this.rid);
            this.digestMatches = this.remoteDigest.isEmpty() || this.localDigest.equalsIgnoreCase(this.remoteDigest);
        } catch (Exception e) {
            this.localDigest = "";
            this.digestMatches = false;
        }
    }

    public long getCurrentRemainingMs() {
        long elapsed = SystemClock.elapsedRealtime() - receivedElapsedMs;
        return Math.max(0L, remainingMs - elapsed);
    }

    public boolean isExpired() {
        return getCurrentRemainingMs() <= 0L || (expMs > 0L && System.currentTimeMillis() > expMs);
    }
}
