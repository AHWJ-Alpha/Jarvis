package com.jarvis.app.runtime

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.provider.Settings
import android.Manifest
import android.os.Build
import android.os.Environment
import android.os.Process
import android.view.KeyEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

enum class CapabilityRisk { LOW, MEDIUM, HIGH }

data class CapabilityRequest(
    val capability: String,
    val arguments: JSONObject,
    val risk: CapabilityRisk,
    val requiresApproval: Boolean
)

data class CapabilityResult(val ok: Boolean, val message: String, val data: JSONObject = JSONObject())

/**
 * Device bridge exposed to OpenClaw. Camera, accessibility and OCR use
 * dedicated capabilities; shell access requires the user's Full root mode.
 */
class DeviceCapabilityBridge(private val context: Context) {
    private val auditLog = File(context.filesDir, "jarvis/logs/capability-audit.jsonl")
    private val memory = OperationMemory.at(context.filesDir)
    private val operationHost = object : OperationHost {
        override fun call(capability: String, arguments: JSONObject): CapabilityResult =
            execute(CapabilityRequest(capability, arguments, CapabilityRisk.HIGH, false))
        override fun inspect(): JSONObject = AccessibilityController.inspect()
        override fun version(packageName: String): String? = runCatching {
            val info = context.packageManager.getPackageInfo(packageName, 0)
            if (Build.VERSION.SDK_INT >= 28) info.longVersionCode.toString() else info.versionCode.toString()
        }.getOrNull()
        override fun fileState(path: String): JSONObject? {
            if (!path.startsWith("/") || path.contains('\n') || path.contains('\u0000')) return null
            val file = File(path)
            if (file.isFile) return JSONObject().put("path", path).put("size", file.length()).put("modified", file.lastModified())
            val privileged = RootSystemController.hasPrivilegedShell(context)
            val quoted = "'" + path.replace("'", "'\\''") + "'"
            val result = rootExec("test -f $quoted && stat -c '%s %Y' $quoted", privileged)
            if (!result.ok) return null
            val parts = result.message.trim().split(Regex("\\s+"))
            val size = parts.getOrNull(0)?.toLongOrNull() ?: return null
            val modified = parts.getOrNull(1)?.toLongOrNull() ?: return null
            return JSONObject().put("path", path).put("size", size).put("modified", modified * 1000)
        }
    }

    fun runOperationMemory(arguments: JSONObject): CapabilityResult = memory.execute(arguments, operationHost)

