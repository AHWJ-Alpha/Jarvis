package com.jarvis.app.runtime

import android.content.Context
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

data class DiagnosticsSnapshot(
    val gatewayReady: Boolean,
    val bridgeReady: Boolean,
    val accessibilityReady: Boolean,
    val notificationReady: Boolean,
    val modelName: String,
    val modelBaseUrl: String,
    val takeoverRunning: Boolean,
    val takeoverSummary: String,
    val recentTakeoverLogs: List<String>,
    val gatewayLogTail: List<String>,
    val lastCleanedLocks: Int
)

/**
 * 手机端实时诊断聚合器：一键收集 Gateway/Bridge 端口、权限、模型配置、虚拟屏接管与最近日志，
 * 让用户在手机端一眼排障与一键自愈，无需连电脑查 logcat。
 */
object RuntimeDiagnostics {

    suspend fun collect(context: Context): DiagnosticsSnapshot = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val gwManager = OpenClawProcessManager.get(app)
        val gatewayReady = probeLoopbackPort(18789)
        val bridgeReady = probeLoopbackPort(18791)
        val a11yReady = AccessibilityController.service != null
        val notifReady = isNotificationListenerEnabled(app)

        val prefs = app.getSharedPreferences("jarvis_config", Context.MODE_PRIVATE)
        val modelName = prefs.getString("modelName", "").orEmpty().trim()
        val modelBaseUrl = prefs.getString("modelBaseUrl", "").orEmpty().trim()

        val vd = VirtualDisplayController.takeoverSnapshot()
        val vdRunning = vd.optBoolean("running", false)
        val vdApp = vd.optString("app", "")
        val vdTarget = vd.optString("target", "")
        val vdTicks = vd.optInt("ticks", 0)
        val vdReplies = vd.optInt("repliesSent", 0)
        val vdLast = vd.optString("lastDecision", "")
        val vdSummary = if (vdRunning) {
            "运行中 · $vdApp" + (if (vdTarget.isNotBlank()) "($vdTarget)" else "") + " · 已巡检 ${vdTicks} 轮 · 回复 ${vdReplies} 次"
        } else if (vdApp.isNotBlank()) {
            "已停止（上次 $vdApp · 巡检 ${vdTicks} 轮 · 回复 ${vdReplies} 次）"
        } else {
            "未运行"
        }
        val vdLogsArr = vd.optJSONArray("recentLogs")
        val vdLogs = buildList {
            if (vdLogsArr != null) {
                for (i in 0 until vdLogsArr.length()) {
                    val line = vdLogsArr.optString(i).trim()
                    if (line.isNotEmpty()) add(line)
                }
            }
            if (isEmpty() && vdLast.isNotBlank()) add(vdLast)
        }.takeLast(6)

        DiagnosticsSnapshot(
            gatewayReady = gatewayReady,
            bridgeReady = bridgeReady,
            accessibilityReady = a11yReady,
            notificationReady = notifReady,
            modelName = modelName.ifBlank { "未配置" },
            modelBaseUrl = modelBaseUrl.ifBlank { "未配置" },
            takeoverRunning = vdRunning,
            takeoverSummary = vdSummary,
            recentTakeoverLogs = vdLogs,
            gatewayLogTail = gwManager.latestLogTail(5),
            lastCleanedLocks = gwManager.lastCleanedLocks
        )
    }

    private fun probeLoopbackPort(port: Int): Boolean = runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), 450)
            true
        }
    }.getOrDefault(false)

    private fun isNotificationListenerEnabled(context: Context): Boolean = runCatching {
        val enabled = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
        enabled.contains(context.packageName)
    }.getOrDefault(false)
}
