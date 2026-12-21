package com.jarvis.app.runtime

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.UUID
import java.util.concurrent.BlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 系统级 Root / Shizuku 统一特权接管控制器：
 * 1. 自动识别并协同双通道：Root (uid=0) 常驻 su 管道 与 Shizuku (uid=2000/0) AIDL UserService 管道；
 * 2. 一键全权限自授（grantAllPermissions）：通过 Root 或 Shizuku 自动开启无障碍、通知访问、悬浮窗、相机/录音权限及省电白名单；
 * 3. KernelSU (SukiSU) / Magisk 特权与看门狗模块生成与安装（installSystemModule，需 uid=0 Root）。
 */
object RootSystemController {
    private val shellLock = Any()
    private const val MODULE_ID = "jarvis_system_privilege"
    private const val MODULE_DIR = "/data/adb/modules/$MODULE_ID"
    private const val EOF_SENTINEL = "\u0000__JARVIS_ROOT_EOF__\u0000"

    @Volatile private var appContextRef: Context? = null
    @Volatile private var cachedRootAvailable: Boolean? = null
    @Volatile private var persistentProcess: java.lang.Process? = null
    @Volatile private var persistentWriter: OutputStreamWriter? = null
    @Volatile private var persistentLineQueue: LinkedBlockingQueue<String>? = null
    @Volatile private var persistentReaderThread: Thread? = null

    internal fun selectPrivilegedBackend(
        rootMode: Int,
        rootAvailable: Boolean,
        shizukuGranted: Boolean,
        shizukuUid: Int = 2000,
        wirelessAdbConnected: Boolean = false
    ): PrivilegedBackend = when {
        rootMode == 2 && rootAvailable -> PrivilegedBackend.ROOT
        shizukuGranted -> if (shizukuUid == 0) PrivilegedBackend.ROOT else PrivilegedBackend.SHIZUKU
        wirelessAdbConnected -> PrivilegedBackend.WIRELESS_ADB
        rootMode == 2 -> PrivilegedBackend.ROOT
        else -> PrivilegedBackend.NONE
    }

    internal fun isRootOnlyAction(action: String): Boolean =
        action.trim().lowercase() in setOf("install_module", "remove_module")

    fun activeBackend(context: Context? = null): PrivilegedBackend {
        context?.applicationContext?.let {
            appContextRef = it
            ShizukuBridge.initPackage(it)
        }
        val ctx = context?.applicationContext ?: appContextRef
        val rootMode = ctx?.getSharedPreferences("jarvis_config", Context.MODE_PRIVATE)?.getInt("rootMode", 1) ?: 1
        val shizukuGranted = ShizukuBridge.isReady()
        val shizukuUid = if (shizukuGranted) ShizukuBridge.shizukuUid() else 2000
        val wirelessAdbConnected = WirelessAdbBridge.isConnected()
        val rootAliveOrPossible = persistentProcess?.isAlive == true || cachedRootAvailable != false
        return selectPrivilegedBackend(
            rootMode = rootMode,
            rootAvailable = rootAliveOrPossible,
            shizukuGranted = shizukuGranted,
            shizukuUid = shizukuUid,
            wirelessAdbConnected = wirelessAdbConnected
        )
    }

    fun hasPrivilegedShell(context: Context): Boolean {
        appContextRef = context.applicationContext
        ShizukuBridge.initPackage(context)
        WirelessAdbBridge.init(context)
        return isFullRoot(context) || ShizukuBridge.isReady() || WirelessAdbBridge.isConnected()
    }

