package com.jarvis.app.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

data class NapCatTargetPersona(
    val persona: String,
    val roleplayMode: Boolean = true,
    val goal: String = "",
    val replyOnlyWhenMentioned: Boolean? = null,
    val cooldownSeconds: Int? = null
) {
    fun toJson(): JSONObject = JSONObject()
        .put("persona", persona)
        .put("roleplayMode", roleplayMode)
        .put("goal", goal)
        .apply {
            if (replyOnlyWhenMentioned != null) put("replyOnlyWhenMentioned", replyOnlyWhenMentioned)
            if (cooldownSeconds != null) put("cooldownSeconds", cooldownSeconds)
        }

    companion object {
        fun fromJson(obj: JSONObject): NapCatTargetPersona? {
            val persona = obj.optString("persona", "").trim()
            val goal = obj.optString("goal", "").trim()
            if (persona.isEmpty() && goal.isEmpty()) return null
            return NapCatTargetPersona(
                persona = persona,
                roleplayMode = obj.optBoolean("roleplayMode", persona.isNotBlank()),
                goal = goal,
                replyOnlyWhenMentioned = if (obj.has("replyOnlyWhenMentioned")) obj.optBoolean("replyOnlyWhenMentioned") else null,
                cooldownSeconds = if (obj.has("cooldownSeconds")) obj.optInt("cooldownSeconds").coerceIn(1, 600) else null
            )
        }
    }
}

data class NapCatConfig(
    val enabled: Boolean = true,
    val httpUrl: String = "http://127.0.0.1:3000",
    val wsUrl: String = "ws://127.0.0.1:3001",
    val webUiPort: Int = 6099,
    val httpToken: String = "",
    val wsToken: String = "",
    val selfId: Long = 0L,
    val watchedGroups: List<Long> = emptyList(),
    val watchedUsers: List<Long> = emptyList(),
    val allowAllPrivate: Boolean = false,
    val replyOnlyWhenMentionedInGroup: Boolean = false,
    val debounceMs: Long = 3_000L,
    val cooldownSeconds: Int = 15,
    val minDelaySeconds: Int = 3,
    val maxDelaySeconds: Int = 8,
    val maxHistoryFetch: Int = 8,
    val autoFallbackToNative: Boolean = true,
    val targetPersonas: Map<String, NapCatTargetPersona> = emptyMap()
) {
    private fun targetPersonasJson(): JSONObject = JSONObject().apply {
        targetPersonas.forEach { (k, v) -> put(k, v.toJson()) }
    }

    /** 对外安全输出：严禁包含任何明文 httpToken / wsToken。 */
    fun toRedactedJson(): JSONObject = JSONObject()
        .put("enabled", enabled)
        .put("httpUrl", httpUrl)
        .put("wsUrl", wsUrl)
        .put("webUiPort", webUiPort)
        .put("hasHttpToken", httpToken.isNotBlank())
        .put("hasWsToken", wsToken.isNotBlank())
        .put("selfId", selfId)
        .put("watchedGroups", JSONArray(watchedGroups))
        .put("watchedUsers", JSONArray(watchedUsers))
        .put("allowAllPrivate", allowAllPrivate)
        .put("replyOnlyWhenMentionedInGroup", replyOnlyWhenMentionedInGroup)
        .put("debounceMs", debounceMs)
        .put("cooldownSeconds", cooldownSeconds)
        .put("minDelaySeconds", minDelaySeconds)
        .put("maxDelaySeconds", maxDelaySeconds)
        .put("maxHistoryFetch", maxHistoryFetch)
        .put("autoFallbackToNative", autoFallbackToNative)
        .put("targetPersonas", targetPersonasJson())

    internal fun toStorageJson(): JSONObject = JSONObject()
        .put("enabled", enabled)
        .put("httpUrl", httpUrl)
        .put("wsUrl", wsUrl)
        .put("webUiPort", webUiPort)
        .put("httpToken", httpToken)
        .put("wsToken", wsToken)
        .put("selfId", selfId)
        .put("watchedGroups", JSONArray(watchedGroups))
        .put("watchedUsers", JSONArray(watchedUsers))
        .put("allowAllPrivate", allowAllPrivate)
        .put("replyOnlyWhenMentionedInGroup", replyOnlyWhenMentionedInGroup)
        .put("debounceMs", debounceMs)
        .put("cooldownSeconds", cooldownSeconds)
        .put("minDelaySeconds", minDelaySeconds)
        .put("maxDelaySeconds", maxDelaySeconds)
        .put("maxHistoryFetch", maxHistoryFetch)
        .put("autoFallbackToNative", autoFallbackToNative)
        .put("targetPersonas", targetPersonasJson())

    companion object {
        fun fromJson(obj: JSONObject): NapCatConfig {
            fun parseLongList(arr: JSONArray?): List<Long> {
                if (arr == null) return emptyList()
                return (0 until arr.length()).mapNotNull { idx ->
                    val v = arr.opt(idx)
                    when (v) {
                        is Number -> v.toLong().takeIf { it > 0L }
                        is String -> v.trim().toLongOrNull()?.takeIf { it > 0L }
                        else -> null
                    }
                }.distinct()
            }
            val personasObj = obj.optJSONObject("targetPersonas")
            val personas = buildMap {
                personasObj?.keys()?.forEach { key ->
                    personasObj.optJSONObject(key)?.let(NapCatTargetPersona::fromJson)?.let { put(key, it) }
                }
            }
            val minD = obj.optInt("minDelaySeconds", 3).coerceIn(0, 30)
            val maxD = obj.optInt("maxDelaySeconds", 8).coerceIn(minD, 60)
            return NapCatConfig(
                enabled = obj.optBoolean("enabled", true),
                httpUrl = obj.optString("httpUrl", "http://127.0.0.1:3000").trim().ifBlank { "http://127.0.0.1:3000" },
                wsUrl = obj.optString("wsUrl", "ws://127.0.0.1:3001").trim().ifBlank { "ws://127.0.0.1:3001" },
                webUiPort = obj.optInt("webUiPort", 6099).coerceIn(1, 65535),
                httpToken = obj.optString("httpToken", "").trim(),
                wsToken = obj.optString("wsToken", "").trim(),
                selfId = obj.optLong("selfId", 0L).coerceAtLeast(0L),
                watchedGroups = parseLongList(obj.optJSONArray("watchedGroups")),
                watchedUsers = parseLongList(obj.optJSONArray("watchedUsers")),
                allowAllPrivate = obj.optBoolean("allowAllPrivate", false),
                replyOnlyWhenMentionedInGroup = obj.optBoolean("replyOnlyWhenMentionedInGroup", false),
                debounceMs = obj.optLong("debounceMs", 3_000L).coerceIn(0L, 15_000L),
                cooldownSeconds = obj.optInt("cooldownSeconds", 15).coerceIn(2, 600),
                minDelaySeconds = minD,
                maxDelaySeconds = maxD,
                maxHistoryFetch = obj.optInt("maxHistoryFetch", 8).coerceIn(0, 20),
                autoFallbackToNative = obj.optBoolean("autoFallbackToNative", true),
                targetPersonas = personas
            )
        }
    }
}

data class NapCatAutoDetectResult(
    val httpUrl: String,
    val httpToken: String,
    val wsUrl: String,
    val wsToken: String,
    val detectedSelfId: Long,
    val sourceFile: String
)

data class OneBotMessageEvent(
    val selfId: Long,
    val messageType: String, // "group" or "private"
    val messageId: Long,
    val groupId: Long,
    val groupName: String,
    val userId: Long,
    val senderName: String,
    val plainText: String,
    val mentionedSelf: Boolean,
    val hasMedia: Boolean,
    val isPoke: Boolean,
    val timestampMs: Long
) {
    val chatKey: String
        get() = if (messageType == "group") "group:$groupId" else "private:$userId"

    val displayTitle: String
        get() = if (messageType == "group") {
            groupName.ifBlank { "群$groupId" }
        } else {
            senderName.ifBlank { "QQ$userId" }
        }
}

/**
 * 纯 JDK RFC 6455 WebSocket 极简客户端：
 * - 零第三方依赖，兼容 JVM 单元测试与 Android；
 * - 从 BufferedInputStream 按字节解析 HTTP 101 握手头，避免 BufferedReader 预读吞掉首帧；
 * - 支持自动 Ping->Pong 心跳应答、分段帧重组与掩码写入。
 */
