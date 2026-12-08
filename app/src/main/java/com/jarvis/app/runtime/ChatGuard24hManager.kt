package com.jarvis.app.runtime

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.random.Random

data class ChatGuard24hConfig(
    val enabled: Boolean = false,
    val watchedChats: List<String> = emptyList(),
    val replyOnlyWhenMentioned: Boolean = false,
    val minDelaySeconds: Int = 2,
    val maxDelaySeconds: Int = 6,
    val cooldownSeconds: Int = 15,
    val useVirtualFallback: Boolean = true,
    val selfAliases: List<String> = listOf("要似酱"),
    val masterSamples: List<String> = listOf("哈哈啥情况，刚看到", "确实有点离谱", "行啊晚点看看"),
    val forbiddenLeakWords: List<String> = listOf("主人", "哥哥", "人家", "喵", "作为AI", "管家"),
    val customStyle: String = "用自然、简短、像真人好友一样的口吻回复（1~2句即可），绝不暴露AI身份、不机械复读、不刷屏。"
) {
    fun toJson(): JSONObject = JSONObject()
        .put("enabled", enabled)
        .put("watchedChats", JSONArray(watchedChats))
        .put("replyOnlyWhenMentioned", replyOnlyWhenMentioned)
        .put("minDelaySeconds", minDelaySeconds)
        .put("maxDelaySeconds", maxDelaySeconds)
        .put("cooldownSeconds", cooldownSeconds)
        .put("useVirtualFallback", useVirtualFallback)
        .put("selfAliases", JSONArray(selfAliases))
        .put("masterSamples", JSONArray(masterSamples))
        .put("forbiddenLeakWords", JSONArray(forbiddenLeakWords))
        .put("customStyle", customStyle)

    companion object {
        fun fromJson(obj: JSONObject): ChatGuard24hConfig {
            val chatsArr = obj.optJSONArray("watchedChats") ?: JSONArray()
            val chats = (0 until chatsArr.length()).mapNotNull { chatsArr.optString(it)?.trim()?.takeIf { s -> s.isNotEmpty() } }
            val aliasArr = obj.optJSONArray("selfAliases")
            val aliases = if (aliasArr != null) {
                (0 until aliasArr.length()).mapNotNull { aliasArr.optString(it)?.trim()?.takeIf { s -> s.isNotEmpty() } }
            } else listOf("要似酱")
            val samplesArr = obj.optJSONArray("masterSamples")
            val samples = if (samplesArr != null) {
                (0 until samplesArr.length()).mapNotNull { samplesArr.optString(it)?.trim()?.takeIf { s -> s.isNotEmpty() } }
            } else ChatGuard24hConfig().masterSamples
            val leakArr = obj.optJSONArray("forbiddenLeakWords")
            val leaks = if (leakArr != null) {
                (0 until leakArr.length()).mapNotNull { leakArr.optString(it)?.trim()?.takeIf { s -> s.isNotEmpty() } }
            } else ChatGuard24hConfig().forbiddenLeakWords
            val minD = obj.optInt("minDelaySeconds", 2).coerceIn(0, 30)
            val maxD = obj.optInt("maxDelaySeconds", 6).coerceIn(minD, 60)
            return ChatGuard24hConfig(
                enabled = obj.optBoolean("enabled", false),
                watchedChats = chats,
                replyOnlyWhenMentioned = obj.optBoolean("replyOnlyWhenMentioned", false),
                minDelaySeconds = minD,
                maxDelaySeconds = maxD,
                cooldownSeconds = obj.optInt("cooldownSeconds", 15).coerceIn(3, 600),
                useVirtualFallback = obj.optBoolean("useVirtualFallback", true),
                selfAliases = aliases.ifEmpty { listOf("要似酱") },
                masterSamples = samples,
                forbiddenLeakWords = leaks,
                customStyle = obj.optString("customStyle").trim()
                    .ifBlank { "用自然、简短、像真人好友一样的口吻回复（1~2句即可），绝不暴露AI身份、不机械复读、不刷屏。" }
            )
        }
    }
}

