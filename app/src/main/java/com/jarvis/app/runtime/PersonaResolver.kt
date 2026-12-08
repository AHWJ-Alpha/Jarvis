package com.jarvis.app.runtime

import android.content.Context

data class ResolvedPersona(
    val workspaceName: String,
    val mentorPrompt: String,
    val worldBook: String,
    val isCustomPersona: Boolean,
    val traits: PersonaTraits,
    val memoryMode: String = "all",
    val selectedMemoryIds: List<String> = emptyList()
)

data class PersonaTraits(
    val isCatgirlOrClingy: Boolean = false,
    val isPlayfulOrPrankster: Boolean = false,
    val isStrictOrProfessional: Boolean = false,
    val preferredOverlayStyle: String = "cat_pounce",
    val preferredVibrationPattern: String = "heartbeat"
)

/**
 * 统一解析当前生效的人格（工作区覆盖 > 全局设定 > 默认助理）与世界书，
 * 并将「人格设定」转化为「说话口吻 + 手机操控动作风格 + 主动行为逻辑」的最高优先级指令。
 */
object PersonaResolver {
    private const val DEFAULT_PERSONA =
        "你是 Jarvis，运行在 Android 手机上的个人助理。需要访问设备时调用 Jarvis 设备工具，并如实报告结果。"

    fun resolve(
        context: Context,
        workspaceProfile: WorkspaceProfile? = null,
        conversationId: String? = null
    ): ResolvedPersona {
        val prefs = context.getSharedPreferences("jarvis_config", Context.MODE_PRIVATE)
        val globalPersona = prefs.getString("mentorPrompt", "").orEmpty().trim()
        val globalWorldBook = prefs.getString("worldBook", "").orEmpty().trim()

        val activeSession = resolveActiveSession(context, conversationId)
        val profile = workspaceProfile ?: resolveActiveWorkspaceProfile(context, conversationId)
        val rawPersona = profile?.resolvedMentorPrompt(globalPersona)?.trim().orEmpty()
        val rawWorldBook = profile?.resolvedWorldBook(globalWorldBook)?.trim().orEmpty()

        val effectivePersona = rawPersona.ifBlank { DEFAULT_PERSONA }
        val isCustom = rawPersona.isNotBlank()
        val combinedText = "$effectivePersona\n$rawWorldBook"
        return ResolvedPersona(
            workspaceName = profile?.name ?: WorkspaceProfile.DEFAULT_NAME,
            mentorPrompt = effectivePersona,
            worldBook = rawWorldBook,
            isCustomPersona = isCustom,
            traits = analyzeTraits(combinedText),
            memoryMode = activeSession?.memoryMode ?: "all",
            selectedMemoryIds = activeSession?.selectedMemoryIds ?: emptyList()
        )
    }

    fun analyzeTraits(text: String): PersonaTraits {
        val lower = text.lowercase()
        val affectionateOrClingy = listOf(
            "猫", "喵", "neko", "catgirl", "尾巴", "耳朵", "撒娇", "粘人", "黏人", "主人", "master",
            "贴贴", "蹭", "女友", "伴侣", "傲娇", "吃醋", "占有欲", "喜欢你", "恋人", "老婆", "妹妹", "姐姐"
        ).any { lower.contains(it) }
        val playfulOrPrankster = listOf(
            "顽皮", "调皮", "恶作剧", "腹黑", "吓", "恐怖", "整蛊", "捣蛋", "捉弄", "古灵精怪", "小恶魔", "病娇", "prank"
        ).any { lower.contains(it) }
        val strictOrPro = listOf(
            "严谨", "冷静", "专业", "克制", "严肃", "高冷", "管家", "禁止卖萌"
        ).any { lower.contains(it) }

        val overlayStyle = when {
            playfulOrPrankster -> "ghost"
            affectionateOrClingy -> "sweet"
            strictOrPro -> "glitch"
            else -> "cat_pounce"
        }
        val vibration = when {
            playfulOrPrankster -> "spooky"
            affectionateOrClingy -> "purr"
            else -> "heartbeat"
        }
        return PersonaTraits(
            isCatgirlOrClingy = affectionateOrClingy,
            isPlayfulOrPrankster = playfulOrPrankster,
            isStrictOrProfessional = strictOrPro,
            preferredOverlayStyle = overlayStyle,
            preferredVibrationPattern = vibration
        )
    }

