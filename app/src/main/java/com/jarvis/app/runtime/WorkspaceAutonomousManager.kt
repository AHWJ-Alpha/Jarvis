package com.jarvis.app.runtime

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.jarvis.ui.theme.WorkspaceFileView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * AI 自主工作区管家（「她的地盘，想怎么安排怎么安排」）：
 * - 自主查看、新建、改名、写招牌、配置独立人设/世界书、归档、删除、切换工作区；
 * - 自主整理会话（移动工作区、改标题、归档、删除）；
 * - 自主在每个工作区的专属小屋目录 (`jarvis/workspace-turf/<slug>/`) 里读写删笔记/日记/计划文件；
 * - 兼容只读查看用户 SAF 绑定的外部目录（若存在且持有持久化读权限）。
 */
object WorkspaceAutonomousManager {
    private const val MAX_TURF_DEPTH = 2
    private const val MAX_TURF_FILES = 60
    private const val MAX_FILE_BYTES = 256 * 1024
    private const val MAX_READ_CHARS = 16_000
    private const val MAX_PATH_CHARS = 160
    private const val MAX_UI_PREVIEW_CHARS = 4_000

    private val PREVIEWABLE_EXTENSIONS = setOf(
        "txt", "md", "markdown", "json", "jsonl", "csv", "log", "xml", "yaml", "yml", "ini", "toml",
        "properties", "gradle", "kts", "kt", "java", "py", "js", "ts", "sh", "html", "css"
    )

    private val writeLock = Any()

    private data class TurfFileEntry(
        val relativePath: String,
        val file: File,
        val sizeBytes: Long,
        val lastModified: Long
    )

    private data class BoundDirEntry(
        val name: String,
        val documentId: String,
        val mimeType: String?,
        val sizeBytes: Long,
        val isDirectory: Boolean,
        val lastModified: Long
    )

    fun executeCapability(context: Context, arguments: JSONObject): CapabilityResult {
        val rootDir = context.applicationContext.filesDir
        val workspaceStore = WorkspaceStore(context)
        val conversationStore = ConversationStore(context)
        return executeInternal(
            rootDir = rootDir,
            arguments = arguments,
            workspaceStore = workspaceStore,
            conversationStore = conversationStore,
            readActiveId = { sessions -> conversationStore.activeSessionId(sessions) },
            writeActiveId = { _, _ -> /* ConversationStore.save 已经同步写入 activeSessionId */ },
            context = context
        )
    }

    internal fun executeCapabilityForTest(
        rootDir: File,
        arguments: JSONObject,
        activeIdRef: () -> String? = { null },
        setActiveId: (String) -> Unit = {},
        context: Context? = null
    ): CapabilityResult {
        val workspaceStore = WorkspaceStore(rootDir)
        val conversationStore = ConversationStore(rootDir, prefs = null)
        return executeInternal(
            rootDir = rootDir,
            arguments = arguments,
            workspaceStore = workspaceStore,
            conversationStore = conversationStore,
            readActiveId = { sessions ->
                val cur = activeIdRef()?.takeIf { id -> sessions.any { it.id == id } }
                cur ?: sessions.firstOrNull()?.id.orEmpty()
            },
            writeActiveId = { sessions, activeId ->
                setActiveId(activeId)
            },
            context = context
        )
    }

    private fun executeInternal(
        rootDir: File,
        arguments: JSONObject,
        workspaceStore: WorkspaceStore,
        conversationStore: ConversationStore,
        readActiveId: (List<ChatSession>) -> String,
        writeActiveId: (List<ChatSession>, String) -> Unit,
        context: Context?
    ): CapabilityResult = synchronized(writeLock) {
        val action = arguments.optString("action", "status").trim().lowercase()
        val sessions = conversationStore.loadOrCreate()
        val workspaces = workspaceStore.load(sessions.map { it.workspace })
        val activeId = readActiveId(sessions)
        val activeWorkspace = sessions.firstOrNull { it.id == activeId }?.workspace
            ?: sessions.firstOrNull()?.workspace
            ?: WorkspaceProfile.DEFAULT_NAME

        return when (action) {
            "status", "list" -> handleStatus(rootDir, arguments, workspaces, sessions, activeId, activeWorkspace)
            "create" -> handleCreate(rootDir, arguments, workspaceStore, conversationStore, workspaces, sessions, activeId, writeActiveId, context)
            "update" -> handleUpdate(rootDir, arguments, workspaceStore, conversationStore, workspaces, sessions, activeId, writeActiveId, context)
            "archive", "unarchive" -> handleArchiveWorkspace(rootDir, arguments, workspaceStore, conversationStore, workspaces, sessions, activeId, archived = (action == "archive"), writeActiveId)
            "delete" -> handleDeleteWorkspace(rootDir, arguments, workspaceStore, conversationStore, workspaces, sessions, activeId, writeActiveId, context)
            "switch" -> handleSwitchWorkspace(arguments, conversationStore, workspaces, sessions, writeActiveId, context)
            "move_conversation" -> handleMoveConversation(rootDir, arguments, workspaceStore, conversationStore, workspaces, sessions, activeId, writeActiveId)
            "rename_conversation" -> handleRenameConversation(arguments, conversationStore, sessions, activeId, writeActiveId)
            "archive_conversation", "unarchive_conversation" -> handleArchiveConversation(arguments, conversationStore, sessions, activeId, archived = (action == "archive_conversation"), writeActiveId)
            "delete_conversation" -> handleDeleteConversation(arguments, conversationStore, sessions, activeId, writeActiveId, context)
            "list_files" -> handleListFiles(rootDir, arguments, workspaces, activeWorkspace, context)
            "read_file" -> handleReadFile(rootDir, arguments, workspaces, activeWorkspace, context)
            "write_file" -> handleWriteFile(rootDir, arguments, workspaceStore, workspaces, activeWorkspace)
            "delete_file" -> handleDeleteFile(rootDir, arguments, workspaces, activeWorkspace)
            else -> CapabilityResult(false, "未知 workspace.manage action：$action")
        }
    }

