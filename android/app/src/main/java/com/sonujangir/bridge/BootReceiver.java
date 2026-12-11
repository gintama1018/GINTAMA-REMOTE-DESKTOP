package com.sonujangir.bridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Log;

import androidx.core.content.ContextCompat;

/**
 * Re-schedules Bridge watchdog and restores service cleanly after device reboot or app update,
 * respecting Android 15 (API 35) BOOT_COMPLETED foreground service restrictions.
 */
public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "BridgeBootReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }

        SharedPreferences prefs = context.getSharedPreferences("bridge_prefs", Context.MODE_PRIVATE);
        String relayHost = prefs.getString("relay_host", "");
        String powerMode = prefs.getString("power_mode", "instant");
        if (relayHost.trim().isEmpty()) return;

        BridgeWatchdogWorker.schedulePeriodic(context);

        if (!"instant".equals(powerMode)) {
            Log.i(TAG, "Power mode=" + powerMode + "; watchdog scheduled without permanent FGS");
            return;
        }

        // Android 15 prohibits starting dataSync FGS directly from BOOT_COMPLETED;
        // try on MY_PACKAGE_REPLACED or older Android, and fall back safely to notification/worker.
        if (Build.VERSION.SDK_INT < 35 || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            try {
                Intent svc = new Intent(context, BridgeService.class);
                ContextCompat.startForegroundService(context, svc);
            } catch (Exception e) {
                Log.w(TAG, "Deferred FGS start due to OS background restriction: " + e.getMessage());
            }
        } else {
            NotificationHelper.showResumePromptNotification(context);
        }
    }
}