/**
 * 24h 群聊/私聊常驻实时守护中枢（ChatGuard24hManager）：
 * - 0-Token 通知栏瞬时唤醒（支持息屏状态）；
 * - 拟人随机延迟（2~6s）+ 单群防风控冷却 + 严格过滤自己发出的消息与重复指纹；
 * - 双通道无感回复：优先通知栏 RemoteInput 0.5s 静默直回，失败则回退后台虚拟屏跨屏无障碍发送，绝不抢主屏；
 * - 支持 Root 一键配置 MIUI/澎湃 24h 省电白名单与进程保活。
 */
object ChatGuard24hManager {
    private val CHAT_PACKAGES = setOf(
        "com.tencent.mobileqq",
        "com.tencent.mm",
        "com.tencent.tim",
        "org.telegram.messenger"
    )
    private val IGNORE_TEXT_PATTERNS = listOf(
        "正在后台运行",
        "语音通话中",
        "视频通话中",
        "撤回了一条消息",
        "发来一条新消息",
        "QQ安全中心"
    )

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lastReplyAtByChat = mutableMapOf<String, Long>()
    private val recentFingerprints = ArrayDeque<String>()
    private val recentTurnsByChat = mutableMapOf<String, ArrayDeque<String>>()
    private val recentEvents = ArrayDeque<String>()
    @Volatile private var keepAliveConfigured = false
    @Volatile private var tempTakeoverPkg = ""
    @Volatile private var tempTakeoverTarget = ""
    @Volatile private var tempTakeoverGoal = ""
    @Volatile private var tempTakeoverUntilMs = 0L

    fun setTemporaryTakeoverTarget(packageName: String, target: String, goal: String, deadlineMs: Long) {
        tempTakeoverPkg = packageName.trim()
        tempTakeoverTarget = target.trim()
        tempTakeoverGoal = goal.trim()
        tempTakeoverUntilMs = deadlineMs
    }

    fun clearTemporaryTakeoverTarget() {
        tempTakeoverPkg = ""
        tempTakeoverTarget = ""
        tempTakeoverGoal = ""
        tempTakeoverUntilMs = 0L
    }

    internal fun matchesTemporaryTakeover(
        packageName: String,
        title: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val activePkg = tempTakeoverPkg
        if (activePkg.isBlank() || nowMs >= tempTakeoverUntilMs) return false
        if (!packageName.trim().equals(activePkg, ignoreCase = true)) return false
        val target = tempTakeoverTarget.trim()
        if (target.isEmpty()) return true
        val normTitle = VirtualDisplayController.normalizeChatTitle(title)
        val normTarget = VirtualDisplayController.normalizeChatTitle(target)
        return title.contains(target, ignoreCase = true) ||
            (normTarget.length >= 2 && (normTitle.contains(normTarget) || normTarget.contains(normTitle)))
    }

    private fun configFile(context: Context): File =
        File(context.applicationContext.filesDir, "jarvis/chat-guard-24h.json")

    fun loadConfig(context: Context): ChatGuard24hConfig = synchronized(lock) {
        val f = configFile(context)
        if (!f.isFile) return ChatGuard24hConfig()
        runCatching { ChatGuard24hConfig.fromJson(JSONObject(f.readText())) }.getOrElse { ChatGuard24hConfig() }
    }

    fun saveConfig(context: Context, config: ChatGuard24hConfig): ChatGuard24hConfig = synchronized(lock) {
        runCatching {
            val f = configFile(context)
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(config.toJson().toString(2))
            if (!tmp.renameTo(f)) {
                f.writeText(config.toJson().toString(2))
                tmp.delete()
            }
        }
        config
    }

    fun recentLogs(): List<String> = synchronized(recentEvents) { recentEvents.toList() }

