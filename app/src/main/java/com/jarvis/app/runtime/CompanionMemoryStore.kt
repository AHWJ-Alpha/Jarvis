package com.jarvis.app.runtime

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class CompanionMemoryCard(
    val id: String = UUID.randomUUID().toString(),
    val workspace: String = "*",
    val category: String = "fact",
    val content: String,
    val keywords: List<String> = emptyList(),
    val importance: Int = 3,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("workspace", workspace)
        .put("category", category)
        .put("content", content)
        .put("keywords", JSONArray(keywords))
        .put("importance", importance.coerceIn(1, 5))
        .put("createdAt", createdAt)
        .put("updatedAt", updatedAt)

    companion object {
        val VALID_CATEGORIES = setOf("preference", "habit", "promise", "episode", "fact")

        fun normalizeCategory(raw: String?): String {
            val clean = raw?.trim()?.lowercase().orEmpty()
            return if (clean in VALID_CATEGORIES) clean else "fact"
        }

        fun fromJson(json: JSONObject): CompanionMemoryCard? {
            val text = json.optString("content").trim()
            if (text.isEmpty()) return null
            val kwArray = json.optJSONArray("keywords") ?: JSONArray()
            val kws = (0 until kwArray.length())
                .mapNotNull { kwArray.optString(it)?.trim()?.takeIf { s -> s.isNotEmpty() } }
            return CompanionMemoryCard(
                id = json.optString("id").ifBlank { UUID.randomUUID().toString() },
                workspace = json.optString("workspace", "*").ifBlank { "*" },
                category = normalizeCategory(json.optString("category", "fact")),
                content = text,
                keywords = kws,
                importance = json.optInt("importance", 3).coerceIn(1, 5),
                createdAt = json.optLong("createdAt", System.currentTimeMillis()),
                updatedAt = json.optLong("updatedAt", System.currentTimeMillis())
            )
        }
    }
}

/**
 * 角色/伴侣长期记忆存储与预算召回引擎：
 * - 保存主人的喜好(preference)、手机使用习惯(habit)、约定(promise)、共同经历/互动事件(episode)与事实(fact)。
 * - 支持按工作区隔离或全局共享("*")。
 * - 每次对话/心跳按「关键词命中 + 重要度 + 时间新鲜度」在字符预算内召回最相关的记忆注入上下文。
 */
class CompanionMemoryStore(private val rootDir: File) {
    private val file = File(rootDir, "jarvis/companion-memory.json")

    fun remember(
        content: String,
        category: String = "fact",
        keywords: List<String> = emptyList(),
        importance: Int = 3,
        workspace: String = "*",
        id: String? = null
    ): CompanionMemoryCard = synchronized(lock) {
        val cleanContent = content.trim().take(600)
        require(cleanContent.isNotEmpty()) { "记忆内容不能为空" }
        val normCategory = CompanionMemoryCard.normalizeCategory(category)
        val normWorkspace = workspace.trim().ifBlank { "*" }
        val normKeywords = (keywords.map { it.trim() }.filter { it.isNotEmpty() } + extractKeywords(cleanContent))
            .distinct()
            .take(16)
        val now = System.currentTimeMillis()
        val cards = readAll().toMutableList()

        val existingIndex = cards.indexOfFirst {
            (id != null && it.id == id) ||
                (it.workspace == normWorkspace && it.category == normCategory &&
                    it.content.equals(cleanContent, ignoreCase = true))
        }
        val saved = if (existingIndex >= 0) {
            val old = cards[existingIndex]
            old.copy(
                content = cleanContent,
                category = normCategory,
                keywords = (old.keywords + normKeywords).distinct().take(16),
                importance = maxOf(old.importance, importance.coerceIn(1, 5)),
                updatedAt = now
            ).also { cards[existingIndex] = it }
        } else {
            CompanionMemoryCard(
                id = id?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString(),
                workspace = normWorkspace,
                category = normCategory,
                content = cleanContent,
                keywords = normKeywords,
                importance = importance.coerceIn(1, 5),
                createdAt = now,
                updatedAt = now
            ).also { cards.add(0, it) }
        }
        writeAll(prune(cards))
        saved
    }