internal class MinimalWebSocketClient(
    private val wsUri: URI,
    private val bearerToken: String = "",
    private val connectTimeoutMs: Int = 5_000,
    private val readTimeoutMs: Int = 75_000
) {
    private var socket: Socket? = null
    private var input: BufferedInputStream? = null
    private var output: OutputStream? = null
    private val writeLock = Any()
    @Volatile var closed: Boolean = false
        private set

    fun connect() {
        val host = wsUri.host ?: throw IllegalArgumentException("Invalid WebSocket host: $wsUri")
        val port = if (wsUri.port > 0) wsUri.port else if (wsUri.scheme.equals("wss", true)) 443 else 80
        val sock = Socket()
        sock.connect(InetSocketAddress(host, port), connectTimeoutMs)
        sock.soTimeout = readTimeoutMs

        val inStream = BufferedInputStream(sock.getInputStream(), 8192)
        val outStream = sock.getOutputStream()

        val keyBytes = ByteArray(16)
        SecureRandom().nextBytes(keyBytes)
        val wsKey = Base64.getEncoder().encodeToString(keyBytes)
        val rawPath = buildString {
            append(wsUri.rawPath.orEmpty().ifBlank { "/" })
            if (!wsUri.rawQuery.isNullOrBlank()) append("?").append(wsUri.rawQuery)
        }
        val req = buildString {
            append("GET ").append(rawPath).append(" HTTP/1.1\r\n")
            append("Host: ").append(host).append(':').append(port).append("\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n")
            append("Sec-WebSocket-Version: 13\r\n")
            if (bearerToken.isNotBlank()) {
                append("Authorization: Bearer ").append(bearerToken).append("\r\n")
            }
            append("\r\n")
        }
        outStream.write(req.toByteArray(Charsets.US_ASCII))
        outStream.flush()

        val headerStr = readHttpHeaderBlock(inStream)
        val lines = headerStr.split("\r\n")
        val statusLine = lines.firstOrNull().orEmpty()
        if (!statusLine.contains("101")) {
            runCatching { sock.close() }
            throw IllegalStateException("WebSocket upgrade failed: $statusLine")
        }
        val acceptHeader = lines.drop(1)
            .firstOrNull { it.startsWith("Sec-WebSocket-Accept:", ignoreCase = true) }
            ?.substringAfter(':')?.trim().orEmpty()
        val expectedAccept = computeAcceptKey(wsKey)
        if (!acceptHeader.equals(expectedAccept, ignoreCase = false)) {
            runCatching { sock.close() }
            throw IllegalStateException("Invalid Sec-WebSocket-Accept")
        }

        socket = sock
        input = inStream
        output = outStream
        closed = false
    }

    fun readTextFrame(): String? {
        val stream = input ?: return null
        val fragBuf = ByteArrayOutputStream()
        var collectingOpcode = -1
        while (!closed) {
            val b0 = stream.read()
            if (b0 < 0) return null
            val b1 = stream.read()
            if (b1 < 0) return null

            val fin = (b0 and 0x80) != 0
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            var payloadLen = (b1 and 0x7F).toLong()
            if (payloadLen == 126L) {
                val hi = stream.read(); val lo = stream.read()
                if (hi < 0 || lo < 0) return null
                payloadLen = ((hi shl 8) or lo).toLong()
            } else if (payloadLen == 127L) {
                var len = 0L
                for (i in 0 until 8) {
                    val b = stream.read()
                    if (b < 0) return null
                    len = (len shl 8) or (b.toLong() and 0xFFL)
                }
                payloadLen = len
            }
            if (payloadLen < 0L || payloadLen > 2L * 1024L * 1024L) {
                close()
                return null
            }

            val maskKey = if (masked) readExactBytes(stream, 4) ?: return null else null
            val payload = readExactBytes(stream, payloadLen.toInt()) ?: return null
            if (maskKey != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
                }
            }

            when (opcode) {
                0x8 -> { // Close
                    runCatching { sendFrame(0x8, ByteArray(0)) }
                    close()
                    return null
                }
                0x9 -> { // Ping -> reply masked Pong
                    runCatching { sendFrame(0xA, payload) }
                }
                0xA -> Unit // Pong
                0x1, 0x2, 0x0 -> {
                    if (opcode != 0x0) {
                        collectingOpcode = opcode
                        fragBuf.reset()
                    }
                    fragBuf.write(payload)
                    if (fin) {
                        val bytes = fragBuf.toByteArray()
                        fragBuf.reset()
                        if (collectingOpcode == 0x1 || collectingOpcode == 0x2) {
                            collectingOpcode = -1
                            return String(bytes, Charsets.UTF_8)
                        }
                        collectingOpcode = -1
                    }
                }
                else -> Unit
            }
        }
        return null
    }

    fun sendText(text: String) {
        sendFrame(0x1, text.toByteArray(Charsets.UTF_8))
    }

    fun close() {
        closed = true
        runCatching { socket?.close() }
        socket = null
        input = null
        output = null
    }

    private fun sendFrame(opcode: Int, payload: ByteArray) {
        val out = output ?: return
        synchronized(writeLock) {
            if (closed) return
            val len = payload.size
            val header = ByteArrayOutputStream(14)
            header.write(0x80 or (opcode and 0x0F))
            when {
                len <= 125 -> header.write(0x80 or len)
                len <= 65535 -> {
                    header.write(0x80 or 126)
                    header.write((len ushr 8) and 0xFF)
                    header.write(len and 0xFF)
                }
                else -> {
                    header.write(0x80 or 127)
                    for (shift in 56 downTo 0 step 8) {
                        header.write(((len.toLong() ushr shift) and 0xFFL).toInt())
                    }
                }
            }
            val mask = ByteArray(4)
            SecureRandom().nextBytes(mask)
            header.write(mask)
            val maskedPayload = ByteArray(len)
            for (i in 0 until len) {
                maskedPayload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            }
            out.write(header.toByteArray())
            out.write(maskedPayload)
            out.flush()
        }
    }

    companion object {
        private const val WS_MAGIC = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        internal fun computeAcceptKey(secKey: String): String {
            val sha1 = MessageDigest.getInstance("SHA-1").digest((secKey + WS_MAGIC).toByteArray(Charsets.UTF_8))
            return Base64.getEncoder().encodeToString(sha1)
        }

        private fun readHttpHeaderBlock(stream: InputStream): String {
            val buf = ByteArrayOutputStream(512)
            var matched = 0
            while (buf.size() < 16_384) {
                val b = stream.read()
                if (b < 0) break
                buf.write(b)
                matched = when {
                    matched == 0 && b == '\r'.code -> 1
                    matched == 1 && b == '\n'.code -> 2
                    matched == 2 && b == '\r'.code -> 3
                    matched == 3 && b == '\n'.code -> 4
                    b == '\r'.code -> 1
                    else -> 0
                }
                if (matched == 4) break
            }
            return String(buf.toByteArray(), Charsets.UTF_8)
        }

        private fun readExactBytes(stream: InputStream, count: Int): ByteArray? {
            if (count == 0) return ByteArray(0)
            val buf = ByteArray(count)
            var offset = 0
            while (offset < count) {
                val n = stream.read(buf, offset, count - offset)
                if (n < 0) return null
                offset += n
            }
            return buf
        }
    }
}

/**
 * NapCat OneBot v11 专属 QQ 省 Token 托管通道：
 * 1. 直连本机 NapCat OneBot WS (`3001`) + HTTP (`3000`)：接收结构化群/私聊/戳一戳事件，0 UI 噪音、0 截图 OCR、0 工具 Schema；
 * 2. 本地 0-Token 预过滤 + 3 秒连发防抖合并 + 一次拉取群历史补齐三层记忆；
 * 3. 与 Jarvis 原生 QQ 通知托管严格互斥，NapCat 掉线/未登录时无缝回退 Jarvis 原生方案；
 * 4. 所有 token 严禁输出到日志、接口返回值或事件记录。
 */
object NapCatOneBotBridge {
    private const val NAPCAT_RELATIVE_CONFIG_DIR =
        "com.termux/files/home/bookworm-arm64/root/NapCat.linux.arm64/config"
    private const val MAX_BATCH_SIZE = 8
    private const val MAX_BATCH_WAIT_MS = 7_000L

    private data class PendingNapCatBatch(
        val firstEvent: OneBotMessageEvent,
        val startedAtMs: Long,
        val lines: MutableList<String> = mutableListOf(),
        var lastMessageId: Long = 0L,
        var job: Job? = null
    )

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wsSupervisorJob: Job? = null
    @Volatile private var activeClient: MinimalWebSocketClient? = null
    @Volatile private var wsConnected: Boolean = false
    @Volatile private var qqOnline: Boolean = false
    @Volatile private var lastOnlineAtMs: Long = 0L
    @Volatile private var riskCooldownUntilMs: Long = 0L
    @Volatile private var riskCooldownReason: String = ""
    @Volatile private var lastQuickLoginAttemptMs: Long = 0L
    @Volatile private var liveSelfId: Long = 0L
    @Volatile private var liveSelfNickname: String = ""
    @Volatile private var lastFailureMsg: String = ""
    @Volatile private var consecutiveFailures: Int = 0
    @Volatile private var nextRetryAtMs: Long = 0L

    private val offlineFlapTimestamps = ArrayDeque<Long>()
    private val globalSentTimestamps = ArrayDeque<Long>()
    private val lastReplyAtByChat = ConcurrentHashMap<String, Long>()
    private val groupNameCache = ConcurrentHashMap<Long, String>()
    private val friendNameCache = ConcurrentHashMap<Long, String>()
    @Volatile private var lastCatalogRefreshMs: Long = 0L
    private val seededChannels = ConcurrentHashMap.newKeySet<String>()
    private val inFlightChats = ConcurrentHashMap.newKeySet<String>()
    private val pendingBatches = mutableMapOf<String, PendingNapCatBatch>()
    private val recentLogs = ArrayDeque<String>()
    private val recentReplies = ArrayDeque<JSONObject>()

    fun recentReplyRecords(): List<JSONObject> = synchronized(recentReplies) { recentReplies.toList() }

    private fun configFile(context: Context): File =
        File(context.applicationContext.filesDir, "jarvis/napcat-config.json")

    fun configFileExists(context: Context): Boolean = configFile(context).isFile

    fun loadConfig(context: Context): NapCatConfig = synchronized(lock) {
        val f = configFile(context)
        if (!f.isFile) return NapCatConfig()
        runCatching { NapCatConfig.fromJson(JSONObject(f.readText())) }.getOrElse { NapCatConfig() }
    }

    fun saveConfig(context: Context, cfg: NapCatConfig): NapCatConfig = synchronized(lock) {
        runCatching {
            val f = configFile(context)
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(cfg.toStorageJson().toString(2))
            if (!tmp.renameTo(f)) {
                f.writeText(cfg.toStorageJson().toString(2))
                tmp.delete()
            }
        }
        cfg
    }

    fun recentLogs(): List<String> = synchronized(recentLogs) { recentLogs.toList() }

    /** 当且仅当已启用、WebSocket 在线、QQ 实际在线且不在风控冷却期时，才认为 QQ 专属协议通道激活。 */
    fun isActiveForQq(context: Context): Boolean {
        val cfg = loadConfig(context)
        return cfg.enabled && wsConnected && qqOnline && !isRiskControlCoolingDown()
    }

    fun isRiskControlCoolingDown(nowMs: Long = System.currentTimeMillis()): Boolean =
        nowMs < riskCooldownUntilMs

    fun riskCooldownRemainingSeconds(nowMs: Long = System.currentTimeMillis()): Long =
        ((riskCooldownUntilMs - nowMs).coerceAtLeast(0L) + 999L) / 1000L

    fun isNapCatPresentOrConfiguredForQq(context: Context): Boolean {
        val cfg = loadConfig(context)
        return cfg.enabled && (
            wsConnected ||
                qqOnline ||
                isRiskControlCoolingDown() ||
                isTcpPortOpen("127.0.0.1", cfg.webUiPort, 250)
            )
    }

    private fun enterRiskCooldown(
        reason: String,
        durationMs: Long = 30 * 60_000L,
        nowMs: Long = System.currentTimeMillis()
    ) {
        synchronized(lock) {
            riskCooldownUntilMs = maxOf(riskCooldownUntilMs, nowMs + durationMs)
            riskCooldownReason = reason
        }
        appendLog("[风控保护] $reason")
    }

    private fun updateQqOnlineStatus(
        onlineNow: Boolean,
        source: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        var enteredWarmup = false
        var triggerCooldown = false
        synchronized(lock) {
            val wasOnline = qqOnline
            qqOnline = onlineNow
            if (!wasOnline && onlineNow) {
                lastOnlineAtMs = nowMs
                enteredWarmup = true
            } else if (wasOnline && !onlineNow) {
                offlineFlapTimestamps.addLast(nowMs)
                while (offlineFlapTimestamps.isNotEmpty() && nowMs - offlineFlapTimestamps.first() > 15 * 60_000L) {
                    offlineFlapTimestamps.removeFirst()
                }
                triggerCooldown = shouldTriggerRiskCooldown(offlineFlapTimestamps.toList(), nowMs)
            }
        }
        if (enteredWarmup) {
            appendLog("NapCat QQ($source) 已上线，进入 90s 登录后静置预热期（暂不自动发送消息）")
        }
        if (triggerCooldown) {
            enterRiskCooldown("15 分钟内检测到 QQ 频繁掉线重连（$source），已进入 30 分钟防风控冷却保护", nowMs = nowMs)
        }
    }