    fun executeCapability(context: Context, arguments: JSONObject): CapabilityResult {
        val appContext = context.applicationContext
        appContextRef = appContext
        ShizukuBridge.initPackage(appContext)
        val fullRoot = isFullRoot(appContext)
        val shizukuReady = ShizukuBridge.isReady()
        val wirelessAdbReady = WirelessAdbBridge.isConnected()
        val action = arguments.optString("action", "status").trim().lowercase()
        if (action == "pair_wireless_adb") {
            val port = arguments.optInt("port", -1)
            val code = arguments.optString("code", "")
            val (ok, msg) = WirelessAdbBridge.pair(appContext, port, code)
            if (ok) WirelessAdbBridge.connect(appContext)
            return CapabilityResult(ok, msg, WirelessAdbBridge.statusJson(appContext))
        }
        if (action == "connect_wireless_adb") {
            val port = arguments.optInt("port", -1)
            val (ok, msg) = WirelessAdbBridge.connect(appContext, port)
            return CapabilityResult(ok, msg, WirelessAdbBridge.statusJson(appContext))
        }
        if (action == "request_shizuku") {
            val requested = ShizukuBridge.requestPermission()
            val status = inspectSystemStatus(appContext)
            return CapabilityResult(
                requested || ShizukuBridge.isReady(),
                when {
                    ShizukuBridge.isReady() -> "Shizuku 已授权并就绪（UID=${ShizukuBridge.shizukuUid()}）"
                    requested -> "已向系统发起 Shizuku 授权弹窗，请在手机上点击“始终允许”"
                    !ShizukuBridge.isInstalled(appContext) -> "未检测到 Shizuku 应用，请先安装并启动 Shizuku"
                    else -> "Shizuku 服务未运行，请先通过无线调试激活 Shizuku"
                },
                status.data
            )
        }
        if (isRootOnlyAction(action)) {
            val trueRoot = (fullRoot && cachedRootAvailable != false) ||
                (shizukuReady && ShizukuBridge.shizukuUid() == 0)
            if (!trueRoot) {
                return CapabilityResult(
                    false,
                    "写入 /data/adb/modules 系统级防杀模块需要 uid=0 Root 权限；当前设备可用 Shizuku 自动授予权限、启动虚拟屏与管理应用进程。"
                )
            }
        }
        if (!fullRoot && !shizukuReady && !wirelessAdbReady && action != "status") {
            return CapabilityResult(false, "需要先授权 Shizuku、连接无线调试 ADB 或在设置中开启 root 完全模式")
        }
        return when (action) {
            "status" -> inspectSystemStatus(appContext)
            "grant_all", "self_heal" -> grantAllPermissions(appContext)
            "install_module" -> installSystemModule(appContext)
            "remove_module" -> removeSystemModule()
            "fast_exec" -> {
                val cmd = arguments.optString("command").trim()
                if (cmd.isBlank()) CapabilityResult(false, "fast_exec 需要提供 command")
                else {
                    val (ok, out) = execFast(cmd, arguments.optLong("timeoutMs", 8_000L).coerceIn(500L, 30_000L))
                    CapabilityResult(ok, out.ifBlank { "命令已通过特权管道执行" }, JSONObject().put("output", out))
                }
            }
            else -> CapabilityResult(false, "未知的 root.system action：$action")
        }
    }

    internal fun pollUntilToken(
        queue: BlockingQueue<String>,
        token: String,
        timeoutMs: Long
    ): Triple<Boolean, Int, String> {
        val output = StringBuilder()
        val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(1L)
        while (true) {
            val remain = deadline - System.currentTimeMillis()
            if (remain <= 0L) return Triple(false, -1, output.toString())
            val line = queue.poll(remain, TimeUnit.MILLISECONDS)
                ?: return Triple(false, -1, output.toString())
            if (line == EOF_SENTINEL) {
                return Triple(false, -2, output.toString())
            }
            if (line.startsWith("$token:")) {
                val exitCode = line.substringAfter("$token:").trim().toIntOrNull() ?: 1
                return Triple(true, exitCode, output.toString())
            }
            if (output.length < 12_000) {
                if (output.isNotEmpty()) output.append('\n')
                output.append(line)
            }
        }
    }

