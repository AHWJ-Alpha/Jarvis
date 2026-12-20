package com.jarvis.app.runtime

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class RecentDialogueMeta(
    val mainLines: List<String>,
    val ambientLines: List<String>,
    val lastMainTurnAtMs: Long
)

data class SpeechSynthesisResult(
    val ok: Boolean,
    val audioBytes: ByteArray = ByteArray(0),
    val mimeType: String = "audio/mpeg",
    val provider: String = "",
    val voice: String = "",
    val text: String = "",
    val useNativeTts: Boolean = false,
    val error: String = ""
)

data class SessionHistorySnapshot(
    val messages: List<Pair<Boolean, String>>,
    val running: Boolean
)

/**
 * Shared HTTP + SSE client for jarvis-daemon (127.0.0.1:18790),
 * used by MainActivity (UI process) and FloatingAssistantService (:daemon process).
 */
object DaemonClient {
    private const val BASE_URL = "http://127.0.0.1:${JarvisDaemonProcessManager.PORT}"
    private val lastObservedMainDialogueAtMs = AtomicLong(0L)

    private data class RawMsgEntry(
        val role: String,
        val source: String,
        val content: String,
        val createdAtMs: Long
    )

    internal fun formatRelativeGap(createdAtMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        if (createdAtMs <= 0L) return ""
        val diffMs = nowMs - createdAtMs
        if (diffMs < 2 * 60_000L) return "刚刚"
        val mins = diffMs / 60_000L
        if (mins < 60L) return "${mins}分钟前"
        val hours = diffMs / 3_600_000L
        if (hours < 24L) return "${hours}小时前"
        return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(createdAtMs))
    }

    internal fun extractRecentDialogueMeta(
        arr: org.json.JSONArray,
        limit: Int = 8,
        nowMs: Long = System.currentTimeMillis()
    ): RecentDialogueMeta {
        val entries = ArrayList<RawMsgEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val role = item.optString("role").trim().lowercase()
            val content = item.optString("content").trim()
            if (content.isEmpty() || (role != "user" && role != "assistant")) continue
            val source = item.optString("source", "app").trim().lowercase().ifBlank { "app" }
            val createdAtMs = item.optLong("createdAt", 0L)
            entries += RawMsgEntry(role = role, source = source, content = content, createdAtMs = createdAtMs)
        }

        val mainEntries = ArrayList<RawMsgEntry>(entries.size)
        val ambientEntries = ArrayList<RawMsgEntry>()
        for (i in entries.indices) {
            val e = entries[i]
            val next = entries.getOrNull(i + 1)
            val isPairedPopup = e.role == "assistant" && e.source == "popup" &&
                next != null && next.role == "user" && next.source == "popup"
            val isAmbient = when {
                e.role == "assistant" && (e.source == "bubble" || e.source == "proactive") -> true
                e.role == "assistant" && e.source == "popup" && !isPairedPopup -> true
                e.source == "scheduler" -> true
                else -> false
            }
            if (isAmbient) {
                if (e.role == "user" && e.source == "scheduler" && next != null && next.role == "assistant" && next.source == "scheduler") {
                    continue
                }
                ambientEntries += e
            } else {
                mainEntries += e
            }
        }

        val lastMainTurnAtMs = mainEntries.maxOfOrNull { it.createdAtMs } ?: 0L
        val keptMain = mainEntries.takeLast(maxOf(1, limit))
        val oldestKeptAtMs = keptMain.filter { it.createdAtMs > 0L }.minOfOrNull { it.createdAtMs } ?: 0L
        val scopedAmbient = if (oldestKeptAtMs > 0L) {
            ambientEntries.filter { it.createdAtMs <= 0L || it.createdAtMs >= oldestKeptAtMs }.ifEmpty { ambientEntries }
        } else {
            ambientEntries
        }

        val mainLines = keptMain.map { e ->
            val who = if (e.role == "user") "用户" else "你"
            val gap = formatRelativeGap(e.createdAtMs, nowMs)
            val prefix = if (gap.isNotEmpty()) "[$gap] $who" else who
            "$prefix：${e.content.replace(Regex("\\s+"), " ").take(280)}"
        }
        val ambientLines = scopedAmbient.takeLast(2).map { e ->
            val gap = formatRelativeGap(e.createdAtMs, nowMs)
            val label = when (e.source) {
                "proactive" -> "主动提示"
                "scheduler" -> "定时提醒"
                "popup" -> "弹窗提示"
                else -> "气泡提醒"
            }
            val prefix = if (gap.isNotEmpty()) "[$gap $label]" else "[$label]"
            "$prefix ${e.content.replace(Regex("\\s+"), " ").take(140)}"
        }
        return RecentDialogueMeta(mainLines = mainLines, ambientLines = ambientLines, lastMainTurnAtMs = lastMainTurnAtMs)
    }

    fun peekRecentMainDialogueAtMs(): Long = lastObservedMainDialogueAtMs.get()

    internal fun parseSseDataField(line: String): String? {
        if (!line.startsWith("data:")) return null
        return line.substring(5).trim()
    }

    internal fun extractCookiePair(setCookieHeader: String?): String? {
        val raw = setCookieHeader?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val first = raw.split(';').firstOrNull()?.trim().orEmpty()
        return first.takeIf { it.startsWith("jarvis_sid=") && it.length > "jarvis_sid=".length }
    }

    fun baseUrl(): String = BASE_URL

    fun isHealthy(timeoutMs: Int = 1000): Boolean = runCatching {
        val conn = (URL("$BASE_URL/api/health").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
        }
        val code = conn.responseCode
        conn.disconnect()
        code == 200
    }.getOrDefault(false)

    fun hasActiveRun(context: Context, timeoutMs: Int = 500): Boolean = runCatching {
        val token = runCatching { BootstrapController(context).daemonToken() }.getOrDefault("")
        val conn = (URL("$BASE_URL/api/health").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            if (token.isNotBlank()) setRequestProperty("Authorization", "Bearer $token")
        }
        val code = conn.responseCode
        val raw = if (code in 200..299) {
            conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        } else ""
        conn.disconnect()
        code == 200 && JSONObject(raw).optInt("activeRunCount", 0) > 0
    }.getOrDefault(false)

    fun bootstrapLocalCookie(context: Context): String? = runCatching {
        val token = BootstrapController(context).daemonToken()
        if (token.isBlank()) return@runCatching null
        val conn = (URL("$BASE_URL/api/auth/local-bootstrap").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 2000
            readTimeout = 2000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use {
            it.write(JSONObject().put("token", token).toString())
        }
        val code = conn.responseCode
        val cookies = conn.headerFields["Set-Cookie"]
            ?: conn.headerFields["set-cookie"]
            ?: listOfNotNull(conn.getHeaderField("Set-Cookie"))
        conn.disconnect()
        if (code !in 200..299) return@runCatching null
        cookies.firstNotNullOfOrNull(::extractCookiePair)
    }.getOrNull()

    fun resolveActiveSessionId(context: Context): String? {
        val token = BootstrapController(context).daemonToken()
        if (token.isBlank()) return null
        val activeRes = httpJson("GET", "/api/sessions/active", token, null)
        val activeId = activeRes?.optString("activeSessionId")?.trim().orEmpty()
        if (activeId.isNotEmpty()) return activeId
        val listRes = httpJson("GET", "/api/sessions", token, null) ?: return null
        val arr = listRes.optJSONArray("sessions")
        if (arr != null && arr.length() > 0) {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                if (item.isNull("archivedAt") || item.optLong("archivedAt", 0L) <= 0L) {
                    val id = item.optString("id").trim()
                    if (id.isNotEmpty()) return id
                }
            }
            val firstId = arr.optJSONObject(0)?.optString("id")?.trim().orEmpty()
            if (firstId.isNotEmpty()) return firstId
        }
        val created = httpJson(
            "POST",
            "/api/sessions",
            token,
            JSONObject().put("title", "悬浮窗对话").put("workspace", WorkspaceProfile.DEFAULT_NAME)
        )
        return created?.optJSONObject("session")?.optString("id")?.takeIf { it.isNotBlank() }
    }

    fun loadRecentMessages(context: Context, sessionId: String, limit: Int = 20): List<Pair<Boolean, String>>? =
        loadSessionHistory(context, sessionId, limit)?.messages

    fun loadSessionHistory(context: Context, sessionId: String, limit: Int = 20): SessionHistorySnapshot? {
        val token = BootstrapController(context).daemonToken()
        if (token.isBlank() || sessionId.isBlank()) return null
        val encId = URLEncoder.encode(sessionId, "UTF-8")
        val res = httpJson("GET", "/api/sessions/$encId/messages?limit=$limit", token, null) ?: return null
        if (!res.optBoolean("ok", true)) return null
        val running = res.optBoolean("running", false)
        val arr = res.optJSONArray("messages") ?: return SessionHistorySnapshot(emptyList(), running)
        val out = ArrayList<Pair<Boolean, String>>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val role = item.optString("role")
            val content = item.optString("content").trim()
            if (content.isNotEmpty() && (role == "user" || role == "assistant")) {
                out += (role == "user") to content.take(1800)
            }
        }
        return SessionHistorySnapshot(out, running)
    }

    fun appendSessionMessage(
        context: Context,
        sessionId: String,
        role: String,
        content: String,
        source: String
    ): Boolean {
        val clean = content.trim()
        val token = BootstrapController(context).daemonToken()
        if (clean.isBlank() || token.isBlank() || sessionId.isBlank()) return false
        val encId = URLEncoder.encode(sessionId, "UTF-8")
        val res = httpJson(
            "POST",
            "/api/sessions/$encId/messages",
            token,
            JSONObject()
                .put("role", role)
                .put("content", clean.take(4000))
                .put("source", source)
                .put("status", "done")
        )
        return res?.optBoolean("ok", false) == true
    }

    fun appendToActiveSession(
        context: Context,
        role: String,
        content: String,
        source: String
    ): Boolean {
        val sid = resolveActiveSessionId(context) ?: return false
        return appendSessionMessage(context, sid, role, content, source)
    }

    fun appendToActiveSessionAsync(
        context: Context,
        role: String,
        content: String,
        source: String
    ) {
        val clean = content.trim()
        if (clean.isBlank()) return
        val appCtx = context.applicationContext
        Thread {
            runCatching { appendToActiveSession(appCtx, role, clean, source) }
        }.apply { isDaemon = true; start() }
    }

    fun loadActiveDialogueMeta(
        context: Context,
        limit: Int = 8,
        nowMs: Long = System.currentTimeMillis()
    ): RecentDialogueMeta? {
        val sid = resolveActiveSessionId(context) ?: return null
        val token = BootstrapController(context).daemonToken()
        if (token.isBlank() || sid.isBlank()) return null
        val encId = URLEncoder.encode(sid, "UTF-8")
        val fetchLimit = maxOf(24, limit * 3)
        val res = httpJson("GET", "/api/sessions/$encId/messages?limit=$fetchLimit", token, null) ?: return null
        if (!res.optBoolean("ok", true)) return null
        val arr = res.optJSONArray("messages") ?: return RecentDialogueMeta(emptyList(), emptyList(), 0L)
        val meta = extractRecentDialogueMeta(arr, limit = limit, nowMs = nowMs)
        if (meta.lastMainTurnAtMs > 0L) {
            lastObservedMainDialogueAtMs.set(meta.lastMainTurnAtMs)
        }
        return meta
    }

    fun getLastMainDialogueAtMs(context: Context): Long = runCatching {
        loadActiveDialogueMeta(context, limit = 4)?.lastMainTurnAtMs ?: lastObservedMainDialogueAtMs.get()
    }.getOrDefault(lastObservedMainDialogueAtMs.get())

    fun loadRecentContextLines(context: Context, limit: Int = 10): String {
        val meta = loadActiveDialogueMeta(context, limit = limit)
        if (meta != null && meta.mainLines.isNotEmpty()) {
            return buildString {
                append(meta.mainLines.joinToString("\n"))
                if (meta.ambientLines.isNotEmpty()) {
                    append("\n[近期已发过的侧边气泡/提示（仅作参考，勿生硬重复）：")
                    append(meta.ambientLines.joinToString("；"))
                    append("]")
                }
            }
        }
        val sid = resolveActiveSessionId(context) ?: return ""
        val msgs = loadRecentMessages(context, sid, limit) ?: return ""
        if (msgs.isEmpty()) return ""
        return msgs.joinToString("\n") { (isUser, msg) ->
            "${if (isUser) "用户" else "你"}：${msg.take(300)}"
        }
    }

    fun subscribeEvents(
        context: Context,
        onEvent: (eventName: String, sessionId: String) -> Unit
    ): () -> Unit {
        val token = BootstrapController(context).daemonToken()
        if (token.isBlank()) return {}
        val closed = AtomicBoolean(false)
        val connRef = AtomicReference<HttpURLConnection?>(null)
        Thread {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL("$BASE_URL/api/events").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 3000
                    readTimeout = 0
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Accept", "text/event-stream")
                }
                connRef.set(conn)
                if (closed.get() || conn.responseCode != 200) return@Thread
                BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use { reader ->
                    var currentEvent = "message"
                    val dataBuf = StringBuilder()
                    while (!closed.get()) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) {
                            val rawData = dataBuf.toString().trim()
                            dataBuf.setLength(0)
                            if (rawData.isNotEmpty()) {
                                val obj = runCatching { JSONObject(rawData) }.getOrNull()
                                val sid = obj?.optString("sessionId")?.takeIf { it.isNotBlank() }
                                    ?: obj?.optJSONObject("data")?.optString("sessionId")?.takeIf { it.isNotBlank() }
                                    ?: ""
                                onEvent(currentEvent, sid)
                            }
                            currentEvent = "message"
                        } else if (line.startsWith("event:")) {
                            currentEvent = line.substring(6).trim()
                        } else {
                            parseSseDataField(line)?.let { d ->
                                if (dataBuf.isNotEmpty()) dataBuf.append('\n')
                                dataBuf.append(d)
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { conn?.disconnect() }
            }
        }.apply { isDaemon = true; start() }
        return {
            closed.set(true)
            runCatching { connRef.get()?.disconnect() }
        }
    }

    fun abortActiveRun(context: Context, sessionId: String): Boolean {
        val token = BootstrapController(context).daemonToken()
        if (token.isBlank() || sessionId.isBlank()) return false
        val encId = URLEncoder.encode(sessionId, "UTF-8")
        val res = httpJson("POST", "/api/sessions/$encId/abort", token, JSONObject())
        return res?.optBoolean("ok", false) == true
    }

    fun sendChatAndStream(
        context: Context,
        sessionId: String,
        prompt: String,
        source: String = "floating",
        onDelta: (String) -> Unit = {},
        onTool: (String) -> Unit = {},
        onThinking: ((String) -> Unit)? = null,
        onCancelHook: ((() -> Unit) -> Unit)? = null
    ): String {
        val token = BootstrapController(context).daemonToken()
        if (token.isBlank()) return "守护进程令牌未就绪。"

        val sseReady = CountDownLatch(1)
        val doneLatch = CountDownLatch(1)
        val cancelled = AtomicBoolean(false)
        val runIdRef = AtomicReference<String?>(null)
        val finalRef = AtomicReference<String?>(null)
        val connRef = AtomicReference<HttpURLConnection?>(null)
        val buf = StringBuilder()
        val thinkingBuf = StringBuilder()

        val cancelFn: () -> Unit = {
            if (cancelled.compareAndSet(false, true)) {
                finalRef.compareAndSet(null, "已中断")
                runCatching { connRef.get()?.disconnect() }
                sseReady.countDown()
                doneLatch.countDown()
            }
        }
        onCancelHook?.invoke(cancelFn)

        val sseThread = Thread {
            var conn: HttpURLConnection? = null
            try {
                val encId = URLEncoder.encode(sessionId, "UTF-8")
                conn = (URL("$BASE_URL/api/events?sessionId=$encId").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 4000
                    readTimeout = 180_000
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Accept", "text/event-stream")
                }
                connRef.set(conn)
                if (cancelled.get()) {
                    runCatching { conn.disconnect() }
                    return@Thread
                }
                val code = conn.responseCode
                sseReady.countDown()
                if (code != 200) {
                    finalRef.compareAndSet(null, "SSE 连接失败 (HTTP $code)")
                    doneLatch.countDown()
                    return@Thread
                }
                BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use { reader ->
                    var currentEvent = "message"
                    val dataBuf = StringBuilder()
                    while (!cancelled.get()) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) {
                            val rawData = dataBuf.toString().trim()
                            dataBuf.setLength(0)
                            if (rawData.isNotEmpty()) {
                                val obj = runCatching { JSONObject(rawData) }.getOrNull()
                                val payloadData = obj?.optJSONObject("data")
                                val targetRunId = runIdRef.get()
                                val evtRunId = payloadData?.optString("runId", "").orEmpty()
                                val isSupersededAbort = currentEvent == "run_aborted" &&
                                    payloadData?.optBoolean("superseded", false) == true
                                val matchesRun = !isSupersededAbort &&
                                    (targetRunId == null || evtRunId.isEmpty() || evtRunId == targetRunId)
                                if (matchesRun) {
                                    when (currentEvent) {
                                        "token_delta" -> {
                                            val delta = payloadData?.optString("delta").orEmpty()
                                            if (delta.isNotEmpty()) {
                                                buf.append(delta)
                                                onDelta(buf.toString())
                                            }
                                        }
                                        "thinking_delta" -> {
                                            val delta = payloadData?.optString("delta").orEmpty()
                                            if (delta.isNotEmpty()) {
                                                thinkingBuf.append(delta)
                                                onThinking?.invoke(thinkingBuf.toString())
                                            }
                                        }
                                        "tool_call" -> {
                                            val toolName = payloadData?.optString("name").orEmpty()
                                            if (toolName.isNotEmpty()) onTool(toolName)
                                        }
                                        "run_steered" -> {
                                            // Mid-run adjustment injected; keep streaming on current runId
                                        }
                                        "message_done" -> {
                                            val msgText = payloadData?.optJSONObject("message")?.optString("content")?.trim().orEmpty()
                                            finalRef.set(msgText.ifBlank { buf.toString().trim() }.ifBlank { "已完成。" })
                                            doneLatch.countDown()
                                            return@Thread
                                        }
                                        "run_aborted" -> {
                                            val msgText = payloadData?.optJSONObject("message")?.optString("content")?.trim().orEmpty()
                                            finalRef.set(msgText.ifBlank { buf.toString().trim() }.ifBlank { "已中止。" })
                                            doneLatch.countDown()
                                            return@Thread
                                        }
                                        "run_error" -> {
                                            val err = payloadData?.optString("error").orEmpty()
                                            val msgText = payloadData?.optJSONObject("message")?.optString("content")?.trim().orEmpty()
                                            finalRef.set(msgText.ifBlank { "执行失败：$err" })
                                            doneLatch.countDown()
                                            return@Thread
                                        }
                                    }
                                }
                            }
                            currentEvent = "message"
                        } else if (line.startsWith("event:")) {
                            currentEvent = line.substring(6).trim()
                        } else {
                            parseSseDataField(line)?.let { d ->
                                if (dataBuf.isNotEmpty()) dataBuf.append('\n')
                                dataBuf.append(d)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (!cancelled.get()) {
                    finalRef.compareAndSet(null, buf.toString().trim().ifBlank { "对话流异常：${e.message ?: e.javaClass.simpleName}" })
                }
            } finally {
                sseReady.countDown()
                doneLatch.countDown()
                runCatching { conn?.disconnect() }
            }
        }.apply { isDaemon = true; start() }

        sseReady.await(2500, TimeUnit.MILLISECONDS)
        if (cancelled.get()) return finalRef.get() ?: "已中断"

        val encId = URLEncoder.encode(sessionId, "UTF-8")
        val chatRes = httpJson(
            "POST",
            "/api/sessions/$encId/chat",
            token,
            JSONObject().put("text", prompt).put("source", source)
        )
        if (chatRes == null || !chatRes.optBoolean("ok", false)) {
            runCatching { connRef.get()?.disconnect() }
            return chatRes?.optString("error")?.takeIf { it.isNotBlank() }?.let { "发送失败：$it" }
                ?: "发送请求失败，请检查守护进程状态。"
        }
        runIdRef.set(chatRes.optString("runId"))

        doneLatch.await(360, TimeUnit.SECONDS)
        runCatching { connRef.get()?.disconnect() }
        runCatching { sseThread.join(500) }
        return finalRef.get() ?: buf.toString().trim().ifBlank { "等待回复超时，请打开主界面查看续传内容。" }
    }

    private fun httpJson(method: String, path: String, token: String, body: JSONObject?): JSONObject? = runCatching {
        val conn = (URL("$BASE_URL$path").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 3000
            readTimeout = 8000
            setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        if (body != null) {
            OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { it.write(body.toString()) }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
        conn.disconnect()
        JSONObject(text)
    }.getOrNull()

    fun getVoiceStatus(context: Context): JSONObject? {
        val token = BootstrapController(context).daemonToken()
        if (token.isBlank()) return null
        return httpJson("GET", "/api/voice/status", token, null)
    }

    fun getSettings(context: Context): JSONObject? {
        val token = BootstrapController(context).daemonToken()
        if (token.isBlank()) return null
        val res = httpJson("GET", "/api/settings", token, null) ?: return null
        return res.optJSONObject("settings")
    }

    fun requestTakeoverDecision(
        context: Context,
        appName: String,
        packageName: String,
        targetChat: String,
        goal: String,
        isChatPage: Boolean,
        contextBlock: String,
        imageDataUrl: String? = null,
        imageOcrText: String = ""
    ): JSONObject? {
        val token = BootstrapController(context).daemonToken()
        if (token.isBlank()) return null
        val hasImage = !imageDataUrl.isNullOrBlank()
        val body = JSONObject()
            .put("appName", appName)
            .put("packageName", packageName)
            .put("targetChat", targetChat)
            .put("goal", goal)
            .put("isChatPage", isChatPage)
            .put("contextBlock", contextBlock)
        if (hasImage) {
            body.put("imageDataUrl", imageDataUrl)
            if (imageOcrText.isNotBlank()) body.put("imageOcrText", imageOcrText)
        }
        val conn = runCatching {
            (URL("$BASE_URL/internal/takeover-decide").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 4000
                readTimeout = if (hasImage) 42_000 else 28_000
                doOutput = true
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }.getOrNull() ?: return null
        return runCatching {
            OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { it.write(body.toString()) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val raw = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            conn.disconnect()
            if (code !in 200..299) return@runCatching null
            val obj = JSONObject(raw)
            if (obj.optBoolean("ok", false)) obj.optJSONObject("decision") else null
        }.getOrNull()
    }

    fun runChatGuardAgent(
        context: Context,
        payload: JSONObject,
        timeoutMs: Int = 50_000
    ): JSONObject? {
        val token = BootstrapController(context).daemonToken()
        if (token.isBlank()) return null
        val conn = runCatching {
            (URL("$BASE_URL/internal/chat-guard-act").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 4000
                readTimeout = timeoutMs.coerceIn(10_000, 90_000)
                doOutput = true
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }.getOrNull() ?: return null
        return runCatching {
            OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { it.write(payload.toString()) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val raw = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            conn.disconnect()
            if (code !in 200..299) return@runCatching null
            JSONObject(raw)
        }.getOrNull()
    }

    fun transcribeVoice(
        context: Context,
        wavBytes: ByteArray,
        language: String = "zh",
        provider: String? = null
    ): JSONObject {
        val token = BootstrapController(context).daemonToken()
        if (token.isBlank()) {
            return JSONObject().put("ok", false).put("error", "守护进程令牌未就绪")
        }
        return runCatching {
            val qs = buildString {
                append("?language=").append(URLEncoder.encode(language.ifBlank { "zh" }, "UTF-8"))
                if (!provider.isNullOrBlank()) {
                    append("&provider=").append(URLEncoder.encode(provider.trim(), "UTF-8"))
                }
            }
            val conn = (URL("$BASE_URL/api/voice/transcribe$qs").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 4000
                readTimeout = 35_000
                doOutput = true
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Content-Type", "audio/wav")
                setFixedLengthStreamingMode(wavBytes.size)
            }
            conn.outputStream.use { it.write(wavBytes) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val raw = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            conn.disconnect()
            runCatching { JSONObject(raw) }.getOrElse {
                JSONObject().put("ok", false).put("error", "语音识别服务响应异常 (HTTP $code)")
            }
        }.getOrElse { err ->
            JSONObject().put("ok", false).put("error", "请求语音识别失败：${err.message ?: err.javaClass.simpleName}")
        }
    }

    fun synthesizeSpeech(
        context: Context,
        text: String,
        voice: String? = null,
        rate: Double? = null,
        pitch: Int? = null,
        provider: String? = null
    ): SpeechSynthesisResult {
        val token = BootstrapController(context).daemonToken()
        if (token.isBlank()) return SpeechSynthesisResult(ok = false, error = "守护进程令牌未就绪")
        return runCatching {
            val body = JSONObject().put("text", text)
            if (!voice.isNullOrBlank()) body.put("voice", voice.trim())
            if (rate != null && rate.isFinite()) body.put("rate", rate)
            if (pitch != null) body.put("pitch", pitch)
            if (!provider.isNullOrBlank()) body.put("provider", provider.trim())

            val conn = (URL("$BASE_URL/api/voice/speak").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 4000
                readTimeout = 20_000
                doOutput = true
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { it.write(body.toString()) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val raw = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            conn.disconnect()
            val obj = runCatching { JSONObject(raw) }.getOrNull()
                ?: return SpeechSynthesisResult(ok = false, error = "语音合成服务响应异常 (HTTP $code)")
            if (code !in 200..299 || !obj.optBoolean("ok", false)) {
                return SpeechSynthesisResult(ok = false, error = obj.optString("error", "语音合成失败 (HTTP $code)"))
            }
            val useNative = obj.optBoolean("useNativeTts", false)
            val b64 = obj.optString("audioBase64", "")
            val bytes = if (!useNative && b64.isNotBlank()) {
                Base64.decode(b64, Base64.DEFAULT)
            } else ByteArray(0)
            SpeechSynthesisResult(
                ok = true,
                audioBytes = bytes,
                mimeType = obj.optString("mimeType", "audio/mpeg"),
                provider = obj.optString("provider", ""),
                voice = obj.optString("voice", ""),
                text = obj.optString("text", text),
                useNativeTts = useNative
            )
        }.getOrElse { err ->
            SpeechSynthesisResult(ok = false, error = err.message ?: err.javaClass.simpleName)
        }
    }
}
