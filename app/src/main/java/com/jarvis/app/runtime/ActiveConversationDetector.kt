package com.jarvis.app.runtime

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal data class DetectedForegroundContext(
    val packageName: String,
    val appLabel: String,
    val pageTitle: String,
    val isChatPage: Boolean,
    val hasEditableInput: Boolean,
    val hasSendAction: Boolean,
    val recentLines: List<String>,
    val inputDraft: String
) {
    fun toJson(): JSONObject = JSONObject()
        .put("package", packageName)
        .put("appLabel", appLabel)
        .put("pageTitle", pageTitle)
        .put("isChatPage", isChatPage)
        .put("hasEditableInput", hasEditableInput)
        .put("hasSendAction", hasSendAction)
        .put("inputDraft", inputDraft)
        .put("recentLines", JSONArray(recentLines))
}

/**
 * 通用当前前台会话/页面嗅探器：
 * 透过 Jarvis 悬浮窗直接识别底层 QQ、微信、TIM、Telegram、钉钉、小红书、B站、抖音或任意 App
 * 正在打开的对话/联系人标题、输入框与近期聊天消息流。
 */
internal object ActiveConversationDetector {
    private val KNOWN_CHAT_PACKAGES = setOf(
        "com.tencent.mobileqq",
        "com.tencent.mm",
        "com.tencent.tim",
        "org.telegram.messenger",
        "org.telegram.plus",
        "com.alibaba.android.rimet",
        "com.tencent.wework",
        "com.ss.android.lark",
        "com.xingin.xhs",
        "com.ss.android.ugc.aweme",
        "tv.danmaku.bili",
        "com.discord",
        "com.Slack",
        "com.android.mms",
        "com.google.android.apps.messaging"
    )

    private val HEADER_CHROME_WORDS = setOf(
        "返回", "Back", "更多", "更多功能", "设置", "聊天设置", "聊天信息", "群聊资料", "好友资料",
        "搜索", "Search", "通话", "语音", "视频", "语音通话", "视频通话", "主页", "消息",
        "通讯录", "联系人", "发现", "动态", "听筒模式", "我", "我的", "取消", "完成", "确定",
        "在线", "离线", "对方正在输入...", "对方正在输入",
        "群主", "管理员", "成员", "VIP", "SVIP", "年费SVIP", "头衔"
    )

    private val SEND_ACTION_WORDS = setOf(
        "发送", "Send", "发送消息", "Send message", "回复", "发布", "发表", "提交"
    )

    private val PLACEHOLDER_INPUT_WORDS = setOf(
        "发消息", "发消息...", "说点什么", "说点什么...", "输入内容", "请输入", "输入消息",
        "回复", "写评论", "发条友善的评论", "Message", "点击输入..."
    )

    private val BODY_CHROME_WORDS = setOf(
        "发送", "Send", "语音", "按住说话", "相册", "拍照", "表情", "更多功能", "听筒模式",
        "聊天设置", "输入", "返回", "消息", "联系人", "动态", "赞", "评论", "收藏", "分享"
    )

    private val COUNT_SUFFIX_REGEX = Regex("(?:\\s*[（(]\\d{1,5}\\+?人?[)）])+$")
    private val TIME_ONLY_REGEX = Regex("^(?:昨天|今天|前天)?\\s*\\d{1,2}:\\d{2}$")
    private val PURE_NUMBER_REGEX = Regex("^[\\d+.,%:/\\- ]+$")

    fun isKnownChatPackage(packageName: String): Boolean {
        val clean = packageName.trim().lowercase()
        return KNOWN_CHAT_PACKAGES.any { it.lowercase() == clean }
    }

    fun cleanTitleCandidate(raw: String): String {
        var text = raw.trim()
        if (text.isEmpty()) return ""
        text = text.removePrefix("返回消息").removePrefix("返回").trim()
        text = COUNT_SUFFIX_REGEX.replace(text, "").trim()
        return text
    }

    fun detectCurrent(context: Context): DetectedForegroundContext? {
        val root = AccessibilityController.rootForDisplay(0) ?: return null
        val pkg = root.packageName?.toString()?.trim().orEmpty()
        if (pkg.isEmpty() || pkg.equals("com.jarvis.app", ignoreCase = true)) {
            return null
        }
        val pm = context.packageManager
        val appLabel = runCatching {
            val info = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(info).toString().trim()
        }.getOrDefault("").ifBlank { pkg }
        val dm = context.resources.displayMetrics
        val screenW = dm.widthPixels.coerceAtLeast(720)
        val screenH = dm.heightPixels.coerceAtLeast(1280)
        val elements = AccessibilityController.inspectDisplayElements(0, pkg)
        return extractContextFromElements(pkg, appLabel, elements, screenHeight = screenH, screenWidth = screenW)
    }

