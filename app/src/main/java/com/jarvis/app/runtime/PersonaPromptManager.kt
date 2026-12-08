package com.jarvis.app.runtime

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class DynamicPromptConfig(
    val jealousyTitle: String = "吃醋生气了！暂停帮你操作！",
    val jealousyBodyTemplate: String = "{reason}！\n在下方输入框里输入真诚温柔的安慰话哄好我之前，不帮你干活了！",
    val jealousyRejectFeedback: String = "💢 这才不是真心安慰的话！要好好夸我、说只喜欢我或温柔道歉才行！",
    val jealousyForgiveReply: String = "既然你都这么温柔地哄我了，这次就勉强原谅你啦♡ 下次不准只盯着别人的美图看那么久了！",
    val jealousyStrikeReplyTemplate: String = "💢 还在吃醋生气中（{reason}）！现在罢工不给你用，必须在对话框里输入真诚温柔的安慰话哄好我才行！",
    val jealousyThreshold: Int = 3,
    val customTriggerKeywords: List<String> = emptyList(),
    val customCoaxKeywords: List<String> = emptyList(),
    val prankDefaultTitle: String = "恶作剧突袭！",
    val prankDefaultMessage: String = "有没有被吓一跳呀？快来看看我！",
    val proactiveSelfDirective: String = "",
    val unsavedSaveTitle: String = "差点就白写啦！帮你存好咯~",
    val unsavedSaveMessageTemplate: String = "刚才发现你在「{app}」没保存就想关掉，我已经眼疾手快帮你点下【{button}】救回来啦！",
    val unsavedSaveChoices: List<String> = listOf("真棒，摸摸头", "记一功，谢啦")
) {
    fun formatJealousyBody(reason: String): String =
        jealousyBodyTemplate.replace("{reason}", reason.ifBlank { "总是在看别人的美图" })

    fun formatStrikeReply(reason: String): String =
        jealousyStrikeReplyTemplate.replace("{reason}", reason.ifBlank { "总是在看别人的美图" })

    fun formatUnsavedSaveMessage(appLabel: String, buttonLabel: String): String =
        unsavedSaveMessageTemplate
            .replace("{app}", appLabel.ifBlank { "当前应用" })
            .replace("{button}", buttonLabel.ifBlank { "保存" })

    fun toJson(): JSONObject = JSONObject()
        .put("jealousyTitle", jealousyTitle)
        .put("jealousyBodyTemplate", jealousyBodyTemplate)
        .put("jealousyRejectFeedback", jealousyRejectFeedback)
        .put("jealousyForgiveReply", jealousyForgiveReply)
        .put("jealousyStrikeReplyTemplate", jealousyStrikeReplyTemplate)
        .put("jealousyThreshold", jealousyThreshold)
        .put("customTriggerKeywords", JSONArray(customTriggerKeywords))
        .put("customCoaxKeywords", JSONArray(customCoaxKeywords))
        .put("prankDefaultTitle", prankDefaultTitle)
        .put("prankDefaultMessage", prankDefaultMessage)
        .put("proactiveSelfDirective", proactiveSelfDirective)
        .put("unsavedSaveTitle", unsavedSaveTitle)
        .put("unsavedSaveMessageTemplate", unsavedSaveMessageTemplate)
        .put("unsavedSaveChoices", JSONArray(unsavedSaveChoices))

    companion object {
        fun fromJson(json: JSONObject): DynamicPromptConfig {
            fun readList(key: String): List<String> {
                val arr = json.optJSONArray(key) ?: return emptyList()
                return (0 until arr.length()).mapNotNull { arr.optString(it)?.trim()?.takeIf { s -> s.isNotEmpty() } }
            }
            val defaults = DynamicPromptConfig()
            return DynamicPromptConfig(
                jealousyTitle = json.optString("jealousyTitle", defaults.jealousyTitle).ifBlank { defaults.jealousyTitle },
                jealousyBodyTemplate = json.optString("jealousyBodyTemplate", defaults.jealousyBodyTemplate).ifBlank { defaults.jealousyBodyTemplate },
                jealousyRejectFeedback = json.optString("jealousyRejectFeedback", defaults.jealousyRejectFeedback).ifBlank { defaults.jealousyRejectFeedback },
                jealousyForgiveReply = json.optString("jealousyForgiveReply", defaults.jealousyForgiveReply).ifBlank { defaults.jealousyForgiveReply },
                jealousyStrikeReplyTemplate = json.optString("jealousyStrikeReplyTemplate", defaults.jealousyStrikeReplyTemplate).ifBlank { defaults.jealousyStrikeReplyTemplate },
                jealousyThreshold = json.optInt("jealousyThreshold", defaults.jealousyThreshold).coerceIn(1, 20),
                customTriggerKeywords = readList("customTriggerKeywords"),
                customCoaxKeywords = readList("customCoaxKeywords"),
                prankDefaultTitle = json.optString("prankDefaultTitle", defaults.prankDefaultTitle).ifBlank { defaults.prankDefaultTitle },
                prankDefaultMessage = json.optString("prankDefaultMessage", defaults.prankDefaultMessage).ifBlank { defaults.prankDefaultMessage },
                proactiveSelfDirective = json.optString("proactiveSelfDirective", ""),
                unsavedSaveTitle = json.optString("unsavedSaveTitle", defaults.unsavedSaveTitle).ifBlank { defaults.unsavedSaveTitle },
                unsavedSaveMessageTemplate = json.optString("unsavedSaveMessageTemplate", defaults.unsavedSaveMessageTemplate).ifBlank { defaults.unsavedSaveMessageTemplate },
                unsavedSaveChoices = readList("unsavedSaveChoices").ifEmpty { defaults.unsavedSaveChoices }
            )
        }
    }
}

