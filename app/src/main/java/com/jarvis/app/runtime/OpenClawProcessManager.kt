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
    @Volatile private var lastActivityAtMs: Long = 0L
    @Volatile private var lastLaunchedAtMs: Long = 0L
    @Volatile private var lastRecycledAtMs: Long = 0L
    @Volatile var sleepingByGovernor: Boolean = false
        private set
    @Volatile var lastStartElapsedMs: Long = 0L
        private set
    @Volatile var lastCleanedLocks: Int = 0
        private set
    @Volatile var lastStatusMessage: String = ""
        private set

    suspend fun start(): RuntimeLaunchResult = mutex.withLock { withContext(Dispatchers.IO) {
        val bootStart = System.currentTimeMillis()
        sleepingByGovernor = false
        lastActivityAtMs = bootStart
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
        val withinBootGrace = process?.isAlive == true && lastLaunchedAtMs > 0L && (System.currentTimeMillis() - lastLaunchedAtMs) < 90_000L
        if (!changed && (isHealthyCached(20_000L) || healthy(timeoutMs = 2_500) || withinBootGrace)) {
            if (withinBootGrace && !isHealthyCached(5_000L)) {
                healthy(timeoutMs = 3_000)
            }
            markActivity()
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
        env["NODE_OPTIONS"] = "--max-old-space-size=512 --max-semi-space-size=8 --import=${env["JARVIS_ANDROID_COMPAT"]}"
        env["UV_THREADPOOL_SIZE"] = "2"
        env["OPENSSL_CONF"] = File(runtime, "etc/tls/openssl.cnf").absolutePath
        env["SSL_CERT_FILE"] = File(runtime, "etc/tls/cert.pem").absolutePath
        env["JARVIS_BRIDGE_URL"] = "http://127.0.0.1:18791"
        env["JARVIS_BRIDGE_TOKEN"] = BootstrapController(context).bridgeToken()
        env["JARVIS_DAEMON_URL"] = "http://127.0.0.1:${JarvisDaemonProcessManager.PORT}"
        env["JARVIS_DAEMON_TOKEN"] = BootstrapController(context).daemonToken()
        val launched = runCatching { builder.start() }.getOrElse {
            return@withContext RuntimeLaunchResult(false, RuntimeMode.EMBEDDED, "内置 Gateway 启动失败：${it.message}")
        }
        process = launched
        lastLaunchedAtMs = System.currentTimeMillis()
        lastActivityAtMs = lastLaunchedAtMs
        repeat(90) {
            if (healthy()) {
                lastHealthyAtMs = System.currentTimeMillis()
                lastActivityAtMs = lastHealthyAtMs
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

    fun markActivity(nowMs: Long = System.currentTimeMillis()) {
        lastActivityAtMs = nowMs
    }

    fun currentProcessRssMb(): Long {
        val pid = resolveProcessPid(process, "openclaw.mjs") ?: return -1L
        val statusText = runCatching { File("/proc/$pid/status").readText() }.getOrNull() ?: return -1L
        val kb = parseVmRssKbFromProcStatus(statusText)
        return if (kb >= 0L) kb / 1024L else -1L
    }

    /**
     * 按内存水位与空闲时长自适应降载：
     * - 正在处理任务时不打断；
     * - 亮屏空闲 >= 12 分钟或息屏空闲 >= 3 分钟自动让 OpenClaw 休眠（释放 ~600–900 MB，Daemon native_loop 自动无缝接管）；
     * - 仅在冷启动稳定且距上次回收 >= 15 分钟后，若 RSS 仍异常突破 1150 MB 才平滑重启防内存泄漏。
     */
    suspend fun trimOrSleepIfNeeded(
        screenOn: Boolean,
        hasActiveWork: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        val proc = process
        if (proc == null || !proc.isAlive) return "not_running"
        if (mutex.isLocked) {
            lastActivityAtMs = nowMs
            return "starting"
        }
        val sinceLaunchMs = if (lastLaunchedAtMs > 0L) (nowMs - lastLaunchedAtMs).coerceAtLeast(0L) else Long.MAX_VALUE
        if (sinceLaunchMs < 90_000L) {
            lastActivityAtMs = nowMs
            return "boot_grace"
        }
        if (hasActiveWork) {
            lastActivityAtMs = nowMs
            return "active"
        }
        val baseTs = maxOf(lastActivityAtMs, lastLaunchedAtMs).let { if (it > 0L) it else nowMs }
        val idleMs = (nowMs - baseTs).coerceAtLeast(0L)
        val sinceRecycleMs = if (lastRecycledAtMs > 0L) (nowMs - lastRecycledAtMs).coerceAtLeast(0L) else Long.MAX_VALUE
        val rssMb = currentProcessRssMb()
        return when (decideMemoryAction(rssMb, idleMs, screenOn, hasActiveWork = false, sinceLastRecycleMs = sinceRecycleMs)) {
            MemoryAction.IDLE_SLEEP -> {
                sleepingByGovernor = true
                stop()
                "idle_sleep(rss=${rssMb}MB,idle=${idleMs / 1000}s)"
            }
            MemoryAction.RECYCLE_RESTART -> {
                lastRecycledAtMs = nowMs
                selfHealRestart()
                "recycled(rss=${rssMb}MB)"
            }
            MemoryAction.KEEP -> "keep(rss=${rssMb}MB)"
        }
    }

    private fun healthy(timeoutMs: Int = 2_000): Boolean = runCatching {
        val connection = URL("http://127.0.0.1:18789/v1/models").openConnection() as HttpURLConnection
        connection.connectTimeout = timeoutMs
        connection.readTimeout = timeoutMs
        connection.setRequestProperty("Authorization", "Bearer ${config.token()}")
        val ok = connection.responseCode == 200
        connection.disconnect()
        if (ok) lastHealthyAtMs = System.currentTimeMillis()
        ok
    }.getOrDefault(false)

    private fun stopProcess() {
        val current = process ?: return
        current.destroy()
        if (!current.waitFor(3500, TimeUnit.MILLISECONDS)) {
            current.destroyForcibly()
            current.waitFor(2000, TimeUnit.MILLISECONDS)
        }
        process = null
        lastHealthyAtMs = 0L
        lastActivityAtMs = 0L
        lastLaunchedAtMs = 0L
    }

    internal enum class MemoryAction { KEEP, RECYCLE_RESTART, IDLE_SLEEP }

    companion object {
        @Volatile private var instance: OpenClawProcessManager? = null
        fun get(context: Context): OpenClawProcessManager = instance ?: synchronized(this) {
            instance ?: OpenClawProcessManager(context.applicationContext).also { instance = it }
        }

        internal fun parseVmRssKbFromProcStatus(statusText: String): Long {
            val m = Regex("VmRSS:\\s*(\\d+)\\s*kB", RegexOption.IGNORE_CASE).find(statusText) ?: return -1L
            return m.groupValues[1].toLongOrNull() ?: -1L
        }

        internal fun decideMemoryAction(
            rssMb: Long,
            idleMs: Long,
            screenOn: Boolean,
            hasActiveWork: Boolean,
            rssLimitMb: Long = 1150L,
            idleSleepScreenOnMs: Long = 12 * 60_000L,
            idleSleepScreenOffMs: Long = 3 * 60_000L,
            minIdleForRecycleMs: Long = 3 * 60_000L,
            sinceLastRecycleMs: Long = Long.MAX_VALUE,
            recycleCooldownMs: Long = 15 * 60_000L
        ): MemoryAction {
            if (hasActiveWork) return MemoryAction.KEEP
            val sleepCutoff = if (screenOn) idleSleepScreenOnMs else idleSleepScreenOffMs
            if (idleMs >= sleepCutoff) return MemoryAction.IDLE_SLEEP
            if (rssMb >= rssLimitMb && idleMs >= minIdleForRecycleMs && sinceLastRecycleMs >= recycleCooldownMs) {
                return MemoryAction.RECYCLE_RESTART
            }
            return MemoryAction.KEEP
        }

        internal fun resolveProcessPid(proc: Process?, cmdlineNeedle: String): Long? {
            if (proc != null) {
                runCatching {
                    val m = proc.javaClass.getMethod("pid")
                    (m.invoke(proc) as? Number)?.toLong()?.takeIf { it > 0L }
                }.getOrNull()?.let { return it }
                runCatching {
                    val f = proc.javaClass.getDeclaredField("pid").apply { isAccessible = true }
                    (f.get(proc) as? Number)?.toLong()?.takeIf { it > 0L }
                }.getOrNull()?.let { return it }
            }
            if (cmdlineNeedle.isBlank()) return null
            return runCatching {
                File("/proc").listFiles { d -> d.isDirectory && d.name.all { it.isDigit() } }?.forEach { dir ->
                    val cmd = runCatching { File(dir, "cmdline").readText() }.getOrDefault("")
                    if (cmd.contains(cmdlineNeedle)) {
                        return@runCatching dir.name.toLongOrNull()
                    }
                }
                null
            }.getOrNull()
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