    /** 纯函数判定：某条通知是否应该触发 24h 守护回复（便于单测与逻辑审计）。 */
    internal fun shouldHandleNotification(
        cfg: ChatGuard24hConfig,
        packageName: String,
        title: String,
        text: String,
        nowMs: Long,
        lastChatReplyMs: Long,
        seenFingerprints: Collection<String>
    ): Boolean {
        if (!cfg.enabled) return false
        if (packageName !in CHAT_PACKAGES) return false
        val cleanTitle = title.trim()
        val cleanText = text.trim()
        if (cleanTitle.isEmpty() || cleanText.isEmpty()) return false
        if (IGNORE_TEXT_PATTERNS.any { cleanTitle.contains(it) || cleanText.contains(it) }) return false

        // 严格过滤自己发出的消息，防止自己回复自己无限循环
        if (cfg.selfAliases.any { alias ->
                alias.isNotBlank() && (
                    cleanText.startsWith("$alias:") ||
                        cleanText.startsWith("$alias：") ||
                        cleanText.startsWith("我:") ||
                        cleanText.startsWith("我：")
                    )
            }
        ) return false

        // 指纹去重
        val fp = "$packageName|$cleanTitle|$cleanText"
        if (fp in seenFingerprints) return false

        // 单群/单人防风控冷却
        if (lastChatReplyMs > 0L && nowMs - lastChatReplyMs < cfg.cooldownSeconds * 1000L) return false

        // 目标群/联系人白名单匹配
        val mentionedOrPoked = cleanText.contains("@") ||
            cleanText.contains("戳了戳") ||
            cleanText.contains("拍了拍") ||
            cfg.selfAliases.any { it.isNotBlank() && cleanText.contains(it) }

        if (cfg.watchedChats.isNotEmpty()) {
            val matchedWatch = cfg.watchedChats.any { w -> w.isNotBlank() && cleanTitle.contains(w, ignoreCase = true) }
            if (!matchedWatch) return false
            if (cfg.replyOnlyWhenMentioned && !mentionedOrPoked) return false
            return true
        }
        // 未配置白名单时，仅响应被 @ / 戳一戳 / 提到自己名字的消息
        return mentionedOrPoked
    }

