package com.sonujangir.bridge;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Persistent signed decision outbox backed by SharedPreferences.
 * Retries unacknowledged decisions across brief drops until confirmed via approval.ack or expired.
 */
public class BridgeOutbox {

    private static final String PREFS_OUTBOX = "bridge_outbox_v1";
    private final SharedPreferences prefs;

    public static class OutboxEntry {
        public final String rid;
        public final String peerDesktopId;
        public final String decision;
        public final String digest;
        public final long expMs;
        public final String sigB64;
        public final long createdAtMs;

        public OutboxEntry(String rid, String peerDesktopId, String decision, String digest, long expMs, String sigB64, long createdAtMs) {
            this.rid = rid;
            this.peerDesktopId = peerDesktopId;
            this.decision = decision;
            this.digest = digest;
            this.expMs = expMs;
            this.sigB64 = sigB64;
            this.createdAtMs = createdAtMs;
        }
    }

    public BridgeOutbox(Context context) {
        this.prefs = context.getApplicationContext().getSharedPreferences(PREFS_OUTBOX, Context.MODE_PRIVATE);
    }

    public synchronized void enqueue(
            String rid,
            String peerDesktopId,
            String decision,
            String digest,
            long expMs,
            String sigB64) {
        if (rid == null || rid.isEmpty()) return;
        try {
            JSONObject obj = new JSONObject();
            obj.put("rid", rid);
            obj.put("peerDesktopId", peerDesktopId != null ? peerDesktopId : "");
            obj.put("decision", decision != null ? decision : "deny");
            obj.put("digest", digest != null ? digest : "");
            obj.put("expMs", expMs);
            obj.put("sigB64", sigB64 != null ? sigB64 : "");
            obj.put("createdAtMs", System.currentTimeMillis());
            prefs.edit().putString(rid, obj.toString()).apply();
        } catch (Exception ignored) {}
    }

    public synchronized void ack(String rid) {
        if (rid == null || rid.isEmpty()) return;
        prefs.edit().remove(rid).apply();
    }

    public synchronized void clearAll() {
        prefs.edit().clear().apply();
    }

    public synchronized List<OutboxEntry> getPendingUnexpired() {
        long now = System.currentTimeMillis();
        Map<String, ?> all = prefs.getAll();
        List<OutboxEntry> list = new ArrayList<>();
        SharedPreferences.Editor cleanup = prefs.edit();
        boolean dirty = false;

        for (Map.Entry<String, ?> entry : all.entrySet()) {
            Object raw = entry.getValue();
            if (!(raw instanceof String)) {
                cleanup.remove(entry.getKey());
                dirty = true;
                continue;
            }
            try {
                JSONObject obj = new JSONObject((String) raw);
                long expMs = obj.optLong("expMs", 0L);
                if (expMs > 0L && now > expMs) {
                    cleanup.remove(entry.getKey());
                    dirty = true;
                    continue;
                }
                list.add(new OutboxEntry(
                        obj.optString("rid", entry.getKey()),
                        obj.optString("peerDesktopId", ""),
                        obj.optString("decision", "deny"),
                        obj.optString("digest", ""),
                        expMs,
                        obj.optString("sigB64", ""),
                        obj.optLong("createdAtMs", now)
                ));
            } catch (Exception e) {
                cleanup.remove(entry.getKey());
                dirty = true;
            }
        }
        if (dirty) cleanup.apply();

        Collections.sort(list, Comparator.comparingLong(a -> a.createdAtMs));
        return list;
    }
}
