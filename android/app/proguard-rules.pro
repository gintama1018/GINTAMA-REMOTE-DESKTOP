# Preserve WebView JavascriptInterface bridge & reflection attributes under R8
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

-keepclassmembers class com.sonujangir.bridge.** {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.sonujangir.bridge.MainActivity$AndroidBridge { *; }

# Keep AndroidManifest components & WorkManager worker constructors
-keep public class com.sonujangir.bridge.BootReceiver
-keep public class com.sonujangir.bridge.ApprovalActionReceiver
-keep public class com.sonujangir.bridge.BridgeService
-keep public class com.sonujangir.bridge.BridgeWatchdogWorker
-keepclassmembers class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# Preserve JNA + Lazysodium native JNI bindings for X25519 / XChaCha20-Poly1305
-keep class com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.** { *; }
-keep class com.goterl.lazysodium.** { *; }
-dontwarn com.sun.jna.**
-dontwarn com.goterl.lazysodium.**

# OkHttp / Okio optional platform annotations
-dontwarn okio.**
-dontwarn okhttp3.**
-dontwarn javax.annotation.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
