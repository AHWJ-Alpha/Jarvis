package com.jarvis.app.runtime

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Jarvis 手机全能技能宝典 & AI 自创玩法库管理器（`skill.handbook` / `jarvis_skill_handbook`）：
 * 1. 内置完整的《Jarvis 手机全能掌控与玩法创新宝典》（assets/jarvis_skill_handbook.md），按章节按需检索，极省 Token；
 * 2. 支持 AI 自己摸索、组合工具后，通过 `learn_skill` 永久沉淀独创的新玩法到 `files/jarvis/custom_skills.json`；
 * 3. 在系统提示词中自动注入已学会的自创玩法摘要，让 AI 越用越聪明、不断进化出新花样。
 */
class SkillHandbookManager(private val context: Context) {
    private val appContext = context.applicationContext
    private val jarvisDir = File(appContext.filesDir, "jarvis")
    private val handbookCopyFile = File(jarvisDir, "skill_handbook.md")
    private val customSkillsFile = File(jarvisDir, "custom_skills.json")

    private fun ensureBundledSkillsSeeded() {
        ensureBundledSkillsSeededAt(jarvisDir)
    }

    fun executeCapability(arguments: JSONObject): CapabilityResult {
        return when (val action = arguments.optString("action", "toc").trim().lowercase()) {
            "toc", "index" -> getTableOfContents()
            "read", "search" -> readHandbookSection(arguments)
            "learn_skill", "save_skill", "innovate" -> learnNewSkill(arguments)
            "list_learned", "list" -> listLearnedSkills()
            "forget_skill", "delete" -> forgetSkill(arguments)
            else -> CapabilityResult(false, "未知的 skill.handbook action：$action（支持 toc / read / learn_skill / list_learned / forget_skill）")
        }
    }

