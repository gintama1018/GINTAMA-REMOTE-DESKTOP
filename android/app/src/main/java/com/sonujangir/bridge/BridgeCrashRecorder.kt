package com.sonujangir.bridge

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Installs a process-wide UncaughtExceptionHandler so release crashes on any thread
 * (Main/Compose, OkHttp WebSocket, Coroutines, or Service) are synchronously persisted
 * and displayed in-app with one-tap copy on next launch.
 */
object BridgeCrashRecorder {
    private const val PREF_NAME = "bridge_crash_v1"
    private const val KEY_TRACE = "last_crash_trace"
    private const val CRASH_FILE = "bridge_last_crash.txt"
    private const val MAX_TRACE_CHARS = 12000

    private val installed = AtomicBoolean(false)

    @JvmStatic
    fun install(context: Context) {
        val appCtx = context.applicationContext ?: return
        if (!installed.compareAndSet(false, true)) return

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                persistCrash(appCtx, thread, throwable)
            } catch (_: Throwable) {
            }
            if (previous != null && previous !== Thread.getDefaultUncaughtExceptionHandler()) {
                previous.uncaughtException(thread, throwable)
            }
        }
    }

    private fun persistCrash(context: Context, thread: Thread, throwable: Throwable) {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.US).format(Date())
        val pkgInfo = try {
            context.packageManager.getPackageInfo(context.packageName, 0)
        } catch (_: Exception) {
            null
        }
        val versionStr = pkgInfo?.versionName ?: "unknown"
        val header = buildString {
            appendLine("Bridge Remote Crash Report")
            appendLine("Time: $ts")
            appendLine("Version: $versionStr (SDK ${Build.VERSION.SDK_INT})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Thread: ${thread.name}")
            appendLine("----------------------------------------")
            append(Log.getStackTraceString(throwable))
        }.take(MAX_TRACE_CHARS)

        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_TRACE, header)
            .commit()

        try {
            File(context.filesDir, CRASH_FILE).writeText(header)
        } catch (_: Throwable) {
        }
    }

    @JvmStatic
    fun getLastCrash(context: Context): String? {
        val appCtx = context.applicationContext ?: return null
        val fromPrefs = try {
            appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getString(KEY_TRACE, null)
        } catch (_: Throwable) {
            null
        }
        if (!fromPrefs.isNullOrBlank()) return fromPrefs
        return try {
            val f = File(appCtx.filesDir, CRASH_FILE)
            if (f.exists()) f.readText().takeIf { it.isNotBlank() } else null
        } catch (_: Throwable) {
            null
        }
    }

    @JvmStatic
    fun clearLastCrash(context: Context) {
        val appCtx = context.applicationContext ?: return
        try {
            appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_TRACE)
                .commit()
        } catch (_: Throwable) {
        }
        try {
            File(appCtx.filesDir, CRASH_FILE).delete()
        } catch (_: Throwable) {
        }
    }
}
