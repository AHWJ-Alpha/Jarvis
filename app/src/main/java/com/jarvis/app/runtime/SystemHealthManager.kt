package com.jarvis.app.runtime

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

data class MemInfoSnapshot(
    val totalMb: Long,
    val availableMb: Long,
    val usedMb: Long,
    val usedPercent: Int,
    val swapTotalMb: Long = 0L,
    val swapUsedMb: Long = 0L
)

data class ProcessUsage(
    val pid: Int,
    val name: String,
    val cpuPercent: Double,
    val rssMb: Long,
    val protected: Boolean,
    val user: String = "",
    val packageName: String = name.substringBefore(':'),
    val category: String = "other"
) {
    fun toJson(): JSONObject = JSONObject()
        .put("pid", pid)
        .put("name", name)
        .put("packageName", packageName)
        .put("user", user)
        .put("category", category)
        .put("cpuPercent", (cpuPercent * 10.0).roundToInt() / 10.0)
        .put("rssMb", rssMb)
        .put("protected", protected)
}

data class SystemVitals(
    val ramTotalMb: Long = -1L,
    val ramAvailableMb: Long = -1L,
    val ramUsedMb: Long = -1L,
    val ramUsedPercent: Int = -1,
    val swapTotalMb: Long = 0L,
    val swapUsedMb: Long = 0L,
    val lowMemory: Boolean = false,
    val memoryPressure: String = "unknown",
    val cpuCores: Int = 0,
    val cpuUsagePercent: Int = -1,
    val cpuLoad1m: Double = Double.NaN,
    val cpuPressure: String = "unknown",
    val batteryTemperatureC: Double = Double.NaN,
    val thermalStatus: String = "unknown",
    val healthLevel: String = "unknown",
    val healthSummary: String = "",
    val riskFactors: List<String> = emptyList(),
    val updatedAt: Long = 0L
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ramTotalMb", ramTotalMb)
        put("ramAvailableMb", ramAvailableMb)
        put("ramUsedMb", ramUsedMb)
        put("ramUsedPercent", ramUsedPercent)
        put("swapTotalMb", swapTotalMb)
        put("swapUsedMb", swapUsedMb)
        put("lowMemory", lowMemory)
        put("memoryPressure", memoryPressure)
        put("cpuCores", cpuCores)
        put("cpuUsagePercent", cpuUsagePercent)
        put("cpuLoad1m", if (cpuLoad1m.isFinite()) (cpuLoad1m * 100.0).roundToInt() / 100.0 else JSONObject.NULL)
        put("cpuPressure", cpuPressure)
        put("batteryTemperatureC", if (batteryTemperatureC.isFinite()) batteryTemperatureC else JSONObject.NULL)
        put("thermalStatus", thermalStatus)
        put("healthLevel", healthLevel)
        put("healthSummary", healthSummary)
        put("riskFactors", JSONArray(riskFactors))
        put("updatedAt", updatedAt)
    }
}

/**
 * 手机系统体征与自我养护管理器：
 * - 实时采集 RAM / Swap / CPU（基于 /proc/stat jiffy 差值而非易为 0 的 GKI loadavg）/ 温控；
 * - 映射为 AI 可感知的健康状态（healthy / strained / danger / critical），在过载时注入护体警报；
 * - 提供安全进程查看、后台内存清理与受保护进程白名单校验（严禁误杀自身、Termux/NapCat、输入法及前台应用）。
 */
object SystemHealthManager {
    private val cpuLock = Any()
    private val PKG_REGEX = Regex("^[a-zA-Z0-9._]+$")

    private val CORE_PROTECTED_EXACT = setOf(
        "com.jarvis.app",
        "com.termux",
        "com.android.systemui",
        "android",
        "system",
        "system_server",
        "surfaceflinger",
        "zygote",
        "zygote64",
        "webview_zygote",
        "com.miui.home",
        "com.miui.securitycenter",
        "com.xiaomi.xmsf",
        "com.xiaomi.type",
        "com.google.android.webview",
        "com.android.webview",
        "com.tencent.mobileqq",
        "com.tencent.mm",
        "init",
        "netd",
        "uperf",
        "linker64",
        "exe",
        "qq",
        "node"
    )

    private val PRIVILEGED_USERS = setOf(
        "root", "system", "radio", "wifi", "media", "audio", "cameraserver",
        "bluetooth", "gps", "logd", "shell", "graphics", "drm",
        "mediacodec", "mediaextractor", "vendor_qti_diag"
    )

    @Volatile private var lastCpuSample: Pair<Long, Long>? = null
    @Volatile private var lastCpuSampleMs: Long = 0L
    @Volatile private var lastCpuPercent: Int = -1

    internal fun resetCpuCacheForTest() = synchronized(cpuLock) {
        lastCpuSample = null
        lastCpuSampleMs = 0L
        lastCpuPercent = -1
    }

