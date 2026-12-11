# Preserve WebView JavascriptInterface methods & JSON/OkHttp compatibility under R8/ProGuard
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

-keepclassmembers class com.sonujangir.bridge.** {
    @android.webkit.JavascriptInterface <methods>;
}

-dontwarn okio.**
-dontwarn okhttp3.**
