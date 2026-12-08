package com.sonujangir.bridge;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

public class BridgeClient {

    private static final String TAG = "BridgeClient";

    public interface BridgeEventListener {
        void onConnectionStateChanged(boolean isRelayConnected, boolean isDesktopConnected);
        void onApprovalRequest(ApprovalItem item);
        void onApprovalExpired(String rid);
        void onAppsListReceived(List<AppItem> apps);
        void onSystemStatsReceived(String statsText);
        void onSystemStatsData(JSONObject statsJson);
        void onScreenshotReceived(byte[] imageBytes);
        void onClipboardReceived(String text);
        void onFileTransferComplete(String filename, boolean success, String message);
        void onPcFilesListReceived(JSONArray files);
        void onFileDownloadedFromPc(String filename, byte[] fileBytes);
        void onActionSuccess(String message);
        void onActionError(String errorMessage);
        void onSentryAlert(JSONObject alertData);
        void onCamPeekReceived(byte[] imageBytes);
        void onSentryStateChanged(boolean armed, String message);
    }

    private final String deviceId = "dev_phone_01";
    private final String peerDesktopId = "dev_laptop_01";
    private String relayHost = "gintama-remote-desktop.onrender.com";

    private final OkHttpClient httpClient;
    private volatile WebSocket webSocket;
    private final BridgeEventListener listener;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private volatile boolean isRelayConnected = false;
    private volatile boolean isDesktopConnected = false;
    private volatile boolean shouldReconnect = false;
    private int reconnectAttempts = 0;
    private final AtomicLong seqCounter = new AtomicLong(1);

    private final Runnable reconnectRunnable = new Runnable() {
        @Override
        public void run() {
            if (shouldReconnect && !isRelayConnected) {
                Log.d(TAG, "Auto-reconnecting to Relay (attempt " + reconnectAttempts + ")...");
                openSocket();
            }
        }
    };