    /**
     * 通过常驻 su 管道或 Shizuku UserService 极速执行命令：
     * - 未 Root 设备已授权 Shizuku 时直接走 Binder IPC（uid=2000），无需 fork su；
     * - Root 模式下优先走常驻 uid=0 管道，失败且 Shizuku 可用时自动降级到 Shizuku。
     */
    fun execFast(command: String, timeoutMs: Long = 8_000L): Pair<Boolean, String> {
        if (command.isBlank()) return false to "empty command"
        val backend = activeBackend()
        if (backend == PrivilegedBackend.SHIZUKU) {
            return ShizukuBridge.exec(command, timeoutMs)
        }
        if (backend == PrivilegedBackend.WIRELESS_ADB) {
            return WirelessAdbBridge.exec(command, timeoutMs)
        }
        if (backend == PrivilegedBackend.NONE) {
            if (ShizukuBridge.isReady()) return ShizukuBridge.exec(command, timeoutMs)
            if (WirelessAdbBridge.isConnected()) return WirelessAdbBridge.exec(command, timeoutMs)
            return false to "no privileged shell (Root, Shizuku, or Wireless ADB) available"
        }
        var shouldFallbackOneShot = false
        synchronized(shellLock) {
            val token = "__JARVIS_DONE_${UUID.randomUUID().toString().replace("-", "")}__"
            try {
                ensurePersistentShellLocked()
                val writer = persistentWriter ?: error("writer unavailable")
                val queue = persistentLineQueue ?: error("queue unavailable")
                queue.clear()
                writer.write("{\n$command\n} </dev/null\necho \"$token:\$?\"\n")
                writer.flush()

                val (completed, code, output) = pollUntilToken(queue, token, timeoutMs)
                if (completed) {
                    cachedRootAvailable = true
                    return (code == 0) to output
                }
                closePersistentShellLocked()
                if (code == -1) {
                    val timeoutSec = (timeoutMs / 1000L).coerceAtLeast(1L)
                    val prefix = if (output.isNotBlank()) "${output.take(1500)}\n" else ""
                    return false to "${prefix}root 命令执行超时（>${timeoutSec}s），已强停避免卡死"
                }
                shouldFallbackOneShot = true
            } catch (_: Exception) {
                closePersistentShellLocked()
                shouldFallbackOneShot = true
            }
        }
        if (shouldFallbackOneShot) {
            val oneShot = execOneShot(command, (timeoutMs / 1000L).coerceAtLeast(2L))
            if (oneShot.first || !ShizukuBridge.isReady()) {
                if (oneShot.first) cachedRootAvailable = true
                return oneShot
            }
            cachedRootAvailable = false
            return ShizukuBridge.exec(command, timeoutMs)
        }
        return false to "privileged execution aborted"
    }

    fun execBinary(command: String, timeoutMs: Long = 6_000L): ByteArray? {
        if (command.isBlank()) return null
        val backend = activeBackend()
        if (backend == PrivilegedBackend.SHIZUKU) {
            return ShizukuBridge.execBinary(command, timeoutMs)
        }
        if (backend == PrivilegedBackend.WIRELESS_ADB) {
            return WirelessAdbBridge.execBinary(command, timeoutMs)
        }
        if (backend == PrivilegedBackend.NONE) {
            return when {
                ShizukuBridge.isReady() -> ShizukuBridge.execBinary(command, timeoutMs)
                WirelessAdbBridge.isConnected() -> WirelessAdbBridge.execBinary(command, timeoutMs)
                else -> null
            }
        }
        val suBytes = runCatching {
            val process = ProcessBuilder("su", "-c", command).start()
            val bytes = process.inputStream.readBytes()
            val finished = process.waitFor(timeoutMs.coerceAtLeast(1000L), TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                null
            } else if (process.exitValue() == 0 && bytes.isNotEmpty()) {
                cachedRootAvailable = true
                bytes
            } else {
                null
            }
        }.getOrNull()
        if (suBytes != null) return suBytes
        if (ShizukuBridge.isReady()) {
            cachedRootAvailable = false
            return ShizukuBridge.execBinary(command, timeoutMs)
        }
        return null
    }

    private fun ensurePersistentShellLocked() {
        val proc = persistentProcess
        val q = persistentLineQueue
        if (proc != null && proc.isAlive && persistentWriter != null && q != null) return
        closePersistentShellLocked()
        val started = ProcessBuilder("su").redirectErrorStream(true).start()
        val queue = LinkedBlockingQueue<String>()
        val reader = BufferedReader(InputStreamReader(started.inputStream, Charsets.UTF_8))
        val readerThread = Thread({
            try {
                while (true) {
                    val line = reader.readLine() ?: break
                    if (queue.size < 4096) queue.offer(line)
                }
            } catch (_: Exception) {
            } finally {
                runCatching { reader.close() }
                queue.offer(EOF_SENTINEL)
            }
        }, "jarvis-root-reader").apply {
            isDaemon = true
            start()
        }
        persistentProcess = started
        persistentWriter = OutputStreamWriter(started.outputStream, Charsets.UTF_8)
        persistentLineQueue = queue
        persistentReaderThread = readerThread
    }