    internal fun containsRiskControlSignal(text: String): Boolean {
        if (text.isBlank()) return false
        return Regex(
            """(风控|安全验证|登录异常|异常登录|账号异常|冻结|限制登录|保护模式|暂不支持|risk|captcha|verify|freeze|ban|errcode[:=\s]*(?:45|235|237))""",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(text)
    }

    internal fun shouldTriggerRiskCooldown(
        offlineTimestampsMs: List<Long>,
        nowMs: Long,
        windowMs: Long = 15 * 60_000L,
        threshold: Int = 4
    ): Boolean = offlineTimestampsMs.count { it <= nowMs && nowMs - it <= windowMs } >= threshold

    internal fun isVpnInterfaceName(name: String): Boolean =
        Regex("""^(tun|ppp|wg|utun|ipsec|tailscale)[0-9a-zA-Z_-]*$""", RegexOption.IGNORE_CASE).matches(name.trim())

    internal fun isVpnActive(context: Context): Boolean {
        val cmVpn = runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val net = cm?.activeNetwork ?: return@runCatching false
            cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }.getOrDefault(false)
        if (cmVpn) return true
        return runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching false
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (iface.isUp && !iface.isLoopback && isVpnInterfaceName(iface.name)) {
                    return@runCatching true
                }
            }
            false
        }.getOrDefault(false)
    }

    internal fun checkQuickLoginGuard(
        nowMs: Long,
        lastAttemptMs: Long,
        riskCooldownUntilMs: Long,
        vpnActive: Boolean,
        force: Boolean = false,
        quickLoginCooldownMs: Long = 10 * 60_000L
    ): String? {
        if (nowMs < riskCooldownUntilMs && !force) {
            val remainMin = ((riskCooldownUntilMs - nowMs) / 60_000L + 1L).coerceAtLeast(1L)
            return "已拦截快捷登录：当前处于 QQ 风控冷却保护期（剩余约 $remainMin 分钟），请勿频繁触发登录/扫码；请先关闭 VPN 并用手Q 正常静置养号。"
        }
        if (lastAttemptMs > 0L && nowMs >= lastAttemptMs && (nowMs - lastAttemptMs) < quickLoginCooldownMs && !force) {
            val waitSec = ((quickLoginCooldownMs - (nowMs - lastAttemptMs)) / 1000L).coerceAtLeast(1L)
            return "已拦截快捷登录：距上次登录尝试间隔过短（请至少间隔 10 分钟，还需等待 ${waitSec}s），连续登录会直接拉高 QQ 风控权重。"
        }
        if (vpnActive && !force) {
            return "已拦截快捷登录：检测到当前手机开启了 VPN/代理隧道（易导致登录端与扫码端出口 IP 不一致或跳变触发风控），请先关闭 VPN 保持直连国内网络后再重试。"
        }
        return null
    }

    internal fun isInPostLoginWarmup(
        nowMs: Long,
        lastOnlineAtMs: Long,
        warmupMs: Long = 90_000L
    ): Boolean = lastOnlineAtMs > 0L && nowMs >= lastOnlineAtMs && (nowMs - lastOnlineAtMs) < warmupMs

    internal fun checkOutboundRateLimit(
        recentSentTimestampsMs: List<Long>,
        nowMs: Long,
        maxPerMinute: Int = 4,
        maxPerHour: Int = 30
    ): String? {
        val perMin = recentSentTimestampsMs.count { it <= nowMs && nowMs - it < 60_000L }
        if (perMin >= maxPerMinute) {
            return "已触发全局 1 分钟发送频率保护（$perMin/$maxPerMinute），跳过本条自动回复防 QQ 刷屏风控"
        }
        val perHour = recentSentTimestampsMs.count { it <= nowMs && nowMs - it < 3_600_000L }
        if (perHour >= maxPerHour) {
            return "已触发全局 1 小时发送总量保护（$perHour/$maxPerHour），暂停自动回复防 QQ 风控"
        }
        return null
    }

    fun startIfEnabled(context: Context) {
        val appCtx = context.applicationContext
        val cfg = loadConfig(appCtx)
        if (!cfg.enabled) {
            stop()
            return
        }
        synchronized(lock) {
            if (wsSupervisorJob?.isActive == true) return
            wsSupervisorJob = scope.launch { runWsLoop(appCtx) }
        }
    }

    fun ensureConnectedIfEnabled(context: Context) {
        val appCtx = context.applicationContext
        val cfg = loadConfig(appCtx)
        if (!cfg.enabled) {
            stop()
            return
        }
        if (wsSupervisorJob?.isActive != true) {
            startIfEnabled(appCtx)
        }
    }

    fun reconnectNow(context: Context) {
        stop()
        nextRetryAtMs = 0L
        consecutiveFailures = 0
        startIfEnabled(context)
    }

    fun stop() {
        wsConnected = false
        qqOnline = false
        synchronized(lock) {
            wsSupervisorJob?.cancel()
            wsSupervisorJob = null
            runCatching { activeClient?.close() }
            activeClient = null
            pendingBatches.values.forEach { it.job?.cancel() }
            pendingBatches.clear()
        }
    }

    private suspend fun runWsLoop(context: Context) {
        while (scope.isActive && loadConfig(context).enabled) {
            val now = System.currentTimeMillis()
            if (nextRetryAtMs > now) {
                delay((nextRetryAtMs - now).coerceAtMost(5_000L))
                continue
            }
            val cfg = loadConfig(context)
            val wsUri = runCatching { URI(cfg.wsUrl) }.getOrNull()
            if (wsUri == null) {
                lastFailureMsg = "WebSocket 地址无效：${cfg.wsUrl}"
                wsConnected = false
                consecutiveFailures += 1
                nextRetryAtMs = System.currentTimeMillis() + computeReconnectDelayMs(consecutiveFailures)
                delay(2_000L)
                continue
            }
            val client = MinimalWebSocketClient(wsUri, cfg.wsToken)
            activeClient = client
            try {
                client.connect()
                wsConnected = true
                consecutiveFailures = 0
                nextRetryAtMs = 0L
                lastFailureMsg = ""
                appendLog("NapCat WebSocket 已连接 (${cfg.wsUrl})")
                refreshLoginAndCatalog(context, cfg)
                while (scope.isActive && !client.closed) {
                    val raw = client.readTextFrame() ?: break
                    handleRawWsFrame(context, raw)
                }
            } catch (e: Exception) {
                lastFailureMsg = e.message ?: e.javaClass.simpleName
            } finally {
                qqOnline = false
                wsConnected = false
                runCatching { client.close() }
                if (activeClient === client) activeClient = null
            }

            if (!loadConfig(context).enabled) break
            consecutiveFailures += 1
            val backoff = computeReconnectDelayMs(consecutiveFailures)
            nextRetryAtMs = System.currentTimeMillis() + backoff
            appendLog("NapCat 连接未就绪（${lastFailureMsg.ifBlank { "QQ未登录或端口未开启" }}），${backoff / 1000}s 后重试；期间已自动回退 Jarvis 原生通道")
            delay(1_500L)
        }
        qqOnline = false
        wsConnected = false
    }

    private fun refreshLoginAndCatalog(context: Context, cfg: NapCatConfig) {
        val statusRes = callOneBotApi(cfg, "get_status", JSONObject())
        if (statusRes != null && statusRes.optString("status") == "ok") {
            val statusData = statusRes.optJSONObject("data")
            if (statusData != null && statusData.has("online")) {
                updateQqOnlineStatus(statusData.optBoolean("online", false), "get_status")
            }
        }
        val login = callOneBotApi(cfg, "get_login_info", JSONObject())
        if (login != null && login.optString("status") == "ok") {
            val d = login.optJSONObject("data")
            val uid = d?.optLong("user_id", 0L) ?: 0L
            val nick = d?.optString("nickname").orEmpty().trim()
            if (uid > 0L) {
                liveSelfId = uid
                if (cfg.selfId != uid) saveConfig(context, cfg.copy(selfId = uid))
            }
            if (nick.isNotBlank()) liveSelfNickname = nick
        }
        if (qqOnline) {
            refreshCatalogCache(cfg, force = false)
        }
    }

    private fun refreshCatalogCache(cfg: NapCatConfig, force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastCatalogRefreshMs < 10 * 60_000L && groupNameCache.isNotEmpty()) return
        val groups = callOneBotApi(cfg, "get_group_list", JSONObject())
        if (groups != null && groups.optString("status") == "ok") {
            val arr = groups.optJSONArray("data") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val g = arr.optJSONObject(i) ?: continue
                val gid = g.optLong("group_id", 0L)
                val name = g.optString("group_name").trim()
                if (gid > 0L && name.isNotBlank()) groupNameCache[gid] = name
            }
        }
        val friends = callOneBotApi(cfg, "get_friend_list", JSONObject())
        if (friends != null && friends.optString("status") == "ok") {
            val arr = friends.optJSONArray("data") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val f = arr.optJSONObject(i) ?: continue
                val uid = f.optLong("user_id", 0L)
                val label = f.optString("remark").trim().ifBlank { f.optString("nickname").trim() }
                if (uid > 0L && label.isNotBlank()) friendNameCache[uid] = label
            }
        }
        lastCatalogRefreshMs = now
    }

    private fun handleRawWsFrame(context: Context, rawJson: String) {
        val cfg = loadConfig(context)
        val rootObj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return
        val metaSelf = rootObj.optLong("self_id", 0L)
        if (metaSelf > 0L && liveSelfId == 0L) {
            liveSelfId = metaSelf
        }
        val postType = rootObj.optString("post_type", "").trim().lowercase()
        if (postType == "meta_event") {
            val metaType = rootObj.optString("meta_event_type", "").trim().lowercase()
            if (metaType == "heartbeat") {
                val statusObj = rootObj.optJSONObject("status")
                if (statusObj != null && statusObj.has("online")) {
                    updateQqOnlineStatus(statusObj.optBoolean("online", false), "ws_heartbeat")
                }
            }
            return
        }
        val effectiveSelfId = cfg.selfId.takeIf { it > 0L } ?: liveSelfId
        val parsed = parseOneBotEvent(rawJson, effectiveSelfId) { gid -> groupNameCache[gid].orEmpty() } ?: return
        val evt = if (parsed.messageType == "private" && parsed.senderName.startsWith("QQ")) {
            val cachedFriend = friendNameCache[parsed.userId]?.takeIf { it.isNotBlank() }
            if (cachedFriend != null) parsed.copy(senderName = cachedFriend) else parsed
        } else parsed
        val guardCfg = ChatGuard24hManager.loadConfig(context)
        val nowMs = System.currentTimeMillis()
        val lastMs = lastReplyAtByChat[evt.chatKey] ?: 0L
        val tempMatch = ChatGuard24hManager.matchesTemporaryTakeover(
            "com.tencent.mobileqq",
            evt.displayTitle,
            nowMs
        )
        val pendingOrActive = synchronized(lock) { pendingBatches.containsKey(evt.chatKey) } || inFlightChats.contains(evt.chatKey)
        if (!shouldHandleEvent(cfg, guardCfg, evt, nowMs, lastMs, pendingOrActive) { tempMatch }) {
            return
        }
        enqueueDebouncedEvent(context.applicationContext, cfg, evt, tempMatch, nowMs)
    }

    private fun enqueueDebouncedEvent(
        appCtx: Context,
        cfg: NapCatConfig,
        evt: OneBotMessageEvent,
        isTempMatch: Boolean,
        nowMs: Long
    ) {
        val lineText = if (evt.messageType == "group") {
            "${evt.senderName}: ${evt.plainText}"
        } else {
            evt.plainText
        }
        synchronized(lock) {
            val existing = pendingBatches[evt.chatKey]
            val batch = if (existing == null) {
                PendingNapCatBatch(evt, nowMs).also { pendingBatches[evt.chatKey] = it }
            } else {
                existing.job?.cancel()
                existing
            }
            if (batch.lines.size < MAX_BATCH_SIZE) {
                batch.lines += lineText
            }
            if (evt.messageId > 0L) batch.lastMessageId = evt.messageId
            // 若当前会话正处于模型生成中，先入队等待本轮结束立刻续接，不重复起并发任务
            if (inFlightChats.contains(evt.chatKey)) return
            val waitRemaining = (MAX_BATCH_WAIT_MS - (nowMs - batch.startedAtMs)).coerceAtLeast(0L)
            val delayMs = if (batch.lines.size >= MAX_BATCH_SIZE || waitRemaining == 0L) 0L else minOf(cfg.debounceMs, waitRemaining)
            batch.job = scope.launch {
                if (delayMs > 0L) delay(delayMs)
                flushDebouncedBatch(appCtx, evt.chatKey, isTempMatch)
            }
        }
    }

    private suspend fun flushDebouncedBatch(appCtx: Context, chatKey: String, isTempMatch: Boolean) {
        if (!inFlightChats.add(chatKey)) return
        val batch = synchronized(lock) { pendingBatches.remove(chatKey) }
        if (batch == null) {
            inFlightChats.remove(chatKey)
            return
        }
        val cfg = loadConfig(appCtx)
        val guardCfg = ChatGuard24hManager.loadConfig(appCtx)
        val evt = batch.firstEvent
        val mergedLines = batch.lines.toList()
        val mergedIncoming = ChatGuard24hManager.mergeBurstMessages(mergedLines, MAX_BATCH_SIZE)
        if (mergedIncoming.isBlank()) {
            inFlightChats.remove(chatKey)
            return
        }

        val wakeLock = runCatching {
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:napcat_qq_reply")?.apply {
                setReferenceCounted(false)
                acquire(25_000L)
            }
        }.getOrNull()

        val startMs = System.currentTimeMillis()
        try {
            val targetPersona = cfg.targetPersonas[chatKey]
            val memChannelKey = ChatContextMemoryStore.channelKey("com.tencent.mobileqq", evt.displayTitle)
            val memStore = ChatContextMemoryStore.at(appCtx)
            if (isRiskControlCoolingDown(startMs)) {
                memStore.ingestOcrLines(appCtx, memChannelKey, mergedLines)
                appendLog("处于 QQ 风控冷却保护期，仅记录「${evt.displayTitle}」上下文，跳过自动回复")
                return
            }
            if (!qqOnline) {
                appendLog("NapCat QQ 当前未在线，跳过「${evt.displayTitle}」自动回复")
                return
            }
            if (isInPostLoginWarmup(startMs, lastOnlineAtMs)) {
                memStore.ingestOcrLines(appCtx, memChannelKey, mergedLines)
                appendLog("NapCat 登录后静置预热期内，已记录「${evt.displayTitle}」上下文暂不自动发消息")
                return
            }
            appendLog("NapCat 收到「${evt.displayTitle}」(${mergedLines.size}条合并)：${mergedIncoming.take(40)}")
            if (seededChannels.add(memChannelKey) && cfg.maxHistoryFetch > 0 && memStore.load(memChannelKey).recentMessages.isEmpty()) {
                val histLines = fetchHistoryLines(cfg, evt.messageType, if (evt.messageType == "group") evt.groupId else evt.userId, cfg.maxHistoryFetch)
                if (histLines.isNotEmpty()) {
                    memStore.ingestOcrLines(appCtx, memChannelKey, histLines)
                }
            }
            memStore.ingestOcrLines(appCtx, memChannelKey, mergedLines)

            val effectiveGuardCfg = when {
                targetPersona != null && !targetPersona.roleplayMode && targetPersona.persona.isNotBlank() ->
                    guardCfg.copy(customStyle = targetPersona.persona)
                isTempMatch && ChatGuard24hManager.temporaryTakeoverGoal().isNotBlank() ->
                    guardCfg.copy(customStyle = "${guardCfg.customStyle}；当前临时接管目标：${ChatGuard24hManager.temporaryTakeoverGoal()}")
                else -> guardCfg
            }
            val roleplayPersona = if (targetPersona != null && targetPersona.roleplayMode) targetPersona.persona else ""
            val roleplayGoal = targetPersona?.goal.orEmpty()

            val reply = ChatGuard24hManager.generateCompactReply(
                context = appCtx,
                cfg = effectiveGuardCfg,
                channelKey = memChannelKey,
                chatTitle = evt.displayTitle,
                incomingMergedText = mergedIncoming,
                externalHistoryLines = mergedLines,
                roleplayPersona = roleplayPersona,
                roleplayGoal = roleplayGoal
            )
            if (reply.isBlank() || reply.equals("SKIP", ignoreCase = true)) {
                appendLog("NapCat 判定无需插话或模型未出字，跳过「${evt.displayTitle}」")
                recordReplyStat(chatKey, evt.displayTitle, mergedIncoming, reply.ifBlank { "(empty)" }, roleplayPersona.take(24), System.currentTimeMillis() - startMs, false)
                return
            }

            val delaySec = if (cfg.maxDelaySeconds > cfg.minDelaySeconds) {
                Random.nextInt(cfg.minDelaySeconds, cfg.maxDelaySeconds + 1)
            } else cfg.minDelaySeconds
            if (delaySec > 0) delay(delaySec * 1000L)

            val sendNowMs = System.currentTimeMillis()
            val rateBlock = synchronized(lock) {
                while (globalSentTimestamps.isNotEmpty() && sendNowMs - globalSentTimestamps.first() > 3_600_000L) {
                    globalSentTimestamps.removeFirst()
                }
                checkOutboundRateLimit(globalSentTimestamps.toList(), sendNowMs)
            }
            if (rateBlock != null) {
                appendLog(rateBlock)
                recordReplyStat(chatKey, evt.displayTitle, mergedIncoming, "(rate_limited)", roleplayPersona.take(24), sendNowMs - startMs, false)
                return
            }

            val sendOk = if (evt.messageType == "group") {
                sendGroupMessage(cfg, evt.groupId, reply)
            } else {
                sendPrivateMessage(cfg, evt.userId, reply)
            }
            val latencyMs = System.currentTimeMillis() - startMs
            if (sendOk) {
                val sentAt = System.currentTimeMillis()
                synchronized(lock) { globalSentTimestamps.addLast(sentAt) }
                lastReplyAtByChat[chatKey] = sentAt
                memStore.recordSelfReply(memChannelKey, reply)
                appendLog("NapCat 已直回「${evt.displayTitle}」：${reply.take(48)}")
            } else {
                appendLog("NapCat 回复「${evt.displayTitle}」HTTP 发送失败")
            }
            recordReplyStat(chatKey, evt.displayTitle, mergedIncoming, reply, roleplayPersona.take(24), latencyMs, sendOk)
        } catch (e: Exception) {
            appendLog("NapCat 处理异常：${e.message ?: e.javaClass.simpleName}")
        } finally {
            inFlightChats.remove(chatKey)
            runCatching { if (wakeLock != null && wakeLock.isHeld) wakeLock.release() }
            val hasFollowUp = synchronized(lock) { pendingBatches.containsKey(chatKey) }
            if (hasFollowUp) {
                scope.launch {
                    delay(400L)
                    flushDebouncedBatch(appCtx, chatKey, isTempMatch)
                }
            }
        }
    }

    /** 0-Token 本地结构化事件解析（群聊/私聊/戳一戳 + Array/CQ码兼容）。 */
    internal fun parseOneBotEvent(
        rawJson: String,
        selfId: Long,
        groupNameLookup: (Long) -> String = { "" }
    ): OneBotMessageEvent? {
        val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        val evtSelfId = obj.optLong("self_id", selfId).takeIf { it > 0L } ?: selfId
        val postType = obj.optString("post_type", "").trim().lowercase()

        if (postType == "notice") {
            val noticeType = obj.optString("notice_type", "").trim().lowercase()
            val subType = obj.optString("sub_type", "").trim().lowercase()
            if (noticeType == "notify" && subType == "poke") {
                val targetId = obj.optLong("target_id", 0L)
                val userId = obj.optLong("user_id", 0L)
                val groupId = obj.optLong("group_id", 0L)
                if (evtSelfId <= 0L || targetId != evtSelfId || userId <= 0L || userId == evtSelfId) return null
                val msgType = if (groupId > 0L) "group" else "private"
                val gName = if (groupId > 0L) obj.optString("group_name").ifBlank { groupNameLookup(groupId) } else ""
                return OneBotMessageEvent(
                    selfId = evtSelfId,
                    messageType = msgType,
                    messageId = 0L,
                    groupId = groupId,
                    groupName = gName,
                    userId = userId,
                    senderName = "QQ$userId",
                    plainText = "[戳了戳你]",
                    mentionedSelf = true,
                    hasMedia = false,
                    isPoke = true,
                    timestampMs = obj.optLong("time", System.currentTimeMillis() / 1000L) * 1000L
                )
            }
            return null
        }

        if (postType != "message") return null
        val msgType = obj.optString("message_type", "").trim().lowercase()
        if (msgType != "group" && msgType != "private") return null

        val userId = obj.optLong("user_id", 0L)
        if (userId <= 0L || (evtSelfId > 0L && userId == evtSelfId)) return null
        val groupId = obj.optLong("group_id", 0L)
        if (msgType == "group" && groupId <= 0L) return null

        val senderObj = obj.optJSONObject("sender")
        val senderName = listOf(
            senderObj?.optString("card").orEmpty().trim(),
            senderObj?.optString("nickname").orEmpty().trim()
        ).firstOrNull { it.isNotEmpty() } ?: "QQ$userId"
        val groupName = if (msgType == "group") {
            obj.optString("group_name").trim().ifBlank { groupNameLookup(groupId) }
        } else ""

        var mentionedSelf = false
        var hasMedia = false
        val textBuf = StringBuilder()
        val msgField = obj.opt("message")
        when (msgField) {
            is JSONArray -> {
                for (i in 0 until msgField.length()) {
                    val seg = msgField.optJSONObject(i) ?: continue
                    val type = seg.optString("type").trim().lowercase()
                    val data = seg.optJSONObject("data") ?: JSONObject()
                    when (type) {
                        "text" -> textBuf.append(data.optString("text"))
                        "at" -> {
                            val qq = data.optString("qq").trim()
                            if (qq.equals("all", ignoreCase = true) || (evtSelfId > 0L && qq == evtSelfId.toString())) {
                                mentionedSelf = true
                                textBuf.append(if (qq.equals("all", true)) "@全体成员 " else "@我 ")
                            } else {
                                val name = data.optString("name").trim()
                                textBuf.append(if (name.isNotBlank()) "@$name " else "@$qq ")
                            }
                        }
                        "reply" -> textBuf.append("[回复]")
                        "image" -> { hasMedia = true; textBuf.append("[图片]") }
                        "face", "mface" -> textBuf.append("[表情]")
                        "record" -> { hasMedia = true; textBuf.append("[语音]") }
                        "video" -> { hasMedia = true; textBuf.append("[视频]") }
                        "file" -> { hasMedia = true; textBuf.append("[文件]") }
                        "forward" -> textBuf.append("[合并转发]")
                        else -> Unit
                    }
                }
            }
            is String -> {
                val parsed = parseCqString(msgField, evtSelfId)
                textBuf.append(parsed.first)
                mentionedSelf = parsed.second
                hasMedia = parsed.third
            }
            else -> {
                val raw = obj.optString("raw_message", "")
                val parsed = parseCqString(raw, evtSelfId)
                textBuf.append(parsed.first)
                mentionedSelf = parsed.second
                hasMedia = parsed.third
            }
        }
        val plain = textBuf.toString().replace(Regex("\\s+"), " ").trim()
        if (plain.isEmpty()) return null
        return OneBotMessageEvent(
            selfId = evtSelfId,
            messageType = msgType,
            messageId = obj.optLong("message_id", 0L),
            groupId = groupId,
            groupName = groupName,
            userId = userId,
            senderName = senderName,
            plainText = plain,
            mentionedSelf = mentionedSelf,
            hasMedia = hasMedia,
            isPoke = false,
            timestampMs = obj.optLong("time", System.currentTimeMillis() / 1000L) * 1000L
        )
    }

    private fun parseCqString(raw: String, selfId: Long): Triple<String, Boolean, Boolean> {
        var mentioned = false
        var hasMedia = false
        val cleaned = Regex("\\[CQ:([^,\\]]+)([^\\]]*)]").replace(raw) { m ->
            val type = m.groupValues[1].lowercase()
            val params = m.groupValues[2]
            when (type) {
                "at" -> {
                    val qqMatch = Regex("qq=([^,\\]]+)").find(params)?.groupValues?.get(1)?.trim().orEmpty()
                    if (qqMatch.equals("all", true) || (selfId > 0L && qqMatch == selfId.toString())) {
                        mentioned = true
                        if (qqMatch.equals("all", true)) "@全体成员 " else "@我 "
                    } else "@$qqMatch "
                }
                "image" -> { hasMedia = true; "[图片]" }
                "face", "mface" -> "[表情]"
                "reply" -> "[回复]"
                "record" -> { hasMedia = true; "[语音]" }
                "video" -> { hasMedia = true; "[视频]" }
                "file" -> { hasMedia = true; "[文件]" }
                else -> ""
            }
        }
        return Triple(cleaned.trim(), mentioned, hasMedia)
    }

    /** 0-Token 本地过滤：冷却、白名单、分群/分私聊人设规则、私聊策略与自我回声过滤。 */
    internal fun shouldHandleEvent(
        napCfg: NapCatConfig,
        guardCfg: ChatGuard24hConfig,
        event: OneBotMessageEvent,
        nowMs: Long,
        lastReplyMs: Long,
        hasPendingOrInFlight: Boolean = false,
        tempTakeoverMatcher: () -> Boolean = { false }
    ): Boolean {
        if (!napCfg.enabled) return false
        if (event.selfId > 0L && event.userId == event.selfId) return false
        if (event.plainText.isBlank()) return false

        val targetPersona = napCfg.targetPersonas[event.chatKey]
        val defaultCooldownSec = if (event.messageType == "private") minOf(napCfg.cooldownSeconds, 3) else napCfg.cooldownSeconds
        val cooldownMs = (targetPersona?.cooldownSeconds ?: defaultCooldownSec).coerceAtLeast(1) * 1000L
        if (!hasPendingOrInFlight && lastReplyMs > 0L && nowMs - lastReplyMs < cooldownMs) return false

        if (tempTakeoverMatcher()) return true

        val isWatchedByAlias = guardCfg.watchedChats.any { w ->
            w.isNotBlank() && (
                event.displayTitle.contains(w, ignoreCase = true) ||
                    event.senderName.contains(w, ignoreCase = true) ||
                    w.trim() == event.groupId.toString() ||
                    w.trim() == event.userId.toString()
                )
        }
        val mentionedByAlias = event.mentionedSelf || event.isPoke ||
            guardCfg.selfAliases.any { it.isNotBlank() && event.plainText.contains(it, ignoreCase = true) }

        return if (event.messageType == "group") {
            val groupAllowed = when {
                targetPersona != null -> true
                napCfg.watchedGroups.isNotEmpty() -> event.groupId in napCfg.watchedGroups || isWatchedByAlias
                guardCfg.watchedChats.isNotEmpty() -> isWatchedByAlias
                else -> false
            }
            if (!groupAllowed) {
                if (napCfg.watchedGroups.isEmpty() && guardCfg.watchedChats.isEmpty() && guardCfg.enabled) {
                    mentionedByAlias
                } else false
            } else {
                val needMention = targetPersona?.replyOnlyWhenMentioned
                    ?: (napCfg.replyOnlyWhenMentionedInGroup || guardCfg.replyOnlyWhenMentioned)
                !needMention || mentionedByAlias
            }
        } else {
            val userAllowed = napCfg.allowAllPrivate ||
                targetPersona != null ||
                event.userId in napCfg.watchedUsers ||
                isWatchedByAlias
            userAllowed
        }
    }

    internal fun computeReconnectDelayMs(consecutiveFailures: Int): Long {
        val schedule = longArrayOf(5_000L, 15_000L, 30_000L, 60_000L, 120_000L)
        val idx = (consecutiveFailures - 1).coerceIn(0, schedule.lastIndex)
        return schedule[idx]
    }

    internal fun parseOneBotConfigJson(rawJson: String, fileName: String = ""): NapCatAutoDetectResult? {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        val net = root.optJSONObject("network") ?: return null
        fun pickEndpoint(arr: JSONArray?): JSONObject? {
            if (arr == null || arr.length() == 0) return null
            val list = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
            return list.firstOrNull { it.optBoolean("enable", true) } ?: list.firstOrNull()
        }
        fun normalizeHost(raw: String): String {
            val h = raw.trim()
            return if (h.isEmpty() || h == "0.0.0.0" || h == "::" || h == "*") "127.0.0.1" else h
        }
        val httpObj = pickEndpoint(net.optJSONArray("httpServers"))
        val wsObj = pickEndpoint(net.optJSONArray("websocketServers"))
        if (httpObj == null && wsObj == null) return null

        val httpPort = httpObj?.optInt("port", 3000) ?: 3000
        val httpHost = normalizeHost(httpObj?.optString("host", "127.0.0.1").orEmpty())
        val httpToken = httpObj?.optString("token", "").orEmpty().trim()

        val wsPort = wsObj?.optInt("port", 3001) ?: 3001
        val wsHost = normalizeHost(wsObj?.optString("host", "127.0.0.1").orEmpty())
        val wsToken = wsObj?.optString("token", "").orEmpty().trim()

        val uinMatch = Regex("onebot11_(\\d+)\\.json").find(fileName)
        val selfId = uinMatch?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
        return NapCatAutoDetectResult(
            httpUrl = "http://$httpHost:$httpPort",
            httpToken = httpToken,
            wsUrl = "ws://$wsHost:$wsPort",
            wsToken = wsToken,
            detectedSelfId = selfId,
            sourceFile = fileName
        )
    }

    private fun readNapCatConfigFileViaRoot(
        context: Context,
        fileGlob: String,
        preferDigitSuffix: Boolean = false,
        headLines: Int = 0
    ): Pair<String, String>? {
        val fullRoot = context.getSharedPreferences("jarvis_config", Context.MODE_PRIVATE).getInt("rootMode", 1) == 2
        if (!fullRoot) return null
        val userId = android.os.Process.myUid() / 100000
        val candidateGlobs = listOf(
            "/data_mirror/data_ce/null/$userId/$NAPCAT_RELATIVE_CONFIG_DIR/$fileGlob",
            "/data_mirror/data_ce/null/0/$NAPCAT_RELATIVE_CONFIG_DIR/$fileGlob",
            "/data/user/$userId/$NAPCAT_RELATIVE_CONFIG_DIR/$fileGlob",
            "/data/data/$NAPCAT_RELATIVE_CONFIG_DIR/$fileGlob"
        ).distinct().joinToString(" ")
        val (ok, listOut) = RootSystemController.execFast("ls -1 $candidateGlobs 2>/dev/null || true", 4_000L)
        if (!ok || listOut.isBlank()) return null
        val files = listOut.lines().map { it.trim() }.filter { it.endsWith(".json") }
        val chosen = if (preferDigitSuffix) {
            files.firstOrNull { Regex("_\\d+\\.json$").containsMatchIn(it) } ?: files.firstOrNull()
        } else {
            files.firstOrNull()
        } ?: return null
        val quoted = "'" + chosen.replace("'", "'\\''") + "'"
        val readCmd = if (headLines > 0) "head -n $headLines $quoted" else "cat $quoted"
        val (readOk, rawJson) = RootSystemController.execFast(readCmd, 4_000L)
        if (!readOk || rawJson.isBlank()) return null
        return File(chosen).name to rawJson
    }

    internal fun extractWebUiTokenFromRaw(raw: String): String? {
        runCatching { JSONObject(raw).optString("token").trim().takeIf { it.isNotEmpty() } }.getOrNull()?.let { return it }
        return Regex("\"token\"\\s*:\\s*\"([^\"]+)\"").find(raw)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun autoDetectLocalConfig(context: Context): NapCatConfig? {
        val (fileName, rawJson) = readNapCatConfigFileViaRoot(context, "onebot11*.json", preferDigitSuffix = true)
            ?: return null
        val parsed = parseOneBotConfigJson(rawJson, fileName) ?: return null
        val existing = loadConfig(context)
        val merged = existing.copy(
            httpUrl = parsed.httpUrl,
            wsUrl = parsed.wsUrl,
            httpToken = parsed.httpToken.ifBlank { existing.httpToken },
            wsToken = parsed.wsToken.ifBlank { existing.wsToken },
            selfId = if (parsed.detectedSelfId > 0L) parsed.detectedSelfId else existing.selfId
        )
        saveConfig(context, merged)
        appendLog("已自动读取本地 NapCat 配置 ($fileName)")
        return merged
    }

    private fun readWebUiTokenViaRoot(context: Context): String? {
        val (_, raw) = readNapCatConfigFileViaRoot(context, "webui.json", headLines = 15) ?: return null
        return extractWebUiTokenFromRaw(raw)
    }

    private fun postWebUiApi(port: Int, path: String, body: JSONObject, bearer: String? = null): JSONObject? {
        return runCatching {
            val conn = (URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 4_000
                readTimeout = 10_000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                if (!bearer.isNullOrBlank()) setRequestProperty("Authorization", "Bearer $bearer")
            }
            try {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
                val code = conn.responseCode
                val raw = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code in 200..299 && raw.isNotBlank()) JSONObject(raw) else null
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    private fun authenticateWebUi(context: Context, webUiPort: Int): String? {
        val tok = readWebUiTokenViaRoot(context) ?: return null
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$tok.napcat".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val authRes = postWebUiApi(webUiPort, "/api/auth/login", JSONObject().put("hash", digest)) ?: return null
        return authRes.optJSONObject("data")?.optString("Credential")?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun callOneBotApi(cfg: NapCatConfig, action: String, params: JSONObject): JSONObject? {
        val base = cfg.httpUrl.trim().trimEnd('/')
        if (base.isEmpty()) return null
        return runCatching {
            val conn = (URL("$base/$action").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 4_000
                readTimeout = 10_000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                if (cfg.httpToken.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${cfg.httpToken}")
                }
            }
            try {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(params.toString()) }
                val code = conn.responseCode
                val raw = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code in 200..299 && raw.isNotBlank()) JSONObject(raw) else null
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    private fun sendGroupMessage(cfg: NapCatConfig, groupId: Long, text: String): Boolean {
        val params = JSONObject().put("group_id", groupId).put("message", text)
        val res = callOneBotApi(cfg, "send_group_msg", params)
        return res?.optString("status") == "ok"
    }

    private fun sendPrivateMessage(cfg: NapCatConfig, userId: Long, text: String): Boolean {
        val params = JSONObject().put("user_id", userId).put("message", text)
        val res = callOneBotApi(cfg, "send_private_msg", params)
        return res?.optString("status") == "ok"
    }

    private fun fetchHistoryLines(cfg: NapCatConfig, msgType: String, targetId: Long, count: Int): List<String> {
        val action = if (msgType == "group") "get_group_msg_history" else "get_friend_msg_history"
        val params = JSONObject().put("count", count.coerceIn(1, 30))
        if (msgType == "group") params.put("group_id", targetId) else params.put("user_id", targetId)
        val res = callOneBotApi(cfg, action, params) ?: return emptyList()
        if (res.optString("status") != "ok") return emptyList()
        val msgs = res.optJSONObject("data")?.optJSONArray("messages") ?: return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until msgs.length()) {
            val m = msgs.optJSONObject(i) ?: continue
            val parsed = parseOneBotEvent(
                JSONObject(m.toString()).put("post_type", "message").put("message_type", msgType).toString(),
                selfId = 0L
            )
            if (parsed != null) {
                out += if (msgType == "group") "${parsed.senderName}: ${parsed.plainText}" else parsed.plainText
            }
        }
        return out.takeLast(count)
    }

    private fun isTcpPortOpen(host: String, port: Int, timeoutMs: Int = 500): Boolean = runCatching {
        Socket().use { s ->
            s.connect(InetSocketAddress(host, port), timeoutMs)
            true
        }
    }.getOrDefault(false)

    private fun extractPort(urlStr: String, defaultPort: Int): Pair<String, Int> {
        val uri = runCatching { URI(urlStr) }.getOrNull() ?: return "127.0.0.1" to defaultPort
        val host = uri.host?.takeIf { it.isNotBlank() } ?: "127.0.0.1"
        val port = if (uri.port > 0) uri.port else defaultPort
        return host to port
    }

    private fun resolveGroupId(cfg: NapCatConfig, rawTarget: String): Long? {
        rawTarget.trim().toLongOrNull()?.takeIf { it > 0L }?.let { return it }
        refreshCatalogCache(cfg, force = groupNameCache.isEmpty())
        val q = rawTarget.trim()
        return groupNameCache.entries.firstOrNull { it.value.equals(q, true) }?.key
            ?: groupNameCache.entries.firstOrNull { it.value.contains(q, true) }?.key
    }

    private fun resolveUserId(cfg: NapCatConfig, rawTarget: String): Long? {
        rawTarget.trim().toLongOrNull()?.takeIf { it > 0L }?.let { return it }
        refreshCatalogCache(cfg, force = friendNameCache.isEmpty())
        val q = rawTarget.trim()
        return friendNameCache.entries.firstOrNull { it.value.equals(q, true) }?.key
            ?: friendNameCache.entries.firstOrNull { it.value.contains(q, true) }?.key
    }

    private fun parseOptionalTargetPersona(arguments: JSONObject): NapCatTargetPersona? {
        val persona = arguments.optString("persona", arguments.optString("style", arguments.optString("personaPrompt", ""))).trim()
        val goal = arguments.optString("goal", "").trim()
        val hasMention = arguments.has("replyOnlyWhenMentioned")
        val hasCooldown = arguments.has("cooldownSeconds")
        if (persona.isEmpty() && goal.isEmpty() && !hasMention && !hasCooldown) return null
        return NapCatTargetPersona(
            persona = persona,
            roleplayMode = arguments.optBoolean("roleplayMode", persona.isNotBlank()),
            goal = goal,
            replyOnlyWhenMentioned = if (hasMention) arguments.optBoolean("replyOnlyWhenMentioned") else null,
            cooldownSeconds = if (hasCooldown) arguments.optInt("cooldownSeconds").coerceIn(1, 600) else null
        )
    }

    private fun applyWatchTarget(
        appCtx: Context,
        cfg: NapCatConfig,
        isGroup: Boolean,
        targetId: Long,
        add: Boolean,
        arguments: JSONObject
    ): NapCatConfig {
        val key = if (isGroup) "group:$targetId" else "private:$targetId"
        val nextPersonas = cfg.targetPersonas.toMutableMap()
        if (add) {
            parseOptionalTargetPersona(arguments)?.let { parsed ->
                nextPersonas[key] = parsed
            }
        } else if (!arguments.optBoolean("keepPersona", false)) {
            nextPersonas.remove(key)
        }
        if (arguments.optBoolean("clearPersona", false)) {
            nextPersonas.remove(key)
        }
        val nextGroups = if (isGroup) {
            if (add) (cfg.watchedGroups + targetId).distinct() else cfg.watchedGroups.filterNot { it == targetId }
        } else cfg.watchedGroups
        val nextUsers = if (!isGroup) {
            if (add) (cfg.watchedUsers + targetId).distinct() else cfg.watchedUsers.filterNot { it == targetId }
        } else cfg.watchedUsers
        return saveConfig(
            appCtx,
            cfg.copy(
                enabled = if (add) true else cfg.enabled,
                watchedGroups = nextGroups,
                watchedUsers = nextUsers,
                targetPersonas = nextPersonas
            )
        )
    }

    fun executeCapability(context: Context, arguments: JSONObject): CapabilityResult {
        val appCtx = context.applicationContext
        val action = arguments.optString("action", "status").trim().lowercase()
        val cfg = loadConfig(appCtx)

        return when (action) {
            "status" -> {
                val webUiUp = isTcpPortOpen("127.0.0.1", cfg.webUiPort)
                val (httpHost, httpPort) = extractPort(cfg.httpUrl, 3000)
                val (wsHost, wsPort) = extractPort(cfg.wsUrl, 3001)
                val httpUp = isTcpPortOpen(httpHost, httpPort)
                val wsPortUp = isTcpPortOpen(wsHost, wsPort)
                if (httpUp) {
                    refreshLoginAndCatalog(appCtx, cfg)
                }
                val activeQq = isActiveForQq(appCtx)
                val vpnActive = isVpnActive(appCtx)
                val coolingDown = isRiskControlCoolingDown()
                val remainSec = riskCooldownRemainingSeconds()
                val nativeFallbackActive = cfg.autoFallbackToNative && !activeQq && !coolingDown
                val summary = when {
                    activeQq ->
                        "NapCat QQ 专属省 Token 通道在线（WS 已连接，QQ=${liveSelfId.takeIf { it > 0L } ?: cfg.selfId} ${liveSelfNickname}，监听群 ${cfg.watchedGroups.size} 个 · 私聊 ${cfg.watchedUsers.size} 个）" +
                            (if (vpnActive) "；⚠ 检测到 VPN 运行中，建议关闭以防异地风控" else "")
                    coolingDown ->
                        "NapCat QQ 处于防风控冷却保护（剩余 ${remainSec}s，原因：${riskCooldownReason.ifBlank { "频繁掉线或风险信号" }}）；已暂停自动重连与发消息，建议关闭 VPN 并用手Q 正常静置养号"
                    wsConnected && !qqOnline ->
                        "NapCat OneBot 已连接但 QQ 账号当前离线（qqOnline=false，可能已掉线或触发安全风控；" +
                            (if (vpnActive) "检测到 VPN 开启，请先关闭 VPN 后" else "请先排查网络后") + "在手Q确认）"
                    webUiUp && !wsPortUp ->
                        "NapCat WebUI(:${cfg.webUiPort}) 运行中，但 OneBot(:$wsPort/:$httpPort) 未开启（请先到 6099 WebUI 登录 QQ 或尝试 action=quick_login）；当前 QQ 托管已自动无缝回退 Jarvis 原生通道"
                    else ->
                        "NapCat 离线（WS=${wsConnected}，原因：${lastFailureMsg.ifBlank { "服务未启动" }}）；当前 QQ 托管已由 Jarvis 原生通道接管"
                }
                CapabilityResult(
                    true,
                    summary,
                    cfg.toRedactedJson()
                        .put("wsConnected", wsConnected)
                        .put("qqOnline", qqOnline)
                        .put("activeForQq", activeQq)
                        .put("nativeFallbackActive", nativeFallbackActive)
                        .put("riskCooldownActive", coolingDown)
                        .put("riskCooldownRemainingSeconds", remainSec)
                        .put("riskCooldownReason", riskCooldownReason)
                        .put("vpnActive", vpnActive)
                        .put("webUiReachable", webUiUp)
                        .put("httpReachable", httpUp)
                        .put("wsPortReachable", wsPortUp)
                        .put("liveSelfId", liveSelfId)
                        .put("liveSelfNickname", liveSelfNickname)
                        .put("cachedGroups", groupNameCache.size)
                        .put("cachedFriends", friendNameCache.size)
                        .put("lastFailure", lastFailureMsg)
                        .put("recentLogs", JSONArray(recentLogs()))
                        .put("recentReplies", JSONArray().apply { recentReplyRecords().forEach { put(it) } })
                )
            }
            "clear_risk_cooldown" -> {
                synchronized(lock) {
                    riskCooldownUntilMs = 0L
                    riskCooldownReason = ""
                    offlineFlapTimestamps.clear()
                    lastQuickLoginAttemptMs = 0L
                }
                appendLog("已手动清除 NapCat QQ 风控冷却保护锁")
                CapabilityResult(true, "已清除 NapCat QQ 风控冷却锁（请确保已关闭 VPN、网络稳定后再操作）")
            }
            "login_status" -> {
                if (!isTcpPortOpen("127.0.0.1", cfg.webUiPort)) {
                    return CapabilityResult(false, "NapCat WebUI (:${cfg.webUiPort}) 未运行")
                }
                val cred = authenticateWebUi(appCtx, cfg.webUiPort)
                    ?: return CapabilityResult(false, "无法认证 NapCat WebUI（请确认开启完全 Root 模式且 webui.json 存在）")
                val statusData = postWebUiApi(cfg.webUiPort, "/api/QQLogin/CheckLoginStatus", JSONObject(), cred)?.optJSONObject("data") ?: JSONObject()
                val quickArr = postWebUiApi(cfg.webUiPort, "/api/QQLogin/GetQuickLoginList", JSONObject(), cred)?.optJSONArray("data") ?: JSONArray()
                val isLogin = statusData.optBoolean("isLogin", false)
                val phase = statusData.optString("loginPhase", "")
                val err = statusData.optString("loginError", "")
                val qr = statusData.optString("qrcodeurl", "")
                if (containsRiskControlSignal("$err $phase")) {
                    enterRiskCooldown("登录接口返回风控/安全异常：$err")
                }
                val vpnActive = isVpnActive(appCtx)
                val coolingDown = isRiskControlCoolingDown()
                val remainSec = riskCooldownRemainingSeconds()
                val data = JSONObject()
                    .put("isLogin", isLogin)
                    .put("loginPhase", phase)
                    .put("loginError", err)
                    .put("hasQrCode", qr.isNotBlank())
                    .put("qrCodeUrl", qr)
                    .put("quickLoginAccounts", quickArr)
                    .put("vpnActive", vpnActive)
                    .put("riskCooldownActive", coolingDown)
                    .put("riskCooldownRemainingSeconds", remainSec)
                val msg = if (isLogin) "NapCat QQ 已在线登录"
                else "NapCat QQ 未登录（phase=$phase, 可快捷登录账号=${quickArr}, 错误=${err.ifBlank { "无" }}）" +
                    (if (vpnActive) "；⚠ 检测到当前开启了 VPN/代理连接，登录极易触发异地风控，请先关闭 VPN" else "") +
                    (if (coolingDown) "；⚠ 当前处于风控冷却保护期（剩余 ${remainSec}s），请勿频繁尝试登录" else "")
                CapabilityResult(true, msg, data)
            }
            "quick_login" -> {
                val vpnActive = isVpnActive(appCtx)
                val forceLogin = arguments.optBoolean("force", false)
                val guardMsg = checkQuickLoginGuard(
                    nowMs = System.currentTimeMillis(),
                    lastAttemptMs = lastQuickLoginAttemptMs,
                    riskCooldownUntilMs = riskCooldownUntilMs,
                    vpnActive = vpnActive,
                    force = forceLogin
                )
                if (guardMsg != null) {
                    return CapabilityResult(
                        false,
                        guardMsg,
                        JSONObject()
                            .put("vpnActive", vpnActive)
                            .put("riskCooldownActive", isRiskControlCoolingDown())
                            .put("riskCooldownRemainingSeconds", riskCooldownRemainingSeconds())
                    )
                }
                if (!isTcpPortOpen("127.0.0.1", cfg.webUiPort)) {
                    return CapabilityResult(false, "NapCat WebUI (:${cfg.webUiPort}) 未运行")
                }
                val cred = authenticateWebUi(appCtx, cfg.webUiPort)
                    ?: return CapabilityResult(false, "无法认证 NapCat WebUI")
                val quickArr = postWebUiApi(cfg.webUiPort, "/api/QQLogin/GetQuickLoginList", JSONObject(), cred)?.optJSONArray("data") ?: JSONArray()
                val targetUin = arguments.optString("uin", "").trim()
                    .ifBlank { cfg.selfId.takeIf { it > 0L }?.toString().orEmpty() }
                    .ifBlank { quickArr.optString(0, "").trim() }
                if (targetUin.isBlank()) {
                    return CapabilityResult(false, "未找到可用的 NapCat 快捷登录账号，请通过 http://127.0.0.1:${cfg.webUiPort} 扫码登录")
                }
                lastQuickLoginAttemptMs = System.currentTimeMillis()
                val setRes = postWebUiApi(cfg.webUiPort, "/api/QQLogin/SetQuickLogin", JSONObject().put("uin", targetUin), cred)
                val setCode = setRes?.optInt("code", -1) ?: -1
                val setMsg = setRes?.optString("message", "").orEmpty()
                Thread.sleep(4_000L)
                val statusData = postWebUiApi(cfg.webUiPort, "/api/QQLogin/CheckLoginStatus", JSONObject(), cred)?.optJSONObject("data") ?: JSONObject()
                val isLogin = statusData.optBoolean("isLogin", false)
                val phase = statusData.optString("loginPhase", "")
                val loginError = statusData.optString("loginError", "")
                val qr = statusData.optString("qrcodeurl", "")
                if (containsRiskControlSignal("$setMsg $loginError $phase")) {
                    enterRiskCooldown("快捷登录返回风控信号：${loginError.ifBlank { setMsg }}")
                }
                if (isLogin) {
                    updateQqOnlineStatus(true, "quick_login")
                    reconnectNow(appCtx)
                    Thread.sleep(1_500L)
                }
                val data = JSONObject()
                    .put("uin", targetUin)
                    .put("setQuickLoginCode", setCode)
                    .put("setQuickLoginMessage", setMsg)
                    .put("isLogin", isLogin)
                    .put("loginPhase", phase)
                    .put("loginError", loginError)
                    .put("hasQrCode", qr.isNotBlank())
                    .put("qrCodeUrl", qr)
                    .put("wsConnected", wsConnected)
                    .put("vpnActive", vpnActive)
                    .put("riskCooldownActive", isRiskControlCoolingDown())
                val msg = if (isLogin) {
                    "NapCat QQ($targetUin) 快捷登录成功，WebSocket=${wsConnected}"
                } else {
                    "已发起快捷登录(QQ=$targetUin, code=$setCode $setMsg)；当前状态 isLogin=$isLogin, phase=$phase" +
                        (if (loginError.isNotBlank()) ", 提示=$loginError" else "") +
                        "（若手机端弹出登录确认请点允许，或通过 WebUI 扫码完成登录；严禁打开浏览器抢占主屏或用工具读取 webui.json/token，请直接将扫码提示转告主人并结束本轮）"
                }
                CapabilityResult(isLogin, msg, data)
            }
            "auto_detect" -> {
                val detected = autoDetectLocalConfig(appCtx)
                    ?: return CapabilityResult(false, "未读取到本地 NapCat onebot11 配置文件（需开启完全 Root 模式并确认 NapCat 已安装）")
                if (detected.enabled) startIfEnabled(appCtx)
                CapabilityResult(
                    true,
                    "已自动同步本地 NapCat 配置（http=${detected.httpUrl}, ws=${detected.wsUrl}, qq=${detected.selfId}）",
                    detected.toRedactedJson()
                )
            }
            "enable", "disable", "configure" -> {
                val enableOverride = when (action) {
                    "enable" -> true
                    "disable" -> false
                    else -> arguments.optBoolean("enabled", cfg.enabled)
                }
                fun parseIds(key: String, current: List<Long>): List<Long> {
                    val arr = arguments.optJSONArray(key) ?: return current
                    return (0 until arr.length()).mapNotNull { i ->
                        when (val v = arr.opt(i)) {
                            is Number -> v.toLong().takeIf { it > 0L }
                            is String -> v.trim().toLongOrNull()?.takeIf { it > 0L }
                            else -> null
                        }
                    }.distinct()
                }
                val minD = arguments.optInt("minDelaySeconds", cfg.minDelaySeconds).coerceIn(0, 30)
                val maxD = arguments.optInt("maxDelaySeconds", cfg.maxDelaySeconds).coerceIn(minD, 60)
                val next = saveConfig(
                    appCtx,
                    cfg.copy(
                        enabled = enableOverride,
                        httpUrl = arguments.optString("httpUrl", cfg.httpUrl).trim().ifBlank { cfg.httpUrl },
                        wsUrl = arguments.optString("wsUrl", cfg.wsUrl).trim().ifBlank { cfg.wsUrl },
                        httpToken = arguments.optString("httpToken", cfg.httpToken).trim(),
                        wsToken = arguments.optString("wsToken", cfg.wsToken).trim(),
                        watchedGroups = parseIds("watchedGroups", cfg.watchedGroups),
                        watchedUsers = parseIds("watchedUsers", cfg.watchedUsers),
                        allowAllPrivate = arguments.optBoolean("allowAllPrivate", cfg.allowAllPrivate),
                        replyOnlyWhenMentionedInGroup = arguments.optBoolean("replyOnlyWhenMentionedInGroup", cfg.replyOnlyWhenMentionedInGroup),
                        debounceMs = arguments.optLong("debounceMs", cfg.debounceMs).coerceIn(0L, 15_000L),
                        cooldownSeconds = arguments.optInt("cooldownSeconds", cfg.cooldownSeconds).coerceIn(2, 600),
                        minDelaySeconds = minD,
                        maxDelaySeconds = maxD,
                        maxHistoryFetch = arguments.optInt("maxHistoryFetch", cfg.maxHistoryFetch).coerceIn(0, 20),
                        autoFallbackToNative = arguments.optBoolean("autoFallbackToNative", cfg.autoFallbackToNative)
                    )
                )
                if (next.enabled) reconnectNow(appCtx) else stop()
                CapabilityResult(
                    true,
                    "NapCat QQ 专属通道已${if (next.enabled) "启用并连接" else "停用（QQ将走原生通道）"}",
                    next.toRedactedJson()
                )
            }
            "reconnect" -> {
                if (!cfg.enabled) saveConfig(appCtx, cfg.copy(enabled = true))
                reconnectNow(appCtx)
                CapabilityResult(true, "已触发 NapCat WebSocket 立即重连", loadConfig(appCtx).toRedactedJson())
            }
            "takeover" -> {
                val gRaw = arguments.optString("group", arguments.optString("groupId", "")).trim()
                val uRaw = arguments.optString("user", arguments.optString("userId", arguments.optString("qq", ""))).trim()
                val targetRaw = arguments.optString("target", "").trim()
                val typeHint = arguments.optString("type", "").trim().lowercase()
                val asGroup = when {
                    typeHint == "group" -> true
                    typeHint == "private" || typeHint == "user" -> false
                    gRaw.isNotEmpty() -> true
                    uRaw.isNotEmpty() -> false
                    else -> false
                }
                val raw = if (asGroup) gRaw.ifBlank { targetRaw } else uRaw.ifBlank { targetRaw }
                if (raw.isBlank()) {
                    return CapabilityResult(false, "takeover 需要提供 group/user/target 参数")
                }
                if (!isNapCatPresentOrConfiguredForQq(appCtx) || !isActiveForQq(appCtx)) {
                    val guardArgs = JSONObject(arguments.toString())
                        .put("action", if (asGroup) "watch_group" else "watch_user")
                        .put("target", raw)
                        .put("package", "com.tencent.mobileqq")
                        .put("replyOnlyWhenMentioned", arguments.optBoolean("replyOnlyWhenMentioned", false))
                        .put("allowForegroundFallback", arguments.optBoolean("allowForegroundFallback", true))
                    if (!guardArgs.has("roleplayMode") && guardArgs.optString("persona", guardArgs.optString("style", "")).isNotBlank()) {
                        guardArgs.put("roleplayMode", true)
                    }
                    val guardRes = ChatGuard24hManager.executeCapability(appCtx, guardArgs)
                    return CapabilityResult(
                        guardRes.ok,
                        "当前未启用 NapCat（免 Root 模式），已自动切换至 Jarvis 原生 24h QQ 实时守护：${guardRes.message}",
                        guardRes.data.put("fallbackChannel", "chat_guard_native")
                    )
                }
                val id = if (asGroup) resolveGroupId(cfg, raw) else resolveUserId(cfg, raw)
                if (id == null) {
                    return CapabilityResult(false, "未能解析 QQ ${if (asGroup) "群" else "用户"}「$raw」（可传纯数字号，或先登录后用 list_groups/list_friends 刷新）")
                }
                val next = applyWatchTarget(appCtx, cfg, asGroup, id, add = true, arguments = arguments)
                startIfEnabled(appCtx)
                val personaNote = next.targetPersonas[if (asGroup) "group:$id" else "private:$id"]?.persona?.take(24)
                    ?.let { " · 专属人设「$it…」" }.orEmpty()
                CapabilityResult(
                    true,
                    "已通过 NapCat 开启 QQ ${if (asGroup) "群 $id" else "私聊 $id"} 接管$personaNote（WS在线=${wsConnected}）",
                    next.toRedactedJson().put("wsConnected", wsConnected)
                )
            }
            "watch_group", "unwatch_group" -> {
                val target = arguments.optString("group", arguments.optString("target", arguments.optString("groupId", ""))).trim()
                val add = action == "watch_group"
                if (add && (!isNapCatPresentOrConfiguredForQq(appCtx) || !isActiveForQq(appCtx))) {
                    val guardArgs = JSONObject(arguments.toString())
                        .put("action", "watch_group")
                        .put("target", target)
                        .put("package", "com.tencent.mobileqq")
                        .put("replyOnlyWhenMentioned", arguments.optBoolean("replyOnlyWhenMentioned", false))
                        .put("allowForegroundFallback", arguments.optBoolean("allowForegroundFallback", true))
                    if (!guardArgs.has("roleplayMode") && guardArgs.optString("persona", guardArgs.optString("style", "")).isNotBlank()) {
                        guardArgs.put("roleplayMode", true)
                    }
                    val guardRes = ChatGuard24hManager.executeCapability(appCtx, guardArgs)
                    return CapabilityResult(
                        guardRes.ok,
                        "当前未启用 NapCat（免 Root 模式），已自动切换至 Jarvis 原生 24h QQ 群实时守护：${guardRes.message}",
                        guardRes.data.put("fallbackChannel", "chat_guard_native")
                    )
                }
                if (!add && (!isNapCatPresentOrConfiguredForQq(appCtx) || !isActiveForQq(appCtx))) {
                    return ChatGuard24hManager.executeCapability(
                        appCtx,
                        JSONObject().put("action", "remove_chat").put("target", target)
                    )
                }
                val gid = resolveGroupId(cfg, target)
                    ?: return CapabilityResult(false, "无法解析 QQ 群「$target」，请提供纯数字群号或先确保 NapCat 已登录在线")
                val next = applyWatchTarget(appCtx, cfg, isGroup = true, targetId = gid, add = add, arguments = arguments)
                if (add) startIfEnabled(appCtx)
                val gName = groupNameCache[gid]?.takeIf { it.isNotBlank() }?.let { "($it)" }.orEmpty()
                val personaNote = if (add) {
                    next.targetPersonas["group:$gid"]?.persona?.take(24)?.let { " · 专属人设「$it…」" }.orEmpty()
                } else ""
                CapabilityResult(
                    true,
                    if (add) "已将 QQ 群 $gid$gName 加入 NapCat 低功耗监听$personaNote" else "已取消 NapCat 群 $gid$gName 监听",
                    next.toRedactedJson().put("wsConnected", wsConnected)
                )
            }
            "watch_user", "unwatch_user" -> {
                val target = arguments.optString("user", arguments.optString("target", arguments.optString("userId", ""))).trim()
                val add = action == "watch_user"
                if (add && (!isNapCatPresentOrConfiguredForQq(appCtx) || !isActiveForQq(appCtx))) {
                    val guardArgs = JSONObject(arguments.toString())
                        .put("action", "watch_user")
                        .put("target", target)
                        .put("package", "com.tencent.mobileqq")
                        .put("replyOnlyWhenMentioned", arguments.optBoolean("replyOnlyWhenMentioned", false))
                        .put("allowForegroundFallback", arguments.optBoolean("allowForegroundFallback", true))
                    if (!guardArgs.has("roleplayMode") && guardArgs.optString("persona", guardArgs.optString("style", "")).isNotBlank()) {
                        guardArgs.put("roleplayMode", true)
                    }
                    val guardRes = ChatGuard24hManager.executeCapability(appCtx, guardArgs)
                    return CapabilityResult(
                        guardRes.ok,
                        "当前未启用 NapCat（免 Root 模式），已自动切换至 Jarvis 原生 24h QQ 私聊实时守护：${guardRes.message}",
                        guardRes.data.put("fallbackChannel", "chat_guard_native")
                    )
                }
                if (!add && (!isNapCatPresentOrConfiguredForQq(appCtx) || !isActiveForQq(appCtx))) {
                    return ChatGuard24hManager.executeCapability(
                        appCtx,
                        JSONObject().put("action", "remove_chat").put("target", target)
                    )
                }
                val uid = resolveUserId(cfg, target)
                    ?: return CapabilityResult(false, "无法解析 QQ 号「$target」，请提供纯数字 QQ 号或好友昵称")
                val next = applyWatchTarget(appCtx, cfg, isGroup = false, targetId = uid, add = add, arguments = arguments)
                if (add) startIfEnabled(appCtx)
                val personaNote = if (add) {
                    next.targetPersonas["private:$uid"]?.persona?.take(24)?.let { " · 专属人设「$it…」" }.orEmpty()
                } else ""
                CapabilityResult(
                    true,
                    if (add) "已将 QQ 用户 $uid 加入 NapCat 私聊监听$personaNote" else "已移除 NapCat 私聊监听 $uid",
                    next.toRedactedJson().put("wsConnected", wsConnected)
                )
            }
            "list_groups" -> {
                refreshCatalogCache(cfg, force = true)
                val arr = JSONArray()
                groupNameCache.entries.sortedBy { it.key }.forEach { (id, name) ->
                    arr.put(JSONObject().put("groupId", id).put("groupName", name))
                }
                if (arr.length() == 0) {
                    CapabilityResult(false, "未能获取 NapCat 群列表（请确认 NapCat QQ 已在 6099 登录且 3000 端口在线）")
                } else {
                    CapabilityResult(true, "已获取 ${arr.length()} 个 QQ 群（0 OCR 消耗）", JSONObject().put("groups", arr))
                }
            }
            "list_friends" -> {
                refreshCatalogCache(cfg, force = true)
                val arr = JSONArray()
                friendNameCache.entries.sortedBy { it.key }.forEach { (id, name) ->
                    arr.put(JSONObject().put("userId", id).put("name", name))
                }
                if (arr.length() == 0) {
                    CapabilityResult(false, "未能获取 NapCat 好友列表（请确认 NapCat QQ 已登录且 3000 端口在线）")
                } else {
                    CapabilityResult(true, "已获取 ${arr.length()} 个 QQ 好友", JSONObject().put("friends", arr))
                }
            }
            "get_history" -> {
                val count = arguments.optInt("count", 10).coerceIn(1, 30)
                val gRaw = arguments.optString("group", arguments.optString("groupId", "")).trim()
                val uRaw = arguments.optString("user", arguments.optString("userId", "")).trim()
                val (msgType, id) = when {
                    gRaw.isNotEmpty() -> "group" to (resolveGroupId(cfg, gRaw)
                        ?: return CapabilityResult(false, "未找到 QQ 群：$gRaw"))
                    uRaw.isNotEmpty() -> "private" to (resolveUserId(cfg, uRaw)
                        ?: return CapabilityResult(false, "未找到 QQ 好友：$uRaw"))
                    else -> return CapabilityResult(false, "get_history 需要提供 group 或 user")
                }
                val lines = fetchHistoryLines(cfg, msgType, id, count)
                if (lines.isEmpty()) {
                    CapabilityResult(false, "未能读取历史消息（NapCat 可能未登录或该会话无最近缓存）")
                } else {
                    CapabilityResult(
                        true,
                        "已通过 OneBot 协议拉取 ${lines.size} 条结构化历史消息",
                        JSONObject().put("type", msgType).put("targetId", id).put("messages", JSONArray(lines))
                    )
                }
            }
            "send_group" -> {
                val text = arguments.optString("text", arguments.optString("message", "")).trim()
                val gRaw = arguments.optString("group", arguments.optString("groupId", arguments.optString("target", ""))).trim()
                if (text.isBlank() || gRaw.isBlank()) return CapabilityResult(false, "send_group 需要提供 group 和 text")
                val gid = resolveGroupId(cfg, gRaw)
                    ?: return CapabilityResult(false, "未找到 QQ 群「$gRaw」；若 NapCat 未登录可改用 jarvis_phone_action/jarvis_virtual_screen")
                val ok = sendGroupMessage(cfg, gid, text)
                CapabilityResult(
                    ok,
                    if (ok) "已通过 NapCat 向 QQ 群 $gid 发送：${text.take(60)}"
                    else "NapCat 群消息发送失败（可能未登录），建议自动回退 Jarvis 原生通道发送"
                )
            }
            "send_private" -> {
                val text = arguments.optString("text", arguments.optString("message", "")).trim()
                val uRaw = arguments.optString("user", arguments.optString("userId", arguments.optString("target", ""))).trim()
                if (text.isBlank() || uRaw.isBlank()) return CapabilityResult(false, "send_private 需要提供 user 和 text")
                val uid = resolveUserId(cfg, uRaw)
                    ?: return CapabilityResult(false, "未找到 QQ 好友「$uRaw」；若 NapCat 未登录可改用 Jarvis 原生通道")
                val ok = sendPrivateMessage(cfg, uid, text)
                CapabilityResult(
                    ok,
                    if (ok) "已通过 NapCat 向 QQ $uid 发送私聊：${text.take(60)}"
                    else "NapCat 私聊发送失败（可能未登录），建议自动回退 Jarvis 原生通道发送"
                )
            }
            "poke" -> {
                val uRaw = arguments.optString("user", arguments.optString("userId", "")).trim()
                val uid = resolveUserId(cfg, uRaw)
                    ?: return CapabilityResult(false, "poke 需要提供目标 QQ 号或好友昵称（user）")
                val gRaw = arguments.optString("group", arguments.optString("groupId", "")).trim()
                val res = if (gRaw.isNotEmpty()) {
                    val gid = resolveGroupId(cfg, gRaw) ?: return CapabilityResult(false, "未找到 QQ 群：$gRaw")
                    callOneBotApi(cfg, "group_poke", JSONObject().put("group_id", gid).put("user_id", uid))
                } else {
                    callOneBotApi(cfg, "friend_poke", JSONObject().put("user_id", uid))
                }
                val ok = res?.optString("status") == "ok"
                CapabilityResult(ok, if (ok) "已通过 NapCat 发送戳一戳 -> $uid" else "戳一戳发送失败（NapCat 可能未登录）")
            }
            else -> CapabilityResult(false, "未知的 napcat.qq action：$action")
        }
    }

    private fun appendLog(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        synchronized(recentLogs) {
            if (recentLogs.size >= 30) recentLogs.removeFirst()
            recentLogs.addLast("[$ts] $msg")
        }
    }

    private fun recordReplyStat(
        chatKey: String,
        title: String,
        incoming: String,
        reply: String,
        personaTag: String,
        latencyMs: Long,
        ok: Boolean
    ) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val obj = JSONObject()
            .put("ts", ts)
            .put("chatKey", chatKey)
            .put("title", title)
            .put("incoming", incoming.take(60))
            .put("reply", reply.take(80))
            .put("persona", personaTag)
            .put("latencyMs", latencyMs)
            .put("ok", ok)
        synchronized(recentReplies) {
            if (recentReplies.size >= 10) recentReplies.removeFirst()
            recentReplies.addLast(obj)
        }
    }
}
