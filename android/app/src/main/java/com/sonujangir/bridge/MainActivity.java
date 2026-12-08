package com.sonujangir.bridge;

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
    private String currentHost = "gintama-remote-desktop.onrender.com";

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
        currentHost = prefs.getString("relay_host", "gintama-remote-desktop.onrender.com");

        // Register pending callback BEFORE starting BridgeService so no events are missed and no duplicate WS opens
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
        }
    }

    @Override
    protected void onDestroy() {
        if (BridgeService.getInstance() != null) {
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
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                pageLoaded = true;
                BridgeClient client = getActiveClient();
                boolean relayConn = (client != null && client.isConnected());
                boolean desktopConn = (client != null && client.isDesktopConnected());
                Log.d("MainActivity", "onPageFinished: relay=" + relayConn + ", desktop=" + desktopConn);
                webView.evaluateJavascript(
                        "if(window.onConnectionState) window.onConnectionState(" + relayConn + ", " + desktopConn + ");",
                        null
                );
                flushQueuedUiEvents();
            }
        });
        webView.setWebChromeClient(new WebChromeClient());
        webView.addJavascriptInterface(new AndroidBridge(), "Android");

        webView.loadUrl("file:///android_asset/www/index.html");
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[] { android.Manifest.permission.POST_NOTIFICATIONS }, 101);
            }
        }
    }

    private void handleNotificationIntent(Intent intent) {
        if (intent == null) return;

        if (intent.hasExtra("open_rid")) {
            String rid = intent.getStringExtra("open_rid");
            String tool = intent.getStringExtra("tool");
            String command = intent.getStringExtra("command");
            String cwd = intent.getStringExtra("cwd");
            ApprovalItem item = new ApprovalItem(rid, tool, command, cwd, "", "", 120000);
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
    }

    private void flushQueuedUiEvents() {
        if (!pageLoaded || webView == null) return;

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
    }

    private void deliverApprovalToWebView(ApprovalItem item) {
        runOnUiThread(() -> {
            try {
                if (webView == null) return;
                JSONObject json = new JSONObject();
                json.put("rid", item.rid);
                json.put("tool", item.tool);
                json.put("command", item.command);
                json.put("cwd", item.cwd);
                webView.evaluateJavascript(
                        "if(window.onApprovalRequest) window.onApprovalRequest(" + json.toString() + ");",
                        null
                );
            } catch (Exception ignored) {}
        });
    }

    private void deliverSentryAlertToWebView(JSONObject alertData) {
        runOnUiThread(() -> {
            if (webView != null && alertData != null) {
                webView.evaluateJavascript(
                        "if(window.onSentryAlert) window.onSentryAlert(" + alertData.toString() + ");",
                        null
                );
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
                        "if(window.onConnectionState) window.onConnectionState(" + isRelayConnected + ", " + isDesktopConnected + ");",
                        null
                );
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
        runOnUiThread(() -> NotificationHelper.cancelNotification(this, rid));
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
                    webView.evaluateJavascript("if(window.onAppsList) window.onAppsList(" + array.toString() + ");", null);
                }
            } catch (Exception ignored) {}
        });
    }

    @Override
    public void onSystemStatsReceived(String statsText) {}

    @Override
    public void onSystemStatsData(JSONObject statsJson) {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(
                        "if(window.onSystemStats) window.onSystemStats(" + statsJson.toString() + ");",
                        null
                );
            }
        });
    }

    @Override
    public void onScreenshotReceived(byte[] imageBytes) {
        String base64 = Base64.encodeToString(imageBytes, Base64.NO_WRAP);
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(
                        "if(window.onScreenshot) window.onScreenshot(" + JSONObject.quote("data:image/jpeg;base64," + base64) + ");",
                        null
                );
            }
        });
    }

    @Override
    public void onClipboardReceived(String text) {
        if (text == null || text.isEmpty()) return;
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
                            null
                    );
                }
            } catch (Exception ignored) {}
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
                        null
                );
            }
        });
    }

    @Override
    public void onFileTransferComplete(String filename, boolean success, String message) {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(
                        "if(window.onFileTransferComplete) window.onFileTransferComplete(" + JSONObject.quote(filename) + ", " + success + ", " + JSONObject.quote(message) + ");",
                        null
                );
            }
        });
    }

    @Override
    public void onPcFilesListReceived(JSONArray files) {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript("if(window.onPcFilesList) window.onPcFilesList(" + files.toString() + ");", null);
            }
        });
    }

    @Override
    public void onFileDownloadedFromPc(String filename, byte[] fileBytes) {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript("if(window.onFileDownloaded) window.onFileDownloaded(" + JSONObject.quote(filename) + ");", null);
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
                        "if(window.onCamPeek) window.onCamPeek(" + JSONObject.quote("data:image/jpeg;base64," + base64) + ");",
                        null
                );
            }
        });
    }

    @Override
    public void onSentryStateChanged(boolean armed, String message) {
        runOnUiThread(() -> {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
            if (webView != null) {
                webView.evaluateJavascript(
                        "if(window.onSentryState) window.onSentryState(" + armed + ", " + JSONObject.quote(message) + ");",
                        null
                );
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
                if (is == null) return;
                java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int read;
                long totalRead = 0;
                final long maxBytes = 25L * 1024L * 1024L;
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
                        Toast.makeText(this, "File exceeds 25MB direct relay limit.", Toast.LENGTH_LONG).show();
                        onFileTransferComplete(oversizedName, false, "File exceeds 25MB limit");
                    });
                    return;
                }

                byte[] fileBytes = baos.toByteArray();
                String b64 = Base64.encodeToString(fileBytes, Base64.NO_WRAP);
                String finalName = filename;

                runOnUiThread(() -> {
                    Toast.makeText(this, "🚀 Sending " + finalName + " (" + (fileBytes.length / 1024) + " KB) to PC...", Toast.LENGTH_SHORT).show();
                    if (webView != null) {
                        webView.evaluateJavascript(
                                "if(window.onFileTransferProgress) window.onFileTransferProgress(" + JSONObject.quote(finalName) + ", 50, 'Uploading to PC...');",
                                null
                        );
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

    private void showBiometricPrompt(String pin) {
        Executor executor = ContextCompat.getMainExecutor(this);
        BiometricPrompt biometricPrompt = new BiometricPrompt(MainActivity.this, executor,
                new BiometricPrompt.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationError(int errorCode, CharSequence errString) {
                        super.onAuthenticationError(errorCode, errString);
                        Toast.makeText(MainActivity.this, "Biometric: " + errString, Toast.LENGTH_SHORT).show();
                    }

                    @Override
                    public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                        super.onAuthenticationSucceeded(result);
                        Toast.makeText(MainActivity.this, "Biometric Verified! Unlocking PC...", Toast.LENGTH_SHORT).show();
                        BridgeClient client = getActiveClient();
                        if (client != null) {
                            client.unlockLaptop(pin);
                        }
                        if (webView != null) {
                            webView.evaluateJavascript("if(window.onUnlockSuccess) window.onUnlockSuccess();", null);
                        }
                    }

                    @Override
                    public void onAuthenticationFailed() {
                        super.onAuthenticationFailed();
                        Toast.makeText(MainActivity.this, "Fingerprint not recognized", Toast.LENGTH_SHORT).show();
                    }
                });

        BiometricPrompt.PromptInfo promptInfo = new BiometricPrompt.PromptInfo.Builder()
                .setTitle("Unlock Workstation")
                .setSubtitle("Confirm your fingerprint to unlock laptop")
                .setNegativeButtonText("Cancel")
                .build();

        biometricPrompt.authenticate(promptInfo);
    }

    // ==========================================
    // JavaScript Interface (Exposed to Web UI)
    // ==========================================
    public class AndroidBridge {

        @JavascriptInterface
        public void sendDecision(String rid, String decision) {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null) {
                    client.sendDecision(rid, decision);
                }
                if (BridgeService.getInstance() != null) {
                    BridgeService.getInstance().clearPendingApproval(rid);
                }
                NotificationHelper.cancelNotification(MainActivity.this, rid);
                Toast.makeText(MainActivity.this, "Decision: " + decision.toUpperCase(), Toast.LENGTH_SHORT).show();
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
                if (client != null) client.sleepDisplay();
                Toast.makeText(MainActivity.this, "Display sleep signal sent", Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public void wakeDisplay() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null) client.wakeDisplay();
                Toast.makeText(MainActivity.this, "Display wake signal sent", Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public void toggleMute() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null) client.toggleMute();
                Toast.makeText(MainActivity.this, "Mute toggle sent to PC", Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public void adjustVolume(boolean isUp) {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null) client.adjustVolume(isUp);
            });
        }

        @JavascriptInterface
        public void setVolume(int percent) {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null) client.setVolume(percent);
            });
        }

        @JavascriptInterface
        public void fetchVolumeState() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null) client.fetchVolumeState();
            });
        }

        @JavascriptInterface
        public void captureScreenshot() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null) client.captureScreenshot();
            });
        }

        @JavascriptInterface
        public void fetchRunningApps() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null) client.fetchRunningApps();
            });
        }

        @JavascriptInterface
        public void closeApp(int pid, boolean force) {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null) client.closeApp(pid, force);
                Toast.makeText(MainActivity.this, "Terminating PID " + pid, Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public void fetchSystemStats() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null) client.fetchSystemStats();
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
                } catch (Exception ignored) {}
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
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void unlockWithBiometrics(String pin) {
            runOnUiThread(() -> showBiometricPrompt(pin));
        }

        @JavascriptInterface
        public void unlockLaptopDirect(String pin) {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null) client.unlockLaptop(pin);
                Toast.makeText(MainActivity.this, "Unlock signal sent to PC", Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public void saveSavedPin(String pin) {
            getSharedPreferences("bridge_prefs", MODE_PRIVATE)
                    .edit()
                    .putString("saved_pin", pin)
                    .apply();
        }

        @JavascriptInterface
        public String getSavedPin() {
            return getSharedPreferences("bridge_prefs", MODE_PRIVATE)
                    .getString("saved_pin", "");
        }

        @JavascriptInterface
        public void sendClipboardToLaptop(String text) {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null) client.setLaptopClipboard(text);
                Toast.makeText(MainActivity.this, "Sent to PC Clipboard", Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public void pasteToLaptop(String text) {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null) client.pasteToLaptop(text);
                Toast.makeText(MainActivity.this, "Pasted on PC Active Window", Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public void fetchLaptopClipboard() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null) client.fetchLaptopClipboard();
            });
        }

        @JavascriptInterface
        public void peekScreen() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null) client.peekScreen();
            });
        }

        @JavascriptInterface
        public void saveScreenshotToGallery(String base64Data) {
            runOnUiThread(() -> {
                try {
                    String clean = base64Data != null ? base64Data : "";
                    if (clean.contains(",")) clean = clean.substring(clean.indexOf(",") + 1);
                    byte[] bytes = Base64.decode(clean, Base64.DEFAULT);
                    android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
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
            } catch (Exception ignored) {}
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
                if (client != null) client.fetchPcFiles();
            });
        }

        @JavascriptInterface
        public void downloadPcFile(String filename) {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null) client.downloadPcFile(filename);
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
                if (client != null) client.connect();
                Toast.makeText(MainActivity.this, "Reconnecting to Relay...", Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public String getRelayHost() {
            return getSharedPreferences("bridge_prefs", MODE_PRIVATE)
                    .getString("relay_host", "gintama-remote-desktop.onrender.com");
        }

        @JavascriptInterface
        public void requestCamPeek() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null) client.requestCamPeek();
            });
        }

        @JavascriptInterface
        public void startSentry(int threshold) {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null) client.startSentry(threshold);
                Toast.makeText(MainActivity.this, "🛡️ Arming Sentry Guard...", Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public void stopSentry() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null) client.stopSentry();
                Toast.makeText(MainActivity.this, "🛡️ Disarming Sentry Guard...", Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public void checkSentryStatus() {
            runOnUiThread(() -> {
                BridgeClient client = getActiveClient();
                if (client != null) client.checkSentryStatus();
            });
        }

        @JavascriptInterface
        public void saveSettings(String host) {
            runOnUiThread(() -> {
                String cleanHost = (host != null && !host.trim().isEmpty())
                        ? host.trim()
                        : "gintama-remote-desktop.onrender.com";
                getSharedPreferences("bridge_prefs", MODE_PRIVATE)
                        .edit()
                        .putString("relay_host", cleanHost)
                        .apply();

                BridgeClient client = getActiveClient();
                if (client != null) {
                    client.setRelayHost(cleanHost);
                    client.connect();
                }
                Toast.makeText(MainActivity.this, "Connecting to: " + cleanHost, Toast.LENGTH_SHORT).show();
            });
        }
    }
}
