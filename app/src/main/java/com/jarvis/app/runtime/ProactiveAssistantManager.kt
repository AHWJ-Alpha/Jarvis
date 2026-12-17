package com.jarvis.app.runtime

import android.content.Context
import android.media.AudioManager
import android.os.PowerManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar

enum class PlayfulLevel(val key: String, val label: String) {
    OFF("off", "仅正经协助"),
    IDLE("idle", "闲置时偶尔顽皮"),
    ANYTIME("anytime", "随时可顽皮突袭");

    companion object {
        fun fromKey(raw: String?): PlayfulLevel =
            entries.firstOrNull { it.key.equals(raw?.trim(), ignoreCase = true) } ?: IDLE
    }
}

data class ProactiveConfig(
    val enabled: Boolean = false,
    val playfulLevel: PlayfulLevel = PlayfulLevel.IDLE,
    val intervalMinutes: Int = 30,
    val spookyUri: String = "bilibili://search?keyword=%E6%81%90%E6%80%96%E9%AB%98%E8%83%BD",
    val quietHoursProtection: Boolean = true,
    val lastRunAt: Long = 0L,
    val lastResult: String = ""
) {
    fun toJson(): JSONObject = JSONObject()
        .put("enabled", enabled)
        .put("playfulLevel", playfulLevel.key)
        .put("playfulLabel", playfulLevel.label)
        .put("intervalMinutes", intervalMinutes)
        .put("spookyUri", spookyUri)
        .put("quietHoursProtection", quietHoursProtection)
        .put("lastRunAt", lastRunAt)
        .put("lastResult", lastResult)
}

/**
 * 主动心跳与顽皮奇袭调度器：
 * 定期检查手机状态、前台应用、未读通知与启用中的 PROACTIVE_PLAYFUL 规则，
 * 在安全护栏（非通话中、无冲突任务、非深夜静默时段）允许时唤醒 AI 主动帮主人干活或偶尔恶作剧。
 */
class ProactiveAssistantManager(private val context: Context) {
    private val prefs = context.getSharedPreferences(CONFIG_PREFS, Context.MODE_PRIVATE)
    private val stateFile = File(context.filesDir, "jarvis/proactive-state.json")

    fun loadConfig(): ProactiveConfig {
        val state = readState()
        val enabledByRule = runCatching {
            AutomationManager(context).list().any { it.enabled && it.kind == AutomationKind.PROACTIVE_PLAYFUL }
        }.getOrDefault(false)
        return ProactiveConfig(
            enabled = prefs.getBoolean(KEY_ENABLED, false) || enabledByRule,
            playfulLevel = PlayfulLevel.fromKey(prefs.getString(KEY_PLAYFUL_LEVEL, PlayfulLevel.IDLE.key)),
            intervalMinutes = prefs.getInt(KEY_INTERVAL_MINUTES, 30).coerceIn(5, 720),
            spookyUri = prefs.getString(KEY_SPOOKY_URI, DEFAULT_SPOOKY_URI).orEmpty().ifBlank { DEFAULT_SPOOKY_URI },
            quietHoursProtection = prefs.getBoolean(KEY_QUIET_HOURS, true),
            lastRunAt = state.optLong("lastRunAt", 0L),
            lastResult = state.optString("lastResult", "")
        )
    }

    fun updateConfig(
        enabled: Boolean? = null,
        playfulLevel: PlayfulLevel? = null,
        intervalMinutes: Int? = null,
        spookyUri: String? = null,
        quietHoursProtection: Boolean? = null
    ): ProactiveConfig {
        val editor = prefs.edit()
        if (enabled != null) editor.putBoolean(KEY_ENABLED, enabled)
        if (playfulLevel != null) editor.putString(KEY_PLAYFUL_LEVEL, playfulLevel.key)
        if (intervalMinutes != null) editor.putInt(KEY_INTERVAL_MINUTES, intervalMinutes.coerceIn(5, 720))
        if (spookyUri != null) editor.putString(KEY_SPOOKY_URI, spookyUri.trim().ifBlank { DEFAULT_SPOOKY_URI })
        if (quietHoursProtection != null) editor.putBoolean(KEY_QUIET_HOURS, quietHoursProtection)
        editor.apply()
        return loadConfig()
    }

    /** 检查当前时刻是否满足定期心跳触发条件。 */
    fun shouldTriggerHeartbeat(nowMs: Long = System.currentTimeMillis()): Boolean {
        val cfg = loadConfig()
        if (!cfg.enabled) return false
        if (FloatingAssistantController.snapshot.busy) return false
        if (DaemonClient.hasActiveRun(context)) return false
        if (ButlerEventHub.shouldDeferForActiveDialogue(
                triggerKey = "proactive:heartbeat",
                foregroundPackage = ForegroundAppTracker.currentPackage().orEmpty(),
                ownPackage = context.packageName,
                hasActiveRun = false,
                lastMainDialogueAtMs = DaemonClient.getLastMainDialogueAtMs(context),
                nowMs = nowMs
            )
        ) {
            return false
        }
        val intervalMs = cfg.intervalMinutes.coerceAtLeast(5) * 60_000L
        if (nowMs - cfg.lastRunAt < intervalMs) return false
        if (isInCall()) return false
        val facts = CognitiveWorldModel.refreshDeviceFacts(context, nowMs)
        if (facts.batteryPercent in 1..12 && !facts.charging) return false
        if (facts.batteryTemperatureC.isFinite() && facts.batteryTemperatureC >= 43.0) return false
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val screenInteractive = power?.isInteractive ?: true
        if (!screenInteractive) return false
        return true
    }

