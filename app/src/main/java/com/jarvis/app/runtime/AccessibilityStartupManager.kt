package com.jarvis.app.runtime

import android.content.ComponentName
import android.content.Context
import android.os.Process
import android.provider.Settings
import java.util.concurrent.TimeUnit

class AccessibilityStartupManager(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("jarvis_config", Context.MODE_PRIVATE)
    private val component = ComponentName(appContext, JarvisAccessibilityService::class.java)

    var autoConnect: Boolean
        get() = prefs.getBoolean("autoConnectAccessibility", false)
        set(value) { prefs.edit().putBoolean("autoConnectAccessibility", value).apply() }

    fun isEnabled(): Boolean {
        val services = Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        val listed = services.orEmpty().split(':').any { ComponentName.unflattenFromString(it) == component }
        return listed && Settings.Secure.getInt(appContext.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
    }

    fun connectWithRoot(): String {
        if (prefs.getInt("rootMode", 1) != 2) {
            return if (isEnabled()) "Jarvis 无障碍已启用" else "请先在 root 模式中选择完全模式，或手动开启无障碍"
        }
        val granted = RootSystemController.grantAllPermissions(appContext)
        if (isEnabled() || granted.ok) return "已通过 Root 自动启用无障碍、通知访问、悬浮窗与省电白名单"
        return "root 自动连接失败；请手动开启 Jarvis 无障碍服务"
    }

    private fun shell(command: String): String? = runCatching {
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        if (!process.waitFor(8, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return null
        }
        val output = process.inputStream.bufferedReader().use { it.readText() }
        if (process.exitValue() == 0) output else null
    }.getOrNull()
}