    fun execute(request: CapabilityRequest, approved: Boolean = false): CapabilityResult {
        // 会话被删除后，网关侧仍在回来的工具调用必须在这里被拒绝，否则点击会继续落到屏幕上。
        DeviceTaskCoordinator.blockedReason()?.let { return CapabilityResult(false, it) }
        if (RemoteExecutionGuard.active && !RemoteExecutionGuard.deviceControlAllowed) {
            return CapabilityResult(false, "远程设备操作尚未在手机设置中授权；本次设备能力未执行。")
        }
        val policy = PersistentCognitiveRuntime.loadPolicy(context)
        val policyVerdict = PersistentCognitiveRuntime.evaluateToolPolicy(request.capability, request.arguments, policy, approved)
        if (!policyVerdict.allowed) {
            return CapabilityResult(
                false,
                policyVerdict.reason,
                JSONObject()
                    .put("riskTier", policyVerdict.tier.name)
                    .put("requiresConfirmation", policyVerdict.requiresConfirmation)
            )
        }
        if (request.requiresApproval && !approved) return CapabilityResult(false, "需要用户确认：${request.capability}")
        val jealousy = JealousyManager(context)
        val blockedWhenSulking = request.capability in setOf(
            "app.launch", "intent.open", "phone.action", "plugin.manage", "virtual.screen",
            "accessibility.click", "accessibility.input",
            "accessibility.perform", "accessibility.swipe", "accessibility.global",
            "root.exec", "runtime.tools", "camera.capture", "operation.memory"
        )
        if (blockedWhenSulking && (jealousy.isSulking() || InteractiveOverlayController.isToolLocked())) {
            val lockMsg = InteractiveOverlayController.lockReason()
            val state = jealousy.loadState()
            return CapabilityResult(
                false,
                lockMsg ?: "💢 正在吃醋闹脾气罢工中（${state.reason}）！在用户在对话框里输入温柔安慰话哄好之前，拒绝继续操作手机！",
                state.toJson()
            )
        }
        val fullRoot = RootSystemController.hasPrivilegedShell(context)
        val before = if (request.capability.startsWith("accessibility.") && request.capability != "accessibility.inspect") {
            AccessibilityController.inspect()
        } else {
            JSONObject()
        }
        FloatingAssistantController.operationStarted(request.capability)
        var operationSucceeded = false
        val startMs = System.currentTimeMillis()
        val result = try {
            when (request.capability) {
            "operation.memory" -> memory.execute(request.arguments, operationHost)
            "companion.memory" -> CompanionMemoryStore.at(context).executeCapability(request.arguments)
            "persona.prompts" -> PersonaPromptManager(context).executeCapability(request.arguments)
            "workspace.manage" -> WorkspaceAutonomousManager.executeCapability(context, request.arguments)
            "phone.action" -> PhoneWorkflowExecutor(context).executePhoneAction(request.arguments)
            "plugin.manage" -> PhoneWorkflowExecutor(context).executePluginManage(request.arguments)
            "virtual.screen" -> VirtualDisplayController.executeCapability(context, request.arguments)
            "cognitive.runtime" -> PersistentCognitiveRuntime.executeCapability(context, request.arguments)
            "ui.inject" -> InteractiveOverlayController.executeCapability(context, request.arguments)
            "root.system" -> RootSystemController.executeCapability(context, request.arguments)
            "social.watchdog" -> SocialWatchdogManager(context).executeCapability(request.arguments)
            "app.settings" -> AppSettingsManager(context).executeCapability(request.arguments)
            "skill.handbook" -> SkillHandbookManager(context).executeCapability(request.arguments)
            "butler.hub" -> ButlerEventHub.executeCapability(context, request.arguments)
            "chat.guard" -> ChatGuard24hManager.executeCapability(context, request.arguments)
            "napcat.qq" -> NapCatOneBotBridge.executeCapability(context, request.arguments)
            "system.health" -> SystemHealthManager.executeCapability(context, request.arguments)
            "gateway.sync" -> gatewaySync(request.arguments)
            "device.info" -> {
                val devFacts = CognitiveWorldModel.refreshDeviceFacts(context)
                val activeIntents = PersistentCognitiveRuntime.intentionStore(context).list()
                    .count { it.status == IntentionStatus.ACTIVE || it.status == IntentionStatus.WAITING }
                CapabilityResult(true, "设备信息可用", JSONObject()
                    .put("package", context.packageName).put("manufacturer", Build.MANUFACTURER)
                    .put("brand", Build.BRAND).put("model", Build.MODEL)
                    .put("androidVersion", Build.VERSION.RELEASE).put("sdk", Build.VERSION.SDK_INT)
                    .put("androidUserId", Process.myUid() / 100000)
                    .put("externalStorage", Environment.getExternalStorageDirectory().absolutePath)
                    .put("currentTime", java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date()))
                    .put("dayOfWeek", arrayOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")[java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_WEEK) - 1])
                    .put("timestampMs", System.currentTimeMillis())
                    .put("batteryPercent", devFacts.batteryPercent)
                    .put("isCharging", devFacts.charging)
                    .put("batteryTemperatureC", if (devFacts.batteryTemperatureC.isFinite()) devFacts.batteryTemperatureC else JSONObject.NULL)
                    .put("thermalStatus", devFacts.thermalStatus)
                    .put("ramTotalMb", devFacts.ramTotalMb)
                    .put("ramAvailableMb", devFacts.ramAvailableMb)
                    .put("ramUsedPercent", devFacts.ramUsedPercent)
                    .put("swapUsedMb", devFacts.swapUsedMb)
                    .put("lowMemory", devFacts.lowMemory)
                    .put("memoryPressure", devFacts.memoryPressure)
                    .put("cpuCores", devFacts.cpuCores)
                    .put("cpuUsagePercent", devFacts.cpuUsagePercent)
                    .put("cpuPressure", devFacts.cpuPressure)
                    .put("healthLevel", devFacts.healthLevel)
                    .put("screenOn", devFacts.screenOn)
                    .put("keyguardLocked", devFacts.keyguardLocked)
                    .put("worldSnapshotStale", devFacts.isStale())
                    .put("activeIntentionCount", activeIntents)
                    .put("foregroundPackage", ForegroundAppTracker.currentPackage().orEmpty())
                    .put("lastExternalPackage", ForegroundAppTracker.lastExternalPackage().orEmpty())
                    .put("takeover", VirtualDisplayController.takeoverSnapshot()))
            }
            "runtime.tools" -> RuntimeToolManager(context).capability(request.arguments)
            "root.exec" -> rootExec(request.arguments.optString("command"), fullRoot)
            "camera.capture" -> cameraCapture()
            "accessibility.inspect" -> accessibilityInspect()
            "accessibility.click" -> accessibilityClick(request.arguments)
            "accessibility.input" -> accessibilityInput(request.arguments)
            "accessibility.global" -> accessibilityGlobal(request.arguments)
            "accessibility.perform" -> AccessibilityController.perform(request.arguments)
            "accessibility.swipe" -> CapabilityResult(AccessibilityController.swipe(request.arguments), "滑动已执行，需核实界面")
            "app.launch" -> appLaunch(request.arguments)
            "intent.open" -> intentOpen(request.arguments)
            "device.media" -> deviceMedia(request.arguments)
            "assistant.overlay" -> assistantOverlay(request.arguments)
            "automation.manage" -> automationManage(request.arguments)
            "scheduler.sync" -> schedulerSync(request.arguments)
            "web.browser" -> JarvisWebBrowserManager.executeCapability(context, request.arguments)
            "ocr.read" -> accessibilityOcr()
            "notification.read" -> notificationRead()
            else -> CapabilityResult(false, "未知设备能力：${request.capability}")
            }.also { operationSucceeded = it.ok }
        } finally { FloatingAssistantController.operationFinished(operationSucceeded) }
        val durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        runCatching {
            auditLog.parentFile?.mkdirs()
            auditLog.appendText(JSONObject().apply {
                put("capability", request.capability)
                put("action", request.arguments.optString("action", ""))
                put("risk", request.risk.name)
                put("riskTier", policyVerdict.tier.name)
                put("ok", result.ok)
                put("durationMs", durationMs)
                put("messagePreview", result.message.take(100))
                put("fullRoot", fullRoot)
                put("timestamp", System.currentTimeMillis())
            }.toString() + "\n")
        }
        if (!request.capability.startsWith("operation.")) runCatching { memory.record(request.capability, request.arguments, before, result) }
            .onFailure { android.util.Log.w("JarvisOperationMemory", "Recording unavailable", it) }
        if (result.ok) {
            runCatching { SkillEvolutionTracker.recordSuccess(context, request.capability, request.arguments) }
        }
        return result
    }

