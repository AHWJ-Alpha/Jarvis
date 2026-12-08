package com.jarvis.app.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

class JarvisBridgeService : Service() {
    private var bridge: JarvisBridgeServer? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var lastSyncedSignature: String = ""
    @Volatile private var foregroundDeclared: Boolean = false

    private fun postDeviceEventToDaemon(payload: JSONObject) {
        scope.launch {
            postDeviceEventSync(this@JarvisBridgeService, payload)
        }
    }

    private fun buildDeviceFactsPayload(
        event: String,
        dev: DeviceFacts,
        foregroundApp: String = ForegroundAppTracker.currentPackage().orEmpty()
    ): JSONObject = JSONObject().apply {
        put("event", event)
        put("batteryPercent", dev.batteryPercent)
        put("charging", dev.charging)
        if (dev.batteryTemperatureC.isFinite()) put("batteryTemperatureC", dev.batteryTemperatureC)
        put("thermalStatus", dev.thermalStatus)
        put("screenOn", dev.screenOn)
        put("keyguardLocked", dev.keyguardLocked)
        if (foregroundApp.isNotBlank()) put("foregroundApp", foregroundApp)
    }

    private fun syncDeviceFactsToDaemon(event: String, force: Boolean = false) {
        scope.launch {
            val dev = runCatching { CognitiveWorldModel.refreshDeviceFacts(this@JarvisBridgeService) }.getOrNull() ?: return@launch
            val fg = ForegroundAppTracker.currentPackage().orEmpty()
            val sig = "${dev.batteryPercent}|${dev.charging}|${dev.thermalStatus}|${dev.screenOn}|${dev.keyguardLocked}|$fg"
            if (!force && sig == lastSyncedSignature) return@launch
            if (postDeviceEventSync(this@JarvisBridgeService, buildDeviceFactsPayload(event, dev, fg))) {
                lastSyncedSignature = sig
            }
        }
    }

    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val act = intent?.action ?: return
            if (act == Intent.ACTION_SCREEN_OFF) {
                ButlerEventHub.onScreenOff()
                CognitiveWorldModel.recordScreenState(this@JarvisBridgeService, screenOn = false, keyguardLocked = true)
                postDeviceEventToDaemon(JSONObject().put("event", "screen_off").put("screenOn", false).put("keyguardLocked", true))
                return
            }
            if (act == Intent.ACTION_POWER_CONNECTED || act == Intent.ACTION_POWER_DISCONNECTED || act == Intent.ACTION_BATTERY_LOW) {
                scope.launch {
                    runCatching {
                        val dev = CognitiveWorldModel.refreshDeviceFacts(this@JarvisBridgeService)
                        val pct = dev.batteryPercent
                        val connected = when (act) {
                            Intent.ACTION_POWER_CONNECTED -> true
                            Intent.ACTION_POWER_DISCONNECTED -> false
                            else -> dev.charging
                        }
                        CognitiveWorldModel.recordPowerEvent(
                            this@JarvisBridgeService,
                            connected = connected,
                            batteryPct = pct
                        )
                        ButlerEventHub.onPowerStateChanged(
                            this@JarvisBridgeService,
                            connected = connected,
                            batteryPct = pct
                        )
                        val eventName = when (act) {
                            Intent.ACTION_POWER_CONNECTED -> "power_connected"
                            Intent.ACTION_POWER_DISCONNECTED -> "power_disconnected"
                            else -> "battery_low"
                        }
                        postDeviceEventSync(
                            this@JarvisBridgeService,
                            buildDeviceFactsPayload(eventName, dev.copy(charging = connected))
                        )
                    }
                }
                return
            }
            if (act == Intent.ACTION_USER_PRESENT || act == Intent.ACTION_SCREEN_ON) {
                scope.launch {
                    if (act == Intent.ACTION_SCREEN_ON) {
                        val dev = runCatching { CognitiveWorldModel.refreshDeviceFacts(this@JarvisBridgeService) }.getOrNull()
                        if (dev != null) {
                            postDeviceEventSync(this@JarvisBridgeService, buildDeviceFactsPayload("screen_on", dev))
                        }
                    }
                    runCatching {
                        SocialWatchdogManager(this@JarvisBridgeService).checkAndTriggerPendingInterrogation()
                    }
                    if (act == Intent.ACTION_USER_PRESENT) {
                        CognitiveWorldModel.recordScreenState(this@JarvisBridgeService, screenOn = true, keyguardLocked = false)
                        postDeviceEventToDaemon(JSONObject().put("event", "user_present").put("screenOn", true).put("keyguardLocked", false))
                        runCatching { ButlerEventHub.onUserUnlocked(this@JarvisBridgeService) }
                        runCatching { PersistentCognitiveRuntime.recoverActiveIntentions(this@JarvisBridgeService) }
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        MlKitSupport.ensureInitialized(this)
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
                addAction(Intent.ACTION_BATTERY_LOW)
            }
            registerReceiver(unlockReceiver, filter)
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Jarvis 本地桥接", NotificationManager.IMPORTANCE_LOW))
        val notification: Notification = buildBridgeNotification()
        // 前台服务声明失败（配额耗尽 / 权限被撤 / 系统拒绝）绝不能让异常冒出去：
        // 本服务与 Jarvis Daemon、OpenClaw Gateway 同在 :daemon 进程，抛出即整进程 FATAL，
        // Node 子进程一并被带走，界面只剩「连不上 Daemon」。降级为后台服务继续跑桥。
        foregroundDeclared = enterForeground(notification)
        if (foregroundDeclared) ServiceStartGuard.markForeground(this)
        bridge = JarvisBridgeServer(this).also {
            if (!it.start()) Log.e("JarvisBridge", "Failed to bind 127.0.0.1:18791")
            else Log.i("JarvisBridge", "Listening on 127.0.0.1:18791")
        }
        runCatching { CognitiveWorldModel.refreshDeviceFacts(this) }
        ensureFloatingAssistantRestored()
        scope.launch {
            val daemonResult = JarvisDaemonProcessManager.get(this@JarvisBridgeService).start()
            Log.i("JarvisDaemon", "started=${daemonResult.started} ${daemonResult.message}")
            if (daemonResult.started) {
                syncDeviceFactsToDaemon("startup", force = true)
            }
        }
        scope.launch {
            val fullRoot = getSharedPreferences("jarvis_config", MODE_PRIVATE).getInt("rootMode", 1) == 2
            if (fullRoot) {
                runCatching { RootSystemController.grantAllPermissions(this@JarvisBridgeService) }
                val a11y = AccessibilityStartupManager(this@JarvisBridgeService)
                if (a11y.autoConnect && !a11y.isEnabled()) {
                    val msg = a11y.connectWithRoot()
                    Log.i("JarvisBridge", "Startup accessibility reconnect: $msg")
                }
                ensureFloatingAssistantRestored()
            }
            val result = OpenClawProcessManager.get(this@JarvisBridgeService).start()
            Log.i("JarvisGateway", "started=${result.started} ${result.message}")
            delay(3_000L)
            runCatching {
                val rec = PersistentCognitiveRuntime.recoverActiveIntentions(this@JarvisBridgeService)
                Log.i("JarvisCognitive", "Startup intention recovery: $rec")
            }.onFailure {
                Log.w("JarvisCognitive", "Startup intention recovery failed", it)
            }
        }
        startProactiveHeartbeatLoop()
        runCatching { ScreenshotWatcher.start(this) }
    }

    private fun startProactiveHeartbeatLoop() {
        scope.launch {
            delay(30_000L)
            var gwFailures = 0
            var gwNextRetryMs = 0L
            var daemonFailures = 0
            var daemonNextRetryMs = 0L
            while (isActive) {
                var nextDelayMs = 60_000L
                val now = System.currentTimeMillis()
                runCatching {
                    val dev = CognitiveWorldModel.refreshDeviceFacts(this@JarvisBridgeService)
                    syncDeviceFactsToDaemon("heartbeat", force = false)
                    val butlerOn = ButlerEventHub.loadConfig(this@JarvisBridgeService).enabled
                    val guardOn = ChatGuard24hManager.loadConfig(this@JarvisBridgeService).enabled
                    val fullRoot = getSharedPreferences("jarvis_config", MODE_PRIVATE).getInt("rootMode", 1) == 2

                    // 1. 24h 无障碍防断看门狗：Root 完全模式下发现无障碍被系统悄悄关掉时自动秒连
                    if (fullRoot && (butlerOn || guardOn)) {
                        val a11y = AccessibilityStartupManager(this@JarvisBridgeService)
                        if (!a11y.isEnabled()) {
                            val msg = a11y.connectWithRoot()
                            Log.i("JarvisGuard24h", "Accessibility auto-reconnect: $msg")
                        }
                    }
                    ensureFloatingAssistantRestored()

                    // 2. 0-Token 管家停留/熬夜补漏心跳（仅亮屏时检查，息屏零唤醒）
                    if (butlerOn && dev.screenOn) {
                        ButlerEventHub.tickActiveSession(this@JarvisBridgeService)
                    }

                    // 3. 24h Gateway 看门狗：高温过载（>=45°C）时不强行拉起，故障指数退避防连续重启空转
                    if ((guardOn || butlerOn) && (!dev.batteryTemperatureC.isFinite() || dev.batteryTemperatureC < 45.0)) {
                        val gw = OpenClawProcessManager.get(this@JarvisBridgeService)
                        if (gw.isHealthyCached(45_000L)) {
                            gwFailures = 0
                            gwNextRetryMs = 0L
                        } else if (now >= gwNextRetryMs) {
                            val heal = gw.ensureRunning()
                            if (heal.started) {
                                gwFailures = 0
                                gwNextRetryMs = 0L
                            } else {
                                gwFailures += 1
                                gwNextRetryMs = now + computeRestartBackoffMs(gwFailures)
                            }
                            Log.i("JarvisGuard24h", "Gateway auto-heal (failures=$gwFailures): started=${heal.started} ${heal.message}")
                        }
                    }

                    // 3b. Jarvis Daemon 看门狗：核心 Node 守护进程掉线补起（带缓存探活 + 指数退避 + 高温退避）
                    if (!dev.batteryTemperatureC.isFinite() || dev.batteryTemperatureC < 45.0) {
                        val daemon = JarvisDaemonProcessManager.get(this@JarvisBridgeService)
                        if (daemon.isHealthyCached(45_000L)) {
                            daemonFailures = 0
                            daemonNextRetryMs = 0L
                        } else if (now >= daemonNextRetryMs) {
                            val heal = daemon.start()
                            if (heal.started) {
                                daemonFailures = 0
                                daemonNextRetryMs = 0L
                            } else {
                                daemonFailures += 1
                                daemonNextRetryMs = now + computeRestartBackoffMs(daemonFailures)
                            }
                            Log.i("JarvisDaemon", "Daemon auto-heal (failures=$daemonFailures): started=${heal.started} ${heal.message}")
                        }
                    }

                    // 4. 持续意图恢复看门狗：确保已持久化的活跃虚拟屏接管在温控与电量允许范围内自愈续接
                    if (PersistentCognitiveRuntime.shouldAllowTakeoverRecovery(dev.batteryTemperatureC, dev.batteryPercent, dev.charging)) {
                        PersistentCognitiveRuntime.recoverActiveIntentions(this@JarvisBridgeService)
                    }

                    if (!dev.screenOn) {
                        nextDelayMs = 300_000L
                    } else if (dev.batteryTemperatureC.isFinite() && dev.batteryTemperatureC >= 43.0) {
                        nextDelayMs = 180_000L
                    }
                }
                runCatching {
                    val manager = ProactiveAssistantManager(this@JarvisBridgeService)
                    if (manager.shouldTriggerHeartbeat()) {
                        val outcome = manager.runProactiveTurn("后台定时心跳")
                        Log.i("JarvisProactive", "heartbeat outcome: ${outcome.take(160)}")
                    }
                }.onFailure {
                    Log.w("JarvisProactive", "heartbeat check failed", it)
                }
                delay(nextDelayMs)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!foregroundDeclared) {
            // START_STICKY 重启时 onCreate 未必重跑（服务对象可能仍在），这里补一次前台声明。
            foregroundDeclared = enterForeground(buildBridgeNotification())
            if (foregroundDeclared) ServiceStartGuard.markForeground(this)
        }
        ensureFloatingAssistantRestored()
        when (intent?.action) {
            ACTION_SYNC_REMOTE, ACTION_RESTART_DAEMON -> scope.launch {
                val res = JarvisDaemonProcessManager.get(this@JarvisBridgeService).selfHealRestart()
                Log.i("JarvisDaemon", "Daemon restart (${intent.action}): started=${res.started} ${res.message}")
            }
        }
        return START_STICKY
    }

    /**
     * API 34+ 起前台服务必须带类型，旧的两参数 startForeground 会走隐式类型，
     * 且配额/权限不足时直接抛异常。这里统一走 ServiceCompat 并吞掉失败。
     * @return 是否成功进入前台；false 表示已降级为后台服务（桥与 Daemon 继续工作）。
     */
    private fun enterForeground(notification: Notification): Boolean {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        return runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
            Log.i("JarvisBridge", "Entered foreground (specialUse)")
            true
        }.recoverCatching {
            Log.w("JarvisBridge", "startForeground rejected, degrading to background service", it)
            // 再试一次不带类型：API 33 及以下可用，API 34+ 失败也会被这里吞掉。
            startForeground(NOTIFICATION_ID, notification)
            Log.i("JarvisBridge", "Entered foreground (untyped fallback)")
            true
        }.getOrElse {
            Log.e("JarvisBridge", "Foreground declaration failed entirely; running as background service", it)
            false
        }
    }

    /**
     * 前台服务超时回调（API 35+）。系统要求应用在此自行 stopSelf，
     * 否则会抛 RemoteServiceException 直接把进程判死。此前未实现该回调，
     * dataSync 6 小时配额到期后必然崩溃，正是启动失败的根因之一。
     */
    override fun onTimeout(startId: Int) {
        Log.w("JarvisBridge", "onTimeout(startId=$startId): foreground deadline hit, stopping self gracefully")
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        }
    }

