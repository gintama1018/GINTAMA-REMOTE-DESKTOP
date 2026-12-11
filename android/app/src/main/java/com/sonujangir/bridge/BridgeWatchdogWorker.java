package com.sonujangir.bridge;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.PowerManager;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import java.util.concurrent.TimeUnit;

/**
 * Periodic reliability watchdog ensuring paired Instant-mode WebSockets recover after OEM kills.
 */
public class BridgeWatchdogWorker extends Worker {

    private static final String TAG = "BridgeWatchdog";
    private static final String WORK_NAME = "bridge_connectivity_watchdog";

    public BridgeWatchdogWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        Context ctx = getApplicationContext();
        SharedPreferences prefs = ctx.getSharedPreferences("bridge_prefs", Context.MODE_PRIVATE);
        String relayHost = prefs.getString("relay_host", "");
        String powerMode = prefs.getString("power_mode", "instant");
        if (relayHost.trim().isEmpty()) {
            return Result.success();
        }

        BridgeService active = BridgeService.getInstance();
        if (active != null) {
            BridgeClient c = active.getBridgeClient();
            if (c != null && !c.isConnected()) {
                c.reconnectIfNeeded();
            }
            return Result.success();
        }

        if (!"instant".equals(powerMode)) {
            return Result.success();
        }

        boolean batteryExempt = false;
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                batteryExempt = pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
            }
        } catch (Exception ignored) {}

        if (batteryExempt || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            try {
                ContextCompat.startForegroundService(ctx, new Intent(ctx, BridgeService.class));
                return Result.success();
            } catch (Exception e) {
                Log.w(TAG, "Watchdog FGS restart blocked by OEM/OS: " + e.getMessage());
            }
        }

        NotificationHelper.showResumePromptNotification(ctx);
        return Result.success();
    }

    public static void schedulePeriodic(Context context) {
        try {
            Constraints constraints = new Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build();
            PeriodicWorkRequest req = new PeriodicWorkRequest.Builder(
                    BridgeWatchdogWorker.class, 15, TimeUnit.MINUTES)
                    .setConstraints(constraints)
                    .build();
            WorkManager.getInstance(context.getApplicationContext())
                    .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, req);
        } catch (Exception e) {
            Log.e(TAG, "Failed scheduling watchdog: " + e.getMessage());
        }
    }
}
