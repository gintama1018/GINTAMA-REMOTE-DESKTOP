package com.sonujangir.bridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.MediaScannerConnection;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.IBinder;
import android.provider.MediaStore;
import android.util.Log;
import android.webkit.MimeTypeMap;
import android.widget.Toast;
import androidx.core.app.NotificationCompat;
import androidx.core.content.FileProvider;
import org.json.JSONArray;
import org.json.JSONObject;

import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

public class BridgeService extends Service implements BridgeClient.BridgeEventListener {

    private static final String TAG = "BridgeService";
    public static final String CHANNEL_SERVICE_ID = "bridge_foreground_service";
    public static final String CHANNEL_CLIPBOARD_ID = "bridge_clipboard_channel";
    public static final int SERVICE_NOTIFICATION_ID = 9001;
    public static final int CLIPBOARD_NOTIFICATION_ID = 8888;
    private static final String PREF_TOAST_MIRROR = "mirror_pc_toasts";

    private static volatile BridgeService instance;
    private static volatile ServiceCallback pendingCallback;

    private BridgeClient bridgeClient;
    private final LocalMjpegServer mjpegServer = new LocalMjpegServer();
    private final Handler streamHandler = new Handler(Looper.getMainLooper());
    private final AtomicInteger screenFrameCount = new AtomicInteger(0);
    private final AtomicInteger cameraFrameCount = new AtomicInteger(0);
    private volatile boolean screenStreamActive = false;
    private volatile boolean cameraStreamActive = false;
    private int streamTickStep = 0;

    private final List<JSONObject> recentLaptopEvents = new ArrayList<>();
    private String pendingClipboardText = null;
    private final java.util.LinkedHashMap<String, ApprovalItem> pendingApprovals = new java.util.LinkedHashMap<>();
    private JSONObject pendingSentryAlert = null;
    private boolean isActivityVisible = false;
    private boolean lastIsRelayConnected = false;
    private boolean lastIsDesktopConnected = false;

    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback networkCallback;

    public interface ServiceCallback {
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
        void onStreamStats(String stream, int fps);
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

    private volatile ServiceCallback activityCallback;

    public static BridgeService getInstance() {
        return instance;
    }

    public static void setPendingCallback(ServiceCallback callback) {
        pendingCallback = callback;
        BridgeService svc = instance;
        if (svc != null && callback != null) {
            svc.setActivityCallback(callback);
        }
    }

    public BridgeClient getBridgeClient() {
        return bridgeClient;
    }

    public synchronized void setActivityCallback(ServiceCallback callback) {
        this.activityCallback = callback;
        if (callback == pendingCallback) {
            pendingCallback = null;
        }
    }

    public synchronized void clearActivityCallback(ServiceCallback callback) {
        if (this.activityCallback == callback) {
            this.activityCallback = null;
        }
        if (pendingCallback == callback) {
            pendingCallback = null;
        }
    }

    public void setActivityVisible(boolean visible) {
        this.isActivityVisible = visible;
        if (visible && pendingClipboardText != null) {
            copyToSystemClipboard(pendingClipboardText);
            pendingClipboardText = null;
        }
    }

    public String getPendingClipboardText() {
        return pendingClipboardText;
    }

    public ApprovalItem consumePendingApproval() {
        synchronized (pendingApprovals) {
            pruneExpiredApprovalsLocked();
            ApprovalItem latest = null;
            for (ApprovalItem it : pendingApprovals.values()) {
                latest = it;
            }
            return latest;
        }
    }

    public ApprovalItem getApprovalByRid(String rid) {
        if (rid == null || rid.isEmpty()) return null;
        synchronized (pendingApprovals) {
            pruneExpiredApprovalsLocked();
            return pendingApprovals.get(rid);
        }
    }

    public java.util.List<ApprovalItem> getPendingApprovalsSnapshot() {
        synchronized (pendingApprovals) {
            pruneExpiredApprovalsLocked();
            return new java.util.ArrayList<>(pendingApprovals.values());
        }
    }

