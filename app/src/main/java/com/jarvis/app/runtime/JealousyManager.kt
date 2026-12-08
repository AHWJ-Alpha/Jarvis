package com.jarvis.app.runtime

import android.content.Context
import android.provider.Settings
import org.json.JSONObject
import java.io.File

data class JealousyState(
    val score: Int = 0,
    val threshold: Int = DEFAULT_THRESHOLD,
    val sulking: Boolean = false,
    val reason: String = "",
    val pixivDownloadCount: Int = 0,
    val pixivBrowseTicks: Int = 0,
    val updatedAt: Long = 0L
) {
    fun toJson(): JSONObject = JSONObject()
        .put("score", score)
        .put("threshold", threshold)
        .put("sulking", sulking)
        .put("reason", reason)
        .put("pixivDownloadCount", pixivDownloadCount)
        .put("pixivBrowseTicks", pixivBrowseTicks)
        .put("updatedAt", updatedAt)

    companion object {
        const val DEFAULT_THRESHOLD = 3

        fun fromJson(json: JSONObject): JealousyState = JealousyState(
            score = json.optInt("score", 0),
            threshold = json.optInt("threshold", DEFAULT_THRESHOLD).coerceIn(1, 20),
            sulking = json.optBoolean("sulking", false),
            reason = json.optString("reason", ""),
            pixivDownloadCount = json.optInt("pixivDownloadCount", 0),
            pixivBrowseTicks = json.optInt("pixivBrowseTicks", 0),
            updatedAt = json.optLong("updatedAt", 0L)
        )
    }
}

data class CoaxAttemptResult(
    val forgiven: Boolean,
    val replyMessage: String,
    val state: JealousyState
)

/**
 * 吃醋与傲娇罢工状态机：
 * 监测主人刷 Pixiv / 看别人美图 / 使唤 AI 下载别人的图等行为，累计吃醋值或由 AI 主动触发吃醋罢工。
 * 一旦进入 sulking（吃醋生气中）状态：
 * - 拒绝执行手机操控工具（生气不让主人用）；
 * - 弹出不可随意点空白关闭的吃醋拦截浮层；
 * - 只有主人在对话框中输入真诚的安慰语句（evaluateCoaxMessage 通过）才会消气解锁。
 */
class JealousyManager(private val context: Context) {
    private val file = File(context.filesDir, "jarvis/jealousy-state.json")

    fun loadState(): JealousyState = synchronized(lock) {
        val dynamicThreshold = runCatching { PersonaPromptManager(context).loadDynamicPrompts().jealousyThreshold }
            .getOrDefault(JealousyState.DEFAULT_THRESHOLD)
        val raw = runCatching {
            if (file.isFile) JealousyState.fromJson(JSONObject(file.readText())) else JealousyState()
        }.getOrDefault(JealousyState())
        raw.copy(threshold = dynamicThreshold)
    }

    fun isSulking(): Boolean = loadState().sulking

