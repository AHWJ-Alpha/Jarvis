package com.jarvis.app.runtime

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class AccessibilityStartupManager(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("jarvis_config", Context.MODE_PRIVATE)
    private val component = ComponentName(appContext, JarvisAccessibilityService::class.java)

    var autoConnect: Boolean
        get() = prefs.getBoolean("autoConnectAccessibility", true)
        set(value) { prefs.edit().putBoolean("autoConnectAccessibility", value).apply() }

    private fun isDaemonProcess(): Boolean {
        val procName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { Application.getProcessName() }.getOrDefault("")
        } else ""
        return procName.endsWith(":daemon")
    }

    fun hasWriteSecureSettings(): Boolean = runCatching {
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.WRITE_SECURE_SETTINGS
        ) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun restoreViaWriteSecureSettings(): Boolean {
        if (!hasWriteSecureSettings()) return false
        return runCatching {
            val cr = appContext.contentResolver
            val flattened = component.flattenToString()
            val cur = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                .orEmpty()
                .trim()
            val parts = if (cur.isBlank() || cur.equals("null", ignoreCase = true)) {
                emptyList()
            } else {
                cur.split(':').map { it.trim() }.filter { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
            }
            val alreadyListed = parts.any { ComponentName.unflattenFromString(it) == component }
            val next = if (alreadyListed) parts.joinToString(":") else (parts + flattened).joinToString(":")
            Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next)
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            isEnabled()
        }.getOrDefault(false)
    }

    fun isEnabled(): Boolean {
        val am = appContext.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        val activeByManager = runCatching {
            am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                ?.any { info ->
                    val si = info.resolveInfo?.serviceInfo ?: return@any false
                    si.packageName == component.packageName && si.name == component.className
                } == true
        }.getOrDefault(false)
        if (activeByManager) return true

        val services = Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        val listed = services.orEmpty().split(':').any { ComponentName.unflattenFromString(it) == component }
        return listed && Settings.Secure.getInt(appContext.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
    }

    fun isServiceBound(): Boolean =
        if (isDaemonProcess()) AccessibilityController.service != null else isEnabled()

    fun ensureAliveWithPrivilegedShell(): String {
        val hasPrivileged = RootSystemController.hasPrivilegedShell(appContext)
        val enabledNow = isEnabled()
        val boundNow = isServiceBound()

        if (!enabledNow) {
            // 1. 优先尝试 WRITE_SECURE_SETTINGS 毫秒级本地恢复（无需等待 Shizuku Shell）
            if (restoreViaWriteSecureSettings()) {
                return "已通过 WRITE_SECURE_SETTINGS 自动恢复 Jarvis 无障碍服务"
            }
            // 2. 无权限或未生效时，通过 Shizuku/Root 自动授予 WRITE_SECURE_SETTINGS + 后台白名单 + 开启无障碍
            if (hasPrivileged) {
                RootSystemController.grantAllPermissions(appContext)
                if (isEnabled() || restoreViaWriteSecureSettings()) {
                    return "已通过 Root/Shizuku 自动恢复无障碍及保活白名单"
                }
                return "已通过 Shizuku 写入后台保活白名单，但仍被系统拦截（若为 vivo 手机，请在 i管家/安全中心放行 Jarvis 无障碍与自启动）"
            }
            return "请先授权 Shizuku 或在系统设置中手动开启无障碍"
        }

        if (!hasPrivileged) {
            return if (boundNow) "Jarvis 无障碍运行正常" else "无障碍已开启但服务尚未绑定（授权 Shizuku 可自动保活）"
        }

        // 已开启且绑定正常：仅在首次或未配置时静默补充一次 Shizuku/Root 电池白名单保活，绝不扰动无障碍开关
        if (boundNow) {
            if (keepAliveSynced.compareAndSet(false, true)) {
                runCatching { ChatGuard24hManager.apply24hKeepAlive(appContext) }
            }
            return "Jarvis 无障碍运行正常"
        }

        // 仅在 :daemon 进程且拥有 uid=0 Root 时才允许安全摘除重绑，避免主进程或免 Root OriginOS 误重置无障碍开关
        if (!isDaemonProcess() || RootSystemController.activeBackend(appContext) != PrivilegedBackend.ROOT) {
            if (keepAliveSynced.compareAndSet(false, true)) {
                runCatching { ChatGuard24hManager.apply24hKeepAlive(appContext) }
            }
            return "Jarvis 无障碍已启用（免 Root 模式下跳过强制重绑以防 ROM 清空开关）"
        }

        val flattened = component.flattenToString()
        val existing = Settings.Secure.getString(
            appContext.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        val others = existing.split(':')
            .map { it.trim() }
            .filter { it.isNotEmpty() && ComponentName.unflattenFromString(it) != component }
        val withoutSelf = others.joinToString(":")
        val withSelf = (others + flattened).joinToString(":")
        val rebindCmd = buildString {
            append("settings put secure enabled_accessibility_services '$withoutSelf'; ")
            append("sleep 0.5; ")
            append("settings put secure enabled_accessibility_services '$withSelf'; ")
            append("settings put secure accessibility_enabled 1")
        }
        val (ok, out) = RootSystemController.execFast(rebindCmd, 8_000L)
        return if (ok) {
            "检测到无障碍服务失活，已通过 Root 触发自动重绑"
        } else {
            "无障碍自动重绑失败：${out.take(120)}"
        }
    }

    fun connectWithRoot(): String = ensureAliveWithPrivilegedShell()

    fun ensureKeepAliveInBackground(context: Context = appContext, throttleMs: Long = BG_HEAL_THROTTLE_MS) {
        if (!autoConnect) return
        val now = System.currentTimeMillis()
        val prev = lastBgHealAtMs.get()
        if (now - prev < throttleMs) return
        if (!lastBgHealAtMs.compareAndSet(prev, now)) return
        val app = context.applicationContext
        bgExecutor.execute {
            runCatching {
                AccessibilityStartupManager(app).ensureAliveWithPrivilegedShell()
            }
        }
    }

    companion object {
        private const val BG_HEAL_THROTTLE_MS = 10_000L
        const val OBSERVER_HEAL_THROTTLE_MS = 2_000L
        private val keepAliveSynced = AtomicBoolean(false)
        private val lastBgHealAtMs = AtomicLong(0L)
        private val bgExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "jarvis-a11y-keepalive").apply { isDaemon = true }
        }
    }
}