    internal fun extractContextFromElements(
        packageName: String,
        appLabel: String,
        elements: JSONArray,
        screenHeight: Int = 2400,
        screenWidth: Int = 1080
    ): DetectedForegroundContext {
        val headerMinY = (screenHeight * 0.03f).toInt()
        val headerMaxY = (screenHeight * 0.145f).toInt()
        val headerTopBandY = (screenHeight * 0.092f).toInt()
        val headerMidBandY = (screenHeight * 0.118f).toInt()
        val bodyMaxY = (screenHeight * 0.86f).toInt()
        val editableMinY = (screenHeight * 0.45f).toInt()

        var hasEditableInput = false
        var hasSendAction = false
        var bottomEditableText = ""
        var bottomEditableY = Int.MIN_VALUE

        data class TitleCandidate(val text: String, val score: Int, val cy: Int)
        val titleCandidates = mutableListOf<TitleCandidate>()
        val bodyItems = mutableListOf<Triple<Int, Int, String>>()

        for (i in 0 until elements.length()) {
            val el = elements.optJSONObject(i) ?: continue
            val rawText = el.optString("text").trim()
            val cx = el.optInt("centerX", 0)
            val cy = el.optInt("centerY", 0)
            val left = el.optInt("left", cx)
            val editable = el.optBoolean("editable", false)
            val clickable = el.optBoolean("clickable", false)

            if (editable && cy >= editableMinY) {
                hasEditableInput = true
                if (rawText.isNotEmpty() && cy >= bottomEditableY) {
                    bottomEditableY = cy
                    bottomEditableText = rawText
                }
                continue
            }
            if (rawText.isEmpty()) continue

            if (cy >= editableMinY && SEND_ACTION_WORDS.any { it.equals(rawText, ignoreCase = true) }) {
                hasSendAction = true
            }

            if (cy in headerMinY..headerMaxY) {
                val cleaned = cleanTitleCandidate(rawText)
                if (isPlausibleHeaderTitle(cleaned)) {
                    var score = 10
                    if (cy <= headerTopBandY) score += 16
                    else if (cy <= headerMidBandY) score += 6
                    if (left in (screenWidth * 0.08f).toInt()..(screenWidth * 0.65f).toInt()) score += 8
                    if (cx in (screenWidth * 0.16f).toInt()..(screenWidth * 0.78f).toInt()) score += 6
                    if (cleaned.length in 2..28) score += 5
                    if (!clickable) score += 1
                    titleCandidates += TitleCandidate(cleaned, score, cy)
                }
            } else if (cy in (headerMaxY + 1)..bodyMaxY) {
                if (isMeaningfulBodyLine(rawText)) {
                    bodyItems += Triple(cy, cx, rawText)
                }
            }
        }

        val pageTitle = titleCandidates
            .sortedWith(compareByDescending<TitleCandidate> { it.score }.thenBy { it.cy })
            .firstOrNull()
            ?.text
            ?.ifBlank { "" }
            .orEmpty()

        val cleanedDraft = if (bottomEditableText in PLACEHOLDER_INPUT_WORDS) "" else bottomEditableText
        val isChatPage = (hasEditableInput && (hasSendAction || isKnownChatPackage(packageName))) ||
            VirtualDisplayController.isInsideChatConversation(elements)

        bodyItems.sortWith(compareBy<Triple<Int, Int, String>> { it.first / 32 }.thenBy { it.second })
        val recentLines = bodyItems.map { it.third }.takeLast(18)

        return DetectedForegroundContext(
            packageName = packageName,
            appLabel = appLabel.ifBlank { packageName },
            pageTitle = pageTitle,
            isChatPage = isChatPage,
            hasEditableInput = hasEditableInput,
            hasSendAction = hasSendAction,
            recentLines = recentLines,
            inputDraft = cleanedDraft
        )
    }

    private fun isPlausibleHeaderTitle(text: String): Boolean {
        if (text.length < 2 || text.length > 48) return false
        if (text in HEADER_CHROME_WORDS) return false
        if (text in SEND_ACTION_WORDS) return false
        if (TIME_ONLY_REGEX.matches(text) || PURE_NUMBER_REGEX.matches(text)) return false
        return true
    }

    private fun isMeaningfulBodyLine(text: String): Boolean {
        if (text.length < 2) return false
        if (text in BODY_CHROME_WORDS) return false
        if (TIME_ONLY_REGEX.matches(text) || PURE_NUMBER_REGEX.matches(text)) return false
        if (text.endsWith("的资料卡") || text.startsWith("返回消息未读")) return false
        return true
    }
}