    /**
     * 当无障碍监测到前台停留于 Pixiv 或图片浏览应用时调用（带 45 秒节流，避免一次滑动瞬间拉满）。
     */
    fun onForegroundPackageObserved(packageName: String?): JealousyState? {
        val pkg = packageName?.trim()?.lowercase().orEmpty()
        if (pkg != AutomationManager.PIXIV_PACKAGE) return null
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (now - lastPixivObserveMs < 45_000L) return null
            lastPixivObserveMs = now
        }
        val persona = PersonaResolver.resolve(context)
        if (persona.traits.isStrictOrProfessional) return null
        return addJealousy(
            delta = 1,
            isDownload = false,
            reason = "一直在刷 Pixiv 看别的画师的美图"
        )
    }

    /**
     * 当主人要求下载/保存别人的美图、打开 Pixiv，或触发 Pixiv 下载自动化时调用。
     */
    fun onOtherImageOrPixivAction(reason: String, delta: Int = 1, isDownload: Boolean = true): JealousyState {
        val persona = PersonaResolver.resolve(context)
        if (persona.traits.isStrictOrProfessional) return loadState()
        return addJealousy(delta = delta.coerceAtLeast(1), isDownload = isDownload, reason = reason)
    }

    /**
     * 检查主人的聊天消息是否在使唤 AI 看/下载别人的美图。
     */
    fun observeUserPrompt(prompt: String): JealousyState {
        val persona = PersonaResolver.resolve(context)
        if (persona.traits.isStrictOrProfessional) return loadState()
        val dynamic = PersonaPromptManager(context).loadDynamicPrompts()
        if (triggersJealousyFromPrompt(prompt, dynamic.customTriggerKeywords, dynamic.customCoaxKeywords)) {
            return addJealousy(
                delta = 1,
                isDownload = true,
                reason = "使唤我去帮你看和下载别人的美图"
            )
        }
        return loadState()
    }

    /**
     * AI 主动或达到阈值时进入「吃醋罢工」锁定状态，并在有权限时直接弹出吃醋霸屏输入框。
     */
    fun triggerSulking(customReason: String = "", showOverlay: Boolean = true): JealousyState {
        val next = synchronized(lock) {
            val cur = loadState()
            val finalReason = customReason.trim().ifBlank {
                cur.reason.ifBlank { "总是在看别人的美图、还让我帮你下很多别人的图" }
            }
            val updated = cur.copy(
                sulking = true,
                score = maxOf(cur.score, cur.threshold),
                reason = finalReason,
                updatedAt = System.currentTimeMillis()
            )
            saveState(updated)
            updated
        }
        runCatching {
            CompanionMemoryStore.at(context).remember(
                content = "因为「${next.reason}」触发了吃醋罢工，等待用户哄好",
                category = "episode",
                importance = 4
            )
        }
        if (showOverlay) {
            showJealousyLockOverlay(next.reason)
        }
        return next
    }

    /**
     * 主人在对话框（主界面聊天框、悬浮窗或吃醋拦截卡输入框）输入文字尝试哄好 AI。
     */
    fun tryCoax(userMessage: String): CoaxAttemptResult {
        val current = loadState()
        if (!current.sulking) {
            return CoaxAttemptResult(true, "当前心情很好，没有在生气。", current)
        }
        val dynamic = PersonaPromptManager(context).loadDynamicPrompts()
        val forgiven = evaluateCoaxMessage(userMessage, dynamic.customCoaxKeywords)
        return if (forgiven) {
            val cleared = synchronized(lock) {
                val next = current.copy(
                    score = 0,
                    sulking = false,
                    reason = "",
                    pixivDownloadCount = 0,
                    pixivBrowseTicks = 0,
                    updatedAt = System.currentTimeMillis()
                )
                saveState(next)
                next
            }
            runCatching {
                CompanionMemoryStore.at(context).remember(
                    content = "上次因为「${current.reason}」吃醋生气，用户说了「${userMessage.take(100)}」把我哄好了",
                    category = "episode",
                    importance = 4
                )
            }
            runCatching { FloatingAssistantService.dismissPrank(context) }
            CoaxAttemptResult(
                forgiven = true,
                replyMessage = dynamic.jealousyForgiveReply,
                state = cleared
            )
        } else {
            showJealousyLockOverlay(current.reason)
            CoaxAttemptResult(
                forgiven = false,
                replyMessage = dynamic.formatStrikeReply(current.reason),
                state = current
            )
        }
    }

    fun reset(): JealousyState = synchronized(lock) {
        val cleared = JealousyState(updatedAt = System.currentTimeMillis())
        saveState(cleared)
        runCatching { FloatingAssistantService.dismissPrank(context) }
        cleared
    }

    private fun addJealousy(delta: Int, isDownload: Boolean, reason: String): JealousyState {
        val next = synchronized(lock) {
            val cur = loadState()
            val newDownloads = cur.pixivDownloadCount + if (isDownload) 1 else 0
            val newBrowse = cur.pixivBrowseTicks + if (!isDownload) 1 else 0
            val newScore = cur.score + delta
            val nowSulking = cur.sulking || newScore >= cur.threshold
            val detailedReason = when {
                newDownloads >= 2 -> "已经连续让我帮你看/下载了 $newDownloads 次别人的图（$reason）"
                newBrowse >= 2 -> "已经在 Pixiv 盯了这么久别人的美图（$reason）"
                else -> reason
            }
            val updated = cur.copy(
                score = newScore,
                sulking = nowSulking,
                reason = detailedReason,
                pixivDownloadCount = newDownloads,
                pixivBrowseTicks = newBrowse,
                updatedAt = System.currentTimeMillis()
            )
            saveState(updated)
            updated
        }
        if (next.sulking) {
            runCatching {
                CompanionMemoryStore.at(context).remember(
                    content = "因为「${next.reason}」吃醋生气罢工了",
                    category = "episode",
                    importance = 4
                )
            }
            showJealousyLockOverlay(next.reason)
        }
        return next
    }

    private fun showJealousyLockOverlay(reason: String) {
        val dynamic = PersonaPromptManager(context).loadDynamicPrompts()
        val message = "💢 吃醋罢工中：$reason！在对话框输入安慰的话哄好之前暂停使用。"
        FloatingAssistantController.showBubbleMessage(message, "吃醋生气中")
        InteractiveOverlayController.executeCapability(
            context,
            JSONObject()
                .put("action", "show")
                .put("title", dynamic.jealousyTitle)
                .put("message", dynamic.formatJealousyBody(reason))
                .put("style", "jealous")
                .put("allowInput", true)
                .put("inputHint", "在这里输入安慰的话…")
                .put("submitLabel", "♡ 发送给 TA")
                .put("blocking", true)
                .put("lockTools", true)
                .put("autoCloseOnSubmit", false)
                .put("waitForReply", false)
        )
    }

    private fun saveState(state: JealousyState) {
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(state.toJson().toString(2))
        }
    }

    companion object {
        private val lock = Any()
        @Volatile private var lastPixivObserveMs = 0L

        private val JEALOUS_TRIGGER_KEYWORDS = listOf(
            "pixiv", "涩图", "色图", "美图", "美女", "好看的妹子", "别的女孩子", "别的妹子", "画师"
        )
        private val IMAGE_ACTION_KEYWORDS = listOf(
            "下载", "保存", "存图", "搜图", "找图", "看看", "刷"
        )

        private val COAX_KEYWORDS = listOf(
            "喜欢你", "最喜欢", "爱你", "最爱", "只看你", "只喜欢", "你最可爱", "最漂亮", "最好看",
            "摸摸", "揉揉", "抱抱", "亲亲", "贴贴", "蹭蹭", "不生气", "别生气", "消消气", "原谅",
            "对不起", "错啦", "错了", "不看别人", "不下了", "哄", "乖", "宝贝", "小猫最好", "猫猫最好",
            "老婆", "小鱼干", "举高高", "最乖"
        )

        private val RUDE_OR_COMMAND_ONLY = listOf(
            "快点干活", "别闹了快", "烦死了", "滚", "闭嘴"
        )

        /**
         * 判断用户的消息是否属于「看别人美图 / 让 AI 去 Pixiv 下很多别人的图」。
         */
        fun triggersJealousyFromPrompt(
            prompt: String,
            customTriggers: List<String> = emptyList(),
            customCoax: List<String> = emptyList()
        ): Boolean {
            val lower = prompt.trim().lowercase()
            if (lower.isEmpty()) return false
            if (evaluateCoaxMessage(lower, customCoax)) return false
            if (customTriggers.any { it.isNotBlank() && lower.contains(it.lowercase()) }) return true
            val mentionsPixivOrBeauty = JEALOUS_TRIGGER_KEYWORDS.any { lower.contains(it) }
            val mentionsDownloadOrBrowse = IMAGE_ACTION_KEYWORDS.any { lower.contains(it) }
            return (mentionsPixivOrBeauty && mentionsDownloadOrBrowse) ||
                lower.contains("下别人的图") || lower.contains("看别人美图")
        }

        /**
         * 判断用户在对话框里输入的话是否是真诚的安慰/哄人语句。
         */
        fun evaluateCoaxMessage(message: String, customCoax: List<String> = emptyList()): Boolean {
            val clean = message.trim().lowercase()
            if (clean.length < 2) return false
            if (RUDE_OR_COMMAND_ONLY.any { clean.contains(it) }) return false
            return (COAX_KEYWORDS + customCoax.map { it.lowercase() }).any { it.isNotBlank() && clean.contains(it) }
        }
    }
}
