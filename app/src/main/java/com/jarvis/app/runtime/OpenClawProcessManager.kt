package com.jarvis.app.runtime

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

data class RuntimeLaunchResult(
    val started: Boolean,
    val mode: RuntimeMode,
    val message: String,
    val pid: Long? = null
)

class OpenClawProcessManager private constructor(private val context: Context) {
    private val root = File(context.filesDir, "jarvis")
    private val runtime = File(root, "runtime")
    private val logs = File(root, "logs")
    private val config = GatewayConfig(context)
    private val mutex = Mutex()
    @Volatile private var process: Process? = null
    @Volatile private var lastHealthyAtMs: Long = 0L
    @Volatile var lastStartElapsedMs: Long = 0L
        private set
    @Volatile var lastCleanedLocks: Int = 0
        private set
    @Volatile var lastStatusMessage: String = ""
        private set

    suspend fun start(): RuntimeLaunchResult = mutex.withLock { withContext(Dispatchers.IO) {
        val bootStart = System.currentTimeMillis()
        BootstrapController(context).bootstrap()
        if (!File(runtime, "node").isFile || !File(runtime, "openclaw.mjs").isFile) {
            return@withContext RuntimeLaunchResult(false, RuntimeMode.EMBEDDED, "内置运行时文件不完整；请使用运行时修复")
        }
        val changed = runCatching { config.synchronize() }.getOrElse {
            return@withContext RuntimeLaunchResult(false, RuntimeMode.EMBEDDED, "Gateway 配置失败：${it.message}")
        }
        // 模型回退告警（如主模型未配置）与识图注册结果随启动结果一起交给用户，避免静默降级。
        val warning = config.lastWarning?.takeIf { it.isNotBlank() }
        val visionNote = if (config.visionRegistered) {
            "识图模型已注册（" + config.visionRegistration.name.lowercase() + "）"
        } else {
            null
        }
        fun notice(base: String): String = listOfNotNull(base, warning, visionNote).joinToString("；")
        if (!changed && healthy()) {
            val msg = if (process?.isAlive == true) "OpenClaw Gateway 已就绪" else "OpenClaw Gateway 已就绪（守护进程托管）"
            lastStatusMessage = notice(msg)
            return@withContext RuntimeLaunchResult(true, RuntimeMode.EMBEDDED, lastStatusMessage)
        }
        stopProcess()
        // 启动前自动清理上次崩溃/强杀残留的孤儿锁文件，彻底消灭“等待 300s 锁所有权”卡死
        val cleaned = cleanupStaleGatewayLocks(runtime, gatewayAlive = false)
        lastCleanedLocks = cleaned
        val cleanNote = if (cleaned > 0) "（已自愈清理 $cleaned 个残留锁）" else ""
        logs.mkdirs()
        runCatching {
            val oldLogs = logs.listFiles { f -> f.isFile && f.name.startsWith("openclaw-") && f.name.endsWith(".log") }
                ?.sortedByDescending { it.lastModified() }
                .orEmpty()
            oldLogs.drop(15).forEach { it.delete() }
        }
        val log = File(logs, "openclaw-${System.currentTimeMillis()}.log")
        val builder = ProcessBuilder(
            "/system/bin/linker64", File(runtime, "node").absolutePath,
            File(runtime, "openclaw.mjs").absolutePath,
            "gateway", "--allow-unconfigured", "--bind", "loopback", "--port", "18789"
        ).directory(runtime).redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
        val env = builder.environment()
        env["LD_LIBRARY_PATH"] = File(runtime, "lib").absolutePath
        env["PREFIX"] = runtime.absolutePath
        env["TERMUX_PREFIX"] = runtime.absolutePath
        env["PATH"] = "${File(runtime, "bin").absolutePath}:${env["PATH"].orEmpty()}"
        env["HOME"] = File(runtime, "home").apply { mkdirs() }.absolutePath
        env["TMPDIR"] = File(runtime, "tmp").apply { mkdirs() }.absolutePath
        env["NODE_PATH"] = File(runtime, "node_modules").absolutePath
        env["OPENCLAW_HOME"] = File(runtime, "openclaw-home").apply { mkdirs() }.absolutePath
        env["OPENCLAW_STATE_DIR"] = env["OPENCLAW_HOME"]!!
        env["OPENCLAW_CONFIG_PATH"] = File(runtime, "openclaw-home/openclaw.json").absolutePath
        env["OPENCLAW_NO_RESPAWN"] = "1"
        env["OPENCLAW_NO_AUTO_UPDATE"] = "1"
        env["JARVIS_NODE_PATH"] = File(runtime, "node").absolutePath
        env["JARVIS_ANDROID_COMPAT"] = File(runtime, "android-compat.mjs").absolutePath
        env["NODE_OPTIONS"] = "--max-old-space-size=384 --max-semi-space-size=8 --import=${env["JARVIS_ANDROID_COMPAT"]}"
        env["UV_THREADPOOL_SIZE"] = "2"
        env["OPENSSL_CONF"] = File(runtime, "etc/tls/openssl.cnf").absolutePath
        env["SSL_CERT_FILE"] = File(runtime, "etc/tls/cert.pem").absolutePath
        env["JARVIS_BRIDGE_URL"] = "http://127.0.0.1:18791"
        env["JARVIS_BRIDGE_TOKEN"] = BootstrapController(context).bridgeToken()
        val launched = runCatching { builder.start() }.getOrElse {
            return@withContext RuntimeLaunchResult(false, RuntimeMode.EMBEDDED, "内置 Gateway 启动失败：${it.message}")
        }
        process = launched
        repeat(90) {
            if (healthy()) {
                lastHealthyAtMs = System.currentTimeMillis()
                lastStartElapsedMs = System.currentTimeMillis() - bootStart
                lastStatusMessage = notice("OpenClaw Gateway 已就绪$cleanNote（${lastStartElapsedMs / 1000.0}s）")
                return@withContext RuntimeLaunchResult(true, RuntimeMode.EMBEDDED, lastStatusMessage)
            }
            if (!launched.isAlive) {
                process = null
                lastStatusMessage = notice("Gateway 已退出，请查看 ${log.name}")
                return@withContext RuntimeLaunchResult(false, RuntimeMode.EMBEDDED, lastStatusMessage)
            }
            Thread.sleep(1000)
        }
        lastStatusMessage = notice("Gateway 启动超时，请查看 ${log.name}")
        RuntimeLaunchResult(false, RuntimeMode.EMBEDDED, lastStatusMessage)
    } }

