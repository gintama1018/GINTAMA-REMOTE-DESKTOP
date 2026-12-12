package com.sonujangir.bridge;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

import org.json.JSONArray;
import org.json.JSONObject;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

public class BridgeClient {

    private static final String TAG = "BridgeClient";
    private static final String PREFS_NAME = "bridge_prefs";
    private static final String KEY_OUTBOUND_SEQ = "outbound_seq";
    private static final String KEY_INBOUND_PREFIX = "inbound_high_";
    private static final String PREF_POWER_MODE = "power_mode"; // balanced | instant | battery_saver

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
        void onStreamFrame(int streamType, byte[] jpegBytes);
        void onLaptopEvent(JSONObject eventData);
        void onWindowsToast(JSONObject toastData);
        void onApprovalAck(String rid, String state);
        void onPairingSasReady(String ticket, String desktopId, String desktopName, String desktopPubPem, String sasCode);
        void onPairingBound(String desktopId, String desktopName, String desktopPubPem);
        void onPairingError(String errorMessage);
        void onPairingRevoked(String peerId);
        void onCapabilitiesUpdated(JSONObject capabilitiesJson);
        void onAuditData(JSONObject auditData);
        void onPolicyData(JSONObject policyData);
    }

    public static class PairingSession {
        public String relayUrl;
        public String ticket;
        public String expectedDesktopId;
        public String expectedDesktopFp;
        public String pskHex;
        public String desktopAuthPubPem = "";
        public String desktopName = "";
        public String sas = "";
        public String status = "idle"; // connecting | awaiting_sas | binding | bound | error
    }

    private final Context context;
    private final SharedPreferences prefs;
    private final BridgeOutbox outbox;

    private String deviceId;
    private String peerDesktopId = "";
    private String pairedDesktopName = "";
    private String pairedDesktopPubPem = "";
    private String relayHost = "";
    private String authToken = "";
    private String powerMode = "balanced";

    private volatile OkHttpClient httpClient;
    private volatile WebSocket webSocket;
    private final BridgeEventListener listener;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private volatile boolean isRelayConnected = false;
    private volatile boolean isDesktopConnected = false;
    private volatile boolean shouldReconnect = false;
    private int reconnectAttempts = 0;
    private final AtomicLong seqCounter;
    private volatile PairingSession activePairing = null;
    private final List<Long> aeadFailuresWindow = new ArrayList<>();
    private volatile JSONObject latestCapabilities = new JSONObject();

    private final Runnable reconnectRunnable = new Runnable() {
        @Override
        public void run() {
            if (shouldReconnect && !isRelayConnected && !"battery_saver".equals(powerMode)) {
                Log.d(TAG, "Auto-reconnecting to Relay (attempt " + reconnectAttempts + ")...");
                openSocket();
            }
        }
    };

    public BridgeClient(Context context, BridgeEventListener listener) {
        this.context = context.getApplicationContext();
        this.prefs = this.context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        this.outbox = new BridgeOutbox(this.context);
        this.listener = listener;

        String savedDev = prefs.getString("device_id", "");
        if (savedDev == null || savedDev.trim().isEmpty() || "dev_phone_01".equals(savedDev.trim())) {
            byte[] rnd = new byte[12];
            new SecureRandom().nextBytes(rnd);
            savedDev = "ph_" + Phase1Crypto.hexEncode(rnd);
            prefs.edit().putString("device_id", savedDev).apply();
        }
        this.deviceId = savedDev.trim();
        this.peerDesktopId = prefs.getString("paired_desktop_id", prefs.getString("peer_desktop_id", ""));
        this.pairedDesktopName = prefs.getString("paired_desktop_name", "");
        this.pairedDesktopPubPem = prefs.getString("paired_desktop_pub_pem", "");
        this.powerMode = prefs.getString(PREF_POWER_MODE, "balanced");
        this.seqCounter = new AtomicLong(prefs.getLong(KEY_OUTBOUND_SEQ, 0L));

        rebuildHttpClient();

        try {
            Phase1Crypto.ensureAuthKeyPair();
            Phase1Crypto.getOrCreateE2ePublicKeyB64(this.context);
        } catch (Exception e) {
            Log.e(TAG, "Failed ensuring crypto keypairs: " + e.getMessage());
        }
    }

    private void rebuildHttpClient() {
        long pingSec = "instant".equals(powerMode) ? 25L : 240L;
        this.httpClient = new OkHttpClient.Builder()
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .connectTimeout(15, TimeUnit.SECONDS)
                .pingInterval(pingSec, TimeUnit.SECONDS)
                .build();
    }

    public String getPowerMode() {
        return powerMode;
    }

    public synchronized void setPowerMode(String mode) {
        String clean = ("instant".equals(mode) || "battery_saver".equals(mode)) ? mode : "balanced";
        if (clean.equals(this.powerMode)) return;
        this.powerMode = clean;
        prefs.edit().putString(PREF_POWER_MODE, clean).apply();
        rebuildHttpClient();
        if ("battery_saver".equals(clean)) {
            disconnect();
        } else {
            connect();
        }
    }

    public boolean isE2eeActive() {
        return Phase1Crypto.hasE2eeSessionKeys(context);
    }

    private long nextOutboundSeq() {
        long s = seqCounter.incrementAndGet();
        prefs.edit().putLong(KEY_OUTBOUND_SEQ, s).apply();
        return s;
    }

    public synchronized void setRelayHost(String host) {
        this.relayHost = (host != null ? host.trim() : "");
    }

    public String getRelayHost() {
        return this.relayHost;
    }

    public synchronized void setAuthToken(String token) {
        this.authToken = (token != null ? token.trim() : "");
    }

    public String getAuthToken() {
        return this.authToken;
    }

    public synchronized void setDeviceIds(String deviceId, String peerDesktopId) {
        if (deviceId != null && !deviceId.trim().isEmpty()) {
            this.deviceId = deviceId.trim();
            prefs.edit().putString("device_id", this.deviceId).apply();
        }
        if (peerDesktopId != null && !peerDesktopId.trim().isEmpty()) {
            this.peerDesktopId = peerDesktopId.trim();
        }
    }

    public String getDeviceId() {
        return this.deviceId;
    }

    public String getPeerDesktopId() {
        return this.peerDesktopId;
    }

    public String getPairedDesktopName() {
        return this.pairedDesktopName;
    }

    public String getPairedDesktopPubPem() {
        return this.pairedDesktopPubPem;
    }

    public boolean isPaired() {
        return this.peerDesktopId != null && !this.peerDesktopId.isEmpty()
                && this.pairedDesktopPubPem != null && !this.pairedDesktopPubPem.isEmpty();
    }

    public BridgeOutbox getOutbox() {
        return outbox;
    }

    private boolean canAttemptConnect() {
        return isPaired()
                || (authToken != null && authToken.trim().length() >= 16)
                || (activePairing != null && "connecting".equals(activePairing.status));
    }

    public synchronized void connect() {
        if (!canAttemptConnect()) {
            shouldReconnect = false;
            Log.d(TAG, "Waiting for QR pairing before connecting to Relay");
            mainHandler.post(() -> listener.onConnectionStateChanged(false, false));
            return;
        }
        shouldReconnect = !"battery_saver".equals(powerMode);
        reconnectAttempts = 0;
        mainHandler.removeCallbacks(reconnectRunnable);
        openSocket();
    }

    public synchronized void reconnectIfNeeded() {
        if (!canAttemptConnect()) return;
        if (!isRelayConnected) {
            shouldReconnect = !"battery_saver".equals(powerMode);
            reconnectAttempts = 0;
            mainHandler.removeCallbacks(reconnectRunnable);
            openSocket();
        } else {
            flushOutbox();
        }
    }

    public void registerPushToken(String fcmToken) {
        WebSocket ws = this.webSocket;
        if (ws == null || !isRelayConnected) return;
        try {
            JSONObject msg = new JSONObject();
            msg.put("class", "control");
            msg.put("t", "push.register");
            msg.put("fcmToken", fcmToken != null ? fcmToken : "");
            ws.send(msg.toString());
        } catch (Exception ignored) {}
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

        if (!canAttemptConnect()) {
            Log.d(TAG, "Skipping openSocket(): device unpaired and no active QR pairing");
            return;
        }

        String clean = (relayHost != null ? relayHost.trim() : "");
        if (clean.isEmpty()) {
            Log.w(TAG, "Relay host not configured");
            mainHandler.post(() -> listener.onActionError("Pair a workstation or set Relay URL in Settings"));
            return;
        }

        clean = clean.replaceAll("/+$", "");
        if (clean.endsWith("/v1/connect")) {
            clean = clean.substring(0, clean.length() - "/v1/connect".length());
        }

        boolean isLocalClear = clean.startsWith("127.0.0.1") || clean.startsWith("localhost")
                || clean.startsWith("10.0.2.2")
                || clean.startsWith("http://127.0.0.1") || clean.startsWith("http://localhost")
                || clean.startsWith("ws://127.0.0.1") || clean.startsWith("ws://localhost")
                || clean.startsWith("ws://10.0.2.2")
                || clean.startsWith("ws://192.168.") || clean.startsWith("ws://10.");

        if (clean.startsWith("wss://")) clean = clean.substring(6);
        else if (clean.startsWith("ws://")) clean = clean.substring(5);
        else if (clean.startsWith("https://")) clean = clean.substring(8);
        else if (clean.startsWith("http://")) clean = clean.substring(7);

        String scheme = isLocalClear ? "ws://" : "wss://";
        String url = scheme + clean + "/v1/connect";
        Log.d(TAG, "Connecting to Phase 2 Relay (" + powerMode + "): " + url);

        Request request = new Request.Builder().url(url).build();
        WebSocket newSocket = httpClient.newWebSocket(request, new WebSocketListener() {
            @Override
            public void onOpen(WebSocket ws, Response response) {
                if (ws != BridgeClient.this.webSocket) return;
                Log.d(TAG, "WebSocket open, awaiting auth.challenge...");
            }

            @Override
            public void onMessage(WebSocket ws, String text) {
                if (ws != BridgeClient.this.webSocket) return;
                handleMessage(ws, text);
            }

            @Override
            public void onMessage(WebSocket ws, ByteString bytes) {
                if (ws != BridgeClient.this.webSocket) return;
                handleBinaryMessage(bytes);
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
                if (code == 4003) {
                    shouldReconnect = false;
                    if (activePairing != null && "connecting".equals(activePairing.status)) {
                        activePairing.status = "error";
                        String msg = (reason != null && !reason.isEmpty()) ? reason : "Relay authentication rejected";
                        mainHandler.post(() -> listener.onPairingError(msg));
                    }
                }
                if (shouldReconnect && code != 4002 && code != 4003) {
                    scheduleReconnect(0L);
                }
            }

            @Override
            public void onFailure(WebSocket ws, Throwable t, Response response) {
                if (ws != BridgeClient.this.webSocket) return;
                int httpCode = (response != null ? response.code() : 0);
                String err = t != null ? t.getMessage() : "unknown";
                Log.e(TAG, "WebSocket failure (http=" + httpCode + "): " + err);
                isRelayConnected = false;
                isDesktopConnected = false;
                mainHandler.post(() -> listener.onConnectionStateChanged(false, false));

                boolean isRateLimited = (httpCode == 429) || (err != null && err.contains("429"));
                String uiErr = isRateLimited
                        ? "Relay rate-limited (429). Wait ~60 seconds before scanning QR again."
                        : ("Connection failed: " + err);

                if (activePairing != null && "connecting".equals(activePairing.status)) {
                    activePairing.status = "error";
                    shouldReconnect = false;
                    mainHandler.post(() -> listener.onPairingError(uiErr));
                } else if (shouldReconnect) {
                    scheduleReconnect(isRateLimited ? 60000L : 0L);
                }
            }
        });
        this.webSocket = newSocket;
    }

    private void scheduleReconnect(long minFloorMs) {
        if ("battery_saver".equals(powerMode) || !canAttemptConnect()) return;
        mainHandler.removeCallbacks(reconnectRunnable);
        long baseMs = "balanced".equals(powerMode) ? 3000L : 1500L;
        long jitter = (long) (Math.random() * 800);
        long delayMs = Math.max(minFloorMs, Math.min(60000L, (long) (baseMs * Math.pow(1.6, Math.min(reconnectAttempts, 6))) + jitter));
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

    public synchronized boolean startPairingFromUri(String rawUri) {
        if (rawUri == null || rawUri.trim().isEmpty()) {
            mainHandler.post(() -> listener.onPairingError("Empty QR URI"));
            return false;
        }
        try {
            Uri uri = Uri.parse(rawUri.trim());
            if (!"bridge".equalsIgnoreCase(uri.getScheme()) || !"pair".equalsIgnoreCase(uri.getHost())) {
                mainHandler.post(() -> listener.onPairingError("Invalid pairing URI scheme (expected bridge://pair)"));
                return false;
            }
            String relay = uri.getQueryParameter("r");
            String ticket = uri.getQueryParameter("t");
            String desktopId = uri.getQueryParameter("d");
            String desktopFp = uri.getQueryParameter("k");
            String psk = uri.getQueryParameter("s");
            String expStr = uri.getQueryParameter("e");

            if (relay == null || ticket == null || desktopId == null || desktopFp == null || psk == null) {
                mainHandler.post(() -> listener.onPairingError("Pairing URI is missing required fields"));
                return false;
            }
            if (expStr != null && !expStr.isEmpty()) {
                long expMs = Long.parseLong(expStr);
                if (System.currentTimeMillis() > expMs) {
                    mainHandler.post(() -> listener.onPairingError("QR Pairing ticket has expired; generate a new QR on PC"));
                    return false;
                }
            }

            Phase1Crypto.ensureDecisionKeyPair();
            Phase1Crypto.getOrCreateE2ePublicKeyB64(context);

            PairingSession sess = new PairingSession();
            sess.relayUrl = relay.trim();
            sess.ticket = ticket.trim();
            sess.expectedDesktopId = desktopId.trim();
            sess.expectedDesktopFp = desktopFp.trim().toLowerCase();
            sess.pskHex = psk.trim().toLowerCase();
            sess.status = "connecting";
            this.activePairing = sess;

            String normalizedOld = normalizeRelayKey(this.relayHost);
            String normalizedNew = normalizeRelayKey(sess.relayUrl);
            if (!isRelayConnected || !normalizedOld.equals(normalizedNew)) {
                this.relayHost = sess.relayUrl;
                prefs.edit().putString("relay_host", this.relayHost).apply();
                connect();
            } else {
                sendPairHello(sess);
            }
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Failed starting QR pairing: " + e.getMessage());
            mainHandler.post(() -> listener.onPairingError("Pairing setup error: " + e.getMessage()));
            return false;
        }
    }

    private static String normalizeRelayKey(String url) {
        if (url == null) return "";
        return url.trim()
                .replaceAll("^wss?://", "")
                .replaceAll("^https?://", "")
                .replaceAll("/v1/connect$", "")
                .replaceAll("/+$", "");
    }

    private void sendPairHello(PairingSession sess) {
        WebSocket ws = this.webSocket;
        if (ws == null || sess == null) return;
        try {
            JSONObject body = new JSONObject();
            body.put("phoneId", deviceId);
            body.put("deviceName", Build.MANUFACTURER + " " + Build.MODEL);
            body.put("phoneAuthPubPem", Phase1Crypto.getAuthPublicKeyPem());
            body.put("phoneDecisionPubPem", Phase1Crypto.getDecisionPublicKeyPem());
            body.put("phoneE2ePubB64", Phase1Crypto.getOrCreateE2ePublicKeyB64(context));

            JSONObject msg = new JSONObject();
            msg.put("class", "control");
            msg.put("t", "pair.hello");
            msg.put("ticket", sess.ticket);
            msg.put("to", sess.expectedDesktopId);
            msg.put("body", body);
            ws.send(msg.toString());
        } catch (Exception e) {
            sess.status = "error";
            mainHandler.post(() -> listener.onPairingError("Failed sending pair.hello: " + e.getMessage()));
        }
    }

    public synchronized boolean confirmPairing() {
        PairingSession sess = this.activePairing;
        WebSocket ws = this.webSocket;
        if (sess == null || !"awaiting_sas".equals(sess.status) || ws == null || !isRelayConnected) {
            mainHandler.post(() -> listener.onPairingError("No active SAS session ready to confirm"));
            return false;
        }
        try {
            sess.status = "binding";
            JSONObject msg = new JSONObject();
            msg.put("class", "control");
            msg.put("t", "pair.bind");
            msg.put("ticket", sess.ticket);
            msg.put("peerId", sess.expectedDesktopId);
            return ws.send(msg.toString());
        } catch (Exception e) {
            mainHandler.post(() -> listener.onPairingError("Confirm bind error: " + e.getMessage()));
            return false;
        }
    }

    public synchronized void abortPairing() {
        PairingSession sess = this.activePairing;
        WebSocket ws = this.webSocket;
        this.activePairing = null;
        if (sess != null && ws != null && isRelayConnected) {
            try {
                JSONObject msg = new JSONObject();
                msg.put("class", "control");
                msg.put("t", "pair.abort");
                msg.put("ticket", sess.ticket);
                msg.put("to", sess.expectedDesktopId);
                ws.send(msg.toString());
            } catch (Exception ignored) {}
        }
    }

    public synchronized boolean revokeCurrentPairing() {
        String target = this.peerDesktopId;
        WebSocket ws = this.webSocket;
        if (target != null && !target.isEmpty() && ws != null && isRelayConnected) {
            try {
                JSONObject msg = new JSONObject();
                msg.put("class", "control");
                msg.put("t", "pair.revoke");
                msg.put("peerId", target);
                ws.send(msg.toString());
            } catch (Exception ignored) {}
        }
        clearLocalPairingState(target);
        mainHandler.post(() -> listener.onPairingRevoked(target != null ? target : ""));
        return true;
    }

    private void clearLocalPairingState(String revokedPeer) {
        if (revokedPeer != null && revokedPeer.equals(this.peerDesktopId)) {
            this.peerDesktopId = "";
            this.pairedDesktopName = "";
            this.pairedDesktopPubPem = "";
            this.isDesktopConnected = false;
            outbox.clearAll();
            Phase1Crypto.clearE2eeSessionKeys(context);
            prefs.edit()
                    .remove("paired_desktop_id")
                    .remove("paired_desktop_name")
                    .remove("paired_desktop_pub_pem")
                    .remove("peer_desktop_id")
                    .apply();
            mainHandler.post(() -> listener.onConnectionStateChanged(isRelayConnected, false));
        }
    }

    private synchronized void recordDecryptFailure(String reason) {
        long now = System.currentTimeMillis();
        aeadFailuresWindow.removeIf(ts -> now - ts > 10 * 60 * 1000L);
        aeadFailuresWindow.add(now);
        Log.e(TAG, "AEAD security failure (" + aeadFailuresWindow.size() + "/5): " + reason);
        if (aeadFailuresWindow.size() >= 5) {
            aeadFailuresWindow.clear();
            disconnect();
            mainHandler.post(() -> listener.onActionError("Security Quarantine: repeated decryption failures — reconnect & re-pair"));
        }
    }

    private void handleControlMessage(WebSocket ws, JSONObject msg) {
        try {
            String t = msg.optString("t", "");
            if ("auth.challenge".equals(t)) {
                String nonce = msg.optString("nonce", "");
                String sig = Phase1Crypto.signRelayAuthChallenge(nonce, deviceId, "phone");
                String authPub = Phase1Crypto.getAuthPublicKeyPem();

                JSONObject resp = new JSONObject();
                resp.put("class", "control");
                resp.put("t", "auth.response");
                resp.put("v", 1);
                resp.put("deviceId", deviceId);
                resp.put("role", "phone");
                resp.put("alg", "ecdsa-p256");
                resp.put("pubPem", authPub);
                resp.put("sig", sig);
                if (authToken != null && !authToken.isEmpty()) {
                    resp.put("enrollToken", authToken);
                }
                if (activePairing != null && "connecting".equals(activePairing.status) && activePairing.ticket != null) {
                    resp.put("pairingTicket", activePairing.ticket);
                }
                ws.send(resp.toString());
                return;
            }

            if ("auth.ok".equals(t)) {
                Log.i(TAG, "Relay cryptographic auth accepted for " + deviceId);
                isRelayConnected = true;
                reconnectAttempts = 0;

                if (activePairing != null && "connecting".equals(activePairing.status)) {
                    sendPairHello(activePairing);
                }
                mainHandler.post(() -> listener.onConnectionStateChanged(true, isDesktopConnected));
                flushOutbox();
                return;
            }

            if ("pair.hello_ack".equals(t)) {
                PairingSession sess = activePairing;
                if (sess == null || !sess.ticket.equals(msg.optString("ticket", ""))) return;
                JSONObject b = msg.optJSONObject("body");
                if (b == null) return;
                String dId = b.optString("desktopId", "");
                String dPub = b.optString("desktopAuthPubPem", "");
                String dE2ePub = b.optString("desktopE2ePubB64", "");
                String dName = b.optString("desktopName", "Desktop Workstation");

                if (!sess.expectedDesktopId.equals(dId) || dPub.isEmpty()) {
                    abortPairing();
                    mainHandler.post(() -> listener.onPairingError("Desktop ID/key missing in pair.hello_ack"));
                    return;
                }
                String actualFp = Phase1Crypto.keyFingerprintHex(dPub);
                if (!actualFp.equalsIgnoreCase(sess.expectedDesktopFp)) {
                    abortPairing();
                    mainHandler.post(() -> listener.onPairingError("SECURITY WARNING: Desktop public key fingerprint mismatch!"));
                    return;
                }

                if (!dE2ePub.isEmpty()) {
                    Phase1Crypto.deriveAndStoreE2eeSessionKeys(context, dE2ePub, sess.pskHex, sess.ticket, dId, deviceId);
                }

                String sas = Phase1Crypto.derivePairingSas(
                        sess.pskHex,
                        dPub,
                        Phase1Crypto.getAuthPublicKeyPem(),
                        sess.ticket
                );
                sess.desktopAuthPubPem = dPub;
                sess.desktopName = dName;
                sess.sas = sas;
                sess.pskHex = ""; // Destroy ephemeral QR PSK once session keys + SAS derived
                sess.status = "awaiting_sas";

                mainHandler.post(() -> listener.onPairingSasReady(sess.ticket, dId, dName, dPub, sas));
                return;
            }

            if ("pair.bound".equals(t)) {
                String dId = msg.optString("desktopId", "");
                if (dId.isEmpty() && activePairing != null) dId = activePairing.expectedDesktopId;
                String dName = (activePairing != null && !activePairing.desktopName.isEmpty()) ? activePairing.desktopName : "Paired Desktop";
                String dPub = (activePairing != null && !activePairing.desktopAuthPubPem.isEmpty()) ? activePairing.desktopAuthPubPem : "pinned";

                this.peerDesktopId = dId;
                this.pairedDesktopName = dName;
                this.pairedDesktopPubPem = dPub;
                this.activePairing = null;

                prefs.edit()
                        .putString("paired_desktop_id", dId)
                        .putString("peer_desktop_id", dId)
                        .putString("paired_desktop_name", dName)
                        .putString("paired_desktop_pub_pem", dPub)
                        .putLong(KEY_INBOUND_PREFIX + dId, 0L)
                        .apply();

                final String boundId = dId;
                mainHandler.post(() -> listener.onPairingBound(boundId, dName, dPub));
                return;
            }

            if ("pair.abort".equals(t) || "pair.error".equals(t)) {
                String err = msg.optString("error", "Pairing aborted by peer");
                activePairing = null;
                mainHandler.post(() -> listener.onPairingError(err));
                return;
            }

            if ("pair.revoked".equals(t)) {
                String peer = msg.optString("peerId", msg.optString("by", ""));
                clearLocalPairingState(peer);
                mainHandler.post(() -> listener.onPairingRevoked(peer));
            }
        } catch (Exception e) {
            Log.e(TAG, "Control message error: " + e.getMessage());
        }
    }

    private void handleBinaryMessage(ByteString bytes) {
        if (bytes == null || bytes.size() < 10) return;
        byte[] data = bytes.toByteArray();
        if (data[0] != 0x42 || data[1] != 0x52 || data[2] != 0x4D || data[3] != 0x53) {
            return;
        }
        int streamByte = data[4] & 0xFF;
        int encFlag = data[5] & 0xFF;
        int streamType = (streamByte == 0x02)
                ? LocalMjpegServer.STREAM_CAMERA
                : LocalMjpegServer.STREAM_SCREEN;
        int metaLen = ((data[6] & 0xFF) << 8) | (data[7] & 0xFF);
        int bodyStart = 8 + metaLen;
        if (bodyStart >= data.length) return;

        byte[] rawBody = Arrays.copyOfRange(data, bodyStart, data.length);
        byte[] jpegBytes = rawBody;

        if (Phase1Crypto.hasE2eeSessionKeys(context)) {
            if (encFlag != 0x01) {
                Log.w(TAG, "Dropped unencrypted BRMS stream frame under active E2EE policy");
                return;
            }
            try {
                String metaStr = new String(data, 8, metaLen, java.nio.charset.StandardCharsets.UTF_8);
                JSONObject meta = new JSONObject(metaStr);
                String metaFrom = meta.optString("from", "");
                long metaSeq = meta.optLong("seq", 0L);
                if (peerDesktopId != null && !peerDesktopId.isEmpty() && !peerDesktopId.equals(metaFrom)) {
                    return;
                }
                byte[] kD2p = Phase1Crypto.loadInboundD2pKey(context);
                jpegBytes = Phase1Crypto.decryptStreamBytes(rawBody, metaFrom, deviceId, metaSeq, streamByte, kD2p);
                Arrays.fill(kD2p, (byte) 0);
            } catch (Exception e) {
                recordDecryptFailure("BRMS stream decrypt: " + e.getMessage());
                return;
            }
        }

        if (!isDesktopConnected) {
            isDesktopConnected = true;
            mainHandler.post(() -> listener.onConnectionStateChanged(isRelayConnected, true));
        }

        listener.onStreamFrame(streamType, jpegBytes);
    }

    private void handleMessage(WebSocket ws, String rawJson) {
        try {
            JSONObject envelope = new JSONObject(rawJson);

            String envClass = envelope.optString("class", "");
            if ("control".equals(envClass) && envelope.has("t") && !envelope.has("enc") && !envelope.has("payload")) {
                handleControlMessage(ws, envelope);
                return;
            }

            if ("presence".equals(envClass)) {
                String device = envelope.optString("device", "");
                if (peerDesktopId != null && peerDesktopId.equals(device)) {
                    boolean nowOnline = "online".equals(envelope.optString("status", ""));
                    isDesktopConnected = nowOnline;
                    Log.d(TAG, "Peer desktop (" + device + ") is now: " + (nowOnline ? "ONLINE" : "OFFLINE"));
                    mainHandler.post(() -> listener.onConnectionStateChanged(isRelayConnected, isDesktopConnected));
                    if (nowOnline) flushOutbox();
                }
                return;
            }

            boolean hasEnc = envelope.has("enc");
            boolean hasPayload = envelope.has("payload");
            if (!hasEnc && !hasPayload) return;

            String fromId = envelope.optString("from", "");
            if (peerDesktopId != null && !peerDesktopId.isEmpty() && !peerDesktopId.equals(fromId)) {
                Log.w(TAG, "Ignored envelope from unpaired sender: " + fromId);
                return;
            }

            long seq = -1L;
            if (envelope.has("seq") && !fromId.isEmpty()) {
                seq = envelope.optLong("seq", -1L);
                long prevHigh = prefs.getLong(KEY_INBOUND_PREFIX + fromId, 0L);
                if (seq <= prevHigh) {
                    Log.w(TAG, "Dropped non-monotonic inbound seq=" + seq + " <= " + prevHigh);
                    return;
                }
            }

            JSONObject payload;
            if (Phase1Crypto.hasE2eeSessionKeys(context)) {
                int envVersion = envelope.optInt("v", 1);
                if (envVersion != 2 || !hasEnc) {
                    recordDecryptFailure("Plaintext v=" + envVersion + " downgrade rejected");
                    return;
                }
                try {
                    byte[] kD2p = Phase1Crypto.loadInboundD2pKey(context);
                    payload = Phase1Crypto.decryptEnvelopePayload(
                            envVersion, fromId, deviceId, seq, envClass, envelope.getJSONObject("enc"), kD2p);
                    Arrays.fill(kD2p, (byte) 0);
                } catch (Exception decErr) {
                    recordDecryptFailure(decErr.getMessage());
                    return;
                }
            } else {
                payload = envelope.getJSONObject("payload");
            }

            // Persist high watermark strictly AFTER AEAD tag succeeds
            if (seq >= 0 && !fromId.isEmpty()) {
                prefs.edit().putLong(KEY_INBOUND_PREFIX + fromId, seq).apply();
            }

            if (fromId.equals(peerDesktopId) && !isDesktopConnected) {
                isDesktopConnected = true;
                mainHandler.post(() -> listener.onConnectionStateChanged(isRelayConnected, true));
            }

            String type = payload.optString("t", "");
            String rid = payload.optString("rid", "");

            if ("approval.request".equals(type)) {
                if (rid == null || rid.isEmpty()) return;
                JSONObject body = payload.getJSONObject("body");
                JSONObject argsObj = body.optJSONObject("args");
                long remMs = body.optLong("remaining_ms", 120000L);
                long expMs = body.optLong("exp", System.currentTimeMillis() + remMs);
                ApprovalItem item = new ApprovalItem(
                        rid,
                        body.optString("tool", "run_command"),
                        body.optString("command", ""),
                        argsObj != null ? argsObj.toString() : "{}",
                        body.optString("cwd", ""),
                        body.optString("workspace", ""),
                        body.optString("conversation", ""),
                        remMs,
                        expMs,
                        body.optString("digest", "")
                );
                if (!item.digestMatches) {
                    Log.e(TAG, "Local digest mismatch on approval.request " + rid);
                    mainHandler.post(() -> listener.onActionError("Security Alert: approval digest mismatch on incoming request"));
                    return;
                }
                // Immediately send encrypted delivery receipt so desktop 8s pocket-timeout timer clears!
                sendApprovalReceipt(rid);
                mainHandler.post(() -> listener.onApprovalRequest(item));
            } else if ("approval.expired".equals(type) || "approval.cancel".equals(type)) {
                outbox.ack(rid);
                mainHandler.post(() -> listener.onApprovalExpired(rid));
            } else if ("approval.ack".equals(type)) {
                outbox.ack(rid);
                JSONObject body = payload.optJSONObject("body");
                String state = body != null ? body.optString("state", "accepted") : "accepted";
                mainHandler.post(() -> listener.onApprovalAck(rid, state));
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
            } else if ("laptop.event".equals(type)) {
                JSONObject body = payload.optJSONObject("body");
                if (body != null) {
                    mainHandler.post(() -> listener.onLaptopEvent(body));
                }
            } else if ("laptop.toast".equals(type)) {
                JSONObject body = payload.optJSONObject("body");
                if (body != null) {
                    mainHandler.post(() -> listener.onWindowsToast(body));
                }
            } else if ("capabilities.sync".equals(type)) {
                JSONObject body = payload.optJSONObject("body");
                JSONObject caps = body != null ? body.optJSONObject("capabilities") : null;
                if (caps != null) {
                    latestCapabilities = caps;
                    mainHandler.post(() -> listener.onCapabilitiesUpdated(caps));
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
                        sb.append("Hostname: ").append(s.optString("hostname", "Unknown")).append("\n");
                        if (bat != null && !bat.isNull("percentage")) {
                            sb.append("Battery: ").append(bat.optInt("percentage", 0)).append("% ");
                            sb.append(bat.optBoolean("isCharging", false) ? "(Charging)" : "(Discharging)").append("\n");
                        }
                        if (mem != null) {
                            sb.append("RAM: ").append(mem.optInt("usedMb")).append(" MB / ")
                              .append(mem.optInt("totalMb")).append(" MB (")
                              .append(mem.optInt("usedPct")).append("% used)\n");
                        }
                        sb.append("CPU Cores: ").append(s.optInt("cpuCount", 0));

                        mainHandler.post(() -> {
                            listener.onSystemStatsReceived(sb.toString());
                            listener.onSystemStatsData(s);
                            JSONObject caps = s.optJSONObject("capabilities");
                            if (caps != null) {
                                latestCapabilities = caps;
                                listener.onCapabilitiesUpdated(caps);
                            }
                        });
                    } else if (body.has("audit")) {
                        mainHandler.post(() -> listener.onAuditData(body));
                    } else if (body.has("policy")) {
                        JSONObject caps = body.optJSONObject("capabilities");
                        mainHandler.post(() -> {
                            if (caps != null) {
                                latestCapabilities = caps;
                                listener.onCapabilitiesUpdated(caps);
                            }
                            listener.onPolicyData(body);
                        });
                    } else if (body.has("volumePct")) {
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

    private boolean sendPeerEnvelope(String targetDesktop, String msgIdPrefix, JSONObject payloadObj, String cls, int ttlS, boolean noQueue) {
        WebSocket ws = this.webSocket;
        if (!isRelayConnected || ws == null || targetDesktop == null || targetDesktop.isEmpty()) {
            return false;
        }
        try {
            long seq = nextOutboundSeq();
            long nowMs = System.currentTimeMillis();
            JSONObject envelope = new JSONObject();
            envelope.put("msg_id", msgIdPrefix + "_" + nowMs + "_" + seq);
            envelope.put("from", deviceId);
            envelope.put("to", targetDesktop);
            envelope.put("seq", seq);
            envelope.put("class", cls);
            if (ttlS > 0) envelope.put("ttl_s", ttlS);
            if (noQueue) envelope.put("no_queue", true);

            if (Phase1Crypto.hasE2eeSessionKeys(context)) {
                byte[] kP2d = Phase1Crypto.loadOutboundP2dKey(context);
                envelope.put("v", 2);
                envelope.put("enc", Phase1Crypto.encryptEnvelopePayload(2, deviceId, targetDesktop, seq, cls, payloadObj, kP2d));
                Arrays.fill(kP2d, (byte) 0);
            } else {
                envelope.put("v", 1);
                envelope.put("payload", payloadObj);
            }
            return ws.send(envelope.toString());
        } catch (Exception e) {
            Log.e(TAG, "Failed sending peer envelope: " + e.getMessage());
            return false;
        }
    }

    private void sendApprovalReceipt(String rid) {
        if (rid == null || rid.isEmpty() || peerDesktopId == null || peerDesktopId.isEmpty()) return;
        try {
            JSONObject body = new JSONObject();
            body.put("state", "displayed");
            body.put("ts", System.currentTimeMillis());

            JSONObject payload = new JSONObject();
            payload.put("t", "approval.receipt");
            payload.put("rid", rid);
            payload.put("body", body);
            sendPeerEnvelope(peerDesktopId, "rcpt", payload, "control", 15, true);
        } catch (Exception ignored) {}
    }

    public JSONObject getLatestCapabilities() {
        return latestCapabilities;
    }

    public boolean sendSignedDecision(String rid, String decision, String digest, long expMs, String sigB64) {
        return sendSignedDecision(rid, decision, digest, expMs, sigB64, null);
    }

    public boolean sendSignedDecision(String rid, String decision, String digest, long expMs, String sigB64, JSONObject grantSpec) {
        if ("allow".equals(decision) && (sigB64 == null || sigB64.isEmpty() || digest == null || digest.isEmpty())) {
            mainHandler.post(() -> listener.onActionError("Unsigned Allow blocked by cryptographic policy"));
            return false;
        }
        String targetDesktop = peerDesktopId;
        if (targetDesktop == null || targetDesktop.isEmpty()) {
            mainHandler.post(() -> listener.onActionError("No paired desktop bound"));
            return false;
        }

        outbox.enqueue(rid, targetDesktop, decision, digest, expMs, sigB64);
        return transmitDecisionEntry(rid, targetDesktop, decision, digest, expMs, sigB64, grantSpec, "");
    }

    public boolean sendDecision(String rid, String decision) {
        return sendDecisionWithDenyRule(rid, decision, "");
    }

    public boolean sendDecisionWithDenyRule(String rid, String decision, String denyPattern) {
        if (!"deny".equals(decision)) {
            mainHandler.post(() -> listener.onActionError("Allow requires fresh Biometric CryptoObject signature"));
            return false;
        }
        String targetDesktop = peerDesktopId;
        if (targetDesktop == null || targetDesktop.isEmpty()) {
            mainHandler.post(() -> listener.onActionError("No paired desktop bound"));
            return false;
        }
        long expMs = System.currentTimeMillis() + 120000L;
        outbox.enqueue(rid, targetDesktop, "deny", "", expMs, "");
        return transmitDecisionEntry(rid, targetDesktop, "deny", "", expMs, "", null, denyPattern != null ? denyPattern : "");
    }

    private boolean transmitDecisionEntry(
            String rid,
            String targetDesktop,
            String decision,
            String digest,
            long expMs,
            String sigB64,
            JSONObject grantSpec,
            String denyPattern) {
        try {
            JSONObject payload = new JSONObject();
            payload.put("t", "approval.decision");
            payload.put("rid", rid);

            JSONObject body = new JSONObject();
            body.put("decision", decision);
            body.put("digest", digest != null ? digest : "");
            body.put("exp", expMs);
            body.put("sig", sigB64 != null ? sigB64 : "");
            if ("allow".equals(decision) && grantSpec != null) {
                body.put("grant", grantSpec);
            }
            if ("deny".equals(decision) && denyPattern != null && !denyPattern.trim().isEmpty()) {
                body.put("createDenyRule", true);
                body.put("denyPattern", denyPattern.trim());
            }
            body.put("ts", System.currentTimeMillis());
            payload.put("body", body);

            return sendPeerEnvelope(targetDesktop, "dec", payload, "interactive", 120, true);
        } catch (Exception e) {
            Log.e(TAG, "Failed to send decision: " + e.getMessage());
            return false;
        }
    }

    public void flushOutbox() {
        if (!isRelayConnected || webSocket == null) return;
        List<BridgeOutbox.OutboxEntry> pending = outbox.getPendingUnexpired();
        for (BridgeOutbox.OutboxEntry e : pending) {
            transmitDecisionEntry(e.rid, e.peerDesktopId, e.decision, e.digest, e.expMs, e.sigB64, null, "");
        }
    }

    public boolean requestAction(String actionName, JSONObject args) {
        if (!isRelayConnected || webSocket == null || peerDesktopId == null || peerDesktopId.isEmpty()) {
            mainHandler.post(() -> listener.onActionError("Not connected to paired desktop"));
            return false;
        }
        try {
            long nowMs = System.currentTimeMillis();
            JSONObject payload = new JSONObject();
            payload.put("t", "action.request");
            payload.put("rid", "act_" + nowMs + "_" + seqCounter.get());

            JSONObject body = new JSONObject();
            body.put("action", actionName);
            body.put("args", args != null ? args : new JSONObject());
            body.put("ts", nowMs);
            body.put("exp", nowMs + 30000L);
            payload.put("body", body);

            return sendPeerEnvelope(peerDesktopId, "act", payload, "interactive", 120, true);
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

    public void fetchAuditLog(int limit, String filter) {
        try {
            JSONObject args = new JSONObject();
            args.put("limit", limit);
            args.put("filter", filter != null ? filter : "");
            requestAction("get_audit_log", args);
        } catch (Exception ignored) {}
    }

    public void fetchPolicyState() {
        requestAction("get_policy", new JSONObject());
    }

    public void addDenyRule(String pattern, String matchType, String note) {
        try {
            JSONObject args = new JSONObject();
            args.put("pattern", pattern != null ? pattern : "");
            args.put("matchType", matchType != null ? matchType : "prefix");
            args.put("note", note != null ? note : "");
            requestAction("add_deny_rule", args);
        } catch (Exception ignored) {}
    }

    public void removeDenyRule(String id) {
        try {
            JSONObject args = new JSONObject();
            args.put("id", id != null ? id : "");
            requestAction("remove_deny_rule", args);
        } catch (Exception ignored) {}
    }

    public void revokeGrant(String id) {
        try {
            JSONObject args = new JSONObject();
            args.put("id", id != null ? id : "");
            requestAction("revoke_grant", args);
        } catch (Exception ignored) {}
    }

    private boolean sendStreamSignal(String payloadType, String stream, int fps, int maxWidth, int quality) {
        if (!isRelayConnected || webSocket == null || peerDesktopId == null || peerDesktopId.isEmpty()) {
            return false;
        }
        try {
            JSONObject body = new JSONObject();
            body.put("stream", "camera".equals(stream) ? "camera" : "screen");
            if (fps > 0) {
                body.put("fps", fps);
                body.put("maxWidth", maxWidth);
                body.put("quality", quality);
            }

            JSONObject payload = new JSONObject();
            payload.put("t", payloadType);
            payload.put("rid", "strm_" + System.currentTimeMillis() + "_" + seqCounter.get());
            payload.put("body", body);

            return sendPeerEnvelope(peerDesktopId, "strm", payload, "interactive", 15, true);
        } catch (Exception e) {
            Log.e(TAG, "Failed to send stream signal: " + e.getMessage());
            return false;
        }
    }

    public boolean startStream(String stream, int fps, int maxWidth, int quality) {
        return sendStreamSignal("stream.start", stream, fps, maxWidth, quality);
    }

    public boolean sendStreamHeartbeat(String stream) {
        return sendStreamSignal("stream.heartbeat", stream, 0, 0, 0);
    }

    public boolean stopStream(String stream) {
        return sendStreamSignal("stream.stop", stream, 0, 0, 0);
    }
}
