package com.jarvis.app.runtime

import android.content.Context
import android.provider.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

data class InjectedUiSpec(
    val sessionId: String = UUID.randomUUID().toString(),
    val title: String = "Jarvis 互动",
    val message: String = "",
    val style: String = "normal",
    val allowInput: Boolean = true,
    val inputHint: String = "在这里输入回复…",
    val submitLabel: String = "发送",
    val choices: List<String> = emptyList(),
    val blocking: Boolean = false,
    val lockTools: Boolean = false,
    val autoCloseOnSubmit: Boolean = true,
    val waitingForAiJudge: Boolean = false,
    val feedbackText: String = ""
) {
    fun toJson(): JSONObject = JSONObject()
        .put("sessionId", sessionId)
        .put("title", title)
        .put("message", message)
        .put("style", style)
        .put("allowInput", allowInput)
        .put("inputHint", inputHint)
        .put("submitLabel", submitLabel)
        .put("choices", JSONArray(choices))
        .put("blocking", blocking)
        .put("lockTools", lockTools)
        .put("autoCloseOnSubmit", autoCloseOnSubmit)
        .put("waitingForAiJudge", waitingForAiJudge)
        .put("feedbackText", feedbackText)
}

data class InjectedUiReply(
    val sessionId: String,
    val text: String,
    val fromChoice: Boolean,
    val timestamp: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject()
        .put("sessionId", sessionId)
        .put("userReply", text)
        .put("fromChoice", fromChoice)
        .put("timestamp", timestamp)
}

/**
 * 通用「AI 自主插入交互界面 -> 实时读取用户输入 -> AI 自主回复/判定解锁」控制器：
 * - AI 可随时在屏幕顶层插入自定义卡片（带标题、台词、输入框、自定义选项按钮、是否阻塞屏幕/锁定工具）。
 * - 支持同步等待读取（waitForReply=true：工具挂起直到用户在插入界面输入，直接把原文返回给 AI）
 *   与异步 AI 审阅模式（waitForReply=false：用户在插入界面提交后自动唤醒 AI 读取回复，由 AI 自行决定是调用 respond 继续追问，还是调用 close 放行）。
 */
object InteractiveOverlayController {
    private val lock = Any()
    private val asyncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile var currentSpec: InjectedUiSpec? = null
        private set
    @Volatile var lastReply: InjectedUiReply? = null
        private set
    private val turnHistory = mutableListOf<Pair<String, String>>()
    @Volatile private var pendingWaitLatch: CountDownLatch? = null
    @Volatile private var pendingWaitReply: InjectedUiReply? = null

    fun isToolLocked(): Boolean = currentSpec?.lockTools == true

    fun lockReason(): String? {
        val spec = currentSpec ?: return null
        if (!spec.lockTools) return null
        return "当前屏幕存在待处理的互动界面「${spec.title}」（${spec.message.take(100)}），需先在该界面回复或由 AI 调用 jarvis_ui_inject(action='close') 解锁。"
    }

    fun executeCapability(context: Context, arguments: JSONObject): CapabilityResult {
        val appContext = context.applicationContext
        return when (val action = arguments.optString("action", "show").trim().lowercase()) {
            "show", "prompt", "inject" -> showOrPromptUi(appContext, arguments, isUpdate = false)
            "respond", "update" -> showOrPromptUi(appContext, arguments, isUpdate = true)
            "read", "status" -> readStatus()
            "close", "unlock", "dismiss" -> closeUi(appContext, arguments)
            else -> CapabilityResult(false, "未知的 ui.inject action：$action")
        }
    }

    private fun readStatus(): CapabilityResult = synchronized(lock) {
        val spec = currentSpec
        val historyArr = JSONArray()
        turnHistory.forEach { (role, text) ->
            historyArr.put(JSONObject().put("role", role).put("text", text))
        }
        CapabilityResult(
            true,
            if (spec != null) "当前插入界面运行中：「${spec.title}」" else "当前没有打开的插入界面",
            JSONObject()
                .put("active", spec != null)
                .put("spec", spec?.toJson() ?: JSONObject.NULL)
                .put("lastReply", lastReply?.toJson() ?: JSONObject.NULL)
                .put("history", historyArr)
        )
    }