    internal fun parseProcMemInfo(raw: String): MemInfoSnapshot? {
        val valuesKb = HashMap<String, Long>()
        for (line in raw.lineSequence()) {
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val key = line.substring(0, colon).trim()
            val num = line.substring(colon + 1).trim().split(Regex("\\s+")).firstOrNull()?.toLongOrNull() ?: continue
            valuesKb[key] = num
        }
        val totalKb = valuesKb["MemTotal"]?.takeIf { it > 0L } ?: return null
        val availKb = (valuesKb["MemAvailable"] ?: (
            (valuesKb["MemFree"] ?: 0L) +
                (valuesKb["Buffers"] ?: 0L) +
                (valuesKb["Cached"] ?: 0L)
            )).coerceIn(0L, totalKb)
        val totalMb = totalKb / 1024L
        val availMb = availKb / 1024L
        val usedMb = (totalMb - availMb).coerceAtLeast(0L)
        val usedPct = (((totalKb - availKb).toDouble() / totalKb.toDouble()) * 100.0).roundToInt().coerceIn(0, 100)
        val swapTotalKb = (valuesKb["SwapTotal"] ?: 0L).coerceAtLeast(0L)
        val swapFreeKb = (valuesKb["SwapFree"] ?: 0L).coerceIn(0L, swapTotalKb)
        return MemInfoSnapshot(
            totalMb = totalMb,
            availableMb = availMb,
            usedMb = usedMb,
            usedPercent = usedPct,
            swapTotalMb = swapTotalKb / 1024L,
            swapUsedMb = (swapTotalKb - swapFreeKb) / 1024L
        )
    }

    internal fun parseProcStatCpu(raw: String): Pair<Long, Long>? {
        val firstLine = raw.lineSequence().firstOrNull { it.trimStart().startsWith("cpu ") } ?: return null
        val tokens = firstLine.trim().split(Regex("\\s+")).drop(1)
        if (tokens.size < 4) return null
        val nums = tokens.mapNotNull { it.toLongOrNull() }
        if (nums.size < 4) return null
        val total = nums.sum()
        if (total <= 0L) return null
        val idle = nums[3] + (nums.getOrNull(4) ?: 0L)
        return total to idle
    }

    internal fun computeCpuPercentFromDelta(prev: Pair<Long, Long>, curr: Pair<Long, Long>): Int {
        val deltaTotal = curr.first - prev.first
        if (deltaTotal <= 0L) return -1
        val deltaIdle = (curr.second - prev.second).coerceIn(0L, deltaTotal)
        val busyPct = (((deltaTotal - deltaIdle).toDouble() / deltaTotal.toDouble()) * 100.0).roundToInt()
        return busyPct.coerceIn(0, 100)
    }

    internal fun parseDumpsysCpuInfoTotal(raw: String): Int {
        val m = Regex("(\\d+(?:\\.\\d+)?)%\\s+TOTAL", RegexOption.IGNORE_CASE).find(raw) ?: return -1
        val pct = m.groupValues[1].toDoubleOrNull()?.roundToInt() ?: return -1
        return pct.coerceIn(0, 100)
    }

    internal fun parseProcLoadAvg(raw: String): Double {
        val v = raw.trim().split(Regex("\\s+")).firstOrNull()?.toDoubleOrNull() ?: return Double.NaN
        return if (v.isFinite() && v > 0.0) v else Double.NaN
    }

    internal fun classifyMemoryPressure(usedPercent: Int, lowMemory: Boolean): String = when {
        lowMemory || usedPercent >= 92 -> "critical"
        usedPercent >= 86 -> "high"
        usedPercent >= 78 -> "elevated"
        usedPercent >= 0 -> "normal"
        else -> "unknown"
    }

    internal fun classifyCpuPressure(usagePercent: Int): String = when {
        usagePercent >= 90 -> "critical"
        usagePercent >= 78 -> "high"
        usagePercent >= 62 -> "elevated"
        usagePercent >= 0 -> "normal"
        else -> "unknown"
    }

    internal fun computeHealthLevel(memoryPressure: String, cpuPressure: String, thermalStatus: String): String {
        val critical = memoryPressure == "critical" ||
            cpuPressure == "critical" ||
            (memoryPressure == "high" && (cpuPressure == "high" || thermalStatus == "hot"))
        if (critical) return "critical"
        if (memoryPressure == "high" || cpuPressure == "high" || thermalStatus == "hot") return "danger"
        if (memoryPressure == "elevated" || cpuPressure == "elevated" || thermalStatus == "warm") return "strained"
        if (memoryPressure == "normal" || cpuPressure == "normal" || thermalStatus == "normal") return "healthy"
        return "unknown"
    }

    internal fun ownUidUserName(uid: Int = android.os.Process.myUid()): String {
        if (uid < 10_000) return ""
        val userId = uid / 100_000
        val appId = uid % 100_000
        return if (appId >= 10_000) "u${userId}_a${appId - 10_000}" else ""
    }

    internal fun isProtectedPackage(pkg: String, foregroundPackage: String = ""): Boolean {
        val clean = pkg.trim().lowercase(Locale.ROOT)
        if (clean.isEmpty()) return true
        val fg = foregroundPackage.trim().lowercase(Locale.ROOT)
        if (fg.isNotEmpty() && (clean == fg || clean.startsWith("$fg:"))) return true
        if (clean in CORE_PROTECTED_EXACT) return true
        if (CORE_PROTECTED_EXACT.any { core -> core.contains('.') && clean.startsWith("$core:") }) return true
        if (clean.contains("inputmethod") || clean.endsWith(".ime") || clean.contains("keyboard")) return true
        if (clean.contains("proot") || clean.contains("napcat") || clean.contains("pulse-guard") ||
            clean.contains("openclaw") || clean.contains("libnode") || clean.endsWith("/qq")
        ) return true
        return false
    }

