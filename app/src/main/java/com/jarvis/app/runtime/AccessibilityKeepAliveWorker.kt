package com.jarvis.app.runtime

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

class AccessibilityKeepAliveWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        runCatching {
            JarvisBridgeService.start(applicationContext)
        }
        runCatching {
            ShizukuBridge.initPackage(applicationContext)
            val a11y = AccessibilityStartupManager(applicationContext)
            if (a11y.autoConnect && (!a11y.isEnabled() || !a11y.isServiceBound())) {
                val msg = a11y.ensureAliveWithPrivilegedShell()
                Log.i("JarvisA11yWorker", "Periodic keep-alive: $msg")
            }
        }
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "jarvis_accessibility_keepalive"

        fun schedule(context: Context) {
            runCatching {
                val req = PeriodicWorkRequestBuilder<AccessibilityKeepAliveWorker>(15, TimeUnit.MINUTES)
                    .build()
                WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                    WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    req
                )
            }
        }
    }
}
