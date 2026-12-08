package com.jarvis.app.runtime

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/**
 * 一个风味工作区的档案。
 *
 * 新增字段一律带默认值，[fromJson] 用 optXxx 读取，因此旧版 workspaces.json
 * （只有 name/useGlobalPersona/mentorPrompt/worldBook）读进来会自动补齐为新值。
 *
 * @property archived true 表示已归档：设置/工作区列表默认不显示，数据（档案 + 对话）全部保留。
 * @property dirUri SAF 目录的持久化 URI（TakePersistableUriPermission 之后可长期读），空串表示未绑定。
 * @property dirLabel 目录显示名，仅用于界面；空串时由界面回退到「未绑定」文案。
 * @property description AI 或用户为该工作区写下的招牌 / 说明。
 * @property createdByAi true 表示由 AI 自主创建或接管安排的工作区。
 * @property updatedAt 最近更新时间戳（毫秒）。
 */
data class WorkspaceProfile(
    val name: String,
    val useGlobalPersona: Boolean = true,
    val mentorPrompt: String = "",
    val worldBook: String = "",
    val archived: Boolean = false,
    val dirUri: String = "",
    val dirLabel: String = "",
    val description: String = "",
    val createdByAi: Boolean = false,
    val updatedAt: Long = 0L
) {
    fun resolvedMentorPrompt(global: String): String =
        if (useGlobalPersona) global else mentorPrompt.ifBlank { global }

    fun resolvedWorldBook(global: String): String =
        if (useGlobalPersona) global else worldBook.ifBlank { global }

    /** 是否绑定了一个 SAF 目录（不代表权限仍然有效，权限由 MainActivity 检查 ContentResolver）。 */
    val hasDirectory: Boolean get() = dirUri.isNotBlank()

    fun toJson(): JSONObject = JSONObject()
        .put("name", name)
        .put("useGlobalPersona", useGlobalPersona)
        .put("mentorPrompt", mentorPrompt)
        .put("worldBook", worldBook)
        .put("archived", archived)
        .put("dirUri", dirUri)
        .put("dirLabel", dirLabel)
        .put("description", description)
        .put("createdByAi", createdByAi)
        .put("updatedAt", updatedAt)

    companion object {
        const val DEFAULT_NAME = "默认工作区"

        fun fromJson(json: JSONObject): WorkspaceProfile? {
            val name = json.optString("name").trim().takeIf { it.isNotEmpty() } ?: return null
            return WorkspaceProfile(
                name = name,
                useGlobalPersona = json.optBoolean("useGlobalPersona", true),
                mentorPrompt = json.optString("mentorPrompt"),
                worldBook = json.optString("worldBook"),
                archived = json.optBoolean("archived", false),
                dirUri = json.optString("dirUri").trim(),
                dirLabel = json.optString("dirLabel").trim(),
                description = json.optString("description").trim().take(240),
                createdByAi = json.optBoolean("createdByAi", false),
                updatedAt = json.optLong("updatedAt", 0L)
            )
        }
    }
}

/** Stores workspace settings separately from chat history so an empty workspace persists. */
class WorkspaceStore(private val rootDir: File) {
    constructor(context: Context) : this(context.applicationContext.filesDir)

    private val file = File(rootDir, "jarvis/workspaces.json")

    /** 全部工作区，含已归档；调用方自行按 [WorkspaceProfile.archived] 过滤显示。 */
    fun load(conversationWorkspaceNames: List<String> = emptyList()): List<WorkspaceProfile> = synchronized(lock) {
        val saved = runCatching {
            val array = JSONObject(file.readText()).optJSONArray("workspaces") ?: JSONArray()
            (0 until array.length()).mapNotNull { array.optJSONObject(it)?.let(WorkspaceProfile::fromJson) }
        }.getOrDefault(emptyList())
        val names = listOf(WorkspaceProfile.DEFAULT_NAME) + conversationWorkspaceNames
        val legacy = names.mapNotNull { name ->
            name.trim().takeIf { it.isNotEmpty() }?.let { WorkspaceProfile(it) }
        }
        val result = (saved + legacy).distinctBy { it.name.lowercase() }
        if (!file.isFile || result.size != saved.size) save(result)
        result
    }

    fun save(profiles: List<WorkspaceProfile>) = synchronized(lock) {
        val normalized = profiles.distinctBy { it.name.lowercase() }
        require(normalized.any { it.name == WorkspaceProfile.DEFAULT_NAME })
        file.parentFile?.mkdirs()
        val temporary = File(file.parentFile, "${file.name}.tmp")
        temporary.writeText(JSONObject().put("version", 2)
            .put("workspaces", JSONArray().also { array -> normalized.forEach { array.put(it.toJson()) } })
            .toString(2))
        if (!temporary.renameTo(file)) {
            file.writeText(temporary.readText())
            temporary.delete()
        }
        notifyChanged()
    }

    companion object {
        private val lock = Any()
        private val _changeVersion = MutableStateFlow(0L)
        val changeVersion: StateFlow<Long> = _changeVersion.asStateFlow()

        fun notifyChanged() {
            _changeVersion.value = _changeVersion.value + 1L
        }

        fun workspaceSlug(name: String): String {
            val trimmed = name.trim()
            val readable = trimmed.map { ch ->
                if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_' || ch == '-' || ch.code in 0x4E00..0x9FA5) {
                    ch
                } else '_'
            }.joinToString("").replace(Regex("_+"), "_").trim('_').take(24).ifBlank { "ws" }
            val hashBytes = MessageDigest.getInstance("SHA-256")
                .digest(trimmed.lowercase(Locale.ROOT).toByteArray(Charsets.UTF_8))
            val shortHash = hashBytes.take(4).joinToString("") { "%02x".format(it) }
            return "${readable}_${shortHash}"
        }

        fun turfRootDir(rootDir: File): File = File(rootDir, "jarvis/workspace-turf")

        fun workspaceDir(rootDir: File, workspaceName: String): File =
            File(turfRootDir(rootDir), workspaceSlug(workspaceName))

        fun workspaceDir(context: Context, workspaceName: String): File =
            workspaceDir(context.applicationContext.filesDir, workspaceName)

        fun renameWorkspaceDir(rootDir: File, oldName: String, newName: String): Boolean {
            if (oldName.trim() == newName.trim()) return false
            val src = workspaceDir(rootDir, oldName)
            val dst = workspaceDir(rootDir, newName)
            if (!src.exists() || src.canonicalPath == dst.canonicalPath || dst.exists()) return false
            dst.parentFile?.mkdirs()
            val moved = runCatching {
                if (src.renameTo(dst)) true
                else src.copyRecursively(dst, overwrite = false) && src.deleteRecursively()
            }.getOrDefault(false)
            if (moved) notifyChanged()
            return moved
        }
    }
}