    internal fun classifyProcess(
        name: String,
        user: String = "",
        foregroundPackage: String = "",
        ownUidUser: String = ""
    ): Pair<String, Boolean> {
        val clean = name.trim().lowercase(Locale.ROOT)
        val u = user.trim().lowercase(Locale.ROOT)
        val fg = foregroundPackage.trim().lowercase(Locale.ROOT)
        val own = ownUidUser.trim().lowercase(Locale.ROOT)

        if (clean == "com.jarvis.app" || clean.startsWith("com.jarvis.app:") || (own.isNotEmpty() && u == own)) {
            return "self" to true
        }
        if (clean == "com.termux" || clean.startsWith("com.termux:") ||
            clean.contains("proot") || clean.contains("napcat") || clean.contains("pulse-guard") ||
            clean == "com.tencent.mobileqq" || clean.startsWith("com.tencent.mobileqq:") ||
            clean == "com.tencent.mm" || clean.startsWith("com.tencent.mm:") ||
            (u == "root" && clean == "exe")
        ) {
            return "napcat_qq" to true
        }
        if (fg.isNotEmpty() && (clean == fg || clean.startsWith("$fg:"))) {
            return "foreground" to true
        }
        if (u in PRIVILEGED_USERS || isProtectedPackage(clean, fg)) {
            return "system" to true
        }
        if ((u.isEmpty() || u.startsWith("u")) && clean.contains('.')) {
            return "third_party_app" to false
        }
        return "other" to true
    }

    internal fun parseHumanSizeMb(token: String): Long {
        val clean = token.trim().uppercase(Locale.ROOT)
        if (clean.isEmpty()) return 0L
        return when {
            clean.endsWith("G") -> ((clean.dropLast(1).toDoubleOrNull() ?: 0.0) * 1024.0).roundToInt().toLong().coerceAtLeast(0L)
            clean.endsWith("M") -> (clean.dropLast(1).toDoubleOrNull() ?: 0.0).roundToInt().toLong().coerceAtLeast(0L)
            clean.endsWith("K") -> ((clean.dropLast(1).toDoubleOrNull() ?: 0.0) / 1024.0).roundToInt().toLong().coerceAtLeast(0L)
            else -> ((clean.toLongOrNull() ?: 0L) / 1024L).coerceAtLeast(0L)
        }
    }

