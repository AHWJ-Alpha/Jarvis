package com.jarvis.app.runtime

import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Process
import android.os.StatFs
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import java.util.Locale

/**
 * 运行前检查只读数据源。
 *
 * snapshot 仅读取系统状态：不申请任何权限、不发起任何网络请求、
 * 任何一项读取异常都不会抛出，统一兜底为 ok=false 且文案「读取失败」。
 */
data class PreflightItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val status: String,
    val ok: Boolean,
    val required: Boolean
)

object Preflight {

    /** 存储空间充足阈值：可用空间大于 2GB 视为充足。 */
    private const val STORAGE_OK_BYTES = 2L * 1024 * 1024 * 1024

    /** 电量低于该百分比且未在充电时，建议先充电。 */
    private const val BATTERY_LOW_PERCENT = 30

    fun snapshot(context: Context): List<PreflightItem> {
        val app = context.applicationContext ?: context
        return listOf(
            runCatching { permissions(app) }.getOrElse { failed("permissions", "应用权限", true) },
            runCatching { network(app) }.getOrElse { failed("network", "网络连接", true) },
            runCatching { storage(app) }.getOrElse { failed("storage", "存储空间", true) },
            runCatching { battery(app) }.getOrElse { failed("battery", "电池状态", true) },
            runCatching { proxy(app) }.getOrElse { failed("proxy", "代理服务", false) }
        )
    }

    private fun failed(id: String, title: String, required: Boolean): PreflightItem =
        PreflightItem(id, title, "读取失败", "读取失败", false, required)

    /** ① 关键能力权限：悬浮窗（AppOps）、无障碍（Settings.Secure）、通知监听（NotificationManagerCompat）。 */
    private fun permissions(context: Context): PreflightItem {
        val missing = mutableListOf<String>()

        val appOps = context.getSystemService(AppOpsManager::class.java)
        val overlayMode = appOps?.checkOpNoThrow(
            AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW,
            Process.myUid(),
            context.packageName
        ) ?: AppOpsManager.MODE_ERRORED
        if (overlayMode != AppOpsManager.MODE_ALLOWED) {
            missing += "悬浮窗"
        }

        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        val accessibilityEnabled = Settings.Secure.getInt(
            context.contentResolver,
            Settings.Secure.ACCESSIBILITY_ENABLED,
            0
        ) == 1
        val ownComponent = ComponentName(context, JarvisAccessibilityService::class.java)
        val accessibilityGranted = accessibilityEnabled &&
            enabledServices.split(':').any { ComponentName.unflattenFromString(it) == ownComponent }
        if (!accessibilityGranted) {
            missing += "无障碍服务"
        }

        val listenerPackages = NotificationManagerCompat.getEnabledListenerPackages(context)
        if (!listenerPackages.contains(context.packageName)) {
            missing += "通知监听"
        }

        return if (missing.isEmpty()) {
            PreflightItem("permissions", "应用权限", "已授权所有必要权限", "正常", true, true)
        } else {
            PreflightItem(
                "permissions", "应用权限",
                "缺少：" + missing.joinToString("、"),
                "未就绪", false, true
            )
        }
    }

    /** ② 网络：活动网络 + INTERNET 能力。 */
    private fun network(context: Context): PreflightItem {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val active = connectivity?.activeNetwork
        val capabilities = active?.let { connectivity.getNetworkCapabilities(it) }
        val ok = capabilities != null &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        return if (ok) {
            PreflightItem("network", "网络连接", "已连接活动网络，具备互联网能力", "正常", true, true)
        } else {
            PreflightItem("network", "网络连接", "无活动网络或缺少互联网能力", "未连接", false, true)
        }
    }

    /** ③ 存储：StatFs(应用数据目录) 可用空间，>2GB 为充足。 */
    private fun storage(context: Context): PreflightItem {
        val statFs = StatFs(context.applicationInfo.dataDir)
        val available = statFs.availableBytes
        val gigabytes = available / (1024.0 * 1024.0 * 1024.0)
        val text = String.format(Locale.CHINA, "%.1f", gigabytes)
        return if (available > STORAGE_OK_BYTES) {
            PreflightItem("storage", "存储空间", "可用空间充足（" + text + " GB）", "正常", true, true)
        } else {
            PreflightItem(
                "storage", "存储空间",
                "可用空间仅 " + text + " GB，建议预留 2 GB 以上",
                "不足", false, true
            )
        }
    }

    /** ④ 电池：sticky ACTION_BATTERY_CHANGED（电量 + 充电状态），缺失时回退 BatteryManager。 */
    private fun battery(context: Context): PreflightItem {
        val sticky = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val batteryManager = context.getSystemService(BatteryManager::class.java)

        val level = sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)?.takeIf { it >= 0 }
            ?: batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it >= 0 }
        if (level == null) return failed("battery", "电池状态", true)

        val scale = sticky?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.takeIf { it > 0 } ?: 100
        val percent = level * 100 / scale

        val status = sticky?.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
            ?: batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS)
            ?: BatteryManager.BATTERY_STATUS_UNKNOWN
        val plugged = sticky?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val charging = plugged != 0 ||
            status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        return when {
            charging -> PreflightItem(
                "battery", "电池状态", "电量 ${percent}%，正在充电", "正常", true, true
            )
            percent >= BATTERY_LOW_PERCENT -> PreflightItem(
                "battery", "电池状态", "电量 ${percent}%，状态良好", "正常", true, true
            )
            else -> PreflightItem(
                "battery", "电池状态",
                "电量 ${percent}%，建议充电后再运行",
                "建议充电", false, true
            )
        }
    }

    /** ⑤ 代理：ConnectivityManager.getDefaultProxy()，未启用属可选项。 */
    private fun proxy(context: Context): PreflightItem {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val proxyInfo = connectivity?.getDefaultProxy()
        return if (proxyInfo == null) {
            PreflightItem("proxy", "代理服务", "未设置系统代理", "未启用（可选）", true, false)
        } else {
            val host = proxyInfo.host?.takeIf { it.isNotBlank() } ?: "未知主机"
            val port = if (proxyInfo.port > 0) ":" + proxyInfo.port else ""
            PreflightItem(
                "proxy", "代理服务",
                "已启用系统代理 " + host + port,
                "已启用（可选）", true, false
            )
        }
    }
}