    private fun buildBridgeNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Jarvis 本地桥接", NotificationManager.IMPORTANCE_LOW))
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Jarvis 本地能力桥接")
            .setContentText("OpenClaw 可以通过本机安全接口请求已授权能力")
            .setOngoing(true)
            .build()
    }

    private fun ensureFloatingAssistantRestored() {
        runCatching {
            val enabled = getSharedPreferences("jarvis_config", MODE_PRIVATE)
                .getBoolean("floatingAssistantEnabled", false)
            if (enabled && Settings.canDrawOverlays(this) && !FloatingAssistantService.isWindowAttached) {
                FloatingAssistantService.show(this)
                Log.i("JarvisBridge", "Restored FloatingAssistantService")
            }
        }
    }

    override fun onDestroy() {
        runCatching { ScreenshotWatcher.stop(this) }
        runCatching { unregisterReceiver(unlockReceiver) }
        runBlocking { JarvisDaemonProcessManager.get(this@JarvisBridgeService).stop() }
        bridge?.stop()
        runBlocking { OpenClawProcessManager.get(this@JarvisBridgeService).stop() }
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_SYNC_REMOTE = "com.jarvis.app.action.SYNC_REMOTE_ACCESS"
        const val ACTION_RESTART_DAEMON = "com.jarvis.app.action.RESTART_DAEMON"
        private const val CHANNEL = "jarvis_bridge"
        private const val NOTIFICATION_ID = 18791
        @Volatile private var lastReportedFg = ""
        @Volatile private var lastReportedFgMs = 0L

        internal fun postDeviceEventSync(context: Context, payload: JSONObject): Boolean {
            val tok = BootstrapController(context).daemonToken()
            if (tok.isBlank()) return false
            return runCatching {
                val conn = (URL("http://127.0.0.1:${JarvisDaemonProcessManager.PORT}/internal/device-event").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 1500
                    readTimeout = 1500
                    doOutput = true
                    setRequestProperty("Authorization", "Bearer $tok")
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { it.write(payload.toString()) }
                val code = conn.responseCode
                conn.disconnect()
                code in 200..299
            }.getOrDefault(false)
        }

        fun reportForegroundApp(context: Context, packageName: String) {
            val clean = packageName.trim()
            if (clean.isEmpty()) return
            val now = System.currentTimeMillis()
            if (clean.equals(lastReportedFg, ignoreCase = true) && now - lastReportedFgMs < 15_000L) return
            if (now - lastReportedFgMs < 400L) return
            lastReportedFg = clean
            lastReportedFgMs = now
            val appCtx = context.applicationContext
            Thread {
                postDeviceEventSync(
                    appCtx,
                    JSONObject().put("event", "foreground_changed").put("foregroundApp", clean)
                )
            }.apply { isDaemon = true; start() }
        }

        internal fun computeRestartBackoffMs(consecutiveFailures: Int): Long {
            val exp = (consecutiveFailures - 1).coerceIn(0, 4)
            return (60_000L shl exp).coerceAtMost(900_000L)
        }
    }
}