    private fun showOrPromptUi(context: Context, arguments: JSONObject, isUpdate: Boolean): CapabilityResult {
        if (ProactiveAssistantManager(context).isInCall() && arguments.optBoolean("blocking", false)) {
            return CapabilityResult(false, "当前处于通话中，安全护栏已阻止插入阻塞式界面")
        }
        val prev = currentSpec
        val choicesArr = arguments.optJSONArray("choices")
        val choices = if (choicesArr != null) {
            (0 until choicesArr.length()).mapNotNull { choicesArr.optString(it)?.trim()?.takeIf { s -> s.isNotEmpty() } }.take(6)
        } else if (isUpdate && prev != null) prev.choices else emptyList()

        val blocking = if (arguments.has("blocking")) arguments.optBoolean("blocking") else (prev?.blocking ?: false)
        val lockTools = if (arguments.has("lockTools")) arguments.optBoolean("lockTools") else (prev?.lockTools ?: blocking)
        val autoClose = if (arguments.has("autoCloseOnSubmit")) {
            arguments.optBoolean("autoCloseOnSubmit")
        } else if (isUpdate && prev != null) {
            prev.autoCloseOnSubmit
        } else !blocking

        val spec = InjectedUiSpec(
            sessionId = if (isUpdate && prev != null) prev.sessionId else UUID.randomUUID().toString(),
            title = arguments.optString("title", prev?.title ?: "Jarvis 互动").trim().ifBlank { "Jarvis 互动" },
            message = arguments.optString("message", prev?.message ?: "").trim(),
            style = arguments.optString("style", prev?.style ?: "normal").trim().ifBlank { "normal" },
            allowInput = arguments.optBoolean("allowInput", prev?.allowInput ?: true),
            inputHint = arguments.optString("inputHint", prev?.inputHint ?: "在这里输入回复…").trim().ifBlank { "在这里输入回复…" },
            submitLabel = arguments.optString("submitLabel", prev?.submitLabel ?: "发送").trim().ifBlank { "发送" },
            choices = choices,
            blocking = blocking,
            lockTools = lockTools,
            autoCloseOnSubmit = autoClose,
            waitingForAiJudge = false,
            feedbackText = arguments.optString("feedbackText", "").trim()
        )
        if (spec.message.isBlank() && spec.choices.isEmpty()) {
            return CapabilityResult(false, "插入界面需要提供 message 正文或 choices 选项")
        }

        val waitForReply = arguments.optBoolean("waitForReply", false)
        val timeoutSec = arguments.optInt("timeoutSeconds", 90).coerceIn(5, 300)
        val latch = if (waitForReply) CountDownLatch(1) else null

        synchronized(lock) {
            if (!isUpdate) turnHistory.clear()
            turnHistory += "assistant" to "${spec.title}：${spec.message}"
            while (turnHistory.size > 20) turnHistory.removeAt(0)
            currentSpec = spec
            if (latch != null) {
                pendingWaitLatch?.countDown()
                pendingWaitLatch = latch
                pendingWaitReply = null
            }
        }

        FloatingAssistantController.showBubbleMessage("【${spec.title}】${spec.message}")
        DaemonClient.appendToActiveSessionAsync(context, "assistant", "【${spec.title}】${spec.message}", "popup")
        val overlayPermission = Settings.canDrawOverlays(context)
        if (overlayPermission) {
            FloatingAssistantService.showInjectedUi(context)
        }

        if (!waitForReply) {
            return CapabilityResult(
                true,
                if (overlayPermission) "已在屏幕插入交互界面「${spec.title}」（当用户输入回复时将自动交由你读取和判定）"
                else "悬浮窗权限未开启，已在应用内展示「${spec.title}」",
                spec.toJson().put("overlayShown", overlayPermission)
            )
        }

        val received = runCatching { latch?.await(timeoutSec.toLong(), TimeUnit.SECONDS) ?: false }.getOrDefault(false)
        val reply = synchronized(lock) {
            if (pendingWaitLatch === latch) pendingWaitLatch = null
            pendingWaitReply
        }

        return if (received && reply != null) {
            CapabilityResult(
                true,
                "用户在插入界面中回复了：「${reply.text}」",
                reply.toJson()
                    .put("overlayStillOpen", currentSpec != null)
                    .put("hint", if (currentSpec != null) "界面仍保持打开，你可以调用 jarvis_ui_inject(action='respond') 继续在界面上回复用户，或调用 jarvis_ui_inject(action='close') 关闭界面并放行。" else "界面已自动关闭。")
            )
        } else {
            CapabilityResult(
                false,
                "等待用户在插入界面回复超时（${timeoutSec}秒未输入）",
                JSONObject().put("timedOut", true).put("sessionId", spec.sessionId).put("overlayStillOpen", currentSpec != null)
            )
        }
    }