    fun forget(id: String): Boolean = synchronized(lock) {
        val cleanId = id.trim()
        if (cleanId.isEmpty()) return false
        val old = readAll()
        val next = old.filterNot { it.id == cleanId }
        if (next.size == old.size) return false
        writeAll(next)
        true
    }

    fun list(workspace: String = "*", category: String? = null, limit: Int = 50): List<CompanionMemoryCard> = synchronized(lock) {
        val normWorkspace = workspace.trim().ifBlank { "*" }
        val normCat = category?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        readAll()
            .filter { (normWorkspace == "*" || it.workspace == "*" || it.workspace == normWorkspace) }
            .filter { normCat == null || it.category == normCat }
            .sortedWith(compareByDescending<CompanionMemoryCard> { it.importance }.thenByDescending { it.updatedAt })
            .take(limit.coerceIn(1, MAX_CARDS))
    }

    /**
     * 按查询词、重要度与时间新鲜度召回记忆。
     */
    fun recall(
        query: String,
        workspace: String = "*",
        category: String? = null,
        limit: Int = 12
    ): List<CompanionMemoryCard> = synchronized(lock) {
        val candidates = list(workspace = workspace, category = category, limit = MAX_CARDS)
        if (candidates.isEmpty()) return emptyList()
        val queryLower = query.trim().lowercase()
        val queryTokens = extractKeywords(queryLower)
        val now = System.currentTimeMillis()
        candidates
            .map { card -> card to scoreCard(card, queryLower, queryTokens, now) }
            .sortedByDescending { it.second }
            .take(limit.coerceIn(1, 50))
            .map { it.first }
    }

    /**
     * 构建按字符预算裁剪的系统提示词记忆块，供对话、悬浮窗、自动化和主动心跳统一注入。
     */
    fun buildRecallBlock(
        workspace: String,
        currentPrompt: String,
        maxChars: Int = 2200,
        maxItems: Int = 12,
        memoryMode: String = "all",
        selectedMemoryIds: List<String> = emptyList()
    ): String {
        val normMode = ChatSession.normalizeMemoryMode(memoryMode)
        if (normMode == "none") {
            return ""
        }
        val recalled = if (normMode == "selected") {
            val wanted = selectedMemoryIds.toSet()
            if (wanted.isEmpty()) return ""
            synchronized(lock) {
                readAll()
                    .filter { it.id in wanted }
                    .sortedWith(compareByDescending<CompanionMemoryCard> { it.importance }.thenByDescending { it.updatedAt })
                    .take(maxItems)
            }
        } else {
            recall(query = currentPrompt, workspace = workspace, limit = maxItems)
        }
        if (recalled.isEmpty()) {
            if (normMode == "selected") return ""
            return "【长期记忆与共同经历】\n暂无已记录的长期记忆。当你在对话或互动中了解到用户的喜好、习惯、重要约定或发生有趣互动时，可主动调用 jarvis_companion_memory(action='remember') 记录下来。"
        }
        val headerTitle = if (normMode == "selected") {
            "【本对话指定继承的长期记忆（共 ${recalled.size} 条）】"
        } else {
            "【长期记忆与共同经历（按相关性与重要度召回）】"
        }
        return buildString {
            appendLine(headerTitle)
            var usedChars = 0
            for (card in recalled) {
                val label = categoryLabel(card.category)
                val line = "- [$label|重要度${card.importance}] ${card.content}"
                if (usedChars + line.length > maxChars && usedChars > 0) break
                appendLine(line)
                usedChars += line.length + 1
            }
            append("（可通过 jarvis_companion_memory 工具随时新增 remember、检索 recall 或删除 forget 记忆）")
        }
    }

