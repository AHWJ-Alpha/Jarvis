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
    val customStyle: String = "用自然、简短、像真人好友一样的口吻回复（1~2句即可），绝不暴露AI身份、不机械复读、不刷屏。",
    val debounceMs: Long = 3_000L,
    val lowTokenDirectModel: Boolean = true,
    val guardModelName: String = "",
    val watchedPackages: List<String> = emptyList()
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
        .put("debounceMs", debounceMs)
        .put("lowTokenDirectModel", lowTokenDirectModel)
        .put("guardModelName", guardModelName)
        .put("watchedPackages", JSONArray(watchedPackages))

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
            val pkgArr = obj.optJSONArray("watchedPackages")
            val pkgs = if (pkgArr != null) {
                (0 until pkgArr.length()).mapNotNull { pkgArr.optString(it)?.trim()?.takeIf { s -> s.isNotEmpty() } }
            } else emptyList()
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
                    .ifBlank { "用自然、简短、像真人好友一样的口吻回复（1~2句即可），绝不暴露AI身份、不机械复读、不刷屏。" },
                debounceMs = obj.optLong("debounceMs", 3_000L).coerceIn(0L, 15_000L),
                lowTokenDirectModel = obj.optBoolean("lowTokenDirectModel", true),
                guardModelName = obj.optString("guardModelName").trim(),
                watchedPackages = pkgs
            )
        }
    }
}

/**
 * 24h 通用群聊/私聊常驻实时守护中枢（ChatGuard24hManager）：
 * - 覆盖全部主流社交/消息 App（微信、QQ回退、TIM、Telegram、钉钉、飞书、小红书、B站、抖音、微博、Discord + 自定义包名）；
 * - 0-Token 通知栏瞬时唤醒 + 3 秒连发防抖合并（多条消息只调 1 次模型，显著省 Token）；
 * - 低开销模型直连（跳过网关工具 Schema 膨胀）+ 三层 O(1) 聊天记忆协同；
 * - NapCat 在线时 QQ 消息自动互斥避让零重复；NapCat 离线时秒级无缝兜底；
 * - 双通道无感回复：优先通知栏 RemoteInput 0.5s 静默直回，失败则回退后台虚拟屏跨屏无障碍发送，绝不抢主屏。
 */
object ChatGuard24hManager {
    private val CHAT_PACKAGES = setOf(
        "com.tencent.mobileqq",
        "com.tencent.mm",
        "com.tencent.tim",
        "org.telegram.messenger",
        "com.alibaba.android.rimet",
        "com.ss.android.lark",
        "com.xingin.xhs",
        "tv.danmaku.bili",
        "com.ss.android.ugc.aweme",
        "com.sina.weibo",
        "com.discord"
    )
    private val IGNORE_TEXT_PATTERNS = listOf(
        "正在后台运行",
        "语音通话中",
        "视频通话中",
        "撤回了一条消息",
        "发来一条新消息",
        "QQ安全中心"
    )
    private const val MAX_BATCH_MESSAGES = 6
    private const val MAX_BATCH_WAIT_MS = 7_000L

    private data class PendingNotificationBatch(
        val appContext: Context,
        val packageName: String,
        val title: String,
        val channelKey: String,
        val isTempMatch: Boolean,
        val startedAtMs: Long,
        val messages: MutableList<String> = mutableListOf(),
        var latestNotificationKey: String = "",
        var job: kotlinx.coroutines.Job? = null
    )

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lastReplyAtByChat = mutableMapOf<String, Long>()
    private val recentFingerprints = ArrayDeque<String>()
    private val recentTurnsByChat = mutableMapOf<String, ArrayDeque<String>>()
    private val recentEvents = ArrayDeque<String>()
    private val pendingBatches = mutableMapOf<String, PendingNotificationBatch>()
    @Volatile private var keepAliveConfigured = false
    @Volatile private var tempTakeoverPkg = ""
    @Volatile private var tempTakeoverTarget = ""
    @Volatile private var tempTakeoverGoal = ""
    @Volatile private var tempTakeoverUntilMs = 0L

    internal fun temporaryTakeoverGoal(): String = tempTakeoverGoal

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