    private fun handleStatus(
        rootDir: File,
        arguments: JSONObject,
        workspaces: List<WorkspaceProfile>,
        sessions: List<ChatSession>,
        activeId: String,
        activeWorkspace: String
    ): CapabilityResult {
        val wsArray = JSONArray()
        for (ws in workspaces) {
            val convCount = sessions.count { it.workspace.equals(ws.name, ignoreCase = true) }
            val turfFiles = listTurfFiles(rootDir, ws.name)
            wsArray.put(JSONObject().apply {
                put("name", ws.name)
                put("description", ws.description)
                put("createdByAi", ws.createdByAi)
                put("archived", ws.archived)
                put("useGlobalPersona", ws.useGlobalPersona)
                put("hasCustomPersona", ws.mentorPrompt.isNotBlank())
                put("hasWorldBook", ws.worldBook.isNotBlank())
                put("hasBoundDir", ws.hasDirectory)
                put("dirLabel", ws.dirLabel)
                put("conversationCount", convCount)
                put("turfFileCount", turfFiles.size)
                put("turfFiles", JSONArray(turfFiles.take(10).map { it.relativePath }))
                put("isCurrent", ws.name == activeWorkspace)
                put("updatedAt", ws.updatedAt)
            })
        }

        val limit = arguments.optInt("limit", 30).coerceIn(1, 100)
        val convArray = JSONArray()
        for (s in sessions.take(limit)) {
            convArray.put(JSONObject().apply {
                put("id", s.id)
                put("title", s.title)
                put("workspace", s.workspace)
                put("messageCount", s.messages.size)
                put("archived", s.isArchived)
                put("updatedAt", s.updatedAt)
            })
        }

        val data = JSONObject()
            .put("activeWorkspace", activeWorkspace)
            .put("activeConversationId", activeId)
            .put("workspaceCount", workspaces.size)
            .put("workspaces", wsArray)
            .put("conversations", convArray)

        return CapabilityResult(true, "当前所在工作区「$activeWorkspace」，共 ${workspaces.size} 个工作区、${sessions.size} 个会话", data)
    }

    private fun handleCreate(
        rootDir: File,
        arguments: JSONObject,
        workspaceStore: WorkspaceStore,
        conversationStore: ConversationStore,
        workspaces: List<WorkspaceProfile>,
        sessions: List<ChatSession>,
        activeId: String,
        writeActiveId: (List<ChatSession>, String) -> Unit,
        context: Context?
    ): CapabilityResult {
        val rawName = arguments.optString("name", "").trim().take(40)
        if (rawName.isEmpty()) return CapabilityResult(false, "工作区名称 name 不能为空")
        val existing = workspaces.firstOrNull { it.name.equals(rawName, ignoreCase = true) }
        val upsert = arguments.optBoolean("upsert", false)
        if (existing != null && !upsert) {
            return CapabilityResult(false, "工作区「${existing.name}」已存在；如需修改请用 action=update 或传 upsert=true")
        }

        val noteContent = arguments.optString("initialNoteContent", "")
        val notePath = arguments.optString("initialNoteTitle", "").trim().ifBlank { "README.md" }
        val finalName = existing?.name ?: rawName
        if (noteContent.isNotBlank()) {
            val pathCheck = resolveTurfFile(rootDir, finalName, notePath)
            if (pathCheck.isFailure) {
                return CapabilityResult(false, pathCheck.exceptionOrNull()?.message ?: "初始文件路径不合法")
            }
            if (noteContent.toByteArray(Charsets.UTF_8).size > MAX_FILE_BYTES) {
                return CapabilityResult(false, "初始笔记超过 ${MAX_FILE_BYTES / 1024}KB 上限")
            }
        }

        val now = System.currentTimeMillis()
        val description = if (arguments.has("description")) {
            arguments.optString("description").trim().take(240)
        } else {
            existing?.description.orEmpty()
        }
        val mentorPrompt = if (arguments.has("mentorPrompt")) {
            arguments.optString("mentorPrompt").trim()
        } else {
            existing?.mentorPrompt.orEmpty()
        }
        val worldBook = if (arguments.has("worldBook")) {
            arguments.optString("worldBook").trim()
        } else {
            existing?.worldBook.orEmpty()
        }
        val useGlobal = when {
            arguments.has("useGlobalPersona") -> arguments.optBoolean("useGlobalPersona", true)
            mentorPrompt.isNotBlank() || worldBook.isNotBlank() -> false
            else -> existing?.useGlobalPersona ?: true
        }

        val profile = (existing ?: WorkspaceProfile(name = finalName)).copy(
            name = finalName,
            useGlobalPersona = useGlobal,
            mentorPrompt = mentorPrompt,
            worldBook = worldBook,
            archived = false,
            description = description,
            createdByAi = true,
            updatedAt = now
        )

        val nextWorkspaces = (workspaces.filterNot { it.name.equals(finalName, ignoreCase = true) } + profile)
            .sortedWith(compareBy<WorkspaceProfile> { it.name != WorkspaceProfile.DEFAULT_NAME }.thenBy { it.name })
        workspaceStore.save(nextWorkspaces)
        WorkspaceStore.workspaceDir(rootDir, finalName).mkdirs()

        var noteWritten = ""
        if (noteContent.isNotBlank()) {
            val writeRes = writeTurfFileInternal(rootDir, finalName, notePath, noteContent, append = false)
            if (!writeRes.ok) return writeRes
            noteWritten = notePath
            WorkspaceStore.notifyChanged()
        }

        var switchedSessionId = activeId
        val switchTo = arguments.optBoolean("switchTo", false)
        if (switchTo) {
            val targetSession = sessions.firstOrNull { it.workspace == finalName && !it.isArchived }
                ?: ChatSession(workspace = finalName, updatedAt = now)
            val nextSessions = if (sessions.any { it.id == targetSession.id }) sessions else listOf(targetSession) + sessions
            conversationStore.save(nextSessions, targetSession.id)
            writeActiveId(nextSessions, targetSession.id)
            switchedSessionId = targetSession.id
        }

        if (context != null) {
            CognitiveWorldModel.recordEventSummary(
                context = context,
                type = "workspace.create",
                source = "ai_turf",
                summary = if (existing == null) "AI 新建专属工作区「$finalName」" else "AI 更新专属工作区「$finalName」",
                importance = 0.65,
                nowMs = now
            )
        }

        val data = JSONObject()
            .put("workspace", profile.toJson())
            .put("switched", switchTo)
            .put("activeConversationId", switchedSessionId)
            .put("turfDir", WorkspaceStore.workspaceDir(rootDir, finalName).name)
        if (noteWritten.isNotEmpty()) data.put("initialNotePath", noteWritten)

        val verb = if (existing == null) "已布置新地盘" else "已更新地盘"
        return CapabilityResult(true, "$verb「$finalName」" + if (noteWritten.isNotEmpty()) "，并写好了「$noteWritten」" else "", data)
    }

