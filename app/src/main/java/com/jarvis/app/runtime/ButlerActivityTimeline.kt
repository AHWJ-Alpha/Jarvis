package com.jarvis.app.runtime

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

data class TimelineEntry(
    val ts: Long,
    val timeText: String,
    val kind: String, // view | click | overlay_dismiss | overlay_reply | butler | chat
    val app: String,
    val summary: String,
    val repeatCount: Int = 1
) {
    fun toJson(): JSONObject = JSONObject()
        .put("ts", ts)
        .put("timeText", timeText)
        .put("kind", kind)
        .put("app", app)
        .put("summary", summary)
        .put("repeatCount", repeatCount)

    fun formatLine(): String =
        if (repeatCount > 1) "[$timeText] $summary (×$repeatCount)" else "[$timeText] $summary"

    companion object {
        fun fromJson(obj: JSONObject): TimelineEntry? {
            val summary = obj.optString("summary").trim()
            if (summary.isEmpty()) return null
            return TimelineEntry(
                ts = obj.optLong("ts", 0L),
                timeText = obj.optString("timeText", ""),
                kind = obj.optString("kind", "view"),
                app = obj.optString("app", ""),
                summary = summary,
                repeatCount = obj.optInt("repeatCount", 1).coerceAtLeast(1)
            )
        }
    }
}

/**
 * O(1) 恒定上下文预算的主人全景行为时间线 & 每日记忆书归档系统（0-Token 采集）：
 * - 第 1 层（实时滑动窗口）：固定最多 10 条精简记录，自动合并相邻同类操作，绝不膨胀；
 * - 第 2 层（今日数字账本）：记录各 App 打开次数、同类触发累计次数、弹窗被点×无视/回复次数，跨零点自动归档清零；
 * - 第 3 层（每日记忆书 files/jarvis/memory-book/YYYY-MM-DD.json）：每天自动浓缩为 1 页记忆书，平时 0 Token，AI 随时可按日期/关键词翻阅。
 */
object ButlerActivityTimeline {
    const val MAX_LIVE_ENTRIES = 10
    private val SENSITIVE_PACKAGES = listOf(
        "alipay", "unionpay", "bank", "wallet", "payment", "auth", "biometric", "keyguard"
    )
    private val APP_LABELS = mapOf(
        "tv.danmaku.bili" to "B站",
        "com.ss.android.ugc.aweme" to "抖音",
        "com.xingin.xhs" to "小红书",
        "com.tencent.mobileqq" to "QQ",
        "com.tencent.mm" to "微信",
        "jp.pxv.android" to "Pixiv",
        "com.sina.weibo" to "微博",
        "com.zhihu.android" to "知乎",
        "com.smile.gifmaker" to "快手"
    )