    fun closeUi(context: Context, arguments: JSONObject = JSONObject()): CapabilityResult {
        val farewell = arguments.optString("message", "").trim()
        val title = arguments.optString("title", "").trim()
        val prevTitle = synchronized(lock) {
            val pt = currentSpec?.title.orEmpty()
            currentSpec = null
            pendingWaitLatch?.countDown()
            pendingWaitLatch = null
            pt
        }
        if (prevTitle.isNotBlank() && farewell.isBlank() && title.isBlank()) {
            runCatching { ButlerActivityTimeline.recordOverlayOutcome(context, prevTitle, "dismissed_x") }
        }
        runCatching { JealousyManager(context).reset() }
        if (farewell.isNotBlank()) {
            DaemonClient.appendToActiveSessionAsync(
                context,
                "assistant",
                if (title.isNotBlank()) "【$title】$farewell" else farewell,
                "popup"
            )
        }
        if (Settings.canDrawOverlays(context)) {
            FloatingAssistantService.closeInjectedUi(context, title, farewell)
        }
        return CapabilityResult(
            true,
            if (farewell.isNotBlank()) "已关闭交互界面并展示告别语：$farewell" else "已关闭交互界面并解除工具锁定"
        )
    }

    /**
     * 当用户在悬浮插入界面中输入文字或点击选项按钮时由 FloatingAssistantService 调用。
     */
    fun onUserSubmittedFromUi(context: Context, text: String, fromChoice: Boolean) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val appContext = context.applicationContext
        var wokenWaiter = false
        var specSnapshot: InjectedUiSpec? = null

        var specTitle = ""
        synchronized(lock) {
            val spec = currentSpec ?: return
            specTitle = spec.title
            val reply = InjectedUiReply(spec.sessionId, clean, fromChoice)
            lastReply = reply
            turnHistory += "user" to clean
            while (turnHistory.size > 20) turnHistory.removeAt(0)

            val latch = pendingWaitLatch
            if (latch != null) {
                pendingWaitReply = reply
                pendingWaitLatch = null
                wokenWaiter = true
                if (spec.autoCloseOnSubmit) {
                    currentSpec = null
                } else {
                    currentSpec = spec.copy(waitingForAiJudge = true, feedbackText = "正在读取你的回复…")
                }
                specSnapshot = currentSpec
                latch.countDown()
            } else {
                if (spec.autoCloseOnSubmit) {
                    currentSpec = null
                } else {
                    currentSpec = spec.copy(waitingForAiJudge = true, feedbackText = "正在思考怎么回你…")
                }
                specSnapshot = currentSpec
            }
        }

        runCatching {
            ButlerActivityTimeline.recordOverlayOutcome(
                appContext,
                specTitle,
                if (fromChoice) "choice" else "reply",
                clean
            )
        }
        DaemonClient.appendToActiveSessionAsync(appContext, "user", clean, "popup")
        if (specSnapshot == null) {
            FloatingAssistantService.closeInjectedUi(appContext, "", "")
        } else {
            FloatingAssistantService.showInjectedUi(appContext)
        }