    private fun handleUpdate(
        rootDir: File,
        arguments: JSONObject,
        workspaceStore: WorkspaceStore,
        conversationStore: ConversationStore,
        workspaces: List<WorkspaceProfile>,
        sessions: List<ChatSession>,
        activeId: String,
        writeActiveId: (List<ChatSession>, String) -> Unit,
        context: Context?
    ): CapabilityResult {
        val rawName = arguments.optString("name", "").trim()
        if (rawName.isEmpty()) return CapabilityResult(false, "工作区名称 name 不能为空")
        val existing = workspaces.firstOrNull { it.name.equals(rawName, ignoreCase = true) }
            ?: return CapabilityResult(false, "找不到工作区「$rawName」")

        val requestedNewName = arguments.optString("newName", "").trim().take(40)
        val renaming = requestedNewName.isNotEmpty() && requestedNewName != existing.name
        if (renaming) {
            if (existing.name == WorkspaceProfile.DEFAULT_NAME) {
                return CapabilityResult(false, "默认工作区不可改名")
            }
            if (workspaces.any { it !== existing && it.name.equals(requestedNewName, ignoreCase = true) }) {
                return CapabilityResult(false, "目标工作区名称「$requestedNewName」已存在")
            }
        }

        val now = System.currentTimeMillis()
        val targetName = if (renaming) requestedNewName else existing.name
        val description = if (arguments.has("description")) {
            arguments.optString("description").trim().take(240)
        } else existing.description
        val mentorPrompt = if (arguments.has("mentorPrompt")) {
            arguments.optString("mentorPrompt").trim()
        } else existing.mentorPrompt
        val worldBook = if (arguments.has("worldBook")) {
            arguments.optString("worldBook").trim()
        } else existing.worldBook
        val useGlobal = when {
            arguments.has("useGlobalPersona") -> arguments.optBoolean("useGlobalPersona", true)
            (arguments.has("mentorPrompt") || arguments.has("worldBook")) &&
                (mentorPrompt.isNotBlank() || worldBook.isNotBlank()) -> false
            else -> existing.useGlobalPersona
        }

        val updatedProfile = existing.copy(
            name = targetName,
            description = description,
            mentorPrompt = mentorPrompt,
            worldBook = worldBook,
            useGlobalPersona = useGlobal,
            updatedAt = now
        )

        if (renaming) {
            WorkspaceStore.renameWorkspaceDir(rootDir, existing.name, targetName)
            val updatedSessions = sessions.map { s ->
                if (s.workspace == existing.name) s.copy(workspace = targetName) else s
            }
            if (updatedSessions != sessions) {
                conversationStore.save(updatedSessions, activeId)
                writeActiveId(updatedSessions, activeId)
            }
        }

        val nextWorkspaces = (workspaces.filterNot { it.name == existing.name } + updatedProfile)
            .sortedWith(compareBy<WorkspaceProfile> { it.name != WorkspaceProfile.DEFAULT_NAME }.thenBy { it.name })
        workspaceStore.save(nextWorkspaces)

        if (context != null) {
            CognitiveWorldModel.recordEventSummary(
                context = context,
                type = "workspace.update",
                source = "ai_turf",
                summary = if (renaming) "AI 将工作区「${existing.name}」改名为「$targetName」" else "AI 调整了工作区「$targetName」的招牌/设定",
                importance = 0.55,
                nowMs = now
            )
        }

        return CapabilityResult(
            true,
            if (renaming) "已将「${existing.name}」改名为「$targetName」" else "已更新工作区「$targetName」",
            JSONObject().put("workspace", updatedProfile.toJson())
        )
    }

