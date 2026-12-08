package com.jarvis.app.runtime

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

class DaemonTickWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        DaemonAlarmReceiver.ensureServiceAndDispatchTick(applicationContext)
        Result.success()
    }
}

/**
 * 与 Android AlarmManager + WorkManager 协同的守护进程定时唤醒接收器：
 * Node 进程即使在后台被冻结或短暂清理，也能按 scheduler.json 最早 dueAt 唤醒 :daemon 进程并触发 /internal/scheduler-tick。
 */
class DaemonAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val ctx = context?.applicationContext ?: return
        if (intent?.action != ACTION_SCHEDULER_TICK) return
        val pending = goAsync()
        Thread {
            try {
                ensureServiceAndDispatchTick(ctx)
            } finally {
                runCatching { pending.finish() }
            }
        }.apply { isDaemon = true; start() }
    }

    companion object {
        const val ACTION_SCHEDULER_TICK = "com.jarvis.app.action.DAEMON_SCHEDULER_TICK"
        private const val REQUEST_CODE = 18790
        private const val UNIQUE_WORK_NAME = "jarvis-daemon-scheduler"

        internal fun computeScheduleDelayMs(nextDueAtMs: Long, nowMs: Long = System.currentTimeMillis()): Long? {
            if (nextDueAtMs <= 0L) return null
            return (nextDueAtMs - nowMs).coerceAtLeast(1000L)
        }

        fun syncNextAlarm(context: Context, nextDueAtMs: Long): Boolean {
            val appCtx = context.applicationContext
            val alarmManager = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            val intent = Intent(appCtx, DaemonAlarmReceiver::class.java).setAction(ACTION_SCHEDULER_TICK)
            val pi = PendingIntent.getBroadcast(
                appCtx,
                REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            runCatching { WorkManager.getInstance(appCtx).cancelUniqueWork(UNIQUE_WORK_NAME) }
            val delayMs = computeScheduleDelayMs(nextDueAtMs)
            if (delayMs == null) {
                runCatching { alarmManager?.cancel(pi) }
                return true
            }
            val triggerAt = System.currentTimeMillis() + delayMs
            if (alarmManager != null) {
                runCatching {
                    val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()
                    if (canExact) {
                        alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                    } else {
                        alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                    }
                }.onFailure {
                    runCatching { alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi) }
                }
            }
            return true
        }

        internal fun ensureServiceAndDispatchTick(context: Context) {
            val appCtx = context.applicationContext
            ServiceStartGuard.requestStart(appCtx, "scheduler-tick")
            val daemonToken = BootstrapController(appCtx).daemonToken()
            if (daemonToken.isBlank()) return
            runCatching {
                val conn = (URL("http://127.0.0.1:${JarvisDaemonProcessManager.PORT}/internal/scheduler-tick").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 2000
                    readTimeout = 3000
                    doOutput = true
                    setRequestProperty("Authorization", "Bearer $daemonToken")
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { it.write("{}") }
                val code = conn.responseCode
                conn.disconnect()
                Log.i("JarvisDaemonAlarm", "scheduler tick dispatched status=$code")
            }.onFailure {
                Log.w("JarvisDaemonAlarm", "scheduler tick deferred until daemon boot: ${it.message}")
            }
        }
    }
}
