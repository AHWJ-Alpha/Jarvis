# Jarvis release rules (R8 / ProGuard)
-keepattributes JavascriptInterface, *Annotation*, Signature, InnerClasses, EnclosingMethod

# WebView JS Bridge called from web/src/*.mjs
-keepclassmembers class com.jarvis.app.MainActivity$JarvisNativeBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.jarvis.app.MainActivity$JarvisNativeBridge { *; }

# WorkManager & BroadcastReceiver classes instantiated via reflection
-keep class com.jarvis.app.runtime.DaemonTickWorker { *; }
-keep class com.jarvis.app.runtime.AutomationWorker { *; }
-keep class * extends androidx.work.CoroutineWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# ML Kit Chinese OCR
-keep class com.google.mlkit.** { *; }
-dontwarn com.google.mlkit.**

# Shizuku AIDL UserService
-keep class com.jarvis.app.runtime.ShizukuShellUserService { *; }
-keep class com.jarvis.app.runtime.IShizukuShellService { *; }
-keep class com.jarvis.app.runtime.IShizukuShellService$** { *; }
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**