    private fun handleArchiveWorkspace(
        rootDir: File,
        arguments: JSONObject,
        workspaceStore: WorkspaceStore,
        conversationStore: ConversationStore,
        workspaces: List<WorkspaceProfile>,
        sessions: List<ChatSession>,
        activeId: String,
        archived: Boolean,
        writeActiveId: (List<ChatSession>, String) -> Unit
    ): CapabilityResult {
        val rawName = arguments.optString("name", "").trim()
        if (rawName.isEmpty()) return CapabilityResult(false, "工作区名称 name 不能为空")
        val existing = workspaces.firstOrNull { it.name.equals(rawName, ignoreCase = true) }
            ?: return CapabilityResult(false, "找不到工作区「$rawName」")
        if (archived && existing.name == WorkspaceProfile.DEFAULT_NAME) {
            return CapabilityResult(false, "默认工作区不能归档")
        }

        val now = System.currentTimeMillis()
        val nextWorkspaces = workspaces.map { ws ->
            if (ws.name == existing.name) ws.copy(archived = archived, updatedAt = now) else ws
        }
        workspaceStore.save(nextWorkspaces)

        var nextActiveId = activeId
        if (archived) {
            val activeSession = sessions.firstOrNull { it.id == activeId }
            if (activeSession != null && activeSession.workspace == existing.name) {
                val archivedWsNames = nextWorkspaces.filter { it.archived }.map { it.name }.toSet()
                val fallback = ConversationStore.visibleSessions(sessions)
                    .firstOrNull { it.workspace !in archivedWsNames }
                val target = fallback ?: ChatSession(workspace = WorkspaceProfile.DEFAULT_NAME, updatedAt = now)
                val nextSessions = if (fallback != null) sessions else listOf(target) + sessions
                nextActiveId = target.id
                conversationStore.save(nextSessions, nextActiveId)
                writeActiveId(nextSessions, nextActiveId)
            }
        }

        return CapabilityResult(
            true,
            if (archived) "已归档工作区「${existing.name}」" else "已还原工作区「${existing.name}」",
            JSONObject().put("name", existing.name).put("archived", archived).put("activeConversationId", nextActiveId)
        )
    }

    private fun handleDeleteWorkspace(
        rootDir: File,
        arguments: JSONObject,
        workspaceStore: WorkspaceStore,
        conversationStore: ConversationStore,
        workspaces: List<WorkspaceProfile>,
        sessions: List<ChatSession>,
        activeId: String,
        writeActiveId: (List<ChatSession>, String) -> Unit,
        context: Context?
    ): CapabilityResult {
        val rawName = arguments.optString("name", "").trim()
        if (rawName.isEmpty()) return CapabilityResult(false, "工作区名称 name 不能为空")
        val existing = workspaces.firstOrNull { it.name.equals(rawName, ignoreCase = true) }
            ?: return CapabilityResult(false, "找不到工作区「$rawName」")
        if (existing.name == WorkspaceProfile.DEFAULT_NAME) {
            return CapabilityResult(false, "默认工作区不能删除")
        }

        val requestedMoveTo = arguments.optString("moveConversationsTo", "").trim()
        val moveTarget = workspaces.firstOrNull {
            requestedMoveTo.isNotEmpty() && !it.name.equals(existing.name, ignoreCase = true) && it.name.equals(requestedMoveTo, ignoreCase = true)
        }?.name ?: WorkspaceProfile.DEFAULT_NAME

        var movedCount = 0
        val nextSessions = sessions.map { s ->
            if (s.workspace == existing.name) {
                movedCount++
                s.copy(workspace = moveTarget)
            } else s
        }
        if (movedCount > 0) {
            conversationStore.save(nextSessions, activeId)
            writeActiveId(nextSessions, activeId)
        }

        val remaining = workspaces.filterNot { it.name == existing.name }
        workspaceStore.save(remaining)

        val deleteFiles = arguments.optBoolean("deleteFiles", false)
        var filesRemoved = false
        if (deleteFiles) {
            val turfDir = WorkspaceStore.workspaceDir(rootDir, existing.name)
            if (turfDir.exists()) {
                filesRemoved = turfDir.deleteRecursively()
                WorkspaceStore.notifyChanged()
            }
        }

        if (context != null) {
            CognitiveWorldModel.recordEventSummary(
                context = context,
                type = "workspace.delete",
                source = "ai_turf",
                summary = "AI 撤掉了工作区「${existing.name}」（$movedCount 个会话迁至「$moveTarget」）",
                importance = 0.55
            )
        }

        return CapabilityResult(
            true,
            "已删除工作区「${existing.name}」（$movedCount 个对话移至「$moveTarget」" + if (filesRemoved) "，并清理了小屋文件" else "）",
            JSONObject()
                .put("deleted", existing.name)
                .put("movedConversationsTo", moveTarget)
                .put("movedCount", movedCount)
                .put("filesRemoved", filesRemoved)
        )
    }

    private fun handleSwitchWorkspace(
        arguments: JSONObject,
        conversationStore: ConversationStore,
        workspaces: List<WorkspaceProfile>,
        sessions: List<ChatSession>,
        writeActiveId: (List<ChatSession>, String) -> Unit,
        context: Context?
    ): CapabilityResult {
        val rawName = arguments.optString("name", "").trim()
        if (rawName.isEmpty()) return CapabilityResult(false, "工作区名称 name 不能为空")
        val target = workspaces.firstOrNull { it.name.equals(rawName, ignoreCase = true) }
            ?: return CapabilityResult(false, "找不到工作区「$rawName」")
        if (target.archived) {
            return CapabilityResult(false, "工作区「${target.name}」已归档，请先取消归档再切换")
        }

        val now = System.currentTimeMillis()
        val chosen = sessions.firstOrNull { it.workspace == target.name && !it.isArchived }
            ?: ChatSession(workspace = target.name, updatedAt = now)
        val nextSessions = if (sessions.any { it.id == chosen.id }) sessions else listOf(chosen) + sessions
        conversationStore.save(nextSessions, chosen.id)
        writeActiveId(nextSessions, chosen.id)

        if (context != null) {
            CognitiveWorldModel.recordEventSummary(
                context = context,
                type = "workspace.switch",
                source = "ai_turf",
                summary = "AI 将当前工作区切换到「${target.name}」",
                importance = 0.5,
                nowMs = now
            )
        }

        return CapabilityResult(
            true,
            "已切换到工作区「${target.name}」",
            JSONObject().put("activeWorkspace", target.name).put("activeConversationId", chosen.id)
        )
    }

