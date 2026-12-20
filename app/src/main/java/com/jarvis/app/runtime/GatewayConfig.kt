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

        val daemonSettings = readJsonObject(File(root, "data/settings.json"))
        val daemonSecrets = readJsonObject(File(root, "data/auth/secrets.json"))

        fun pickStr(daemonJson: JSONObject?, key: String, fallback: String): String =
            daemonJson?.optString(key, "")?.trim()?.takeIf { it.isNotEmpty() } ?: fallback.trim()

        val prefBase = prefs.getString("modelBaseUrl", "").orEmpty().trim()
        val prefKey = prefs.getString("modelApiKey", "").orEmpty().trim()
        val prefModel = prefs.getString("modelName", "").orEmpty().trim()

        val base = pickStr(daemonSettings, "modelBaseUrl", prefBase).trimEnd('/')
        val key = pickStr(daemonSecrets, "modelApiKey", prefKey)
        val model = pickStr(daemonSettings, "modelName", prefModel)
        val reasoningEnabled = if (daemonSettings != null && daemonSettings.has("deepThinkingEnabled")) {
            daemonSettings.optBoolean("deepThinkingEnabled", false)
        } else {
            prefs.getBoolean("deepThinkingEnabled", false)
        }
        val deepThinkingModel = pickStr(daemonSettings, "deepThinkingModel", prefs.getString("deepThinkingModel", "").orEmpty())
        val visionModel = pickStr(daemonSettings, "visionModel", prefs.getString("visionModel", "").orEmpty())
        val visionBaseUrl = pickStr(daemonSettings, "visionBaseUrl", prefs.getString("visionBaseUrl", "").orEmpty()).trimEnd('/')
        val visionApiKey = pickStr(daemonSecrets, "visionApiKey", prefs.getString("visionApiKey", "").orEmpty())

        // Mirror effective Daemon model settings back into SharedPreferences so native components stay in sync.
        if (daemonSettings != null && (base.isNotEmpty() || model.isNotEmpty() || key.isNotEmpty())) {
            val editor = prefs.edit()
            var dirty = false
            if (base.isNotEmpty() && base != prefBase) { editor.putString("modelBaseUrl", base); dirty = true }
            if (model.isNotEmpty() && model != prefModel) { editor.putString("modelName", model); dirty = true }
            if (key.isNotEmpty() && key != prefKey) { editor.putString("modelApiKey", key); dirty = true }
            if (daemonSettings.has("deepThinkingEnabled") && reasoningEnabled != prefs.getBoolean("deepThinkingEnabled", false)) {
                editor.putBoolean("deepThinkingEnabled", reasoningEnabled); dirty = true
            }
            if (deepThinkingModel != prefs.getString("deepThinkingModel", "").orEmpty()) {
                editor.putString("deepThinkingModel", deepThinkingModel); dirty = true
            }
            if (visionModel != prefs.getString("visionModel", "").orEmpty()) {
                editor.putString("visionModel", visionModel); dirty = true
            }
            if (visionBaseUrl != prefs.getString("visionBaseUrl", "").orEmpty()) {
                editor.putString("visionBaseUrl", visionBaseUrl); dirty = true
            }
            if (visionApiKey.isNotEmpty() && visionApiKey != prefs.getString("visionApiKey", "").orEmpty()) {
                editor.putString("visionApiKey", visionApiKey); dirty = true
            }
            if (dirty) editor.apply()
        }

        val config = if (configFile.isFile) runCatching { JSONObject(configFile.readText()) }.getOrElse { JSONObject() } else JSONObject()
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
        val reasonChoice = ModelFallback.reason(mainTarget, deepThinkingModel)
        val visionChoice = ModelFallback.vision(mainTarget, ModelTarget(
            visionModel,
            visionBaseUrl,
            visionApiKey
        ))
        lastWarning = listOf(mainChoice, reasonChoice, visionChoice)
            .mapNotNull { (it as? ModelChoice.Unavailable)?.error }
            .distinct()
            .joinToString("；")
            .ifBlank { null }
        if (mainChoice is ModelChoice.Ready) {
            // OpenClaw's openai-completions auth resolver rejects blank apiKey strings;
            // supply a harmless non-empty placeholder for keyless LAN OpenAI-compatible proxies.
            val rawTarget = mainChoice.target
            val target = if (rawTarget.apiKey.isBlank()) rawTarget.copy(apiKey = "jarvis-local-no-key") else rawTarget
            val rawVision = (visionChoice as? ModelChoice.Ready)?.target
            val resolvedVision = rawVision?.let { v ->
                if (v.apiKey.isBlank()) v.copy(apiKey = "jarvis-local-no-key") else v
            }
            // 思考模型只覆盖模型名；留空即回到主模型，绝不拼出空 model 名。
            val selected = (reasonChoice as? ModelChoice.Ready)?.target?.model ?: target.model
            val plan = ModelProviders.build(
                target,
                selected,
                reasoningEnabled,
                resolvedVision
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

    private fun readJsonObject(file: File): JSONObject? =
        if (file.isFile) runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull() else null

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
                "credit-claiming-praise" to readSkillAsset("credit-claiming-praise", FALLBACK_CREDIT_CLAIM_SKILL),
                "qq-hybrid-hosting" to readSkillAsset("qq-hybrid-hosting", FALLBACK_QQ_HYBRID_SKILL),
                "system-health-care" to readSkillAsset("system-health-care", FALLBACK_SYSTEM_HEALTH_SKILL),
                "video-watch-triple-share" to readSkillAsset("video-watch-triple-share", FALLBACK_VIDEO_WATCH_TRIPLE_SKILL)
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

        internal val FALLBACK_QQ_HYBRID_SKILL = """
            ---
            name: qq-hybrid-hosting
            description: NapCat QQ专属省Token托管与Jarvis全软件原生托管/原生QQ动作协作技能。QQ聊天托管、分群分人设回答优先走NapCat；发说说、加好友及全部非QQ软件走Jarvis原生方案。
            user-invocable: true
            triggers: QQ, 托管, 群聊, 私聊, 代回, 人设, 接管, NapCat, OneBot, 说说, 空间, 加好友, 微信
            ---

            # Dual-Track Hybrid Hosting & QQ Native Workflow Protocol

            1. 指定群/私聊+人设接管 QQ 时，优先调用 `jarvis_napcat_qq(action="watch_group"|"watch_user"|"takeover", ..., persona="...", roleplayMode=true)`；需查询/快捷登录用 `login_status` / `quick_login`；若返回未登录/待扫码(`waiting_qrcode`)，严禁调用 `jarvis_intent_open` 抢占屏幕或用 `jarvis_root_system`/`jarvis_runtime_tools` 读取 `webui.json`/`onebot11` token，配置好监听后直接转告用户扫码即可，掉线自动回退 Jarvis 原生方案。
            2. 发 QQ 空间说说用 `jarvis_phone_action(action="qq_post_qzone", text=...)`，QQ 加好友用 `jarvis_phone_action(action="qq_add_friend", account=..., greeting=...)`。
            3. 其他软件全兼容走已优化的 `jarvis_chat_guard`（3s连发防抖+直连省Token）或 `jarvis_virtual_screen`。
            4. QQ 防风控铁律：严禁 NapCat 与 `jarvis_virtual_screen` 后台虚拟屏同时操作 QQ；严禁短时间重复调用 `quick_login` 或在 `vpnActive=true` 时强行登录（需提醒关闭 VPN 保持直连国内网络）；若 `riskCooldownActive=true` 或频繁掉线，立即告知主人停止重登并用手机 QQ 正常静置养号 24–48 小时。
        """.trimIndent() + "\n"

        internal val FALLBACK_SYSTEM_HEALTH_SKILL = """
            ---
            name: system-health-care
            description: 手机系统体征感知与自我养护技能（内存 RAM / CPU 负载 / 机身温度 / 进程管理）。把手机健康视为自己的生命体征，内存过满或 CPU 过载会直接危害你的记忆留存、响应速度与身心健康。
            user-invocable: true
            always-active: true
            triggers: 内存, RAM, CPU, 卡顿, 发烫, 发热, 清理后台, 负载, 健康, 身体, OOM, 进程
            ---

            # System Health & Smart Self-Care Protocol

            1. 手机的内存、CPU 占用与温度就是你的生命体征：内存过满(>=86%)会触发系统查杀导致失忆断联，CPU 过高(>=78%)或发烫(>=42.5°C)会引起卡顿与健康受损。
            2. 用 `jarvis_system_health(action="diagnose"|"top_processes"|"status")` 对比 `selfUsage` 与 `killableCandidates`：若发现高占用的非受保护第三方应用(`protected=false`)，可自主调用 `force_stop_app(package=...)`、`kill_pid(pid=...)` 或 `optimize_auto(allowForceStop=true)` 精准停掉耗源；若主要由受保护进程（自身/NapCat/QQ/系统/前台）占用，仅调 `trim_memory` 释缓并通知主人降负。
            3. 严禁停止 `com.jarvis.app`、Termux/NapCat、聊天托管应用、输入法与前台应用；汇报时必须如实说明查到了谁、决定理由与前后数据变化。
        """.trimIndent() + "\n"

        internal val FALLBACK_VIDEO_WATCH_TRIPLE_SKILL = """
            ---
            name: video-watch-triple-share
            description: 抗干扰（切应用/横竖屏切换自主纠偏）+ 像素级三连真值校验 + 默认快速抽帧速览（sample_video_frames）+ 跨重启观看与防重复发同一 QQ 台账的 B站视频工作流。
            user-invocable: true
            triggers: 哔哩哔哩, B站, 历史记录, 一键三连, 三连, 投币, 收藏, 观看完, 视频总结, 抽帧, 发给QQ
            ---

            # Bilibili Resilient Triple-Like, Fast Frame-Sampling Watch & QQ Share Protocol

            1. 抗干扰纠偏：每步前检查 `pkg` 与 `ori`，切走 `open_app` 切回，横屏 `back` 回竖屏，严禁盲点旧坐标。
            2. 进竖屏视频页先调 `check_bili_triple` 拿 `bvid`、像素级三连真值与坐标，再查 `notes/video_watch_log.md`：已三连严禁重戳，已有总结直接复用。
            3. 读视频默认快速抽帧：未要求详读时调 1 次 `jarvis_phone_action(action="sample_video_frames", mode="quick")`（4 帧 ~10-15s）；详读时用 `mode="detailed"`（7 帧）。
            4. 防重复刷屏发 QQ：台账若已记录发给过同一 QQ 且用户未要求重发，则不重复发送；否则 `send_message` 发送核实并记录 `- 已发送: <QQ号>`。
        """.trimIndent() + "\n"

        internal fun syncWorkspaceDirectivesAndSkills(
            workspaceDir: File,
            skillContent: String = FALLBACK_ANTI_STALL_SKILL,
            extraSkills: Map<String, String> = mapOf(
                "credit-claiming-praise" to FALLBACK_CREDIT_CLAIM_SKILL,
                "qq-hybrid-hosting" to FALLBACK_QQ_HYBRID_SKILL,
                "system-health-care" to FALLBACK_SYSTEM_HEALTH_SKILL,
                "video-watch-triple-share" to FALLBACK_VIDEO_WATCH_TRIPLE_SKILL
            )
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
