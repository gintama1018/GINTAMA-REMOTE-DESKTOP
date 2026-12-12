package com.sonujangir.bridge

import android.app.Application

/**
 * Installs crash recording at process creation before Activity, Service, or Worker startup.
 */
class BridgeApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        BridgeCrashRecorder.install(this)
    }
}