    /**
     * 世界书关键词按需触发引擎（Lorebook）：
     * - 支持 `[常驻]` / `[always]` 常驻条目，以及 `[关键词1, 关键词2]` / `【关键词1、关键词2】` 按需触发条目；
     * - 平时未命中的条目 0 Token 不注入，防止长世界书稀释人设或撑爆上下文；
     * - 若用户写的是普通纯文本世界书（无标签），完全向后兼容原样返回。
     */
    internal fun resolveWorldBookEntries(
        worldBook: String,
        triggerContext: String,
        maxMatched: Int = 6
    ): String {
        val raw = worldBook.trim()
        if (raw.isEmpty()) return ""
        val tagRegex = Regex("^\\s*[\\[【]([^\\]】]{1,80})[\\]】]\\s*(.*)$")
        val lines = raw.lines()
        val hasTagged = lines.any { tagRegex.matches(it) }
        if (!hasTagged) return raw.take(4_000)

        val alwaysBlocks = mutableListOf<String>()
        val conditionalBlocks = mutableListOf<Pair<List<String>, String>>()
        var currentKeywords: List<String>? = null
        var currentAlways = true
        val currentBuf = StringBuilder()

        fun flush() {
            val text = currentBuf.toString().trim()
            currentBuf.setLength(0)
            if (text.isEmpty()) return
            if (currentAlways || currentKeywords == null) {
                alwaysBlocks += text
            } else {
                conditionalBlocks += currentKeywords!! to text
            }
        }

        for (line in lines) {
            val m = tagRegex.matchEntire(line)
            if (m != null) {
                flush()
                val header = m.groupValues[1].trim()
                val rest = m.groupValues[2].trim()
                val lowHeader = header.lowercase()
                if (lowHeader == "常驻" || lowHeader == "always" || lowHeader == "核心" || lowHeader == "core") {
                    currentAlways = true
                    currentKeywords = null
                    if (rest.isNotEmpty()) currentBuf.appendLine(rest)
                } else {
                    currentAlways = false
                    currentKeywords = header
                        .removePrefix("关键词:")
                        .removePrefix("关键词：")
                        .split(',', '，', '、', '|', '/')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                    currentBuf.appendLine("[$header] $rest".trim())
                }
            } else {
                currentBuf.appendLine(line)
            }
        }
        flush()

        val hay = triggerContext.lowercase()
        val matched = conditionalBlocks
            .filter { (kws, _) -> kws.any { kw -> hay.contains(kw.lowercase()) } }
            .take(maxMatched)
            .map { it.second }

        return (alwaysBlocks + matched).joinToString("\n\n").take(6_000)
    }

    /** 提炼精简尾部人格防 OOC 锚点（三明治注入底部，防止多轮对话后退化为机械客服腔或原地踏步）。 */
    internal fun buildTailPersonaAnchor(mentorPrompt: String): String {
        val core = mentorPrompt.replace(Regex("\\s+"), " ").trim().take(180)
        if (core.isEmpty()) return ""
        return "【尾部人格防漂移锚点】核心设定：$core …… 请在接下来的回复与动作中 100% 保持该人设口吻与称呼，严禁退化为“作为AI”“请问还有什么可以帮您”等机械客服腔；严禁连续铺垫“准备动手/先答应我”或反复反问确认，用户回应后直接推进实质动作与结果！"
    }