    /** 合并短时间连发的多条消息（去重连续重复句，上限 maxCount 条，节省模型调用次数）。 */
    internal fun mergeBurstMessages(messages: List<String>, maxCount: Int = MAX_BATCH_MESSAGES): String {
        val cleaned = mutableListOf<String>()
        for (raw in messages) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (cleaned.lastOrNull() != line) {
                cleaned += line
            }
            if (cleaned.size >= maxCount.coerceAtLeast(1)) break
        }
        return cleaned.joinToString("\n")
    }

    /** 纯函数判定：某条通知是否应该触发 24h 守护回复（便于单测与逻辑审计）。 */
    internal fun shouldHandleNotification(
        cfg: ChatGuard24hConfig,
        packageName: String,
        title: String,
        text: String,
        nowMs: Long,
        lastChatReplyMs: Long,
        seenFingerprints: Collection<String>,
        napCatActiveForQq: Boolean = false
    ): Boolean {
        if (!cfg.enabled) return false
        if (napCatActiveForQq && packageName.equals("com.tencent.mobileqq", ignoreCase = true)) return false
        val packageAllowed = packageName in CHAT_PACKAGES ||
            cfg.watchedPackages.any { it.isNotBlank() && it.equals(packageName, ignoreCase = true) }
        if (!packageAllowed) return false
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

    /** 0-Token 通知栏瞬时钩子（由 JarvisNotificationListenerService 调用，支持 3s 连发防抖合并与 NapCat 互斥）。 */
    fun onNotificationArrived(
        context: Context,
        packageName: String,
        title: String,
        text: String,
        notificationKey: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (packageName.equals("com.tencent.mobileqq", ignoreCase = true) && NapCatOneBotBridge.isActiveForQq(context)) {
            return
        }
        val cfg = loadConfig(context)
        val tempMatch = matchesTemporaryTakeover(packageName, title, nowMs)
        val cleanTitle = title.trim()
        val cleanText = text.trim()
        if (cleanTitle.isEmpty() || cleanText.isEmpty()) return
        val chatKey = "$packageName|$cleanTitle"
        val channelKey = ChatContextMemoryStore.channelKey(packageName, cleanTitle)
        val fp = "$packageName|$cleanTitle|$cleanText"
        val appCtx = context.applicationContext

        synchronized(lock) {
            val lastMs = lastReplyAtByChat[chatKey] ?: 0L
            val hasPendingBatch = pendingBatches.containsKey(chatKey)
            val effectiveLastMs = if (hasPendingBatch) 0L else lastMs
            if (tempMatch) {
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
                if (effectiveLastMs > 0L && nowMs - effectiveLastMs < tempCooldownMs) return
            } else if (!shouldHandleNotification(cfg, packageName, cleanTitle, cleanText, nowMs, effectiveLastMs, recentFingerprints, napCatActiveForQq = false)) {
                return
            }

            if (recentFingerprints.size >= 80) recentFingerprints.removeFirst()
            recentFingerprints.addLast(fp)
            val hist = recentTurnsByChat.getOrPut(chatKey) { ArrayDeque() }
            if (hist.size >= 12) hist.removeFirst()
            hist.addLast("对方：$cleanText")

            val existing = pendingBatches[chatKey]
            val batch = if (existing == null) {
                PendingNotificationBatch(
                    appContext = appCtx,
                    packageName = packageName,
                    title = cleanTitle,
                    channelKey = channelKey,
                    isTempMatch = tempMatch,
                    startedAtMs = nowMs
                ).also { pendingBatches[chatKey] = it }
            } else {
                existing.job?.cancel()
                existing
            }
            if (batch.messages.size < MAX_BATCH_MESSAGES) {
                batch.messages += cleanText
            }
            if (notificationKey.isNotBlank()) {
                batch.latestNotificationKey = notificationKey
            }
            val waitRemaining = (MAX_BATCH_WAIT_MS - (nowMs - batch.startedAtMs)).coerceAtLeast(0L)
            val delayMs = if (batch.messages.size >= MAX_BATCH_MESSAGES || waitRemaining == 0L || cfg.debounceMs <= 0L) {
                0L
            } else {
                minOf(cfg.debounceMs, waitRemaining)
            }
            batch.job = scope.launch {
                if (delayMs > 0L) delay(delayMs)
                flushPendingNotificationBatch(chatKey)
            }
        }
    }

    private suspend fun flushPendingNotificationBatch(chatKey: String) {
        val batch = synchronized(lock) { pendingBatches.remove(chatKey) } ?: return
        val appCtx = batch.appContext
        if (batch.packageName.equals("com.tencent.mobileqq", ignoreCase = true) && NapCatOneBotBridge.isActiveForQq(appCtx)) {
            return
        }
        val cfg = loadConfig(appCtx)
        val mergedIncoming = mergeBurstMessages(batch.messages, MAX_BATCH_MESSAGES)
        if (mergedIncoming.isBlank()) return

        synchronized(lock) {
            lastReplyAtByChat[chatKey] = System.currentTimeMillis()
        }

        val replyWakeLock = runCatching {
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "jarvis:chat_guard_reply")?.apply {
                setReferenceCounted(false)
                acquire(25_000L)
            }
        }.getOrNull()

        try {
            appendLog("收到「${batch.title}」(${batch.messages.size}条合并)：${mergedIncoming.take(36)}")
            val memStore = ChatContextMemoryStore.at(appCtx)
            memStore.ingestOcrLines(appCtx, batch.channelKey, batch.messages)
            val historySnapshot = synchronized(lock) {
                recentTurnsByChat[chatKey]?.toList().orEmpty()
            }
            val effectiveCfg = if (batch.isTempMatch && tempTakeoverGoal.isNotBlank()) {
                cfg.copy(customStyle = "${cfg.customStyle}；当前临时接管目标：${tempTakeoverGoal}")
            } else cfg
            val reply = generateCompactReply(
                context = appCtx,
                cfg = effectiveCfg,
                channelKey = batch.channelKey,
                chatTitle = batch.title,
                incomingMergedText = mergedIncoming,
                externalHistoryLines = historySnapshot
            )
            if (reply.isBlank() || reply.equals("SKIP", ignoreCase = true)) {
                appendLog("判定无需接话，静默跳过「${batch.title}」")
                return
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
                    .put("key", batch.latestNotificationKey)
                    .put("package", batch.packageName)
                    .put("title", batch.title)
                    .put("text", reply)
                    .put("useVirtualFallback", cfg.useVirtualFallback)
                    .put("allowForegroundOpen", false)
            )
            if (sendRes.ok) {
                memStore.recordSelfReply(batch.channelKey, reply)
                synchronized(lock) {
                    val hist = recentTurnsByChat.getOrPut(chatKey) { ArrayDeque() }
                    if (hist.size >= 12) hist.removeFirst()
                    hist.addLast("我：$reply")
                }
                appendLog("已无感回复「${batch.title}」：${reply.take(48)}")
            } else {
                appendLog("回复「${batch.title}」未送达：${sendRes.message.take(60)}")
            }
        } catch (e: Exception) {
            appendLog("守护异常：${e.message ?: e.javaClass.simpleName}")
        } finally {
            runCatching {
                if (replyWakeLock != null && replyWakeLock.isHeld) replyWakeLock.release()
            }
        }
    }

    /** 24h Root 级保活：把 Jarvis 与已安装的聊天 App 加入 Doze 电池白名单 + 后台运行许可 + Active 待机分组。 */
    fun apply24hKeepAlive(context: Context): CapabilityResult {
        val pm = context.packageManager
        val candidates = (listOf(context.packageName) + CHAT_PACKAGES.toList()).distinct()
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
                val napCatActive = NapCatOneBotBridge.isActiveForQq(app)
                CapabilityResult(
                    true,
                    "24h 通用守护：${if (cfg.enabled) "运行中" else "已关闭"} · 守护目标 ${cfg.watchedChats.size} 个 · 防抖 ${cfg.debounceMs}ms · 省Token直连=${cfg.lowTokenDirectModel} · NapCatQQ接管=${napCatActive}",
                    cfg.toJson()
                        .put("keepAliveConfigured", keepAliveConfigured)
                        .put("napCatActiveForQq", napCatActive)
                        .put("recentEvents", JSONArray(recentLogs()))
                )
            }
            "enable" -> {
                val old = loadConfig(app)
                val next = saveConfig(app, old.copy(enabled = true))
                CapabilityResult(true, "已开启 24h 通用消息守护（支持3s防抖省Token直连）", next.toJson())
            }
            "disable" -> {
                val old = loadConfig(app)
                val next = saveConfig(app, old.copy(enabled = false))
                CapabilityResult(true, "已关闭 24h 通用消息守护", next.toJson())
            }
            "configure" -> {
                val old = loadConfig(app)
                val chatsArr = arguments.optJSONArray("watchedChats")
                val chats = if (chatsArr != null) {
                    (0 until chatsArr.length()).mapNotNull { chatsArr.optString(it)?.trim()?.takeIf { s -> s.isNotEmpty() } }
                } else old.watchedChats
                val pkgArr = arguments.optJSONArray("watchedPackages")
                val pkgs = if (pkgArr != null) {
                    (0 until pkgArr.length()).mapNotNull { pkgArr.optString(it)?.trim()?.takeIf { s -> s.isNotEmpty() } }
                } else old.watchedPackages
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
                    customStyle = arguments.optString("customStyle", old.customStyle).trim().ifBlank { old.customStyle },
                    debounceMs = arguments.optLong("debounceMs", old.debounceMs).coerceIn(0L, 15_000L),
                    lowTokenDirectModel = arguments.optBoolean("lowTokenDirectModel", old.lowTokenDirectModel),
                    guardModelName = if (arguments.has("guardModelName")) arguments.optString("guardModelName", "").trim() else old.guardModelName,
                    watchedPackages = pkgs.distinct()
                )
                saveConfig(app, next)
                CapabilityResult(true, "已更新 24h 通用守护配置", next.toJson())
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

    /** 指定角色扮演人设时只拦截 AI 身份穿帮词，允许猫娘/傲娇/管家等设定台词正常发挥。 */
    internal fun resolveEffectiveLeakWords(roleplayPersona: String, defaultForbidden: List<String>): List<String> =
        if (roleplayPersona.isNotBlank()) listOf("作为AI", "人工智能", "语言模型") else defaultForbidden

    /**
     * 共享极简低 Token 双槽代聊生成引擎（NapCat QQ 专属通道 & 通用通知守护共用）：
     * - 支持全局主人伪装（default）或按群/私聊单独指定的角色扮演人设（roleplayPersona）；
     * - 当 lowTokenDirectModel=true 时优先直连配置模型（0 工具 Schema、0 工作区膨胀、0 Prompt 重复嵌套）；
     * - O(1) 聊天三层记忆注入 + 戏里戏外双槽 JSON + 1ms 穿帮词硬拦截重写。
     */
    internal fun generateCompactReply(
        context: Context,
        cfg: ChatGuard24hConfig,
        channelKey: String,
        chatTitle: String,
        incomingMergedText: String,
        externalHistoryLines: List<String> = emptyList(),
        roleplayPersona: String = "",
        roleplayGoal: String = ""
    ): String {
        val persona = PersonaResolver.resolve(context)
        val matchedWorldBook = PersonaResolver.resolveWorldBookEntries(persona.worldBook, "$chatTitle $incomingMergedText")
        val masterName = cfg.selfAliases.firstOrNull().orEmpty().ifBlank { "要似酱" }
        val samplesBlock = cfg.masterSamples.take(4).joinToString(" / ") { "「$it」" }
        val activeRoleplay = roleplayPersona.trim()
        val activeGoal = roleplayGoal.trim()
        val effectiveLeakWords = resolveEffectiveLeakWords(activeRoleplay, cfg.forbiddenLeakWords)
        val leakList = effectiveLeakWords.joinToString("、")
        val isRoleplayMode = activeRoleplay.isNotBlank()

        val sys = if (isRoleplayMode) {
            buildString {
                appendLine("你正在 QQ 会话「$chatTitle」中回复对方消息。")
                appendLine("【指定扮演人设（必须100%贴合口吻与性格）】：$activeRoleplay")
                if (activeGoal.isNotBlank()) appendLine("【接管目标】：$activeGoal")
                if (matchedWorldBook.isNotBlank()) appendLine("【背景参考】：${matchedWorldBook.take(320)}")
                appendLine("规则：1) 用1~3句自然鲜活的口语回复，认真回答对方问题或推进对话；")
                appendLine("2) 严禁说「$leakList」暴露机器人/AI 模板；若明显是他人无关刷屏填 SKIP；")
                append("3) 严格只输出纯JSON：{\"innerThought\":\"简短想法\",\"sendText\":\"真正发出去的话或SKIP\"}")
            }
        } else {
            buildString {
                appendLine("你是「$masterName」手机里的隐身代聊助手，替主人回复「$chatTitle」。")
                appendLine("规则：1) sendText 必须像「$masterName」本人随手打字（${cfg.customStyle}）；")
                if (samplesBlock.isNotBlank()) appendLine("2) 参考口吻：$samplesBlock；")
                if (matchedWorldBook.isNotBlank()) appendLine("3) 背景：${matchedWorldBook.take(320)}；")
                appendLine("4) sendText 严禁出现穿帮词（$leakList）或AI客服腔；无需插话返回 SKIP；")
                append("5) 只输出纯JSON：{\"innerThought\":\"简短内心独白\",\"sendText\":\"5~30字真人回复或SKIP\"}")
            }
        }

        val memStore = ChatContextMemoryStore.at(context)
        val mem = memStore.load(channelKey)
        val userPrompt = if (mem.recentMessages.isNotEmpty() || mem.rollingSummary.isNotBlank()) {
            memStore.buildPromptContext(mem, incomingMergedText.lines())
        } else {
            buildString {
                if (externalHistoryLines.isNotEmpty()) {
                    appendLine("最近上下文：")
                    externalHistoryLines.takeLast(8).forEach { appendLine(it.take(140)) }
                }
                append("最新消息：\n$incomingMergedText")
            }
        }
        val replyMaxTokens = if (isRoleplayMode) 200 else 140

        fun callDirectModel(promptText: String): String {
            val prefs = context.getSharedPreferences("jarvis_config", Context.MODE_PRIVATE)
            val modelName = cfg.guardModelName.ifBlank { prefs.getString("modelName", "").orEmpty() }
            val choice = ModelFallback.main(
                modelName,
                prefs.getString("modelBaseUrl", "").orEmpty(),
                prefs.getString("modelApiKey", "").orEmpty()
            )
            if (choice !is ModelChoice.Ready) return ""
            val target = choice.target
            val endpoint = if (target.baseUrl.endsWith("/chat/completions")) target.baseUrl else "${target.baseUrl}/chat/completions"
            return callChatCompletions(endpoint, target.apiKey, target.model, sys, promptText, null, maxTokens = replyMaxTokens)
        }

        fun requestModel(promptText: String): String {
            if (cfg.lowTokenDirectModel) {
                val directReply = callDirectModel(promptText)
                if (directReply.isNotBlank()) return directReply
            }

            val gateway = OpenClawProcessManager.get(context)
            if (gateway.isRunning()) {
                val gwReply = callChatCompletions(
                    url = "http://127.0.0.1:18789/v1/chat/completions",
                    bearer = gateway.token(),
                    model = "openclaw",
                    systemPrompt = sys,
                    userPrompt = promptText,
                    sessionUser = "jarvis-guard24h-ext-${chatTitle.hashCode()}",
                    maxTokens = if (isRoleplayMode) 220 else 160
                )
                if (gwReply.isNotBlank()) return gwReply
            }

            if (!cfg.lowTokenDirectModel) {
                val directReply = callDirectModel(promptText)
                if (directReply.isNotBlank()) return directReply
            }

            val daemonGoal = if (isRoleplayMode) {
                "严格按人设「$activeRoleplay」自然回答，格式 {\"innerThought\":\"...\",\"sendText\":\"...\"} 或 action=ignore"
            } else {
                "伪装成「$masterName」简短自然代回，绝不含($leakList)，格式 {\"innerThought\":\"...\",\"sendText\":\"...\"} 或 action=ignore"
            }
            val daemonDecision = runCatching {
                DaemonClient.requestTakeoverDecision(
                    context = context,
                    appName = chatTitle,
                    packageName = "chatguard",
                    targetChat = chatTitle,
                    goal = daemonGoal,
                    isChatPage = true,
                    contextBlock = promptText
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
            return ""
        }

        val raw1 = requestModel(userPrompt)
        if (raw1.isBlank()) {
            appendLog("「$chatTitle」模型未返回有效内容（请检查主模型配置或网络）")
            return ""
        }
        val (thought1, send1) = parseDualSlotReply(raw1)
        if (thought1.isNotBlank()) {
            ButlerActivityTimeline.recordButlerAction(context, "代聊「$chatTitle」内心：$thought1")
        }
        if (send1.isBlank() || send1.equals("SKIP", ignoreCase = true)) return "SKIP"

        // 1ms 防穿帮硬护栏：命中穿帮词则强制重写一次；若仍穿帮直接拦截不发，0% 社死
        val leaked = containsLeakWord(send1, effectiveLeakWords) ?: return send1
        appendLog("拦截到穿帮词「$leaked」，自动重写对外台词…")
        val rewritePrompt = "你刚才生成的 sendText「$send1」误含穿帮词「$leaked」！请立刻重新输出 JSON，确保 sendText 绝不含（$leakList）。"
        val (_, send2) = parseDualSlotReply(requestModel(rewritePrompt))
        if (send2.isBlank() || send2.equals("SKIP", ignoreCase = true)) return "SKIP"
        val leaked2 = containsLeakWord(send2, effectiveLeakWords)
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
        sessionUser: String?,
        maxTokens: Int = 140
    ): String {
        return runCatching {
            val req = JSONObject()
                .put("model", model)
                .put("stream", false)
                .put("temperature", 0.7)
                .put("max_tokens", maxTokens)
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