    /** 0-Token 通知栏瞬时钩子（由 JarvisNotificationListenerService 调用）。 */
    fun onNotificationArrived(
        context: Context,
        packageName: String,
        title: String,
        text: String,
        notificationKey: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val cfg = loadConfig(context)
        val tempMatch = matchesTemporaryTakeover(packageName, title, nowMs)
        val chatKey = "$packageName|${title.trim()}"
        val fp = "$packageName|${title.trim()}|${text.trim()}"
        synchronized(lock) {
            val lastMs = lastReplyAtByChat[chatKey] ?: 0L
            if (tempMatch) {
                val cleanTitle = title.trim()
                val cleanText = text.trim()
                if (cleanTitle.isEmpty() || cleanText.isEmpty()) return
                if (IGNORE_TEXT_PATTERNS.any { cleanTitle.contains(it) || cleanText.contains(it) }) return
                val isSelfEcho = cfg.selfAliases.any { alias ->
                    alias.isNotBlank() && (
                        cleanText.startsWith("$alias:") ||
                            cleanText.startsWith("$alias：") ||
                            cleanText.startsWith("我:") ||
                            cleanText.startsWith("我：")
                        )
                }
                if (isSelfEcho) return
                if (fp in recentFingerprints) return
                val tempCooldownMs = minOf(cfg.cooldownSeconds * 1000L, 6_000L)
                if (lastMs > 0L && nowMs - lastMs < tempCooldownMs) return
            } else if (!shouldHandleNotification(cfg, packageName, title, text, nowMs, lastMs, recentFingerprints)) {
                return
            }
            if (recentFingerprints.size >= 80) recentFingerprints.removeFirst()
            recentFingerprints.addLast(fp)
            lastReplyAtByChat[chatKey] = nowMs
            val hist = recentTurnsByChat.getOrPut(chatKey) { ArrayDeque() }
            if (hist.size >= 12) hist.removeFirst()
            hist.addLast("对方：$text")
        }

        val appCtx = context.applicationContext
        val replyWakeLock = runCatching {
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "jarvis:chat_guard_reply")?.apply {
                setReferenceCounted(false)
                acquire(25_000L)
            }
        }.getOrNull()
        scope.launch {
            try {
                appendLog("收到「$title」消息：${text.take(36)}")
                val historySnapshot = synchronized(lock) {
                    recentTurnsByChat[chatKey]?.toList().orEmpty()
                }
                val reply = generateReply(
                    appCtx,
                    if (tempMatch && tempTakeoverGoal.isNotBlank()) cfg.copy(customStyle = "${cfg.customStyle}；当前临时接管目标：${tempTakeoverGoal}") else cfg,
                    title,
                    text,
                    historySnapshot
                )
                if (reply.isBlank() || reply.equals("SKIP", ignoreCase = true)) {
                    appendLog("判定无需接话，静默跳过「$title」")
                    return@launch
                }

                // 拟人随机打字延迟（防秒回风控）
                val delaySec = if (cfg.maxDelaySeconds > cfg.minDelaySeconds) {
                    Random.nextInt(cfg.minDelaySeconds, cfg.maxDelaySeconds + 1)
                } else cfg.minDelaySeconds
                if (delaySec > 0) delay(delaySec * 1000L)

                // 双通道无感发送：优先通知栏 RemoteInput 息屏秒回 -> 失败再走后台虚拟屏，绝不抢主屏
                val executor = PhoneWorkflowExecutor(appCtx)
                val sendRes = executor.executePhoneAction(
                    JSONObject()
                        .put("action", "reply_notification")
                        .put("key", notificationKey)
                        .put("package", packageName)
                        .put("title", title)
                        .put("text", reply)
                        .put("useVirtualFallback", cfg.useVirtualFallback)
                        .put("allowForegroundOpen", false)
                )
                if (sendRes.ok) {
                    synchronized(lock) {
                        val hist = recentTurnsByChat.getOrPut(chatKey) { ArrayDeque() }
                        if (hist.size >= 12) hist.removeFirst()
                        hist.addLast("我：$reply")
                    }
                    appendLog("已无感回复「$title」：${reply.take(48)}")
                } else {
                    appendLog("回复「$title」未送达：${sendRes.message.take(60)}")
                }
            } catch (e: Exception) {
                appendLog("守护异常：${e.message ?: e.javaClass.simpleName}")
            } finally {
                runCatching {
                    if (replyWakeLock != null && replyWakeLock.isHeld) replyWakeLock.release()
                }
            }
        }
    }

    /** 24h Root 级保活：把 Jarvis 与已安装的聊天 App 加入 Doze 电池白名单 + 后台运行许可 + Active 待机分组。 */
    fun apply24hKeepAlive(context: Context): CapabilityResult {
        val pm = context.packageManager
        val candidates = listOf(context.packageName, "com.tencent.mobileqq", "com.tencent.mm", "com.tencent.tim")
        val pkgs = candidates.filter { p ->
            p == context.packageName || runCatching { pm.getPackageInfo(p, 0); true }.getOrDefault(false)
        }
        val cmds = buildList {
            pkgs.forEach { p ->
                add("dumpsys deviceidle whitelist +$p")
                add("cmd appops set $p RUN_IN_BACKGROUND allow")
                add("cmd appops set $p RUN_ANY_IN_BACKGROUND allow")
                add("cmd appops set $p WAKE_LOCK allow")
                add("am set-standby-bucket $p active")
            }
        }
        val joined = cmds.joinToString("; ")
        return runCatching {
            val proc = ProcessBuilder("su", "-c", joined).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().use { it.readText() }
            val finished = proc.waitFor(10, TimeUnit.SECONDS)
            if (!finished) proc.destroyForcibly()
            val ok = finished && proc.exitValue() == 0
            keepAliveConfigured = ok
            val label = pkgs.joinToString(" / ")
            appendLog(if (ok) "Root 24h 保活白名单已生效（$label）" else "Root 保活配置返回码 ${proc.exitValue()}")
            CapabilityResult(
                ok = ok,
                message = if (ok) "已通过 Root 配置 24h 电池白名单与后台常驻（$label）" else "Root 24h 保活执行异常：${out.take(120)}",
                data = JSONObject().put("keepAliveConfigured", keepAliveConfigured).put("packages", JSONArray(pkgs)).put("output", out.take(300))
            )
        }.getOrElse {
            CapabilityResult(false, "Root 24h 保活失败：${it.message ?: it.javaClass.simpleName}")
        }
    }

    fun executeCapability(context: Context, arguments: JSONObject): CapabilityResult {
        val app = context.applicationContext
        return when (val action = arguments.optString("action", "status").trim().lowercase()) {
            "status" -> {
                val cfg = loadConfig(app)
                CapabilityResult(
                    true,
                    "24h 群聊守护：${if (cfg.enabled) "运行中" else "已关闭"} · 守护目标 ${cfg.watchedChats.size} 个 · 冷却 ${cfg.cooldownSeconds}s",
                    cfg.toJson()
                        .put("keepAliveConfigured", keepAliveConfigured)
                        .put("recentEvents", JSONArray(recentLogs()))
                )
            }
            "configure" -> {
                val old = loadConfig(app)
                val chatsArr = arguments.optJSONArray("watchedChats")
                val chats = if (chatsArr != null) {
                    (0 until chatsArr.length()).mapNotNull { chatsArr.optString(it)?.trim()?.takeIf { s -> s.isNotEmpty() } }
                } else old.watchedChats
                val minD = arguments.optInt("minDelaySeconds", old.minDelaySeconds).coerceIn(0, 30)
                val maxD = arguments.optInt("maxDelaySeconds", old.maxDelaySeconds).coerceIn(minD, 60)
                val next = old.copy(
                    enabled = arguments.optBoolean("enabled", old.enabled),
                    watchedChats = chats.distinct(),
                    replyOnlyWhenMentioned = arguments.optBoolean("replyOnlyWhenMentioned", old.replyOnlyWhenMentioned),
                    minDelaySeconds = minD,
                    maxDelaySeconds = maxD,
                    cooldownSeconds = arguments.optInt("cooldownSeconds", old.cooldownSeconds).coerceIn(3, 600),
                    useVirtualFallback = arguments.optBoolean("useVirtualFallback", old.useVirtualFallback),
                    customStyle = arguments.optString("customStyle", old.customStyle).trim().ifBlank { old.customStyle }
                )
                saveConfig(app, next)
                CapabilityResult(true, "已更新 24h 群聊常驻守护配置", next.toJson())
            }
            "add_chat" -> {
                val chat = arguments.optString("chat", arguments.optString("target", "")).trim()
                if (chat.isEmpty()) return CapabilityResult(false, "add_chat 需要提供群名或联系人关键词（chat）")
                val old = loadConfig(app)
                val next = saveConfig(app, old.copy(enabled = true, watchedChats = (old.watchedChats + chat).distinct()))
                CapabilityResult(true, "已将「$chat」加入 24h 实时守护列表", next.toJson())
            }
            "remove_chat" -> {
                val chat = arguments.optString("chat", arguments.optString("target", "")).trim()
                val old = loadConfig(app)
                val nextList = old.watchedChats.filterNot { it.equals(chat, ignoreCase = true) }
                if (nextList.size == old.watchedChats.size) return CapabilityResult(false, "守护列表中未找到：$chat")
                val next = saveConfig(app, old.copy(watchedChats = nextList))
                CapabilityResult(true, "已从 24h 守护列表移除「$chat」", next.toJson())
            }
            "keepalive" -> apply24hKeepAlive(app)
            else -> CapabilityResult(false, "未知的 chat.guard action：$action")
        }
    }

    /** 从双槽 JSON 输出中安全提取 (innerThought, sendText)，兼容 markdown 代码块与纯文本兜底。 */
    internal fun parseDualSlotReply(raw: String): Pair<String, String> {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start >= 0 && end > start) {
            runCatching {
                val obj = JSONObject(cleaned.substring(start, end + 1))
                val thought = obj.optString("innerThought", "").trim()
                val send = obj.optString("sendText", "").trim()
                if (send.isNotEmpty() || thought.isNotEmpty()) return thought to send
            }
        }
        return "" to cleaned
    }

    /** 1ms 防穿帮硬护栏：检查对外发送台词是否误含私人称呼或 AI 穿帮词。 */
    internal fun containsLeakWord(text: String, forbidden: List<String>): String? {
        if (text.isBlank()) return null
        return forbidden.firstOrNull { w -> w.isNotBlank() && text.contains(w, ignoreCase = true) }
    }

    /**
     * 戏里戏外双槽代聊生成（内心独白 innerThought 与对外伪装台词 sendText 物理隔离 + 穿帮词硬拦截重写）：
     * - 绝不把对主人的私人撒娇人设直接混进对外发出的台词；
     * - 优先走本地 OpenClaw Gateway，重启期间自动直连配置模型兜底。
     */
    private fun generateReply(
        context: Context,
        cfg: ChatGuard24hConfig,
        chatTitle: String,
        incomingText: String,
        history: List<String>
    ): String {
        val persona = PersonaResolver.resolve(context)
        val matchedWorldBook = PersonaResolver.resolveWorldBookEntries(persona.worldBook, "$chatTitle $incomingText")
        val masterName = cfg.selfAliases.firstOrNull().orEmpty().ifBlank { "要似酱" }
        val samplesBlock = cfg.masterSamples.take(6).joinToString("\n") { "- 「$it」" }
        val leakList = cfg.forbiddenLeakWords.joinToString("、")

        val sys = buildString {
            appendLine("【戏里戏外双层代聊任务】")
            appendLine("1. 戏外（你的真实内心）：你是住在「$masterName」手机里的专属管家，正在替他代回外部聊天（$chatTitle），防止冷场。")
            appendLine("2. 戏里（你必须交出的伪装台词）：你现在必须完美伪装成「$masterName」本人随手打字和群友聊天，绝对不能暴露AI身份，也绝对不能带出你私下对主人的称呼或口癖！")
            appendLine("3. 「$masterName」平时的真实口癖风格：${cfg.customStyle}")
            if (samplesBlock.isNotBlank()) {
                appendLine("请模仿以下「$masterName」的真实发言样本：")
                appendLine(samplesBlock)
            }
            if (matchedWorldBook.isNotBlank()) {
                appendLine("相关背景参考：")
                appendLine(matchedWorldBook.take(600))
            }
            appendLine("4. 严禁在 sendText 中出现任何穿帮词（$leakList）。")
            appendLine("5. 必须严格输出合法 JSON（不要附加解释）：{\"innerThought\":\"你作为管家的简短内心独白（只给主人看）\",\"sendText\":\"真正发进群里的伪装台词（5~30字大白话；若无需插话填 SKIP）\"}")
        }
        val userPrompt = buildString {
            if (history.isNotEmpty()) {
                appendLine("最近群聊上下文：")
                history.takeLast(8).forEach { appendLine(it) }
                appendLine()
            }
            append("最新收到的消息：$incomingText\n请输出双槽 JSON：")
        }

        fun requestModel(promptText: String): String {
            val daemonDecision = runCatching {
                DaemonClient.requestTakeoverDecision(
                    context = context,
                    appName = chatTitle,
                    packageName = "notification",
                    targetChat = chatTitle,
                    goal = "收到外部通知消息：$incomingText。请严格输出 {\"innerThought\":\"...\",\"sendText\":\"...\"} 风格短回复或 SKIP",
                    isChatPage = true,
                    contextBlock = "$sys\n\n$promptText"
                )
            }.getOrNull()
            val daemonReplyText = daemonDecision?.optString("reply_text")?.trim().orEmpty()
            val daemonAct = daemonDecision?.optString("action")?.trim()?.lowercase().orEmpty()
            if (daemonAct == "ignore" && daemonDecision != null) {
                return JSONObject().put("innerThought", daemonDecision.optString("reason")).put("sendText", "SKIP").toString()
            }
            if (daemonReplyText.isNotEmpty()) {
                return JSONObject().put("innerThought", daemonDecision?.optString("reason").orEmpty()).put("sendText", daemonReplyText).toString()
            }

            val gateway = OpenClawProcessManager.get(context)
            if (gateway.isRunning()) {
                val gwReply = callChatCompletions(
                    url = "http://127.0.0.1:18789/v1/chat/completions",
                    bearer = gateway.token(),
                    model = "openclaw",
                    systemPrompt = sys,
                    userPrompt = promptText,
                    sessionUser = "jarvis-guard24h-ext-${chatTitle.hashCode()}"
                )
                if (gwReply.isNotBlank()) return gwReply
            }
            val prefs = context.getSharedPreferences("jarvis_config", Context.MODE_PRIVATE)
            val baseUrl = prefs.getString("modelBaseUrl", "")?.trim().orEmpty().trimEnd('/')
            val apiKey = prefs.getString("modelApiKey", "")?.trim().orEmpty()
            val modelName = prefs.getString("modelName", "")?.trim().orEmpty()
            if (baseUrl.isNotEmpty() && modelName.isNotEmpty()) {
                val endpoint = if (baseUrl.endsWith("/chat/completions")) baseUrl else "$baseUrl/chat/completions"
                return callChatCompletions(endpoint, apiKey, modelName, sys, promptText, null)
            }
            return ""
        }

        val raw1 = requestModel(userPrompt)
        if (raw1.isBlank()) return ""
        val (thought1, send1) = parseDualSlotReply(raw1)
        if (thought1.isNotBlank()) {
            ButlerActivityTimeline.recordButlerAction(context, "代聊「$chatTitle」内心：$thought1")
        }
        if (send1.isBlank() || send1.equals("SKIP", ignoreCase = true)) return "SKIP"

        // 1ms 防穿帮硬护栏：命中穿帮词则强制重写一次；若仍穿帮直接拦截不发，0% 社死
        val leaked = containsLeakWord(send1, cfg.forbiddenLeakWords) ?: return send1
        appendLog("拦截到穿帮词「$leaked」，自动重写对外台词…")
        val rewritePrompt = "你刚才生成的 sendText「$send1」误含穿帮词「$leaked」！请立刻重新输出 JSON，确保 sendText 100% 是普通群友大白话且绝不含（$leakList）。"
        val (_, send2) = parseDualSlotReply(requestModel(rewritePrompt))
        if (send2.isBlank() || send2.equals("SKIP", ignoreCase = true)) return "SKIP"
        val leaked2 = containsLeakWord(send2, cfg.forbiddenLeakWords)
        if (leaked2 != null) {
            appendLog("二次重写仍含穿帮词「$leaked2」，已物理拦截本次发送防社死")
            return ""
        }
        return send2
    }

    private fun callChatCompletions(
        url: String,
        bearer: String,
        model: String,
        systemPrompt: String,
        userPrompt: String,
        sessionUser: String?
    ): String {
        return runCatching {
            val req = JSONObject()
                .put("model", model)
                .put("stream", false)
                .put("temperature", 0.7)
                .put(
                    "messages",
                    JSONArray()
                        .put(JSONObject().put("role", "system").put("content", systemPrompt))
                        .put(JSONObject().put("role", "user").put("content", userPrompt))
                )
            if (!sessionUser.isNullOrBlank()) req.put("user", sessionUser)
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 6_000
                readTimeout = 30_000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                if (bearer.isNotBlank()) setRequestProperty("Authorization", "Bearer $bearer")
            }
            try {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(req.toString()) }
                if (conn.responseCode in 200..299) {
                    val raw = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    JSONObject(raw).optJSONArray("choices")?.optJSONObject(0)
                        ?.optJSONObject("message")?.optString("content").orEmpty().trim()
                } else ""
            } finally {
                conn.disconnect()
            }
        }.getOrDefault("")
    }

    private fun appendLog(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        synchronized(recentEvents) {
            if (recentEvents.size >= 25) recentEvents.removeFirst()
            recentEvents.addLast("[$ts] $msg")
        }
    }
}