    internal fun parsePsTopProcesses(raw: String, foregroundPackage: String = ""): List<ProcessUsage> {
        val list = ArrayList<ProcessUsage>()
        for (rawLine in raw.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("PID")) continue
            val parts = line.split(Regex("\\s+"), limit = 4)
            if (parts.size < 4) continue
            val pid = parts[0].toIntOrNull() ?: continue
            val cpu = parts[1].toDoubleOrNull() ?: 0.0
            val rssKb = parts[2].toLongOrNull() ?: 0L
            val name = parts[3].trim()
            if (name.startsWith("[") && name.endsWith("]")) continue
            if (name == "ps" || name.endsWith("/ps")) continue
            val (category, isProt) = classifyProcess(name, "", foregroundPackage, "")
            list.add(
                ProcessUsage(
                    pid = pid,
                    name = name,
                    cpuPercent = cpu.coerceAtLeast(0.0),
                    rssMb = (rssKb / 1024L).coerceAtLeast(0L),
                    protected = isProt,
                    user = "",
                    packageName = name.substringBefore(':'),
                    category = category
                )
            )
        }
        return list
    }

    internal fun parsePsAndTopProcesses(
        psRaw: String,
        topRaw: String,
        foregroundPackage: String = "",
        ownUidUser: String = ""
    ): List<ProcessUsage> {
        val byPid = LinkedHashMap<Int, ProcessUsage>()

        for (rawLine in psRaw.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("PID")) continue
            val parts = line.split(Regex("\\s+"), limit = 5)
            if (parts.size < 5) continue
            val pid = parts[0].toIntOrNull() ?: continue
            val cpu = parts[1].toDoubleOrNull() ?: 0.0
            val rssKb = parts[2].toLongOrNull() ?: 0L
            val user = parts[3].trim()
            val name = parts[4].trim()
            if (name.startsWith("[") && name.endsWith("]")) continue
            if (name == "ps" || name.endsWith("/ps") || name == "top" || name == "grep" || name == "sort") continue
            val (category, isProt) = classifyProcess(name, user, foregroundPackage, ownUidUser)
            byPid[pid] = ProcessUsage(
                pid = pid,
                name = name,
                cpuPercent = cpu.coerceAtLeast(0.0),
                rssMb = (rssKb / 1024L).coerceAtLeast(0L),
                protected = isProt,
                user = user,
                packageName = name.substringBefore(':'),
                category = category
            )
        }

        for (rawLine in topRaw.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("PID")) continue
            val parts = line.split(Regex("\\s+"), limit = 5)
            if (parts.size < 5) continue
            val pid = parts[0].toIntOrNull() ?: continue
            val cpu = parts[1].toDoubleOrNull() ?: continue
            val resMb = parseHumanSizeMb(parts[2])
            val user = parts[3].trim()
            val name = parts[4].trim()
            if (name.startsWith("[") && name.endsWith("]")) continue
            if (name == "top" || name == "ps" || name == "grep" || name == "sort") continue
            val existing = byPid[pid]
            if (existing != null) {
                byPid[pid] = existing.copy(
                    cpuPercent = cpu.coerceAtLeast(0.0),
                    rssMb = if (existing.rssMb > 0L) existing.rssMb else resMb
                )
            } else {
                val (category, isProt) = classifyProcess(name, user, foregroundPackage, ownUidUser)
                byPid[pid] = ProcessUsage(
                    pid = pid,
                    name = name,
                    cpuPercent = cpu.coerceAtLeast(0.0),
                    rssMb = resMb,
                    protected = isProt,
                    user = user,
                    packageName = name.substringBefore(':'),
                    category = category
                )
            }
        }
        return byPid.values.toList()
    }

    internal fun selectKillableCandidates(processes: List<ProcessUsage>, limit: Int = 10): List<ProcessUsage> =
        processes
            .filter { !it.protected }
            .sortedByDescending { it.cpuPercent * 3.0 + it.rssMb / 25.0 }
            .take(limit)

    internal fun buildDecisionHint(
        vitals: SystemVitals,
        selfRssMb: Long,
        selfCpuPct: Double,
        virtualDisplayActive: Boolean,
        killable: List<ProcessUsage>
    ): String {
        val topCulprit = killable.firstOrNull()
        val heavyCulprit = topCulprit != null && (topCulprit.rssMb >= 100L || topCulprit.cpuPercent >= 15.0)
        return when {
            vitals.healthLevel == "healthy" && !heavyCulprit ->
                "当前状态健康（内存 ${vitals.ramUsedPercent}%，CPU ${vitals.cpuUsagePercent}%），无需查杀进程，按兵不动即可。"
            vitals.healthLevel in setOf("danger", "critical") && heavyCulprit ->
                "发现可安全清理的高占用源头：${topCulprit!!.name}（pid=${topCulprit.pid}, RAM=${topCulprit.rssMb}MB, CPU=${topCulprit.cpuPercent}%）；" +
                    "建议优先用 force_stop_app(package=\"${topCulprit.packageName}\") 或 kill_pid(pid=${topCulprit.pid}) 停掉该耗源并配合 trim_memory。"
            vitals.healthLevel in setOf("danger", "critical") && (selfCpuPct >= 60.0 || selfRssMb >= 400L) ->
                "高负载主要由受保护的自身思考/运行时进程（自占 RSS=${selfRssMb}MB, CPU=${selfCpuPct.roundToInt()}%）或系统/QQ托管产生；" +
                    "严禁强杀受保护进程，建议调用 trim_memory 释放缓存${if (virtualDisplayActive) "并评估关闭虚拟副屏" else ""}，并减缓重负荷任务。"
            else ->
                "存在轻中度负荷或后台零散占用，建议先调用 trim_memory 安全清理缓存，暂不强杀非异常应用。"
        }
    }

    private fun hasPrivileged(context: Context): Boolean =
        RootSystemController.hasPrivilegedShell(context)

    private fun readDirectOrRoot(context: Context, path: String, rootCmd: String, allowRoot: Boolean): String? {
        runCatching {
            val f = File(path)
            if (f.isFile && f.canRead()) {
                val txt = f.readText()
                if (txt.isNotBlank()) return txt
            }
        }
        if (!allowRoot || !hasPrivileged(context)) return null
        val (ok, out) = RootSystemController.execFast(rootCmd, 1500L)
        return if (ok && out.isNotBlank()) out else null
    }

    private fun sampleCpuUsagePercent(context: Context, allowQuickCpuWindow: Boolean, nowMs: Long): Int = synchronized(cpuLock) {
        val privileged = hasPrivileged(context)
        if (!allowQuickCpuWindow && lastCpuPercent >= 0 && (nowMs - lastCpuSampleMs) < 10_000L) {
            return lastCpuPercent
        }
        if (allowQuickCpuWindow && lastCpuPercent >= 0 && (nowMs - lastCpuSampleMs) < 2_000L) {
            return lastCpuPercent
        }

        val prev = lastCpuSample
        val firstRaw = readDirectOrRoot(context, "/proc/stat", "head -n 1 /proc/stat", allowRoot = true)
        val firstSample = firstRaw?.let(::parseProcStatCpu)

        if (firstSample != null && prev != null && (nowMs - lastCpuSampleMs) >= 800L) {
            val pct = computeCpuPercentFromDelta(prev, firstSample)
            if (pct >= 0) {
                lastCpuSample = firstSample
                lastCpuSampleMs = nowMs
                lastCpuPercent = pct
                return pct
            }
        }

        if (allowQuickCpuWindow) {
            if (File("/proc/stat").canRead() && firstSample != null) {
                SystemClock.sleep(150L)
                val secondSample = readDirectOrRoot(context, "/proc/stat", "head -n 1 /proc/stat", allowRoot = false)?.let(::parseProcStatCpu)
                if (secondSample != null) {
                    val pct = computeCpuPercentFromDelta(firstSample, secondSample)
                    if (pct >= 0) {
                        lastCpuSample = secondSample
                        lastCpuSampleMs = System.currentTimeMillis()
                        lastCpuPercent = pct
                        return pct
                    }
                }
            } else if (privileged) {
                val (ok, out) = RootSystemController.execFast("head -n 1 /proc/stat; sleep 0.15; head -n 1 /proc/stat", 2000L)
                if (ok && out.isNotBlank()) {
                    val lines = out.lineSequence().filter { it.trimStart().startsWith("cpu ") }.toList()
                    if (lines.size >= 2) {
                        val s1 = parseProcStatCpu(lines[0])
                        val s2 = parseProcStatCpu(lines[1])
                        if (s1 != null && s2 != null) {
                            val pct = computeCpuPercentFromDelta(s1, s2)
                            if (pct >= 0) {
                                lastCpuSample = s2
                                lastCpuSampleMs = System.currentTimeMillis()
                                lastCpuPercent = pct
                                return pct
                            }
                        }
                    }
                }
            }
        }

        if (firstSample != null) {
            lastCpuSample = firstSample
            lastCpuSampleMs = nowMs
        }
        if (lastCpuPercent < 0 && privileged) {
            val (okCpuInfo, rawCpuInfo) = RootSystemController.execFast("dumpsys cpuinfo | tail -n 8", 2500L)
            if (okCpuInfo && rawCpuInfo.isNotBlank()) {
                val fallbackPct = parseDumpsysCpuInfoTotal(rawCpuInfo)
                if (fallbackPct >= 0) {
                    lastCpuPercent = fallbackPct
                    lastCpuSampleMs = System.currentTimeMillis()
                    return fallbackPct
                }
            }
        }
        return lastCpuPercent
    }

    fun sampleVitals(
        context: Context,
        batteryTempC: Double = Double.NaN,
        thermalStatus: String = "unknown",
        allowQuickCpuWindow: Boolean = false
    ): SystemVitals {
        val nowMs = System.currentTimeMillis()
        val appCtx = context.applicationContext
        val am = runCatching { appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager }.getOrNull()
        val memInfo = ActivityManager.MemoryInfo()
        val hasAmMem = runCatching { am?.getMemoryInfo(memInfo); memInfo.totalMem > 0L }.getOrDefault(false)
        val lowMemory = if (hasAmMem) memInfo.lowMemory else false

        val procMem = readDirectOrRoot(appCtx, "/proc/meminfo", "head -n 20 /proc/meminfo", allowRoot = false)?.let(::parseProcMemInfo)
        val ramTotalMb = procMem?.totalMb ?: if (hasAmMem) memInfo.totalMem / (1024L * 1024L) else -1L
        val ramAvailMb = procMem?.availableMb ?: if (hasAmMem) memInfo.availMem / (1024L * 1024L) else -1L
        val ramUsedMb = if (ramTotalMb >= 0L && ramAvailMb >= 0L) (ramTotalMb - ramAvailMb).coerceAtLeast(0L) else -1L
        val ramUsedPct = procMem?.usedPercent ?: if (ramTotalMb > 0L && ramAvailMb >= 0L) {
            (((ramTotalMb - ramAvailMb).toDouble() / ramTotalMb.toDouble()) * 100.0).roundToInt().coerceIn(0, 100)
        } else -1

        val cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val cpuPct = sampleCpuUsagePercent(appCtx, allowQuickCpuWindow, nowMs)
        val load1m = readDirectOrRoot(appCtx, "/proc/loadavg", "cat /proc/loadavg", allowRoot = false)?.let(::parseProcLoadAvg) ?: Double.NaN

        val memPressure = classifyMemoryPressure(ramUsedPct, lowMemory)
        val cpuPressure = classifyCpuPressure(cpuPct)
        val healthLevel = computeHealthLevel(memPressure, cpuPressure, thermalStatus)

        val risks = ArrayList<String>()
        if (memPressure == "critical" || memPressure == "high") {
            risks.add("内存占用过高（${ramUsedPct}%，可用 ${ramAvailMb}MB），继续堆积会触发系统查杀后台导致失忆或断联")
        } else if (memPressure == "elevated") {
            risks.add("内存偏紧（${ramUsedPct}%，可用 ${ramAvailMb}MB）")
        }
        if (cpuPressure == "critical" || cpuPressure == "high") {
            risks.add("CPU 负载过高（${cpuPct}%），持续高占用会引发卡顿、发热与响应掉帧")
        } else if (cpuPressure == "elevated") {
            risks.add("CPU 负载偏高（${cpuPct}%）")
        }
        if (thermalStatus == "hot" && batteryTempC.isFinite()) {
            risks.add("机身发烫（${batteryTempC}°C），过热降频会直接损伤运行稳定性")
        }

        val summary = buildString {
            append("健康等级=").append(healthLevel)
            if (ramUsedPct >= 0) append(" | 内存 ").append(ramUsedPct).append("% (可用 ").append(ramAvailMb).append("/").append(ramTotalMb).append("MB)")
            if (cpuPct >= 0) append(" | CPU ").append(cpuPct).append("% (").append(cpuCores).append("核)")
            if (batteryTempC.isFinite()) append(" | 温度 ").append(batteryTempC).append("°C")
        }

        return SystemVitals(
            ramTotalMb = ramTotalMb,
            ramAvailableMb = ramAvailMb,
            ramUsedMb = ramUsedMb,
            ramUsedPercent = ramUsedPct,
            swapTotalMb = procMem?.swapTotalMb ?: 0L,
            swapUsedMb = procMem?.swapUsedMb ?: 0L,
            lowMemory = lowMemory,
            memoryPressure = memPressure,
            cpuCores = cpuCores,
            cpuUsagePercent = cpuPct,
            cpuLoad1m = load1m,
            cpuPressure = cpuPressure,
            batteryTemperatureC = batteryTempC,
            thermalStatus = thermalStatus,
            healthLevel = healthLevel,
            healthSummary = summary,
            riskFactors = risks,
            updatedAt = nowMs
        )
    }

    fun executeCapability(context: Context, arguments: JSONObject): CapabilityResult {
        val appCtx = context.applicationContext
        val action = arguments.optString("action", "status").trim().lowercase(Locale.ROOT)
        val dev = CognitiveWorldModel.refreshDeviceFacts(appCtx)
        val fg = ForegroundAppTracker.currentPackage().orEmpty()

        return when (action) {
            "status" -> {
                val vitals = sampleVitals(appCtx, dev.batteryTemperatureC, dev.thermalStatus, allowQuickCpuWindow = true)
                val rt = Runtime.getRuntime()
                val jvmUsedMb = ((rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)).coerceAtLeast(0L)
                val pssMb = (Debug.getPss() / 1024L).coerceAtLeast(0L)
                val recs = ArrayList<String>()
                if (vitals.memoryPressure in setOf("elevated", "high", "critical")) {
                    recs.add("调用 trim_memory 释放缓存与后台冗余应用")
                }
                if (vitals.cpuPressure in setOf("elevated", "high", "critical") || vitals.memoryPressure in setOf("high", "critical")) {
                    recs.add("调用 top_processes 排查高占用非必要进程")
                }
                if (VirtualDisplayController.isAnyTakeoverActive()) {
                    recs.add("检查虚拟副屏是否可适时释放以减轻渲染负荷")
                }
                val data = vitals.toJson()
                    .put("jarvisJvmHeapMb", jvmUsedMb)
                    .put("jarvisPssMb", pssMb)
                    .put("foregroundPackage", fg)
                    .put("virtualDisplayActive", VirtualDisplayController.isAnyTakeoverActive())
                    .put("recommendedActions", JSONArray(recs))
                CapabilityResult(true, vitals.healthSummary, data)
            }

            "diagnose" -> {
                val payload = buildDiagnosisPayload(appCtx, dev.batteryTemperatureC, dev.thermalStatus, fg)
                CapabilityResult(true, payload.optString("healthSummary"), payload)
            }

            "top_processes" -> {
                val processes = collectProcesses(appCtx, fg)
                val byMem = processes.sortedByDescending { it.rssMb }.take(10)
                val byCpu = processes.sortedByDescending { it.cpuPercent }.take(10)
                val killable = selectKillableCandidates(processes, 10)
                val selfProcs = processes.filter { it.category == "self" }
                val selfRss = selfProcs.sumOf { it.rssMb }
                val selfCpu = selfProcs.sumOf { it.cpuPercent }
                val vitals = sampleVitals(appCtx, dev.batteryTemperatureC, dev.thermalStatus, allowQuickCpuWindow = false)
                val vdActive = VirtualDisplayController.isAnyTakeoverActive()
                val hint = buildDecisionHint(vitals, selfRss, selfCpu, vdActive, killable)
                val data = JSONObject()
                    .put("foregroundPackage", fg)
                    .put("totalSampled", processes.size)
                    .put("selfUsage", JSONObject().put("rssMb", selfRss).put("cpuPercent", (selfCpu * 10.0).roundToInt() / 10.0).put("processCount", selfProcs.size))
                    .put("topByMemory", JSONArray(byMem.map { it.toJson() }))
                    .put("topByCpu", JSONArray(byCpu.map { it.toJson() }))
                    .put("killableCandidates", JSONArray(killable.map { it.toJson() }))
                    .put("decisionHint", hint)
                CapabilityResult(true, "已采样 ${processes.size} 个用户态进程，其中可安全停掉的第三方候选 ${killable.size} 个", data)
            }

            "trim_memory", "clean_background", "cool_down", "self_care" -> {
                val before = sampleVitals(appCtx, dev.batteryTemperatureC, dev.thermalStatus, allowQuickCpuWindow = true)
                val am = runCatching { appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager }.getOrNull()
                val cleanedPackages = ArrayList<String>()
                runCatching {
                    am?.runningAppProcesses.orEmpty().forEach { proc ->
                        val pkg = proc.pkgList?.firstOrNull()?.takeIf { it.isNotBlank() } ?: proc.processName.substringBefore(':')
                        if (PKG_REGEX.matches(pkg) && !isProtectedPackage(pkg, fg) &&
                            proc.importance > ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
                        ) {
                            am?.killBackgroundProcesses(pkg)
                            if (pkg !in cleanedPackages) cleanedPackages.add(pkg)
                        }
                    }
                }
                var rootCleaned = false
                if (hasPrivileged(appCtx)) {
                    val (ok, _) = RootSystemController.execFast(
                        "am kill-all; pm trim-caches 128M >/dev/null 2>&1 || true; sync; echo 3 > /proc/sys/vm/drop_caches 2>/dev/null || true",
                        6000L
                    )
                    rootCleaned = ok
                }
                runCatching { System.gc() }
                val after = sampleVitals(appCtx, dev.batteryTemperatureC, dev.thermalStatus, allowQuickCpuWindow = true)
                val freedMb = (after.ramAvailableMb - before.ramAvailableMb)
                val msg = buildString {
                    append("已执行系统减负与内存清理")
                    if (before.ramUsedPercent >= 0 && after.ramUsedPercent >= 0) {
                        append("：内存 ${before.ramUsedPercent}% -> ${after.ramUsedPercent}%（可用 ${before.ramAvailableMb}MB -> ${after.ramAvailableMb}MB")
                        if (freedMb >= 0) append("，净释放 ${freedMb}MB")
                        append("）")
                    }
                }
                val data = JSONObject()
                    .put("freedMb", freedMb)
                    .put("rootCleaned", rootCleaned)
                    .put("cleanedPackagesCount", cleanedPackages.size)
                    .put("cleanedPackages", JSONArray(cleanedPackages.take(20)))
                    .put("virtualDisplayActive", VirtualDisplayController.isAnyTakeoverActive())
                    .put("before", before.toJson())
                    .put("after", after.toJson())
                CapabilityResult(true, msg, data)
            }

            "force_stop_app" -> {
                val target = arguments.optString("package").ifBlank { arguments.optString("pkg") }.ifBlank { arguments.optString("target") }.trim()
                if (target.isBlank() || !PKG_REGEX.matches(target)) {
                    return CapabilityResult(false, "force_stop_app 需要提供合法的应用包名（如 com.example.app）")
                }
                if (isProtectedPackage(target, fg)) {
                    return CapabilityResult(
                        false,
                        "拒绝停止受保护核心进程/前台应用：$target（停止它会直接损伤 Jarvis 自身记忆、QQ 托管或用户当前操作）"
                    )
                }
                val before = sampleVitals(appCtx, dev.batteryTemperatureC, dev.thermalStatus, allowQuickCpuWindow = true)
                val stopped = if (hasPrivileged(appCtx)) {
                    RootSystemController.execFast("am force-stop $target", 4000L).first
                } else {
                    val am = runCatching { appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager }.getOrNull()
                    am?.killBackgroundProcesses(target)
                    true
                }
                val after = sampleVitals(appCtx, dev.batteryTemperatureC, dev.thermalStatus, allowQuickCpuWindow = true)
                CapabilityResult(
                    stopped,
                    if (stopped) "已安全停止高负载应用 $target（可用内存 ${before.ramAvailableMb}MB -> ${after.ramAvailableMb}MB）" else "停止 $target 失败",
                    JSONObject().put("package", target).put("before", before.toJson()).put("after", after.toJson())
                )
            }

            "kill_pid" -> {
                val pid = arguments.optInt("pid", -1)
                if (pid <= 100 || pid == android.os.Process.myPid()) {
                    return CapabilityResult(false, "拒绝终止无效或受保护的系统/自身进程 PID=$pid")
                }
                if (!hasPrivileged(appCtx)) {
                    return CapabilityResult(false, "kill_pid 需要 Shizuku 授权或 Root 完全模式；请改用 trim_memory")
                }
                val (okPs, rawPs) = RootSystemController.execFast("ps -p $pid -o PID,PCPU,RSS,USER,NAME", 2000L)
                val ownUser = ownUidUserName()
                val match = if (okPs && rawPs.isNotBlank()) parsePsAndTopProcesses(rawPs, "", fg, ownUser).firstOrNull { it.pid == pid } else null
                if (match == null) {
                    return CapabilityResult(false, "未找到 PID=$pid 对应的活动用户态进程（或为不可杀内核线程）")
                }
                if (match.protected) {
                    return CapabilityResult(
                        false,
                        "拒绝终止受保护核心进程 PID=${match.pid} (${match.name}, category=${match.category}, user=${match.user})"
                    )
                }
                val before = sampleVitals(appCtx, dev.batteryTemperatureC, dev.thermalStatus, allowQuickCpuWindow = true)
                val killed = if (match.category == "third_party_app" && PKG_REGEX.matches(match.packageName)) {
                    RootSystemController.execFast("am force-stop ${match.packageName}", 4000L).first
                } else {
                    RootSystemController.execFast("kill -15 $pid; sleep 0.3; kill -0 $pid 2>/dev/null && kill -9 $pid || true", 3000L).first
                }
                val after = sampleVitals(appCtx, dev.batteryTemperatureC, dev.thermalStatus, allowQuickCpuWindow = true)
                val freedMb = (after.ramAvailableMb - before.ramAvailableMb)
                CapabilityResult(
                    killed,
                    if (killed) "已精准查杀耗源进程 ${match.name}(pid=$pid)：可用内存 ${before.ramAvailableMb}MB -> ${after.ramAvailableMb}MB（净释放 ${freedMb}MB）"
                    else "终止 PID=$pid (${match.name}) 失败",
                    JSONObject()
                        .put("killed", match.toJson())
                        .put("freedMb", freedMb)
                        .put("before", before.toJson())
                        .put("after", after.toJson())
                )
            }

            "optimize_auto" -> {
                val allowForceStop = arguments.optBoolean("allowForceStop", false)
                val maxKills = arguments.optInt("maxKills", 1).coerceIn(0, 2)
                val diag = buildDiagnosisPayload(appCtx, dev.batteryTemperatureC, dev.thermalStatus, fg)
                val initialLevel = diag.optString("healthLevel", "unknown")
                if (initialLevel == "healthy") {
                    return CapabilityResult(true, "当前体征健康，无需主动清理或停用任何后台应用", JSONObject().put("actions", JSONArray()).put("diagnosis", diag))
                }
                val trimRes = executeCapability(appCtx, JSONObject().put("action", "trim_memory"))
                val actionsTaken = ArrayList<String>().apply { add(trimRes.message) }
                val afterTrim = trimRes.data.optJSONObject("after")
                val midLevel = afterTrim?.optString("healthLevel", initialLevel) ?: initialLevel
                val stoppedList = JSONArray()
                if (allowForceStop && midLevel in setOf("danger", "critical") && maxKills > 0) {
                    val processes = collectProcesses(appCtx, fg)
                    val targets = selectKillableCandidates(processes, 5)
                        .filter { it.category == "third_party_app" && PKG_REGEX.matches(it.packageName) && (it.rssMb >= 150L || it.cpuPercent >= 20.0) }
                        .take(maxKills)
                    for (cand in targets) {
                        val stopRes = executeCapability(appCtx, JSONObject().put("action", "force_stop_app").put("package", cand.packageName))
                        if (stopRes.ok) {
                            actionsTaken.add(stopRes.message)
                            stoppedList.put(cand.toJson())
                        }
                    }
                }
                val finalVitals = sampleVitals(appCtx, dev.batteryTemperatureC, dev.thermalStatus, allowQuickCpuWindow = true)
                CapabilityResult(
                    true,
                    "智能自愈完成：${actionsTaken.joinToString("；")}",
                    JSONObject()
                        .put("actions", JSONArray(actionsTaken))
                        .put("stoppedProcesses", stoppedList)
                        .put("before", JSONObject().put("healthLevel", initialLevel).put("ramUsedPercent", diag.optInt("ramUsedPercent")).put("cpuUsagePercent", diag.optInt("cpuUsagePercent")))
                        .put("after", finalVitals.toJson())
                )
            }

            else -> CapabilityResult(false, "未知的 system.health action：$action")
        }
    }

    private fun buildDiagnosisPayload(
        context: Context,
        batteryTempC: Double,
        thermalStatus: String,
        fg: String
    ): JSONObject {
        val vitals = sampleVitals(context, batteryTempC, thermalStatus, allowQuickCpuWindow = true)
        val processes = collectProcesses(context, fg)
        val byMem = processes.sortedByDescending { it.rssMb }.take(8)
        val byCpu = processes.sortedByDescending { it.cpuPercent }.take(8)
        val killable = selectKillableCandidates(processes, 8)
        val selfProcs = processes.filter { it.category == "self" }
        val selfRss = selfProcs.sumOf { it.rssMb }
        val selfCpu = selfProcs.sumOf { it.cpuPercent }
        val vdActive = VirtualDisplayController.isAnyTakeoverActive()
        val hint = buildDecisionHint(vitals, selfRss, selfCpu, vdActive, killable)
        return vitals.toJson()
            .put("foregroundPackage", fg)
            .put("totalSampled", processes.size)
            .put("virtualDisplayActive", vdActive)
            .put("selfUsage", JSONObject().put("rssMb", selfRss).put("cpuPercent", (selfCpu * 10.0).roundToInt() / 10.0).put("processCount", selfProcs.size))
            .put("topByMemory", JSONArray(byMem.map { it.toJson() }))
            .put("topByCpu", JSONArray(byCpu.map { it.toJson() }))
            .put("killableCandidates", JSONArray(killable.map { it.toJson() }))
            .put("decisionHint", hint)
    }

    private fun collectProcesses(context: Context, fg: String): List<ProcessUsage> {
        val ownUser = ownUidUserName()
        if (hasPrivileged(context)) {
            val cmd = "echo '===PS==='; ps -A -o PID,PCPU,RSS,USER,NAME | grep -v '\\[' | sort -k3 -nr | head -n 35; " +
                "echo '===TOP==='; top -b -n 1 -m 20 -q -o PID,%CPU,RES,USER,NAME -s 2 2>/dev/null | grep -v '\\[' | head -n 22"
            val (ok, out) = RootSystemController.execFast(cmd, 5000L)
            if (ok && out.isNotBlank()) {
                val idx = out.indexOf("===TOP===")
                val psPart = (if (idx >= 0) out.substring(0, idx) else out).replace("===PS===", "")
                val topPart = if (idx >= 0) out.substring(idx + "===TOP===".length) else ""
                val parsed = parsePsAndTopProcesses(psPart, topPart, fg, ownUser)
                if (parsed.isNotEmpty()) return parsed
            }
        }
        val am = runCatching { context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager }.getOrNull()
        val running = am?.runningAppProcesses.orEmpty()
        if (running.isEmpty()) return emptyList()
        val pids = running.map { it.pid }.toIntArray()
        val memInfos = runCatching { am?.getProcessMemoryInfo(pids) }.getOrNull()
        return running.mapIndexed { idx, proc ->
            val pssKb = memInfos?.getOrNull(idx)?.totalPss?.toLong() ?: 0L
            val name = proc.processName.ifBlank { proc.pkgList?.firstOrNull().orEmpty() }
            val (category, isProt) = classifyProcess(name, ownUser, fg, ownUser)
            ProcessUsage(
                pid = proc.pid,
                name = name,
                cpuPercent = 0.0,
                rssMb = (pssKb / 1024L).coerceAtLeast(0L),
                protected = isProt,
                user = "",
                packageName = name.substringBefore(':'),
                category = category
            )
        }
    }
}