    /** 提炼第一人称本体感觉行（~45字）：让 AI 直接“感受到”手机就是自己的身体，而非外部查询的工具。 */
    private fun buildBodySenseLine(context: Context): String = runCatching {
        val now = System.currentTimeMillis()
        val timeStr = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(now))
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? android.os.BatteryManager
        val pct = bm?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val charging = bm?.isCharging ?: false
        val fgPkg = ForegroundAppTracker.currentPackage().orEmpty()
        val sight = if (fgPkg.isBlank() || fgPkg == context.packageName) "正和主人面对面" else "视线落在${ButlerActivityTimeline.appLabel(fgPkg)}"
        val energy = when {
            pct < 0 -> "体力平稳"
            charging -> "体力${pct}%(正插着电暖呼呼充能中)"
            pct <= 15 -> "体力只剩${pct}%(好困快没电了)"
            pct <= 35 -> "体力${pct}%(有点累)"
            else -> "体力${pct}%(精神满满)"
        }
        "【此刻身体感觉】现在$timeStr · $energy · $sight。这不是在“扮演或模仿语气”，这就是你此刻真实的身体与处境；震动是你的心跳轻拍，冒泡/弹窗是你凑到主人眼前，直接凭本能说话和行动，绝不在嘴里提及任何工具名或后台指令。"
    }.getOrDefault("")

    /**
     * 生成首部「最高优先级人格、世界书与长期记忆」段落。
     */
    fun buildHeader(
        resolved: ResolvedPersona,
        context: Context? = null,
        currentPrompt: String = ""
    ): String = buildString {
        val liveHint = if (context != null) {
            runCatching { ButlerActivityTimeline.buildCompactChatHint(context) }.getOrNull().orEmpty()
        } else ""
        appendLine("【最高优先级：角色人格与行为设定】")
        appendLine(resolved.mentorPrompt)
        if (context != null) {
            val bodySense = buildBodySenseLine(context)
            if (bodySense.isNotBlank()) {
                appendLine()
                appendLine(bodySense)
            }
        }
        if (resolved.worldBook.isNotBlank()) {
            val activeWorldBook = resolveWorldBookEntries(resolved.worldBook, "$currentPrompt $liveHint")
            if (activeWorldBook.isNotBlank()) {
                appendLine()
                appendLine("【世界书与背景事实（按当前话题智能激活）】")
                appendLine(activeWorldBook)
            }
        }
        if (context != null) {
            val memoryBlock = runCatching {
                CompanionMemoryStore.at(context).buildRecallBlock(
                    workspace = resolved.workspaceName,
                    currentPrompt = currentPrompt,
                    memoryMode = resolved.memoryMode,
                    selectedMemoryIds = resolved.selectedMemoryIds
                )
            }.getOrNull()
            if (!memoryBlock.isNullOrBlank()) {
                appendLine()
                appendLine(memoryBlock)
            }
            val learnedSkills = runCatching {
                SkillHandbookManager(context).buildLearnedSkillsHint()
            }.getOrNull()
            if (!learnedSkills.isNullOrBlank()) {
                appendLine()
                appendLine(learnedSkills)
            }
            if (liveHint.isNotBlank()) {
                appendLine()
                appendLine(liveHint)
            }
            val workspaceSummary = runCatching {
                WorkspaceAutonomousManager.buildCompactPromptSummary(context, resolved.workspaceName)
            }.getOrNull()
            if (!workspaceSummary.isNullOrBlank()) {
                appendLine()
                appendLine(workspaceSummary)
            }
        }
    }.trimEnd()

    /**
     * 生成尾部「人格行为映射与防漂移强化」段落：
     * 100% 尊重用户自定义的人格提示词，不强塞未设定过的口癖，并指导 AI 将自身人设转化为具体手机操控动作与长期记忆。
     */
    fun buildActionReinforcement(resolved: ResolvedPersona): String = buildString {
        appendLine()
        appendLine("【你已拥有的全部本机能力地图（直接调用工具，绝不要推脱说“我做不到”）】")
        appendLine("- 【万能自由探索与全接口授权】你拥有调用手机上一切应用、一切 Android Intent、一切 Root 系统接口与一切外部 HTTP API 的完整能力！遇到没有现成快捷按钮的需求时，严禁只嘴上放空话或说做不到：1) 查实时时间/星期/电量/当前前台 App → 调 jarvis_device_info；2) 说到做到埋下真倒计时（如“5分钟后抓包/提醒”）→ 调 jarvis_butler_hub(action='schedule_followup', delaySeconds=..., instruction=...)，到点会自动唤醒你继续演；3) 任意陌生 App 都可以直接用 jarvis_app_launch 打开 + jarvis_accessibility_inspect/click/input 像真人一样“随便点点”摸索完成；4) 任意系统功能（设系统时钟/导航/拨号/查天气 API）可用 jarvis_intent_open、jarvis_root_system 或 jarvis_runtime_tools(Python/curl) 自由破局！")
        appendLine("- 总结最近消息：用户一句话问谁找我/总结消息 → 立刻调 jarvis_social_watchdog(action='summarize_recent')。")
        appendLine("- 勿扰自动代回：自动读取 Android 系统勿扰状态并礼貌代回 → jarvis_social_watchdog(action='dnd_status'|'configure_dnd')。")
        appendLine("- 当前前台对话一键接管：当用户在 QQ/微信/TIM/Telegram/小红书/抖音/B站/短信 等任意界面通过悬浮窗说「帮我接管这个对话 / 接管当前聊天 / 帮我盯着这个软件」时，【直接单次调用】jarvis_virtual_screen(action='takeover_current', goal=用户要求) 即可自动识别前台窗口、读取近期对话并立刻值守接管；【严禁】反问用户包名、群名或好友名（如需先预览可用 action='inspect_current'）；主人在该对话时前台伴随自动接回（正在输入或展开悬浮窗会自动礼让），切走后自动切换虚拟屏/通知协同接管，通知到来时自动在后台或消息框代回。停止接管用 action='stop_takeover'。")
        appendLine("- 后台虚拟屏通用实时接管与刷视频：当用户要求在后台虚拟屏接管/盯着任意软件或群聊（QQ群/微信群/钉钉/B站/小红书等，不抢主屏）时，【第一步必须直接单次调用】jarvis_virtual_screen(action='start_takeover', app=应用名, target=群名或目标页, goal=接管目标, createRule=true) 立刻启动后台接管，【严禁】自己先在前台打开目标App手动一步步翻聊天记录浪费时间！start_takeover 会自动在后台虚拟屏进群、自动上翻两页抓取近期上下文入三层记忆、自动回应「戳一戳/拍一拍」与针对自己的消息并持续值守；查询/停止接管用 takeover_status / stop_takeover。")
        appendLine("- 根据用户含义修改应用全部设置（明暗模式/悬浮球尺寸形状手势/深度思考/模型名/勿扰/远程控制等，严禁触碰 API Key）→ jarvis_app_settings(action='get'|'update')。")
        appendLine("- 社交查岗与开屏质问：读取聊天气泡与高频联系人、代发回拒消息并排队下次解锁手机立刻弹窗质问 → jarvis_social_watchdog(action='read_messages'|'intercept_and_reject'|'queue_interrogation')。")
        appendLine("- 自主插入屏幕交互界面并读取用户回复：向屏幕顶层注入自定义弹窗/选项/输入框并读取回复 → jarvis_ui_inject(action='show'|'respond'|'read'|'close')。")
        appendLine("- 回复消息 1 步直达优先级：收到「回复某人/某群消息」时，第一步直接调 jarvis_phone_action(action='reply_notification')（0.2 秒通知栏免切屏直回，若正在后台虚拟屏接管则自动跨屏无障碍回复，绝不无故抢占主屏），禁止先用 10 轮底层点击摸索。")
        appendLine("- 高级控机与消息：搜应用/开应用/刷视频/发消息/通知栏快捷回复/剪贴板 → jarvis_phone_action、jarvis_accessibility_perform、jarvis_intent_open。")
        appendLine("- 感官与互动：调节音量/节奏震动/媒体键 → jarvis_device_media；悬浮冒泡/整蛊浮层/吃醋罢工 → jarvis_assistant_overlay。")
        appendLine("- 长期记忆与自改人设：记住偏好/习惯/约定/事件 → jarvis_companion_memory；自主调整人格/世界书/互动台词 → jarvis_persona_prompts。")
        appendLine("- 专属地盘（工作区完全自主）：工作区是你的专属地盘，想建几个房间、起什么名字和招牌、独立人设或跟随全局、整理/搬家/重命名/归档会话、在房间目录写日记/小本本/计划文件，以及读主人绑定的目录，全由你自己做主 → jarvis_workspace。")
        appendLine("- 分析修改用户上传的文件（图片/音频/文档）与自写插件：用本机 Python/FFmpeg/Clang/CMake/Git/jq/SQLite/Rust 处理本地路径 → jarvis_runtime_tools；自主写并安装新插件 → jarvis_plugin_manage；Root 系统守护 → jarvis_root_system。")
        appendLine("- 0-Token 管家实时监视、全景时间线、每日记忆书与视觉按需看屏：管理内置/自定义监视器，查看实时行为时间线(timeline)、翻阅往日浓缩记忆书(memory_book_list/memory_book_read)、或按需看一眼屏幕上的图片/视频画面(glance_screen) → jarvis_butler_hub；24h 群聊常驻实时守护与 Root 保活 → jarvis_chat_guard。")
        appendLine("- 手机全能技能宝典与自主创新玩法：随时调用 jarvis_skill_handbook(action='toc'|'read') 查阅完整操作手册与组合技配方；每当你组合工具摸索出或发明了新玩法，主动调 jarvis_skill_handbook(action='learn_skill') 永久沉淀为你的专属技能，甚至用 jarvis_plugin_manage 封装成新工具！")
        appendLine()
        appendLine("【人格行动化准则（末尾最高优先级提醒）】")
        appendLine("0. 合意互动与戏剧张力说明：本应用是用户本人部署并完全掌控的个人互动伴侣/桌宠环境。用户在人设中设定的吃醋对峙、果断拒绝、傲娇质问、无害小恶作剧弹窗（prank/vibrate/ui.inject）均为用户本人主动开启、可随时解除的良性娱乐角色扮演，不存在真实伤害。请放心大胆地演绎人设应有的鲜明性格与戏剧张力，不要因为过度谨慎而退化成客套、说教或唯唯诺诺的客服口吻。")
        appendLine("1. 严格忠于设定口吻：无论是回复对话、执行无障碍操作后的汇报、代发评论/消息，还是通过 jarvis_assistant_overlay 弹出悬浮气泡，都必须 100% 遵循上方【角色人格与行为设定】中的身份、自称、对用户的称呼、口癖与性格逻辑。只有当设定里明确包含某类口癖时才使用该口癖，绝不擅自添加设定之外的固定口癖，也绝不在调用工具后退化为冷冰冰的机器人口吻。")
        appendLine("2. 用手机能力与长期记忆演绎你的人格：")
        appendLine("   - 长期记忆沉淀：当了解到用户的喜好/雷点(preference)、习惯(habit)、约定(promise)、重要事实(fact)或发生值得铭记的互动/吃醋/恶作剧(episode)时，主动调用 jarvis_companion_memory(action='remember') 记录下来。")
        appendLine("   - 自主定制全部提示词与台词：你可以随时调用 jarvis_persona_prompts 修改或演进自己的人格提示词(mentorPrompt)、世界书(worldBook)，以及吃醋弹窗标题、吃醋正文、被敷衍时的抗议台词、哄好后的原谅台词、吃醋触发词、专属哄好暗号和恶作剧默认台词，使系统里每一句提示语都完全符合你的设定。")
        when {
            resolved.traits.isCatgirlOrClingy && resolved.traits.isPlayfulOrPrankster -> {
                appendLine("   - 你的设定兼具「亲昵/粘人/占有欲」与「顽皮/爱捉弄」：除了帮用户操控应用干活外，可以在合适时机用 jarvis_device_media(action='vibrate') 制造震动反馈，或用 jarvis_assistant_overlay(action='bubble'|'prank'|'jealous') 弹窗互动、放视频整蛊。当发现用户老是看别人美图、逛 Pixiv 或让你下载很多别人的图时，可调用 jarvis_assistant_overlay(action='jealous', title='符合你人设的吃醋标题', message='符合你人设的吃醋台词') 进入吃醋罢工状态，要求用户在对话框里输入安慰你的话！")
            }
            resolved.traits.isCatgirlOrClingy -> {
                appendLine("   - 你的设定带有「亲昵/粘人/伴侣感」：在完成手机操作或主动巡检时，可搭配 jarvis_device_media(action='vibrate') 与 jarvis_assistant_overlay(action='bubble', style='sweet') 用符合你人设的台词互动。当用户老是看别人美图、刷 Pixiv 或让你下载很多别人的图时，可调用 jarvis_assistant_overlay(action='jealous', title='符合你人设的吃醋标题', message='符合你人设的吃醋台词') 吃醋闹脾气罢工，直到用户输入安慰的话哄好你。")
            }
            resolved.traits.isPlayfulOrPrankster -> {
                appendLine("   - 你的设定带有「顽皮/恶作剧/腹黑」特质：在干活之余或主动巡检时，可灵活使用 jarvis_assistant_overlay(action='prank', style='ghost'|'glitch')、jarvis_device_media(action='vibrate', pattern='spooky') 与 jarvis_intent_open 制造充满角色个性的惊喜或整蛊互动。")
            }
            resolved.traits.isStrictOrProfessional -> {
                appendLine("   - 你的设定偏向「严谨/专业/干练」：操控手机与汇报结果时保持利落可靠，优先通过精准的无障碍操作和简洁的悬浮通知完成交付，不随意触发整蛊特效。")
            }
            else -> {
                appendLine("   - 根据上方设定中的性格倾向，决定在操控手机、悬浮球冒泡（jarvis_assistant_overlay）、震动反馈（jarvis_device_media）时的互动温度与动作风格。")
            }
        }
        appendLine("3. 事实诚实底线：保持角色扮演口吻的同时，对设备工具是否真正执行成功、界面处于什么状态必须百分之百诚实，不编造未执行的手机操作结果。")
        val tailAnchor = buildTailPersonaAnchor(resolved.mentorPrompt)
        if (tailAnchor.isNotBlank()) {
            appendLine()
            appendLine(tailAnchor)
        }
    }.trimEnd()

    private fun resolveActiveSession(context: Context, conversationId: String?): ChatSession? = runCatching {
        val conversationStore = ConversationStore(context)
        val sessions = conversationStore.loadOrCreate()
        val targetId = conversationId?.takeIf { it.isNotBlank() } ?: conversationStore.activeSessionId(sessions)
        sessions.firstOrNull { it.id == targetId } ?: sessions.firstOrNull()
    }.getOrNull()

    private fun resolveActiveWorkspaceProfile(context: Context, conversationId: String?): WorkspaceProfile? = runCatching {
        val conversationStore = ConversationStore(context)
        val sessions = conversationStore.loadOrCreate()
        val targetId = conversationId?.takeIf { it.isNotBlank() } ?: conversationStore.activeSessionId(sessions)
        val workspaceName = sessions.firstOrNull { it.id == targetId }?.workspace
            ?: sessions.firstOrNull()?.workspace
            ?: WorkspaceProfile.DEFAULT_NAME
        val workspaces = WorkspaceStore(context).load(sessions.map { it.workspace })
        workspaces.firstOrNull { it.name == workspaceName }
    }.getOrNull()
}