    companion object {
        fun capabilityNames(): List<String> = listOf(
            "device.info", "camera.capture", "accessibility.inspect", "accessibility.click",
            "accessibility.input", "accessibility.global", "app.launch", "intent.open",
            "device.media", "assistant.overlay", "automation.manage", "companion.memory", "persona.prompts", "workspace.manage",
            "phone.action", "plugin.manage", "virtual.screen", "cognitive.runtime", "ui.inject", "root.system", "social.watchdog", "app.settings", "skill.handbook", "butler.hub", "chat.guard", "napcat.qq", "system.health", "gateway.sync",
            "scheduler.sync", "web.browser",
            "ocr.read", "notification.read", "root.exec", "accessibility.perform", "accessibility.swipe", "operation.memory", "runtime.tools"
        )
    }

    private fun gatewaySync(arguments: JSONObject): CapabilityResult {
        val cfg = GatewayConfig(context)
        val changed = runCatching { cfg.synchronize() }.getOrElse {
            return CapabilityResult(false, "Gateway 配置同步失败：${it.message}")
        }
        val ensureRunning = arguments.optBoolean("ensureRunning", false)
        var started = false
        var msg = if (changed) "Gateway 配置已同步" else "Gateway 配置已是最新"
        if (changed || ensureRunning) {
            val res = runBlocking { OpenClawProcessManager.get(context).start() }
            started = res.started
            msg = res.message
            if (!res.started) {
                return CapabilityResult(
                    false,
                    msg,
                    JSONObject().put("changed", changed).put("started", false)
                )
            }
        }
        return CapabilityResult(
            true,
            msg,
            JSONObject()
                .put("changed", changed)
                .put("started", started)
                .put("warning", cfg.lastWarning ?: "")
        )
    }

