package com.sonujangir.bridge

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.util.Base64
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.sonujangir.bridge.ui.*
import com.sonujangir.bridge.ui.theme.BridgeColors
import com.sonujangir.bridge.ui.theme.BridgeTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale

class MainActivity : AppCompatActivity(), BridgeService.ServiceCallback {

    companion object {
        private const val TAG = "BridgeMainActivity"
        private const val MAX_FILE_BYTES = 8L * 1024L * 1024L
    }

    private val vm: BridgeViewModel by viewModels()
    private var wasDesktopConnected = false

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            vm.postNotice("Enable notification permission to receive approval alerts")
        }
    }

    private val pickFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) uploadSelectedUri(uri)
    }

    private fun service(): BridgeService? = BridgeService.getInstance()

    private val actions = object : BridgeActions {
        override fun requestAllowWithBiometrics(rid: String, grantMinutes: Int) {
            launchBiometricAllow(rid, grantMinutes)
        }

        override fun sendDenyDecision(rid: String, denyPrefixPattern: String) {
            val client = service()?.bridgeClient
            if (client == null) {
                vm.postNotice("Service disconnected; cannot send Deny")
                return
            }
            val ok = client.sendDecisionWithDenyRule(rid, "deny", denyPrefixPattern)
            if (ok) {
                vm.recordLocalDecision(rid, "denied_remote")
                vm.postNotice(if (denyPrefixPattern.isNotEmpty()) "Denied & Deny-rule queued" else "Denied command")
            } else {
                vm.postNotice("Deny queued in outbox")
            }
        }

        override fun reconnectRelay() {
            val svc = service()
            if (svc?.bridgeClient != null) {
                svc.bridgeClient.reconnectIfNeeded()
                svc.bridgeClient.connect()
                vm.postNotice("Reconnecting Relay tunnel...")
            } else {
                startBridgeService()
            }
        }

        override fun refreshStats() {
            service()?.bridgeClient?.fetchSystemStats()
                ?: vm.postNotice("Service not ready")
        }

        override fun lockLaptop() {
            service()?.bridgeClient?.lockLaptop()
        }

        override fun sleepDisplay() {
            service()?.bridgeClient?.sleepDisplay()
        }

        override fun wakeDisplay() {
            service()?.bridgeClient?.wakeDisplay()
        }

        override fun toggleMute() {
            service()?.bridgeClient?.toggleMute()
        }

        override fun setVolume(percent: Int) {
            service()?.bridgeClient?.setVolume(percent.coerceIn(0, 100))
        }

        override fun captureScreenshot() {
            service()?.bridgeClient?.captureScreenshot()
        }

        override fun toggleScreenStream(start: Boolean) {
            val svc = service() ?: return
            if (start) {
                val url = svc.startLiveStream("screen")
                if (url != null) {
                    vm.setStreamActive("screen", true)
                } else {
                    vm.postNotice("Workstation offline — cannot start screen stream")
                }
            } else {
                svc.stopLiveStream("screen")
                vm.setStreamActive("screen", false)
            }
        }

        override fun saveImage(bmp: ImageBitmap?) {
            if (bmp == null) {
                vm.postNotice("No frame to save")
                return
            }
            saveBitmapToGallery(bmp)
        }

        override fun toggleSentry(arm: Boolean) {
            val c = service()?.bridgeClient ?: return
            if (arm) c.startSentry(24) else c.stopSentry()
        }

        override fun toggleCamStream(start: Boolean) {
            val svc = service() ?: return
            if (start) {
                val url = svc.startLiveStream("camera")
                if (url != null) {
                    vm.setStreamActive("camera", true)
                } else {
                    vm.postNotice("Workstation offline — cannot start camera stream")
                }
            } else {
                svc.stopLiveStream("camera")
                vm.setStreamActive("camera", false)
            }
        }

        override fun requestCamPeek() {
            service()?.bridgeClient?.requestCamPeek()
        }

        override fun dismissSentryAlert() {
            vm.dismissSentryAlert()
        }

        override fun fetchClipboard() {
            service()?.bridgeClient?.fetchLaptopClipboard()
        }

        override fun sendClipboardToPc(text: String) {
            val clean = text.trim()
            if (clean.isEmpty()) return
            service()?.bridgeClient?.setLaptopClipboard(clean)
            vm.postNotice("Sent clipboard text to workstation")
        }

        override fun copyToPhoneClipboard(text: String) {
            if (text.isEmpty()) return
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("Bridge PC Clipboard", text))
            vm.postNotice("Copied to phone clipboard")
        }

        override fun pickAndSendFile() {
            pickFileLauncher.launch(arrayOf("*/*"))
        }

        override fun fetchPcFiles() {
            service()?.bridgeClient?.fetchPcFiles()
        }

        override fun downloadPcFile(name: String) {
            vm.setTransferProgress(name, 25)
            service()?.bridgeClient?.downloadPcFile(name)
        }

        override fun fetchRunningApps() {
            service()?.bridgeClient?.fetchRunningApps()
        }

        override fun closeApp(pid: Int, force: Boolean) {
            service()?.bridgeClient?.closeApp(pid, force)
        }

        override fun pingRelayHealth() {
            val host = vm.uiState.value.pairing.relayHost.ifEmpty {
                service()?.bridgeClient?.relayHost ?: ""
            }
            vm.pingRelayHealth(host)
        }

        override fun scanQrCode() {
            launchQrScanner()
        }

        override fun pairFromUri(uri: String) {
            val clean = uri.trim()
            if (clean.isEmpty()) return
            val c = service()?.bridgeClient
            if (c == null) {
                vm.postNotice("Start Bridge service before pairing")
                return
            }
            val ok = c.startPairingFromUri(clean)
            if (!ok) {
                vm.postNotice("Invalid pairing URI or expired ticket")
            } else {
                vm.postNotice("Starting SAS handshake...")
            }
        }

        override fun confirmSasMatch() {
            service()?.bridgeClient?.confirmPairing()
        }

        override fun abortSasPairing() {
            service()?.bridgeClient?.abortPairing()
            vm.clearSasModal()
            vm.postNotice("Pairing aborted")
        }

        override fun revokePairing() {
            service()?.bridgeClient?.revokeCurrentPairing()
            vm.syncFromService(this@MainActivity)
            vm.postNotice("Pairing revoked")
        }

        override fun saveRelaySettings(host: String, token: String, devId: String, peerId: String) {
            val prefs = getSharedPreferences("bridge_prefs", Context.MODE_PRIVATE)
            prefs.edit()
                .putString("relay_host", host.trim())
                .putString("relay_auth_token", token.trim())
                .apply()
            val c = service()?.bridgeClient
            if (c != null) {
                c.setRelayHost(host.trim())
                c.setAuthToken(token.trim())
                c.setDeviceIds(devId.trim(), peerId.trim())
                c.disconnect()
                c.connect()
            }
            vm.syncFromService(this@MainActivity)
            vm.postNotice("Saved tunnel configuration & reconnecting")
        }

        override fun setToastMirror(enabled: Boolean) {
            service()?.setToastMirrorEnabled(enabled)
            vm.syncFromService(this@MainActivity)
        }

        override fun setPowerMode(mode: String) {
            service()?.bridgeClient?.setPowerMode(mode)
            vm.syncFromService(this@MainActivity)
            vm.postNotice("Power profile: ${mode.uppercase(Locale.US)}")
        }

        override fun requestBatteryExemption() {
            openBatteryExemptionSettings()
        }

        override fun openOemAutostart() {
            openXiaomiOrSystemAutostart()
        }

        override fun syncPolicyAndAudit() {
            val c = service()?.bridgeClient ?: return
            c.fetchPolicyState()
            c.fetchAuditLog(40, "")
        }

        override fun addDenyRule(pattern: String) {
            val clean = pattern.trim()
            if (clean.isEmpty()) return
            service()?.bridgeClient?.addDenyRule(clean, "prefix", "Added from phone UI")
        }

        override fun removeDenyRule(id: String) {
            service()?.bridgeClient?.removeDenyRule(id)
        }

        override fun revokeGrant(id: String) {
            service()?.bridgeClient?.revokeGrant(id)
        }

        override fun searchLocalHistory(query: String) {
            vm.refreshLocalHistory(query)
        }

        override fun copyCrashTrace(trace: String) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("Bridge Crash Report", trace))
            vm.postNotice("Crash trace copied to clipboard")
        }

        override fun dismissCrashReport() {
            vm.dismissLastCrash(this@MainActivity)
        }

        override fun vibrate(ms: Int) {
            performHaptic(ms)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        BridgeCrashRecorder.install(applicationContext)
        super.onCreate(savedInstanceState)

        BridgeService.setPendingCallback(this)
        vm.loadLastCrash(this)
        requestNotificationPermissionIfNeeded()
        startBridgeService()

        setContent {
            val state by vm.uiState.collectAsStateWithLifecycle(lifecycleOwner = this@MainActivity)
            val screenshotBmp by vm.screenshotBitmap.collectAsStateWithLifecycle(lifecycleOwner = this@MainActivity)
            val screenStreamBmp by vm.screenStreamBitmap.collectAsStateWithLifecycle(lifecycleOwner = this@MainActivity)
            val camBmp by vm.camBitmap.collectAsStateWithLifecycle(lifecycleOwner = this@MainActivity)

            BridgeTheme {
                BridgeAppScaffold(
                    state = state,
                    screenshotBitmap = screenshotBmp,
                    screenStreamBitmap = screenStreamBmp,
                    camBitmap = camBmp,
                    actions = actions,
                    vm = vm
                )
            }
        }

        handleIntentExtras(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntentExtras(intent)
    }

    override fun onResume() {
        super.onResume()
        val svc = service()
        if (svc != null) {
            svc.setActivityCallback(this)
            svc.setActivityVisible(true)
        } else {
            BridgeService.setPendingCallback(this)
            startBridgeService()
        }
        vm.syncFromService(this)
        vm.loadLastCrash(this)

        svc?.consumePendingApproval()?.let { vm.onApprovalRequest(it) }
        svc?.consumePendingSentryAlert()?.let { vm.onSentryAlert(it) }

        val client = svc?.bridgeClient
        if (client != null && client.isDesktopConnected) {
            client.fetchSystemStats()
            client.fetchPolicyState()
        }
    }

    override fun onPause() {
        super.onPause()
        service()?.let {
            it.setActivityVisible(false)
            it.stopAllStreams()
        }
        vm.setStreamActive("screen", false)
        vm.setStreamActive("camera", false)
    }

    override fun onDestroy() {
        service()?.clearActivityCallback(this)
        BridgeService.setPendingCallback(null)
        super.onDestroy()
    }

    private fun startBridgeService() {
        try {
            val svcIntent = Intent(this, BridgeService::class.java)
            ContextCompat.startForegroundService(this, svcIntent)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed starting BridgeService: ${t.message}")
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun handleIntentExtras(intent: Intent?) {
        if (intent == null) return
        val openRid = intent.getStringExtra("open_rid")
        if (!openRid.isNullOrEmpty()) {
            val matching = service()?.getApprovalByRid(openRid)
            if (matching != null) {
                vm.onApprovalRequest(matching)
            } else {
                vm.focusApproval(openRid)
            }
        }
        if (intent.getBooleanExtra("sentry_alert", false)) {
            service()?.consumePendingSentryAlert()?.let { vm.onSentryAlert(it) }
        }
        if (intent.getBooleanExtra("open_cam_stream", false)) {
            vm.selectTab(BottomTab.CONTROLS)
            actions.toggleCamStream(true)
        }
        val data = intent.data
        if (data != null && "bridge".equals(data.scheme, ignoreCase = true)) {
            actions.pairFromUri(data.toString())
        }
    }

    private fun launchBiometricAllow(rid: String, grantMinutes: Int) {
        val svc = service()
        val client = svc?.bridgeClient
        if (svc == null || client == null) {
            vm.postNotice("Bridge service offline")
            vm.resetSliderStatus()
            return
        }

        val item = svc.getApprovalByRid(rid)
        if (item == null) {
            vm.postNotice("Approval expired or missing")
            vm.onApprovalExpired(rid)
            return
        }
        if (!item.digestMatches || item.localDigest.isNullOrEmpty()) {
            vm.postNotice("Security policy: unverified digest rejected")
            vm.resetSliderStatus()
            return
        }
        if (item.currentRemainingMs <= 0L) {
            vm.postNotice("Approval timer expired")
            vm.onApprovalExpired(rid)
            return
        }

        val bm = BiometricManager.from(this)
        val canAuth = bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)
        if (canAuth != BiometricManager.BIOMETRIC_SUCCESS) {
            vm.postNotice("Strong biometrics (Fingerprint/Face Class 3) required to Allow")
            vm.resetSliderStatus()
            return
        }

        val sig = try {
            Phase1Crypto.initDecisionSignature()
        } catch (kpe: KeyPermanentlyInvalidatedException) {
            try {
                Phase1Crypto.resetDecisionKeyPair()
            } catch (_: Exception) {
            }
            vm.postNotice("Biometrics changed; reset KeyStore decision key — retry")
            vm.resetSliderStatus()
            return
        } catch (e: Exception) {
            vm.postNotice("Hardware keystore error: ${e.message}")
            vm.resetSliderStatus()
            return
        }

        vm.setSliderPendingText("Awaiting Biometrics...")
        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(
            this,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    super.onAuthenticationSucceeded(result)
                    val authSig = result.cryptoObject?.signature
                    if (authSig == null) {
                        vm.postNotice("Biometric CryptoObject missing")
                        vm.resetSliderStatus()
                        return
                    }
                    if (item.currentRemainingMs <= 0L) {
                        vm.postNotice("Request expired during authentication")
                        vm.onApprovalExpired(rid)
                        return
                    }
                    try {
                        val sigB64 = Phase1Crypto.signDecisionPayload(
                            authSig,
                            item.rid,
                            item.localDigest,
                            "allow",
                            item.expMs,
                            client.deviceId
                        )
                        val grantSpec = if (grantMinutes > 0 && item.risk?.grantEligible == true) {
                            JSONObject().put("scope", "prefix").put("minutes", grantMinutes)
                        } else null

                        vm.setSliderPendingText("Sending Signed Allow...")
                        val sent = client.sendSignedDecision(
                            item.rid,
                            "allow",
                            item.localDigest,
                            item.expMs,
                            sigB64,
                            grantSpec
                        )
                        vm.recordLocalDecision(item.rid, if (sent) "allowed_remote" else "queued_outbox")
                        if (!sent) {
                            vm.postNotice("Signed Allow queued in outbox")
                        }
                    } catch (e: Exception) {
                        vm.postNotice("Signing failed: ${e.message}")
                        vm.resetSliderStatus()
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    super.onAuthenticationError(errorCode, errString)
                    vm.resetSliderStatus()
                    if (errorCode != BiometricPrompt.ERROR_NEGATIVE_BUTTON &&
                        errorCode != BiometricPrompt.ERROR_USER_CANCELED
                    ) {
                        vm.postNotice("Biometric error: $errString")
                    }
                }

                override fun onAuthenticationFailed() {
                    super.onAuthenticationFailed()
                    performHaptic(35)
                }
            }
        )

        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Sign Workstation Approval")
            .setSubtitle(item.command.take(72))
            .setDescription("KeyStore ECDSA signature · ${item.rid.take(12)}")
            .setNegativeButtonText("Cancel")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .build()

        prompt.authenticate(info, BiometricPrompt.CryptoObject(sig))
    }

    private fun launchQrScanner() {
        val options = GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .enableAutoZoom()
            .build()
        val scanner = GmsBarcodeScanning.getClient(this, options)
        scanner.startScan()
            .addOnSuccessListener { barcode ->
                val raw = barcode.rawValue
                if (!raw.isNullOrEmpty()) {
                    actions.pairFromUri(raw)
                } else {
                    vm.postNotice("Empty QR payload")
                }
            }
            .addOnFailureListener { e ->
                vm.postNotice("QR Scanner failed: ${e.message}. Paste bridge:// URI below.")
            }
    }

    private fun uploadSelectedUri(uri: Uri) {
        val client = service()?.bridgeClient
        if (client == null || !client.isDesktopConnected) {
            vm.postNotice("Workstation offline — cannot send file")
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                var rawName = "upload_${System.currentTimeMillis()}.bin"
                var fileSize = -1L
                contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (nameIdx >= 0) rawName = cursor.getString(nameIdx) ?: rawName
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) fileSize = cursor.getLong(sizeIdx)
                    }
                }
                if (fileSize > MAX_FILE_BYTES) {
                    runOnUiThread { vm.postNotice("File exceeds 8 MB channel cap") }
                    return@launch
                }
                val safeName = rawName.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1F]"), "_").take(120)
                runOnUiThread { vm.setTransferProgress(safeName, 20) }

                val bytes = contentResolver.openInputStream(uri)?.use { input: InputStream ->
                    readBoundedBytes(input, MAX_FILE_BYTES)
                }
                if (bytes == null) {
                    runOnUiThread {
                        vm.setTransferProgress(safeName, null)
                        vm.postNotice("File too large or unreadable (> 8 MB)")
                    }
                    return@launch
                }
                runOnUiThread { vm.setTransferProgress(safeName, 60) }
                val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                val sent = client.sendFileToLaptop(safeName, b64)
                runOnUiThread {
                    if (!sent) {
                        vm.setTransferProgress(safeName, null)
                        vm.postNotice("Upload failed: workstation disconnected")
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    vm.setTransferProgress("upload", null)
                    vm.postNotice("Upload error: ${e.message}")
                }
            }
        }
    }

    private fun readBoundedBytes(input: InputStream, maxBytes: Long): ByteArray? {
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(16384)
        var total = 0L
        while (true) {
            val r = input.read(buf)
            if (r == -1) break
            total += r
            if (total > maxBytes) return null
            baos.write(buf, 0, r)
        }
        return baos.toByteArray()
    }

    private fun saveBitmapToGallery(bmp: ImageBitmap) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val androidBmp = bmp.asAndroidBitmap()
                val name = "Bridge_${System.currentTimeMillis()}.png"
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/BridgeRemote")
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        androidBmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        values.clear()
                        values.put(MediaStore.Images.Media.IS_PENDING, 0)
                        contentResolver.update(uri, values, null, null)
                    }
                    runOnUiThread { vm.postNotice("Saved to Pictures/BridgeRemote/$name") }
                } else {
                    runOnUiThread { vm.postNotice("MediaStore insert failed") }
                }
            } catch (e: Exception) {
                runOnUiThread { vm.postNotice("Save failed: ${e.message}") }
            }
        }
    }

    private fun openBatteryExemptionSettings() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null && pm.isIgnoringBatteryOptimizations(packageName)) {
                vm.postNotice("Battery optimization already unrestricted")
                vm.syncFromService(this)
                return
            }
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                vm.postNotice("Open System Settings -> Battery -> Unrestricted")
            }
        }
    }

    private fun openXiaomiOrSystemAutostart() {
        val candidates = listOf(
            Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
            Intent("miui.intent.action.APP_PERM_EDITOR").putExtra("extra_pkgname", packageName),
            Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")),
            Intent().setComponent(ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"))
        )
        for (c in candidates) {
            try {
                startActivity(c)
                return
            } catch (_: Exception) {
            }
        }
        try {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                }
            )
        } catch (_: Exception) {
            Toast.makeText(this, "Enable Autostart in system App Info", Toast.LENGTH_SHORT).show()
        }
    }

    private fun performHaptic(ms: Int) {
        try {
            val dur = ms.toLong().coerceIn(5L, 180L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vmgr = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vmgr?.defaultVibrator?.vibrate(VibrationEffect.createOneShot(dur, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                val v = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                v?.vibrate(VibrationEffect.createOneShot(dur, VibrationEffect.DEFAULT_AMPLITUDE))
            }
        } catch (_: Exception) {
        }
    }

    // ---- BridgeService.ServiceCallback ----

    override fun onConnectionStateChanged(isRelayConnected: Boolean, isDesktopConnected: Boolean) {
        runOnUiThread {
            vm.onConnectionStateChanged(isRelayConnected, isDesktopConnected)
            if (isDesktopConnected && !wasDesktopConnected) {
                service()?.bridgeClient?.let { c ->
                    c.fetchSystemStats()
                    c.fetchPolicyState()
                }
            }
            wasDesktopConnected = isDesktopConnected
        }
    }

    override fun onApprovalRequest(item: ApprovalItem) {
        runOnUiThread { vm.onApprovalRequest(item) }
    }

    override fun onApprovalExpired(rid: String) {
        runOnUiThread { vm.onApprovalExpired(rid) }
    }

    override fun onAppsListReceived(apps: List<AppItem>) {
        runOnUiThread { vm.onAppsListReceived(apps) }
    }

    override fun onSystemStatsReceived(statsText: String) {}

    override fun onSystemStatsData(statsJson: JSONObject) {
        runOnUiThread { vm.onSystemStatsData(statsJson) }
    }

    override fun onScreenshotReceived(imageBytes: ByteArray) {
        runOnUiThread { vm.onScreenshotReceived(imageBytes) }
    }

    override fun onClipboardReceived(text: String) {
        runOnUiThread { vm.onClipboardReceived(text) }
    }

    override fun onFileTransferComplete(filename: String, success: Boolean, message: String) {
        runOnUiThread {
            vm.setTransferProgress(filename, null)
            vm.postNotice(if (success) "Sent $filename to workstation" else "Transfer failed: $message")
        }
    }

    override fun onPcFilesListReceived(files: JSONArray) {
        runOnUiThread { vm.onPcFilesList(files) }
    }

    override fun onFileDownloadedFromPc(filename: String, fileBytes: ByteArray) {
        runOnUiThread {
            vm.setTransferProgress(filename, null)
            vm.postNotice("Downloaded to Downloads/BridgeFiles/$filename")
        }
    }

    override fun onActionSuccess(message: String) {
        runOnUiThread { vm.postNotice(message) }
    }

    override fun onActionError(errorMessage: String) {
        runOnUiThread { vm.onActionError(errorMessage) }
    }

    override fun onSentryAlert(alertData: JSONObject) {
        runOnUiThread { vm.onSentryAlert(alertData) }
    }

    override fun onCamPeekReceived(imageBytes: ByteArray) {
        runOnUiThread { vm.onCamPeekReceived(imageBytes) }
    }

    override fun onSentryStateChanged(armed: Boolean, message: String) {
        runOnUiThread { vm.onSentryStateChanged(armed, message) }
    }

    override fun onStreamFrame(streamType: Int, jpegBytes: ByteArray) {
        vm.onStreamFrame(streamType, jpegBytes)
    }

    override fun onStreamStats(stream: String, fps: Int) {
        vm.onStreamStats(stream, fps)
    }

    override fun onLaptopEvent(eventData: JSONObject) {
        runOnUiThread { vm.onLaptopEvent(eventData) }
    }

    override fun onWindowsToast(toastData: JSONObject) {
        runOnUiThread { vm.onWindowsToast(toastData) }
    }

    override fun onApprovalAck(rid: String, state: String) {
        runOnUiThread { vm.onApprovalAck(rid, state) }
    }

    override fun onPairingSasReady(
        ticket: String,
        desktopId: String,
        desktopName: String,
        desktopPubPem: String,
        sasCode: String
    ) {
        runOnUiThread {
            vm.onPairingSasReady(ticket, desktopId, desktopName, desktopPubPem, sasCode)
        }
    }

    override fun onPairingBound(desktopId: String, desktopName: String, desktopPubPem: String) {
        runOnUiThread {
            vm.clearSasModal()
            vm.syncFromService(this@MainActivity)
            vm.postNotice("Paired securely with $desktopName")
            service()?.bridgeClient?.fetchPolicyState()
        }
    }

    override fun onPairingError(errorMessage: String) {
        runOnUiThread {
            vm.clearSasModal()
            vm.postNotice("Pairing failed: $errorMessage")
        }
    }

    override fun onPairingRevoked(peerId: String) {
        runOnUiThread {
            vm.clearSasModal()
            vm.syncFromService(this@MainActivity)
            vm.postNotice("Pairing revoked ($peerId)")
        }
    }

    override fun onCapabilitiesUpdated(capabilitiesJson: JSONObject) {
        runOnUiThread { vm.onCapabilitiesUpdated(capabilitiesJson) }
    }

    override fun onAuditData(auditData: JSONObject) {
        runOnUiThread { vm.onAuditData(auditData) }
    }

    override fun onPolicyData(policyData: JSONObject) {
        runOnUiThread { vm.onPolicyData(policyData) }
    }
}

@Composable
private fun BridgeAppScaffold(
    state: BridgeUiState,
    screenshotBitmap: ImageBitmap?,
    screenStreamBitmap: ImageBitmap?,
    camBitmap: ImageBitmap?,
    actions: BridgeActions,
    vm: BridgeViewModel
) {
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(state.snackbarMessage) {
        val msg = state.snackbarMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message = msg, duration = SnackbarDuration.Short)
        vm.clearSnackbar()
    }

    Scaffold(
        containerColor = BridgeColors.SurfaceWarm,
        snackbarHost = {
            SnackbarHost(hostState = snackbarHostState) { data ->
                Snackbar(
                    snackbarData = data,
                    containerColor = BridgeColors.InkEspresso,
                    contentColor = Color.White,
                    shape = MaterialTheme.shapes.large
                )
            }
        },
        topBar = {
            BridgeTopBar(
                relayConnected = state.relayConnected,
                desktopConnected = state.desktopConnected,
                onPillClick = { actions.reconnectRelay() },
                onSettingsClick = { vm.selectTab(BottomTab.SETTINGS) },
                onTunnelsClick = { vm.selectTab(BottomTab.TUNNELS) }
            )
        },
        bottomBar = {
            Column {
                HorizontalDivider(thickness = 1.dp, color = BridgeColors.OutlineWarm.copy(alpha = 0.5f))
                NavigationBar(
                    containerColor = BridgeColors.CardWhite,
                    tonalElevation = 0.dp
                ) {
                    BottomTab.entries.forEach { tab ->
                        val selected = state.activeTab == tab
                        val badgeCount = if (tab == BottomTab.AUTHORIZE) state.approvalQueue.size else 0
                        NavigationBarItem(
                            selected = selected,
                            onClick = { vm.selectTab(tab) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = BridgeColors.PrimaryTerracotta,
                                selectedTextColor = BridgeColors.PrimaryTerracotta,
                                indicatorColor = BridgeColors.PrimaryFixed,
                                unselectedIconColor = BridgeColors.MutedWarm,
                                unselectedTextColor = BridgeColors.MutedWarm
                            ),
                            icon = {
                                if (badgeCount > 0) {
                                    BadgedBox(
                                        badge = {
                                            Badge(
                                                containerColor = BridgeColors.PrimaryTerracotta,
                                                contentColor = Color.White
                                            ) {
                                                Text(badgeCount.toString(), fontSize = 9.sp)
                                            }
                                        }
                                    ) {
                                        Icon(tabIcon(tab), contentDescription = tab.label, modifier = Modifier.size(21.dp))
                                    }
                                } else {
                                    Icon(tabIcon(tab), contentDescription = tab.label, modifier = Modifier.size(21.dp))
                                }
                            },
                            label = {
                                Text(
                                    text = tab.label,
                                    fontSize = 10.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(BridgeColors.SurfaceWarm)
                .padding(innerPadding)
        ) {
            when (state.activeTab) {
                BottomTab.AUTHORIZE -> AuthorizeScreen(
                    state = state,
                    actions = actions,
                    onToggleGrant = { vm.toggleGrantMinutes() },
                    onCycleQueue = { vm.cycleApprovalQueue() }
                )
                BottomTab.CONTROLS -> ControlsScreen(
                    state = state,
                    screenshotBitmap = screenshotBitmap,
                    screenStreamBitmap = screenStreamBitmap,
                    camBitmap = camBitmap,
                    actions = actions
                )
                BottomTab.APPS -> AppsScreen(
                    state = state,
                    actions = actions,
                    onSearchChange = { vm.setAppSearch(it) },
                    onFilterChange = { vm.setAppFilter(it) }
                )
                BottomTab.TUNNELS -> TunnelsScreen(
                    state = state,
                    actions = actions,
                    onClearLogs = { vm.clearLogs() }
                )
                BottomTab.SETTINGS -> SettingsScreen(
                    state = state,
                    actions = actions
                )
            }
        }
    }

    state.sasModal?.let { sas ->
        SasVerificationDialog(
            sas = sas,
            onConfirm = { actions.confirmSasMatch() },
            onAbort = { actions.abortSasPairing() }
        )
    }

    state.sentryAlertModal?.let { alert ->
        SentryEmergencyDialog(
            alert = alert,
            onDismiss = { actions.dismissSentryAlert() },
            onOpenCam = {
                actions.dismissSentryAlert()
                vm.selectTab(BottomTab.CONTROLS)
                actions.toggleCamStream(true)
            }
        )
    }
}

private fun tabIcon(tab: BottomTab): ImageVector = when (tab) {
    BottomTab.AUTHORIZE -> Icons.Rounded.VerifiedUser
    BottomTab.CONTROLS -> Icons.Rounded.Tune
    BottomTab.APPS -> Icons.Rounded.Apps
    BottomTab.TUNNELS -> Icons.Rounded.Hub
    BottomTab.SETTINGS -> Icons.Rounded.Settings
}