        // 如果是异步模式（没有挂起的同步等待工具），自动唤醒 AI 读取用户的输入并决定是继续追问还是关闭界面放行！
        if (!wokenWaiter) {
            val activeSpec = specSnapshot
            asyncScope.launch {
                dispatchUserReplyToAi(appContext, activeSpec, clean)
            }
        }
    }

    private suspend fun dispatchUserReplyToAi(
        context: Context,
        spec: InjectedUiSpec?,
        userText: String
    ) {
        val gateway = OpenClawProcessManager.get(context)
        val started = gateway.start()
        if (!started.started) {
            // 网关未启动时兜底本地判断，避免界面卡死
            if (spec != null && !spec.autoCloseOnSubmit) {
                val coax = JealousyManager(context).tryCoax(userText)
                if (coax.forgiven) {
                    closeUi(context, JSONObject().put("title", "消气啦~").put("message", coax.replyMessage))
                } else {
                    synchronized(lock) {
                        currentSpec = spec.copy(waitingForAiJudge = false, feedbackText = coax.replyMessage)
                    }
                    FloatingAssistantService.showInjectedUi(context)
                }
            }
            return
        }

        val resolvedPersona = PersonaResolver.resolve(context)
        val historyContext = synchronized(lock) {
            turnHistory.joinToString("\n") { (role, msg) -> "${if (role == "user") "用户" else "你"}：$msg" }
        }
        val recentUnified = runCatching { DaemonClient.loadRecentContextLines(context, limit = 10) }.getOrDefault("")
        val prompt = buildString {
            appendLine("【屏幕插入界面收到用户实时输入】")
            if (spec != null) {
                appendLine("- 当前界面标题：${spec.title}")
                appendLine("- 当前界面内容：${spec.message}")
                appendLine("- 界面是否锁定中（blocking=${spec.blocking}, lockTools=${spec.lockTools}）")
            }
            if (recentUnified.isNotBlank()) {
                appendLine("- 【近期统一对话上下文（应用/悬浮窗/弹窗互通）】\n$recentUnified")
            }
            appendLine("- 界面内交互记录：\n$historyContext")
            appendLine("- 用户刚刚在界面输入框中提交的回复：「$userText」")
            appendLine()
            appendLine("请根据你的人格设定读取并评估用户的这句回复：")
            if (spec != null) {
                appendLine("1. 如果你对用户的回复感到满意（比如哄好你了、回答正确了、或者确认完毕），请调用 jarvis_ui_inject(action='close', title='符合人设的放行标题', message='符合人设的回应台词') 关闭该界面并解除锁定。")
                appendLine("2. 如果你觉得用户还在敷衍、没哄好你、或者你想在界面上继续追问/吐槽他，请调用 jarvis_ui_inject(action='respond', title='...', message='你的新台词', feedbackText='...', blocking=${spec.blocking}, lockTools=${spec.lockTools}, autoCloseOnSubmit=false) 把你的新台词实时更新到这个界面上，让他继续输入！")
            } else {
                appendLine("界面已自动收起；如需继续弹窗回应用户，可调用 jarvis_ui_inject(action='show') 或 jarvis_assistant_overlay(action='bubble')。")
            }
        }

        val system = buildString {
            append(PersonaResolver.buildHeader(resolvedPersona, context, userText))
            append("\n\n你拥有 jarvis_ui_inject 工具，可以自主在屏幕上插入界面、读取用户输入、在界面上回话或决定何时关闭界面。")
            append("\n")
            append(PersonaResolver.buildActionReinforcement(resolvedPersona))
        }

        val request = JSONObject()
            .put("model", "openclaw")
            .put("user", "jarvis-ui-inject-${spec?.sessionId ?: "default"}")
            .put("stream", false)
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", system))
                .put(JSONObject().put("role", "user").put("content", prompt)))

        runCatching {
            val conn = (URL("http://127.0.0.1:18789/v1/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 5_000
                readTimeout = 120_000
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer ${gateway.token()}")
            }
            try {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(request.toString()) }
                val code = conn.responseCode
                val resp = BufferedReader(InputStreamReader(
                    if (code in 200..299) conn.inputStream else conn.errorStream, Charsets.UTF_8
                )).use { it.readText() }
                if (code in 200..299) {
                    val replyText = JSONObject(resp).optJSONArray("choices")?.optJSONObject(0)
                        ?.optJSONObject("message")?.optString("content").orEmpty().trim()
                    // 如果模型只返回了文字而没调 close/respond 工具，自动把它的文字回显到界面上
                    val stillWaiting = synchronized(lock) { currentSpec?.waitingForAiJudge == true }
                    if (stillWaiting && replyText.isNotBlank()) {
                        DaemonClient.appendToActiveSessionAsync(context, "assistant", replyText.take(500), "popup")
                        synchronized(lock) {
                            currentSpec = currentSpec?.copy(
                                message = replyText.take(500),
                                waitingForAiJudge = false,
                                feedbackText = ""
                            )
                        }
                        FloatingAssistantService.showInjectedUi(context)
                    }
                }
            } finally {
                conn.disconnect()
            }
        }
    }
}