    public void clearPendingApproval(String rid) {
        if (rid == null || rid.isEmpty()) return;
        synchronized (pendingApprovals) {
            pendingApprovals.remove(rid);
        }
    }

    private void pruneExpiredApprovalsLocked() {
        java.util.Iterator<java.util.Map.Entry<String, ApprovalItem>> it = pendingApprovals.entrySet().iterator();
        while (it.hasNext()) {
            ApprovalItem val = it.next().getValue();
            if (val == null || val.isExpired()) {
                it.remove();
            }
        }
    }

    public JSONObject consumePendingSentryAlert() {
        JSONObject alert = pendingSentryAlert;
        pendingSentryAlert = null;
        return alert;
    }

    public boolean isRelayConnected() {
        return bridgeClient != null && bridgeClient.isConnected();
    }

    public boolean isDesktopConnected() {
        return bridgeClient != null && bridgeClient.isDesktopConnected();
    }

    public boolean isToastMirrorEnabled() {
        SharedPreferences prefs = getSharedPreferences("bridge_prefs", MODE_PRIVATE);
        return prefs.getBoolean(PREF_TOAST_MIRROR, true);
    }

    public void setToastMirrorEnabled(boolean enabled) {
        getSharedPreferences("bridge_prefs", MODE_PRIVATE)
                .edit()
                .putBoolean(PREF_TOAST_MIRROR, enabled)
                .apply();
    }

    public String getRecentLaptopEventsJson() {
        synchronized (recentLaptopEvents) {
            JSONArray arr = new JSONArray();
            for (JSONObject obj : recentLaptopEvents) {
                arr.put(obj);
            }
            return arr.toString();
        }
    }

    private void recordRecentEvent(JSONObject ev) {
        if (ev == null) return;
        synchronized (recentLaptopEvents) {
            recentLaptopEvents.add(0, ev);
            while (recentLaptopEvents.size() > 25) {
                recentLaptopEvents.remove(recentLaptopEvents.size() - 1);
            }
        }
    }

    private final Runnable streamTicker = new Runnable() {
        @Override
        public void run() {
            if (!screenStreamActive && !cameraStreamActive) return;
            streamTickStep++;

            if (screenStreamActive) {
                int fps = screenFrameCount.getAndSet(0);
                if (activityCallback != null) activityCallback.onStreamStats("screen", fps);
            }
            if (cameraStreamActive) {
                int fps = cameraFrameCount.getAndSet(0);
                if (activityCallback != null) activityCallback.onStreamStats("camera", fps);
            }

            // Send stream lease heartbeat every 4 seconds so desktop stream never expires
            if (streamTickStep % 4 == 0 && bridgeClient != null) {
                if (screenStreamActive) bridgeClient.sendStreamHeartbeat("screen");
                if (cameraStreamActive) bridgeClient.sendStreamHeartbeat("camera");
            }
            streamHandler.postDelayed(this, 1000L);
        }
    };

    private void ensureTickerRunning() {
        streamHandler.removeCallbacks(streamTicker);
        if (screenStreamActive || cameraStreamActive) {
            streamHandler.postDelayed(streamTicker, 1000L);
        }
    }

    public String startLiveStream(String stream) {
        mjpegServer.start();
        boolean isCam = "camera".equals(stream);
        String name = isCam ? "camera" : "screen";
        int streamType = isCam ? LocalMjpegServer.STREAM_CAMERA : LocalMjpegServer.STREAM_SCREEN;

        if (isCam) {
            cameraStreamActive = true;
            cameraFrameCount.set(0);
        } else {
            screenStreamActive = true;
            screenFrameCount.set(0);
        }
        mjpegServer.clearChannel(streamType);
        ensureTickerRunning();

        if (bridgeClient != null) {
            int fps = isCam ? 15 : 14;
            int maxWidth = isCam ? 640 : 960;
            int quality = isCam ? 55 : 50;
            bridgeClient.startStream(name, fps, maxWidth, quality);
        }
        return mjpegServer.getStreamUrl(streamType);
    }

