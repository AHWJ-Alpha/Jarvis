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

data class ChatGuardTargetRule(
    val target: String,
    val aliases: List<String> = emptyList(),
    val packageName: String = "",
    val persona: String = "",
    val roleplayMode: Boolean = false,
    val goal: String = "",
    val replyOnlyWhenMentioned: Boolean = false,
    val allowForegroundFallback: Boolean = true
) {
    fun toJson(): JSONObject = JSONObject()
        .put("target", target)
        .put("aliases", JSONArray(aliases))
        .put("packageName", packageName)
        .put("persona", persona)
        .put("roleplayMode", roleplayMode)
        .put("goal", goal)
        .put("replyOnlyWhenMentioned", replyOnlyWhenMentioned)
        .put("allowForegroundFallback", allowForegroundFallback)

    companion object {
        fun fromJson(obj: JSONObject): ChatGuardTargetRule? {
            val target = obj.optString("target", obj.optString("name", "")).trim()
            if (target.isEmpty()) return null
            val aliasArr = obj.optJSONArray("aliases")
            val aliases = buildList {
                if (aliasArr != null) {
                    for (i in 0 until aliasArr.length()) {
                        val s = aliasArr.optString(i).trim()
                        if (s.isNotEmpty() && !s.equals(target, ignoreCase = true)) add(s)
                    }
                }
            }.distinct()
            val persona = obj.optString("persona", obj.optString("style", "")).trim()
            return ChatGuardTargetRule(
                target = target,
                aliases = aliases,
                packageName = obj.optString("packageName", obj.optString("package", "")).trim(),
                persona = persona,
                roleplayMode = obj.optBoolean("roleplayMode", persona.isNotBlank()),
                goal = obj.optString("goal", "").trim(),
                replyOnlyWhenMentioned = obj.optBoolean("replyOnlyWhenMentioned", false),
                allowForegroundFallback = obj.optBoolean("allowForegroundFallback", true)
            )
        }
    }
}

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
    val watchedPackages: List<String> = emptyList(),
    val targetRules: List<ChatGuardTargetRule> = emptyList()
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
        .put("targetRules", JSONArray().apply { targetRules.forEach { put(it.toJson()) } })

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
            val rulesArr = obj.optJSONArray("targetRules")
            val rules = buildList {
                if (rulesArr != null) {
                    for (i in 0 until rulesArr.length()) {
                        rulesArr.optJSONObject(i)?.let(ChatGuardTargetRule::fromJson)?.let(::add)
                    }
                }
            }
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
                watchedPackages = pkgs,
                targetRules = rules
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
    private val lastForegroundIncomingByChat = mutableMapOf<String, String>()
    private val lastForegroundPollAtByPkg = mutableMapOf<String, Long>()
    private val inFlightChats = mutableSetOf<String>()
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

    /** 归一化通知标题，剥离 QQ/微信常见的未读计数后缀（如 "(2条新消息)"、"[3条]"）。 */
    internal fun normalizeNotificationTitle(raw: String): String =
        raw.trim()
            .replace(Regex("""[（(]\s*\d+\s*条(?:新消息|未读)?\s*[）)]\s*$"""), "")
            .replace(Regex("""\[\s*\d+\s*条(?:新消息|未读)?\s*]\s*$"""), "")
            .replace(Regex("""\s*\(\d+\)\s*$"""), "")
            .trim()

    /** 判断某包名是否为当前 24h 守护关注的聊天应用（用于低开销前置过滤）。 */
    fun isWatchedPackageCandidate(context: Context, packageName: String): Boolean {
        if (packageName.isBlank()) return false
        val cfg = loadConfig(context)
        if (!cfg.enabled || cfg.targetRules.isEmpty()) return false
        return cfg.targetRules.any { r ->
            r.packageName.isBlank() || r.packageName.equals(packageName, ignoreCase = true)
        }
    }

    private fun isChatMetaNoise(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return true
        if (t.matches(Regex("""^(?:昨天|今天|前天)?\s*\d{1,2}:\d{2}$"""))) return true
        if (t.matches(Regex("""^\d{1,2}/\d{1,2}\s+\d{1,2}:\d{2}$"""))) return true
        if (t.matches(Regex("""^\d{4}-\d{1,2}-\d{1,2}.*$"""))) return true
        if (t.matches(Regex("""^[\d.]+\s*[KMG]?B\s*/\s*已过期$""", RegexOption.IGNORE_CASE))) return true
        if (t in setOf("已读", "未读", "已过期", "发送", "语音", "表情", "更多功能", "相册", "拍照", "泡泡", "99+")) return true
        if (IGNORE_TEXT_PATTERNS.any { t.contains(it) }) return true
        return false
    }

    /**
     * 从前台聊天窗口无障碍节点快照中提取最新对方来信与可见上下文（解决 QQ 在当前会话内抑制系统通知的问题）。
     * 返回 Pair(最新一条对方消息文本, 可见聊天上下文行列表)；若底部最新气泡是我方发出，则返回 null。
     */
    internal fun extractForegroundChatIncoming(
        snapshot: JSONObject,
        matchedRule: ChatGuardTargetRule
    ): Pair<String, List<String>>? {
        val boundsObj = snapshot.optJSONObject("bounds") ?: return null
        val screenW = (boundsObj.optInt("right", 0) - boundsObj.optInt("left", 0)).coerceAtLeast(1)
        val screenH = (boundsObj.optInt("bottom", 0) - boundsObj.optInt("top", 0)).coerceAtLeast(1)
        val nodes = snapshot.optJSONArray("nodes") ?: return null

        var hasComposer = false
        var headerMatched = false
        val targetKeys = (listOf(matchedRule.target) + matchedRule.aliases)
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }

        val bubbles = mutableListOf<Triple<Int, Boolean, String>>() // (top, isSelf, text)
        val seenTextAtTop = mutableSetOf<String>()
        val qqTabLabels = setOf("消息", "频道", "联系人", "动态")
        var lastTabBarIdx = -1
        for (i in 0 until nodes.length()) {
            val n = nodes.optJSONObject(i) ?: continue
            val vid = n.optString("viewId", "")
            val t = n.optString("text", "").trim()
            val top = n.optJSONObject("bounds")?.optInt("top", 0) ?: 0
            if (top > screenH * 0.88 && (vid == "com.tencent.mobileqq:id/kbi" || t in qqTabLabels)) {
                lastTabBarIdx = i
            }
        }
        val startIdx = if (lastTabBarIdx >= 0) lastTabBarIdx + 1 else 0

        for (i in startIdx until nodes.length()) {
            val n = nodes.optJSONObject(i) ?: continue
            val vid = n.optString("viewId", "")
            if (vid == "com.tencent.mobileqq:id/zu2" || vid == "com.tencent.mobileqq:id/aua") continue
            val b = n.optJSONObject("bounds") ?: continue
            val left = b.optInt("left", 0)
            val top = b.optInt("top", 0)
            val right = b.optInt("right", 0)
            val bottom = b.optInt("bottom", 0)
            if (right <= left || bottom <= top) continue

            if (!hasComposer && PhoneWorkflowExecutor.isChatComposerNode(n, screenH)) {
                hasComposer = true
            }

            val rawText = n.optString("text", "").trim()
            val desc = n.optString("description", "").trim()
            val cls = n.optString("class", "")

            // 校验顶部 15% 标题栏是否确实是目标联系人/群聊
            if (!headerMatched && top < screenH * 0.15 && bottom < screenH * 0.18) {
                val cand = "$rawText $desc".lowercase()
                if (targetKeys.any { k -> cand.contains(k) }) {
                    headerMatched = true
                }
            }

            // 仅采集聊天视口中段（避开顶部标题栏与底部输入/工具栏）
            if (top < screenH * 0.14 || bottom > screenH * 0.88) continue
            if (n.optBoolean("editable", false)) continue
            if (cls.contains("Button", ignoreCase = true) || cls.contains("ImageView", ignoreCase = true)) continue
            if (rawText.isEmpty() || isChatMetaNoise(rawText)) continue

            // 按左右边距区分对方消息（靠左）与自己发出（靠右，兼容多行长气泡）
            val leftMargin = left
            val rightMargin = (screenW - right).coerceAtLeast(0)
            val isIncoming = left < screenW * 0.35 && right < screenW * 0.86
            val isOutgoing = left > screenW * 0.16 && right > screenW * 0.78
            if (!isIncoming && !isOutgoing) continue
            val isSelf = when {
                isOutgoing && !isIncoming -> true
                isIncoming && !isOutgoing -> false
                else -> rightMargin < leftMargin
            }

            val dedupKey = "${top / 20}|$rawText"
            if (!seenTextAtTop.add(dedupKey)) continue
            bubbles += Triple(top, isSelf, rawText)
        }

        if (!hasComposer || !headerMatched || bubbles.isEmpty()) return null
        val sorted = bubbles.sortedBy { it.first }
        val latest = sorted.last()
        if (latest.second) return null // 最新气泡是我方发出的回复，严禁自回循环
        val contextLines = sorted.takeLast(12).map { (_, isSelf, txt) ->
            if (isSelf) "我：$txt" else "对方：$txt"
        }
        return latest.third to contextLines
    }

    /** 前台聊天室实时观察钩子（由 JarvisAccessibilityService 异步调用，1.5s 节流）。 */
    fun onForegroundChatSnapshot(
        context: Context,
        packageName: String,
        snapshot: JSONObject,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (packageName.equals("com.tencent.mobileqq", ignoreCase = true) && NapCatOneBotBridge.isActiveForQq(context)) {
            return
        }
        val shouldCheck = synchronized(lock) {
            val prev = lastForegroundPollAtByPkg[packageName] ?: 0L
            if (nowMs - prev < 1_500L) false
            else {
                lastForegroundPollAtByPkg[packageName] = nowMs
                true
            }
        }
        if (!shouldCheck) return

        val appCtx = context.applicationContext
        scope.launch {
            val cfg = loadConfig(appCtx)
            if (!cfg.enabled) return@launch
            val rules = cfg.targetRules.filter { r ->
                r.packageName.isBlank() || r.packageName.equals(packageName, ignoreCase = true)
            }
            if (rules.isEmpty()) return@launch

            for (rule in rules) {
                val extracted = extractForegroundChatIncoming(snapshot, rule) ?: continue
                val (latestIncoming, visibleContext) = extracted
                val chatKey = "$packageName|${rule.target}"
                val channelKey = ChatContextMemoryStore.channelKey(packageName, rule.target)
                val shouldTrigger = synchronized(lock) {
                    val prevIncoming = lastForegroundIncomingByChat[chatKey]
                    val lastReply = lastReplyAtByChat[chatKey] ?: 0L
                    val hasPending = pendingBatches.containsKey(chatKey)
                    if (prevIncoming == latestIncoming || hasPending) {
                        false
                    } else if (lastReply > 0L && nowMs - lastReply < 2_500L) {
                        false
                    } else {
                        lastForegroundIncomingByChat[chatKey] = latestIncoming
                        val hist = recentTurnsByChat.getOrPut(chatKey) { ArrayDeque() }
                        if (hist.isEmpty() && visibleContext.isNotEmpty()) {
                            visibleContext.forEach { line ->
                                if (hist.size >= 16) hist.removeFirst()
                                hist.addLast(line)
                            }
                        }
                        true
                    }
                }
                if (shouldTrigger) {
                    val memStore = ChatContextMemoryStore.at(appCtx)
                    val ctxOnlyIncoming = visibleContext
                        .filter { it.startsWith("对方：") }
                        .map { it.removePrefix("对方：") }
                    if (ctxOnlyIncoming.isNotEmpty()) {
                        memStore.ingestOcrLines(appCtx, channelKey, ctxOnlyIncoming)
                    }
                    onNotificationArrived(
                        context = appCtx,
                        packageName = packageName,
                        title = rule.target,
                        text = latestIncoming,
                        notificationKey = "",
                        nowMs = nowMs
                    )
                    break
                }
            }
        }
    }

    /** 查找与当前包名及通知标题匹配的专属守护规则（支持 target + aliases/QQ号）。 */
    internal fun findMatchingRule(
        cfg: ChatGuard24hConfig,
        packageName: String,
        title: String
    ): ChatGuardTargetRule? {
        val normTitle = normalizeNotificationTitle(title)
        val rawLower = title.trim().lowercase()
        val normLower = normTitle.lowercase()
        return cfg.targetRules.firstOrNull { rule ->
            if (rule.packageName.isNotBlank() && !rule.packageName.equals(packageName, ignoreCase = true)) {
                return@firstOrNull false
            }
            val keys = (listOf(rule.target) + rule.aliases)
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
            keys.any { k ->
                normLower == k || rawLower.contains(k) || normLower.contains(k) || (normLower.length >= 2 && k.contains(normLower))
            }
        }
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
            cfg.watchedPackages.any { it.isNotBlank() && it.equals(packageName, ignoreCase = true) } ||
            cfg.targetRules.any { it.packageName.isNotBlank() && it.packageName.equals(packageName, ignoreCase = true) }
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

        // 10s 滑窗指纹去重（同一联系人在 10s 后再次发送相同短句如“你好”仍可正常响应）
        val fp = "$packageName|$cleanTitle|$cleanText"
        val bucketFp = "$fp|${nowMs / 10_000L}"
        if (fp in seenFingerprints || bucketFp in seenFingerprints) return false

        val matchedRule = findMatchingRule(cfg, packageName, cleanTitle)
        val effectiveCooldownMs = if (matchedRule != null) {
            minOf(cfg.cooldownSeconds * 1000L, 3_000L)
        } else {
            cfg.cooldownSeconds * 1000L
        }

        // 单群/单人防风控冷却
        if (lastChatReplyMs > 0L && nowMs - lastChatReplyMs < effectiveCooldownMs) return false

        // 目标群/联系人白名单匹配
        val mentionedOrPoked = cleanText.contains("@") ||
            cleanText.contains("戳了戳") ||
            cleanText.contains("拍了拍") ||
            cfg.selfAliases.any { it.isNotBlank() && cleanText.contains(it) }

        if (matchedRule != null) {
            if (matchedRule.replyOnlyWhenMentioned && !mentionedOrPoked) return false
            return true
        }

        if (cfg.watchedChats.isNotEmpty()) {
            val normTitle = normalizeNotificationTitle(cleanTitle)
            val matchedWatch = cfg.watchedChats.any { w ->
                w.isNotBlank() && (cleanTitle.contains(w, ignoreCase = true) || normTitle.contains(w, ignoreCase = true))
            }
            if (!matchedWatch) return false
            if (cfg.replyOnlyWhenMentioned && !mentionedOrPoked) return false
            return true
        }
        // 未配置白名单时，仅响应被 @ / 戳一戳 / 提到自己名字的消息
        return mentionedOrPoked
    }

    /** 0-Token 通知栏瞬时钩子（由 JarvisNotificationListenerService 调用，支持连发防抖合并、冷却排队不丢消息与 NapCat 互斥）。 */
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
        val matchedRule = findMatchingRule(cfg, packageName, cleanTitle)
        val normTitle = normalizeNotificationTitle(cleanTitle).ifBlank { cleanTitle }
        val chatKey = "$packageName|${matchedRule?.target ?: normTitle}"
        val channelKey = ChatContextMemoryStore.channelKey(packageName, matchedRule?.target ?: normTitle)
        val fp = "$packageName|$cleanTitle|$cleanText"
        val bucketFp = "$fp|${nowMs / 10_000L}"
        val appCtx = context.applicationContext

        synchronized(lock) {
            val lastMs = lastReplyAtByChat[chatKey] ?: 0L
            val hasPendingBatch = pendingBatches.containsKey(chatKey)
            val effectiveLastMs = if (hasPendingBatch) 0L else lastMs
            var cooldownWaitMs = 0L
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
                if (bucketFp in recentFingerprints) return
                val tempCooldownMs = minOf(cfg.cooldownSeconds * 1000L, 4_000L)
                if (effectiveLastMs > 0L && nowMs - effectiveLastMs < tempCooldownMs) {
                    cooldownWaitMs = tempCooldownMs - (nowMs - effectiveLastMs)
                }
            } else if (matchedRule != null && cfg.enabled) {
                // 明确绑定了专属守护规则时：不因冷却丢弃新消息，而是排入 pendingBatches 等冷却结束立即回复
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
                if (bucketFp in recentFingerprints) return
                val mentionedOrPoked = cleanText.contains("@") ||
                    cleanText.contains("戳了戳") ||
                    cleanText.contains("拍了拍") ||
                    cfg.selfAliases.any { it.isNotBlank() && cleanText.contains(it) }
                if (matchedRule.replyOnlyWhenMentioned && !mentionedOrPoked) return
                val ruleCooldownMs = minOf(cfg.cooldownSeconds * 1000L, 3_000L)
                if (effectiveLastMs > 0L && nowMs - effectiveLastMs < ruleCooldownMs) {
                    cooldownWaitMs = ruleCooldownMs - (nowMs - effectiveLastMs)
                }
            } else if (!shouldHandleNotification(cfg, packageName, cleanTitle, cleanText, nowMs, effectiveLastMs, recentFingerprints, napCatActiveForQq = false)) {
                return
            }

            if (recentFingerprints.size >= 120) recentFingerprints.removeFirst()
            recentFingerprints.addLast(bucketFp)
            val hist = recentTurnsByChat.getOrPut(chatKey) { ArrayDeque() }
            if (hist.size >= 16) hist.removeFirst()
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
            val targetDebounce = if (matchedRule != null) minOf(cfg.debounceMs, 1_500L) else cfg.debounceMs
            val baseDelayMs = if (batch.messages.size >= MAX_BATCH_MESSAGES || waitRemaining == 0L || targetDebounce <= 0L) {
                0L
            } else {
                minOf(targetDebounce, waitRemaining)
            }
            val delayMs = maxOf(baseDelayMs, cooldownWaitMs)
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
        val matchedRule = findMatchingRule(cfg, batch.packageName, batch.title)

        val acquiredInFlight = synchronized(lock) {
            if (!inFlightChats.add(chatKey)) false else true
        }
        if (!acquiredInFlight) return

        synchronized(lock) {
            lastReplyAtByChat[chatKey] = System.currentTimeMillis()
        }

        val replyWakeLock = runCatching {
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "jarvis:chat_guard_reply")?.apply {
                setReferenceCounted(false)
                acquire(60_000L)
            }
        }.getOrNull()

        try {
            appendLog("收到「${batch.title}」(${batch.messages.size}条合并)：${mergedIncoming.take(36)}")
            val memStore = ChatContextMemoryStore.at(appCtx)
            memStore.ingestOcrLines(appCtx, batch.channelKey, batch.messages)
            val historySnapshot = synchronized(lock) {
                recentTurnsByChat[chatKey]?.toList().orEmpty()
            }
            val rulePersona = matchedRule?.persona.orEmpty()
            val ruleGoal = matchedRule?.goal.orEmpty().ifBlank {
                if (batch.isTempMatch) tempTakeoverGoal else ""
            }
            val cleanContact = matchedRule?.target?.ifBlank { normalizeNotificationTitle(batch.title) }
                ?: normalizeNotificationTitle(batch.title)
            val targetUin = (matchedRule?.aliases.orEmpty() + listOfNotNull(matchedRule?.target))
                .map { it.trim() }
                .firstOrNull { it.length >= 5 && it.all { ch -> ch.isDigit() } }
                .orEmpty()
            val notifHasDirectReply = NotificationController
                .findMatchingAction(batch.latestNotificationKey, batch.packageName, batch.title)
                ?.let { it.replyIntent != null && !it.remoteInputs.isNullOrEmpty() } == true

            // 优先让 AI 模型自主识屏、定位输入框并点击发送（无 RemoteInput 时）
            if (matchedRule != null && matchedRule.allowForegroundFallback && !notifHasDirectReply && AccessibilityController.service != null) {
                val mem = memStore.load(batch.channelKey)
                val memHistory = mem.recentMessages.takeLast(12).map {
                    if (it.isSelf) "我：${it.text}" else "对方：${it.text}"
                }
                val combinedHistory = (memHistory + historySnapshot).distinct().takeLast(12)
                val agentPayload = JSONObject()
                    .put("appName", if (batch.packageName == "com.tencent.mobileqq") "QQ" else batch.packageName)
                    .put("packageName", batch.packageName)
                    .put("targetChat", cleanContact)
                    .put("uin", targetUin)
                    .put("incomingText", mergedIncoming)
                    .put("persona", if (matchedRule.roleplayMode) rulePersona else "")
                    .put("goal", ruleGoal)
                    .put("historyLines", JSONArray(combinedHistory))
                val agentRes = runCatching {
                    DaemonClient.runChatGuardAgent(appCtx, agentPayload, timeoutMs = 50_000)
                }.getOrNull()
                if (agentRes != null && agentRes.optBoolean("ok", false) && agentRes.optBoolean("sent", false)) {
                    val sentText = agentRes.optString("replyText", "").trim().ifBlank { "（AI 自主识屏已发送）" }
                    memStore.recordSelfReply(batch.channelKey, sentText)
                    synchronized(lock) {
                        lastForegroundIncomingByChat[chatKey] = batch.messages.lastOrNull()?.trim().orEmpty()
                        val hist = recentTurnsByChat.getOrPut(chatKey) { ArrayDeque() }
                        if (hist.size >= 16) hist.removeFirst()
                        hist.addLast("我：$sentText")
                    }
                    appendLog("AI 自主识屏已回复「${batch.title}」：${sentText.take(48)}")
                    return
                }
                if (agentRes != null) {
                    appendLog("AI 自主识屏未完成（${agentRes.optString("note").take(40)}），尝试兜底发送")
                }
            }

            val reply = generateCompactReply(
                context = appCtx,
                cfg = cfg,
                channelKey = batch.channelKey,
                chatTitle = batch.title,
                incomingMergedText = mergedIncoming,
                externalHistoryLines = historySnapshot,
                roleplayPersona = if (matchedRule?.roleplayMode != false) rulePersona else "",
                roleplayGoal = ruleGoal
            )
            if (reply.isBlank() || reply.equals("SKIP", ignoreCase = true)) {
                appendLog("判定无需接话，静默跳过「${batch.title}」")
                return
            }

            // 专属守护规则下使用更快的响应延迟（0~1s），确保实时互动无拖沓感
            val delaySec = if (matchedRule != null) {
                minOf(cfg.minDelaySeconds, 1)
            } else if (cfg.maxDelaySeconds > cfg.minDelaySeconds) {
                Random.nextInt(cfg.minDelaySeconds, cfg.maxDelaySeconds + 1)
            } else cfg.minDelaySeconds
            if (delaySec > 0) delay(delaySec * 1000L)

            // 双通道无感发送：优先通知栏 RemoteInput 息屏秒回 -> 失败再走虚拟屏或 BAL 安全拉起目标聊天发送
            val executor = PhoneWorkflowExecutor(appCtx)
            val sendRes = executor.executePhoneAction(
                JSONObject()
                    .put("action", "reply_notification")
                    .put("key", batch.latestNotificationKey)
                    .put("package", batch.packageName)
                    .put("title", batch.title)
                    .put("contact", cleanContact)
                    .put("uin", targetUin)
                    .put("text", reply)
                    .put("useVirtualFallback", cfg.useVirtualFallback)
                    .put("allowForegroundOpen", matchedRule?.allowForegroundFallback ?: false)
                    .put("keepInChatIfAlreadyOpen", true)
            )
            if (sendRes.ok) {
                memStore.recordSelfReply(batch.channelKey, reply)
                synchronized(lock) {
                    lastForegroundIncomingByChat[chatKey] = batch.messages.lastOrNull()?.trim().orEmpty()
                    val hist = recentTurnsByChat.getOrPut(chatKey) { ArrayDeque() }
                    if (hist.size >= 16) hist.removeFirst()
                    hist.addLast("我：$reply")
                }
                appendLog("已回复「${batch.title}」：${reply.take(48)}")
            } else {
                appendLog("回复「${batch.title}」未送达：${sendRes.message.take(60)}")
            }
        } catch (e: Exception) {
            appendLog("守护异常：${e.message ?: e.javaClass.simpleName}")
        } finally {
            synchronized(lock) { inFlightChats.remove(chatKey) }
            runCatching {
                if (replyWakeLock != null && replyWakeLock.isHeld) replyWakeLock.release()
            }
        }
    }

    /** 24h 免 Root(Shizuku)/Root 级保活：把 Jarvis 与已安装的聊天 App 加入 Doze 电池白名单 + 后台运行许可 + Active 待机分组。 */
    fun apply24hKeepAlive(context: Context): CapabilityResult {
        val pm = context.packageManager
        val candidates = (listOf(context.packageName) + CHAT_PACKAGES.toList()).distinct()
        val pkgs = candidates.filter { p ->
            p == context.packageName || runCatching { pm.getPackageInfo(p, 0); true }.getOrDefault(false)
        }
        if (!RootSystemController.hasPrivilegedShell(context)) {
            return CapabilityResult(false, "未检测到 Root 或 Shizuku 授权，请在设置中激活 Shizuku 或手动设为电池无限制")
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
        val (ok, out) = RootSystemController.execFast(joined, 10_000L)
        keepAliveConfigured = ok
        val label = pkgs.joinToString(" / ")
        val backend = RootSystemController.activeBackend(context).label
        appendLog(if (ok) "$backend 24h 保活白名单已生效（$label）" else "$backend 保活配置异常：${out.take(80)}")
        return CapabilityResult(
            ok = ok,
            message = if (ok) "已通过 $backend 配置 24h 电池白名单与后台常驻（$label）" else "$backend 24h 保活执行异常：${out.take(120)}",
            data = JSONObject().put("keepAliveConfigured", keepAliveConfigured).put("backend", backend).put("packages", JSONArray(pkgs)).put("output", out.take(300))
        )
    }

    private fun parseAliasList(arguments: JSONObject, target: String): List<String> {
        val out = mutableListOf<String>()
        val uin = arguments.optString("uin", arguments.optString("userId", arguments.optString("qq", ""))).trim()
        if (uin.isNotEmpty() && !uin.equals(target, ignoreCase = true)) out += uin
        val user = arguments.optString("user", "").trim()
        if (user.isNotEmpty() && !user.equals(target, ignoreCase = true)) out += user
        val name = arguments.optString("name", "").trim()
        if (name.isNotEmpty() && !name.equals(target, ignoreCase = true)) out += name
        val arr = arguments.optJSONArray("aliases")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val s = arr.optString(i).trim()
                if (s.isNotEmpty() && !s.equals(target, ignoreCase = true)) out += s
            }
        } else {
            val rawStr = arguments.optString("aliases", "").trim()
            if (rawStr.isNotEmpty()) {
                rawStr.split(',', '，', ';', '；').map { it.trim() }.filter { it.isNotEmpty() }.forEach {
                    if (!it.equals(target, ignoreCase = true)) out += it
                }
            }
        }
        return out.distinct()
    }

    fun executeCapability(context: Context, arguments: JSONObject): CapabilityResult {
        val app = context.applicationContext
        return when (val action = arguments.optString("action", "status").trim().lowercase()) {
            "status" -> {
                val cfg = loadConfig(app)
                val napCatActive = NapCatOneBotBridge.isActiveForQq(app)
                CapabilityResult(
                    true,
                    "24h 通用守护：${if (cfg.enabled) "运行中" else "已关闭"} · 守护目标 ${cfg.watchedChats.size} 个 · 专属人设规则 ${cfg.targetRules.size} 条 · 防抖 ${cfg.debounceMs}ms · 省Token直连=${cfg.lowTokenDirectModel} · NapCatQQ接管=${napCatActive}",
                    cfg.toJson()
                        .put("keepAliveConfigured", keepAliveConfigured)
                        .put("napCatActiveForQq", napCatActive)
                        .put("recentEvents", JSONArray(recentLogs()))
                )
            }
            "enable" -> {
                val old = loadConfig(app)
                val next = saveConfig(app, old.copy(enabled = true))
                CapabilityResult(true, "已开启 24h 通用消息守护（支持防抖合并与省Token直连）", next.toJson())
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
            "add_chat", "takeover", "watch_user", "watch_group" -> {
                val target = listOf(
                    arguments.optString("target", ""),
                    arguments.optString("chat", ""),
                    arguments.optString("name", ""),
                    arguments.optString("user", ""),
                    arguments.optString("group", ""),
                    arguments.optString("uin", ""),
                    arguments.optString("userId", ""),
                    arguments.optString("groupId", "")
                ).map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
                if (target.isEmpty()) return CapabilityResult(false, "$action 需要提供联系人昵称/群名或 QQ 号（target/chat/user/group）")
                val aliases = parseAliasList(arguments, target)
                val pkg = arguments.optString("package", arguments.optString("packageName", arguments.optString("app", ""))).trim()
                val persona = arguments.optString("persona", arguments.optString("style", "")).trim()
                val goal = arguments.optString("goal", "").trim()
                val roleplayMode = arguments.optBoolean("roleplayMode", persona.isNotBlank())
                val replyOnlyMentioned = arguments.optBoolean("replyOnlyWhenMentioned", false)
                val allowFgFallback = arguments.optBoolean("allowForegroundFallback", true)
                val old = loadConfig(app)
                val newRule = ChatGuardTargetRule(
                    target = target,
                    aliases = aliases,
                    packageName = pkg,
                    persona = persona,
                    roleplayMode = roleplayMode,
                    goal = goal,
                    replyOnlyWhenMentioned = replyOnlyMentioned,
                    allowForegroundFallback = allowFgFallback
                )
                val updatedRules = old.targetRules.filterNot {
                    it.target.equals(target, ignoreCase = true) || aliases.any { a -> it.target.equals(a, ignoreCase = true) }
                } + newRule
                val updatedChats = (old.watchedChats + target + aliases).distinct()
                val updatedPkgs = if (pkg.isNotBlank()) (old.watchedPackages + pkg).distinct() else old.watchedPackages
                val next = saveConfig(
                    app,
                    old.copy(
                        enabled = true,
                        watchedChats = updatedChats,
                        watchedPackages = updatedPkgs,
                        targetRules = updatedRules
                    )
                )
                val aliasNote = if (aliases.isNotEmpty()) "（别名/QQ：${aliases.joinToString("/")}）" else ""
                val personaNote = if (persona.isNotBlank()) " · 专属人设「${persona.take(28)}」" else ""
                val respJson = next.toJson()
                val roleplayNote = if (roleplayMode) {
                    respJson.remove("forbiddenLeakWords")
                    respJson.put("effectiveLeakWords", JSONArray(listOf("作为AI", "人工智能", "语言模型")))
                    respJson.put("roleplayPersonaWordsAllowed", true)
                    "（已自动放行「喵/主人/人家」等人设用语，仅拦截 AI 身份穿帮词）"
                } else ""
                CapabilityResult(true, "已将「$target」$aliasNote 加入 24h 实时守护列表$personaNote$roleplayNote（已启用上下文记忆与实时回复）", respJson)
            }
            "remove_chat", "unwatch_user", "unwatch_group" -> {
                val chat = listOf(
                    arguments.optString("chat", ""),
                    arguments.optString("target", ""),
                    arguments.optString("user", ""),
                    arguments.optString("group", ""),
                    arguments.optString("uin", "")
                ).map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
                val old = loadConfig(app)
                val nextList = old.watchedChats.filterNot { it.equals(chat, ignoreCase = true) }
                val nextRules = old.targetRules.filterNot { r ->
                    r.target.equals(chat, ignoreCase = true) || r.aliases.any { it.equals(chat, ignoreCase = true) }
                }
                if (nextList.size == old.watchedChats.size && nextRules.size == old.targetRules.size) {
                    return CapabilityResult(false, "守护列表中未找到：$chat")
                }
                val next = saveConfig(app, old.copy(watchedChats = nextList, targetRules = nextRules))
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
                appendLine("规则：1) 结合之前聊天上下文自然连贯地回答对方问题或推进对话，用1~3句鲜活口语回复；")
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
            val daemonSettings = runCatching {
                val f = File(context.applicationContext.filesDir, "jarvis/data/settings.json")
                if (f.isFile) JSONObject(f.readText()) else null
            }.getOrNull()
            val daemonSecrets = runCatching {
                val f = File(context.applicationContext.filesDir, "jarvis/data/auth/secrets.json")
                if (f.isFile) JSONObject(f.readText()) else null
            }.getOrNull()
            val modelName = cfg.guardModelName
                .ifBlank { daemonSettings?.optString("modelName").orEmpty().trim() }
                .ifBlank { prefs.getString("modelName", "").orEmpty() }
            val baseUrl = daemonSettings?.optString("modelBaseUrl").orEmpty().trim()
                .ifBlank { prefs.getString("modelBaseUrl", "").orEmpty() }
            val apiKey = daemonSecrets?.optString("modelApiKey").orEmpty().trim()
                .ifBlank { prefs.getString("modelApiKey", "").orEmpty() }
            val choice = ModelFallback.main(modelName, baseUrl, apiKey)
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
                    val msgObj = JSONObject(raw).optJSONArray("choices")?.optJSONObject(0)
                        ?.optJSONObject("message")
                    val content = msgObj?.optString("content").orEmpty().trim()
                    if (content.isNotBlank()) content
                    else msgObj?.optString("reasoning_content").orEmpty().trim()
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