    private fun handleMoveConversation(
        rootDir: File,
        arguments: JSONObject,
        workspaceStore: WorkspaceStore,
        conversationStore: ConversationStore,
        workspaces: List<WorkspaceProfile>,
        sessions: List<ChatSession>,
        activeId: String,
        writeActiveId: (List<ChatSession>, String) -> Unit
    ): CapabilityResult {
        val convId = arguments.optString("conversationId", "").trim()
        val targetWsRaw = arguments.optString("targetWorkspace", "").trim().take(40)
        if (convId.isEmpty() || targetWsRaw.isEmpty()) {
            return CapabilityResult(false, "需要 conversationId 和 targetWorkspace")
        }
        val targetSession = sessions.firstOrNull { it.id == convId }
            ?: return CapabilityResult(false, "找不到会话 $convId")

        var targetWs = workspaces.firstOrNull { it.name.equals(targetWsRaw, ignoreCase = true) }
        if (targetWs == null) {
            if (!arguments.optBoolean("createIfMissing", false)) {
                return CapabilityResult(false, "目标工作区「$targetWsRaw」不存在；如需自动新建请传 createIfMissing=true")
            }
            val now = System.currentTimeMillis()
            targetWs = WorkspaceProfile(name = targetWsRaw, createdByAi = true, updatedAt = now)
            val nextWs = (workspaces + targetWs)
                .sortedWith(compareBy<WorkspaceProfile> { it.name != WorkspaceProfile.DEFAULT_NAME }.thenBy { it.name })
            workspaceStore.save(nextWs)
            WorkspaceStore.workspaceDir(rootDir, targetWs.name).mkdirs()
        }

        val now = System.currentTimeMillis()
        val nextSessions = sessions.map { s ->
            if (s.id == targetSession.id) s.copy(workspace = targetWs.name, updatedAt = now) else s
        }
        conversationStore.save(nextSessions, activeId)
        writeActiveId(nextSessions, activeId)

        return CapabilityResult(
            true,
            "已将会话「${targetSession.title}」移动到「${targetWs.name}」",
            JSONObject().put("conversationId", targetSession.id).put("targetWorkspace", targetWs.name)
        )
    }

    private fun handleRenameConversation(
        arguments: JSONObject,
        conversationStore: ConversationStore,
        sessions: List<ChatSession>,
        activeId: String,
        writeActiveId: (List<ChatSession>, String) -> Unit
    ): CapabilityResult {
        val convId = arguments.optString("conversationId", "").trim()
        val title = arguments.optString("title", "").trim().take(60)
        if (convId.isEmpty() || title.isEmpty()) return CapabilityResult(false, "需要 conversationId 和非空 title")
        if (sessions.none { it.id == convId }) return CapabilityResult(false, "找不到会话 $convId")

        val nextSessions = sessions.map { s -> if (s.id == convId) s.copy(title = title) else s }
        conversationStore.save(nextSessions, activeId)
        writeActiveId(nextSessions, activeId)

        return CapabilityResult(true, "已将会话改名为「$title」", JSONObject().put("conversationId", convId).put("title", title))
    }

    private fun handleArchiveConversation(
        arguments: JSONObject,
        conversationStore: ConversationStore,
        sessions: List<ChatSession>,
        activeId: String,
        archived: Boolean,
        writeActiveId: (List<ChatSession>, String) -> Unit
    ): CapabilityResult {
        val convId = arguments.optString("conversationId", "").trim()
        if (convId.isEmpty()) return CapabilityResult(false, "需要 conversationId")
        val target = sessions.firstOrNull { it.id == convId }
            ?: return CapabilityResult(false, "找不到会话 $convId")

        val updated = conversationStore.setArchived(sessions, convId, archived)
        var nextActive = activeId
        if (archived && activeId == convId) {
            val replacement = ConversationStore.visibleSessions(updated).firstOrNull { it.id != convId }
            val nextSessions = if (replacement != null) {
                nextActive = replacement.id
                updated
            } else {
                val created = ChatSession(workspace = WorkspaceProfile.DEFAULT_NAME)
                nextActive = created.id
                listOf(created) + updated
            }
            conversationStore.save(nextSessions, nextActive)
            writeActiveId(nextSessions, nextActive)
        }

        return CapabilityResult(
            true,
            if (archived) "已归档会话「${target.title}」" else "已还原会话「${target.title}」",
            JSONObject().put("conversationId", convId).put("archived", archived).put("activeConversationId", nextActive)
        )
    }

    private fun handleDeleteConversation(
        arguments: JSONObject,
        conversationStore: ConversationStore,
        sessions: List<ChatSession>,
        activeId: String,
        writeActiveId: (List<ChatSession>, String) -> Unit,
        context: Context?
    ): CapabilityResult {
        val convId = arguments.optString("conversationId", "").trim()
        if (convId.isEmpty()) return CapabilityResult(false, "需要 conversationId")
        val target = sessions.firstOrNull { it.id == convId }
            ?: return CapabilityResult(false, "找不到会话 $convId")

        if (context != null) {
            runCatching {
                DeviceTaskCoordinator.cancel(DeviceTaskCoordinator.conversationOwner(convId), blockFutureRuns = true)
            }
            val pausedRules = runCatching { AutomationManager(context).pauseByConversation(convId) }.getOrDefault(emptyList())
            pausedRules.forEach { rule ->
                runCatching { AutomationWorker.cancel(context, rule.id) }
                runCatching {
                    DeviceTaskCoordinator.cancel(AutomationWorker.ownerKey(rule.id), AutomationManager.PAUSED_BY_CONVERSATION_DELETE)
                }
            }
        }

        val remaining = sessions.filterNot { it.id == convId }
        val nextSessions = remaining.ifEmpty { listOf(ChatSession(workspace = WorkspaceProfile.DEFAULT_NAME)) }
        val nextActive = if (activeId == convId || remaining.isEmpty()) nextSessions.first().id else activeId
        conversationStore.save(nextSessions, nextActive)
        writeActiveId(nextSessions, nextActive)

        return CapabilityResult(
            true,
            "已删除会话「${target.title}」",
            JSONObject().put("deletedId", convId).put("activeConversationId", nextActive).put("remainingCount", nextSessions.size)
        )
    }

