# Preserve Kotlin / Compose metadata & reflection attributes under R8
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# Prevent R8 full-mode from stripping reflection-accessed Compose 1.6 CompositionLocals (b/346808608)
-keep public class androidx.compose.ui.platform.AndroidCompositionLocals_androidKt {
    public static *** getLocalLifecycleOwner();
    public static *** getLocalSavedStateRegistryOwner();
}

# Keep AndroidManifest components, ViewModel constructors & WorkManager workers
-keep public class com.sonujangir.bridge.MainActivity
-keep public class com.sonujangir.bridge.BridgeViewModel {
    public <init>(...);
}
-keep public class com.sonujangir.bridge.BootReceiver
-keep public class com.sonujangir.bridge.ApprovalActionReceiver
-keep public class com.sonujangir.bridge.BridgeService
-keep public class com.sonujangir.bridge.BridgeWatchdogWorker
-keepclassmembers class * extends androidx.lifecycle.ViewModel {
    public <init>(...);
}
-keepclassmembers class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# Preserve JNA + Lazysodium native JNI bindings for X25519 / XChaCha20-Poly1305
-keep class com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.** { *; }
-keep class com.goterl.lazysodium.** { *; }
-dontwarn com.sun.jna.**
-dontwarn com.goterl.lazysodium.**
-dontwarn kotlinx.coroutines.**

# OkHttp / Okio optional platform annotations
-dontwarn okio.**
-dontwarn okhttp3.**
-dontwarn javax.annotation.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