    /**
     * 将一段聊天/角色模拟对话记录精缩为一条高质量长期记忆卡片：
     * 优先调用主模型提取关键剧情、关系进展、偏好与约定；离线或失败时自动回退为确定性精缩，确保 100% 可用。
     */
    fun distillMessagesToMemory(
        context: Context,
        messages: List<ChatMessage>,
        sessionTitle: String = "",
        workspace: String = "*"
    ): CompanionMemoryCard {
        val valid = messages.filter { it.content.isNotBlank() }.takeLast(36)
        require(valid.isNotEmpty()) { "当前对话暂无可精缩的聊天记录" }
        val transcript = valid.joinToString("\n") { m ->
            val roleLabel = if (m.role == ChatMessageRole.USER) "用户" else "助手"
            "$roleLabel: ${m.content.trim().take(260)}"
        }.take(4200)

        val distilled = distillWithMainModel(context, transcript, sessionTitle)
        val rawCategory = distilled?.category ?: "episode"
        val rawImportance = distilled?.importance ?: 4
        val rawKeywords = distilled?.keywords ?: emptyList()
        val rawContent = distilled?.content ?: run {
            val titlePrefix = sessionTitle.trim().takeIf { it.isNotBlank() && it != "新对话" }?.let { "「$it」" }.orEmpty()
            val highlights = (valid.take(2) + valid.takeLast(4)).distinctBy { it.id }.joinToString("；") { m ->
                val who = if (m.role == ChatMessageRole.USER) "主人说" else "我回应"
                "$who「${m.content.trim().replace('\n', ' ').take(48)}」"
            }
            ("${titlePrefix}对话精缩记忆：$highlights").take(320)
        }

        // 先写入，再自动把同类型记忆浓缩合并为一块高密度卷宗（避免同类型碎片越堆越多）
        val saved = remember(
            content = rawContent,
            category = rawCategory,
            keywords = rawKeywords,
            importance = rawImportance,
            workspace = workspace
        )
        val consolidated = consolidateByCategory(context, targetCategory = rawCategory)
        return consolidated.firstOrNull { it.category == rawCategory } ?: saved
    }

    /**
     * 将大量同类型（喜好 / 习惯 / 约定 / 剧情 / 事实）的零散记忆浓缩合并为每个类型一块高密度「记忆卷宗」：
     * - 同一 category 下存在 ≥2 条记忆时，调用主模型（离线时降级确定性去重拼接）浓缩成 1 条 ≤420 字的精炼总块，
     *   替代原先的零散多条，既省上下文又方便按主题勾选继承。
     */
    fun consolidateByCategory(
        context: Context?,
        targetCategory: String? = null
    ): List<CompanionMemoryCard> {
        val snapshot = synchronized(lock) { readAll() }
        if (snapshot.isEmpty()) return emptyList()
        val normTarget = targetCategory?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val grouped = snapshot.groupBy { it.category }
        val mergedList = mutableListOf<CompanionMemoryCard>()
        var changed = false

        for ((cat, group) in grouped) {
            if (group.size <= 1 || (normTarget != null && cat != normTarget)) {
                mergedList += group
                continue
            }
            changed = true
            val combinedSource = group.joinToString("\n") { "- ${it.content}" }
            val condensedText = (if (context != null) condenseCategoryWithModel(context, cat, combinedSource) else null)
                ?: group.map { it.content.trim() }.distinct().joinToString("；").take(420)
            val allKeywords = (group.flatMap { it.keywords } + extractKeywords(condensedText)).distinct().take(20)
            val maxImp = group.maxOf { it.importance }.coerceIn(1, 5)
            val primaryId = group.first().id
            mergedList += CompanionMemoryCard(
                id = primaryId,
                workspace = "*",
                category = cat,
                content = condensedText.take(480),
                keywords = allKeywords,
                importance = maxImp,
                createdAt = group.minOf { it.createdAt },
                updatedAt = System.currentTimeMillis()
            )
        }

        if (changed) {
            synchronized(lock) {
                writeAll(prune(mergedList.sortedWith(compareByDescending<CompanionMemoryCard> { it.importance }.thenByDescending { it.updatedAt })))
            }
        }
        return list(workspace = "*", limit = MAX_CARDS)
    }