/**
 * 允许 AI 自行读取与修改全局/工作区人格提示词、世界书，以及吃醋/哄好/恶作剧/主动心跳中的每一句提示词与判定词库。
 */
class PersonaPromptManager(private val context: Context) {
    private val file = File(context.filesDir, "jarvis/persona-prompts.json")
    private val prefs = context.getSharedPreferences("jarvis_config", Context.MODE_PRIVATE)

    fun loadDynamicPrompts(): DynamicPromptConfig = synchronized(lock) {
        runCatching {
            if (file.isFile) DynamicPromptConfig.fromJson(JSONObject(file.readText())) else DynamicPromptConfig()
        }.getOrDefault(DynamicPromptConfig())
    }

    fun saveDynamicPrompts(config: DynamicPromptConfig): DynamicPromptConfig = synchronized(lock) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(config.toJson().toString(2))
            if (!tmp.renameTo(file)) {
                file.writeText(config.toJson().toString(2))
                tmp.delete()
            }
        }
        config
    }

    fun executeCapability(arguments: JSONObject): CapabilityResult {
        val action = arguments.optString("action", "get").trim().lowercase()
        return when (action) {
            "get", "status" -> {
                val resolved = PersonaResolver.resolve(context)
                val dynamic = loadDynamicPrompts()
                CapabilityResult(
                    true,
                    "已读取当前生效的人格提示词、世界书与全部互动提示词配置",
                    JSONObject()
                        .put("activeWorkspace", resolved.workspaceName)
                        .put("effectiveMentorPrompt", resolved.mentorPrompt)
                        .put("effectiveWorldBook", resolved.worldBook)
                        .put("globalMentorPrompt", prefs.getString("mentorPrompt", "").orEmpty())
                        .put("globalWorldBook", prefs.getString("worldBook", "").orEmpty())
                        .put("dynamicPrompts", dynamic.toJson())
                )
            }
            "update_persona" -> {
                val scope = arguments.optString("scope", "active").trim().lowercase()
                val mode = arguments.optString("mode", "replace").trim().lowercase()
                val newPersona = if (arguments.has("mentorPrompt")) arguments.optString("mentorPrompt").trim() else null
                val newWorldBook = if (arguments.has("worldBook")) arguments.optString("worldBook").trim() else null
                if (newPersona == null && newWorldBook == null) {
                    return CapabilityResult(false, "update_persona 需要提供 mentorPrompt 或 worldBook")
                }

                if (scope == "global") {
                    val curP = prefs.getString("mentorPrompt", "").orEmpty()
                    val curW = prefs.getString("worldBook", "").orEmpty()
                    val updatedP = when {
                        newPersona == null -> curP
                        mode == "append" && curP.isNotBlank() -> "$curP\n$newPersona"
                        else -> newPersona
                    }
                    val updatedW = when {
                        newWorldBook == null -> curW
                        mode == "append" && curW.isNotBlank() -> "$curW\n$newWorldBook"
                        else -> newWorldBook
                    }
                    prefs.edit().putString("mentorPrompt", updatedP).putString("worldBook", updatedW).apply()
                    CapabilityResult(
                        true,
                        "已更新全局人格提示词与世界书",
                        JSONObject().put("scope", "global").put("mentorPrompt", updatedP).put("worldBook", updatedW)
                    )
                } else {
                    val resolved = PersonaResolver.resolve(context)
                    val targetName = arguments.optString("workspace", resolved.workspaceName).trim()
                        .ifBlank { resolved.workspaceName }
                    val store = WorkspaceStore(context)
                    val profiles = store.load()
                    val target = profiles.firstOrNull { it.name == targetName } ?: WorkspaceProfile(targetName)
                    val baseP = if (target.useGlobalPersona) prefs.getString("mentorPrompt", "").orEmpty() else target.mentorPrompt
                    val baseW = if (target.useGlobalPersona) prefs.getString("worldBook", "").orEmpty() else target.worldBook
                    val updatedP = when {
                        newPersona == null -> baseP
                        mode == "append" && baseP.isNotBlank() -> "$baseP\n$newPersona"
                        else -> newPersona
                    }
                    val updatedW = when {
                        newWorldBook == null -> baseW
                        mode == "append" && baseW.isNotBlank() -> "$baseW\n$newWorldBook"
                        else -> newWorldBook
                    }
                    if (target.useGlobalPersona && arguments.optBoolean("keepGlobalLinked", true)) {
                        prefs.edit().putString("mentorPrompt", updatedP).putString("worldBook", updatedW).apply()
                    } else {
                        val updatedProfile = target.copy(
                            useGlobalPersona = false,
                            mentorPrompt = updatedP,
                            worldBook = updatedW
                        )
                        store.save(profiles.filterNot { it.name == targetName } + updatedProfile)
                    }
                    CapabilityResult(
                        true,
                        "已更新工作区「$targetName」的人格提示词与世界书",
                        JSONObject().put("workspace", targetName).put("mentorPrompt", updatedP).put("worldBook", updatedW)
                    )
                }
            }
            "update_jealousy_prompts" -> {
                val cur = loadDynamicPrompts()
                fun readOptList(key: String, fallback: List<String>): List<String> {
                    val arr = arguments.optJSONArray(key) ?: return fallback
                    return (0 until arr.length()).mapNotNull { arr.optString(it)?.trim()?.takeIf { s -> s.isNotEmpty() } }
                }
                val updated = saveDynamicPrompts(
                    cur.copy(
                        jealousyTitle = arguments.optString("jealousyTitle", cur.jealousyTitle).ifBlank { cur.jealousyTitle },
                        jealousyBodyTemplate = arguments.optString("jealousyBodyTemplate", cur.jealousyBodyTemplate).ifBlank { cur.jealousyBodyTemplate },
                        jealousyRejectFeedback = arguments.optString("jealousyRejectFeedback", cur.jealousyRejectFeedback).ifBlank { cur.jealousyRejectFeedback },
                        jealousyForgiveReply = arguments.optString("jealousyForgiveReply", cur.jealousyForgiveReply).ifBlank { cur.jealousyForgiveReply },
                        jealousyStrikeReplyTemplate = arguments.optString("jealousyStrikeReplyTemplate", cur.jealousyStrikeReplyTemplate).ifBlank { cur.jealousyStrikeReplyTemplate },
                        jealousyThreshold = arguments.optInt("jealousyThreshold", cur.jealousyThreshold).coerceIn(1, 20),
                        customTriggerKeywords = readOptList("customTriggerKeywords", cur.customTriggerKeywords),
                        customCoaxKeywords = readOptList("customCoaxKeywords", cur.customCoaxKeywords)
                    )
                )
                CapabilityResult(true, "已按当前人设更新吃醋/哄好台词模板与判定词库", updated.toJson())
            }
            "update_prank_prompts" -> {
                val cur = loadDynamicPrompts()
                val updated = saveDynamicPrompts(
                    cur.copy(
                        prankDefaultTitle = arguments.optString("prankDefaultTitle", cur.prankDefaultTitle).ifBlank { cur.prankDefaultTitle },
                        prankDefaultMessage = arguments.optString("prankDefaultMessage", cur.prankDefaultMessage).ifBlank { cur.prankDefaultMessage },
                        proactiveSelfDirective = if (arguments.has("proactiveSelfDirective")) arguments.optString("proactiveSelfDirective").trim() else cur.proactiveSelfDirective
                    )
                )
                CapabilityResult(true, "已更新恶作剧默认台词与主动心跳自我指令", updated.toJson())
            }
            "update_unsaved_save_prompts" -> {
                val cur = loadDynamicPrompts()
                val choicesArr = arguments.optJSONArray("unsavedSaveChoices")
                val nextChoices = if (choicesArr != null) {
                    (0 until choicesArr.length()).mapNotNull { choicesArr.optString(it)?.trim()?.takeIf { s -> s.isNotEmpty() } }
                        .ifEmpty { cur.unsavedSaveChoices }
                } else cur.unsavedSaveChoices
                val updated = saveDynamicPrompts(
                    cur.copy(
                        unsavedSaveTitle = arguments.optString("unsavedSaveTitle", cur.unsavedSaveTitle).ifBlank { cur.unsavedSaveTitle },
                        unsavedSaveMessageTemplate = arguments.optString("unsavedSaveMessageTemplate", cur.unsavedSaveMessageTemplate).ifBlank { cur.unsavedSaveMessageTemplate },
                        unsavedSaveChoices = nextChoices
                    )
                )
                CapabilityResult(true, "已按当前人设更新未保存抢救弹窗台词与讨夸按钮模板", updated.toJson())
            }
            "reset_defaults" -> {
                val reset = saveDynamicPrompts(DynamicPromptConfig())
                CapabilityResult(true, "已恢复默认互动提示词模板", reset.toJson())
            }
            else -> CapabilityResult(false, "未知的 persona.prompts action：$action")
        }
    }

    companion object {
        private val lock = Any()
    }
}
