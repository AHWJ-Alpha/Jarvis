package com.jarvis.app.runtime

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 三层分层聊天上下文记忆库（按 应用 + 群聊/联系人 独立隔离持久化，上下文占用恒定 O(1) ≈ 600~800 tokens）：
 *
 * - Tier 1 实时短窗（recentMessages）：保留最近 14 条增量去重后的原始消息，支撑“没@我但顺着上文追问”的语义承接。
 * - Tier 2 滚动压缩摘要（rollingSummary）：每累积超过 22 条，将最早 10 条异步/同步折叠进 ≤360 字的长期摘要（话题、人物关系、自己说过的观点/承诺）。
 * - Tier 3 长期事件归档（episodes，本地最多保留 200 条）：每次决策仅按当前最新消息的关键词重叠度（本地零耗时检索）召回 Top-3 相关历史片段，绝不把全量记录塞进 Prompt。
 */
class ChatContextMemoryStore private constructor(private val rootDir: File) {

    data class ChatEntry(
        val ts: Long,
        val isSelf: Boolean,
        val text: String
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("ts", ts)
            .put("isSelf", isSelf)
            .put("text", text)

        companion object {
            fun fromJson(obj: JSONObject): ChatEntry = ChatEntry(
                ts = obj.optLong("ts", System.currentTimeMillis()),
                isSelf = obj.optBoolean("isSelf", false),
                text = obj.optString("text", "")
            )
        }
    }

    data class Episode(
        val ts: Long,
        val summary: String,
        val keywords: List<String>
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("ts", ts)
            .put("summary", summary)
            .put("keywords", JSONArray(keywords))

        companion object {
            fun fromJson(obj: JSONObject): Episode {
                val kwArr = obj.optJSONArray("keywords") ?: JSONArray()
                val kws = buildList {
                    for (i in 0 until kwArr.length()) {
                        val s = kwArr.optString(i).trim()
                        if (s.isNotEmpty()) add(s)
                    }
                }
                return Episode(
                    ts = obj.optLong("ts", System.currentTimeMillis()),
                    summary = obj.optString("summary", ""),
                    keywords = kws
                )
            }
        }
    }

    data class ChannelMemory(
        val channelKey: String,
        var rollingSummary: String = "",
        val recentMessages: MutableList<ChatEntry> = mutableListOf(),
        val episodes: MutableList<Episode> = mutableListOf(),
        val seenLineHashes: ArrayDeque<String> = ArrayDeque()
    )

    data class IngestResult(
        val newLines: List<String>,
        val memory: ChannelMemory
    )

    companion object {
        private const val RECENT_WINDOW_KEEP = 14
        private const val COMPRESS_TRIGGER_SIZE = 22
        private const val COMPRESS_BATCH_SIZE = 10
        private const val MAX_SUMMARY_CHARS = 360
        private const val MAX_EPISODES = 200
        private const val MAX_SEEN_HASHES = 120

        private val lock = Any()

        fun at(context: Context): ChatContextMemoryStore =
            ChatContextMemoryStore(File(context.applicationContext.filesDir, "jarvis/chat-memory").apply { mkdirs() })

        internal fun atDir(dir: File): ChatContextMemoryStore =
            ChatContextMemoryStore(dir.apply { mkdirs() })

        fun channelKey(packageName: String, target: String): String {
            val raw = "${packageName.trim().lowercase()}::${target.trim().lowercase().ifBlank { "default" }}"
            val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }
    }

    private fun fileFor(channelKey: String): File = File(rootDir, "$channelKey.json")