    /** 确保 Gateway 已就绪；若刚启动完毕且健康，则直接复用而非强杀重启。 */
    suspend fun ensureRunning(): RuntimeLaunchResult = start()

    /** 一键自愈重启：强制停旧进程 + 清理全部残留锁文件 + 重载最新配置并校验 18789 就绪。 */
    suspend fun selfHealRestart(): RuntimeLaunchResult {
        stop()
        return start()
    }

    /** 读取最新一条 OpenClaw 日志的尾部关键行，供手机端实时诊断面板直接展示。 */
    fun latestLogTail(maxLines: Int = 6): List<String> = runCatching {
        val newest = logs.listFiles { f -> f.isFile && f.name.startsWith("openclaw-") && f.name.endsWith(".log") }
            ?.maxByOrNull { it.lastModified() }
            ?: return emptyList()
        newest.readLines(Charsets.UTF_8)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .takeLast(maxLines.coerceIn(1, 20))
    }.getOrDefault(emptyList())

    suspend fun stop(): Boolean = mutex.withLock { withContext(Dispatchers.IO) {
        stopProcess()
        cleanupStaleGatewayLocks(runtime, gatewayAlive = false)
        true
    } }

    fun isProcessAlive(): Boolean = process?.isAlive == true

    fun isHealthyCached(ttlMs: Long = 30_000L): Boolean {
        val proc = process ?: return false
        if (!proc.isAlive) {
            lastHealthyAtMs = 0L
            return false
        }
        val now = System.currentTimeMillis()
        if (lastHealthyAtMs > 0L && now - lastHealthyAtMs < ttlMs) return true
        val ok = healthy()
        if (ok) lastHealthyAtMs = now else lastHealthyAtMs = 0L
        return ok
    }

    fun isRunning(): Boolean = process?.isAlive == true && healthy()
    fun token(): String = config.token()

    private fun healthy(): Boolean = runCatching {
        val connection = URL("http://127.0.0.1:18789/v1/models").openConnection() as HttpURLConnection
        connection.connectTimeout = 1000
        connection.readTimeout = 1000
        connection.setRequestProperty("Authorization", "Bearer ${config.token()}")
        val ok = connection.responseCode == 200
        connection.disconnect()
        if (ok) lastHealthyAtMs = System.currentTimeMillis()
        ok
    }.getOrDefault(false)

    private fun stopProcess() {
        val current = process ?: return
        current.destroy()
        if (!current.waitFor(1500, TimeUnit.MILLISECONDS)) current.destroyForcibly()
        process = null
    }

    companion object {
        @Volatile private var instance: OpenClawProcessManager? = null
        fun get(context: Context): OpenClawProcessManager = instance ?: synchronized(this) {
            instance ?: OpenClawProcessManager(context.applicationContext).also { instance = it }
        }

        /**
         * 清理 OpenClaw 残留孤儿锁文件（仅在确认无存活 Gateway 进程时执行，避免误删运行中锁）。
         */
        internal fun cleanupStaleGatewayLocks(runtimeDir: File, gatewayAlive: Boolean): Int {
            if (gatewayAlive) return 0
            val tmpRoot = File(runtimeDir, "openclaw-home/tmp")
            if (!tmpRoot.isDirectory) return 0
            var deleted = 0
            tmpRoot.walkTopDown().maxDepth(3).forEach { f ->
                if (f.isFile && f.name.endsWith(".lock")) {
                    if (runCatching { f.delete() }.getOrDefault(false)) deleted += 1
                }
            }
            return deleted
        }
    }
}