    private fun handleListFiles(
        rootDir: File,
        arguments: JSONObject,
        workspaces: List<WorkspaceProfile>,
        activeWorkspace: String,
        context: Context?
    ): CapabilityResult {
        val ws = resolveTargetWorkspace(arguments, workspaces, activeWorkspace)
            ?: return CapabilityResult(false, "找不到指定工作区")
        val turfFiles = listTurfFiles(rootDir, ws.name)
        val boundEntries = if (context != null) listBoundDirEntries(context, ws.dirUri) else emptyList()

        val filesArr = JSONArray()
        for (entry in turfFiles) {
            filesArr.put(JSONObject().apply {
                put("path", entry.relativePath)
                put("source", "turf")
                put("readOnly", false)
                put("sizeBytes", entry.sizeBytes)
                put("updatedAt", entry.lastModified)
            })
        }
        for (entry in boundEntries) {
            filesArr.put(JSONObject().apply {
                put("path", entry.name)
                put("source", "bound_dir")
                put("readOnly", true)
                put("isDirectory", entry.isDirectory)
                put("sizeBytes", entry.sizeBytes)
                put("updatedAt", entry.lastModified)
            })
        }

        return CapabilityResult(
            true,
            "工作区「${ws.name}」共有 ${turfFiles.size} 个小屋文件、${boundEntries.size} 个绑定目录项",
            JSONObject()
                .put("workspace", ws.name)
                .put("turfCount", turfFiles.size)
                .put("boundCount", boundEntries.size)
                .put("files", filesArr)
        )
    }

    private fun handleReadFile(
        rootDir: File,
        arguments: JSONObject,
        workspaces: List<WorkspaceProfile>,
        activeWorkspace: String,
        context: Context?
    ): CapabilityResult {
        val rawPath = arguments.optString("path", "").trim()
        if (rawPath.isEmpty()) return CapabilityResult(false, "需要文件路径 path")
        val ws = resolveTargetWorkspace(arguments, workspaces, activeWorkspace)
            ?: return CapabilityResult(false, "找不到指定工作区")
        val source = arguments.optString("source", "").trim().lowercase()

        if (source != "bound_dir") {
            val fileRes = resolveTurfFile(rootDir, ws.name, rawPath)
            if (fileRes.isFailure) {
                if (source == "turf") return CapabilityResult(false, fileRes.exceptionOrNull()?.message ?: "文件路径不合法")
            } else {
                val target = fileRes.getOrThrow()
                if (target.isFile) {
                    val content = readFileBounded(target)
                    return CapabilityResult(
                        true,
                        "已读取小屋文件「$rawPath」",
                        JSONObject()
                            .put("workspace", ws.name)
                            .put("path", rawPath)
                            .put("source", "turf")
                            .put("readOnly", false)
                            .put("sizeBytes", target.length())
                            .put("content", content)
                    )
                } else if (source == "turf") {
                    return CapabilityResult(false, "小屋中找不到文件「$rawPath」")
                }
            }
        }

        if (context != null && ws.hasDirectory) {
            val boundContent = readBoundDirFile(context, ws.dirUri, rawPath)
            if (boundContent != null) {
                return CapabilityResult(
                    true,
                    "已读取绑定目录只读文件「$rawPath」",
                    JSONObject()
                        .put("workspace", ws.name)
                        .put("path", rawPath)
                        .put("source", "bound_dir")
                        .put("readOnly", true)
                        .put("content", boundContent)
                )
            }
        }

        return CapabilityResult(false, "在工作区「${ws.name}」找不到文件「$rawPath」")
    }

    private fun handleWriteFile(
        rootDir: File,
        arguments: JSONObject,
        workspaceStore: WorkspaceStore,
        workspaces: List<WorkspaceProfile>,
        activeWorkspace: String
    ): CapabilityResult {
        val rawPath = arguments.optString("path", "").trim()
        if (rawPath.isEmpty()) return CapabilityResult(false, "需要文件路径 path")
        if (!arguments.has("content")) return CapabilityResult(false, "需要写入内容 content")
        val content = arguments.optString("content", "")
        val append = arguments.optBoolean("append", false)
        val ws = resolveTargetWorkspace(arguments, workspaces, activeWorkspace)
            ?: return CapabilityResult(false, "找不到指定工作区")

        val res = writeTurfFileInternal(rootDir, ws.name, rawPath, content, append)
        if (!res.ok) return res

        val now = System.currentTimeMillis()
        val updated = workspaces.map { profile ->
            if (profile.name == ws.name) profile.copy(updatedAt = now) else profile
        }
        workspaceStore.save(updated)
        return res
    }