    fun load(channelKey: String): ChannelMemory = synchronized(lock) {
        val f = fileFor(channelKey)
        if (!f.isFile) return ChannelMemory(channelKey)
        return runCatching {
            val root = JSONObject(f.readText())
            val mem = ChannelMemory(
                channelKey = channelKey,
                rollingSummary = root.optString("rollingSummary", "")
            )
            val rec = root.optJSONArray("recentMessages") ?: JSONArray()
            for (i in 0 until rec.length()) {
                rec.optJSONObject(i)?.let { mem.recentMessages += ChatEntry.fromJson(it) }
            }
            val eps = root.optJSONArray("episodes") ?: JSONArray()
            for (i in 0 until eps.length()) {
                eps.optJSONObject(i)?.let { mem.episodes += Episode.fromJson(it) }
            }
            val seen = root.optJSONArray("seenLineHashes") ?: JSONArray()
            for (i in 0 until seen.length()) {
                val h = seen.optString(i)
                if (h.isNotBlank()) mem.seenLineHashes.addLast(h)
            }
            mem
        }.getOrElse { ChannelMemory(channelKey) }
    }

    private fun save(mem: ChannelMemory) = synchronized(lock) {
        runCatching {
            val root = JSONObject()
                .put("channelKey", mem.channelKey)
                .put("rollingSummary", mem.rollingSummary)
                .put("recentMessages", JSONArray().apply { mem.recentMessages.forEach { put(it.toJson()) } })
                .put("episodes", JSONArray().apply { mem.episodes.forEach { put(it.toJson()) } })
                .put("seenLineHashes", JSONArray().apply { mem.seenLineHashes.forEach { put(it) } })
            val target = fileFor(mem.channelKey)
            val tmp = File(rootDir, "${mem.channelKey}.tmp")
            tmp.writeText(root.toString(2))
            if (!tmp.renameTo(target)) {
                target.writeText(root.toString(2))
                tmp.delete()
            }
        }
    }

    /**
     * 将本轮 OCR 提取的聊天行做增量去重入库，返回真正新出现的消息行；
     * 若短窗超过阈值，自动把最旧一批折叠进滚动摘要 + 长期事件归档。
     */
    fun ingestOcrLines(
        context: Context?,
        channelKey: String,
        ocrLines: List<String>
    ): IngestResult {
        val mem = load(channelKey)
        val now = System.currentTimeMillis()
        val added = mutableListOf<String>()

        for (raw in ocrLines) {
            val line = raw.trim()
            if (line.length < 2) continue
            if (isUiNoiseLine(line)) continue
            val h = shortHash(line)
            if (mem.seenLineHashes.contains(h)) continue
            mem.seenLineHashes.addLast(h)
            while (mem.seenLineHashes.size > MAX_SEEN_HASHES) mem.seenLineHashes.removeFirst()
            mem.recentMessages += ChatEntry(ts = now, isSelf = false, text = line.take(240))
            added += line.take(240)
        }

        if (mem.recentMessages.size >= COMPRESS_TRIGGER_SIZE) {
            compressOldestBatch(context, mem)
        }
        if (added.isNotEmpty()) {
            save(mem)
        }
        return IngestResult(added, mem)
    }

    /** 记录自己刚发出的回复，既防止自回声，也让后续多轮追问有完整上下文。 */
    fun recordSelfReply(channelKey: String, replyText: String) {
        val clean = replyText.trim()
        if (clean.isEmpty()) return
        val mem = load(channelKey)
        val h = shortHash(clean)
        if (!mem.seenLineHashes.contains(h)) {
            mem.seenLineHashes.addLast(h)
            while (mem.seenLineHashes.size > MAX_SEEN_HASHES) mem.seenLineHashes.removeFirst()
        }
        mem.recentMessages += ChatEntry(ts = System.currentTimeMillis(), isSelf = true, text = clean.take(240))
        while (mem.recentMessages.size > COMPRESS_TRIGGER_SIZE + 4) {
            mem.recentMessages.removeAt(0)
        }
        save(mem)
    }