    public void stopLiveStream(String stream) {
        boolean isCam = "camera".equals(stream);
        String name = isCam ? "camera" : "screen";
        if (isCam) {
            cameraStreamActive = false;
            cameraFrameCount.set(0);
        } else {
            screenStreamActive = false;
            screenFrameCount.set(0);
        }
        ensureTickerRunning();
        if (bridgeClient != null) {
            bridgeClient.stopStream(name);
        }
    }

    public void stopAllStreams() {
        if (screenStreamActive) stopLiveStream("screen");
        if (cameraStreamActive) stopLiveStream("camera");
    }

    public String getStreamUrl(String stream) {
        mjpegServer.start();
        int streamType = "camera".equals(stream) ? LocalMjpegServer.STREAM_CAMERA : LocalMjpegServer.STREAM_SCREEN;
        return mjpegServer.getStreamUrl(streamType);
    }

    public String getLatestStreamSnapshotBase64(String stream) {
        int streamType = "camera".equals(stream) ? LocalMjpegServer.STREAM_CAMERA : LocalMjpegServer.STREAM_SCREEN;
        byte[] raw = mjpegServer.getLatestFrame(streamType);
        if (raw == null || raw.length == 0) return "";
        return Base64.encodeToString(raw, Base64.NO_WRAP);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        BridgeCrashRecorder.install(this);
        instance = this;
        if (pendingCallback != null) {
            this.activityCallback = pendingCallback;
        }
        mjpegServer.start();

        try {
            createChannels();
            Notification notif = buildForegroundNotification("Connecting to relay...");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(SERVICE_NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(SERVICE_NOTIFICATION_ID, notif);
            }
        } catch (Throwable t) {
            Log.e(TAG, "startForeground error: " + t.getMessage(), t);
        }

        try {
            SharedPreferences prefs = getSharedPreferences("bridge_prefs", MODE_PRIVATE);
            // Scrub any legacy stored PIN from earlier versions
            if (prefs.contains("saved_pin")) {
                prefs.edit().remove("saved_pin").apply();
            }
            String currentHost = prefs.getString("relay_host", "");
            String authToken = prefs.getString("relay_auth_token", "");
            String peerId = prefs.getString("paired_desktop_id", prefs.getString("peer_desktop_id", ""));
            if ("dev_laptop_01".equals(peerId)) peerId = "";

            bridgeClient = new BridgeClient(this, this);
            bridgeClient.setRelayHost(currentHost);
            bridgeClient.setAuthToken(authToken);
            if (!peerId.isEmpty()) {
                bridgeClient.setDeviceIds(null, peerId);
            }
            ApprovalActionReceiver.bridgeClientInstance = bridgeClient;
            if (!currentHost.isEmpty()) {
                bridgeClient.connect();
            }
        } catch (Throwable t) {
            Log.e(TAG, "BridgeClient init error: " + t.getMessage(), t);
        }

        registerNetworkWatcher();
        BridgeWatchdogWorker.schedulePeriodic(this);
    }

