package com.sonujangir.bridge;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import androidx.core.app.NotificationCompat;

public class NotificationHelper {

    public static final String CHANNEL_ID = "bridge_agent_approvals";
    private static final String CHANNEL_NAME = "Antigravity Agent Approvals";

    public static void createNotificationChannel(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    CHANNEL_NAME,
                    NotificationManager.IMPORTANCE_HIGH
            );
            channel.setDescription("High priority alerts for AI agent permission requests");
            channel.enableVibration(true);
            channel.setVibrationPattern(new long[]{0, 250, 100, 250});
            channel.enableLights(true);

            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.createNotificationChannel(channel);
            }
        }
    }

    public static void showApprovalNotification(Context context, ApprovalItem item) {
        if (context == null || item == null) return;
        try {
            createNotificationChannel(context);

            String safeRid = item.rid != null ? item.rid : "";
            String safeTool = item.tool != null ? item.tool : "Agent Command";
            String safeCmd = item.command != null ? item.command : "Tap to inspect & authenticate";
            String safeCwd = item.cwd != null ? item.cwd : "";

            // Intent to launch MainActivity and open the approval screen
            Intent contentIntent = new Intent(context, MainActivity.class);
            contentIntent.putExtra("open_rid", safeRid);
            contentIntent.putExtra("tool", safeTool);
            contentIntent.putExtra("command", safeCmd);
            contentIntent.putExtra("cwd", safeCwd);
            contentIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);

            PendingIntent contentPendingIntent = PendingIntent.getActivity(
                    context,
                    safeRid.hashCode(),
                    contentIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
            );

            // Lock-screen redacted public notification (never leak command or CWD on lock screen)
            android.app.Notification publicNotif = new NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_dialog_alert)
                    .setContentTitle("Bridge Remote")
                    .setContentText("Approval required — unlock phone to inspect and decide")
                    .build();

            // Direct Action: Deny ONLY (Allow requires opening the app and passing BiometricPrompt)
            Intent denyIntent = new Intent(context, ApprovalActionReceiver.class);
            denyIntent.setAction("ACTION_DENY");
            denyIntent.putExtra("rid", safeRid);
            PendingIntent denyPendingIntent = PendingIntent.getBroadcast(
                    context,
                    (safeRid + "_deny").hashCode(),
                    denyIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
            );

            String riskTag = "";
            if (item.risk != null && "high".equals(item.risk.level)) {
                riskTag = "[HIGH RISK] ";
            } else if (item.risk != null && "medium".equals(item.risk.level)) {
                riskTag = "[MEDIUM RISK] ";
            }

            NotificationCompat.Builder builder = new NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_dialog_alert)
                    .setContentTitle(riskTag + "Permission Required: " + safeTool)
                    .setContentText(safeCmd)
                    .setStyle(new NotificationCompat.BigTextStyle()
                            .setBigContentTitle(riskTag + "Antigravity: " + safeTool)
                            .bigText("Command:\n" + safeCmd + "\n\nDir: " + safeCwd + "\n\nTap to review & approve with Biometrics."))
                    .setPriority(NotificationCompat.PRIORITY_MAX)
                    .setCategory(NotificationCompat.CATEGORY_ALARM)
                    .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    .setPublicVersion(publicNotif)
                    .setAutoCancel(true)
                    .setContentIntent(contentPendingIntent)
                    .addAction(android.R.drawable.ic_delete, "Deny", denyPendingIntent);

            NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) {
                manager.notify(safeRid.hashCode(), builder.build());
            }
        } catch (Throwable t) {
            android.util.Log.e("NotificationHelper", "Failed posting approval notification: " + t.getMessage(), t);
        }
    }

    public static void cancelNotification(Context context, String rid) {
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null && rid != null) {
            manager.cancel(rid.hashCode());
        }
    }

    public static final String FILES_CHANNEL_ID = "bridge_files_channel";
    private static final String FILES_CHANNEL_NAME = "Bridge File Transfers";

    public static void createFileNotificationChannel(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    FILES_CHANNEL_ID,
                    FILES_CHANNEL_NAME,
                    NotificationManager.IMPORTANCE_HIGH
            );
            channel.setDescription("Notifications for files transferred from PC");
            channel.enableVibration(true);
            channel.setVibrationPattern(new long[]{0, 200, 100, 200});

            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.createNotificationChannel(channel);
            }
        }
    }

    public static void showFileReceivedNotification(Context context, String filename, android.net.Uri contentUri, long sizeBytes) {
        createFileNotificationChannel(context);

        String mimeType = "application/octet-stream";
        boolean isBlockedExecutable = false;
        int idx = filename.lastIndexOf('.');
        if (idx >= 0) {
            String ext = filename.substring(idx + 1).toLowerCase();
            if ("apk".equals(ext) || "exe".equals(ext) || "bat".equals(ext) || "cmd".equals(ext) || "sh".equals(ext)) {
                isBlockedExecutable = true;
            } else {
                String foundMime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                if (foundMime != null) mimeType = foundMime;
            }
        }

        PendingIntent openPendingIntent = null;
        PendingIntent sharePendingIntent = null;

        if (contentUri != null && !isBlockedExecutable) {
            try {
                Intent openIntent = new Intent(Intent.ACTION_VIEW);
                openIntent.setDataAndType(contentUri, mimeType);
                openIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);

                openPendingIntent = PendingIntent.getActivity(
                        context,
                        filename.hashCode(),
                        openIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                );

                Intent shareIntent = new Intent(Intent.ACTION_SEND);
                shareIntent.setType(mimeType);
                shareIntent.putExtra(Intent.EXTRA_STREAM, contentUri);
                shareIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                Intent chooser = Intent.createChooser(shareIntent, "Share " + filename);
                chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

                sharePendingIntent = PendingIntent.getActivity(
                        context,
                        (filename + "_share").hashCode(),
                        chooser,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                );
            } catch (Exception e) {
                android.util.Log.e("NotificationHelper", "Error building file intents: " + e.getMessage());
            }
        }

        String sizeText = sizeBytes > 1024 * 1024
                ? String.format(java.util.Locale.US, "%.1f MB", sizeBytes / (1024.0 * 1024.0))
                : (sizeBytes / 1024) + " KB";

        NotificationCompat.Builder builder = new NotificationCompat.Builder(context, FILES_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Saved: " + filename)
                .setContentText(sizeText + (isBlockedExecutable ? " (Saved safely; direct launch blocked)" : " • Saved to Downloads/BridgeRemote"))
                .setStyle(new NotificationCompat.BigTextStyle()
                        .setBigContentTitle("File Received from PC")
                        .bigText("File: " + filename + "\nSize: " + sizeText + "\nLocation: Downloads/BridgeRemote"))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setAutoCancel(true);

        if (openPendingIntent != null) {
            builder.setContentIntent(openPendingIntent);
            builder.addAction(android.R.drawable.ic_menu_view, "Open", openPendingIntent);
        }
        if (sharePendingIntent != null) {
            builder.addAction(android.R.drawable.ic_menu_share, "Share", sharePendingIntent);
        }

        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.notify(filename.hashCode(), builder.build());
        }
    }

    public static final String SENTRY_CHANNEL_ID = "bridge_sentry_alerts";
    private static final String SENTRY_CHANNEL_NAME = "Bridge Sentry Intruder Alerts";

    public static void createSentryNotificationChannel(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    SENTRY_CHANNEL_ID,
                    SENTRY_CHANNEL_NAME,
                    NotificationManager.IMPORTANCE_HIGH
            );
            channel.setDescription("Critical alerts when someone approaches your laptop");
            channel.enableVibration(true);
            channel.setVibrationPattern(new long[]{0, 500, 200, 500, 200, 800});
            channel.enableLights(true);

            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.createNotificationChannel(channel);
            }
        }
    }

    public static void showSentryAlertNotification(Context context, org.json.JSONObject alertData) {
        createSentryNotificationChannel(context);

        String title = "🚨 TRESPASSING DETECTED!";
        String text = "Person detected near your laptop! Laptop was auto-locked.";
        String imageBase64 = alertData != null ? alertData.optString("imageBase64", "") : "";

        android.graphics.Bitmap intruderBmp = null;
        if (!imageBase64.isEmpty()) {
            try {
                byte[] bytes = android.util.Base64.decode(imageBase64, android.util.Base64.DEFAULT);
                intruderBmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            } catch (Exception ignored) {}
        }

        Intent openIntent = new Intent(context, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        openIntent.putExtra("sentry_alert", true);

        PendingIntent pi = PendingIntent.getActivity(
                context,
                9999,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        android.app.Notification publicSentry = new NotificationCompat.Builder(context, SENTRY_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle("Bridge Remote")
                .setContentText("Security alert — unlock phone to view")
                .build();

        NotificationCompat.Builder builder = new NotificationCompat.Builder(context, SENTRY_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle(title)
                .setContentText(text)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicSentry)
                .setAutoCancel(true)
                .setContentIntent(pi);

        if (intruderBmp != null) {
            builder.setStyle(new NotificationCompat.BigPictureStyle()
                    .bigPicture(intruderBmp)
                    .setBigContentTitle("🚨 INTRUDER DETECTED NEAR LAPTOP")
                    .setSummaryText("Laptop was auto-locked to protect your data."));
            builder.setLargeIcon(intruderBmp);
        } else {
            builder.setStyle(new NotificationCompat.BigTextStyle().bigText(text));
        }

        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.notify(9999, builder.build());
        }
    }

    public static final String LAPTOP_ALERTS_CHANNEL_ID = "bridge_laptop_alerts";
    public static final String WINDOWS_TOASTS_CHANNEL_ID = "bridge_windows_mirrors";
    public static final int LAPTOP_LOCK_NOTIF_ID = 7701;
    public static final int LAPTOP_POWER_NOTIF_ID = 7702;

    public static void createLaptopEventChannels(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager == null) return;

            NotificationChannel alertCh = new NotificationChannel(
                    LAPTOP_ALERTS_CHANNEL_ID,
                    "Laptop Unlock & Security Alerts",
                    NotificationManager.IMPORTANCE_HIGH
            );
            alertCh.setDescription("Instant heads-up alerts when laptop unlocks or battery is critically low");
            alertCh.enableVibration(true);
            alertCh.setVibrationPattern(new long[]{0, 300, 120, 300});
            alertCh.enableLights(true);
            manager.createNotificationChannel(alertCh);

            NotificationChannel mirrorCh = new NotificationChannel(
                    WINDOWS_TOASTS_CHANNEL_ID,
                    "Windows Activity & Notification Mirror",
                    NotificationManager.IMPORTANCE_DEFAULT
            );
            mirrorCh.setDescription("Lock/Sleep/Charger status and mirrored Windows 11 notifications");
            manager.createNotificationChannel(mirrorCh);
        }
    }

    public static void showLaptopAlertNotification(Context context, org.json.JSONObject eventData) {
        if (eventData == null) return;
        createLaptopEventChannels(context);

        String kind = eventData.optString("kind", "");
        String title = eventData.optString("title", "Laptop Update");
        String body = eventData.optString("body", "");
        boolean isHighPriority = "unlocked".equals(kind) || "remote_connect".equals(kind) || "battery_low".equals(kind);

        String channelId = isHighPriority ? LAPTOP_ALERTS_CHANNEL_ID : WINDOWS_TOASTS_CHANNEL_ID;
        int notifId = ("power_ac".equals(kind) || "power_battery".equals(kind) || "battery_low".equals(kind))
                ? LAPTOP_POWER_NOTIF_ID
                : LAPTOP_LOCK_NOTIF_ID;

        Intent openIntent = new Intent(context, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openPi = PendingIntent.getActivity(
                context,
                notifId,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        android.app.Notification publicAlert = new NotificationCompat.Builder(context, channelId)
                .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                .setContentTitle("Bridge Remote")
                .setContentText("Workstation event — unlock to view")
                .build();

        NotificationCompat.Builder builder = new NotificationCompat.Builder(context, channelId)
                .setSmallIcon(isHighPriority ? android.R.drawable.ic_lock_idle_lock : android.R.drawable.stat_notify_sync)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(isHighPriority ? NotificationCompat.PRIORITY_HIGH : NotificationCompat.PRIORITY_DEFAULT)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicAlert)
                .setAutoCancel(true)
                .setContentIntent(openPi);

        if ("unlocked".equals(kind) || "remote_connect".equals(kind)) {
            Intent lockIntent = new Intent(context, BridgeService.class);
            lockIntent.setAction("ACTION_LOCK_PC");
            lockIntent.putExtra("cancel_notif_id", notifId);
            PendingIntent lockPi = PendingIntent.getService(
                    context,
                    7710,
                    lockIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
            );

            Intent camIntent = new Intent(context, MainActivity.class);
            camIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            camIntent.putExtra("open_cam_stream", true);
            PendingIntent camPi = PendingIntent.getActivity(
                    context,
                    7711,
                    camIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
            );

            builder.addAction(android.R.drawable.ic_lock_power_off, "Lock PC", lockPi)
                   .addAction(android.R.drawable.ic_menu_view, "Live Cam", camPi);
        }

        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.notify(notifId, builder.build());
        }
    }

    public static void showWindowsToastNotification(Context context, org.json.JSONObject toastData) {
        if (toastData == null) return;
        createLaptopEventChannels(context);

        String app = toastData.optString("app", "Windows");
        String title = toastData.optString("title", "");
        String body = toastData.optString("body", "");

        String contentTitle = title.isEmpty() ? app : (app + " • " + title);
        String contentText = body.isEmpty() ? title : body;

        Intent openIntent = new Intent(context, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int notifId = 7800 + (Math.abs((app + ":" + title).hashCode()) % 20);

        PendingIntent pi = PendingIntent.getActivity(
                context,
                notifId,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        android.app.Notification publicToast = new NotificationCompat.Builder(context, WINDOWS_TOASTS_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle("Bridge Remote")
                .setContentText("Desktop notification — unlock to read")
                .build();

        NotificationCompat.Builder builder = new NotificationCompat.Builder(context, WINDOWS_TOASTS_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(contentTitle)
                .setContentText(contentText)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(contentText))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicToast)
                .setAutoCancel(true)
                .setContentIntent(pi);

        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.notify(notifId, builder.build());
        }
    }

    public static void showResumePromptNotification(Context context) {
        createLaptopEventChannels(context);
        Intent openIntent = new Intent(context, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(
                context, 7799, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        NotificationCompat.Builder builder = new NotificationCompat.Builder(context, WINDOWS_TOASTS_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("Bridge Listener Paused by System")
                .setContentText("Tap to resume background workstation link")
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setAutoCancel(true)
                .setContentIntent(pi);

        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.notify(7799, builder.build());
        }
    }
}