    /**
     * 构建恒定 O(1) 体积的三层上下文 Prompt 片段（总计约 600~800 tokens，绝不随聊天记录增长爆炸）。
     */
    fun buildPromptContext(mem: ChannelMemory, latestNewLines: List<String>): String = buildString {
        val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        if (mem.rollingSummary.isNotBlank()) {
            appendLine("【长期聊天滚动摘要（压缩记忆）】")
            appendLine(mem.rollingSummary.take(MAX_SUMMARY_CHARS))
            appendLine()
        }

        val queryText = (latestNewLines.takeLast(3) + mem.recentMessages.takeLast(2).map { it.text }).joinToString(" ")
        val recalled = recallTopEpisodes(mem.episodes, queryText, topK = 3)
        if (recalled.isNotEmpty()) {
            appendLine("【相关历史回忆（按当前话题自动召回 Top-${recalled.size}）】")
            val dateFmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
            recalled.forEach { ep ->
                appendLine("- (${dateFmt.format(Date(ep.ts))}) ${ep.summary.take(100)}")
            }
            appendLine()
        }

        val window = mem.recentMessages.takeLast(RECENT_WINDOW_KEEP)
        if (window.isNotEmpty()) {
            appendLine("【最近对话上下文（共 ${window.size} 条，按时间从早到晚）】")
            window.forEach { entry ->
                val tag = if (entry.isSelf) "我(已回复)" else "群/对方"
                appendLine("[${timeFmt.format(Date(entry.ts))}] $tag: ${entry.text}")
            }
            appendLine()
        }

        if (latestNewLines.isNotEmpty()) {
            appendLine("【本轮刚刚新出现的消息】")
            latestNewLines.takeLast(6).forEach { appendLine("+ $it") }
        }
    }.trim()

    fun statsJson(channelKey: String): JSONObject {
        val mem = load(channelKey)
        return JSONObject()
            .put("shortTermCount", mem.recentMessages.size)
            .put("summaryChars", mem.rollingSummary.length)
            .put("archiveEpisodes", mem.episodes.size)
    }

    private fun compressOldestBatch(context: Context?, mem: ChannelMemory) {
        if (mem.recentMessages.size < COMPRESS_BATCH_SIZE) return
        val batch = mem.recentMessages.take(COMPRESS_BATCH_SIZE)
        repeat(COMPRESS_BATCH_SIZE) { mem.recentMessages.removeAt(0) }

        val batchText = batch.joinToString("\n") { entry ->
            (if (entry.isSelf) "我: " else "他人: ") + entry.text
        }
        val llmCompressed = if (context != null) summarizeWithMainModel(context, mem.rollingSummary, batchText) else null
        val prioritized = (batch.filter { it.isSelf } + batch.take(2) + batch.takeLast(2)).distinctBy { it.text }
        val fallbackEpisode = prioritized.joinToString("；") { it.text.take(44) }.take(140)

        if (llmCompressed != null) {
            mem.rollingSummary = llmCompressed.first.take(MAX_SUMMARY_CHARS)
            val epText = llmCompressed.second.ifBlank { fallbackEpisode }.take(140)
            appendEpisode(mem, epText, extractKeywords(epText + " " + batchText))
        } else {
            // 离线/失败时采用确定性压缩兜底，优先保留自己回复与批次首尾要点
            val merged = (mem.rollingSummary + "\n" + fallbackEpisode).trim()
            mem.rollingSummary = merged.takeLast(MAX_SUMMARY_CHARS)
            appendEpisode(mem, fallbackEpisode, extractKeywords(fallbackEpisode + " " + batchText))
        }
    }

    private fun appendEpisode(mem: ChannelMemory, summary: String, keywords: List<String>) {
        if (summary.isBlank()) return
        mem.episodes += Episode(ts = System.currentTimeMillis(), summary = summary, keywords = keywords.take(32))
        while (mem.episodes.size > MAX_EPISODES) {
            mem.episodes.removeAt(0)
        }
    }