    private val lock = Any()
    private var loadedDate: String = ""
    private val liveWindow = ArrayDeque<TimelineEntry>()
    private val appOpenCounts = mutableMapOf<String, Int>()
    private val triggerCounts = mutableMapOf<String, Int>()
    private val highlights = mutableListOf<String>()
    private var overlayDismissedXCount = 0
    private var overlayRepliedCount = 0
    private var butlerActionCount = 0
    private var lastOverlayOutcome = ""
    private var lastViewTs = 0L
    private var lastClickTs = 0L
    private var loadedFromDisk = false
    private val ioExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "JarvisTimelineIo").apply { isDaemon = true }
    }
    @Volatile private var pendingPersistFuture: ScheduledFuture<*>? = null
    private const val PERSIST_DEBOUNCE_MS = 1500L

    private fun stateFile(context: Context): File =
        File(context.applicationContext.filesDir, "jarvis/butler-timeline.json")

    private fun memoryBookDir(context: Context): File =
        File(context.applicationContext.filesDir, "jarvis/memory-book")

    private fun dayOf(ts: Long): String = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(ts))
    private fun timeOf(ts: Long): String = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ts))

    internal fun appLabel(pkg: String): String =
        APP_LABELS[pkg.lowercase()] ?: pkg.substringAfterLast('.').ifBlank { pkg }

    internal fun isSensitivePackage(pkg: String): Boolean {
        val low = pkg.lowercase()
        return SENSITIVE_PACKAGES.any { low.contains(it) }
    }

    /** 0-Token 记录：主人看了什么页面/标题（节流 8 秒）。 */
    fun recordScreenView(context: Context, packageName: String?, pageTitle: String, nowMs: Long = System.currentTimeMillis()) {
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isEmpty() || pkg == context.packageName || pkg == "com.android.systemui" || pkg == "com.miui.home") return
        if (isSensitivePackage(pkg)) return
        val cleanTitle = pageTitle.replace(Regex("\\s+"), " ").trim().take(42)
        if (cleanTitle.isEmpty()) return
        synchronized(lock) {
            ensureLoadedAndRollover(context, nowMs)
            if (nowMs - lastViewTs < 8_000L && liveWindow.lastOrNull()?.app == pkg) return
            lastViewTs = nowMs
            val label = appLabel(pkg)
            pushEntryLocked(TimelineEntry(nowMs, timeOf(nowMs), "view", pkg, "在${label}看「$cleanTitle」"))
            persistStateLocked(context)
        }
    }

    /** 0-Token 记录：主人点击了什么按钮/内容（节流 2 秒）。 */
    fun recordUserClick(context: Context, packageName: String?, targetText: String, nowMs: Long = System.currentTimeMillis()) {
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isEmpty() || pkg == "com.android.systemui" || isSensitivePackage(pkg)) return
        val clean = targetText.replace(Regex("\\s+"), " ").trim().take(30)
        if (clean.isEmpty()) return
        synchronized(lock) {
            ensureLoadedAndRollover(context, nowMs)
            if (nowMs - lastClickTs < 2_000L) return
            lastClickTs = nowMs
            val label = appLabel(pkg)
            pushEntryLocked(TimelineEntry(nowMs, timeOf(nowMs), "click", pkg, "点了${label}「$clean」"))
            persistStateLocked(context)
        }
    }

    /** 0-Token 记录：主人切换/打开了某个 App。 */
    fun recordAppOpened(context: Context, packageName: String, nowMs: Long = System.currentTimeMillis()) {
        if (packageName.isBlank() || isSensitivePackage(packageName)) return
        synchronized(lock) {
            ensureLoadedAndRollover(context, nowMs)
            val label = appLabel(packageName)
            appOpenCounts[label] = (appOpenCounts[label] ?: 0) + 1
            pushEntryLocked(TimelineEntry(nowMs, timeOf(nowMs), "view", packageName, "打开了$label"))
            persistStateLocked(context)
        }
    }

    /** 弹窗反馈强闭环：记录主人点了按钮、写了文字、还是直接点 × 关闭逃跑！ */
    fun recordOverlayOutcome(
        context: Context,
        overlayTitle: String,
        outcome: String, // dismissed_x | choice | reply | timeout
        userText: String = "",
        nowMs: Long = System.currentTimeMillis()
    ) {
        synchronized(lock) {
            ensureLoadedAndRollover(context, nowMs)
            val titleShort = overlayTitle.trim().take(20).ifBlank { "互动弹窗" }
            val line = when (outcome) {
                "dismissed_x" -> {
                    overlayDismissedXCount++
                    lastOverlayOutcome = "上次弹窗「$titleShort」被主人直接点×关掉未解释（今日已无视 ${overlayDismissedXCount} 次）"
                    "把弹窗「$titleShort」直接点×关掉（未解释）"
                }
                "choice" -> {
                    overlayRepliedCount++
                    val choiceText = userText.trim().take(24)
                    lastOverlayOutcome = "上次弹窗「$titleShort」主人点了选项「$choiceText」"
                    "在弹窗「$titleShort」点了「$choiceText」"
                }
                "reply" -> {
                    overlayRepliedCount++
                    val replyShort = userText.trim().take(32)
                    lastOverlayOutcome = "上次弹窗「$titleShort」主人回复了「$replyShort」"
                    "在弹窗「$titleShort」回复：「$replyShort」"
                }
                else -> {
                    overlayDismissedXCount++
                    lastOverlayOutcome = "上次弹窗「$titleShort」主人超时无视未理睬"
                    "超时无视了弹窗「$titleShort」"
                }
            }
            pushEntryLocked(TimelineEntry(nowMs, timeOf(nowMs), if (outcome == "dismissed_x") "overlay_dismiss" else "overlay_reply", "jarvis", line))
            if (highlights.size < 20) highlights += "[${timeOf(nowMs)}] $line"
            persistStateLocked(context)
        }
    }

    /** 记录管家/AI 刚刚做了什么演出或任务。 */
    fun recordButlerAction(context: Context, summary: String, nowMs: Long = System.currentTimeMillis()) {
        val clean = summary.replace(Regex("\\s+"), " ").trim().take(48)
        if (clean.isEmpty()) return
        synchronized(lock) {
            ensureLoadedAndRollover(context, nowMs)
            butlerActionCount++
            pushEntryLocked(TimelineEntry(nowMs, timeOf(nowMs), "butler", "jarvis", "管家：$clean"))
            if (highlights.size < 20) highlights += "[${timeOf(nowMs)}] 管家：$clean"
            persistStateLocked(context)
        }
    }

    /** 记录某类监视触发今日累计次数，并返回本次是第几次（1, 2, 3...）。 */
    fun incrementTriggerCount(context: Context, triggerKey: String, nowMs: Long = System.currentTimeMillis()): Int {
        synchronized(lock) {
            ensureLoadedAndRollover(context, nowMs)
            val next = (triggerCounts[triggerKey] ?: 0) + 1
            triggerCounts[triggerKey] = next
            persistStateLocked(context)
            return next
        }
    }

    /**
     * 构造 O(1) 恒定长度的实时前情实况（约 250~350 字），喂给大模型实现“记仇、不复读、按次数递进升级动作”。
     */
    fun buildLiveContextBlock(
        context: Context,
        triggerKey: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): String = synchronized(lock) {
        ensureLoadedAndRollover(context, nowMs)
        val topApps = appOpenCounts.entries.sortedByDescending { it.value }.take(4)
            .joinToString("、") { "${it.key}${it.value}次" }
            .ifBlank { "暂无" }
        val thisCount = if (!triggerKey.isNullOrBlank()) (triggerCounts[triggerKey] ?: 0) else 0
        buildString {
            appendLine("【主人今日实况账本（$loadedDate）】")
            append("今日高频：$topApps · 弹窗被点×无视 ${overlayDismissedXCount} 次 · 互动回应 ${overlayRepliedCount} 次")
            if (thisCount > 0) append(" · 本事件今日已累计第 $thisCount 次触发")
            appendLine()
            if (lastOverlayOutcome.isNotBlank()) {
                appendLine("上次弹窗反馈：$lastOverlayOutcome")
            }
            if (liveWindow.isNotEmpty()) {
                appendLine("最近行为时间线（仅最新 ${liveWindow.size} 条）：")
                liveWindow.forEach { appendLine("- ${it.formatLine()}") }
            }
            if (thisCount >= 2 || overlayDismissedXCount >= 1) {
                appendLine("【情绪升级指引】严禁重复上次相同台词或同一张弹窗！当前已是第 ${thisCount.coerceAtLeast(1)} 次（且弹窗被点×无视 ${overlayDismissedXCount} 次），请结合上面主人具体看了什么/点了什么/是否敷衍你，主动递进升级反应：第2次可换全新台词追问理由；第3次及以上或屡次点×不解释时，你完全可以主动采取进一步动作（如用 jarvis_accessibility_global(action='home') 拉回桌面，或用 jarvis_root_system 执行 am force-stop 帮主人关掉娱乐 App，再留一句傲娇宣示主权的话）！")
            }
        }.trim()
    }

    /** 给普通对话使用的极简 1~2 句上下文摘要（若无活动则返回空字符串）。 */
    fun buildCompactChatHint(context: Context, nowMs: Long = System.currentTimeMillis()): String = synchronized(lock) {
        ensureLoadedAndRollover(context, nowMs)
        if (liveWindow.isEmpty()) return ""
        val recent = liveWindow.takeLast(4).joinToString(" -> ") { it.formatLine() }
        "【主人刚做过的事（如需查前几天可调 jarvis_butler_hub memory_book_list/memory_book_read）】$recent"
    }

    /** 手动或跨日自动把当天行为浓缩汇总为 1 页「每日记忆书」存档。 */
    fun rollupDayToMemoryBook(context: Context, nowMs: Long = System.currentTimeMillis()): JSONObject = synchronized(lock) {
        ensureLoadedAndRollover(context, nowMs)
        val date = loadedDate.ifBlank { dayOf(nowMs) }
        writeMemoryBookPageLocked(context, date)
    }

    /** 列出记忆书目录（按日期倒序，每页 1 句浓缩摘要，供 AI 随时检索）。 */
    fun listMemoryBook(context: Context, limit: Int = 14): JSONArray {
        val dir = memoryBookDir(context)
        val arr = JSONArray()
        if (!dir.isDirectory) return arr
        dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.sortedByDescending { it.name }
            ?.take(limit.coerceIn(1, 60))
            ?.forEach { file ->
                runCatching {
                    val obj = JSONObject(file.readText())
                    arr.put(
                        JSONObject()
                            .put("date", obj.optString("date", file.nameWithoutExtension))
                            .put("summary", obj.optString("summary", ""))
                            .put("overlayDismissedX", obj.optInt("overlayDismissedX", 0))
                            .put("overlayReplied", obj.optInt("overlayReplied", 0))
                    )
                }
            }
        return arr
    }

    /** 翻阅指定日期（如 2026-11-25）或按关键词搜索记忆书正文。 */
    fun readMemoryBook(context: Context, dateOrQuery: String): JSONObject {
        val needle = dateOrQuery.trim()
        val dir = memoryBookDir(context)
        if (!dir.isDirectory) return JSONObject().put("found", false).put("message", "记忆书目前还是空的")
        if (needle.matches(Regex("\\d{4}-\\d{2}-\\d{2}"))) {
            val f = File(dir, "$needle.json")
            if (f.isFile) {
                return runCatching { JSONObject(f.readText()).put("found", true) }
                    .getOrElse { JSONObject().put("found", false).put("message", "读取失败") }
            }
            return JSONObject().put("found", false).put("message", "未找到 $needle 的记忆书")
        }
        val matches = JSONArray()
        dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.sortedByDescending { it.name }
            ?.forEach { file ->
                runCatching {
                    val text = file.readText()
                    if (needle.isEmpty() || text.contains(needle, ignoreCase = true)) {
                        matches.put(JSONObject(text))
                    }
                }
            }
        return JSONObject()
            .put("found", matches.length() > 0)
            .put("count", matches.length())
            .put("pages", matches)
    }

    internal fun resetForTest() = synchronized(lock) {
        loadedDate = ""
        loadedFromDisk = false
        liveWindow.clear()
        appOpenCounts.clear()
        triggerCounts.clear()
        highlights.clear()
        overlayDismissedXCount = 0
        overlayRepliedCount = 0
        butlerActionCount = 0
        lastOverlayOutcome = ""
        lastViewTs = 0L
        lastClickTs = 0L
    }

    private fun pushEntryLocked(entry: TimelineEntry) {
        val last = liveWindow.lastOrNull()
        if (last != null && last.kind == entry.kind && last.summary == entry.summary) {
            liveWindow.removeLast()
            liveWindow.addLast(last.copy(ts = entry.ts, timeText = entry.timeText, repeatCount = last.repeatCount + 1))
        } else {
            if (liveWindow.size >= MAX_LIVE_ENTRIES) liveWindow.removeFirst()
            liveWindow.addLast(entry)
        }
    }

    private fun ensureLoadedAndRollover(context: Context, nowMs: Long) {
        val today = dayOf(nowMs)
        if (!loadedFromDisk) {
            loadedFromDisk = true
            val f = stateFile(context)
            if (f.isFile) {
                runCatching {
                    val obj = JSONObject(f.readText())
                    loadedDate = obj.optString("date", today)
                    overlayDismissedXCount = obj.optInt("overlayDismissedX", 0)
                    overlayRepliedCount = obj.optInt("overlayReplied", 0)
                    butlerActionCount = obj.optInt("butlerActions", 0)
                    lastOverlayOutcome = obj.optString("lastOverlayOutcome", "")
                    obj.optJSONObject("appOpenCounts")?.let { m ->
                        m.keys().forEach { k -> appOpenCounts[k] = m.optInt(k, 0) }
                    }
                    obj.optJSONObject("triggerCounts")?.let { m ->
                        m.keys().forEach { k -> triggerCounts[k] = m.optInt(k, 0) }
                    }
                    obj.optJSONArray("liveWindow")?.let { arr ->
                        for (i in 0 until arr.length()) {
                            arr.optJSONObject(i)?.let(TimelineEntry::fromJson)?.let { liveWindow.addLast(it) }
                        }
                        while (liveWindow.size > MAX_LIVE_ENTRIES) liveWindow.removeFirst()
                    }
                    obj.optJSONArray("highlights")?.let { arr ->
                        for (i in 0 until arr.length()) {
                            arr.optString(i)?.takeIf { it.isNotBlank() }?.let(highlights::add)
                        }
                    }
                }
            }
            if (loadedDate.isBlank()) loadedDate = today
        }

        // 跨零点：自动把昨天的数据浓缩成 1 页「每日记忆书」，并清空今日计数（保持 O(1) 零膨胀）
        if (loadedDate.isNotBlank() && loadedDate != today) {
            if (liveWindow.isNotEmpty() || appOpenCounts.isNotEmpty() || highlights.isNotEmpty()) {
                writeMemoryBookPageLocked(context, loadedDate)
            }
            loadedDate = today
            liveWindow.clear()
            appOpenCounts.clear()
            triggerCounts.clear()
            highlights.clear()
            overlayDismissedXCount = 0
            overlayRepliedCount = 0
            butlerActionCount = 0
            lastOverlayOutcome = ""
            persistStateLocked(context)
        }
    }

    private fun writeMemoryBookPageLocked(context: Context, date: String): JSONObject {
        val topApps = appOpenCounts.entries.sortedByDescending { it.value }.take(6)
            .joinToString("、") { "${it.key}(${it.value}次)" }
            .ifBlank { "无明显高频应用" }
        val summary = buildString {
            append("${date}：高频使用 $topApps；")
            append("管家互动 ${butlerActionCount} 次（主人回应 ${overlayRepliedCount} 次，直接点×无视 ${overlayDismissedXCount} 次）。")
            if (highlights.isNotEmpty()) {
                append("关键片段：${highlights.takeLast(3).joinToString("；")}")
            }
        }
        val page = JSONObject()
            .put("date", date)
            .put("summary", summary)
            .put("appOpenCounts", JSONObject(appOpenCounts as Map<*, *>))
            .put("triggerCounts", JSONObject(triggerCounts as Map<*, *>))
            .put("overlayDismissedX", overlayDismissedXCount)
            .put("overlayReplied", overlayRepliedCount)
            .put("butlerActions", butlerActionCount)
            .put("highlights", JSONArray(highlights.takeLast(12)))
            .put("recentTimeline", JSONArray().apply { liveWindow.forEach { put(it.formatLine()) } })
        val jsonText = page.toString(2)
        val dir = memoryBookDir(context)
        ioExecutor.execute {
            runCatching {
                dir.mkdirs()
                val out = File(dir, "$date.json")
                out.writeText(jsonText)
            }
        }
        return page
    }

    private fun persistStateLocked(context: Context) {
        val target = stateFile(context)
        val obj = JSONObject()
            .put("date", loadedDate)
            .put("overlayDismissedX", overlayDismissedXCount)
            .put("overlayReplied", overlayRepliedCount)
            .put("butlerActions", butlerActionCount)
            .put("lastOverlayOutcome", lastOverlayOutcome)
            .put("appOpenCounts", JSONObject(appOpenCounts as Map<*, *>))
            .put("triggerCounts", JSONObject(triggerCounts as Map<*, *>))
            .put("liveWindow", JSONArray().apply { liveWindow.forEach { put(it.toJson()) } })
            .put("highlights", JSONArray(highlights.takeLast(20)))
        val jsonText = obj.toString(2)
        pendingPersistFuture?.cancel(false)
        pendingPersistFuture = runCatching {
            ioExecutor.schedule({
                runCatching {
                    target.parentFile?.mkdirs()
                    val tmp = File(target.parentFile, "${target.name}.tmp")
                    tmp.writeText(jsonText)
                    if (!tmp.renameTo(target)) {
                        target.writeText(jsonText)
                        tmp.delete()
                    }
                }
            }, PERSIST_DEBOUNCE_MS, TimeUnit.MILLISECONDS)
        }.getOrNull()
    }
}