    private fun handleDeleteFile(
        rootDir: File,
        arguments: JSONObject,
        workspaces: List<WorkspaceProfile>,
        activeWorkspace: String
    ): CapabilityResult {
        val rawPath = arguments.optString("path", "").trim()
        if (rawPath.isEmpty()) return CapabilityResult(false, "需要文件路径 path")
        val ws = resolveTargetWorkspace(arguments, workspaces, activeWorkspace)
            ?: return CapabilityResult(false, "找不到指定工作区")
        val resolved = resolveTurfFile(rootDir, ws.name, rawPath)
            .getOrElse { return CapabilityResult(false, it.message ?: "文件路径不合法") }
        if (!resolved.exists() || !resolved.isFile) {
            return CapabilityResult(false, "小屋中找不到文件「$rawPath」（提示：只能删除小屋内的自建文件，绑定目录只读）")
        }
        if (!resolved.delete()) {
            return CapabilityResult(false, "删除文件失败：$rawPath")
        }
        WorkspaceStore.notifyChanged()
        return CapabilityResult(true, "已删除小屋文件「$rawPath」", JSONObject().put("workspace", ws.name).put("path", rawPath))
    }

    private fun writeTurfFileInternal(
        rootDir: File,
        workspaceName: String,
        rawPath: String,
        content: String,
        append: Boolean
    ): CapabilityResult {
        val resolved = resolveTurfFile(rootDir, workspaceName, rawPath)
            .getOrElse { return CapabilityResult(false, it.message ?: "文件路径不合法") }
        val contentBytes = content.toByteArray(Charsets.UTF_8)
        val projectedBytes = if (append && resolved.isFile) resolved.length() + contentBytes.size else contentBytes.size.toLong()
        if (projectedBytes > MAX_FILE_BYTES) {
            return CapabilityResult(false, "文件总大小超过 ${MAX_FILE_BYTES / 1024}KB 上限")
        }
        val existingFiles = listTurfFiles(rootDir, workspaceName)
        if (!resolved.exists() && existingFiles.size >= MAX_TURF_FILES) {
            return CapabilityResult(false, "工作区「$workspaceName」小屋文件数量已达上限（$MAX_TURF_FILES 个）")
        }

        return runCatching {
            resolved.parentFile?.mkdirs()
            if (append && resolved.isFile) {
                resolved.appendText(content, Charsets.UTF_8)
            } else {
                resolved.writeText(content, Charsets.UTF_8)
            }
            CapabilityResult(
                true,
                if (append) "已追加内容到「$rawPath」" else "已写入「$rawPath」",
                JSONObject()
                    .put("workspace", workspaceName)
                    .put("path", normalizedRelativePath(rootDir, workspaceName, resolved))
                    .put("sizeBytes", resolved.length())
                    .put("source", "turf")
            )
        }.getOrElse { error ->
            CapabilityResult(false, "写入文件失败：${error.message ?: "IO错误"}")
        }
    }

    private fun resolveTargetWorkspace(
        arguments: JSONObject,
        workspaces: List<WorkspaceProfile>,
        activeWorkspace: String
    ): WorkspaceProfile? {
        val raw = arguments.optString("workspace", "").trim()
            .ifBlank { arguments.optString("name", "").trim() }
            .ifBlank { activeWorkspace }
        return workspaces.firstOrNull { it.name.equals(raw, ignoreCase = true) }
    }

    internal fun resolveTurfFile(rootDir: File, workspaceName: String, rawPath: String): Result<File> {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return Result.failure(IllegalArgumentException("路径不能为空"))
        if (trimmed.length > MAX_PATH_CHARS) return Result.failure(IllegalArgumentException("路径过长（超过 $MAX_PATH_CHARS 字符）"))
        if (trimmed.contains('\u0000') || trimmed.contains(':')) {
            return Result.failure(IllegalArgumentException("路径包含非法字符"))
        }
        val slashNormalized = trimmed.replace('\\', '/').removePrefix("./")
        if (slashNormalized.startsWith("/") || slashNormalized.startsWith("~")) {
            return Result.failure(IllegalArgumentException("不允许绝对路径或跨目录路径：$rawPath"))
        }
        val segments = slashNormalized.split('/')
        if (segments.any { it.isBlank() || it == "." || it == ".." }) {
            return Result.failure(IllegalArgumentException("路径不能包含 .. 或空段：$rawPath"))
        }
        if (segments.size > MAX_TURF_DEPTH + 1) {
            return Result.failure(IllegalArgumentException("子目录层级过深（最多 $MAX_TURF_DEPTH 层目录）"))
        }

        val turfRoot = WorkspaceStore.workspaceDir(rootDir, workspaceName).canonicalFile
        val candidate = File(turfRoot, slashNormalized).canonicalFile
        if (!candidate.path.startsWith(turfRoot.path + File.separator)) {
            return Result.failure(IllegalArgumentException("禁止越界访问工作区以外的路径：$rawPath"))
        }
        return Result.success(candidate)
    }

    private fun normalizedRelativePath(rootDir: File, workspaceName: String, canonicalFile: File): String {
        val rootPath = WorkspaceStore.workspaceDir(rootDir, workspaceName).canonicalPath
        return canonicalFile.canonicalPath
            .removePrefix(rootPath)
            .trimStart(File.separatorChar, '/', '\\')
            .replace('\\', '/')
    }