    private fun summarizeWithMainModel(
        context: Context,
        oldSummary: String,
        batchText: String
    ): Pair<String, String>? {
        val prefs = context.getSharedPreferences("jarvis_config", Context.MODE_PRIVATE)
        val choice = ModelFallback.main(
            prefs.getString("modelName", "").orEmpty(),
            prefs.getString("modelBaseUrl", "").orEmpty(),
            prefs.getString("modelApiKey", "").orEmpty()
        )
        if (choice !is ModelChoice.Ready) return null
        val target = choice.target

        val prompt = buildString {
            appendLine("请把【已有长期摘要】和【新增聊天片段】压缩合并为两段极简 JSON（不要 markdown 代码块）：")
            appendLine("""{"rolling_summary":"≤280字，保留关键话题、人物关系、约定、自己表达过的观点与未完结上下文","episode":"≤90字，概括本批新增片段的核心事件与关键词"}""")
            if (oldSummary.isNotBlank()) appendLine("\n【已有长期摘要】\n$oldSummary")
            appendLine("\n【新增聊天片段】\n$batchText")
        }

        val body = JSONObject()
            .put("model", target.model)
            .put("stream", false)
            .put("max_tokens", 280)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))

        return runCatching {
            val conn = (URL(target.baseUrl.trimEnd('/') + "/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 6_000
                readTimeout = 18_000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                if (target.apiKey.isNotBlank()) setRequestProperty("Authorization", "Bearer ${target.apiKey}")
            }
            try {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
                if (conn.responseCode !in 200..299) return@runCatching null
                val raw = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val content = JSONObject(raw).optJSONArray("choices")?.optJSONObject(0)
                    ?.optJSONObject("message")?.optString("content").orEmpty().trim()
                val s = content.indexOf('{')
                val e = content.lastIndexOf('}')
                if (s >= 0 && e > s) {
                    val obj = JSONObject(content.substring(s, e + 1))
                    val rs = obj.optString("rolling_summary").trim()
                    val ep = obj.optString("episode").trim()
                    if (rs.isNotBlank()) rs to ep else null
                } else null
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    private fun recallTopEpisodes(episodes: List<Episode>, query: String, topK: Int): List<Episode> {
        if (episodes.isEmpty() || query.isBlank()) return emptyList()
        val queryTokens = extractKeywords(query).toSet()
        if (queryTokens.isEmpty()) return emptyList()
        return episodes
            .mapNotNull { ep ->
                val overlap = ep.keywords.count { it in queryTokens } +
                    queryTokens.count { it.length >= 2 && ep.summary.contains(it, ignoreCase = true) }
                if (overlap > 0) ep to overlap else null
            }
            .sortedWith(compareByDescending<Pair<Episode, Int>> { it.second }.thenByDescending { it.first.ts })
            .take(topK)
            .map { it.first }
    }

    private fun extractKeywords(text: String): List<String> {
        val tokens = LinkedHashSet<String>()
        // 英文/数字词
        Regex("[A-Za-z0-9_]{2,20}").findAll(text.lowercase()).forEach { tokens += it.value }
        // 中文 2-gram（无需分词库即可高质量召回中文话题词）
        Regex("[\\u4e00-\\u9fa5]{2,}").findAll(text).forEach { m ->
            val seg = m.value
            if (seg.length <= 4) {
                tokens += seg
            } else {
                for (i in 0 until (seg.length - 1).coerceAtMost(24)) {
                    tokens += seg.substring(i, i + 2)
                }
            }
        }
        return tokens.take(36)
    }

    private fun isUiNoiseLine(line: String): Boolean {
        val exact = setOf("发送", "说点什么", "发消息", "按住说话", "语音", "表情", "更多", "返回", "搜索", "消息", "联系人", "动态", "频道")
        if (line in exact) return true
        if (Regex("^\\d{1,2}:\\d{2}$").matches(line)) return true
        return false
    }

    private fun shortHash(text: String): String {
        val normalized = text.replace(Regex("\\s+"), "").lowercase()
        val digest = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8))
        return digest.take(6).joinToString("") { "%02x".format(it) }
    }
}
