package com.jarvis.app

import android.app.Application
import android.content.Context
import android.os.Build
import com.jarvis.app.runtime.ShizukuBridge
import rikka.shizuku.ShizukuProvider

class JarvisApplication : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        runCatching {
            val procName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) getProcessName() else ""
            val isMainProcess = procName.isBlank() || !procName.contains(":")
            ShizukuProvider.enableMultiProcessSupport(isMainProcess)
        }
    }

    override fun onCreate() {
        super.onCreate()
        ShizukuBridge.initPackage(this)
        com.jarvis.app.runtime.AccessibilityKeepAliveWorker.schedule(this)
    }
}