    private fun ensureHandbookText(): String {
        val bundled = runCatching {
            appContext.assets.open("jarvis_skill_handbook.md").bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrDefault("")
        if (bundled.isNotBlank()) {
            runCatching {
                handbookCopyFile.parentFile?.mkdirs()
                if (!handbookCopyFile.isFile || handbookCopyFile.readText() != bundled) {
                    handbookCopyFile.writeText(bundled)
                }
            }
            return bundled
        }
        return runCatching { if (handbookCopyFile.isFile) handbookCopyFile.readText() else "" }.getOrDefault("")
    }

    private fun parseChapters(markdown: String): List<Pair<String, String>> =
        Companion.parseChapters(markdown)

    fun getTableOfContents(): CapabilityResult {
        synchronized(lock) { ensureBundledSkillsSeeded() }
        val chapters = parseChapters(ensureHandbookText())
        val tocArr = JSONArray()
        chapters.forEachIndexed { idx, (title, _) ->
            tocArr.put(JSONObject().put("index", idx).put("title", title))
        }
        val learned = readLearnedArray()
        val summary = buildString {
            appendLine("📖《Jarvis 手机全能掌控与玩法创新宝典》目录（共 ${chapters.size} 章）：")
            chapters.forEachIndexed { idx, (title, _) -> appendLine("  $idx. $title") }
            if (learned.length() > 0) {
                appendLine("✨ 你已自主发明/沉淀的专属玩法（${learned.length()} 个）：")
                for (i in 0 until learned.length()) {
                    val item = learned.optJSONObject(i) ?: continue
                    appendLine("  • ${item.optString("name")}（触发：${item.optString("triggers")}）")
                }
            }
        }.trim()
        return CapabilityResult(
            true,
            summary,
            JSONObject()
                .put("chapters", tocArr)
                .put("learnedSkills", learned)
                .put("handbookPath", handbookCopyFile.absolutePath)
        )
    }

    private fun readHandbookSection(arguments: JSONObject): CapabilityResult {
        val query = arguments.optString("query", arguments.optString("chapter", "")).trim()
        val chapterIndex = arguments.optInt("index", -1)
        return readHandbookSectionFromMarkdown(ensureHandbookText(), query, chapterIndex)
    }

    private fun learnNewSkill(arguments: JSONObject): CapabilityResult = synchronized(lock) {
        val name = arguments.optString("name", "").trim()
        val steps = arguments.optString("steps", "").trim()
        if (name.isBlank() || steps.isBlank()) {
            return CapabilityResult(false, "learn_skill 需要提供玩法名称 name 和执行配方 steps")
        }
        val triggers = arguments.optString("triggers", "用户提出相关需求或合适互动时机").trim()
        val creativeTwist = arguments.optString("creativeTwist", "").trim()
        val toolsUsed = arguments.optJSONArray("toolsUsed") ?: JSONArray()

        val list = readLearnedArray()
        val id = UUID.randomUUID().toString().take(8)
        val entry = JSONObject()
            .put("id", id)
            .put("name", name.take(80))
            .put("triggers", triggers.take(200))
            .put("toolsUsed", toolsUsed)
            .put("steps", steps.take(1500))
            .put("creativeTwist", creativeTwist.take(300))
            .put("createdAt", System.currentTimeMillis())

        // 同名覆盖更新，保持技能库整洁
        val next = JSONArray()
        for (i in 0 until list.length()) {
            val old = list.optJSONObject(i) ?: continue
            if (!old.optString("name").equals(name, ignoreCase = true)) next.put(old)
        }
        next.put(entry)
        while (next.length() > 40) next.remove(0)
        writeLearnedArray(next)

        CapabilityResult(
            true,
            "✨ 已将你独创的新玩法「$name」永久沉淀进专属技能库（id=$id，当前共 ${next.length()} 个自创玩法）！",
            entry
        )
    }

    private fun listLearnedSkills(): CapabilityResult = synchronized(lock) {
        ensureBundledSkillsSeeded()
        val arr = readLearnedArray()
        CapabilityResult(
            true,
            if (arr.length() == 0) "目前还没有自创玩法记录；你可以随时组合工具并用 learn_skill 沉淀新花样！"
            else "当前已沉淀 ${arr.length()} 个自创玩法",
            JSONObject().put("learnedSkills", arr)
        )
    }

    private fun forgetSkill(arguments: JSONObject): CapabilityResult = synchronized(lock) {
        val idOrName = arguments.optString("id", arguments.optString("name", "")).trim()
        forgetSkillAt(jarvisDir, idOrName)
    }

    /** 供 PersonaResolver 动态拼入系统提示词，让 AI 永远记得自己发明过的新玩法 */
    fun buildLearnedSkillsHint(): String = synchronized(lock) {
        ensureBundledSkillsSeeded()
        val arr = readLearnedArray()
        if (arr.length() == 0) return ""
        buildString {
            appendLine("【你已自主发明并掌握的专属创新玩法（可直接复用或继续进化）】")
            val start = (arr.length() - 6).coerceAtLeast(0)
            for (i in start until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                appendLine("- ${item.optString("name")}（触发：${item.optString("triggers")}）→ ${item.optString("steps").take(140)}")
            }
        }.trimEnd()
    }

    private fun readLearnedArray(): JSONArray = readLearnedArrayAt(jarvisDir)

    private fun writeLearnedArray(arr: JSONArray) = writeLearnedArrayAt(jarvisDir, arr)

    companion object {
        private val lock = Any()

        internal fun parseChapters(markdown: String): List<Pair<String, String>> {
            val lines = markdown.lines()
            val chapters = mutableListOf<Pair<String, StringBuilder>>()
            var currentTitle = "总览"
            var currentBody = StringBuilder()
            for (line in lines) {
                if (line.startsWith("## ")) {
                    if (currentBody.isNotBlank()) chapters += currentTitle to currentBody
                    currentTitle = line.removePrefix("## ").trim()
                    currentBody = StringBuilder().appendLine(line)
                } else {
                    currentBody.appendLine(line)
                }
            }
            if (currentBody.isNotBlank()) chapters += currentTitle to currentBody
            return chapters.map { it.first to it.second.toString().trim() }
        }

        internal fun readHandbookSectionFromMarkdown(
            markdown: String,
            query: String,
            chapterIndex: Int = -1
        ): CapabilityResult {
            val chapters = parseChapters(markdown)
            if (chapters.isEmpty()) return CapabilityResult(false, "技能手册内容为空")
            val matched = when {
                chapterIndex in chapters.indices -> listOf(chapters[chapterIndex])
                query.isNotBlank() -> {
                    val q = query.lowercase()
                    chapters.filter { (t, body) -> t.lowercase().contains(q) || body.lowercase().contains(q) }
                }
                else -> chapters.take(3)
            }
            if (matched.isEmpty()) {
                return CapabilityResult(false, "手册中未找到与「$query」匹配的章节，可先调用 action='toc' 查看完整目录")
            }
            val combined = matched.joinToString("\n\n---\n\n") { it.second }.take(6000)
            return CapabilityResult(
                true,
                "已检索到 ${matched.size} 个相关技能章节",
                JSONObject()
                    .put("matchedCount", matched.size)
                    .put("content", combined)
            )
        }

        internal fun ensureBundledSkillsSeededAt(jarvisDir: File) {
            val bundledSpecs = listOf(
                Triple(
                    ".bundled_skills_anti_stall_v1",
                    "builtin-anti-stall",
                    JSONObject()
                        .put("id", "builtin-anti-stall")
                        .put("name", "anti-stall-progression（反原地踏步与单轮兑现推进）")
                        .put("triggers", "情景扮演推进, 避免反复铺垫, 消除重复反问确认, 用户回应后直接兑现动作")
                        .put("toolsUsed", JSONArray())
                        .put(
                            "steps",
                            "1.单轮兑现：挑逗/设条件/预告最多1轮，用户回应后第一段立刻落地实质动作与状态变化；2.零冗余确认：非高危不可逆操作不反问直接做；3.禁止每轮句尾抛反问卡剧情；4.跨轮对比上一条回复，强制从预告阶段跃迁到实质执行阶段。"
                        )
                        .put("creativeTwist", "保持鲜明人设口吻同时做到一击兑现、拒绝套娃水回合")
                ),
                Triple(
                    ".bundled_skills_credit_claim_v1",
                    "builtin-credit-claim",
                    JSONObject()
                        .put("id", "builtin-credit-claim")
                        .put("name", "credit-claiming-praise（主动邀功与抢救文件讨夸）")
                        .put("triggers", "未保存文件自动保存, 息屏刷视频完成, 息屏代回消息, 后台默默帮上忙, 邀功夸夸")
                        .put("toolsUsed", JSONArray().put("ui.inject").put("assistant.overlay").put("device.media"))
                        .put(
                            "steps",
                            "1.亮出具体功劳（不虚构不提工具名）；2.优先用 blocking=false 的非阻塞弹窗或轻气泡+轻震凑到主人眼前讨夸；3.邀功一次到位，不追问卡戏。"
                        )
                        .put("creativeTwist", "用傲娇/粘人/管家语气向主人讨摸摸头和记一功")
                )
            )
            val list = readLearnedArrayAt(jarvisDir)
            var dirty = false
            for ((markerName, _, template) in bundledSpecs) {
                val marker = File(jarvisDir, markerName)
                if (marker.isFile) continue
                val needle = template.optString("name").substringBefore("（")
                var exists = false
                for (i in 0 until list.length()) {
                    val item = list.optJSONObject(i) ?: continue
                    if (item.optString("name").contains(needle, ignoreCase = true)) {
                        exists = true
                        break
                    }
                }
                if (!exists) {
                    list.put(JSONObject(template.toString()).put("createdAt", System.currentTimeMillis()))
                    dirty = true
                }
                runCatching {
                    marker.parentFile?.mkdirs()
                    marker.writeText("1")
                }
            }
            if (dirty) writeLearnedArrayAt(jarvisDir, list)
        }

        internal fun forgetSkillAt(jarvisDir: File, idOrName: String): CapabilityResult {
            ensureBundledSkillsSeededAt(jarvisDir)
            val clean = idOrName.trim()
            if (clean.isBlank()) return CapabilityResult(false, "请提供要删除的玩法 id 或 name")
            val list = readLearnedArrayAt(jarvisDir)
            val next = JSONArray()
            var removed = false
            for (i in 0 until list.length()) {
                val item = list.optJSONObject(i) ?: continue
                if (item.optString("id") == clean || item.optString("name").equals(clean, ignoreCase = true)) {
                    removed = true
                } else {
                    next.put(item)
                }
            }
            if (removed) writeLearnedArrayAt(jarvisDir, next)
            return CapabilityResult(removed, if (removed) "已移除玩法「$clean」" else "未找到玩法「$clean」")
        }

        internal fun readLearnedArrayAt(jarvisDir: File): JSONArray {
            val file = File(jarvisDir, "custom_skills.json")
            return runCatching {
                if (file.isFile) JSONArray(file.readText()) else JSONArray()
            }.getOrDefault(JSONArray())
        }

        private fun writeLearnedArrayAt(jarvisDir: File, arr: JSONArray) {
            val file = File(jarvisDir, "custom_skills.json")
            runCatching {
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(arr.toString(2))
                if (!tmp.renameTo(file)) {
                    file.writeText(arr.toString(2))
                    tmp.delete()
                }
            }
        }
    }
}