    private fun condenseCategoryWithModel(context: Context, category: String, itemsText: String): String? {
        val prefs = context.getSharedPreferences("jarvis_config", Context.MODE_PRIVATE)
        val choice = ModelFallback.main(
            prefs.getString("modelName", "").orEmpty(),
            prefs.getString("modelBaseUrl", "").orEmpty(),
            prefs.getString("modelApiKey", "").orEmpty()
        )
        if (choice !is ModelChoice.Ready) return null
        val target = choice.target
        val catLabel = categoryLabel(category)
        val prompt = buildString {
            appendLine("请把下面多条同属于【$catLabel】分类的长期记忆，去重并高度浓缩合并成 **一段** ≤360 字的高密度中文记忆卷宗（不要标题、不要 markdown、不要丢掉关键人物/号码/约定/剧情细节）：")
            appendLine(itemsText.take(3600))
        }
        val reqBody = JSONObject()
            .put("model", target.model)
            .put("stream", false)
            .put("max_tokens", 360)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))

        return runCatching {
            val conn = (java.net.URL(target.baseUrl.trimEnd('/') + "/chat/completions").openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 8_000
                readTimeout = 25_000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                if (target.apiKey.isNotBlank()) setRequestProperty("Authorization", "Bearer ${target.apiKey}")
            }
            try {
                java.io.OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(reqBody.toString()) }
                if (conn.responseCode !in 200..299) return@runCatching null
                val raw = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                JSONObject(raw).optJSONArray("choices")?.optJSONObject(0)
                    ?.optJSONObject("message")?.optString("content")?.trim()
                    ?.takeIf { it.isNotBlank() }?.take(460)
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    private data class DistilledDraft(
        val content: String,
        val category: String,
        val importance: Int,
        val keywords: List<String>
    )

    private fun distillWithMainModel(context: Context, transcript: String, sessionTitle: String): DistilledDraft? {
        val prefs = context.getSharedPreferences("jarvis_config", Context.MODE_PRIVATE)
        val choice = ModelFallback.main(
            prefs.getString("modelName", "").orEmpty(),
            prefs.getString("modelBaseUrl", "").orEmpty(),
            prefs.getString("modelApiKey", "").orEmpty()
        )
        if (choice !is ModelChoice.Ready) return null
        val target = choice.target

        val prompt = buildString {
            appendLine("请将下面这段聊天/角色模拟对话记录精缩成一条高信息密度的长期记忆 JSON（不要输出 markdown 代码块）：")
            appendLine("""{"category":"episode|preference|promise|habit|fact","importance":4,"content":"≤260字，精炼保留主人的偏好、你们共同经历的剧情/互动氛围、约定、称呼与重要事实","keywords":["关键词1","关键词2","关键词3"]}""")
            if (sessionTitle.isNotBlank() && sessionTitle != "新对话") {
                appendLine("对话标题：$sessionTitle")
            }
            appendLine("\n【对话记录】")
            appendLine(transcript)
        }
        val reqBody = JSONObject()
            .put("model", target.model)
            .put("stream", false)
            .put("max_tokens", 320)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))

        return runCatching {
            val conn = (java.net.URL(target.baseUrl.trimEnd('/') + "/chat/completions").openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 8_000
                readTimeout = 25_000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                if (target.apiKey.isNotBlank()) setRequestProperty("Authorization", "Bearer ${target.apiKey}")
            }
            try {
                java.io.OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(reqBody.toString()) }
                if (conn.responseCode !in 200..299) return@runCatching null
                val raw = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val text = JSONObject(raw).optJSONArray("choices")?.optJSONObject(0)
                    ?.optJSONObject("message")?.optString("content").orEmpty().trim()
                val s = text.indexOf('{')
                val e = text.lastIndexOf('}')
                if (s < 0 || e <= s) return@runCatching null
                val obj = JSONObject(text.substring(s, e + 1))
                val content = obj.optString("content").trim()
                if (content.isBlank()) return@runCatching null
                val kwArr = obj.optJSONArray("keywords") ?: JSONArray()
                val kws = (0 until kwArr.length()).mapNotNull { kwArr.optString(it)?.trim()?.takeIf { k -> k.isNotEmpty() } }
                DistilledDraft(
                    content = content.take(360),
                    category = CompanionMemoryCard.normalizeCategory(obj.optString("category", "episode")),
                    importance = obj.optInt("importance", 4).coerceIn(1, 5),
                    keywords = kws
                )
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    /**
     * 从用户的自然语言输入中自动捕捉显式偏好/记忆指令（如“记住我喜欢…”“我讨厌…”“以后不要…”）。
     */
    fun autoCaptureFromUserPrompt(prompt: String, workspace: String = "*"): CompanionMemoryCard? {
        val clean = prompt.trim()
        if (clean.length !in 4..300) return null
        val matched = AUTO_CAPTURE_PATTERNS.firstOrNull { it.second.containsMatchIn(clean) } ?: return null
        val (category, _, importance) = matched
        return runCatching {
            remember(
                content = clean,
                category = category,
                importance = importance,
                workspace = workspace
            )
        }.getOrNull()
    }

    /**
     * 执行来自 DeviceCapabilityBridge / OpenClaw 插件的 companion.memory 工具请求。
     */
    fun executeCapability(arguments: JSONObject): CapabilityResult {
        val action = arguments.optString("action", "recall").trim().lowercase()
        val workspace = arguments.optString("workspace", "*").trim().ifBlank { "*" }
        return when (action) {
            "remember", "save" -> {
                val content = arguments.optString("content").trim()
                if (content.isBlank()) return CapabilityResult(false, "remember 需要提供非空的 content 字段")
                val category = arguments.optString("category", "fact")
                val importance = arguments.optInt("importance", 3).coerceIn(1, 5)
                val kwArray = arguments.optJSONArray("keywords") ?: JSONArray()
                val keywords = (0 until kwArray.length()).mapNotNull { kwArray.optString(it)?.trim()?.takeIf { s -> s.isNotEmpty() } }
                val card = remember(
                    content = content,
                    category = category,
                    keywords = keywords,
                    importance = importance,
                    workspace = workspace,
                    id = arguments.optString("id").takeIf { it.isNotBlank() }
                )
                CapabilityResult(true, "已记入长期记忆（${categoryLabel(card.category)}）：${card.content.take(80)}", card.toJson())
            }
            "recall", "find" -> {
                val query = arguments.optString("query", "")
                val category = arguments.optString("category").takeIf { it.isNotBlank() }
                val limit = arguments.optInt("limit", 12).coerceIn(1, 30)
                val cards = recall(query = query, workspace = workspace, category = category, limit = limit)
                val array = JSONArray().also { arr -> cards.forEach { arr.put(it.toJson()) } }
                CapabilityResult(true, "已召回 ${cards.size} 条相关记忆", JSONObject().put("memories", array))
            }
            "list" -> {
                val category = arguments.optString("category").takeIf { it.isNotBlank() }
                val limit = arguments.optInt("limit", 25).coerceIn(1, 50)
                val cards = list(workspace = workspace, category = category, limit = limit)
                val array = JSONArray().also { arr -> cards.forEach { arr.put(it.toJson()) } }
                CapabilityResult(true, "当前共有 ${cards.size} 条记忆", JSONObject().put("memories", array))
            }
            "forget", "delete" -> {
                val id = arguments.optString("id").trim()
                if (id.isBlank()) return CapabilityResult(false, "forget 需要提供记忆 id")
                val removed = forget(id)
                CapabilityResult(removed, if (removed) "已遗忘指定记忆 $id" else "未找到记忆 $id")
            }
            else -> CapabilityResult(false, "未知的 companion.memory action：$action")
        }
    }

    private fun scoreCard(
        card: CompanionMemoryCard,
        queryLower: String,
        queryTokens: List<String>,
        nowMs: Long
    ): Double {
        var score = card.importance * 2.0
        val contentLower = card.content.lowercase()
        if (queryLower.isNotBlank()) {
            if (contentLower.contains(queryLower)) score += 6.0
            for (kw in card.keywords) {
                val kwLower = kw.lowercase()
                if (kwLower.isNotBlank() && queryLower.contains(kwLower)) score += 3.5
            }
            for (token in queryTokens) {
                if (contentLower.contains(token)) score += 2.0
            }
        }
        val ageHours = ((nowMs - card.updatedAt).coerceAtLeast(0L)) / 3_600_000.0
        val recencyBoost = when {
            ageHours < 1.0 -> 3.0
            ageHours < 24.0 -> 2.0
            ageHours < 24.0 * 7 -> 1.0
            else -> 0.0
        }
        if (card.category == "episode" && ageHours < 12.0) score += 1.5
        return score + recencyBoost
    }

    private fun prune(cards: List<CompanionMemoryCard>): List<CompanionMemoryCard> {
        if (cards.size <= MAX_CARDS) return cards
        return cards
            .sortedWith(compareByDescending<CompanionMemoryCard> { it.importance }.thenByDescending { it.updatedAt })
            .take(MAX_CARDS)
    }

    private fun readAll(): List<CompanionMemoryCard> {
        if (!file.isFile) return emptyList()
        return runCatching {
            val root = JSONObject(file.readText())
            val array = root.optJSONArray("memories") ?: JSONArray()
            (0 until array.length()).mapNotNull { array.optJSONObject(it)?.let(CompanionMemoryCard::fromJson) }
        }.getOrDefault(emptyList())
    }

    private fun writeAll(cards: List<CompanionMemoryCard>) {
        file.parentFile?.mkdirs()
        val root = JSONObject()
            .put("version", 1)
            .put("memories", JSONArray().also { arr -> cards.forEach { arr.put(it.toJson()) } })
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(root.toString(2))
        if (!tmp.renameTo(file)) {
            file.writeText(root.toString(2))
            tmp.delete()
        }
    }

    companion object {
        private val lock = Any()
        private const val MAX_CARDS = 200

        fun at(filesDir: File): CompanionMemoryStore = CompanionMemoryStore(filesDir)

        fun at(context: Context): CompanionMemoryStore = CompanionMemoryStore(context.filesDir)

        fun categoryLabel(category: String): String = when (category.lowercase()) {
            "preference" -> "喜好/雷点"
            "habit" -> "日常习惯"
            "promise" -> "约定/待办"
            "episode" -> "共同经历"
            else -> "重要事实"
        }

        fun extractKeywords(text: String): List<String> {
            val lower = text.lowercase()
            val tokens = Regex("[\\p{IsHan}]{2,6}|[a-z0-9_]{2,20}")
                .findAll(lower)
                .map { it.value }
                .filterNot { it in STOP_WORDS }
                .distinct()
                .toList()
            return tokens.take(12)
        }

        private val STOP_WORDS = setOf(
            "的", "了", "是", "在", "我", "你", "他", "她", "它", "我们", "你们", "这个", "那个",
            "一下", "可以", "帮我", "现在", "今天", "时候", "什么", "怎么", "如果", "因为", "所以"
        )

        private val AUTO_CAPTURE_PATTERNS: List<Triple<String, Regex, Int>> = listOf(
            Triple("preference", Regex("(?:记住|记一下|你要记住).+"), 5),
            Triple("preference", Regex("我(?:最喜欢|特别喜欢|平时喜欢|最讨厌|不喜欢|很讨厌).+"), 4),
            Triple("promise", Regex("以后(?:每次|都要|不要|不准|记得).+"), 4),
            Triple("fact", Regex("我的(?:生日|名字|称呼|工作|专业|作息).+"), 4)
        )
    }
}