    private fun closePersistentShellLocked() {
        runCatching { persistentWriter?.close() }
        runCatching { persistentProcess?.inputStream?.close() }
        runCatching { persistentProcess?.destroyForcibly() }
        persistentReaderThread?.interrupt()
        persistentLineQueue = null
        persistentReaderThread = null
        persistentWriter = null
        persistentProcess = null
    }

    private fun execOneShot(command: String, timeoutSec: Long): Pair<Boolean, String> = runCatching {
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        runCatching { process.outputStream.close() }
        val out = StringBuilder()
        val reader = Thread {
            runCatching {
                process.inputStream.bufferedReader().forEachLine { line ->
                    synchronized(out) {
                        if (out.length < 12_000) {
                            if (out.isNotEmpty()) out.append('\n')
                            out.append(line)
                        }
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
        val finished = process.waitFor(timeoutSec, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            runCatching { process.inputStream.close() }
        }
        reader.join(500)
        val outStr = synchronized(out) { out.toString() }
        if (!finished) {
            val prefix = if (outStr.isNotBlank()) "${outStr.take(1500)}\n" else ""
            false to "${prefix}root 命令执行超时（>${timeoutSec}s），已强停避免卡死"
        } else {
            (process.exitValue() == 0) to outStr
        }
    }.getOrDefault(false to "su execution failed")

    fun inspectSystemStatus(context: Context): CapabilityResult {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        ShizukuBridge.initPackage(appCtx)
        val userId = Process.myUid() / 100000
        val pkg = appCtx.packageName
        val a11yEnabled = AccessibilityStartupManager(appCtx).isEnabled()
        val notifEnabled = AutomationManager(appCtx).hasNotificationAccess()
        val overlayEnabled = Settings.canDrawOverlays(appCtx)
        val cameraGranted = appCtx.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val audioGranted = appCtx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val batteryWhitelisted = pm?.isIgnoringBatteryOptimizations(pkg) == true

        val shizukuInstalled = ShizukuBridge.isInstalled(appCtx)
        val shizukuAlive = ShizukuBridge.isBinderAlive()
        val shizukuGranted = ShizukuBridge.hasPermission()
        val shizukuUid = if (shizukuAlive) ShizukuBridge.shizukuUid() else -1

        val (shellOk, shellInfo) = execFast(
            "id; test -d '$MODULE_DIR' && echo MODULE_INSTALLED=1 || echo MODULE_INSTALLED=0; " +
                "test -x /data/adb/ksu/bin/ksud && echo MANAGER=KernelSU || (command -v magisk >/dev/null 2>&1 && echo MANAGER=Magisk || echo MANAGER=Shell)",
            5_000L
        )
        val moduleInstalled = shellInfo.contains("MODULE_INSTALLED=1")
        val managerName = Regex("MANAGER=([A-Za-z0-9_]+)").find(shellInfo)?.groupValues?.getOrNull(1) ?: "Unknown"
        val isUid0 = shellOk && shellInfo.contains("uid=0")
        if (isUid0) cachedRootAvailable = true
        val backend = selectPrivilegedBackend(
            rootMode = appCtx.getSharedPreferences("jarvis_config", Context.MODE_PRIVATE).getInt("rootMode", 1),
            rootAvailable = isUid0,
            shizukuGranted = shizukuGranted,
            shizukuUid = shizukuUid
        )

        val data = JSONObject()
            .put("androidUserId", userId)
            .put("backend", backend.key)
            .put("backendLabel", backend.label)
            .put("privilegedActive", isUid0 || (shizukuGranted && shellOk))
            .put("rootActive", isUid0)
            .put("rootManager", managerName)
            .put("persistentShellAlive", persistentProcess?.isAlive == true)
            .put("shizukuInstalled", shizukuInstalled)
            .put("shizukuAlive", shizukuAlive)
            .put("shizukuGranted", shizukuGranted)
            .put("shizukuUid", shizukuUid)
            .put("moduleInstalled", moduleInstalled)
            .put("modulePath", MODULE_DIR)
            .put("accessibilityEnabled", a11yEnabled)
            .put("notificationAccessEnabled", notifEnabled)
            .put("overlayGranted", overlayEnabled)
            .put("cameraGranted", cameraGranted)
            .put("recordAudioGranted", audioGranted)
            .put("batteryOptimizationIgnored", batteryWhitelisted)

        return CapabilityResult(
            true,
            "当前特权通道=${backend.label}，Root=${isUid0}($managerName)，Shizuku=${if (shizukuGranted) "已授权(uid=$shizukuUid)" else if (shizukuAlive) "已运行待授权" else "未运行"}，" +
                "系统模块=${if (moduleInstalled) "已安装" else "未安装"}，无障碍=$a11yEnabled，通知访问=$notifEnabled，悬浮窗=$overlayEnabled，省电白名单=$batteryWhitelisted",
            data
        )
    }

    /**
     * 一键通过 Root 或 Shizuku 自动为当前 Android 用户的 Jarvis 授予全部系统权限、开启无障碍与通知监听、加入电池优化白名单。
     */
    fun grantAllPermissions(context: Context): CapabilityResult {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        ShizukuBridge.initPackage(appCtx)
        val userId = Process.myUid() / 100000
        val pkg = appCtx.packageName
        val a11yCompObj = ComponentName(appCtx, JarvisAccessibilityService::class.java)
        val a11yComp = a11yCompObj.flattenToString()
        val a11yCompShort = a11yCompObj.flattenToShortString()
        val notifComp = ComponentName(appCtx, JarvisNotificationListenerService::class.java).flattenToString()

        val script = buildString {
            // 1. 先放开 Android 13+ 受限设置并授予常规运行时权限
            appendLine("appops set --user $userId $pkg ACCESS_RESTRICTED_SETTINGS allow 2>/dev/null || true")
            appendLine("pm grant --user $userId $pkg android.permission.CAMERA 2>/dev/null || true")
            appendLine("pm grant --user $userId $pkg android.permission.RECORD_AUDIO 2>/dev/null || true")
            appendLine("pm grant --user $userId $pkg android.permission.POST_NOTIFICATIONS 2>/dev/null || true")
            appendLine("pm grant --user $userId $pkg android.permission.WRITE_SECURE_SETTINGS 2>/dev/null || true")
            appendLine("pm grant --user $userId $pkg android.permission.SYSTEM_ALERT_WINDOW 2>/dev/null || true")
            // 2. AppOps 特权（悬浮窗、录屏投射、后台活跃）
            appendLine("appops set --user $userId $pkg SYSTEM_ALERT_WINDOW allow 2>/dev/null || true")
            appendLine("appops set --user $userId $pkg PROJECT_MEDIA allow 2>/dev/null || true")
            appendLine("appops set --user $userId $pkg RUN_IN_BACKGROUND allow 2>/dev/null || true")
            appendLine("appops set --user $userId $pkg RUN_ANY_IN_BACKGROUND allow 2>/dev/null || true")
            appendLine("appops set --user $userId $pkg START_FOREGROUND allow 2>/dev/null || true")
            // 3. 电池优化白名单与待机桶最高级
            appendLine("dumpsys deviceidle whitelist +$pkg >/dev/null 2>&1 || true")
            appendLine("am set-standby-bucket --user $userId $pkg active 2>/dev/null || true")
            // 4. 合并并启用无障碍服务
            appendLine("cur_a11y=\$(settings --user $userId get secure enabled_accessibility_services 2>/dev/null)")
            appendLine("if [ \"\$cur_a11y\" = \"null\" ] || [ -z \"\$cur_a11y\" ]; then")
            appendLine("  settings --user $userId put secure enabled_accessibility_services '$a11yComp'")
            appendLine("elif ! echo \"\$cur_a11y\" | grep -qE '$a11yComp|$a11yCompShort'; then")
            appendLine("  settings --user $userId put secure enabled_accessibility_services \"\${cur_a11y}:$a11yComp\"")
            appendLine("fi")
            appendLine("settings --user $userId put secure accessibility_enabled 1")
            // 5. 合并并启用通知监听服务
            appendLine("cmd notification allow_listener '$notifComp' $userId 2>/dev/null || true")
            appendLine("cur_notif=\$(settings --user $userId get secure enabled_notification_listeners 2>/dev/null)")
            appendLine("if [ \"\$cur_notif\" = \"null\" ] || [ -z \"\$cur_notif\" ]; then")
            appendLine("  settings --user $userId put secure enabled_notification_listeners '$notifComp'")
            appendLine("elif ! echo \"\$cur_notif\" | grep -q '$notifComp'; then")
            appendLine("  settings --user $userId put secure enabled_notification_listeners \"\${cur_notif}:$notifComp\"")
            appendLine("fi")
            appendLine("echo GRANT_ALL_OK")
        }

        val (ok, out) = execFast(script, 12_000L)
        if (!AccessibilityStartupManager(appCtx).isEnabled()) {
            runCatching {
                val cr = appCtx.contentResolver
                val cur = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty().trim()
                val next = when {
                    cur.isBlank() || cur == "null" -> a11yComp
                    cur.split(':').any { ComponentName.unflattenFromString(it) == ComponentName.unflattenFromString(a11yComp) } -> cur
                    else -> "$cur:$a11yComp"
                }
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next)
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            }
        }

        val status = inspectSystemStatus(appCtx)
        val data = status.data ?: JSONObject()
        val backendLabel = data.optString("backendLabel", "特权通道")
        val manualList = computeManualRequiredPermissions(
            accessibilityEnabled = data.optBoolean("accessibilityEnabled", false),
            overlayGranted = data.optBoolean("overlayGranted", false),
            notificationAccessEnabled = data.optBoolean("notificationAccessEnabled", false),
            batteryOptimizationIgnored = data.optBoolean("batteryOptimizationIgnored", false)
        )
        data.put("manualRequired", org.json.JSONArray(manualList))
        val msg = formatGrantAllMessage(backendLabel, manualList, status.message)
        return CapabilityResult(ok && out.contains("GRANT_ALL_OK"), msg, data)
    }

    internal fun computeManualRequiredPermissions(
        accessibilityEnabled: Boolean,
        overlayGranted: Boolean,
        notificationAccessEnabled: Boolean,
        batteryOptimizationIgnored: Boolean
    ): List<String> = buildList {
        if (!accessibilityEnabled) add("无障碍")
        if (!overlayGranted) add("悬浮窗")
        if (!notificationAccessEnabled) add("通知访问")
        if (!batteryOptimizationIgnored) add("省电白名单")
    }

    internal fun formatGrantAllMessage(
        backendLabel: String,
        manualList: List<String>,
        statusSummary: String
    ): String = if (manualList.isEmpty()) {
        "已通过 $backendLabel 一键开启全部权限并加入省电白名单：$statusSummary"
    } else {
        "已通过 $backendLabel 自动开启部分权限（剩余项受系统 ROM 限制需手动开启：${manualList.joinToString("、")}）：$statusSummary"
    }

    /**
     * 生成并安装 KernelSU / SukiSU / Magisk 系统特权与后台看门狗模块（/data/adb/modules/jarvis_system_privilege）。
     * 同时立即在后台拉起看门狗进程，确保持续守护 Jarvis 无障碍与 Bridge 服务。
     */
    fun installSystemModule(context: Context): CapabilityResult {
        val userId = Process.myUid() / 100000
        val pkg = context.packageName
        val a11yComp = ComponentName(context, JarvisAccessibilityService::class.java).flattenToString()
        val notifComp = ComponentName(context, JarvisNotificationListenerService::class.java).flattenToString()
        val bridgeComp = ComponentName(context, JarvisBridgeService::class.java).flattenToString()

        val moduleProp = """
            id=$MODULE_ID
            name=Jarvis AI System Privilege & Watchdog
            version=v1.0.0
            versionCode=100
            author=Jarvis
            description=Elevates Jarvis permissions, whitelists battery/background limits, and runs a root watchdog to auto-revive Jarvis Accessibility and BridgeService.
        """.trimIndent() + "\n"

        val privPermsXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <permissions>
                <privapp-permissions package="$pkg">
                    <permission name="android.permission.WRITE_SECURE_SETTINGS"/>
                    <permission name="android.permission.CAPTURE_VIDEO_OUTPUT"/>
                    <permission name="android.permission.INTERACT_ACROSS_USERS"/>
                    <permission name="android.permission.INTERACT_ACROSS_USERS_FULL"/>
                    <permission name="android.permission.START_ACTIVITIES_FROM_BACKGROUND"/>
                    <permission name="android.permission.REAL_GET_TASKS"/>
                    <permission name="android.permission.PACKAGE_USAGE_STATS"/>
                    <permission name="android.permission.DUMP"/>
                </privapp-permissions>
            </permissions>
        """.trimIndent() + "\n"

        val sysconfigXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <config>
                <allow-in-power-save package="$pkg" />
                <allow-in-data-usage-save package="$pkg" />
                <allow-unthrottled-location package="$pkg" />
            </config>
        """.trimIndent() + "\n"

        val serviceSh = buildWatchdogServiceScript(
            pkg = pkg,
            a11yComp = a11yComp,
            notifComp = notifComp,
            bridgeComp = bridgeComp,
            userId = userId
        )

        val zipFile = File(context.filesDir, "jarvis/$MODULE_ID.zip")
        runCatching {
            zipFile.parentFile?.mkdirs()
            ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
                fun putEntry(name: String, content: String) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(content.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                putEntry("module.prop", moduleProp)
                putEntry("service.sh", serviceSh)
                putEntry("system/etc/permissions/privapp-permissions-$pkg.xml", privPermsXml)
                putEntry("system/etc/sysconfig/jarvis-whitelist.xml", sysconfigXml)
            }
        }

        val stageDir = File(context.filesDir, "jarvis/module_stage").apply { mkdirs() }
        File(stageDir, "module.prop").writeText(moduleProp)
        File(stageDir, "service.sh").writeText(serviceSh)
        File(stageDir, "privapp-permissions-$pkg.xml").writeText(privPermsXml)
        File(stageDir, "jarvis-whitelist.xml").writeText(sysconfigXml)

        val installScript = buildString {
            appendLine("mkdir -p '$MODULE_DIR/system/etc/permissions' '$MODULE_DIR/system/etc/sysconfig'")
            appendLine("cp '${File(stageDir, "module.prop").absolutePath}' '$MODULE_DIR/module.prop'")
            appendLine("cp '${File(stageDir, "service.sh").absolutePath}' '$MODULE_DIR/service.sh'")
            appendLine("cp '${File(stageDir, "privapp-permissions-$pkg.xml").absolutePath}' '$MODULE_DIR/system/etc/permissions/privapp-permissions-$pkg.xml'")
            appendLine("cp '${File(stageDir, "jarvis-whitelist.xml").absolutePath}' '$MODULE_DIR/system/etc/sysconfig/jarvis-whitelist.xml'")
            appendLine("chmod 0644 '$MODULE_DIR/module.prop' '$MODULE_DIR/system/etc/permissions/privapp-permissions-$pkg.xml' '$MODULE_DIR/system/etc/sysconfig/jarvis-whitelist.xml'")
            appendLine("chmod 0755 '$MODULE_DIR/service.sh'")
            appendLine("rm -f '$MODULE_DIR/disable' '$MODULE_DIR/remove'")
            appendLine("echo MODULE_DEPLOYED_OK")
        }

        val (ok, out) = execFast(installScript, 12_000L)
        grantAllPermissions(context)
        return CapabilityResult(
            ok && out.contains("MODULE_DEPLOYED_OK"),
            if (ok && out.contains("MODULE_DEPLOYED_OK")) {
                "已成功部署 KernelSU/Magisk 系统特权与看门狗模块（$MODULE_DIR，归档包：${zipFile.absolutePath}），并已完成全权限自授！"
            } else {
                "模块部署失败：$out"
            },
            JSONObject()
                .put("moduleDir", MODULE_DIR)
                .put("zipPath", zipFile.absolutePath)
                .put("deployed", ok && out.contains("MODULE_DEPLOYED_OK"))
        )
    }

    fun removeSystemModule(): CapabilityResult {
        val (ok, out) = execFast("rm -rf '$MODULE_DIR' && echo MODULE_REMOVED_OK", 8_000L)
        return CapabilityResult(
            ok && out.contains("MODULE_REMOVED_OK"),
            if (ok) "已移除 Jarvis 系统特权模块（$MODULE_DIR）" else "移除失败：$out"
        )
    }

    private fun isFullRoot(context: Context): Boolean =
        context.getSharedPreferences("jarvis_config", Context.MODE_PRIVATE).getInt("rootMode", 1) == 2

    /**
     * 生成低开销 Root 看门狗脚本：
     * 1. 开机一次性授予白名单、AppOps 与温和 VM/zRAM 参数（swappiness=60, vfs_cache_pressure=80）；
     * 2. 巡检间隔 180s，且仅在无障碍被系统关闭或 :daemon 进程实际退出时才唤醒 Binder/AMS，杜绝高频轮询空耗 CPU。
     */
    internal fun buildWatchdogServiceScript(
        pkg: String,
        a11yComp: String,
        notifComp: String,
        bridgeComp: String,
        userId: Int
    ): String {
        val secondaryUserLine = if (userId != 0) "grant_once_for_user $userId" else ""
        val secondaryHealLine = if (userId != 0) "heal_light_for_user $userId" else ""
        return """
            #!/system/bin/sh
            MODDIR=${'$'}{0%/*}
            while [ "${'$'}(getprop sys.boot_completed)" != "1" ]; do
                sleep 3
            done
            sleep 6

            apply_vm_tuning() {
                echo 60 > /proc/sys/vm/swappiness 2>/dev/null || true
                echo 80 > /proc/sys/vm/vfs_cache_pressure 2>/dev/null || true
                echo 15 > /proc/sys/vm/dirty_ratio 2>/dev/null || true
                echo 5 > /proc/sys/vm/dirty_background_ratio 2>/dev/null || true
                echo 0 > /proc/sys/vm/page-cluster 2>/dev/null || true
            }

            grant_once_for_user() {
                U="${'$'}1"
                pm path --user "${'$'}U" $pkg >/dev/null 2>&1 || return 0
                dumpsys deviceidle whitelist +$pkg >/dev/null 2>&1 || true
                appops set --user "${'$'}U" $pkg SYSTEM_ALERT_WINDOW allow 2>/dev/null || true
                appops set --user "${'$'}U" $pkg PROJECT_MEDIA allow 2>/dev/null || true
                appops set --user "${'$'}U" $pkg RUN_IN_BACKGROUND allow 2>/dev/null || true
                appops set --user "${'$'}U" $pkg RUN_ANY_IN_BACKGROUND allow 2>/dev/null || true
                am set-standby-bucket --user "${'$'}U" $pkg active 2>/dev/null || true
                cmd notification allow_listener '$notifComp' "${'$'}U" 2>/dev/null || true
            }

            heal_light_for_user() {
                U="${'$'}1"
                cur_a11y=${'$'}(settings --user "${'$'}U" get secure enabled_accessibility_services 2>/dev/null)
                if [ "${'$'}cur_a11y" = "null" ] || [ -z "${'$'}cur_a11y" ]; then
                    settings --user "${'$'}U" put secure enabled_accessibility_services '$a11yComp'
                    settings --user "${'$'}U" put secure accessibility_enabled 1
                elif ! echo "${'$'}cur_a11y" | grep -q '$a11yComp'; then
                    settings --user "${'$'}U" put secure enabled_accessibility_services "${'$'}{cur_a11y}:$a11yComp"
                    settings --user "${'$'}U" put secure accessibility_enabled 1
                fi
                if ! pidof "${pkg}:daemon" >/dev/null 2>&1; then
                    am start-foreground-service --user "${'$'}U" -n '$bridgeComp' >/dev/null 2>&1 || true
                fi
            }

            apply_vm_tuning
            grant_once_for_user 0
            $secondaryUserLine

            while true; do
                heal_light_for_user 0
                $secondaryHealLine
                sleep 180
            done
        """.trimIndent() + "\n"
    }
}
