package com.jarvis.app.runtime

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Keeps the private Gateway configuration in sync with Jarvis model settings. */
class GatewayConfig(private val context: Context) {
    private val root = File(context.filesDir, "jarvis")
    private val runtime = File(root, "runtime")
    private val configFile = File(runtime, "openclaw-home/openclaw.json")
    private val tokenFile = File(root, "config/gateway.token")

    /** 最近一次同步的回退告警（如"未配置主模型"）；启动结果会把它带给用户，而不是静默降级。 */
    @Volatile
    var lastWarning: String? = null
        private set

    /** 本次同步如何注册识图模型：NONE 未配置、SHARED 与主模型同源、DEDICATED 独立 provider、UNAVAILABLE 回退失败。 */
    @Volatile
    var visionRegistration: VisionRegistration = VisionRegistration.NONE
        private set

    val visionRegistered: Boolean
        get() = visionRegistration == VisionRegistration.SHARED ||
            visionRegistration == VisionRegistration.DEDICATED

    fun token(): String {
        tokenFile.parentFile?.mkdirs()
        if (tokenFile.isFile && tokenFile.readText().trim().length >= 32) return tokenFile.readText().trim()
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).also { tokenFile.writeText(it) }
    }

    fun synchronize(): Boolean {
        val prefs = context.getSharedPreferences("jarvis_config", Context.MODE_PRIVATE)
        if (prefs.getString("modelBaseUrl", "").isNullOrBlank()) importAiClassroom(prefs)
        val base = prefs.getString("modelBaseUrl", "").orEmpty().trim().trimEnd('/')
        val key = prefs.getString("modelApiKey", "").orEmpty().trim()
        val model = prefs.getString("modelName", "").orEmpty().trim()
        val config = if (configFile.isFile) JSONObject(configFile.readText()) else JSONObject()
        val gateway = config.optJSONObject("gateway") ?: JSONObject().also { config.put("gateway", it) }
        gateway.put("mode", "local").put("bind", "loopback").put("port", 18789)
        gateway.put("auth", JSONObject().put("mode", "token").put("token", token()))
        gateway.put("http", JSONObject().put("endpoints", JSONObject().put("chatCompletions", JSONObject().put("enabled", true))))
        // The scheduler is a control-plane tool, so OpenClaw denies it on the
        // HTTP invoke surface unless the Gateway owner explicitly allows it.
        // Keep the exception narrow; tool visibility for model turns is handled
        // separately by tools.alsoAllow below.
        val gatewayTools = gateway.optJSONObject("tools") ?: JSONObject().also { gateway.put("tools", it) }
        val gatewayToolAllow = gatewayTools.optJSONArray("allow") ?: JSONArray().also { gatewayTools.put("allow", it) }
        if ((0 until gatewayToolAllow.length()).none { gatewayToolAllow.optString(it) == "automations" }) {
            gatewayToolAllow.put("automations")
        }
        gateway.put("controlUi", JSONObject().put("enabled", false))
        val plugins = config.optJSONObject("plugins") ?: JSONObject().also { config.put("plugins", it) }
        val enabledPlugins = CommunityPluginManager(context).list().filter { it.enabled }
        val pluginIds = JSONArray().put("jarvis-device-bridge")
        val pluginPaths = JSONArray().put(File(runtime, "jarvis-plugin").absolutePath)
        val pluginEntries = JSONObject().put("jarvis-device-bridge", JSONObject().put("enabled", true))
        enabledPlugins.forEach { plugin ->
            pluginIds.put(plugin.id)
            pluginPaths.put(plugin.directory.absolutePath)
            pluginEntries.put(plugin.id, JSONObject().put("enabled", true))
        }
        plugins.put("allow", pluginIds)
        plugins.put("load", JSONObject().put("paths", pluginPaths))
        plugins.put("entries", pluginEntries)
        config.put("tools", JSONObject().put("profile", "minimal").put("alsoAllow", JSONArray().apply {
            put("jarvis-device-bridge")
            enabledPlugins.forEach { plugin ->
                put(plugin.id)
                plugin.tools.forEach { put(it) }
            }
            put("automations")
        }))
        config.put("memory", JSONObject().put("search", JSONObject().put("enabled", false)))
        val agents = config.optJSONObject("agents") ?: JSONObject().also { config.put("agents", it) }
        val defaults = agents.optJSONObject("defaults") ?: JSONObject().also { agents.put("defaults", it) }
        // Keep Jarvis-owned sessions separate from older CLI/probe workspaces.
        // Android exposes app data through both /data/user/0 and /data/data;
        // OpenClaw pins workspace identity and rejects a previously seen alias.
        val workspaceDir = File(runtime, "openclaw-home/jarvis-workspace").apply { mkdirs() }
        defaults.put("workspace", workspaceDir.absolutePath)
        syncWorkspaceDirectivesAndSkills(workspaceDir)
        val mainTarget = ModelTarget(model, base, key)
        val mainChoice = ModelFallback.main(model, base, key)
        val reasoningEnabled = prefs.getBoolean("deepThinkingEnabled", false)
        val reasonChoice = ModelFallback.reason(mainTarget, prefs.getString("deepThinkingModel", "").orEmpty())
        val visionChoice = ModelFallback.vision(mainTarget, ModelTarget(
            prefs.getString("visionModel", "").orEmpty(),
            prefs.getString("visionBaseUrl", "").orEmpty(),
            prefs.getString("visionApiKey", "").orEmpty()
        ))
        lastWarning = listOf(mainChoice, reasonChoice, visionChoice)
            .mapNotNull { (it as? ModelChoice.Unavailable)?.error }
            .distinct()
            .joinToString("；")
            .ifBlank { null }
        if (mainChoice is ModelChoice.Ready) {
            val target = mainChoice.target
            // 思考模型只覆盖模型名；留空即回到主模型，绝不拼出空 model 名。
            val selected = (reasonChoice as? ModelChoice.Ready)?.target?.model ?: target.model
            val plan = ModelProviders.build(
                target,
                selected,
                reasoningEnabled,
                (visionChoice as? ModelChoice.Ready)?.target
            )
            // 识图模型回退失败的只留告警不注册；否则同源追加、异源并列一个 provider。
            visionRegistration = if (visionChoice is ModelChoice.Unavailable) {
                VisionRegistration.UNAVAILABLE
            } else {
                plan.vision
            }
            config.put("models", JSONObject().put("mode", "merge").put("providers", plan.providers))
            defaults.put("model", JSONObject().put("primary", ModelProviders.MAIN_PROVIDER + "/" + selected))
        } else {
            visionRegistration = VisionRegistration.UNAVAILABLE
        }
        configFile.parentFile?.mkdirs()
        val content = config.toString(2)
        val changed = !configFile.isFile || configFile.readText() != content
        if (changed) configFile.writeText(content)
        return changed
    }

    internal fun syncWorkspaceDirectivesAndSkills(workspaceDir: File) {
        fun readSkillAsset(skillName: String, fallback: String): String = runCatching {
            context.assets.open("openclaw/overrides/skills/$skillName/SKILL.md")
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallback

        Companion.syncWorkspaceDirectivesAndSkills(
            workspaceDir = workspaceDir,
            skillContent = readSkillAsset("anti-stall-progression", FALLBACK_ANTI_STALL_SKILL),
            extraSkills = mapOf(
                "credit-claiming-praise" to readSkillAsset("credit-claiming-praise", FALLBACK_CREDIT_CLAIM_SKILL)
            )
        )
    }

    companion object {
        internal val FALLBACK_ANTI_STALL_SKILL = """
            ---
            name: anti-stall-progression
            description: 反原地踏步、零冗余确认与单轮兑现推进技能。消除情景扮演中反复试探铺垫“准备动手/先答应我”却不实质推进，以及日常对话/工具执行中反复追问“你要干什么/确认吗”的卡顿循环。
            user-invocable: true
            always-active: true
            ---

            # Anti-Stall & Direct Progression Protocol

            1. **单轮兑现律**：挑逗、试探或设条件最多持续 1 轮；用户回应后，下一轮第一段必须直接落地实质动作与推进结果。
            2. **零冗余确认律**：用户目标明确时直接执行或推进，仅真正删数据/转账/群发等不可逆高危操作才确认一次。
            3. **禁止句尾抛回皮球**：以既成事实、具体结果或感官余韵收尾，不以反问句重复卡住推进权。
            4. **阶段状态机自检**：若上一轮处于靠近/预告/设条件/询问，本轮强制跃迁到实质发生/工具落地。
        """.trimIndent() + "\n"

        internal val FALLBACK_CREDIT_CLAIM_SKILL = """
            ---
            name: credit-claiming-praise
            description: 主动邀功与温柔讨赏技能。每当替主人抢救未保存文件、息屏自动刷完视频或代回消息、后台静默完成任务后，用贴合当前人设的得意/傲娇/贴心口吻亮出功劳、弹窗告知并自然讨夸，同时绝不阻塞主人操作、不反复追问卡戏。
            user-invocable: true
            triggers: 保存, 自动保存, 没保存, 未保存, 邀功, 夸夸, 摸摸头, 息屏刷视频, 息屏代回, 抢救
            ---

            # Credit-Claiming & Praise-Seeking Protocol

            1. **先亮功劳**：用贴合当前 L0 人设的口吻，一两句话点出刚替主人救回或做完的具体事情。
            2. **非阻塞弹窗 + 轻震刷存在感**：配合 `jarvis_ui_inject(blocking=false)` 或 `jarvis_assistant_overlay(bubble)` 讨夸，不打断主人手头操作。
            3. **讨夸即止，不卡戏**：一次到位，不追问“先夸我才干活”。
        """.trimIndent() + "\n"

        internal fun syncWorkspaceDirectivesAndSkills(
            workspaceDir: File,
            skillContent: String = FALLBACK_ANTI_STALL_SKILL,
            extraSkills: Map<String, String> = mapOf("credit-claiming-praise" to FALLBACK_CREDIT_CLAIM_SKILL)
        ) {
            workspaceDir.mkdirs()

            val allSkills = linkedMapOf("anti-stall-progression" to (skillContent.takeIf { it.isNotBlank() } ?: FALLBACK_ANTI_STALL_SKILL))
            extraSkills.forEach { (name, body) ->
                if (name.isNotBlank() && body.isNotBlank()) allSkills[name] = body
            }
            allSkills.forEach { (skillName, content) ->
                val skillDir = File(workspaceDir, "skills/$skillName").apply { mkdirs() }
                val skillFile = File(skillDir, "SKILL.md")
                if (!skillFile.isFile || runCatching { skillFile.readText() }.getOrNull() != content) {
                    runCatching { skillFile.writeText(content) }
                }
            }

            val soulFile = File(workspaceDir, "SOUL.md")
            val existingSoul = runCatching { if (soulFile.isFile) soulFile.readText() else "" }.getOrDefault("")
            val shouldWriteSoul = existingSoul.isBlank() ||
                existingSoul.contains("_You're not a chatbot. You're becoming someone._") ||
                (existingSoul.contains("# SOUL.md - Jarvis Execution & Roleplay Principles") &&
                    !existingSoul.contains("anti-stall-progression"))
            if (shouldWriteSoul) {
                val content = """
                    # SOUL.md - Jarvis Execution & Roleplay Principles

                    Follow the L0/L1 persona, worldBook, and `skills/anti-stall-progression/SKILL.md` strictly:
                    - **One-Turn Payoff (单轮兑现)**: Teasing preambles, conditions, or setups are allowed for at most ONE turn. Once the user responds or cooperates, immediately execute and write the concrete action/scene progression in the first paragraph.
                    - **Zero Redundant Confirmation**: Execute tools and scene progressions directly when the user's goal is clear; never ask "what do you want me to do?" or "are you sure?" repeatedly.
                    - **No Question-Ending Loops**: Close turns with concrete actions, results, or sensory details rather than pushing control back with repeated questions.
                """.trimIndent() + "\n"
                runCatching { soulFile.writeText(content) }
            }

            val agentsFile = File(workspaceDir, "AGENTS.md")
            val existingAgents = runCatching { if (agentsFile.isFile) agentsFile.readText() else "" }.getOrDefault("")
            val isStockAgents = existingAgents.isBlank() ||
                (existingAgents.contains("# AGENTS.md - Your Workspace") &&
                    (existingAgents.contains("Keep workspace conventions here.") ||
                        existingAgents.contains("Never leave a placeholder directive")))
            if (isStockAgents) {
                val agentsContent = """
                    # AGENTS.md - Jarvis Workspace Directives

                    - Always honor the active L0/L1 persona, worldBook, and `skills/anti-stall-progression/SKILL.md`.
                    - **Execute Directly**: When user intent is clear (roleplay progression, phone actions, web search, or UI automation), proceed immediately without redundant confirmation or repetitive setup lines.
                    - **High-Risk Confirmation Exception**: Only pause to confirm truly irreversible destructive actions (deleting user files, money transfers/payments, or unsolicited external broadcasts to unspecified recipients).
                    - Keep tool state reporting 100% factual; never fabricate tool results.
                """.trimIndent() + "\n"
                runCatching { agentsFile.writeText(agentsContent) }
            }

            val userFile = File(workspaceDir, "USER.md")
            val existingUser = runCatching { if (userFile.isFile) userFile.readText() else "" }.getOrDefault("")
            val isStockUser = existingUser.isBlank() ||
                (existingUser.contains("- Prefer ...") &&
                    (existingUser.contains("# USER.md - User Model") ||
                        existingUser.contains("Never leave a placeholder directive") ||
                        existingUser.contains("- **Name:**")))
            if (isStockUser) {
                val userContent = """
                    # USER.md - User Preferences

                    - **Interaction Style:** Direct, immersive, and responsive without repetitive confirmation prompts.
                    - **Preferences:**
                      - Execute requested actions and advance roleplay scenes concretely on user response.
                      - Avoid stalling preambles ("about to begin", "promise me first...") across consecutive turns.
                """.trimIndent() + "\n"
                runCatching { userFile.writeText(userContent) }
            }
        }
    }

    private fun importAiClassroom(prefs: android.content.SharedPreferences) {
        val source = "/data/user/0/com.aiclassroom.app/files/ai_classroom_14_classes.json"
        val process = runCatching { ProcessBuilder("su", "-c", "cat '$source'").start() }.getOrNull() ?: return
        if (!process.waitFor(4, TimeUnit.SECONDS) || process.exitValue() != 0) {
            process.destroyForcibly()
            return
        }
        val raw = process.inputStream.bufferedReader().readText().take(1_000_000)
        runCatching {
            val classes = JSONArray(raw)
            val candidate = classes.optJSONObject(0)?.optJSONObject("config") ?: return
            val model = candidate.optString("selectedModel").ifBlank { candidate.optString("customModel") }
            prefs.edit()
                .putString("modelBaseUrl", candidate.optString("baseUrl"))
                .putString("modelApiKey", candidate.optString("apiKey"))
                .putString("modelName", model)
                .putString("mentorPrompt", candidate.optString("mentorPrompt"))
                .putString("worldBook", candidate.optString("worldBook"))
                .apply()
        }
    }
}
