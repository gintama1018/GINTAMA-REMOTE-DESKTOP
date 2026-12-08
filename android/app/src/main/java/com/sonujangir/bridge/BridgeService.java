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

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.List;

public class BridgeService extends Service implements BridgeClient.BridgeEventListener {

    private static final String TAG = "BridgeService";
    public static final String CHANNEL_SERVICE_ID = "bridge_foreground_service";
    public static final String CHANNEL_CLIPBOARD_ID = "bridge_clipboard_channel";
    public static final int SERVICE_NOTIFICATION_ID = 9001;
    public static final int CLIPBOARD_NOTIFICATION_ID = 8888;

    private static volatile BridgeService instance;
    private static volatile ServiceCallback pendingCallback;

    private BridgeClient bridgeClient;
    private String pendingClipboardText = null;
    private ApprovalItem pendingApprovalItem = null;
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
    }

    private ServiceCallback activityCallback;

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
        ApprovalItem item = pendingApprovalItem;
        pendingApprovalItem = null;
        return item;
    }

    public void clearPendingApproval(String rid) {
        if (pendingApprovalItem != null && rid != null && rid.equals(pendingApprovalItem.rid)) {
            pendingApprovalItem = null;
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

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        if (pendingCallback != null) {
            this.activityCallback = pendingCallback;
        }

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
            String currentHost = prefs.getString("relay_host", "gintama-remote-desktop.onrender.com");

            bridgeClient = new BridgeClient(this);
            bridgeClient.setRelayHost(currentHost);
            ApprovalActionReceiver.bridgeClientInstance = bridgeClient;
            bridgeClient.connect();
        } catch (Throwable t) {
            Log.e(TAG, "BridgeClient init error: " + t.getMessage(), t);
        }

        registerNetworkWatcher();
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
                Toast.makeText(this, "🔒 Locking PC...", Toast.LENGTH_SHORT).show();
            } else if ("ACTION_SCREENSHOT".equals(act)) {
                if (bridgeClient != null) bridgeClient.captureScreenshot();
                Toast.makeText(this, "📸 Capturing PC screen...", Toast.LENGTH_SHORT).show();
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

        Intent lockIntent = new Intent(this, BridgeService.class);
        lockIntent.setAction("ACTION_LOCK_PC");
        PendingIntent lockPi = PendingIntent.getService(
                this, 1, lockIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        Intent shotIntent = new Intent(this, BridgeService.class);
        shotIntent.setAction("ACTION_SCREENSHOT");
        PendingIntent shotPi = PendingIntent.getService(
                this, 2, shotIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        return new NotificationCompat.Builder(this, CHANNEL_SERVICE_ID)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("Bridge Remote • 24/7 Background Sync")
                .setContentText(status)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(pi)
                .addAction(android.R.drawable.ic_lock_power_off, "Lock PC", lockPi)
                .addAction(android.R.drawable.ic_menu_camera, "Screenshot", shotPi)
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

            NotificationCompat.Builder b = new NotificationCompat.Builder(this, CHANNEL_CLIPBOARD_ID)
                    .setSmallIcon(android.R.drawable.stat_notify_sync)
                    .setContentTitle("📋 Copied from PC")
                    .setContentText(preview)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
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
            statusText = "Connected to Laptop (dev_laptop_01)";
        } else if (isRelayConnected) {
            statusText = "Relay Online • Waiting for Laptop";
        } else {
            statusText = "Reconnecting to Relay...";
        }
        updateServiceNotification(statusText);
        if (activityCallback != null) {
            activityCallback.onConnectionStateChanged(isRelayConnected, isDesktopConnected);
        }
    }

    @Override
    public void onApprovalRequest(ApprovalItem item) {
        this.pendingApprovalItem = item;
        NotificationHelper.showApprovalNotification(this, item);
        if (activityCallback != null) {
            activityCallback.onApprovalRequest(item);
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

    private String resolveMimeType(String filename) {
        String mimeType = "application/octet-stream";
        int idx = filename.lastIndexOf('.');
        if (idx >= 0) {
            String ext = filename.substring(idx + 1).toLowerCase();
            if ("apk".equals(ext)) return "application/vnd.android.package-archive";
            String found = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            if (found != null) mimeType = found;
        }
        return mimeType;
    }

    @Override
    public void onFileDownloadedFromPc(String filename, byte[] fileBytes) {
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
                File baseDir = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                        ? getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                        : new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "BridgeRemote");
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
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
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
