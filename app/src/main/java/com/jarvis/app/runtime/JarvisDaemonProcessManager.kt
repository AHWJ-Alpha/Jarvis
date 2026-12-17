package com.jarvis.app.runtime

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Node.js 常驻核心守护进程（jarvis-daemon :18790）生命周期管理器：
 * 运行在 :daemon 进程中，UI 进程被杀时保持存活。
 */
class JarvisDaemonProcessManager private constructor(private val context: Context) {
    private val root = File(context.filesDir, "jarvis")
    private val runtime = File(root, "runtime")
    private val daemonDir = File(root, "daemon")
    private val dataDir = File(root, "data")
    private val logs = File(root, "logs")
    private val mutex = Mutex()
    @Volatile private var process: Process? = null
    @Volatile private var lastHealthyAtMs: Long = 0L
    @Volatile var lastStartElapsedMs: Long = 0L
        private set
    @Volatile var lastStatusMessage: String = ""
        private set

    suspend fun start(): RuntimeLaunchResult = mutex.withLock { withContext(Dispatchers.IO) {
        val bootStart = System.currentTimeMillis()
        val bootstrap = BootstrapController(context)
        bootstrap.bootstrap()
        val nodeFile = File(runtime, "node")
        val compatFile = File(runtime, "android-compat.mjs")
        val entryFile = File(daemonDir, "entry.mjs")
        if (!nodeFile.isFile || !entryFile.isFile) {
            return@withContext RuntimeLaunchResult(false, RuntimeMode.EMBEDDED, "Jarvis Daemon 文件不完整")
        }
        if (process?.isAlive == true && healthy()) {
            lastStatusMessage = "Jarvis Daemon 已就绪 (:$PORT)"
            return@withContext RuntimeLaunchResult(true, RuntimeMode.EMBEDDED, lastStatusMessage)
        }
        stopProcess()
        logs.mkdirs()
        dataDir.mkdirs()
        writeLegacyConfigSnapshotIfNeeded(context, root, dataDir)
        pruneLogs(logs, keep = 10)
        val log = File(logs, "daemon-${System.currentTimeMillis()}.log")
        val builder = ProcessBuilder(
            "/system/bin/linker64",
            nodeFile.absolutePath,
            entryFile.absolutePath
        ).directory(daemonDir)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(log))

        val remoteEnabled = readRemoteAccessEnabled(dataDir)
        val env = builder.environment()
        env.putAll(
            buildDaemonEnvironment(
                runtimeDir = runtime,
                daemonDir = daemonDir,
                dataDir = dataDir,
                daemonToken = bootstrap.daemonToken(),
                bridgeToken = bootstrap.bridgeToken(),
                existingPath = env["PATH"].orEmpty(),
                hasAndroidCompat = compatFile.isFile && File(runtime, "dist").isDirectory,
                bindHost = if (remoteEnabled) "0.0.0.0" else BIND_HOST,
                legacyDir = root,
                logsDir = logs,
                gatewayTokenFile = File(root, "config/gateway.token")
            )
        )

        val launched = runCatching { builder.start() }.getOrElse {
            lastStatusMessage = "Jarvis Daemon 启动失败：${it.message}"
            return@withContext RuntimeLaunchResult(false, RuntimeMode.EMBEDDED, lastStatusMessage)
        }
        process = launched

        repeat(80) {
            if (healthy()) {
                lastHealthyAtMs = System.currentTimeMillis()
                lastStartElapsedMs = System.currentTimeMillis() - bootStart
                lastStatusMessage = "Jarvis Daemon 已就绪 (:$PORT, ${lastStartElapsedMs / 1000.0}s)"
                return@withContext RuntimeLaunchResult(true, RuntimeMode.EMBEDDED, lastStatusMessage)
            }
            if (!launched.isAlive) {
                val exitCode = runCatching { launched.exitValue() }.getOrNull()
                process = null
                lastStatusMessage = "Jarvis Daemon 已退出(exit=$exitCode)，请查看 ${log.name}"
                return@withContext RuntimeLaunchResult(false, RuntimeMode.EMBEDDED, lastStatusMessage)
            }
            Thread.sleep(250)
        }
        lastStatusMessage = "Jarvis Daemon 启动超时，请查看 ${log.name}"
        RuntimeLaunchResult(false, RuntimeMode.EMBEDDED, lastStatusMessage)
    } }

    suspend fun selfHealRestart(): RuntimeLaunchResult {
        stop()
        return start()
    }

    suspend fun stop(): Boolean = mutex.withLock { withContext(Dispatchers.IO) {
        stopProcess()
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

    fun currentProcessRssMb(): Long {
        val pid = OpenClawProcessManager.resolveProcessPid(process, "entry.mjs") ?: return -1L
        val statusText = runCatching { File("/proc/$pid/status").readText() }.getOrNull() ?: return -1L
        val kb = OpenClawProcessManager.parseVmRssKbFromProcStatus(statusText)
        return if (kb >= 0L) kb / 1024L else -1L
    }

    /** 仅当空闲且 Daemon RSS 异常膨胀超出上限时平滑重启回收内存。 */
    suspend fun recycleIfBloated(hasActiveWork: Boolean, rssLimitMb: Long = 260L): Boolean {
        if (hasActiveWork || process?.isAlive != true) return false
        val rssMb = currentProcessRssMb()
        if (rssMb < rssLimitMb) return false
        selfHealRestart()
        return true
    }

    fun latestLogTail(maxLines: Int = 10): List<String> = runCatching {
        val newest = logs.listFiles { f -> f.isFile && f.name.startsWith("daemon-") && f.name.endsWith(".log") }
            ?.maxByOrNull { it.lastModified() }
            ?: return emptyList()
        newest.readLines(Charsets.UTF_8)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .takeLast(maxLines.coerceIn(1, 30))
    }.getOrDefault(emptyList())

    private fun healthy(): Boolean = runCatching {
        val connection = URL(healthUrl()).openConnection() as HttpURLConnection
        connection.connectTimeout = 1000
        connection.readTimeout = 1000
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
        const val PORT = 18790
        const val BIND_HOST = "127.0.0.1"

        @Volatile private var instance: JarvisDaemonProcessManager? = null

        fun get(context: Context): JarvisDaemonProcessManager = instance ?: synchronized(this) {
            instance ?: JarvisDaemonProcessManager(context.applicationContext).also { instance = it }
        }

        internal fun healthUrl(port: Int = PORT): String = "http://$BIND_HOST:$port/api/health"

        internal fun pruneLogs(logsDir: File, keep: Int = 10): Int {
            val all = logsDir.listFiles { f -> f.isFile && f.name.startsWith("daemon-") && f.name.endsWith(".log") }
                ?.sortedByDescending { it.lastModified() }
                .orEmpty()
            var deleted = 0
            all.drop(keep.coerceAtLeast(0)).forEach { f ->
                if (runCatching { f.delete() }.getOrDefault(false)) deleted += 1
            }
            return deleted
        }

        internal fun writeLegacyConfigSnapshotIfNeeded(context: Context, rootDir: File, dataDir: File): Boolean {
            if (File(dataDir, "migration_meta.json").isFile) return false
            val prefs = context.getSharedPreferences("jarvis_config", Context.MODE_PRIVATE)
            val snap = JSONObject().apply {
                put("modelBaseUrl", prefs.getString("modelBaseUrl", "").orEmpty())
                put("modelApiKey", prefs.getString("modelApiKey", "").orEmpty())
                put("modelName", prefs.getString("modelName", "").orEmpty())
                put("modelChain", prefs.getString("modelChain", "").orEmpty())
                put("deepThinkingEnabled", prefs.getBoolean("deepThinkingEnabled", false))
                put("reasoningEffort", prefs.getString("reasoningEffort", "off").orEmpty())
                put("deepThinkingModel", prefs.getString("deepThinkingModel", "").orEmpty())
                put("visionBaseUrl", prefs.getString("visionBaseUrl", "").orEmpty())
                put("visionApiKey", prefs.getString("visionApiKey", "").orEmpty())
                put("visionModel", prefs.getString("visionModel", "").orEmpty())
                put("mentorPrompt", prefs.getString("mentorPrompt", "").orEmpty())
                put("worldBook", prefs.getString("worldBook", "").orEmpty())
                put("floatingAssistantEnabled", prefs.getBoolean("floatingAssistantEnabled", false))
                put("remoteAccessEnabled", prefs.getBoolean("remoteAccessEnabled", false))
                put("remoteDeviceControl", prefs.getBoolean("remoteDeviceControl", false))
                put("rootMode", prefs.getInt("rootMode", 1))
            }
            val cfgDir = File(rootDir, "config").apply { mkdirs() }
            val target = File(cfgDir, "legacy-config-snapshot.json")
            val tmp = File(cfgDir, "legacy-config-snapshot.json.tmp")
            return runCatching {
                tmp.writeText(snap.toString(2), Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    target.writeText(snap.toString(2), Charsets.UTF_8)
                    tmp.delete()
                }
                true
            }.getOrDefault(false)
        }

        internal fun readConfiguredEngine(dataDir: File): String = runCatching {
            val f = File(dataDir, "settings.json")
            if (!f.isFile) return@runCatching "openclaw"
            JSONObject(f.readText(Charsets.UTF_8)).optString("engine", "openclaw").ifBlank { "openclaw" }
        }.getOrDefault("openclaw")

        internal fun readRemoteAccessEnabled(dataDir: File): Boolean = runCatching {
            val f = File(dataDir, "settings.json")
            if (!f.isFile) return@runCatching false
            JSONObject(f.readText(Charsets.UTF_8)).optBoolean("remoteAccessEnabled", false)
        }.getOrDefault(false)

        internal fun buildDaemonEnvironment(
            runtimeDir: File,
            daemonDir: File,
            dataDir: File,
            daemonToken: String,
            bridgeToken: String,
            existingPath: String = "",
            hasAndroidCompat: Boolean = true,
            port: Int = PORT,
            bindHost: String = BIND_HOST,
            legacyDir: File = dataDir.parentFile ?: daemonDir.parentFile ?: dataDir,
            logsDir: File = File(legacyDir, "logs"),
            gatewayTokenFile: File = File(legacyDir, "config/gateway.token")
        ): Map<String, String> {
            val nodeFile = File(runtimeDir, "node")
            val compatFile = File(runtimeDir, "android-compat.mjs")
            val homeDir = File(runtimeDir, "home").apply { mkdirs() }
            val tmpDir = File(runtimeDir, "tmp").apply { mkdirs() }
            val nodeOpts = if (hasAndroidCompat) {
                "--max-old-space-size=192 --max-semi-space-size=4 --import=${compatFile.absolutePath}"
            } else {
                "--max-old-space-size=192 --max-semi-space-size=4"
            }
            return linkedMapOf(
                "LD_LIBRARY_PATH" to File(runtimeDir, "lib").absolutePath,
                "PREFIX" to runtimeDir.absolutePath,
                "TERMUX_PREFIX" to runtimeDir.absolutePath,
                "PATH" to listOf(File(runtimeDir, "bin").absolutePath, existingPath).filter { it.isNotBlank() }.joinToString(":"),
                "HOME" to homeDir.absolutePath,
                "TMPDIR" to tmpDir.absolutePath,
                "JARVIS_NODE_PATH" to nodeFile.absolutePath,
                "JARVIS_ANDROID_COMPAT" to compatFile.absolutePath,
                "NODE_OPTIONS" to nodeOpts,
                "NODE_PATH" to File(runtimeDir, "node_modules").absolutePath,
                "JARVIS_RUNTIME_DIR" to runtimeDir.absolutePath,
                "JARVIS_RUNTIME_NODE_MODULES" to File(runtimeDir, "node_modules").absolutePath,
                "UV_THREADPOOL_SIZE" to "2",
                "OPENSSL_CONF" to File(runtimeDir, "etc/tls/openssl.cnf").absolutePath,
                "SSL_CERT_FILE" to File(runtimeDir, "etc/tls/cert.pem").absolutePath,
                "JARVIS_DAEMON_PORT" to port.toString(),
                "JARVIS_DAEMON_BIND" to bindHost,
                "JARVIS_DAEMON_AUTOSTART" to "1",
                "JARVIS_DAEMON_TOKEN" to daemonToken,
                "JARVIS_BRIDGE_URL" to "http://127.0.0.1:18791",
                "JARVIS_BRIDGE_TOKEN" to bridgeToken,
                "JARVIS_DATA_DIR" to dataDir.absolutePath,
                "JARVIS_LEGACY_DIR" to legacyDir.absolutePath,
                "JARVIS_LOGS_DIR" to logsDir.absolutePath,
                "JARVIS_GATEWAY_URL" to "http://127.0.0.1:18789",
                "JARVIS_GATEWAY_TOKEN_FILE" to gatewayTokenFile.absolutePath,
                "JARVIS_PID_FILE" to File(daemonDir, "daemon.pid").absolutePath
            )
        }
    }
}