    private void registerNetworkWatcher() {
        try {
            connectivityManager = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (connectivityManager == null) return;

            NetworkRequest req = new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();

            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    Log.d(TAG, "Network available -> checking relay connection");
                    if (bridgeClient != null) {
                        bridgeClient.reconnectIfNeeded();
                    }
                }

                @Override
                public void onLost(Network network) {
                    Log.d(TAG, "Network lost");
                }
            };
            connectivityManager.registerNetworkCallback(req, networkCallback);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to register network callback: " + t.getMessage());
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            String act = intent.getAction();
            if ("ACTION_LOCK_PC".equals(act)) {
                if (bridgeClient != null) bridgeClient.lockLaptop();
                int cancelNotifId = intent.getIntExtra("cancel_notif_id", -1);
                if (cancelNotifId > 0) {
                    NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                    if (nm != null) nm.cancel(cancelNotifId);
                }
                Toast.makeText(this, "Locking PC...", Toast.LENGTH_SHORT).show();
            } else if ("ACTION_COPY_CLIPBOARD".equals(act)) {
                String text = intent.getStringExtra("text");
                if (text != null) {
                    copyToSystemClipboard(text);
                    Toast.makeText(this, "📋 Copied to Phone Clipboard!", Toast.LENGTH_SHORT).show();
                }
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.cancel(CLIPBOARD_NOTIFICATION_ID);
            }
        }
        return START_STICKY;
    }

    private void createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm == null) return;

            NotificationChannel serviceChannel = new NotificationChannel(
                    CHANNEL_SERVICE_ID,
                    "Bridge Background Service",
                    NotificationManager.IMPORTANCE_LOW
            );
            serviceChannel.setDescription("Keeps Bridge Remote connected 24/7 in background");
            serviceChannel.setShowBadge(false);
            nm.createNotificationChannel(serviceChannel);

            NotificationChannel clipChannel = new NotificationChannel(
                    CHANNEL_CLIPBOARD_ID,
                    "PC Clipboard Sync Alerts",
                    NotificationManager.IMPORTANCE_HIGH
            );
            clipChannel.setDescription("Alerts when new text is copied from PC");
            clipChannel.enableVibration(true);
            clipChannel.setVibrationPattern(new long[]{0, 150});
            nm.createNotificationChannel(clipChannel);
        }
    }

    private Notification buildForegroundNotification(String status) {
        Intent launchIntent = new Intent(this, MainActivity.class);
        launchIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, launchIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        return new NotificationCompat.Builder(this, CHANNEL_SERVICE_ID)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("Bridge Remote")
                .setContentText(status)
                .setOngoing(true)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(pi)
                .build();
    }

    private void updateServiceNotification(String status) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(SERVICE_NOTIFICATION_ID, buildForegroundNotification(status));
            }
        } catch (Throwable ignored) {}
    }

    private void copyToSystemClipboard(String text) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                ClipData clip = ClipData.newPlainText("PC Clipboard", text);
                cm.setPrimaryClip(clip);
            }
        } catch (Exception ignored) {}
    }

    private void showClipboardNotification(String text) {
        try {
            Intent copyIntent = new Intent(this, BridgeService.class);
            copyIntent.setAction("ACTION_COPY_CLIPBOARD");
            copyIntent.putExtra("text", text);
            PendingIntent copyPi = PendingIntent.getService(
                    this, CLIPBOARD_NOTIFICATION_ID, copyIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
            );

            Intent openIntent = new Intent(this, MainActivity.class);
            openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent openPi = PendingIntent.getActivity(
                    this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
            );

            String preview = text.length() > 60 ? text.substring(0, 60) + "..." : text;
            Notification publicNotif = new NotificationCompat.Builder(this, CHANNEL_CLIPBOARD_ID)
                    .setSmallIcon(android.R.drawable.stat_notify_sync)
                    .setContentTitle("PC Clipboard Updated")
                    .setContentText("Unlock phone to view or copy")
                    .build();

            NotificationCompat.Builder b = new NotificationCompat.Builder(this, CHANNEL_CLIPBOARD_ID)
                    .setSmallIcon(android.R.drawable.stat_notify_sync)
                    .setContentTitle("Copied from PC")
                    .setContentText(preview)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                    .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                    .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    .setPublicVersion(publicNotif)
                    .setAutoCancel(true)
                    .setContentIntent(openPi)
                    .addAction(android.R.drawable.ic_menu_save, "Copy to Phone", copyPi);

            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(CLIPBOARD_NOTIFICATION_ID, b.build());
            }
        } catch (Throwable ignored) {}
    }

    // BridgeEventListener Callbacks
    @Override
    public void onConnectionStateChanged(boolean isRelayConnected, boolean isDesktopConnected) {
        this.lastIsRelayConnected = isRelayConnected;
        this.lastIsDesktopConnected = isDesktopConnected;
        String statusText;
        if (isRelayConnected && isDesktopConnected) {
            String peer = bridgeClient != null ? bridgeClient.getPeerDesktopId() : "workstation";
            statusText = "Connected to " + peer;
        } else if (isRelayConnected) {
            statusText = "Relay Online • Waiting for Laptop";
        } else {
            statusText = "Reconnecting to Relay...";
        }
        updateServiceNotification(statusText);
        if (!isRelayConnected || !isDesktopConnected) {
            screenStreamActive = false;
            cameraStreamActive = false;
            ensureTickerRunning();
        }
        if (activityCallback != null) {
            activityCallback.onConnectionStateChanged(isRelayConnected, isDesktopConnected);
        }
    }

    @Override
    public void onApprovalRequest(ApprovalItem item) {
        if (item != null && item.rid != null) {
            synchronized (pendingApprovals) {
                pruneExpiredApprovalsLocked();
                pendingApprovals.put(item.rid, item);
            }
        }
        NotificationHelper.showApprovalNotification(this, item);
        ServiceCallback cb = this.activityCallback;
        if (cb != null) {
            cb.onApprovalRequest(item);
        }
    }

    @Override
    public void onApprovalExpired(String rid) {
        clearPendingApproval(rid);
        NotificationHelper.cancelNotification(this, rid);
        if (activityCallback != null) {
            activityCallback.onApprovalExpired(rid);
        }
    }

    @Override
    public void onAppsListReceived(List<AppItem> apps) {
        if (activityCallback != null) {
            activityCallback.onAppsListReceived(apps);
        }
    }

    @Override
    public void onSystemStatsReceived(String statsText) {
        if (activityCallback != null) {
            activityCallback.onSystemStatsReceived(statsText);
        }
    }

    @Override
    public void onSystemStatsData(JSONObject statsJson) {
        if (activityCallback != null) {
            activityCallback.onSystemStatsData(statsJson);
        }
    }

    @Override
    public void onScreenshotReceived(byte[] imageBytes) {
        if (activityCallback != null) {
            activityCallback.onScreenshotReceived(imageBytes);
        }
    }

    @Override
    public void onClipboardReceived(String text) {
        if (text == null || text.isEmpty()) return;

        if (isActivityVisible) {
            copyToSystemClipboard(text);
        } else {
            pendingClipboardText = text;
            showClipboardNotification(text);
        }

        if (activityCallback != null) {
            activityCallback.onClipboardReceived(text);
        }
    }

    @Override
    public void onFileTransferComplete(String filename, boolean success, String message) {
        Toast.makeText(this, (success ? "✅ " : "❌ ") + message, Toast.LENGTH_SHORT).show();
        if (activityCallback != null) {
            activityCallback.onFileTransferComplete(filename, success, message);
        }
    }

    @Override
    public void onPcFilesListReceived(JSONArray files) {
        if (activityCallback != null) {
            activityCallback.onPcFilesListReceived(files);
        }
    }

    private String sanitizeDownloadFilename(String rawName) {
        String name = (rawName != null ? rawName.trim() : "");
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) name = name.substring(slash + 1);
        name = name.replaceAll("[^a-zA-Z0-9._ -]", "_");
        while (name.startsWith(".")) name = name.substring(1);
        if (name.isEmpty() || ".".equals(name) || "..".equals(name)) {
            name = "pc_file_" + System.currentTimeMillis();
        }
        return name.length() > 100 ? name.substring(0, 100) : name;
    }

    private String resolveMimeType(String filename) {
        String mimeType = "application/octet-stream";
        int idx = filename.lastIndexOf('.');
        if (idx >= 0) {
            String ext = filename.substring(idx + 1).toLowerCase();
            if ("apk".equals(ext) || "exe".equals(ext) || "bat".equals(ext) || "cmd".equals(ext)) {
                return "application/octet-stream";
            }
            String found = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            if (found != null) mimeType = found;
        }
        return mimeType;
    }

    @Override
    public void onFileDownloadedFromPc(String rawFilename, byte[] fileBytes) {
        String filename = sanitizeDownloadFilename(rawFilename);
        Uri openUri = null;
        String mimeType = resolveMimeType(filename);

        // On Android 10+ (Q+), write once cleanly into public Downloads/BridgeRemote via MediaStore
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                ContentResolver resolver = getContentResolver();
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, filename);
                values.put(MediaStore.Downloads.MIME_TYPE, mimeType);
                values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/BridgeRemote");
                values.put(MediaStore.Downloads.IS_PENDING, 1);

                Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (uri != null) {
                    try (OutputStream os = resolver.openOutputStream(uri)) {
                        if (os != null) {
                            os.write(fileBytes);
                            os.flush();
                        }
                    }
                    values.clear();
                    values.put(MediaStore.Downloads.IS_PENDING, 0);
                    resolver.update(uri, values, null, null);
                    openUri = uri;
                }
            } catch (Exception e) {
                Log.e(TAG, "MediaStore save failed: " + e.getMessage());
                openUri = null;
            }
        }

        // Legacy Android (<10) OR MediaStore fallback: save via File + FileProvider
        if (openUri == null) {
            File savedFile = null;
            try {
                File baseDir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                if (baseDir != null) {
                    if (!baseDir.exists()) baseDir.mkdirs();
                    savedFile = new File(baseDir, filename);
                    try (FileOutputStream fos = new FileOutputStream(savedFile)) {
                        fos.write(fileBytes);
                        fos.flush();
                    }
                    MediaScannerConnection.scanFile(this, new String[]{savedFile.getAbsolutePath()}, new String[]{mimeType}, null);
                    openUri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", savedFile);
                }
            } catch (Exception e) {
                Log.e(TAG, "Fallback file save failed: " + e.getMessage());
            }
        }

        NotificationHelper.showFileReceivedNotification(this, filename, openUri, fileBytes.length);

        if (openUri != null) {
            Toast.makeText(this, "📥 Saved " + filename + " to Downloads/BridgeRemote", Toast.LENGTH_LONG).show();
        } else {
            Toast.makeText(this, "Failed to save " + filename + " to storage", Toast.LENGTH_LONG).show();
        }

        if (activityCallback != null) {
            activityCallback.onFileDownloadedFromPc(filename, fileBytes);
        }
    }

    @Override
    public void onActionSuccess(String message) {
        if (activityCallback != null) {
            activityCallback.onActionSuccess(message);
        }
    }

    @Override
    public void onActionError(String errorMessage) {
        Toast.makeText(this, "⚠️ " + errorMessage, Toast.LENGTH_SHORT).show();
        if (activityCallback != null) {
            activityCallback.onActionError(errorMessage);
        }
    }

    @Override
    public void onSentryAlert(JSONObject alertData) {
        this.pendingSentryAlert = alertData;
        try {
            android.os.Vibrator v = (android.os.Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v.vibrate(android.os.VibrationEffect.createWaveform(new long[]{0, 500, 200, 500, 200, 800}, -1));
                } else {
                    v.vibrate(new long[]{0, 500, 200, 500, 200, 800}, -1);
                }
            }
            NotificationHelper.showSentryAlertNotification(this, alertData);
        } catch (Throwable ignored) {}

        if (activityCallback != null) {
            activityCallback.onSentryAlert(alertData);
        }
    }

    @Override
    public void onCamPeekReceived(byte[] imageBytes) {
        if (activityCallback != null) {
            activityCallback.onCamPeekReceived(imageBytes);
        }
    }

    @Override
    public void onSentryStateChanged(boolean armed, String message) {
        if (activityCallback != null) {
            activityCallback.onSentryStateChanged(armed, message);
        }
    }

    @Override
    public void onStreamFrame(int streamType, byte[] jpegBytes) {
        mjpegServer.pushFrame(streamType, jpegBytes);
        if (streamType == LocalMjpegServer.STREAM_CAMERA) {
            cameraFrameCount.incrementAndGet();
        } else {
            screenFrameCount.incrementAndGet();
        }
        if (activityCallback != null) {
            activityCallback.onStreamFrame(streamType, jpegBytes);
        }
    }

    @Override
    public void onLaptopEvent(JSONObject eventData) {
        try {
            JSONObject evCopy = new JSONObject(eventData.toString());
            evCopy.put("source", "laptop");
            recordRecentEvent(evCopy);
        } catch (Throwable ignored) {}

        try {
            NotificationHelper.showLaptopAlertNotification(this, eventData);
        } catch (Throwable ignored) {}

        if (activityCallback != null) {
            activityCallback.onLaptopEvent(eventData);
        }
    }

    @Override
    public void onWindowsToast(JSONObject toastData) {
        try {
            JSONObject copy = new JSONObject(toastData.toString());
            copy.put("kind", "windows_toast");
            copy.put("title", toastData.optString("app", "Windows") + ": " + toastData.optString("title", ""));
            recordRecentEvent(copy);
        } catch (Throwable ignored) {}

        if (isToastMirrorEnabled()) {
            try {
                NotificationHelper.showWindowsToastNotification(this, toastData);
            } catch (Throwable ignored) {}
        }

        if (activityCallback != null) {
            activityCallback.onWindowsToast(toastData);
        }
    }

    @Override
    public void onApprovalAck(String rid, String state) {
        clearPendingApproval(rid);
        NotificationHelper.cancelNotification(this, rid);
        if ("expired".equals(state)) {
            Toast.makeText(this, "Approval expired before desktop processed it", Toast.LENGTH_SHORT).show();
        } else if ("unknown".equals(state)) {
            Toast.makeText(this, "Desktop no longer has pending request", Toast.LENGTH_SHORT).show();
        } else if ("bad_sig".equals(state) || "digest_mismatch".equals(state) || "replay_seq".equals(state) || "invalid".equals(state)) {
            Toast.makeText(this, "Rejected by desktop security check: " + state, Toast.LENGTH_LONG).show();
        }
        if (activityCallback != null) {
            activityCallback.onApprovalAck(rid, state);
        }
    }

    @Override
    public void onPairingSasReady(String ticket, String desktopId, String desktopName, String desktopPubPem, String sasCode) {
        if (activityCallback != null) {
            activityCallback.onPairingSasReady(ticket, desktopId, desktopName, desktopPubPem, sasCode);
        }
    }

    @Override
    public void onPairingBound(String desktopId, String desktopName, String desktopPubPem) {
        updateServiceNotification("Paired with " + (desktopName != null && !desktopName.isEmpty() ? desktopName : desktopId));
        if (activityCallback != null) {
            activityCallback.onPairingBound(desktopId, desktopName, desktopPubPem);
        }
    }

    @Override
    public void onPairingError(String errorMessage) {
        Toast.makeText(this, errorMessage, Toast.LENGTH_LONG).show();
        if (activityCallback != null) {
            activityCallback.onPairingError(errorMessage);
        }
    }

    @Override
    public void onPairingRevoked(String peerId) {
        synchronized (pendingApprovals) {
            pendingApprovals.clear();
        }
        updateServiceNotification("Pairing revoked • Scan QR to pair");
        if (activityCallback != null) {
            activityCallback.onPairingRevoked(peerId);
        }
    }

    @Override
    public void onCapabilitiesUpdated(JSONObject capabilitiesJson) {
        if (activityCallback != null) {
            activityCallback.onCapabilitiesUpdated(capabilitiesJson);
        }
    }

    @Override
    public void onAuditData(JSONObject auditData) {
        if (activityCallback != null) {
            activityCallback.onAuditData(auditData);
        }
    }

    @Override
    public void onPolicyData(JSONObject policyData) {
        if (activityCallback != null) {
            activityCallback.onPolicyData(policyData);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        // Android 15 (API 35) limits cumulative dataSync FGS runtime (~6h / 24h)
        Log.w(TAG, "Foreground service timeout reached (type=" + fgsType + "); releasing cleanly");
        NotificationHelper.showResumePromptNotification(this);
        stopSelf(startId);
    }

    @Override
    public void onDestroy() {
        streamHandler.removeCallbacks(streamTicker);
        stopAllStreams();
        mjpegServer.stop();
        try {
            if (connectivityManager != null && networkCallback != null) {
                connectivityManager.unregisterNetworkCallback(networkCallback);
            }
        } catch (Throwable ignored) {}

        if (bridgeClient != null) {
            bridgeClient.disconnect();
        }
        instance = null;
        super.onDestroy();
    }
}
