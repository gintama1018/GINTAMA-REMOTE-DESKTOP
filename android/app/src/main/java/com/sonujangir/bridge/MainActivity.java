package com.sonujangir.bridge;

import android.security.keystore.KeyPermanentlyInvalidatedException;
import com.google.mlkit.vision.barcode.common.Barcode;
import com.google.mlkit.vision.codescanner.GmsBarcodeScanner;
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions;
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning;
import java.security.Signature;

import android.annotation.SuppressLint;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Base64;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import androidx.appcompat.app.AppCompatActivity;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.core.content.ContextCompat;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.Executor;

public class MainActivity extends AppCompatActivity
        implements BridgeClient.BridgeEventListener, BridgeService.ServiceCallback {

    private WebView webView;
    private boolean pageLoaded = false;
    private ApprovalItem queuedIntentApproval = null;
    private boolean queuedSentryOpen = false;
    private boolean queuedCamStreamOpen = false;
    private String currentHost = "";

    private BridgeClient getActiveClient() {
        if (BridgeService.getInstance() != null) {
            return BridgeService.getInstance().getBridgeClient();
        }
        return null;
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        requestNotificationPermission();

        SharedPreferences prefs = getSharedPreferences("bridge_prefs", MODE_PRIVATE);
        currentHost = prefs.getString("relay_host", "");

        // Register pending callback BEFORE starting BridgeService so no events are
        // missed and no duplicate WS opens
        BridgeService.setPendingCallback(this);

        setupWebView();

        // Start 24/7 Persistent Background Service (sole WebSocket owner)
        try {
            Intent serviceIntent = new Intent(this, BridgeService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent);
            } else {
                startService(serviceIntent);
            }
        } catch (Throwable t) {
            Log.e("MainActivity", "Service start error: " + t.getMessage());
        }

        if (BridgeService.getInstance() != null) {
            BridgeService.getInstance().setActivityCallback(this);
            BridgeService.getInstance().setActivityVisible(true);
        }

        handleNotificationIntent(getIntent());
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (BridgeService.getInstance() != null) {
            BridgeService.getInstance().setActivityCallback(this);
            BridgeService.getInstance().setActivityVisible(true);
            BridgeClient client = getActiveClient();
            if (client != null) {
                client.reconnectIfNeeded();
                onConnectionStateChanged(client.isConnected(), client.isDesktopConnected());
            }
        } else {
            BridgeService.setPendingCallback(this);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (BridgeService.getInstance() != null) {
            BridgeService.getInstance().setActivityVisible(false);
            BridgeService.getInstance().stopAllStreams();
        }
        if (webView != null && pageLoaded) {
            webView.evaluateJavascript("if(window.onStreamsPausedByApp) window.onStreamsPausedByApp();", null);
        }
    }

    @Override
    protected void onDestroy() {
        if (BridgeService.getInstance() != null) {
            BridgeService.getInstance().stopAllStreams();
            BridgeService.getInstance().clearActivityCallback(this);
        }
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleNotificationIntent(intent);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void setupWebView() {
        webView = findViewById(R.id.webView);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest request) {
                android.net.Uri u = request != null ? request.getUrl() : null;
                if (u != null && "file".equals(u.getScheme()) && u.toString().startsWith("file:///android_asset/")) {
                    return false;
                }
                return true; // Block unexpected navigation out of app shell
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                pageLoaded = true;
                BridgeClient client = getActiveClient();
                boolean relayConn = (client != null && client.isConnected());
                boolean desktopConn = (client != null && client.isDesktopConnected());
                Log.d("MainActivity", "onPageFinished: relay=" + relayConn + ", desktop=" + desktopConn);
                webView.evaluateJavascript(
                        "if(window.onConnectionState) window.onConnectionState(" + relayConn + ", " + desktopConn
                                + ");",
                        null);
                flushQueuedUiEvents();
            }
        });
        webView.setWebChromeClient(new WebChromeClient());
        webView.addJavascriptInterface(new AndroidBridge(), "Android");

        webView.loadUrl("file:///android_asset/www/index.html");
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(
                    android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[] { android.Manifest.permission.POST_NOTIFICATIONS }, 101);
            }
        }
    }

    private void handleNotificationIntent(Intent intent) {
        if (intent == null)
            return;

        if (intent.hasExtra("open_rid")) {
            String rid = intent.getStringExtra("open_rid");
            String tool = intent.getStringExtra("tool");
            String command = intent.getStringExtra("command");
            String cwd = intent.getStringExtra("cwd");
            ApprovalItem svcItem = BridgeService.getInstance() != null
                    ? BridgeService.getInstance().getApprovalByRid(rid)
                    : null;
            ApprovalItem item = svcItem != null ? svcItem : new ApprovalItem(rid, tool, command, cwd, "", "", 120000);
            queuedIntentApproval = item;
            if (pageLoaded) {
                flushQueuedUiEvents();
            }
        }

        if (intent.getBooleanExtra("sentry_alert", false)) {
            queuedSentryOpen = true;
            if (pageLoaded) {
                flushQueuedUiEvents();
            }
        }

        if (intent.getBooleanExtra("open_cam_stream", false)) {
            queuedCamStreamOpen = true;
            if (pageLoaded) {
                flushQueuedUiEvents();
            }
        }
    }

    private void flushQueuedUiEvents() {
        if (!pageLoaded || webView == null)
            return;

        ApprovalItem itemToDeliver = queuedIntentApproval;
        queuedIntentApproval = null;
        if (itemToDeliver == null && BridgeService.getInstance() != null) {
            itemToDeliver = BridgeService.getInstance().consumePendingApproval();
        }
        if (itemToDeliver != null) {
            deliverApprovalToWebView(itemToDeliver);
        }

        JSONObject sentryAlert = null;
        if (BridgeService.getInstance() != null) {
            sentryAlert = BridgeService.getInstance().consumePendingSentryAlert();
        }
        if (sentryAlert != null) {
            queuedSentryOpen = false;
            deliverSentryAlertToWebView(sentryAlert);
        } else if (queuedSentryOpen) {
            queuedSentryOpen = false;
        }

        if (queuedCamStreamOpen) {
            queuedCamStreamOpen = false;
            runOnUiThread(() -> {
                if (webView != null) {
                    webView.evaluateJavascript("if(window.openStealthCamFromIntent) window.openStealthCamFromIntent();",
                            null);
                }
            });
        }
    }

    private JSONObject buildRiskJson(ApprovalItem item) {
        JSONObject riskJson = new JSONObject();
        try {
            CommandRiskClassifier.RiskResult r = item != null ? item.risk : null;
            riskJson.put("level", r != null ? r.level : "low");
            riskJson.put("score", r != null ? r.score : 10);
            riskJson.put("outsideWorkspace", r != null && r.outsideWorkspace);
            riskJson.put("grantEligible", r != null && r.grantEligible);
            riskJson.put("grantPrefix", r != null ? r.grantPrefix : "");
            JSONArray reasons = new JSONArray();
            if (r != null) {
                for (String s : r.reasons) reasons.put(s);
            }
            riskJson.put("reasons", reasons);
            JSONArray highlights = new JSONArray();
            if (r != null) {
                for (String s : r.highlights) highlights.put(s);
            }
            riskJson.put("highlights", highlights);
        } catch (Exception ignored) {
        }
        return riskJson;
    }

    private void deliverApprovalToWebView(ApprovalItem item) {
        runOnUiThread(() -> {
            try {
                if (webView == null)
                    return;
                int qCount = BridgeService.getInstance() != null
                        ? BridgeService.getInstance().getPendingApprovalsSnapshot().size()
                        : 1;
                JSONObject json = new JSONObject();
                json.put("rid", item.rid);
                json.put("tool", item.tool);
                json.put("command", item.command);
                json.put("cwd", item.cwd);
                json.put("workspace", item.workspace);
                json.put("digest", item.localDigest);
                json.put("remaining_ms", item.getCurrentRemainingMs());
                json.put("exp", item.expMs);
                json.put("queueCount", qCount);
                json.put("risk", buildRiskJson(item));
                try {
                    json.put("args", new JSONObject(item.argsJson));
                } catch (Exception ignored) {
                    json.put("args", new JSONObject());
                }
                webView.evaluateJavascript(
                        "if(window.onApprovalRequest) window.onApprovalRequest(" + json.toString() + ");",
                        null);
            } catch (Exception ignored) {
            }
        });
    }

    private void deliverSentryAlertToWebView(JSONObject alertData) {
        runOnUiThread(() -> {
            if (webView != null && alertData != null) {
                webView.evaluateJavascript(
                        "if(window.onSentryAlert) window.onSentryAlert(" + alertData.toString() + ");",
                        null);
            }
        });
    }

    // ==========================================
    // BridgeClient Callbacks (Forwarded from BridgeService)
    // ==========================================
    @Override
    public void onConnectionStateChanged(boolean isRelayConnected, boolean isDesktopConnected) {
        runOnUiThread(() -> {
            if (webView != null && pageLoaded) {
                webView.evaluateJavascript(
                        "if(window.onConnectionState) window.onConnectionState(" + isRelayConnected + ", "
                                + isDesktopConnected + ");",
                        null);
            }
        });
    }

    @Override
    public void onApprovalRequest(ApprovalItem item) {
        if (pageLoaded) {
            deliverApprovalToWebView(item);
        } else {
            queuedIntentApproval = item;
        }
    }

    @Override
    public void onApprovalExpired(String rid) {
        runOnUiThread(() -> {
            NotificationHelper.cancelNotification(this, rid);
            if (webView != null && pageLoaded) {
                webView.evaluateJavascript(
                        "if(window.onApprovalExpired) window.onApprovalExpired(" + JSONObject.quote(rid) + ");",
                        null);
            }
        });
    }

    @Override
    public void onAppsListReceived(List<AppItem> apps) {
        runOnUiThread(() -> {
            try {
                JSONArray array = new JSONArray();
                for (AppItem app : apps) {
                    JSONObject obj = new JSONObject();
                    obj.put("pid", app.pid);
                    obj.put("name", app.name);
                    obj.put("memory", app.memoryMb + " MB");
                    array.put(obj);
                }
                if (webView != null) {
                    webView.evaluateJavascript("if(window.onAppsList) window.onAppsList(" + array.toString() + ");",
                            null);
                }
            } catch (Exception ignored) {
            }
        });
    }

    @Override
    public void onSystemStatsReceived(String statsText) {
    }

    @Override
    public void onSystemStatsData(JSONObject statsJson) {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(
                        "if(window.onSystemStats) window.onSystemStats(" + statsJson.toString() + ");",
                        null);
            }
        });
    }

    @Override
    public void onScreenshotReceived(byte[] imageBytes) {
        String base64 = Base64.encodeToString(imageBytes, Base64.NO_WRAP);
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(
                        "if(window.onScreenshot) window.onScreenshot("
                                + JSONObject.quote("data:image/jpeg;base64," + base64) + ");",
                        null);
            }
        });
    }

    @Override
    public void onClipboardReceived(String text) {
        if (text == null || text.isEmpty())
            return;
        runOnUiThread(() -> {
            try {
                ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (clipboard != null) {
                    ClipData clip = ClipData.newPlainText("PC Clipboard", text);
                    clipboard.setPrimaryClip(clip);
                }
                String preview = text.length() > 35 ? text.substring(0, 35) + "..." : text;
                Toast.makeText(MainActivity.this, "📋 Copied from PC: " + preview, Toast.LENGTH_SHORT).show();

                if (webView != null) {
                    webView.evaluateJavascript(
                            "if(window.onClipboardSync) window.onClipboardSync(" + JSONObject.quote(text) + ");",
                            null);
                }
            } catch (Exception ignored) {
            }
        });
    }

    @Override
    public void onActionSuccess(String message) {
        runOnUiThread(() -> Toast.makeText(this, message, Toast.LENGTH_SHORT).show());
    }

    @Override
    public void onActionError(String errorMessage) {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(
                        "if(window.onActionError) window.onActionError(" + JSONObject.quote(errorMessage) + ");",
                        null);
            }
        });
    }

    @Override
    public void onFileTransferComplete(String filename, boolean success, String message) {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(
                        "if(window.onFileTransferComplete) window.onFileTransferComplete(" + JSONObject.quote(filename)
                                + ", " + success + ", " + JSONObject.quote(message) + ");",
                        null);
            }
        });
    }

    @Override
    public void onPcFilesListReceived(JSONArray files) {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript("if(window.onPcFilesList) window.onPcFilesList(" + files.toString() + ");",
                        null);
            }
        });
    }

    @Override
    public void onFileDownloadedFromPc(String filename, byte[] fileBytes) {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(
                        "if(window.onFileDownloaded) window.onFileDownloaded(" + JSONObject.quote(filename) + ");",
                        null);
            }
        });
    }

    @Override
    public void onSentryAlert(JSONObject alertData) {
        if (pageLoaded) {
            deliverSentryAlertToWebView(alertData);
        }
    }

    @Override
    public void onCamPeekReceived(byte[] imageBytes) {
        String base64 = Base64.encodeToString(imageBytes, Base64.NO_WRAP);
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(
                        "if(window.onCamPeek) window.onCamPeek(" + JSONObject.quote("data:image/jpeg;base64," + base64)
                                + ");",
                        null);
            }
        });
    }

    @Override
    public void onSentryStateChanged(boolean armed, String message) {
        runOnUiThread(() -> {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
            if (webView != null) {
                webView.evaluateJavascript(
                        "if(window.onSentryState) window.onSentryState(" + armed + ", " + JSONObject.quote(message)
                                + ");",
                        null);
            }
        });
    }

    @Override
    public void onStreamFrame(int streamType, byte[] jpegBytes) {
        // Frames are served directly from LocalMjpegServer in BridgeService
    }

    @Override
    public void onStreamStats(String stream, int fps) {
        runOnUiThread(() -> {
            if (webView != null && pageLoaded) {
                webView.evaluateJavascript(
                        "if(window.onStreamStats) window.onStreamStats(" + JSONObject.quote(stream) + ", " + fps + ");",
                        null);
            }
        });
    }

    @Override
    public void onLaptopEvent(JSONObject eventData) {
        runOnUiThread(() -> {
            if (webView != null && pageLoaded && eventData != null) {
                webView.evaluateJavascript(
                        "if(window.onLaptopEvent) window.onLaptopEvent(" + eventData.toString() + ");",
                        null);
            }
        });
    }

    @Override
    public void onWindowsToast(JSONObject toastData) {
        runOnUiThread(() -> {
            if (webView != null && pageLoaded && toastData != null) {
                webView.evaluateJavascript(
                        "if(window.onWindowsToast) window.onWindowsToast(" + toastData.toString() + ");",
                        null);
            }
        });
    }

    @Override
    public void onApprovalAck(String rid, String state) {
        runOnUiThread(() -> {
            if (webView != null && pageLoaded) {
                webView.evaluateJavascript(
                        "if(window.onApprovalAck) window.onApprovalAck(" + JSONObject.quote(rid) + ", "
                                + JSONObject.quote(state) + ");",
                        null);
            }
        });
    }

    @Override
    public void onPairingSasReady(String ticket, String desktopId, String desktopName, String desktopPubPem,
            String sasCode) {
        runOnUiThread(() -> {
            if (webView != null && pageLoaded) {
                try {
                    JSONObject obj = new JSONObject();
                    obj.put("ticket", ticket);
                    obj.put("desktopId", desktopId);
                    obj.put("desktopName", desktopName);
                    obj.put("desktopFp", Phase1Crypto.keyFingerprintHex(desktopPubPem));
                    obj.put("sas", sasCode);
                    webView.evaluateJavascript(
                            "if(window.onPairingSasReady) window.onPairingSasReady(" + obj.toString() + ");", null);
                } catch (Exception ignored) {
                }
            }
        });
    }

    @Override
    public void onPairingBound(String desktopId, String desktopName, String desktopPubPem) {
        runOnUiThread(() -> {
            Toast.makeText(this, "Cryptographically paired with " + desktopName, Toast.LENGTH_SHORT).show();
            if (webView != null && pageLoaded) {
                try {
                    JSONObject obj = new JSONObject();
                    obj.put("desktopId", desktopId);
                    obj.put("desktopName", desktopName);
                    obj.put("desktopFp", Phase1Crypto.keyFingerprintHex(desktopPubPem));
                    webView.evaluateJavascript(
                            "if(window.onPairingBound) window.onPairingBound(" + obj.toString() + ");", null);
                } catch (Exception ignored) {
                }
            }
        });
    }

    @Override
    public void onPairingError(String errorMessage) {
        runOnUiThread(() -> {
            if (webView != null && pageLoaded) {
                webView.evaluateJavascript(
                        "if(window.onPairingError) window.onPairingError(" + JSONObject.quote(errorMessage) + ");",
                        null);
            }
        });
    }

    @Override
    public void onPairingRevoked(String peerId) {
        runOnUiThread(() -> {
            Toast.makeText(this, "Workstation pairing revoked", Toast.LENGTH_SHORT).show();
            if (webView != null && pageLoaded) {
                webView.evaluateJavascript(
                        "if(window.onPairingRevoked) window.onPairingRevoked(" + JSONObject.quote(peerId) + ");", null);
            }
        });
    }

    @Override
    public void onCapabilitiesUpdated(JSONObject capabilitiesJson) {
        runOnUiThread(() -> {
            if (webView != null && pageLoaded && capabilitiesJson != null) {
                webView.evaluateJavascript(
                        "if(window.onCapabilitiesUpdated) window.onCapabilitiesUpdated(" + capabilitiesJson.toString() + ");",
                        null);
            }
        });
    }

    @Override
    public void onAuditData(JSONObject auditData) {
        runOnUiThread(() -> {
            if (webView != null && pageLoaded && auditData != null) {
                webView.evaluateJavascript(
                        "if(window.onAuditData) window.onAuditData(" + auditData.toString() + ");",
                        null);
            }
        });
    }

    @Override
    public void onPolicyData(JSONObject policyData) {
        runOnUiThread(() -> {
            if (webView != null && pageLoaded && policyData != null) {
                webView.evaluateJavascript(
                        "if(window.onPolicyData) window.onPolicyData(" + policyData.toString() + ");",
                        null);
            }
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == 2001 && resultCode == RESULT_OK && data != null && data.getData() != null) {
            sendFileUriToPc(data.getData());
        }
    }

    private void sendFileUriToPc(android.net.Uri uri) {
        new Thread(() -> {
            String filename = "file_" + System.currentTimeMillis();
            try {
                BridgeClient client = getActiveClient();
                if (client == null || !client.isConnected()) {
                    final String offlineName = filename;
                    runOnUiThread(() -> {
                        Toast.makeText(this, "Relay offline — cannot upload file", Toast.LENGTH_LONG).show();
                        onFileTransferComplete(offlineName, false, "Relay offline");
                    });
                    return;
                }

                android.database.Cursor cursor = getContentResolver().query(uri, null, null, null, null);
                if (cursor != null) {
                    int nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                    if (nameIndex != -1 && cursor.moveToFirst()) {
                        filename = cursor.getString(nameIndex);
                    }
                    cursor.close();
                }

                java.io.InputStream is = getContentResolver().openInputStream(uri);
                if (is == null)
                    return;
                java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int read;
                long totalRead = 0;
                final long maxBytes = 8L * 1024L * 1024L;
                boolean tooLarge = false;
                while ((read = is.read(buf)) != -1) {
                    totalRead += read;
                    if (totalRead > maxBytes) {
                        tooLarge = true;
                        break;
                    }
                    baos.write(buf, 0, read);
                }
                is.close();

                if (tooLarge) {
                    final String oversizedName = filename;
                    runOnUiThread(() -> {
                        Toast.makeText(this, "File exceeds 8MB Phase 0 safety limit.", Toast.LENGTH_LONG).show();
                        onFileTransferComplete(oversizedName, false, "File exceeds 8MB limit");
                    });
                    return;
                }

                byte[] fileBytes = baos.toByteArray();
                String b64 = Base64.encodeToString(fileBytes, Base64.NO_WRAP);
                String finalName = filename;

                runOnUiThread(() -> {
                    Toast.makeText(this, "🚀 Sending " + finalName + " (" + (fileBytes.length / 1024) + " KB) to PC...",
                            Toast.LENGTH_SHORT).show();
                    if (webView != null) {
                        webView.evaluateJavascript(
                                "if(window.onFileTransferProgress) window.onFileTransferProgress("
                                        + JSONObject.quote(finalName) + ", 50, 'Uploading to PC...');",
                                null);
                    }
                });

                boolean sent = client.sendFileToLaptop(finalName, b64);
                if (!sent) {
                    runOnUiThread(() -> onFileTransferComplete(finalName, false, "Failed to send over relay"));
                }
            } catch (Exception e) {
                final String errName = filename;
                runOnUiThread(() -> {
                    Toast.makeText(this, "Failed to send file: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                    onFileTransferComplete(errName, false, e.getMessage());
                });
            }
        }).start();
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    private void authenticateAndSendAllow(String rid, int grantMinutes) {
        BridgeService svc = BridgeService.getInstance();
        final ApprovalItem item = (svc != null ? svc.getApprovalByRid(rid) : null);
        if (item == null || item.isExpired()) {
            Toast.makeText(MainActivity.this, "Request expired or no longer pending", Toast.LENGTH_SHORT).show();
            if (webView != null)
                webView.evaluateJavascript("if(window.onApprovalReset) window.onApprovalReset();", null);
            return;
        }
        if (!item.digestMatches || item.localDigest == null || item.localDigest.isEmpty()) {
            Toast.makeText(MainActivity.this, "Security Alert: request digest mismatch", Toast.LENGTH_LONG).show();
            if (webView != null)
                webView.evaluateJavascript("if(window.onApprovalReset) window.onApprovalReset();", null);
            return;
        }
        final int allowedGrantMins = (item.risk != null && item.risk.grantEligible && grantMinutes > 0)
                ? Math.min(60, grantMinutes)
                : 0;

        final Signature decisionSig;
        try {
            decisionSig = Phase1Crypto.initDecisionSignature();
        } catch (KeyPermanentlyInvalidatedException inv) {
            try {
                Phase1Crypto.resetDecisionKeyPair();
            } catch (Exception ignored) {
            }
            Toast.makeText(MainActivity.this, "Device biometrics changed — re-pair phone with PC before approving",
                    Toast.LENGTH_LONG).show();
            if (webView != null)
                webView.evaluateJavascript("if(window.onApprovalReset) window.onApprovalReset();", null);
            return;
        } catch (Exception e) {
            Toast.makeText(MainActivity.this, "Hardware key init failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
            if (webView != null)
                webView.evaluateJavascript("if(window.onApprovalReset) window.onApprovalReset();", null);
            return;
        }

        Executor executor = ContextCompat.getMainExecutor(this);
        BiometricPrompt biometricPrompt = new BiometricPrompt(MainActivity.this, executor,
                new BiometricPrompt.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationError(int errorCode, CharSequence errString) {
                        super.onAuthenticationError(errorCode, errString);
                        Toast.makeText(MainActivity.this, "Approval cancelled: " + errString, Toast.LENGTH_SHORT)
                                .show();
                        if (webView != null) {
                            webView.evaluateJavascript("if(window.onApprovalReset) window.onApprovalReset();", null);
                        }
                    }

                    @Override
                    public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                        super.onAuthenticationSucceeded(result);
                        BridgeClient client = getActiveClient();
                        BiometricPrompt.CryptoObject co = result.getCryptoObject();
                        Signature authedSig = co != null ? co.getSignature() : null;
                        if (client == null || authedSig == null) {
                            Toast.makeText(MainActivity.this, "Cryptographic signature object missing",
                                    Toast.LENGTH_LONG).show();
                            if (webView != null)
                                webView.evaluateJavascript("if(window.onApprovalReset) window.onApprovalReset();",
                                        null);
                            return;
                        }
                        try {
                            String sigB64 = Phase1Crypto.signDecisionPayload(
                                    authedSig,
                                    item.rid,
                                    item.localDigest,
                                    "allow",
                                    item.expMs,
                                    client.getDeviceId());
                            JSONObject grantSpec = null;
                            if (allowedGrantMins > 0) {
                                grantSpec = new JSONObject();
                                grantSpec.put("minutes", allowedGrantMins);
                                grantSpec.put("scope", "prefix");
                            }
                            boolean sent = client.sendSignedDecision(item.rid, "allow", item.localDigest, item.expMs,
                                    sigB64, grantSpec);
                            NotificationHelper.cancelNotification(MainActivity.this, item.rid);
                            if (sent) {
                                Toast.makeText(MainActivity.this, "Signed • awaiting desktop ack", Toast.LENGTH_SHORT)
                                        .show();
                            } else {
                                Toast.makeText(MainActivity.this, "Signed & queued in outbox — awaiting connection",
                                        Toast.LENGTH_LONG).show();
                            }
                        } catch (Exception e) {
                            Toast.makeText(MainActivity.this, "Hardware sign error: " + e.getMessage(),
                                    Toast.LENGTH_LONG).show();
                            if (webView != null)
                                webView.evaluateJavascript("if(window.onApprovalReset) window.onApprovalReset();",
                                        null);
                        }
                    }

                    @Override
                    public void onAuthenticationFailed() {
                        super.onAuthenticationFailed();
                        Toast.makeText(MainActivity.this, "Biometric not recognized", Toast.LENGTH_SHORT).show();
                    }
                });

        BiometricPrompt.PromptInfo.Builder promptBuilder = new BiometricPrompt.PromptInfo.Builder()
                .setTitle("Cryptographic Command Approval")
                .setSubtitle("Sign with hardware key · " + item.tool)
                .setNegativeButtonText("Cancel");

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            promptBuilder.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG);
        }

        try {
            biometricPrompt.authenticate(promptBuilder.build(), new BiometricPrompt.CryptoObject(decisionSig));
        } catch (Exception e) {
            Toast.makeText(MainActivity.this, "Strong biometric CryptoObject auth unavailable: " + e.getMessage(),
                    Toast.LENGTH_LONG).show();
            if (webView != null)
                webView.evaluateJavascript("if(window.onApprovalReset) window.onApprovalReset();", null);
        }
    }

    // ==========================================
    // JavaScript Interface (Exposed to Web UI)
    // ==========================================
    public class AndroidBridge {

        @JavascriptInterface
        public void sendDecision(String rid, String decision) {
            sendDecisionWithOptions(rid, decision, 0, "");
        }

        @JavascriptInterface
        public void sendDecisionWithOptions(String rid, String decision, int grantMinutes, String denyPattern) {
            runOnUiThread(() -> {
                if ("allow".equals(decision)) {
                    // Never allow WebView to approve without native BiometricPrompt CryptoObject
                    // signature
                    authenticateAndSendAllow(rid, grantMinutes);
                    return;
                }
                BridgeClient client = getActiveClient();
                boolean sent = (client != null && client.sendDecisionWithDenyRule(rid, "deny", denyPattern));
                NotificationHelper.cancelNotification(MainActivity.this, rid);
                if (sent) {
                    Toast.makeText(MainActivity.this, "Deny sent — awaiting ack", Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(MainActivity.this, "Deny queued in outbox", Toast.LENGTH_LONG).show();
                }
            });
        }

        @JavascriptInterface
        public void scanQrCode() {
            runOnUiThread(() -> {
                try {
                    GmsBarcodeScannerOptions options = new GmsBarcodeScannerOptions.Builder()
                            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                            .enableAutoZoom()
                            .build();
                    GmsBarcodeScanner scanner = GmsBarcodeScanning.getClient(MainActivity.this, options);
                    scanner.startScan()
                            .addOnSuccessListener(barcode -> {
                                String raw = barcode.getRawValue();
                                BridgeClient client = getActiveClient();
                                if (client != null && raw != null) {
                                    client.startPairingFromUri(raw);
                                }
                            })
                            .addOnFailureListener(e -> {
                                onPairingError("QR scanner unavailable (" + e.getMessage()
                                        + "). Paste bridge://pair URI manually.");
                            });
                } catch (Exception e) {
                    onPairingError("QR scanner launch error: " + e.getMessage());
                }
            });
        }

        @JavascriptInterface
        public void startPairingFromUri(String uri) {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.startPairingFromUri(uri);
            });
        }

        @JavascriptInterface
        public void confirmPairingSas() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.confirmPairing();
            });
        }

        @JavascriptInterface
        public void abortPairingSas() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.abortPairing();
            });
        }

        @JavascriptInterface
        public void revokePairing() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.revokeCurrentPairing();
            });
        }

        @JavascriptInterface
        public String getPairingInfo() {
            try {
                BridgeClient client = getActiveClient();
                JSONObject info = new JSONObject();
                info.put("paired", client != null && client.isPaired());
                info.put("e2ee", client != null && client.isE2eeActive());
                info.put("powerMode", client != null ? client.getPowerMode() : "balanced");
                info.put("batteryExempt", isBatteryOptimizationIgnored());
                info.put("deviceId", client != null ? client.getDeviceId() : "");
                info.put("desktopId", client != null ? client.getPeerDesktopId() : "");
                info.put("desktopName", client != null ? client.getPairedDesktopName() : "");
                info.put("relayHost", client != null ? client.getRelayHost() : "");
                try {
                    info.put("authFp", Phase1Crypto.keyFingerprintHex(Phase1Crypto.getAuthPublicKeyPem()));
                } catch (Exception ignored) {
                }
                try {
                    String dPub = client != null ? client.getPairedDesktopPubPem() : "";
                    info.put("desktopFp", (dPub != null && !dPub.isEmpty() && !"pinned".equals(dPub))
                            ? Phase1Crypto.keyFingerprintHex(dPub)
                            : "");
                } catch (Exception ignored) {
                }
                return info.toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public String getPendingApprovalsJson() {
            try {
                BridgeService svc = BridgeService.getInstance();
                JSONArray arr = new JSONArray();
                if (svc != null) {
                    for (ApprovalItem it : svc.getPendingApprovalsSnapshot()) {
                        JSONObject o = new JSONObject();
                        o.put("rid", it.rid);
                        o.put("tool", it.tool);
                        o.put("command", it.command);
                        o.put("cwd", it.cwd);
                        o.put("workspace", it.workspace);
                        o.put("digest", it.localDigest);
                        o.put("remaining_ms", it.getCurrentRemainingMs());
                        o.put("exp", it.expMs);
                        o.put("risk", buildRiskJson(it));
                        try {
                            o.put("args", new JSONObject(it.argsJson));
                        } catch (Exception ignored) {
                        }
                        arr.put(o);
                    }
                }
                return arr.toString();
            } catch (Exception e) {
                return "[]";
            }
        }

        @JavascriptInterface
        public void selectApproval(String rid) {
            runOnUiThread(() -> {
                BridgeService svc = BridgeService.getInstance();
                ApprovalItem it = svc != null ? svc.getApprovalByRid(rid) : null;
                if (it != null)
                    deliverApprovalToWebView(it);
            });
        }

        @JavascriptInterface
        public void setPowerMode(String mode) {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null) {
                    client.setPowerMode(mode);
                }
                BridgeWatchdogWorker.schedulePeriodic(MainActivity.this);
                Toast.makeText(MainActivity.this, "Power mode: " + mode, Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public String getPowerMode() {
            BridgeClient client = getActiveClient();
            return client != null ? client.getPowerMode() : "balanced";
        }

        @JavascriptInterface
        public boolean isBatteryOptimizationIgnored() {
            try {
                android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
                return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public void requestBatteryExemption() {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                    i.setData(android.net.Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                } catch (Exception e) {
                    try {
                        startActivity(
                                new Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                    } catch (Exception ignored) {
                    }
                }
            });
        }

        @JavascriptInterface
        public void openOemAutostartSettings() {
            runOnUiThread(() -> {
                Intent[] oemIntents = new Intent[] {
                        new Intent().setComponent(new android.content.ComponentName("com.miui.securitycenter",
                                "com.miui.permcenter.autostart.AutoStartManagementActivity")),
                        new Intent().setComponent(new android.content.ComponentName("com.coloros.safecenter",
                                "com.coloros.safecenter.permission.startup.StartupAppListActivity")),
                        new Intent().setComponent(new android.content.ComponentName("com.oplus.safecenter",
                                "com.oplus.safecenter.startupapp.StartupAppListActivity")),
                        new Intent().setComponent(new android.content.ComponentName("com.iqoo.secure",
                                "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"))
                };
                for (Intent candidate : oemIntents) {
                    try {
                        if (getPackageManager().resolveActivity(candidate, 0) != null) {
                            startActivity(candidate);
                            return;
                        }
                    } catch (Exception ignored) {
                    }
                }
                try {
                    Intent details = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                    details.setData(android.net.Uri.parse("package:" + getPackageName()));
                    startActivity(details);
                } catch (Exception ignored) {
                }
            });
        }

        @JavascriptInterface
        public void lockLaptop() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null) {
                    client.lockLaptop();
                    Toast.makeText(MainActivity.this, "Lock signal sent to PC", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void sleepDisplay() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.sleepDisplay();
                Toast.makeText(MainActivity.this, "Display sleep signal sent", Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public void wakeDisplay() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.wakeDisplay();
                Toast.makeText(MainActivity.this, "Display wake signal sent", Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public void toggleMute() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.toggleMute();
                Toast.makeText(MainActivity.this, "Mute toggle sent to PC", Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public void adjustVolume(boolean isUp) {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.adjustVolume(isUp);
            });
        }

        @JavascriptInterface
        public void setVolume(int percent) {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.setVolume(percent);
            });
        }

        @JavascriptInterface
        public void fetchVolumeState() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.fetchVolumeState();
            });
        }

        @JavascriptInterface
        public void captureScreenshot() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.captureScreenshot();
            });
        }

        @JavascriptInterface
        public void fetchRunningApps() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.fetchRunningApps();
            });
        }

        @JavascriptInterface
        public void closeApp(int pid, boolean force) {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.closeApp(pid, force);
                Toast.makeText(MainActivity.this, "Terminating PID " + pid, Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public String getCachedCapabilitiesJson() {
            BridgeClient client = getActiveClient();
            JSONObject caps = client != null ? client.getLatestCapabilities() : null;
            return caps != null ? caps.toString() : "{}";
        }

        @JavascriptInterface
        public void fetchAuditLog(int limit, String filter) {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.fetchAuditLog(limit, filter);
            });
        }

        @JavascriptInterface
        public void fetchPolicyState() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.fetchPolicyState();
            });
        }

        @JavascriptInterface
        public void addDenyRule(String pattern, String matchType) {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.addDenyRule(pattern, matchType, "Added on phone");
            });
        }

        @JavascriptInterface
        public void removeDenyRule(String id) {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.removeDenyRule(id);
            });
        }

        @JavascriptInterface
        public void revokeGrant(String id) {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.revokeGrant(id);
            });
        }

        @JavascriptInterface
        public void fetchSystemStats() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.fetchSystemStats();
            });
        }

        @JavascriptInterface
        public void copyToClipboard(String text) {
            runOnUiThread(() -> {
                try {
                    ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    ClipData clip = ClipData.newPlainText("Bridge Remote", text);
                    if (clipboard != null) {
                        clipboard.setPrimaryClip(clip);
                        Toast.makeText(MainActivity.this, "Copied to clipboard!", Toast.LENGTH_SHORT).show();
                    }
                } catch (Exception ignored) {
                }
            });
        }

        @JavascriptInterface
        public void vibrate(int durationMs) {
            try {
                Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
                if (v != null && v.hasVibrator()) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        v.vibrate(VibrationEffect.createOneShot(Math.min(durationMs, 400),
                                VibrationEffect.DEFAULT_AMPLITUDE));
                    } else {
                        v.vibrate(Math.min(durationMs, 400));
                    }
                }
            } catch (Exception ignored) {
            }
        }

        @JavascriptInterface
        public void sendClipboardToLaptop(String text) {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.setLaptopClipboard(text);
                Toast.makeText(MainActivity.this, "Sent to PC Clipboard", Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public void fetchLaptopClipboard() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.fetchLaptopClipboard();
            });
        }

        @JavascriptInterface
        public void peekScreen() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.peekScreen();
            });
        }

        @JavascriptInterface
        public void saveScreenshotToGallery(String base64Data) {
            runOnUiThread(() -> {
                try {
                    String clean = base64Data != null ? base64Data : "";
                    if (clean.contains(","))
                        clean = clean.substring(clean.indexOf(",") + 1);
                    byte[] bytes = Base64.decode(clean, Base64.DEFAULT);
                    android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0,
                            bytes.length);
                    if (bmp != null) {
                        String title = "BridgeScreenshot_" + System.currentTimeMillis();
                        android.provider.MediaStore.Images.Media.insertImage(getContentResolver(), bmp, title,
                                "Captured via Bridge Remote");
                        Toast.makeText(MainActivity.this, "📸 Screenshot saved to Gallery!", Toast.LENGTH_SHORT).show();
                    }
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Failed to save: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public String getPhoneClipboard() {
            try {
                ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (clipboard != null && clipboard.hasPrimaryClip() && clipboard.getPrimaryClip().getItemCount() > 0) {
                    CharSequence text = clipboard.getPrimaryClip().getItemAt(0).getText();
                    return text != null ? text.toString() : "";
                }
            } catch (Exception ignored) {
            }
            return "";
        }

        @JavascriptInterface
        public void pickAndSendFile() {
            runOnUiThread(() -> {
                try {
                    Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                    intent.setType("*/*");
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    startActivityForResult(Intent.createChooser(intent, "Select File to Send to PC"), 2001);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Picker error: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void requestPcFiles() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.fetchPcFiles();
            });
        }

        @JavascriptInterface
        public void downloadPcFile(String filename) {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.downloadPcFile(filename);
                Toast.makeText(MainActivity.this, "Downloading " + filename + " from PC...", Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public boolean isConnected() {
            BridgeClient client = getActiveClient();
            return client != null && client.isConnected();
        }

        @JavascriptInterface
        public boolean isDesktopConnected() {
            BridgeClient client = getActiveClient();
            return client != null && client.isDesktopConnected();
        }

        @JavascriptInterface
        public void reconnect() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.connect();
                Toast.makeText(MainActivity.this, "Reconnecting to Relay...", Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public String getRelayHost() {
            return getSharedPreferences("bridge_prefs", MODE_PRIVATE).getString("relay_host", "");
        }

        @JavascriptInterface
        public String getRelayAuthToken() {
            return getSharedPreferences("bridge_prefs", MODE_PRIVATE).getString("relay_auth_token", "");
        }

        @JavascriptInterface
        public String getDeviceId() {
            BridgeClient client = getActiveClient();
            if (client != null)
                return client.getDeviceId();
            return getSharedPreferences("bridge_prefs", MODE_PRIVATE).getString("device_id", "");
        }

        @JavascriptInterface
        public String getPeerDesktopId() {
            BridgeClient client = getActiveClient();
            if (client != null)
                return client.getPeerDesktopId();
            SharedPreferences p = getSharedPreferences("bridge_prefs", MODE_PRIVATE);
            return p.getString("paired_desktop_id", p.getString("peer_desktop_id", ""));
        }

        @JavascriptInterface
        public void requestCamPeek() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.requestCamPeek();
            });
        }

        @JavascriptInterface
        public void startSentry(int threshold) {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.startSentry(threshold);
                Toast.makeText(MainActivity.this, "🛡️ Arming Sentry Guard...", Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public void stopSentry() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.stopSentry();
                Toast.makeText(MainActivity.this, "🛡️ Disarming Sentry Guard...", Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public void checkSentryStatus() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null)
                    client.checkSentryStatus();
            });
        }

        @JavascriptInterface
        public String startLiveStream(String stream) {
            BridgeService svc = BridgeService.getInstance();
            if (svc == null)
                return "";
            return svc.startLiveStream(stream);
        }

        @JavascriptInterface
        public void stopLiveStream(String stream) {
            BridgeService svc = BridgeService.getInstance();
            if (svc != null)
                svc.stopLiveStream(stream);
        }

        @JavascriptInterface
        public String getStreamUrl(String stream) {
            BridgeService svc = BridgeService.getInstance();
            if (svc == null)
                return "";
            return svc.getStreamUrl(stream);
        }

        @JavascriptInterface
        public String getLatestStreamSnapshot(String stream) {
            BridgeService svc = BridgeService.getInstance();
            if (svc == null)
                return "";
            return svc.getLatestStreamSnapshotBase64(stream);
        }

        @JavascriptInterface
        public boolean isToastMirrorEnabled() {
            BridgeService svc = BridgeService.getInstance();
            if (svc != null)
                return svc.isToastMirrorEnabled();
            return getSharedPreferences("bridge_prefs", MODE_PRIVATE).getBoolean("mirror_pc_toasts", true);
        }

        @JavascriptInterface
        public void setToastMirrorEnabled(boolean enabled) {
            BridgeService svc = BridgeService.getInstance();
            if (svc != null) {
                svc.setToastMirrorEnabled(enabled);
            } else {
                getSharedPreferences("bridge_prefs", MODE_PRIVATE)
                        .edit()
                        .putBoolean("mirror_pc_toasts", enabled)
                        .apply();
            }
        }

        @JavascriptInterface
        public String getRecentLaptopEvents() {
            BridgeService svc = BridgeService.getInstance();
            return svc != null ? svc.getRecentLaptopEventsJson() : "[]";
        }

        @JavascriptInterface
        public void saveSettings(String host, String authToken, String deviceId, String peerDesktopId) {
            runOnUiThread(() -> {
                String cleanHost = (host != null ? host.trim() : "");
                String cleanToken = (authToken != null ? authToken.trim() : "");
                String cleanDevId = (deviceId != null ? deviceId.trim() : "");
                String cleanPeerId = (peerDesktopId != null && !peerDesktopId.trim().isEmpty())
                        ? peerDesktopId.trim()
                        : getSharedPreferences("bridge_prefs", MODE_PRIVATE).getString("paired_desktop_id", "");

                SharedPreferences.Editor ed = getSharedPreferences("bridge_prefs", MODE_PRIVATE).edit();
                ed.putString("relay_host", cleanHost);
                ed.putString("relay_auth_token", cleanToken);
                if (!cleanDevId.isEmpty())
                    ed.putString("device_id", cleanDevId);
                if (!cleanPeerId.isEmpty())
                    ed.putString("peer_desktop_id", cleanPeerId);
                ed.apply();

                BridgeClient client = getActiveClient();
                if (client != null) {
                    client.setRelayHost(cleanHost);
                    client.setAuthToken(cleanToken);
                    client.setDeviceIds(cleanDevId, cleanPeerId);
                    client.connect();
                }
                Toast.makeText(MainActivity.this, "Saved settings & connecting...", Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public void saveSettings(String host) {
            saveSettings(host, getRelayAuthToken(), getDeviceId(), getPeerDesktopId());
        }
    }
}