    public BridgeClient(BridgeEventListener listener) {
        this.listener = listener;
        this.httpClient = new OkHttpClient.Builder()
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .connectTimeout(15, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .build();
    }

    public synchronized void setRelayHost(String host) {
        this.relayHost = (host != null ? host.trim() : "gintama-remote-desktop.onrender.com");
        if (this.relayHost.isEmpty()) {
            this.relayHost = "gintama-remote-desktop.onrender.com";
        }
    }

    public String getRelayHost() {
        return this.relayHost;
    }

    public synchronized void connect() {
        shouldReconnect = true;
        reconnectAttempts = 0;
        mainHandler.removeCallbacks(reconnectRunnable);
        openSocket();
    }

    public synchronized void reconnectIfNeeded() {
        if (!isRelayConnected) {
            shouldReconnect = true;
            reconnectAttempts = 0;
            mainHandler.removeCallbacks(reconnectRunnable);
            openSocket();
        }
    }

    private synchronized void openSocket() {
        WebSocket oldSocket = this.webSocket;
        this.webSocket = null;
        this.isRelayConnected = false;
        this.isDesktopConnected = false;

        if (oldSocket != null) {
            try {
                oldSocket.close(1000, "Replacing connection");
            } catch (Exception ignored) {}
        }

        String clean = (relayHost != null ? relayHost.trim() : "");
        clean = clean.replaceAll("/+$", "");
        if (clean.endsWith("/v1/connect")) {
            clean = clean.substring(0, clean.length() - "/v1/connect".length());
        }

        String scheme = "ws://";
        if (clean.startsWith("wss://")) {
            scheme = "wss://";
            clean = clean.substring(6);
        } else if (clean.startsWith("ws://")) {
            scheme = "ws://";
            clean = clean.substring(5);
        } else if (clean.startsWith("https://")) {
            scheme = "wss://";
            clean = clean.substring(8);
        } else if (clean.startsWith("http://")) {
            scheme = "ws://";
            clean = clean.substring(7);
        } else if (clean.contains(".onrender.com") || (!clean.contains(":") && !clean.contains("127.0.0.1") && !clean.contains("localhost"))) {
            scheme = "wss://";
        }

        String url = scheme + clean + "/v1/connect?deviceId=" + deviceId + "&role=phone";
        Log.d(TAG, "Connecting to: " + url);

        Request request = new Request.Builder().url(url).build();
        WebSocket newSocket = httpClient.newWebSocket(request, new WebSocketListener() {
            @Override
            public void onOpen(WebSocket ws, Response response) {
                if (ws != BridgeClient.this.webSocket) return;
                Log.d(TAG, "Connected to Relay!");
                isRelayConnected = true;
                reconnectAttempts = 0;
                mainHandler.post(() -> listener.onConnectionStateChanged(true, isDesktopConnected));
            }

            @Override
            public void onMessage(WebSocket ws, String text) {
                if (ws != BridgeClient.this.webSocket) return;
                handleMessage(text);
            }

            @Override
            public void onClosing(WebSocket ws, int code, String reason) {
                ws.close(1000, null);
            }

            @Override
            public void onClosed(WebSocket ws, int code, String reason) {
                if (ws != BridgeClient.this.webSocket) return;
                Log.d(TAG, "WebSocket closed (" + code + "): " + reason);
                isRelayConnected = false;
                isDesktopConnected = false;
                mainHandler.post(() -> listener.onConnectionStateChanged(false, false));
                if (shouldReconnect && code != 4002) {
                    scheduleReconnect();
                }
            }

            @Override
            public void onFailure(WebSocket ws, Throwable t, Response response) {
                if (ws != BridgeClient.this.webSocket) return;
                Log.e(TAG, "WebSocket failure: " + (t != null ? t.getMessage() : "unknown"));
                isRelayConnected = false;
                isDesktopConnected = false;
                mainHandler.post(() -> listener.onConnectionStateChanged(false, false));
                if (shouldReconnect) {
                    scheduleReconnect();
                }
            }
        });
        this.webSocket = newSocket;
    }

    private void scheduleReconnect() {
        mainHandler.removeCallbacks(reconnectRunnable);
        long delayMs = Math.min(30000L, (long) (1500 * Math.pow(1.6, Math.min(reconnectAttempts, 6))));
        reconnectAttempts++;
        Log.d(TAG, "Scheduling relay reconnect in " + delayMs + "ms");
        mainHandler.postDelayed(reconnectRunnable, delayMs);
    }

    public synchronized void disconnect() {
        shouldReconnect = false;
        mainHandler.removeCallbacks(reconnectRunnable);
        WebSocket oldSocket = this.webSocket;
        this.webSocket = null;
        this.isRelayConnected = false;
        this.isDesktopConnected = false;
        if (oldSocket != null) {
            try {
                oldSocket.close(1000, "Normal closure");
            } catch (Exception ignored) {}
        }
    }

    public boolean isConnected() {
        return isRelayConnected;
    }

    public boolean isDesktopConnected() {
        return isRelayConnected && isDesktopConnected;
    }

    private void handleMessage(String rawJson) {
        try {
            JSONObject envelope = new JSONObject(rawJson);

            // Handle Relay presence notifications
            String envClass = envelope.optString("class", "");
            if ("presence".equals(envClass)) {
                String device = envelope.optString("device", "");
                if (peerDesktopId.equals(device)) {
                    boolean nowOnline = "online".equals(envelope.optString("status", ""));
                    isDesktopConnected = nowOnline;
                    Log.d(TAG, "Peer laptop (" + device + ") is now: " + (nowOnline ? "ONLINE" : "OFFLINE"));
                    mainHandler.post(() -> listener.onConnectionStateChanged(isRelayConnected, isDesktopConnected));
                }
                return;
            }

            if (!envelope.has("payload")) return;

            // Any payload from laptop confirms laptop is online
            if (peerDesktopId.equals(envelope.optString("from", "")) && !isDesktopConnected) {
                isDesktopConnected = true;
                mainHandler.post(() -> listener.onConnectionStateChanged(isRelayConnected, true));
            }

            JSONObject payload = envelope.getJSONObject("payload");
            String type = payload.optString("t", "");
            String rid = payload.optString("rid", "");

            if ("approval.request".equals(type)) {
                JSONObject body = payload.getJSONObject("body");
                ApprovalItem item = new ApprovalItem(
                        rid,
                        body.optString("tool", "run_command"),
                        body.optString("command", ""),
                        body.optString("cwd", ""),
                        body.optString("workspace", ""),
                        body.optString("conversation", ""),
                        body.optLong("remaining_ms", 120000)
                );
                mainHandler.post(() -> listener.onApprovalRequest(item));
            } else if ("approval.expired".equals(type)) {
                mainHandler.post(() -> listener.onApprovalExpired(rid));
            } else if ("clipboard.sync".equals(type)) {
                JSONObject body = payload.optJSONObject("body");
                if (body != null && body.has("text")) {
                    String clipText = body.getString("text");
                    mainHandler.post(() -> listener.onClipboardReceived(clipText));
                }
            } else if ("file.transfer".equals(type) || "file.receive".equals(type)) {
                JSONObject body = payload.optJSONObject("body");
                if (body != null && body.has("fileBase64")) {
                    String name = body.optString("fileName", "pc_file");
                    byte[] bytes = android.util.Base64.decode(body.getString("fileBase64"), android.util.Base64.DEFAULT);
                    mainHandler.post(() -> listener.onFileDownloadedFromPc(name, bytes));
                }
            } else if ("sentry.alert".equals(type)) {
                JSONObject body = payload.optJSONObject("body");
                if (body != null) {
                    mainHandler.post(() -> listener.onSentryAlert(body));
                }
            } else if ("action.result".equals(type)) {
                JSONObject body = payload.optJSONObject("body");
                if (body != null) {
                    boolean ok = body.optBoolean("ok", true);
                    if (!ok || body.has("error")) {
                        String errMsg = body.optString("error", "Action failed on PC");
                        if (body.has("armed")) {
                            boolean armed = body.optBoolean("armed", false);
                            mainHandler.post(() -> listener.onSentryStateChanged(armed, errMsg));
                        }
                        if (body.has("fileName")) {
                            String name = body.optString("fileName", "file");
                            mainHandler.post(() -> listener.onFileTransferComplete(name, false, errMsg));
                        }
                        mainHandler.post(() -> listener.onActionError(errMsg));
                        return;
                    }

                    if (body.has("text") && !body.has("stats")) {
                        String clipText = body.getString("text");
                        mainHandler.post(() -> listener.onClipboardReceived(clipText));
                    }
                    if (body.has("apps")) {
                        JSONArray appsArr = body.getJSONArray("apps");
                        List<AppItem> list = new ArrayList<>();
                        for (int i = 0; i < appsArr.length(); i++) {
                            JSONObject a = appsArr.getJSONObject(i);
                            list.add(new AppItem(
                                    a.optInt("pid"),
                                    a.optString("name"),
                                    a.optString("title"),
                                    a.optInt("memoryMb"),
                                    a.optBoolean("responding", true)
                            ));
                        }
                        mainHandler.post(() -> listener.onAppsListReceived(list));
                    } else if (body.has("stats")) {
                        JSONObject s = body.getJSONObject("stats");
                        JSONObject mem = s.optJSONObject("memory");
                        JSONObject bat = s.optJSONObject("battery");

                        StringBuilder sb = new StringBuilder();
                        sb.append("💻 Hostname: ").append(s.optString("hostname", "Unknown")).append("\n");
                        if (bat != null) {
                            sb.append("🔋 Battery: ").append(bat.optInt("percentage", 100)).append("% ");
                            sb.append(bat.optBoolean("isCharging", false) ? "(⚡ Charging)" : "(Discharging)").append("\n");
                        }
                        if (mem != null) {
                            sb.append("🧠 RAM: ").append(mem.optInt("usedMb")).append(" MB / ")
                              .append(mem.optInt("totalMb")).append(" MB (")
                              .append(mem.optInt("usedPct")).append("% used)\n");
                        }
                        sb.append("⚙️ CPU Cores: ").append(s.optInt("cpuCount", 0));

                        mainHandler.post(() -> {
                            listener.onSystemStatsReceived(sb.toString());
                            listener.onSystemStatsData(s);
                        });
                    } else if (body.has("volumePct")) {
                        // Direct get_volume result forwarded cleanly via stats callback
                        JSONObject wrap = new JSONObject();
                        JSONObject audio = new JSONObject();
                        audio.put("volumePct", body.optInt("volumePct", 65));
                        audio.put("isMuted", body.optBoolean("isMuted", false));
                        wrap.put("audio", audio);
                        mainHandler.post(() -> listener.onSystemStatsData(wrap));
                    } else if (body.has("imageBase64")) {
                        String b64 = body.getString("imageBase64");
                        byte[] imageBytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
                        mainHandler.post(() -> listener.onScreenshotReceived(imageBytes));
                    } else if (body.has("files")) {
                        JSONArray files = body.getJSONArray("files");
                        mainHandler.post(() -> listener.onPcFilesListReceived(files));
                    } else if (body.has("fileBase64")) {
                        String name = body.optString("fileName", "pc_file");
                        byte[] bytes = android.util.Base64.decode(body.getString("fileBase64"), android.util.Base64.DEFAULT);
                        mainHandler.post(() -> listener.onFileDownloadedFromPc(name, bytes));
                    } else if (body.has("fileSaved")) {
                        String name = body.optString("fileName", "file");
                        String msg = body.optString("message", "File saved on PC");
                        mainHandler.post(() -> listener.onFileTransferComplete(name, true, msg));
                    } else if (body.has("camBase64")) {
                        String b64 = body.getString("camBase64");
                        byte[] imageBytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
                        mainHandler.post(() -> listener.onCamPeekReceived(imageBytes));
                    } else if (body.has("armed")) {
                        boolean armed = body.optBoolean("armed", false);
                        String msg = body.optString("message", armed ? "Sentry Armed" : "Sentry Disarmed");
                        mainHandler.post(() -> listener.onSentryStateChanged(armed, msg));
                    } else if (body.has("message")) {
                        String msg = body.getString("message");
                        mainHandler.post(() -> listener.onActionSuccess(msg));
                    }
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Error handling message: " + e.getMessage());
        }
    }

    public boolean sendDecision(String rid, String decision) {
        WebSocket ws = this.webSocket;
        if (!isRelayConnected || ws == null) {
            mainHandler.post(() -> listener.onActionError("Relay offline — cannot send decision"));
            return false;
        }
        try {
            JSONObject envelope = new JSONObject();
            envelope.put("v", 1);
            envelope.put("msg_id", "dec_" + System.currentTimeMillis());
            envelope.put("from", deviceId);
            envelope.put("to", peerDesktopId);
            envelope.put("seq", seqCounter.incrementAndGet());
            envelope.put("class", "interactive");

            JSONObject payload = new JSONObject();
            payload.put("t", "approval.decision");
            payload.put("rid", rid);

            JSONObject body = new JSONObject();
            body.put("decision", decision);
            body.put("sig", "biometric_ecdsa_signed");
            payload.put("body", body);

            envelope.put("payload", payload);
            return ws.send(envelope.toString());
        } catch (Exception e) {
            Log.e(TAG, "Failed to send decision: " + e.getMessage());
            return false;
        }
    }

    public boolean requestAction(String actionName, JSONObject args) {
        WebSocket ws = this.webSocket;
        if (!isRelayConnected || ws == null) {
            mainHandler.post(() -> listener.onActionError("Relay offline — reconnect required"));
            return false;
        }
        try {
            JSONObject envelope = new JSONObject();
            envelope.put("v", 1);
            envelope.put("msg_id", "act_" + System.currentTimeMillis());
            envelope.put("from", deviceId);
            envelope.put("to", peerDesktopId);
            envelope.put("seq", seqCounter.incrementAndGet());
            envelope.put("class", "interactive");
            envelope.put("ttl_s", 120);

            JSONObject payload = new JSONObject();
            payload.put("t", "action.request");
            payload.put("rid", "act_" + System.currentTimeMillis() + "_" + seqCounter.get());

            JSONObject body = new JSONObject();
            body.put("action", actionName);
            body.put("args", args != null ? args : new JSONObject());
            payload.put("body", body);

            envelope.put("payload", payload);
            return ws.send(envelope.toString());
        } catch (Exception e) {
            Log.e(TAG, "Failed to send action: " + e.getMessage());
            mainHandler.post(() -> listener.onActionError("Send failed: " + e.getMessage()));
            return false;
        }
    }

    public void captureScreenshot() {
        requestAction("screenshot", new JSONObject());
    }

    public void peekScreen() {
        try {
            JSONObject args = new JSONObject();
            args.put("maxWidth", 720);
            args.put("quality", 45);
            requestAction("peek", args);
        } catch (Exception ignored) {}
    }

    public void setLaptopClipboard(String text) {
        try {
            JSONObject args = new JSONObject();
            args.put("text", text != null ? text : "");
            requestAction("set_clipboard", args);
        } catch (Exception ignored) {}
    }

    public void pasteToLaptop(String text) {
        try {
            JSONObject args = new JSONObject();
            args.put("text", text != null ? text : "");
            requestAction("paste_to_pc", args);
        } catch (Exception ignored) {}
    }

    public void fetchLaptopClipboard() {
        requestAction("get_clipboard", new JSONObject());
    }

    public void lockLaptop() {
        requestAction("lock", new JSONObject());
    }

    public void fetchSystemStats() {
        requestAction("system_stats", new JSONObject());
    }

    public void fetchVolumeState() {
        requestAction("get_volume", new JSONObject());
    }

    public void fetchRunningApps() {
        requestAction("list_apps", new JSONObject());
    }

    public void closeApp(int pid, boolean force) {
        try {
            JSONObject args = new JSONObject();
            args.put("pid", pid);
            args.put("force", force);
            requestAction("close_app", args);
        } catch (Exception ignored) {}
    }

    public void sleepDisplay() {
        requestAction("sleep_display", new JSONObject());
    }

    public void wakeDisplay() {
        requestAction("wake_display", new JSONObject());
    }

    public void toggleMute() {
        requestAction("toggle_mute", new JSONObject());
    }

    public void adjustVolume(boolean isUp) {
        try {
            JSONObject args = new JSONObject();
            args.put("isUp", isUp);
            requestAction("adjust_volume", args);
        } catch (Exception ignored) {}
    }

    public void setVolume(int percent) {
        try {
            JSONObject args = new JSONObject();
            args.put("percent", percent);
            requestAction("set_volume", args);
        } catch (Exception ignored) {}
    }

    public void unlockLaptop(String pin) {
        try {
            JSONObject args = new JSONObject();
            args.put("pin", pin != null ? pin : "");
            requestAction("unlock", args);
        } catch (Exception ignored) {}
    }

    public boolean sendFileToLaptop(String filename, String base64Data) {
        try {
            JSONObject args = new JSONObject();
            args.put("name", filename);
            args.put("base64", base64Data);
            return requestAction("save_file", args);
        } catch (Exception e) {
            return false;
        }
    }

    public void fetchPcFiles() {
        requestAction("list_pc_files", new JSONObject());
    }

    public void downloadPcFile(String filename) {
        try {
            JSONObject args = new JSONObject();
            args.put("name", filename);
            requestAction("get_pc_file", args);
        } catch (Exception ignored) {}
    }

    public void requestCamPeek() {
        requestAction("sentry_peek", new JSONObject());
    }

    public void startSentry(int threshold) {
        try {
            JSONObject args = new JSONObject();
            args.put("threshold", threshold);
            requestAction("sentry_start", args);
        } catch (Exception ignored) {}
    }

    public void stopSentry() {
        requestAction("sentry_stop", new JSONObject());
    }

    public void checkSentryStatus() {
        requestAction("sentry_status", new JSONObject());
    }
}
