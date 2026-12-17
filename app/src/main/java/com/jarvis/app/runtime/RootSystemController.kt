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
 * 系统级 Root 接管控制器：
 * 1. 常驻极速 Root Shell 管道（PersistentRootShell）：复用同一个 uid=0 进程，避免每次点击/命令 fork 新 su 的 150ms 开销。
 * 2. 一键全权限自授（grantAllPermissions）：用 root 自动开启无障碍、通知访问、悬浮窗、相机/录音权限及省电白名单。
 * 3. KernelSU (SukiSU) / Magisk 特权与看门狗模块生成与安装（installSystemModule）：
 *    在 /data/adb/modules/jarvis_system_privilege 部署系统白名单、特权 XML 与后台看门狗 service.sh，防止国产 ROM 杀后台或断无障碍。
 */
object RootSystemController {
    private val shellLock = Any()
    private const val MODULE_ID = "jarvis_system_privilege"
    private const val MODULE_DIR = "/data/adb/modules/$MODULE_ID"
    private const val EOF_SENTINEL = "\u0000__JARVIS_ROOT_EOF__\u0000"

    @Volatile private var persistentProcess: java.lang.Process? = null
    @Volatile private var persistentWriter: OutputStreamWriter? = null
    @Volatile private var persistentLineQueue: LinkedBlockingQueue<String>? = null
    @Volatile private var persistentReaderThread: Thread? = null

    fun executeCapability(context: Context, arguments: JSONObject): CapabilityResult {
        val appContext = context.applicationContext
        val fullRoot = isFullRoot(appContext)
        val action = arguments.optString("action", "status").trim().lowercase()
        if (!fullRoot && action != "status") {
            return CapabilityResult(false, "系统级 Root 接管需要先在设置中开启 root 完全模式")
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
                    CapabilityResult(ok, out.ifBlank { "命令已通过常驻 Root 管道执行" }, JSONObject().put("output", out))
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
     * 通过常驻 su 管道极速执行命令；使用非阻塞队列读取与真实硬超时强杀，防止挂起命令把 shellLock 永久锁死。
     */
    fun execFast(command: String, timeoutMs: Long = 8_000L): Pair<Boolean, String> {
        if (command.isBlank()) return false to "empty command"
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
        return if (shouldFallbackOneShot) {
            execOneShot(command, (timeoutMs / 1000L).coerceAtLeast(2L))
        } else {
            false to "root execution aborted"
        }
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
        val userId = Process.myUid() / 100000
        val pkg = context.packageName
        val a11yEnabled = AccessibilityStartupManager(context).isEnabled()
        val notifEnabled = AutomationManager(context).hasNotificationAccess()
        val overlayEnabled = Settings.canDrawOverlays(context)
        val cameraGranted = context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val audioGranted = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val batteryWhitelisted = pm?.isIgnoringBatteryOptimizations(pkg) == true

        val (rootOk, rootInfo) = execFast(
            "id; test -d '$MODULE_DIR' && echo MODULE_INSTALLED=1 || echo MODULE_INSTALLED=0; " +
                "test -x /data/adb/ksu/bin/ksud && echo MANAGER=KernelSU || (command -v magisk >/dev/null 2>&1 && echo MANAGER=Magisk || echo MANAGER=RootShell)",
            5_000L
        )
        val moduleInstalled = rootInfo.contains("MODULE_INSTALLED=1")
        val managerName = Regex("MANAGER=([A-Za-z0-9_]+)").find(rootInfo)?.groupValues?.getOrNull(1) ?: "Unknown"

        val data = JSONObject()
            .put("androidUserId", userId)
            .put("rootActive", rootOk && rootInfo.contains("uid=0"))
            .put("rootManager", managerName)
            .put("persistentShellAlive", persistentProcess?.isAlive == true)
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
            "Root状态=${data.optBoolean("rootActive")}($managerName)，常驻管道=${data.optBoolean("persistentShellAlive")}，" +
                "系统模块=${if (moduleInstalled) "已安装" else "未安装"}，无障碍=$a11yEnabled，通知访问=$notifEnabled，悬浮窗=$overlayEnabled，省电白名单=$batteryWhitelisted",
            data
        )
    }

    /**
     * 一键使用 Root 自动为当前 Android 用户的 Jarvis 授予全部系统权限、开启无障碍与通知监听、加入电池优化白名单。
     */
    fun grantAllPermissions(context: Context): CapabilityResult {
        val userId = Process.myUid() / 100000
        val pkg = context.packageName
        val a11yComp = ComponentName(context, JarvisAccessibilityService::class.java).flattenToString()
        val notifComp = ComponentName(context, JarvisNotificationListenerService::class.java).flattenToString()

        val script = buildString {
            // 1. 常规运行时权限
            appendLine("pm grant --user $userId $pkg android.permission.CAMERA 2>/dev/null || true")
            appendLine("pm grant --user $userId $pkg android.permission.RECORD_AUDIO 2>/dev/null || true")
            appendLine("pm grant --user $userId $pkg android.permission.POST_NOTIFICATIONS 2>/dev/null || true")
            appendLine("pm grant --user $userId $pkg android.permission.WRITE_SECURE_SETTINGS 2>/dev/null || true")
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
            appendLine("elif ! echo \"\$cur_a11y\" | grep -q '$a11yComp'; then")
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
        val status = inspectSystemStatus(context)
        return CapabilityResult(
            ok && out.contains("GRANT_ALL_OK"),
            "已通过 Root 一键开启全部权限并加入省电白名单：${status.message}",
            status.data
        )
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