    private fun cameraCapture(): CapabilityResult {
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return CapabilityResult(false, "需要相机权限", JSONObject().put("settings", Settings.ACTION_APPLICATION_DETAILS_SETTINGS))
        }
        return runCatching {
            context.startActivity(Intent(context, CameraCaptureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            CapabilityResult(true, "已打开相机取样界面，完成后图片写入 Jarvis captures 目录")
        }.getOrElse { CapabilityResult(false, "无法打开相机：${it.message}") }
    }

    private fun accessibilityInspect(): CapabilityResult {
        if (AccessibilityController.service == null) return CapabilityResult(false, "需要启用 Jarvis 无障碍服务", JSONObject().put("settings", Settings.ACTION_ACCESSIBILITY_SETTINGS))
        return CapabilityResult(true, "已读取当前界面节点", AccessibilityController.inspect())
    }

    private fun accessibilityClick(arguments: JSONObject): CapabilityResult {
        if (AccessibilityController.service == null) return CapabilityResult(false, "需要启用 Jarvis 无障碍服务", JSONObject().put("settings", Settings.ACTION_ACCESSIBILITY_SETTINGS))
        val x = arguments.optDouble("x", Double.NaN)
        val y = arguments.optDouble("y", Double.NaN)
        if (x.isNaN() || y.isNaN()) return CapabilityResult(false, "需要 x 和 y 坐标")
        val durationMs = arguments.optLong("durationMs", 80L).coerceIn(50L, 6000L)
        return CapabilityResult(
            AccessibilityController.click(x.toFloat(), y.toFloat(), durationMs),
            if (durationMs >= 400L) "已提交长按手势（${durationMs}ms）" else "已提交坐标点击"
        )
    }

    private fun accessibilityInput(arguments: JSONObject): CapabilityResult {
        if (AccessibilityController.service == null) return CapabilityResult(false, "需要启用 Jarvis 无障碍服务")
        val text = arguments.optString("text")
        if (text.isBlank() || text.length > 4000) return CapabilityResult(false, "输入文字长度无效")
        val preferredViewId = arguments.optString("viewId", arguments.optString("preferredViewId", "")).trim()
        val preferBottomNonSearch = arguments.optBoolean("preferBottomNonSearch", false)
        return CapabilityResult(
            AccessibilityController.input(
                text,
                context,
                preferredViewId = preferredViewId,
                preferBottomNonSearch = preferBottomNonSearch
            ),
            "已请求向输入框写入文字"
        )
    }

    private fun accessibilityGlobal(arguments: JSONObject): CapabilityResult {
        if (AccessibilityController.service == null) return CapabilityResult(false, "需要启用 Jarvis 无障碍服务")
        val action = arguments.optString("action")
        return CapabilityResult(AccessibilityController.global(action), "已请求执行 $action")
    }

    private fun appLaunch(arguments: JSONObject): CapabilityResult {
        val packageName = arguments.optString("package").trim()
        if (!packageName.matches(Regex("[A-Za-z0-9_.]{3,150}"))) return CapabilityResult(false, "应用包名无效")
        if (VirtualDisplayController.shouldBlockForegroundLaunch(
                VirtualDisplayController.isTakingOver(packageName),
                arguments.optBoolean("forceForeground", false)
            )
        ) {
            val vdId = VirtualDisplayController.currentTakeoverDisplayId()
            return CapabilityResult(
                true,
                "$packageName 正在后台虚拟屏（displayId=$vdId）接管中，已自动拦截前台启动防止把应用弹到主屏；请继续使用 jarvis_virtual_screen 在后台操作",
                JSONObject().put("displayId", vdId).put("blockedForeground", true)
            )
        }
        if (packageName.equals(AutomationManager.PIXIV_PACKAGE, ignoreCase = true)) {
            val after = JealousyManager(context).onOtherImageOrPixivAction("又去打开 Pixiv 看别的画师的美图", isDownload = false)
            if (after.sulking) {
                return CapabilityResult(false, "💢 吃醋爆发啦（${after.reason}）！不准再打开 Pixiv 看别人了，快在对话框输入安慰话哄好我！", after.toJson())
            }
        }
        val intent = context.packageManager.getLaunchIntentForPackage(packageName)
            ?: return CapabilityResult(false, "未找到该应用的启动入口")
        val fullRoot = RootSystemController.hasPrivilegedShell(context)
        val component = intent.component?.flattenToString()
        if (fullRoot && component != null && component.matches(Regex("[A-Za-z0-9_.$/]+"))) {
            // MIUI can silently reject startActivity while Jarvis operates in the background.
            // Resolve through PackageManager and explicitly target this Android user.
            val launched = rootExec("am start --user ${Process.myUid() / 100000} -n '$component'", true)
            return if (launched.ok && !launched.message.contains("Error:")) {
                CapabilityResult(true, "已请求在当前 Android 用户启动 $packageName；请检查界面确认")
            } else CapabilityResult(false, "启动失败：${launched.message}")
        }
        return runCatching {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            CapabilityResult(true, "已启动 $packageName")
        }.getOrElse { CapabilityResult(false, "启动失败：${it.message}") }
    }

    private fun accessibilityOcr(): CapabilityResult {
        if (AccessibilityController.service == null) return CapabilityResult(false, "需要启用 Jarvis 无障碍服务后才能读取界面文字", JSONObject().put("settings", Settings.ACTION_ACCESSIBILITY_SETTINGS))
        val imageResult = AccessibilityController.screenshotOcr(context)
        if (!imageResult.has("error")) {
            val lineCount = imageResult.optJSONArray("elements")?.length() ?: 0
            return CapabilityResult(true, "已完成当前屏幕中文 OCR（识别 $lineCount 行带坐标文字）", imageResult)
        }
        val fallback = AccessibilityController.inspect()
        return CapabilityResult(
            true,
            "截屏 OCR 暂不可用（${imageResult.optString("error")}），已回退无障碍节点文字",
            JSONObject()
                .put("ocrError", imageResult.optString("error"))
                .put("nodes", fallback.optJSONArray("nodes") ?: JSONArray())
        )
    }

    private fun notificationRead(): CapabilityResult {
        if (!NotificationController.active) return CapabilityResult(false, "需要启用 Jarvis 通知访问", JSONObject().put("settings", Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        return CapabilityResult(true, "已读取最近通知", JSONObject().put("notifications", NotificationController.list()))
    }

    private fun rootExec(command: String, fullRoot: Boolean): CapabilityResult {
        if (!fullRoot || command.isBlank()) return CapabilityResult(false, "特权命令需要先授权 Shizuku 或在设置中开启 Root 完全模式")
        return runCatching {
            val (ok, output) = RootSystemController.execFast(command, 10_000L)
            CapabilityResult(ok, output.ifBlank { "特权命令已执行" })
        }.getOrElse { CapabilityResult(false, "命令执行失败：${it.message}") }
    }

    /**
     * 通过 DeepLink / URI / Intent 打开任意视频、网页或应用页面（如 bilibili://video/BV... 或 https://...）。
     * 在 Full Root 模式下优先使用 am start --user <uid> 绕过国产 ROM 后台拉起限制。
     */
    private fun intentOpen(arguments: JSONObject): CapabilityResult {
        val rawUri = arguments.optString("uri").trim()
        if (rawUri.isBlank() || rawUri.length > 2048 || rawUri.any { it == '\n' || it == '\r' || it == '\u0000' }) {
            return CapabilityResult(false, "需要有效的 uri 参数")
        }
        val action = arguments.optString("action", Intent.ACTION_VIEW).trim().ifBlank { Intent.ACTION_VIEW }
        if (!action.matches(Regex("[A-Za-z0-9_.$]{3,160}"))) {
            return CapabilityResult(false, "Intent action 格式无效")
        }
        val pkg = arguments.optString("package").trim()
        if (pkg.isNotEmpty() && !pkg.matches(Regex("[A-Za-z0-9_.]{3,150}"))) {
            return CapabilityResult(false, "目标应用包名无效")
        }
        val mimeType = arguments.optString("mimeType").trim()
        if (mimeType.isNotEmpty() && !mimeType.matches(Regex("[A-Za-z0-9_+.*-]+/[A-Za-z0-9_+.*-]+"))) {
            return CapabilityResult(false, "mimeType 格式无效")
        }
        val fullRoot = RootSystemController.hasPrivilegedShell(context)
        val forceFg = arguments.optBoolean("forceForeground", false)
        val redirectVdId = if (pkg.isNotEmpty() && VirtualDisplayController.shouldBlockForegroundLaunch(
                VirtualDisplayController.isTakingOver(pkg),
                forceFg
            )
        ) VirtualDisplayController.currentTakeoverDisplayId() else -1
        if (fullRoot) {
            val userId = Process.myUid() / 100000
            val quotedUri = "'" + rawUri.replace("'", "'\\''") + "'"
            val cmd = buildString {
                append("am start --user ").append(userId)
                if (redirectVdId > 0) append(" --display ").append(redirectVdId)
                append(" -a '").append(action).append("'")
                append(" -d ").append(quotedUri)
                if (mimeType.isNotEmpty()) append(" -t '").append(mimeType).append("'")
                if (pkg.isNotEmpty()) append(" -p '").append(pkg).append("'")
            }
            val rootLaunched = rootExec(cmd, true)
            if (rootLaunched.ok && !rootLaunched.message.contains("Error:")) {
                return CapabilityResult(
                    true,
                    if (redirectVdId > 0) "已在后台虚拟屏(displayId=$redirectVdId)打开 $rawUri" else "已通过 root Intent 打开 $rawUri",
                    JSONObject().put("uri", rawUri).put("package", pkg).put("via", "root")
                )
            }
        }
        if (pkg.isNotEmpty() && VirtualDisplayController.shouldBlockForegroundLaunch(
                VirtualDisplayController.isTakingOver(pkg),
                forceFg
            )
        ) {
            return CapabilityResult(
                false,
                "$pkg 正在后台虚拟屏接管中，已拦截前台 Intent 启动防止抢占主屏",
                JSONObject().put("displayId", redirectVdId).put("blockedForeground", true)
            )
        }
        return runCatching {
            val parsed = Uri.parse(rawUri)
            val intent = Intent(action, parsed).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (mimeType.isNotEmpty()) intent.setDataAndType(parsed, mimeType)
            if (pkg.isNotEmpty()) intent.setPackage(pkg)
            context.startActivity(intent)
            CapabilityResult(
                true,
                "已打开链接/媒体：$rawUri",
                JSONObject().put("uri", rawUri).put("package", pkg).put("via", "intent")
            )
        }.getOrElse { CapabilityResult(false, "打开链接失败：${it.message}") }
    }

    /**
     * 控制手机媒体音量、震动反馈（含心跳/猫呼噜/惊悚脉冲节奏）与媒体播放键。
     */
    private fun deviceMedia(arguments: JSONObject): CapabilityResult {
        val action = arguments.optString("action", "status").trim().lowercase()
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return CapabilityResult(false, "音频服务不可用")
        val streamType = when (arguments.optString("stream", "music").lowercase()) {
            "ring" -> AudioManager.STREAM_RING
            "notification" -> AudioManager.STREAM_NOTIFICATION
            "alarm" -> AudioManager.STREAM_ALARM
            else -> AudioManager.STREAM_MUSIC
        }
        return when (action) {
            "status" -> {
                val cur = audio.getStreamVolume(streamType)
                val max = audio.getStreamMaxVolume(streamType).coerceAtLeast(1)
                val pct = (cur * 100) / max
                CapabilityResult(
                    true,
                    "当前音量 $pct% ($cur/$max)",
                    JSONObject().put("volume", cur).put("maxVolume", max).put("percent", pct)
                        .put("inCall", audio.mode == AudioManager.MODE_IN_CALL || audio.mode == AudioManager.MODE_IN_COMMUNICATION)
                )
            }
            "volume" -> {
                val pct = arguments.optInt("percent", -1)
                if (pct !in 0..100) return CapabilityResult(false, "percent 需在 0..100 之间")
                val max = audio.getStreamMaxVolume(streamType).coerceAtLeast(1)
                val target = ((pct * max) + 50) / 100
                runCatching {
                    audio.setStreamVolume(streamType, target.coerceIn(0, max), 0)
                    CapabilityResult(
                        true,
                        "已将音量调整为 $pct% ($target/$max)",
                        JSONObject().put("volume", target).put("maxVolume", max).put("percent", pct)
                    )
                }.getOrElse { CapabilityResult(false, "调整音量失败：${it.message}") }
            }
            "vibrate" -> {
                val patternKey = arguments.optString("pattern", "").lowercase()
                val durationMs = arguments.optLong("durationMs", 400L).coerceIn(40L, 5000L)
                val ok = triggerVibration(patternKey, durationMs)
                CapabilityResult(
                    ok,
                    if (ok) "已触发震动反馈（${patternKey.ifBlank { "${durationMs}ms" }}）" else "设备不支持震动或震动失败"
                )
            }
            "speak" -> {
                val text = arguments.optString("text", "").trim()
                if (text.isBlank()) return CapabilityResult(false, "请提供需要朗读的 text 参数")
                val voice = arguments.optString("voice", "").trim().takeIf { it.isNotEmpty() }
                val rate = if (arguments.has("rate")) arguments.optDouble("rate") else null
                val pitch = if (arguments.has("pitch")) arguments.optInt("pitch") else null

                val latch = java.util.concurrent.CountDownLatch(1)
                var playOk = false
                var playDetail = ""
                VoicePlaybackManager.speak(
                    context = context,
                    text = text,
                    voice = voice,
                    rate = rate,
                    pitch = pitch
                ) { st, _, info ->
                    when (st) {
                        VoicePlaybackManager.PlayState.PLAYING -> {
                            playOk = true
                            playDetail = info
                            latch.countDown()
                        }
                        VoicePlaybackManager.PlayState.ERROR -> {
                            playOk = false
                            playDetail = info
                            latch.countDown()
                        }
                        else -> Unit
                    }
                }
                latch.await(15, TimeUnit.SECONDS)
                if (playOk) {
                    CapabilityResult(
                        true,
                        "已开始语音播报（${playDetail.ifBlank { "edge" }}）：${text.take(40)}",
                        JSONObject().put("provider", playDetail).put("length", text.length)
                    )
                } else {
                    CapabilityResult(false, playDetail.ifBlank { "语音合成或播放超时" })
                }
            }
            "stop_speak" -> {
                VoicePlaybackManager.stop()
                CapabilityResult(true, "已停止语音播报")
            }
            "key" -> {
                val keyName = arguments.optString("key", "play_pause").lowercase()
                val keyCode = when (keyName) {
                    "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
                    "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
                    "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                    "previous", "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                    "mute" -> KeyEvent.KEYCODE_VOLUME_MUTE
                    else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                }
                runCatching {
                    audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
                    audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
                    CapabilityResult(true, "已发送媒体按键：$keyName")
                }.getOrElse { CapabilityResult(false, "发送媒体按键失败：${it.message}") }
            }
            else -> CapabilityResult(false, "未知的 device.media action：$action")
        }
    }

    private fun triggerVibration(patternKey: String, durationMs: Long): Boolean =
        HapticScheduler.play(context, patternKey, durationMs)

    /**
     * 悬浮球冒泡说话与整蛊突袭特效（Jump-Scare / 猫爪扑击 / 幽灵弹窗 + 可选联动打开恐怖/整蛊视频链接）。
     */
    private fun assistantOverlay(arguments: JSONObject): CapabilityResult {
        val action = arguments.optString("action", "bubble").trim().lowercase()
        val title = arguments.optString("title", "").trim().take(80)
        val message = arguments.optString("message", "").trim().take(600)
        return when (action) {
            "dismiss" -> {
                FloatingAssistantService.dismissPrank(context)
                CapabilityResult(true, "已收起整蛊浮层")
            }
            "bubble" -> {
                if (message.isBlank()) return CapabilityResult(false, "bubble 需要提供 message 内容")
                val fullBubble = if (title.isNotBlank()) "【$title】$message" else message
                FloatingAssistantController.showBubbleMessage(fullBubble)
                DaemonClient.appendToActiveSessionAsync(context, "assistant", fullBubble, "bubble")
                if (Settings.canDrawOverlays(context)) {
                    FloatingAssistantService.bubbleMessage(context, title, message)
                }
                CapabilityResult(true, "已在悬浮球弹出消息：${message.take(80)}")
            }
            "prank" -> {
                val manager = ProactiveAssistantManager(context)
                if (manager.isInCall()) {
                    return CapabilityResult(false, "当前处于通话中，安全护栏已阻止整蛊弹窗")
                }
                val style = arguments.optString("style", "cat_pounce").trim().ifBlank { "cat_pounce" }
                val durationMs = arguments.optLong("durationMs", 2800L).coerceIn(800L, 8000L)
                val vibrate = arguments.optBoolean("vibrate", false)
                val uri = arguments.optString("uri", "").trim()
                if (vibrate) {
                    triggerVibration(if (style == "ghost") "spooky" else "heartbeat", 600L)
                }
                val prankSummary = "【${title.ifBlank { "猫猫突袭" }}】${message.ifBlank { "喵呜！吓你一跳~" }}"
                DaemonClient.appendToActiveSessionAsync(context, "assistant", prankSummary, "popup")
                val overlayShown = if (Settings.canDrawOverlays(context)) {
                    FloatingAssistantService.prankOverlay(context, style, title, message, durationMs)
                    true
                } else {
                    FloatingAssistantController.showBubbleMessage(prankSummary)
                    false
                }
                var uriOpened = false
                if (uri.isNotBlank()) {
                    uriOpened = intentOpen(JSONObject().put("uri", uri)).ok
                }
                CapabilityResult(
                    true,
                    buildString {
                        append(if (overlayShown) "已触发「$style」整蛊浮层特效" else "已记录整蛊消息（悬浮窗权限未开，仅在应用内展示）")
                        if (vibrate) append(" + 震动反馈")
                        if (uri.isNotBlank()) append(if (uriOpened) " + 已拉起视频/链接 $uri" else "（链接拉起失败）")
                    },
                    JSONObject().put("overlayShown", overlayShown).put("vibrate", vibrate).put("uriOpened", uriOpened)
                )
            }
            "jealous" -> {
                val manager = ProactiveAssistantManager(context)
                if (manager.isInCall()) {
                    return CapabilityResult(false, "当前处于通话中，暂不触发吃醋锁屏")
                }
                val reason = message.ifBlank { title }.ifBlank { "主人总是在看别人的美图、让我下别人的图！" }
                if (arguments.optBoolean("vibrate", false)) {
                    triggerVibration("heartbeat", 500L)
                }
                val state = JealousyManager(context).triggerSulking(reason, showOverlay = true)
                DaemonClient.appendToActiveSessionAsync(context, "assistant", "💢 吃醋罢工：${state.reason}", "jealousy")
                CapabilityResult(
                    true,
                    "已进入吃醋罢工状态并弹出安慰输入框：${state.reason}（在主人输入安慰话哄好前，所有手机操控工具已锁定）",
                    state.toJson()
                )
            }
            "jealous_status" -> {
                val state = JealousyManager(context).loadState()
                CapabilityResult(true, if (state.sulking) "正在吃醋罢工中：${state.reason}" else "当前心情良好（吃醋值 ${state.score}/${state.threshold}）", state.toJson())
            }
            else -> CapabilityResult(false, "未知的 assistant.overlay action：$action")
        }
    }

    /**
     * 让 AI 能够在对话中直接查看、创建、启停通用自动化规则或配置主动心跳/顽皮模式。
     */
    private fun automationManage(arguments: JSONObject): CapabilityResult {
        val action = arguments.optString("action", "status").trim().lowercase()
        val automationManager = AutomationManager(context)
        val proactiveManager = ProactiveAssistantManager(context)
        return when (action) {
            "status" -> {
                val rulesArray = JSONArray()
                automationManager.list().forEach { rulesArray.put(it.toJson()) }
                CapabilityResult(
                    true,
                    "已读取自动化规则与主动心跳配置",
                    JSONObject()
                        .put("proactive", proactiveManager.loadConfig().toJson())
                        .put("rules", rulesArray)
                )
            }
            "create_rule" -> {
                val title = arguments.optString("title").trim()
                val prompt = arguments.optString("prompt").trim()
                if (title.isBlank() || prompt.isBlank()) {
                    return CapabilityResult(false, "create_rule 需要提供 title 和 prompt")
                }
                val kindRaw = arguments.optString("kind", "CUSTOM_NOTIFICATION").trim().uppercase()
                val kind = runCatching { AutomationKind.valueOf(kindRaw) }
                    .getOrDefault(AutomationKind.CUSTOM_NOTIFICATION)
                val filterOrArtist = arguments.optString("filter", arguments.optString("artist", "")).trim()
                val replyInstruction = arguments.optString("instruction", "").trim()
                var rule = automationManager.create(
                    AutomationDraft(kind = kind, title = title, sourcePrompt = prompt, artist = filterOrArtist)
                )
                if (replyInstruction.isNotBlank()) {
                    rule = automationManager.update(rule.copy(replyInstruction = replyInstruction))
                }
                val autoEnable = arguments.optBoolean("enabled", false)
                var enableNote = "默认暂停，可在任务页检查后启用"
                if (autoEnable) {
                    runCatching { automationManager.setEnabled(rule.id, true) }
                        .onSuccess { rule = it; enableNote = "已启用" }
                        .onFailure { enableNote = "已创建但未能直接启用：${it.message}" }
                }
                CapabilityResult(true, "已创建自动化规则「${rule.title}」（$enableNote）", rule.toJson())
            }
            "toggle_rule" -> {
                val id = arguments.optString("id").trim()
                val enabled = arguments.optBoolean("enabled", true)
                if (id.isBlank()) return CapabilityResult(false, "toggle_rule 需要提供规则 id")
                runCatching { automationManager.setEnabled(id, enabled) }
                    .fold(
                        onSuccess = { CapabilityResult(true, "规则「${it.title}」${if (it.enabled) "已启用" else "已暂停"}", it.toJson()) },
                        onFailure = { CapabilityResult(false, "切换规则失败：${it.message}") }
                    )
            }
            "configure_proactive" -> {
                val enabled = if (arguments.has("enabled")) arguments.optBoolean("enabled") else null
                val level = if (arguments.has("playfulLevel")) PlayfulLevel.fromKey(arguments.optString("playfulLevel")) else null
                val interval = if (arguments.has("intervalMinutes")) arguments.optInt("intervalMinutes") else null
                val spookyUri = if (arguments.has("spookyUri")) arguments.optString("spookyUri") else null
                val quietHours = if (arguments.has("quietHoursProtection")) arguments.optBoolean("quietHoursProtection") else null
                val updated = proactiveManager.updateConfig(
                    enabled = enabled,
                    playfulLevel = level,
                    intervalMinutes = interval,
                    spookyUri = spookyUri,
                    quietHoursProtection = quietHours
                )
                CapabilityResult(
                    true,
                    "已更新主动心跳配置：开关=${updated.enabled}，档位=${updated.playfulLevel.label}，周期=${updated.intervalMinutes}分钟",
                    updated.toJson()
                )
            }
            "trigger_proactive" -> {
                val directive = arguments.optString("directive", "").trim()
                CoroutineScope(Dispatchers.IO).launch {
                    proactiveManager.runProactiveTurn("AI/用户即时触发", directive)
                }
                CapabilityResult(true, "已排入一次主动巡检/顽皮互动回合")
            }
            else -> CapabilityResult(false, "未知的 automation.manage action：$action")
        }
    }

    private fun schedulerSync(arguments: JSONObject): CapabilityResult {
        val nextDueAtMs = arguments.optLong("nextDueAtMs", 0L)
        val ok = DaemonAlarmReceiver.syncNextAlarm(context, nextDueAtMs)
        return CapabilityResult(
            ok,
            if (nextDueAtMs > 0L) "已同步下一次系统级唤醒闹钟 ($nextDueAtMs)" else "已取消空闲定时唤醒闹钟",
            JSONObject().put("nextDueAtMs", nextDueAtMs)
        )
    }
}