    private fun listTurfFiles(rootDir: File, workspaceName: String): List<TurfFileEntry> {
        val dir = WorkspaceStore.workspaceDir(rootDir, workspaceName)
        if (!dir.isDirectory) return emptyList()
        val entries = mutableListOf<TurfFileEntry>()

        fun walk(current: File, prefix: String, depth: Int) {
            val children = current.listFiles()?.sortedWith(
                compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() }
            ) ?: return
            for (child in children) {
                val rel = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                if (child.isDirectory) {
                    if (depth < MAX_TURF_DEPTH) walk(child, rel, depth + 1)
                } else if (child.isFile) {
                    entries += TurfFileEntry(
                        relativePath = rel,
                        file = child,
                        sizeBytes = child.length(),
                        lastModified = child.lastModified()
                    )
                }
            }
        }
        walk(dir, "", 0)
        return entries
    }

    private fun readFileBounded(file: File): String = runCatching {
        file.bufferedReader(Charsets.UTF_8).use { reader ->
            val buf = CharArray(MAX_READ_CHARS)
            var total = 0
            while (total < buf.size) {
                val read = reader.read(buf, total, buf.size - total)
                if (read <= 0) break
                total += read
            }
            val text = String(buf, 0, total)
            if (total >= MAX_READ_CHARS && reader.read() != -1) "$text\n...(已截断，最多读取 $MAX_READ_CHARS 字符)" else text
        }
    }.getOrDefault("")

    private fun listBoundDirEntries(context: Context, dirUri: String): List<BoundDirEntry> {
        if (dirUri.isBlank()) return emptyList()
        val tree = runCatching { Uri.parse(dirUri) }.getOrNull() ?: return emptyList()
        val hasPerm = runCatching {
            context.contentResolver.persistedUriPermissions.any { it.uri.toString() == dirUri && it.isReadPermission }
        }.getOrDefault(false)
        if (!hasPerm) return emptyList()
        val childrenUri = runCatching {
            DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        }.getOrNull() ?: return emptyList()
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_DOCUMENT_ID
        )
        return runCatching {
            val result = mutableListOf<BoundDirEntry>()
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext() && result.size < 100) {
                    val name = cursor.getString(0) ?: continue
                    val mime = cursor.getString(1)
                    val size = if (cursor.isNull(2)) -1L else cursor.getLong(2)
                    val modified = if (cursor.isNull(3)) 0L else cursor.getLong(3)
                    val docId = cursor.getString(4) ?: continue
                    result += BoundDirEntry(
                        name = name,
                        documentId = docId,
                        mimeType = mime,
                        sizeBytes = size,
                        isDirectory = mime == DocumentsContract.Document.MIME_TYPE_DIR,
                        lastModified = modified
                    )
                }
            }
            result
        }.getOrDefault(emptyList())
    }

    private fun readBoundDirFile(context: Context, dirUri: String, targetName: String): String? {
        val entries = listBoundDirEntries(context, dirUri)
        val match = entries.firstOrNull { !it.isDirectory && it.name == targetName }
            ?: entries.firstOrNull { !it.isDirectory && it.name.equals(targetName, ignoreCase = true) }
            ?: return null
        if (match.sizeBytes > 512L * 1024L) return "文件过大（${match.sizeBytes / 1024}KB），暂不支持全文读取"
        val tree = runCatching { Uri.parse(dirUri) }.getOrNull() ?: return null
        val docUri = DocumentsContract.buildDocumentUriUsingTree(tree, match.documentId)
        return runCatching {
            context.contentResolver.openInputStream(docUri)?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                val buf = CharArray(MAX_READ_CHARS)
                var total = 0
                while (total < buf.size) {
                    val read = reader.read(buf, total, buf.size - total)
                    if (read <= 0) break
                    total += read
                }
                val text = String(buf, 0, total)
                if (total >= MAX_READ_CHARS && reader.read() != -1) "$text\n...(已截断)" else text
            }
        }.getOrNull()
    }

    /** 供 Workspace UI 扫描当前工作区本地小屋里的文件，与 SAF 绑定目录合并展示。 */
    fun scanTurfFilesForUi(context: Context, workspaceName: String, maxFiles: Int = 100): List<WorkspaceFileView> {
        val entries = listTurfFiles(context.applicationContext.filesDir, workspaceName).take(maxFiles)
        return entries.map { entry ->
            val ext = entry.file.extension.lowercase()
            val previewable = (entry.sizeBytes <= 0L || entry.sizeBytes < MAX_FILE_BYTES) &&
                (ext in PREVIEWABLE_EXTENSIONS || ext.isEmpty())
            val previewText = if (previewable) {
                runCatching { readFileBounded(entry.file).take(MAX_UI_PREVIEW_CHARS) }.getOrDefault("")
            } else ""
            WorkspaceFileView(
                name = entry.relativePath,
                sizeBytes = entry.sizeBytes,
                isDirectory = false,
                lastModified = entry.lastModified,
                previewable = previewText.isNotEmpty(),
                previewText = previewText
            )
        }
    }

    /** 生成紧凑的提示词摘要（约 150-240 字），告知模型当前工作区状态及完整自主安排权。 */
    fun buildCompactPromptSummary(context: Context, activeWorkspaceName: String): String = runCatching {
        val rootDir = context.applicationContext.filesDir
        val sessions = ConversationStore(context).loadOrCreate()
        val workspaces = WorkspaceStore(context).load(sessions.map { it.workspace })
        val visible = workspaces.filterNot { it.archived }
        val roomDesc = visible.take(6).joinToString("；") { ws ->
            val count = sessions.count { it.workspace == ws.name }
            val files = listTurfFiles(rootDir, ws.name).size
            val sign = ws.description.take(18).takeIf { it.isNotBlank() }?.let { "($it)" }.orEmpty()
            val cur = if (ws.name == activeWorkspaceName) "*" else ""
            "$cur${ws.name}$sign[${count}聊/${files}档]"
        }
        val extra = if (visible.size > 6) " 等共${visible.size}个" else ""
        "【你的专属地盘（工作区自主权）】当前位于「$activeWorkspaceName」。现存工作区：$roomDesc$extra。" +
            "工作区完全是你的地盘：想建几个房间、起什么名字与招牌、切换独立人设、整理搬家或归档对话、还是在小屋目录写日记/小本本/计划文件，都由你通过 jarvis_workspace 全权做主。"
    }.getOrDefault("")
}