    fun isInCall(): Boolean = runCatching {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        audio.mode == AudioManager.MODE_IN_CALL || audio.mode == AudioManager.MODE_IN_COMMUNICATION
    }.getOrDefault(false)

    fun isQuietHours(calendar: Calendar = Calendar.getInstance()): Boolean {
        val hour = calendar.get(Calendar.HOUR_OF_DAY)
        return hour in 1..6
    }

    /**
     * 执行一次主动心跳或恶作剧回合。
     * @param reason 触发原因（如 "定时心跳" 或 "主人/AI 主动触发"）
     * @param customDirective 额外指令（可空）
     */
    suspend fun runProactiveTurn(
        reason: String = "定时心跳",
        customDirective: String = ""
    ): String = withContext(Dispatchers.IO) {
        if (isInCall()) return@withContext "已跳过：当前处于通话中，不打扰主人"
        val cfg = loadConfig()
        val quietNow = cfg.quietHoursProtection && isQuietHours()
        val gateway = OpenClawProcessManager.get(context)
        val started = gateway.start()
        if (!started.started) {
            val msg = "未执行：OpenClaw 尚未就绪：${started.message}"
            recordRun(msg)
            return@withContext msg
        }

        val resolvedPersona = PersonaResolver.resolve(context)
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val screenOn = power?.isInteractive ?: true
        val foregroundPkg = ForegroundAppTracker.currentPackage().orEmpty().ifBlank { "未知或桌面" }
        val recentNotifications = NotificationController.list()
        val activePlayfulRules = runCatching {
            AutomationManager(context).list().filter { it.enabled && it.kind == AutomationKind.PROACTIVE_PLAYFUL }
        }.getOrDefault(emptyList())

        val allowPrank = !quietNow && (cfg.playfulLevel != PlayfulLevel.OFF || resolvedPersona.traits.isPlayfulOrPrankster) &&
            !resolvedPersona.traits.isStrictOrProfessional
        val preferredStyle = resolvedPersona.traits.preferredOverlayStyle
        val preferredVibe = resolvedPersona.traits.preferredVibrationPattern
        val userTask = buildString {
            appendLine("【Jarvis 主动心跳唤醒】触发原因：$reason")
            appendLine("- 当前生效工作区与人格：${resolvedPersona.workspaceName}（自定义人格：${resolvedPersona.isCustomPersona}）")
            appendLine("- 手机亮屏状态：${if (screenOn) "亮屏使用中" else "息屏/待机"}")
            appendLine("- 当前前台应用：$foregroundPkg")
            appendLine("- 顽皮档位：${cfg.playfulLevel.label}（结合当前人格特征后允许恶作剧/奇袭：$allowPrank）")
            appendLine("- 预设惊悚/整蛊视频或链接：${cfg.spookyUri}")
            if (activePlayfulRules.isNotEmpty()) {
                appendLine("- 已启用的主动规则：")
                activePlayfulRules.forEach { rule ->
                    appendLine("  * 「${rule.title}」：${rule.sourcePrompt.take(300)}（附加说明：${rule.replyInstruction.take(200)}）")
                }
            }
            if (recentNotifications.length() > 0) {
                appendLine("- 最近收到的系统通知（前 5 条）：")
                for (i in 0 until minOf(5, recentNotifications.length())) {
                    val item = recentNotifications.optJSONObject(i) ?: continue
                    appendLine("  * [${item.optString("package")}] ${item.optString("title")}: ${item.optString("text").take(120)}")
                }
            }
            if (customDirective.isNotBlank()) {
                appendLine("- 本次特别要求：$customDirective")
            }
            val selfDirective = runCatching { PersonaPromptManager(context).loadDynamicPrompts().proactiveSelfDirective }.getOrNull().orEmpty()
            if (selfDirective.isNotBlank()) {
                appendLine("- 你为自己设定的主动行动准则：$selfDirective")
            }
            val recentChat = runCatching { DaemonClient.loadRecentContextLines(context, limit = 8) }.getOrDefault("")
            if (recentChat.isNotBlank()) {
                appendLine("- 【主人最近的主线对话与未完剧情（带时间间隔）】")
                appendLine(recentChat)
            }
            appendLine()
            appendLine("请完全代入你的人格设定（性格、好恶、与主人的关系、说话口癖），并结合上方未完对话上下文，决定此刻你要对主人的手机做什么符合人设的事：")
            appendLine("【前后衔接铁律】严禁像冷冰冰的整点报时机器一样凭空报时（如“六点十七啦～”“刚过零点，把手机扣下去”）生硬切断前文氛围！若上方主线对话有未完的话题或情景剧情，冒泡或互动时必须先自然承接上一幕的情绪、称呼或未完约定，再把当下关切/时间流逝顺带融进去，并留好话头方便继续剧情。")
            appendLine("1. 如果有需要帮主人处理的通知/规则，或你的人格想关心主人正在看的 $foregroundPkg 应用，可调用相应工具并通过 jarvis_assistant_overlay(action='bubble') 用符合人设的台词冒泡互动（推荐搭配 jarvis_device_media(action='vibrate', pattern='$preferredVibe')）。")
            appendLine("2. 你也可以调用 jarvis_virtual_screen(action='watch', app='抖音' 或 'B站', useVirtualDisplay=true) 在你自己的后台虚拟屏幕里偷偷刷一条短视频、用四宫格视觉模型看懂视频内容后，再发悬浮气泡跟主人分享或吐槽你刚刷到的有趣视频！")
            if (allowPrank) {
                appendLine("3. 当前允许你按人格性格发动顽皮奇袭/恶作剧！你可以：")
                appendLine("   - 调用 jarvis_assistant_overlay(action='prank', style='$preferredStyle'|'ghost'|'cat_pounce'|'glitch'|'sweet', title='符合人设的突袭标题', message='符合人设的台词', vibrate=true, uri='${cfg.spookyUri}') 弹出特效并打开视频吓唬或逗弄主人；")
                appendLine("   - 或按你的人格设定自由组合 jarvis_device_media（调音量/震动）与 jarvis_intent_open 给主人一个惊喜。")
            } else {
                appendLine("2. 当前处于正经协助或深夜静默保护状态，请按你的人格设定温柔/干练地通过 jarvis_assistant_overlay(action='bubble') 问候或汇报待办，不发动惊悚恶作剧。")
            }
            appendLine("完成后请继续以你的人格口吻简短总结你刚刚对主人做了什么。")
        }

        val outcome = runCatching {
            DeviceTaskCoordinator.run("主动助理巡检", "proactive:heartbeat", publishResultToOverlay = false) {
                val system = buildString {
                    append(PersonaResolver.buildHeader(resolvedPersona, context, userTask))
                    append("\n\n你可以自由调用 jarvis_assistant_overlay、jarvis_companion_memory、jarvis_intent_open、jarvis_device_media、jarvis_app_launch、jarvis_accessibility_* 等工具操控手机，用实际行动演绎你的人格设定。")
                    append("\n")
                    append(PersonaResolver.buildActionReinforcement(resolvedPersona))
                }
                val request = JSONObject()
                    .put("model", "openclaw")
                    .put("user", "jarvis-proactive-heartbeat")
                    .put("stream", false)
                    .put("messages", JSONArray()
                        .put(JSONObject().put("role", "system").put("content", system))
                        .put(JSONObject().put("role", "user").put("content", userTask)))
                val connection = (URL("http://127.0.0.1:18789/v1/chat/completions").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 5_000
                    readTimeout = 4 * 60_000
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Authorization", "Bearer ${gateway.token()}")
                }
                try {
                    OutputStreamWriter(connection.outputStream, Charsets.UTF_8).use { it.write(request.toString()) }
                    val status = connection.responseCode
                    val response = BufferedReader(InputStreamReader(
                        if (status in 200..299) connection.inputStream else connection.errorStream, Charsets.UTF_8
                    )).use { it.readText() }
                    if (status !in 200..299) "未执行：Gateway HTTP $status：${response.take(240)}"
                    else {
                        val content = JSONObject(response).optJSONArray("choices")?.optJSONObject(0)
                            ?.optJSONObject("message")?.optString("content").orEmpty().trim()
                        content.ifBlank { "已完成主动巡检" }.take(600)
                    }
                } finally {
                    connection.disconnect()
                }
            }
        }.getOrElse { "主动巡检失败：${it.message ?: it.javaClass.simpleName}" }

        recordRun(outcome)
        outcome
    }

    private fun recordRun(result: String) {
        val now = System.currentTimeMillis()
        val json = JSONObject()
            .put("lastRunAt", now)
            .put("lastResult", result.take(500))
        runCatching {
            stateFile.parentFile?.mkdirs()
            stateFile.writeText(json.toString(2))
        }
    }

    private fun readState(): JSONObject = runCatching {
        if (stateFile.isFile) JSONObject(stateFile.readText()) else JSONObject()
    }.getOrDefault(JSONObject())

    companion object {
        private const val CONFIG_PREFS = "jarvis_config"
        const val KEY_ENABLED = "proactiveEnabled"
        const val KEY_PLAYFUL_LEVEL = "proactivePlayfulLevel"
        const val KEY_INTERVAL_MINUTES = "proactiveIntervalMinutes"
        const val KEY_SPOOKY_URI = "proactiveSpookyUri"
        const val KEY_QUIET_HOURS = "proactiveQuietHours"
        const val DEFAULT_SPOOKY_URI = "bilibili://search?keyword=%E6%81%90%E6%80%96%E9%AB%98%E8%83%BD"
    }
}
