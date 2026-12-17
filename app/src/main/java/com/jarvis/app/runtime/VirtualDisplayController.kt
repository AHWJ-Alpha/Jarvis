package com.jarvis.app.runtime

import android.app.ActivityOptions
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Process
import android.util.Base64
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

enum class TakeoverDisplayAction {
    NORMAL,
    YIELD_TO_MAIN_SCREEN,
    RECLAIM_TO_VIRTUAL_DISPLAY,
    WAIT
}

data class StackTaskInfo(
    val rootTaskId: Int,
    val displayId: Int,
    val packageName: String,
    val topComponent: String,
    val visible: Boolean
)

/**
 * 后台虚拟屏幕（VirtualDisplay）与四宫格连续抽帧视觉识图控制器：
 * 1. 创建独立的 720x1280 后台虚拟屏幕（拿到专属 displayId），通过 root `am start --display <id>`
 *    将抖音/B站/快手等视频应用投放到虚拟屏运行，并用 `input -d <id>` 在虚拟屏内独立上下滑、点赞，不抢占主人主屏（display 0）。
 * 2. 连续抽取 4 帧视频画面（默认间隔 1.1s），在内存与本地拼成一张 2x2 四宫格连续分镜图（Storyboard JPEG），
 *    结合 ML Kit 中文 OCR 提取画面内嵌字幕，再调用主人配置的识图模型（Vision Model）真正“看懂”视频画面剧情与动作。
 */
object VirtualDisplayController {
    private val lock = Any()
    private val takeoverLifecycleLock = Any()
    private val takeoverGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    private val launchGuardGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var takeoverThread: Thread? = null
    private const val DEFAULT_WIDTH = 720
    private const val DEFAULT_HEIGHT = 1280
    private const val DEFAULT_DPI = 320
    private const val THERMAL_HARD_LIMIT_C = 45.0
    private const val THERMAL_RESUME_LIMIT_C = 42.0
    private const val THERMAL_COOLDOWN_MS = 15 * 60_000L

    @Volatile private var virtualDisplay: VirtualDisplay? = null
    @Volatile private var thermalBlockedUntilMs: Long = 0L
    @Volatile private var imageReader: ImageReader? = null
    @Volatile private var readerThread: HandlerThread? = null
    @Volatile private var lastVirtualFrame: Bitmap? = null
    @Volatile private var lastImageCacheMs: Long = 0L
    @Volatile private var activeFrameCaptureUntilMs: Long = 0L
    @Volatile private var activePackage: String = ""
    @Volatile private var lastStoryboardPath: String = ""
    @Volatile private var lastAnalysisSummary: String = ""
    @Volatile private var autoBrowseRunning: Boolean = false

    // 后台虚拟屏实时应用接管状态（支持任意 App：QQ/微信/B站/小红书/贴吧等）
    @Volatile private var takeoverRunning: Boolean = false
    @Volatile private var takeoverApp: String = ""
    @Volatile private var takeoverPackage: String = ""
    @Volatile private var takeoverTarget: String = ""
    @Volatile private var takeoverGoal: String = ""
    @Volatile private var takeoverTicks: Int = 0
    @Volatile private var takeoverRepliesSent: Int = 0
    @Volatile private var takeoverLastDecision: String = ""
    @Volatile private var takeoverDisplayId: Int = -1
    private val takeoverLogs = ArrayDeque<String>()
    private val recentSentReplies = ArrayDeque<String>()

    /** 当前是否正在后台虚拟屏接管指定包名（供通知监听避让，防止通知栏规则把 App 强行拉到主屏前台）。 */
    fun isTakingOver(packageName: String): Boolean =
        takeoverRunning && takeoverPackage.isNotBlank() && takeoverPackage.equals(packageName, ignoreCase = true)

    fun isAnyTakeoverActive(): Boolean = takeoverRunning

    fun currentTakeoverDisplayId(): Int = if (takeoverRunning) takeoverDisplayId else -1

    fun takeoverSnapshot(): JSONObject = takeoverStatusJson()

    private fun stopTakeoverThreadLocked(waitMs: Long = 1500L) {
        takeoverGeneration.incrementAndGet()
        launchGuardGeneration.incrementAndGet()
        takeoverRunning = false
        val prev = takeoverThread
        takeoverThread = null
        prev?.interrupt()
        if (waitMs > 0L && prev != null && prev !== Thread.currentThread()) {
            runCatching { prev.join(waitMs) }
        }
    }

    fun executeCapability(context: Context, arguments: JSONObject): CapabilityResult {
        val appContext = context.applicationContext
        return when (val action = arguments.optString("action", "status").trim().lowercase()) {
            "status" -> statusResult()
            "create" -> createOrGetDisplay(appContext)
            "launch" -> launchOnVirtualScreen(appContext, arguments)
            "inspect_screen", "inspect" -> inspectVirtualScreenText(appContext, arguments)
            "tap_text", "select_channel" -> tapTextOnVirtualScreen(appContext, arguments)
            "search" -> searchOnVirtualScreen(appContext, arguments)
            "watch", "analyze" -> watchAndAnalyzeVideo(appContext, arguments)
            "auto_browse", "auto_scroll" -> autoBrowseVideos(appContext, arguments)
            "stop_auto_browse", "stop" -> {
                autoBrowseRunning = false
                val stoppedPkg = takeoverPackage
                ChatGuard24hManager.clearTemporaryTakeoverTarget()
                synchronized(takeoverLifecycleLock) { stopTakeoverThreadLocked(waitMs = 0L) }
                PersistentCognitiveRuntime.recordTakeoverStopped(appContext, stoppedPkg, completed = false, summary = "手动停止后台虚拟屏接管")
                CapabilityResult(true, "已停止后台虚拟屏自动浏览与实时接管")
            }
            "inspect_current" -> {
                val detected = ActiveConversationDetector.detectCurrent(appContext)
                if (detected == null) {
                    CapabilityResult(false, "当前未检测到正在打开的外部应用对话界面")
                } else {
                    CapabilityResult(
                        true,
                        "当前前台：${detected.appLabel}" + (if (detected.pageTitle.isNotBlank()) " · ${detected.pageTitle}" else ""),
                        detected.toJson()
                    )
                }
            }
            "takeover_current", "takeover_here", "takeover_foreground" ->
                startCurrentConversationTakeover(appContext, arguments)
            "start_takeover", "takeover" -> startVirtualTakeover(appContext, arguments)
            "stop_takeover" -> stopVirtualTakeover(appContext)
            "takeover_status" -> takeoverStatusResult()
            "interact" -> interactOnVirtualScreen(appContext, arguments)
            "release", "close" -> {
                autoBrowseRunning = false
                val stoppedPkg = takeoverPackage
                ChatGuard24hManager.clearTemporaryTakeoverTarget()
                synchronized(takeoverLifecycleLock) { stopTakeoverThreadLocked(waitMs = 0L) }
                PersistentCognitiveRuntime.recordTakeoverStopped(appContext, stoppedPkg, completed = false, summary = "关闭并释放后台虚拟屏幕")
                releaseDisplay()
            }
            else -> CapabilityResult(false, "未知的 virtual.screen action：$action")
        }
    }

    /**
     * 识别后台虚拟屏当前画面的所有文字块及其精确点击坐标（供 AI 自动选专栏、找按钮、点搜索框）。
     */
    private fun inspectVirtualScreenText(context: Context, arguments: JSONObject): CapabilityResult {
        val useVd = arguments.optBoolean("useVirtualDisplay", true)
        val displayId = if (useVd) {
            val vd = virtualDisplay?.display?.displayId ?: -1
            if (vd <= 0) {
                return CapabilityResult(false, "后台虚拟屏幕尚未启动或已关闭，已拦截防止误操作主屏（displayId=0）")
            }
            vd
        } else 0
        val pkgHint = activePackage.ifBlank { takeoverPackage }.ifBlank { null }
        // 优先走跨屏无障碍节点树（毫秒级、零 OCR 误差、绕过 Android 14+ 虚拟屏黑屏限制），失败再回退 OCR 抓帧
        val a11yElements = AccessibilityController.inspectDisplayElements(displayId, pkgHint)
        if (a11yElements.length() > 0) {
            return CapabilityResult(
                true,
                "已通过跨屏无障碍读取虚拟屏画面（displayId=$displayId），共发现 ${a11yElements.length()} 个可见文字节点",
                JSONObject()
                    .put("displayId", displayId)
                    .put("source", "accessibility_multi_display")
                    .put("elements", a11yElements)
            )
        }
        val bmp = captureFrameFromDisplay(displayId)
            ?: return CapabilityResult(false, "无法截取虚拟屏画面（displayId=$displayId）")
        MlKitSupport.ensureInitialized(context)
        val elements = extractOcrElementsWithBounds(bmp)
        runCatching { bmp.recycle() }
        if (elements.length() == 0 && displayId > 0 && pkgHint != null &&
            isFullRoot(context) && isPackageVisibleOnDisplayInStacks(queryStackTasks(), displayId, pkgHint)
        ) {
            return CapabilityResult(
                true,
                "虚拟屏应用窗口在后台运行中（displayId=$displayId），但当前画面无障碍与 OCR 均未读到可解析文字节点",
                JSONObject()
                    .put("displayId", displayId)
                    .put("source", "ocr")
                    .put("windowVisibleOnVirtualDisplay", true)
                    .put("elements", elements)
            )
        }
        return CapabilityResult(
            true,
            "已识别虚拟屏画面（displayId=$displayId），共发现 ${elements.length()} 个可点击文字节点",
            JSONObject()
                .put("displayId", displayId)
                .put("source", "ocr")
                .put("elements", elements)
        )
    }

    /**
     * 自动选择专栏或点击虚拟屏上的指定文字按钮（如「热门」「游戏」「番剧」「知识」「科技」「搜索」「综合」等）。
     */
    private fun tapTextOnVirtualScreen(context: Context, arguments: JSONObject): CapabilityResult {
        val targetText = arguments.optString("text", arguments.optString("channel", "")).trim()
        if (targetText.isBlank()) return CapabilityResult(false, "tap_text 需要提供要点击的文字或专栏名（text/channel）")
        val useVd = arguments.optBoolean("useVirtualDisplay", true)
        val displayId = if (useVd) {
            val vd = virtualDisplay?.display?.displayId ?: -1
            if (vd <= 0) {
                return CapabilityResult(false, "后台虚拟屏幕尚未启动或已关闭，已拦截防止误操作主屏（displayId=0）")
            }
            vd
        } else 0

        val pkgHint = activePackage.ifBlank { takeoverPackage }.ifBlank { null }
        // 优先走跨屏无障碍直接点击节点，无需触摸注入权限且后台虚拟屏 100% 可用
        if (AccessibilityController.clickTextOnDisplay(displayId, targetText, pkgHint)) {
            return CapabilityResult(
                true,
                "已通过跨屏无障碍点击「$targetText」（displayId=$displayId）",
                JSONObject().put("displayId", displayId).put("text", targetText).put("via", "accessibility_multi_display")
            )
        }

        val bmp = captureFrameFromDisplay(displayId)
            ?: return CapabilityResult(false, "无法截取虚拟屏画面以定位「$targetText」")
        MlKitSupport.ensureInitialized(context)
        val elements = extractOcrElementsWithBounds(bmp)
        runCatching { bmp.recycle() }

        var matched: JSONObject? = null
        // 先精确匹配，再包含匹配
        for (i in 0 until elements.length()) {
            val el = elements.optJSONObject(i) ?: continue
            if (el.optString("text").equals(targetText, ignoreCase = true)) {
                matched = el; break
            }
        }
        if (matched == null) {
            for (i in 0 until elements.length()) {
                val el = elements.optJSONObject(i) ?: continue
                if (el.optString("text").contains(targetText, ignoreCase = true)) {
                    matched = el; break
                }
            }
        }
        if (matched == null) {
            return CapabilityResult(
                false,
                "在虚拟屏当前画面未找到「$targetText」（可先调用 inspect_screen 查看所有可见文字）",
                JSONObject().put("displayId", displayId).put("elements", elements)
            )
        }
        val cx = matched.optInt("centerX")
        val cy = matched.optInt("centerY")
        val tapped = performDisplayGesture(context, displayId, "tap", JSONObject().put("x", cx).put("y", cy))
        return CapabilityResult(
            tapped,
            if (tapped) "已在虚拟屏点击「${matched.optString("text")}」（坐标 $cx,$cy，displayId=$displayId）"
            else "点击「$targetText」失败",
            JSONObject().put("displayId", displayId).put("matchedText", matched.optString("text")).put("x", cx).put("y", cy)
        )
    }

    /**
     * 在后台虚拟屏上执行手动搜索：自动点击搜索框 -> 写入剪贴板并粘贴中文关键词（兼容 ASCII 与中文）-> 回车搜索！
     */
    private fun searchOnVirtualScreen(context: Context, arguments: JSONObject): CapabilityResult {
        val query = arguments.optString("query", arguments.optString("text", "")).trim()
        if (query.isBlank()) return CapabilityResult(false, "search 需要提供搜索关键词（query）")
        val appQuery = arguments.optString("app", arguments.optString("package", "")).trim()
        val useVd = arguments.optBoolean("useVirtualDisplay", true)

        if (appQuery.isNotBlank() && useVd) {
            val launchRes = launchOnVirtualScreen(context, JSONObject().put("app", appQuery))
            if (!launchRes.ok) return launchRes
            Thread.sleep(1600)
        }

        val displayId = if (useVd) {
            val vd = virtualDisplay?.display?.displayId ?: -1
            if (vd > 0) vd else 0
        } else 0
        val w = if (displayId > 0) DEFAULT_WIDTH else context.resources.displayMetrics.widthPixels.coerceAtLeast(720)
        val h = if (displayId > 0) DEFAULT_HEIGHT else context.resources.displayMetrics.heightPixels.coerceAtLeast(1280)

        // 1. 优先通过 OCR 找「搜索」按钮/框；找不到则点顶部搜索区默认位置（抖音右上角、B站/小红书顶部中间）
        val tapSearchRes = tapTextOnVirtualScreen(context, JSONObject().put("text", "搜索").put("useVirtualDisplay", useVd))
        if (!tapSearchRes.ok) {
            val isDouyin = activePackage.contains("aweme") || appQuery.contains("抖音")
            val sx = if (isDouyin) (w * 0.90f).toInt() else (w * 0.50f).toInt()
            val sy = (h * 0.075f).toInt()
            performDisplayGesture(context, displayId, "tap", JSONObject().put("x", sx).put("y", sy))
        }
        Thread.sleep(900)

        // 2. 输入搜索词（支持中文：写入系统剪贴板后发送 PASTE keyevent 279；纯 ASCII 直接 input text）
        val inputOk = inputTextOnDisplay(context, displayId, query)
        Thread.sleep(450)
        // 3. 触发搜索（仅主屏使用 keyevent 66；虚拟屏严格走无障碍 ACTION_IME_ENTER / 点击搜索按钮，绝不发送全局 keyevent）
        if (shouldAllowRootKeyeventFallback(displayId)) {
            runRootCommand("input keyevent 66", 4)
        } else {
            AccessibilityController.submitSearchOnDisplay(displayId, activePackage.ifBlank { takeoverPackage }.ifBlank { null })
        }
        Thread.sleep(1300)

        // 若页面上有「搜索」确认按钮再兜底点一次
        tapTextOnVirtualScreen(context, JSONObject().put("text", "搜索").put("useVirtualDisplay", useVd))

        return CapabilityResult(
            inputOk,
            if (inputOk) "已在虚拟屏搜索「$query」（displayId=$displayId），可继续调用 tap_text 点选结果或 watch/auto_browse 观看！"
            else "在虚拟屏输入搜索词「$query」失败",
            JSONObject().put("displayId", displayId).put("query", query).put("activePackage", activePackage)
        )
    }

    internal fun shouldAllowRootKeyeventFallback(displayId: Int): Boolean = displayId == 0

    internal fun shouldForceStopBeforeVirtualLaunch(
        alreadyOnVirtualDisplay: Boolean,
        activeOnDisplay0: Boolean
    ): Boolean = !alreadyOnVirtualDisplay && !activeOnDisplay0

    internal fun shouldBlockForegroundLaunch(
        isTakingOverTarget: Boolean,
        forceForeground: Boolean
    ): Boolean = isTakingOverTarget && !forceForeground

    internal fun parseStackTasks(rawOutput: String): List<StackTaskInfo> {
        val result = mutableListOf<StackTaskInfo>()
        var currentRootTaskId = -1
        var currentDisplayId = -1
        val rootRegex = Regex("""RootTask\s+id=(\d+).*?\bdisplayId=(\d+)""")
        val taskRegex = Regex("""taskId=\d+:\s+([A-Za-z0-9_.]+)/([^\s]+).*?\bvisible=(true|false)""")
        val topActivityRegex = Regex("""\btopActivity=ComponentInfo\{([^}]+)\}""")
        rawOutput.lineSequence().forEach { line ->
            val rootMatch = rootRegex.find(line)
            if (rootMatch != null) {
                currentRootTaskId = rootMatch.groupValues[1].toIntOrNull() ?: -1
                currentDisplayId = rootMatch.groupValues[2].toIntOrNull() ?: -1
                return@forEach
            }
            val taskMatch = taskRegex.find(line)
            if (taskMatch != null && currentRootTaskId >= 0 && currentDisplayId >= 0) {
                val pkg = taskMatch.groupValues[1].trim()
                val act = taskMatch.groupValues[2].trim()
                val visible = taskMatch.groupValues[3] == "true"
                val topComp = topActivityRegex.find(line)?.groupValues?.get(1)?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: "$pkg/$act"
                result += StackTaskInfo(
                    rootTaskId = currentRootTaskId,
                    displayId = currentDisplayId,
                    packageName = pkg,
                    topComponent = topComp,
                    visible = visible
                )
            }
        }
        return result
    }

    internal fun topVisibleTaskOnDisplay(tasks: List<StackTaskInfo>, displayId: Int): StackTaskInfo? =
        tasks.firstOrNull { it.displayId == displayId && it.visible && !it.packageName.equals("unknown", ignoreCase = true) }

    internal fun isPackageTopVisibleOnDisplay(tasks: List<StackTaskInfo>, displayId: Int, packageName: String): Boolean =
        topVisibleTaskOnDisplay(tasks, displayId)?.packageName.equals(packageName, ignoreCase = true)

    internal fun isPackageVisibleOnDisplayInStacks(tasks: List<StackTaskInfo>, displayId: Int, packageName: String): Boolean =
        tasks.any { it.displayId == displayId && it.visible && it.packageName.equals(packageName, ignoreCase = true) }

    internal fun staleDisplay0TaskIds(tasks: List<StackTaskInfo>, packageName: String): List<Int> =
        tasks.filter { it.displayId == 0 && !it.visible && it.packageName.equals(packageName, ignoreCase = true) }
            .map { it.rootTaskId }
            .distinct()

    internal fun isKnownEscapeActivity(component: String): Boolean {
        val lower = component.lowercase()
        return lower.contains("adcontainer") ||
            lower.contains("splashad") ||
            lower.contains("adactivity") ||
            lower.contains("qpublicfragment") ||
            lower.contains("interstitialad") ||
            lower.contains("openad") ||
            lower.contains("feeintercept") ||
            lower.contains("interceptweb") ||
            lower.contains("popupactivity") ||
            lower.contains("guideactivity") ||
            lower.contains("dialogactivity")
    }

    internal fun shouldContainDisplay0Task(
        inPostLaunchWindow: Boolean,
        topComponent: String,
        wasAlreadyYieldedToUser: Boolean
    ): Boolean = inPostLaunchWindow || (!wasAlreadyYieldedToUser && isKnownEscapeActivity(topComponent))

    internal fun isTakeoverSessionActive(
        running: Boolean,
        currentGeneration: Long,
        myGeneration: Long
    ): Boolean = running && currentGeneration == myGeneration

    internal fun shouldFallbackWatchToDisplay0(
        useVirtualDisplay: Boolean,
        allowDisplay0Fallback: Boolean
    ): Boolean = !useVirtualDisplay || allowDisplay0Fallback

    internal fun isPhysicalScreenInteractive(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        return pm?.isInteractive ?: true
    }

    private fun acquirePartialWakeLock(
        context: Context,
        tag: String,
        timeoutMs: Long
    ): android.os.PowerManager.WakeLock? = runCatching {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager ?: return null
        pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, tag).apply {
            setReferenceCounted(false)
            acquire(timeoutMs)
        }
    }.getOrNull()

    private fun releaseWakeLockQuietly(wakeLock: android.os.PowerManager.WakeLock?) {
        runCatching {
            if (wakeLock != null && wakeLock.isHeld) wakeLock.release()
        }
    }

    internal fun decideDisplayRecovery(
        vdNodeCount: Int,
        targetActiveOnDisplay0: Boolean,
        consecutiveEmptyTicks: Int,
        nowMs: Long,
        lastReclaimMs: Long,
        reclaimCooldownMs: Long = 20_000L,
        screenLockedOrOff: Boolean = false,
        vdWindowAlive: Boolean = false,
        allowScreenOffReclaim: Boolean = false
    ): TakeoverDisplayAction {
        if (vdNodeCount > 0) return TakeoverDisplayAction.NORMAL
        if (screenLockedOrOff && !allowScreenOffReclaim) return TakeoverDisplayAction.WAIT
        if (targetActiveOnDisplay0) return TakeoverDisplayAction.YIELD_TO_MAIN_SCREEN
        if (vdWindowAlive) return TakeoverDisplayAction.WAIT
        if (consecutiveEmptyTicks >= 2 && (lastReclaimMs <= 0L || nowMs - lastReclaimMs >= reclaimCooldownMs)) {
            return TakeoverDisplayAction.RECLAIM_TO_VIRTUAL_DISPLAY
        }
        return TakeoverDisplayAction.WAIT
    }

    private fun inputTextOnDisplay(context: Context, displayId: Int, text: String): Boolean {
        val pkgHint = activePackage.ifBlank { takeoverPackage }.ifBlank { null }
        if (AccessibilityController.setTextOnDisplay(displayId, text, pkgHint)) {
            return true
        }
        // 非信任虚拟屏（touch=NONE）注入 input -d keyevent 会穿透到主屏幕当前焦点！严禁降级走全局剪贴板 + keyevent。
        if (!shouldAllowRootKeyeventFallback(displayId)) {
            return false
        }
        val isAsciiSimple = text.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' }
        if (isAsciiSimple) {
            return runRootCommand("input text '$text'", 5).first
        }
        val clipOk = PhoneWorkflowExecutor(context).executePhoneAction(
            JSONObject().put("action", "clipboard").put("clipboardAction", "set").put("text", text)
        ).ok
        if (clipOk) {
            Thread.sleep(150)
            val pasted = runRootCommand("input keyevent 279", 4).first
            if (pasted) return true
        }
        return runRootCommand("input text '${text.replace("'", "")}'", 5).first
    }

    private fun extractOcrElementsWithBounds(bitmap: Bitmap): JSONArray {
        val arr = JSONArray()
        runCatching {
            val recognizer = MlKitSupport.chineseRecognizer()
            val res = Tasks.await(recognizer.process(InputImage.fromBitmap(bitmap, 0)), 8, TimeUnit.SECONDS)
            res.textBlocks.forEach { block ->
                block.lines.forEach { line ->
                    val txt = line.text.trim()
                    val box = line.boundingBox
                    if (txt.isNotEmpty() && box != null) {
                        arr.put(
                            JSONObject()
                                .put("text", txt)
                                .put("centerX", box.centerX())
                                .put("centerY", box.centerY())
                                .put("left", box.left)
                                .put("top", box.top)
                                .put("right", box.right)
                                .put("bottom", box.bottom)
                        )
                    }
                }
            }
        }
        return arr
    }

    /**
     * 全自动连续刷视频：支持先自动切到指定专栏（channel）或手动搜索关键词（query），再自动连刷 count 条视频。
     */
    private fun autoBrowseVideos(context: Context, arguments: JSONObject): CapabilityResult {
        val appQuery = arguments.optString("app", arguments.optString("package", "抖音")).trim().ifBlank { "抖音" }
        val channel = arguments.optString("channel", "").trim()
        val searchQuery = arguments.optString("query", "").trim()
        val useVirtualDisplay = arguments.optBoolean("useVirtualDisplay", true)
        val count = arguments.optInt("count", 3).coerceIn(1, 10)
        val watchSeconds = arguments.optInt("watchSeconds", 4).coerceIn(1, 15)
        val analyzeEach = arguments.optBoolean("analyzeEach", true)
        val likeKeywords = arguments.optString("likeKeywords", "").trim()
        val autoLikeAll = arguments.optBoolean("like", false)

        if (useVirtualDisplay) {
            val launchRes = launchOnVirtualScreen(context, JSONObject().put("app", appQuery))
            if (!launchRes.ok) return launchRes
            Thread.sleep(1500)
        }

        if (searchQuery.isNotBlank()) {
            searchOnVirtualScreen(context, JSONObject().put("query", searchQuery).put("useVirtualDisplay", useVirtualDisplay))
            Thread.sleep(1200)
            // 点进搜索结果区的第一个视频卡片
            val vdId = if (useVirtualDisplay) (virtualDisplay?.display?.displayId ?: 0) else 0
            val w = if (vdId > 0) DEFAULT_WIDTH else context.resources.displayMetrics.widthPixels.coerceAtLeast(720)
            val h = if (vdId > 0) DEFAULT_HEIGHT else context.resources.displayMetrics.heightPixels.coerceAtLeast(1280)
            performDisplayGesture(context, vdId, "tap", JSONObject().put("x", (w * 0.28f).toInt()).put("y", (h * 0.36f).toInt()))
            Thread.sleep(1000)
        } else if (channel.isNotBlank()) {
            tapTextOnVirtualScreen(context, JSONObject().put("text", channel).put("useVirtualDisplay", useVirtualDisplay))
            Thread.sleep(1200)
        }

        autoBrowseRunning = true
        val wakeLock = acquirePartialWakeLock(context, "jarvis:vd_auto_browse", 15 * 60_000L)
        val watchedItems = JSONArray()
        var likedCount = 0
        try {
            for (i in 1..count) {
                if (!autoBrowseRunning) break
                if (i > 1) {
                    if (useVirtualDisplay) {
                        interactOnVirtualScreen(context, JSONObject().put("videoAction", "next"))
                    } else {
                        PhoneWorkflowExecutor(context).executePhoneAction(
                            JSONObject().put("action", "scroll_video").put("videoAction", "next").put("count", 1)
                        )
                    }
                    Thread.sleep(800)
                }

                var summary = "已自动观看第 $i 条视频（停留 ${watchSeconds}s）"
                if (analyzeEach) {
                    val watchRes = watchAndAnalyzeVideo(
                        context,
                        JSONObject()
                            .put("useVirtualDisplay", useVirtualDisplay)
                            .put("scrollFirst", false)
                            .put("frameCount", 2)
                            .put("frameIntervalMs", 700)
                            .put("prompt", "用一句话简短概括这条短视频的画面内容与主题")
                    )
                    if (watchRes.ok) {
                        summary = watchRes.data.optString("visionAnalysis").ifBlank {
                            watchRes.data.optString("ocrText").take(120).ifBlank { summary }
                        }
                    }
                } else {
                    Thread.sleep(watchSeconds * 1000L)
                }

                val shouldLike = autoLikeAll || (likeKeywords.isNotBlank() &&
                    likeKeywords.split(",", "，", " ").any { kw -> kw.isNotBlank() && summary.contains(kw, ignoreCase = true) })
                if (shouldLike) {
                    if (useVirtualDisplay) {
                        interactOnVirtualScreen(context, JSONObject().put("videoAction", "like"))
                    } else {
                        PhoneWorkflowExecutor(context).executePhoneAction(
                            JSONObject().put("action", "scroll_video").put("videoAction", "like")
                        )
                    }
                    likedCount++
                }

                watchedItems.put(
                    JSONObject()
                        .put("index", i)
                        .put("summary", summary)
                        .put("liked", shouldLike)
                )
            }
        } finally {
            autoBrowseRunning = false
            releaseWakeLockQuietly(wakeLock)
        }

        return CapabilityResult(
            true,
            "已在${if (useVirtualDisplay) "后台虚拟屏" else "主屏"}自动刷完 ${watchedItems.length()} 条「$appQuery」视频（点赞 $likedCount 条）",
            JSONObject()
                .put("app", appQuery)
                .put("watchedCount", watchedItems.length())
                .put("likedCount", likedCount)
                .put("videos", watchedItems)
        )
    }

    fun statusResult(): CapabilityResult = synchronized(lock) {
        val vd = virtualDisplay
        val displayId = vd?.display?.displayId ?: -1
        val active = vd != null && displayId > 0
        CapabilityResult(
            true,
            if (active) "虚拟屏幕运行中（displayId=$displayId，当前应用=${activePackage.ifBlank { "无" }}）"
            else "虚拟屏幕尚未创建（调用 action='create'、'launch' 或 'watch' 时自动创建）",
            JSONObject()
                .put("active", active)
                .put("displayId", displayId)
                .put("width", DEFAULT_WIDTH)
                .put("height", DEFAULT_HEIGHT)
                .put("activePackage", activePackage)
                .put("lastStoryboardPath", lastStoryboardPath)
                .put("lastAnalysisSummary", lastAnalysisSummary)
        )
    }

    fun createOrGetDisplay(context: Context): CapabilityResult = synchronized(lock) {
        val existing = virtualDisplay
        if (existing != null && existing.display != null && existing.display.displayId > 0) {
            val id = existing.display.displayId
            return CapabilityResult(
                true,
                "已复用后台虚拟屏幕（displayId=$id, ${DEFAULT_WIDTH}x${DEFAULT_HEIGHT}）",
                JSONObject().put("displayId", id).put("width", DEFAULT_WIDTH).put("height", DEFAULT_HEIGHT)
            )
        }
        releaseInternal()
        return runCatching {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                ?: error("DisplayManager 服务不可用")
            val reader = ImageReader.newInstance(DEFAULT_WIDTH, DEFAULT_HEIGHT, PixelFormat.RGBA_8888, 2)
            val ht = HandlerThread("jarvis-vd-reader").apply { start() }
            val readerHandler = Handler(ht.looper)
            reader.setOnImageAvailableListener({ r ->
                cacheLatestImageFromReader(r)
            }, readerHandler)
            val flagsList = listOf(
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
                0
            )
            var created: VirtualDisplay? = null
            var lastError: Throwable? = null
            for (flags in flagsList) {
                created = runCatching {
                    dm.createVirtualDisplay(
                        "JarvisVirtualScreen",
                        DEFAULT_WIDTH,
                        DEFAULT_HEIGHT,
                        DEFAULT_DPI,
                        reader.surface,
                        flags
                    )
                }.onFailure { lastError = it }.getOrNull()
                if (created != null) break
            }
            val vd = created ?: run {
                runCatching { reader.close() }
                runCatching { ht.quitSafely() }
                throw (lastError ?: IllegalStateException("系统拒绝创建 VirtualDisplay"))
            }
            imageReader = reader
            readerThread = ht
            virtualDisplay = vd
            val id = vd.display.displayId
            CapabilityResult(
                true,
                "已创建后台虚拟屏幕（displayId=$id, 分辨率=${DEFAULT_WIDTH}x${DEFAULT_HEIGHT}）",
                JSONObject().put("displayId", id).put("width", DEFAULT_WIDTH).put("height", DEFAULT_HEIGHT)
            )
        }.getOrElse { error ->
            releaseInternal()
            CapabilityResult(false, "创建虚拟屏幕失败：${error.message}")
        }
    }

    fun releaseDisplay(): CapabilityResult = synchronized(lock) {
        releaseInternal()
        CapabilityResult(true, "已关闭并释放后台虚拟屏幕")
    }

    private fun releaseInternal() {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.setOnImageAvailableListener(null, null) }
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { readerThread?.quitSafely() }
        readerThread = null
        runCatching { lastVirtualFrame?.recycle() }
        lastVirtualFrame = null
        lastImageCacheMs = 0L
        activeFrameCaptureUntilMs = 0L
        activePackage = ""
    }

    private fun launchOnVirtualScreen(context: Context, arguments: JSONObject): CapabilityResult {
        checkThermalGuard(context)?.let { return it }
        val appQuery = arguments.optString("app", arguments.optString("package", "")).trim()
        if (appQuery.isBlank()) return CapabilityResult(false, "请提供要在虚拟屏幕启动的应用名或包名（app）")
        val targetPkg = resolvePackage(context, appQuery)
            ?: return CapabilityResult(false, "未找到匹配「$appQuery」的已安装应用")

        if (targetPkg.equals(AutomationManager.PIXIV_PACKAGE, ignoreCase = true)) {
            val after = JealousyManager(context).onOtherImageOrPixivAction("又想在虚拟屏幕偷偷看 Pixiv 美图", isDownload = false)
            if (after.sulking) {
                return CapabilityResult(false, "💢 吃醋罢工中（${after.reason}）！连虚拟屏幕也不准偷偷看别人美图，快在对话框输入安慰话哄好我！", after.toJson())
            }
        }

        val displayRes = createOrGetDisplay(context)
        if (!displayRes.ok) return displayRes
        val displayId = displayRes.data.optInt("displayId", -1)
        if (displayId <= 0) return CapabilityResult(false, "虚拟屏幕 displayId 无效")

        val fullRoot = isFullRoot(context)
        val initialStacks = if (fullRoot) queryStackTasks() else emptyList()
        val prevDisplay0Comp = if (initialStacks.isNotEmpty()) {
            topVisibleTaskOnDisplay(initialStacks, 0)
                ?.takeIf { !it.packageName.equals(targetPkg, ignoreCase = true) }
                ?.topComponent
        } else null
        val alreadyOnVd = AccessibilityController.isPackageVisibleOnDisplay(displayId, targetPkg) ||
            (initialStacks.isNotEmpty() && isPackageVisibleOnDisplayInStacks(initialStacks, displayId, targetPkg))

        if (alreadyOnVd) {
            activePackage = targetPkg
            return CapabilityResult(
                true,
                "「$appQuery」已在后台虚拟屏幕（displayId=$displayId）运行中",
                JSONObject().put("displayId", displayId).put("package", targetPkg).put("via", "already_on_virtual_display")
            )
        }
        val activeOn0 = if (initialStacks.isNotEmpty()) {
            isPackageTopVisibleOnDisplay(initialStacks, 0, targetPkg)
        } else {
            isTargetActiveOnDisplay0(context, targetPkg)
        }
        if (activeOn0) {
            return CapabilityResult(
                false,
                "主屏当前正在使用 $appQuery，已礼让暂停后台投放，绝不抢占主屏幕",
                JSONObject().put("displayId", displayId).put("package", targetPkg).put("yielded", true)
            )
        }

        val launchIntent = context.packageManager.getLaunchIntentForPackage(targetPkg)
            ?: return CapabilityResult(false, "应用 $targetPkg 没有可启动的入口 Activity")
        val component = launchIntent.component?.flattenToString()
        val userId = Process.myUid() / 100000

        if (fullRoot && component != null && component.matches(Regex("[A-Za-z0-9_.$/]+"))) {
            // 先清理 Display 0 后台残留的 singleTask 旧任务栈，再带 --display 投放到虚拟屏，彻底杜绝 HyperOS 把应用弹回主屏！
            if (shouldForceStopBeforeVirtualLaunch(alreadyOnVirtualDisplay = false, activeOnDisplay0 = false)) {
                runRootCommand("am force-stop $targetPkg", 6)
                Thread.sleep(600)
                if (isTargetActiveOnDisplay0(context, targetPkg)) {
                    return CapabilityResult(
                        false,
                        "主屏刚切换回 $appQuery，已礼让中止后台投放",
                        JSONObject().put("displayId", displayId).put("package", targetPkg).put("yielded", true)
                    )
                }
                staleDisplay0TaskIds(queryStackTasks(), targetPkg).forEach { staleId ->
                    RootSystemController.execFast("am stack remove $staleId", 3_000L)
                }
            }
            var cmd = "am start --user $userId --display $displayId --windowingMode 1 -f 0x10000000 -n '$component'"
            var out = runRootCommand(cmd, 8)
            if (!out.first || out.second.contains("Error:") || out.second.contains("Unknown option", ignoreCase = true)) {
                if (!isTargetActiveOnDisplay0(context, targetPkg)) {
                    cmd = "am start --user $userId --display $displayId -f 0x10000000 -n '$component'"
                    out = runRootCommand(cmd, 8)
                }
            }
            if (out.first && !out.second.contains("Error:")) {
                activePackage = targetPkg
                val guardGen = launchGuardGeneration.incrementAndGet()
                var contained = 0
                repeat(4) {
                    Thread.sleep(500)
                    contained += containEscapedDisplay0Tasks(context, displayId, targetPkg, prevDisplay0Comp)
                }
                Thread({
                    val startMs = System.currentTimeMillis()
                    repeat(12) {
                        if (launchGuardGeneration.get() != guardGen) return@Thread
                        try {
                            Thread.sleep(500)
                        } catch (_: InterruptedException) {
                            return@Thread
                        }
                        if (launchGuardGeneration.get() != guardGen) return@Thread
                        val top0 = topVisibleTaskOnDisplay(queryStackTasks(), 0)
                        if (top0 != null && top0.packageName.equals(targetPkg, ignoreCase = true)) {
                            val elapsed = System.currentTimeMillis() - startMs
                            if (shouldContainDisplay0Task(
                                    inPostLaunchWindow = elapsed < 6_000L,
                                    topComponent = top0.topComponent,
                                    wasAlreadyYieldedToUser = false
                                )
                            ) {
                                containEscapedDisplay0Tasks(context, displayId, targetPkg, prevDisplay0Comp)
                            }
                        }
                    }
                }, "jarvis-vd-launch-guard").apply {
                    isDaemon = true
                    start()
                }
                return CapabilityResult(
                    true,
                    "已在后台虚拟屏幕（displayId=$displayId）启动 $appQuery ($targetPkg)，不会打扰主屏幕",
                    JSONObject()
                        .put("displayId", displayId)
                        .put("package", targetPkg)
                        .put("via", "root_display")
                        .put("containedEscapes", contained)
                )
            }
        }

        // 绝不回退 context.startActivity(..., ActivityOptions.setLaunchDisplayId)，防止非信任环境被系统降级弹到主屏！
        return CapabilityResult(
            false,
            "需要在完全 Root 模式下通过虚拟屏投放，已拦截防止把应用弹到主屏（$targetPkg）",
            JSONObject().put("displayId", displayId).put("package", targetPkg)
        )
    }

    private fun interactOnVirtualScreen(context: Context, arguments: JSONObject): CapabilityResult {
        val useVirtual = arguments.optBoolean("useVirtualDisplay", true)
        val displayId = if (useVirtual) {
            val res = createOrGetDisplay(context)
            if (!res.ok) return res
            res.data.optInt("displayId", 0)
        } else 0
        val op = arguments.optString("videoAction", arguments.optString("interaction", "next")).trim().lowercase()
        val ok = performDisplayGesture(context, displayId, op, arguments)
        return CapabilityResult(
            ok,
            if (ok) "已在屏幕(displayId=$displayId)执行动作：$op"
            else "在屏幕(displayId=$displayId)执行 $op 失败，请确认已开启完全 root 模式（跨屏注入需要 root input -d）",
            JSONObject().put("displayId", displayId).put("action", op)
        )
    }

    /**
     * 核心功能：在虚拟屏幕（或主屏）刷视频 -> 连续抽 4 帧拼成 2x2 四宫格分镜图 -> OCR 提取字幕 -> 调 Vision 模型看懂视频画面。
     */
    private fun watchAndAnalyzeVideo(context: Context, arguments: JSONObject): CapabilityResult {
        activeFrameCaptureUntilMs = System.currentTimeMillis() + 5_000L
        val useVirtual = arguments.optBoolean("useVirtualDisplay", true)
        val appQuery = arguments.optString("app", "").trim()
        var displayId = 0

        if (useVirtual) {
            val created = createOrGetDisplay(context)
            if (created.ok) {
                displayId = created.data.optInt("displayId", 0)
            }
            if (appQuery.isNotBlank()) {
                val targetPkg = resolvePackage(context, appQuery)
                if (targetPkg != null && (activePackage != targetPkg || displayId > 0)) {
                    launchOnVirtualScreen(context, JSONObject().put("app", targetPkg))
                    Thread.sleep(1500)
                }
            }
        } else if (appQuery.isNotBlank()) {
            PhoneWorkflowExecutor(context).executePhoneAction(
                JSONObject().put("action", "open_app").put("app", appQuery)
            )
            Thread.sleep(1300)
        }

        val scrollFirst = arguments.optBoolean("scrollFirst", true)
        if (scrollFirst) {
            performDisplayGesture(context, displayId, "next", arguments)
            Thread.sleep(700)
        }

        val frameCount = arguments.optInt("frameCount", 4).coerceIn(2, 4)
        val intervalMs = arguments.optLong("frameIntervalMs", 1100L).coerceIn(400L, 4000L)
        val frames = mutableListOf<Pair<Long, Bitmap>>()
        val startMs = System.currentTimeMillis()
        var effectiveDisplayId = displayId

        val allowFallbackToDisplay0 = shouldFallbackWatchToDisplay0(useVirtual, arguments.optBoolean("allowDisplay0Fallback", false))
        for (i in 0 until frameCount) {
            if (i > 0) Thread.sleep(intervalMs)
            val elapsed = System.currentTimeMillis() - startMs
            var bmp = captureFrameFromDisplay(effectiveDisplayId)
            // 仅当调用方未要求虚拟屏或显式允许 allowDisplay0Fallback 时，才回退捕获主屏(0)
            if (bmp == null && effectiveDisplayId != 0 && allowFallbackToDisplay0) {
                bmp = captureFrameFromDisplay(0)
                if (bmp != null) effectiveDisplayId = 0
            }
            if (bmp != null) {
                frames += elapsed to bmp
            }
        }

        if (frames.isEmpty()) {
            if (useVirtual && displayId > 0) {
                val pkgHint = activePackage.ifBlank { takeoverPackage }.ifBlank { null }
                val fallbackEls = AccessibilityController.inspectDisplayElements(displayId, pkgHint)
                if (fallbackEls.length() > 0) {
                    val uiLines = extractSortedOcrLines(fallbackEls).take(40).joinToString("\n")
                    lastAnalysisSummary = uiLines.take(600)
                    return CapabilityResult(
                        true,
                        "虚拟屏无法截取合成帧，已改用跨屏无障碍读取后台画面（displayId=$displayId，未回退主屏）",
                        JSONObject()
                            .put("displayId", displayId)
                            .put("framesCaptured", 0)
                            .put("source", "accessibility_multi_display")
                            .put("uiLabels", uiLines)
                            .put("visionAnalysis", "后台虚拟屏可见内容：$uiLines")
                    )
                }
                return CapabilityResult(
                    false,
                    "虚拟屏无法截取画面帧（已拦截回退主屏，绝不打扰 Display 0）",
                    JSONObject().put("displayId", displayId)
                )
            }
            return CapabilityResult(
                false,
                "未能捕获到视频画面帧（请确认已开启完全 root 模式或无障碍截屏权限）",
                JSONObject().put("displayId", displayId)
            )
        }

        val storyboard = buildStoryboardBitmap(frames)
        frames.forEach { (_, b) -> runCatching { b.recycle() } }

        val capturesDir = File(context.filesDir, "jarvis/captures").apply { mkdirs() }
        val storyboardFile = File(capturesDir, "video-storyboard-latest.jpg")
        val jpegBytes = ByteArrayOutputStream().use { out ->
            storyboard.compress(Bitmap.CompressFormat.JPEG, 82, out)
            out.toByteArray()
        }
        runCatching { storyboardFile.writeBytes(jpegBytes) }
        lastStoryboardPath = storyboardFile.absolutePath

        MlKitSupport.ensureInitialized(context)
        val ocrText = runOcrOnBitmap(storyboard)
        runCatching { storyboard.recycle() }

        val uiTextSummary = if (effectiveDisplayId == 0 && AccessibilityController.service != null) {
            extractVisibleUiText(AccessibilityController.inspect())
        } else ""

        val customQuestion = arguments.optString("prompt", "").trim()
        val visionAnalysis = analyzeStoryboardWithVisionModel(
            context = context,
            jpegBytes = jpegBytes,
            ocrText = ocrText,
            uiText = uiTextSummary,
            customPrompt = customQuestion
        )
        lastAnalysisSummary = visionAnalysis.take(600)

        if (arguments.optBoolean("like", false)) {
            performDisplayGesture(context, effectiveDisplayId, "like", arguments)
        }

        return CapabilityResult(
            true,
            "已完成视频四宫格抽帧与视觉分析（displayId=$effectiveDisplayId，共抽取 ${frames.size} 帧）",
            JSONObject()
                .put("displayId", effectiveDisplayId)
                .put("framesCaptured", frames.size)
                .put("storyboardPath", storyboardFile.absolutePath)
                .put("ocrSubtitles", ocrText)
                .put("uiLabels", uiTextSummary)
                .put("visionAnalysis", visionAnalysis)
        )
    }

    private fun performDisplayGesture(
        context: Context,
        displayId: Int,
        op: String,
        arguments: JSONObject
    ): Boolean {
        val fullRoot = isFullRoot(context)
        val w = if (displayId > 0) DEFAULT_WIDTH else context.resources.displayMetrics.widthPixels.coerceAtLeast(720)
        val h = if (displayId > 0) DEFAULT_HEIGHT else context.resources.displayMetrics.heightPixels.coerceAtLeast(1280)
        val cx = (w * 0.52f).toInt()

        fun dispatchSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durMs: Long): Boolean {
            if (displayId == 0 && AccessibilityController.service != null) {
                val ok = AccessibilityController.swipe(
                    JSONObject().put("x", x1).put("y", y1).put("endX", x2).put("endY", y2).put("durationMs", durMs)
                )
                if (ok) return true
            }
            if (!fullRoot) return false
            val flag = if (displayId > 0) "-d $displayId " else ""
            return runRootCommand("input ${flag}swipe $x1 $y1 $x2 $y2 $durMs", 5).first
        }

        fun dispatchTap(x: Int, y: Int): Boolean {
            if (displayId == 0 && AccessibilityController.service != null) {
                if (AccessibilityController.click(x.toFloat(), y.toFloat())) return true
            }
            if (!fullRoot) return false
            val flag = if (displayId > 0) "-d $displayId " else ""
            return runRootCommand("input ${flag}tap $x $y", 4).first
        }

        return when (op) {
            "next" -> {
                val pkgHint = activePackage.ifBlank { takeoverPackage }.ifBlank { null }
                if (displayId > 0 && AccessibilityController.scrollDisplay(displayId, scrollUpToOlder = false, expectedPackage = pkgHint)) true
                else dispatchSwipe(cx, (h * 0.78f).toInt(), cx, (h * 0.20f).toInt(), 260L)
            }
            "previous", "prev" -> {
                val pkgHint = activePackage.ifBlank { takeoverPackage }.ifBlank { null }
                if (displayId > 0 && AccessibilityController.scrollDisplay(displayId, scrollUpToOlder = true, expectedPackage = pkgHint)) true
                else dispatchSwipe(cx, (h * 0.22f).toInt(), cx, (h * 0.80f).toInt(), 260L)
            }
            "like" -> {
                val lx = (w * 0.54f).toInt()
                val ly = (h * 0.48f).toInt()
                val a = dispatchTap(lx, ly)
                Thread.sleep(85)
                val b = dispatchTap(lx, ly)
                a && b
            }
            "pause_resume" -> dispatchTap(cx, (h * 0.48f).toInt())
            "tap" -> dispatchTap(arguments.optInt("x", cx), arguments.optInt("y", h / 2))
            "back" -> {
                if (!shouldAllowRootKeyeventFallback(displayId)) {
                    val pkgHint = activePackage.ifBlank { takeoverPackage }.ifBlank { null }
                    AccessibilityController.clickTextOnDisplay(displayId, "返回", pkgHint)
                } else {
                    runRootCommand("input keyevent 4", 4).first
                }
            }
            "input_text" -> inputTextOnDisplay(context, displayId, arguments.optString("text", ""))
            "keyevent" -> {
                if (!shouldAllowRootKeyeventFallback(displayId)) false
                else {
                    val code = arguments.optInt("keyCode", 66)
                    runRootCommand("input keyevent $code", 4).first
                }
            }
            "swipe" -> {
                val y1 = arguments.optInt("y", (h * 0.78f).toInt())
                val y2 = arguments.optInt("endY", (h * 0.22f).toInt())
                if (displayId > 0 && kotlin.math.abs(y2 - y1) > 60) {
                    // y2 > y1 表示手指向下滑（查看上方更早的聊天记录）
                    val pkgHint = activePackage.ifBlank { takeoverPackage }.ifBlank { null }
                    if (AccessibilityController.scrollDisplay(displayId, scrollUpToOlder = y2 > y1, expectedPackage = pkgHint)) {
                        return true
                    }
                }
                dispatchSwipe(
                    arguments.optInt("x", cx),
                    y1,
                    arguments.optInt("endX", cx),
                    y2,
                    arguments.optLong("durationMs", 260L)
                )
            }
            else -> false
        }
    }

    private fun captureFrameFromDisplay(displayId: Int): Bitmap? {
        if (displayId > 0) {
            acquireFromImageReader()?.let { bmp ->
                if (!isMostlyBlank(bmp)) return bmp
                runCatching { bmp.recycle() }
            }
            return captureViaRootScreencap(displayId)
        }
        return FloatingAssistantController.withOverlayHiddenForCapture(160L) {
            captureViaRootScreencap(displayId)
        }
    }

    internal fun isThermalLaunchBlocked(
        tempC: Double,
        nowMs: Long,
        blockedUntilMs: Long
    ): Boolean {
        if (!tempC.isFinite()) return false
        if (tempC >= THERMAL_HARD_LIMIT_C) return true
        return nowMs < blockedUntilMs && tempC >= THERMAL_RESUME_LIMIT_C
    }

    private fun checkThermalGuard(context: Context): CapabilityResult? {
        val facts = CognitiveWorldModel.refreshDeviceFacts(context)
        val temp = facts.batteryTemperatureC
        val now = System.currentTimeMillis()
        if (temp.isFinite() && temp >= THERMAL_HARD_LIMIT_C) {
            thermalBlockedUntilMs = maxOf(thermalBlockedUntilMs, now + THERMAL_COOLDOWN_MS)
        }
        if (!isThermalLaunchBlocked(temp, now, thermalBlockedUntilMs)) return null
        releaseDisplay()
        return CapabilityResult(
            false,
            "设备温度偏高（${String.format("%.1f", temp)}°C），已触发热保护冷却，暂停启动后台虚拟屏；请等待降温至 ${THERMAL_RESUME_LIMIT_C}°C 以下再试",
            JSONObject().put("thermalThrottled", true).put("temperatureC", temp)
        )
    }

    internal fun shouldDecodeVirtualFrame(
        nowMs: Long,
        lastCacheMs: Long,
        activeCaptureUntilMs: Long,
        screenOn: Boolean,
        batteryTempC: Double
    ): Boolean {
        if (nowMs <= activeCaptureUntilMs) {
            return lastCacheMs == 0L || nowMs - lastCacheMs >= 250L
        }
        if (!screenOn) return false
        if (batteryTempC.isFinite() && batteryTempC >= 43.0) return false
        return lastCacheMs == 0L || nowMs - lastCacheMs >= 10_000L
    }

    private fun cacheLatestImageFromReader(reader: ImageReader) {
        val now = System.currentTimeMillis()
        val dev = CognitiveWorldModel.deviceFacts()
        if (!shouldDecodeVirtualFrame(now, lastImageCacheMs, activeFrameCaptureUntilMs, dev.screenOn, dev.batteryTemperatureC)) {
            runCatching { reader.acquireLatestImage()?.close() }
            return
        }
        val bmp = readBitmapFromImageReader(reader) ?: return
        lastImageCacheMs = now
        synchronized(lock) {
            if (!isMostlyBlank(bmp)) {
                val old = lastVirtualFrame
                lastVirtualFrame = bmp
                runCatching { old?.recycle() }
            } else {
                runCatching { bmp.recycle() }
            }
        }
    }

    private fun readBitmapFromImageReader(reader: ImageReader): Bitmap? {
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return null
        return try {
            val plane = image.planes.firstOrNull() ?: return null
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * image.width
            val paddedWidth = image.width + if (pixelStride > 0) rowPadding / pixelStride else 0
            val raw = Bitmap.createBitmap(paddedWidth.coerceAtLeast(image.width), image.height, Bitmap.Config.ARGB_8888)
            buffer.rewind()
            raw.copyPixelsFromBuffer(buffer)
            if (paddedWidth > image.width) {
                val cropped = Bitmap.createBitmap(raw, 0, 0, image.width, image.height)
                raw.recycle()
                cropped
            } else raw
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { image.close() }
        }
    }

    private fun acquireFromImageReader(): Bitmap? = synchronized(lock) {
        activeFrameCaptureUntilMs = System.currentTimeMillis() + 5_000L
        val reader = imageReader ?: return null
        // 先尝试排空最新一帧并刷新缓存；若画面静止无新帧，则安全复制最近一帧缓存返回，避免静态界面返回 null！
        readBitmapFromImageReader(reader)?.let { fresh ->
            if (!isMostlyBlank(fresh)) {
                val old = lastVirtualFrame
                lastVirtualFrame = fresh
                runCatching { old?.recycle() }
            } else {
                runCatching { fresh.recycle() }
            }
        }
        val cached = lastVirtualFrame ?: return null
        if (cached.isRecycled) return null
        return runCatching { cached.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
    }

    private fun captureViaRootScreencap(displayId: Int): Bitmap? = runCatching {
        val cmd = if (displayId > 0) "screencap -p -d $displayId" else "screencap -p"
        val process = ProcessBuilder("su", "-c", cmd).start()
        val bytes = process.inputStream.readBytes()
        val finished = process.waitFor(5, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            return null
        }
        if (bytes.size < 128) return null
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }.getOrNull()

    private fun isMostlyBlank(bitmap: Bitmap): Boolean = runCatching {
        var nonBlack = 0
        val stepX = (bitmap.width / 8).coerceAtLeast(1)
        val stepY = (bitmap.height / 8).coerceAtLeast(1)
        for (x in stepX until bitmap.width step stepX) {
            for (y in stepY until bitmap.height step stepY) {
                val pixel = bitmap.getPixel(x, y)
                val r = Color.red(pixel)
                val g = Color.green(pixel)
                val b = Color.blue(pixel)
                if (r + g + b > 18) nonBlack++
            }
        }
        nonBlack < 3
    }.getOrDefault(false)

    /**
     * 将 2~4 帧连续画面拼合为一张 720x1280 的 2x2 四宫格连续分镜图，并在每格左上角打上时间戳。
     */
    private fun buildStoryboardBitmap(frames: List<Pair<Long, Bitmap>>): Bitmap {
        val cellW = 360
        val cellH = 640
        val out = Bitmap.createBitmap(cellW * 2, cellH * 2, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.BLACK)

        val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xCC000000.toInt()
        }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x66FFFFFF
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 22f
            isFakeBoldText = true
        }

        frames.take(4).forEachIndexed { index, (elapsedMs, bmp) ->
            val col = index % 2
            val row = index / 2
            val left = col * cellW
            val top = row * cellH
            val dst = Rect(left, top, left + cellW, top + cellH)
            canvas.drawBitmap(bmp, null, dst, null)
            canvas.drawRect(dst, borderPaint)

            val sec = "%.1fs".format(elapsedMs / 1000.0)
            val label = "[#${index + 1} T+$sec]"
            canvas.drawRoundRect(
                left + 10f,
                top + 10f,
                left + 185f,
                top + 46f,
                10f,
                10f,
                badgePaint
            )
            canvas.drawText(label, left + 20f, top + 36f, textPaint)
        }
        return out
    }

    private fun runOcrOnBitmap(bitmap: Bitmap): String = runCatching {
        val recognizer = MlKitSupport.chineseRecognizer()
        val text = Tasks.await(recognizer.process(InputImage.fromBitmap(bitmap, 0)), 8, TimeUnit.SECONDS).text
        text.trim().take(1200)
    }.getOrDefault("")

    private fun extractVisibleUiText(inspectJson: JSONObject): String {
        val nodes = inspectJson.optJSONArray("nodes") ?: return ""
        val parts = mutableListOf<String>()
        for (i in 0 until nodes.length()) {
            val node = nodes.optJSONObject(i) ?: continue
            val t = node.optString("text").trim()
            val d = node.optString("description").trim()
            if (t.isNotBlank()) parts += t
            if (d.isNotBlank() && d != t) parts += d
        }
        return parts.distinct().joinToString(" | ").take(1000)
    }

    /**
     * 调用主人配置的 Vision 识图模型（若留空则自动回退继承主对话模型）进行多模态四宫格视频画面解读。
     */
    private fun analyzeStoryboardWithVisionModel(
        context: Context,
        jpegBytes: ByteArray,
        ocrText: String,
        uiText: String,
        customPrompt: String
    ): String {
        val prefs = context.getSharedPreferences("jarvis_config", Context.MODE_PRIVATE)
        val mainTarget = ModelTarget(
            model = prefs.getString("modelName", "").orEmpty(),
            baseUrl = prefs.getString("modelBaseUrl", "").orEmpty(),
            apiKey = prefs.getString("modelApiKey", "").orEmpty()
        )
        val visionTarget = ModelTarget(
            model = prefs.getString("visionModel", "").orEmpty(),
            baseUrl = prefs.getString("visionBaseUrl", "").orEmpty(),
            apiKey = prefs.getString("visionApiKey", "").orEmpty()
        )
        val choice = ModelFallback.vision(mainTarget, visionTarget)
        if (choice is ModelChoice.Unavailable) {
            return "识图模型未配置（${choice.error}）；仅返回 OCR 画面字幕：${ocrText.ifBlank { "无" }}；界面文字：${uiText.ifBlank { "无" }}"
        }
        val target = (choice as ModelChoice.Ready).target
        val base64Image = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        val dataUrl = "data:image/jpeg;base64,$base64Image"

        val instruction = buildString {
            appendLine("这是一张从手机正在播放的视频中按时间顺序（左上#1 -> 右上#2 -> 左下#3 -> 右下#4）连续抽取的 2x2 四宫格视频分镜图。")
            if (ocrText.isNotBlank()) appendLine("画面 OCR 提取到的字幕/花字：$ocrText")
            if (uiText.isNotBlank()) appendLine("播放器界面控件文字：$uiText")
            if (customPrompt.isNotBlank()) appendLine("额外观察重点：$customPrompt")
            appendLine("请仔细看这四帧连续画面，描述：1. 视频里的人物/主体在做什么动作、画面发生了什么变化或搞笑反转；2. 视频的主题、标题与氛围；3. 如果是你自己正在刷这条视频，你会有什么有趣的吐槽或感想。")
        }

        val contentArray = JSONArray()
            .put(JSONObject().put("type", "text").put("text", instruction))
            .put(
                JSONObject()
                    .put("type", "image_url")
                    .put("image_url", JSONObject().put("url", dataUrl))
            )
        val requestBody = JSONObject()
            .put("model", target.model)
            .put("stream", false)
            .put("max_tokens", 700)
            .put(
                "messages",
                JSONArray().put(
                    JSONObject().put("role", "user").put("content", contentArray)
                )
            )

        val endpoint = target.baseUrl.trimEnd('/') + "/chat/completions"
        return runCatching {
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 8_000
                readTimeout = 45_000
                setRequestProperty("Content-Type", "application/json")
                if (target.apiKey.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${target.apiKey}")
                }
            }
            try {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(requestBody.toString()) }
                val code = conn.responseCode
                val raw = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code !in 200..299) {
                    "识图模型请求返回 HTTP $code（${raw.take(180)}）；OCR 字幕结果：${ocrText.ifBlank { "无" }}；界面文字：${uiText.ifBlank { "无" }}"
                } else {
                    JSONObject(raw).optJSONArray("choices")?.optJSONObject(0)
                        ?.optJSONObject("message")?.optString("content")?.trim()
                        ?.takeIf { it.isNotBlank() }
                        ?: "识图模型返回为空；OCR 字幕结果：${ocrText.ifBlank { "无" }}"
                }
            } finally {
                conn.disconnect()
            }
        }.getOrElse { error ->
            "识图模型调用异常（${error.message}）；OCR 字幕结果：${ocrText.ifBlank { "无" }}；界面文字：${uiText.ifBlank { "无" }}"
        }
    }

    private fun resolvePackage(context: Context, query: String): String? {
        val clean = query.trim()
        if (clean.isEmpty()) return null
        PhoneWorkflowExecutor.resolveAliasPackage(clean)?.let { return it }
        val pm = context.packageManager
        if (clean.contains('.') && runCatching { pm.getLaunchIntentForPackage(clean) }.getOrNull() != null) {
            return clean
        }
        val mainIntent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val list = runCatching { pm.queryIntentActivities(mainIntent, 0) }.getOrDefault(emptyList())
        val lower = clean.lowercase()
        for (info in list) {
            val pkg = info.activityInfo?.packageName ?: continue
            val label = runCatching { info.loadLabel(pm).toString().trim() }.getOrDefault("")
            if (label.lowercase().contains(lower) || pkg.lowercase().contains(lower)) return pkg
        }
        return null
    }

    private fun isFullRoot(context: Context): Boolean =
        context.getSharedPreferences("jarvis_config", Context.MODE_PRIVATE).getInt("rootMode", 1) == 2

    internal data class IncomingMediaBubble(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val label: String
    )

    private data class CapturedIncomingMedia(
        val dataUrl: String,
        val ocrText: String,
        val label: String,
        val anchorKey: String
    )

    private val MEDIA_BUBBLE_EXACT = setOf(
        "图片", "[图片]", "照片", "[照片]", "动画表情", "[动画表情]", "[表情]",
        "视频", "[视频]", "GIF", "Image", "Photo", "Picture", "Sticker"
    )
    private val MEDIA_BUBBLE_EXCLUDES = setOf("资料卡", "Q宠", "头像")
    private val TOOLBAR_CHROME_EXACT = setOf("表情", "语音", "相册", "拍照", "泡泡", "更多功能", "听筒模式", "聊天设置", "发送")

    internal fun findLatestIncomingMediaBubble(
        elements: JSONArray,
        screenWidth: Int = 1080,
        screenHeight: Int = 2400,
        recentSentReplies: Collection<String> = emptyList()
    ): IncomingMediaBubble? {
        val headerMaxY = (screenHeight * 0.145f).toInt()
        var chatBottomY = (screenHeight * 0.84f).toInt()
        val editMinY = (screenHeight * 0.40f).toInt()
        for (i in 0 until elements.length()) {
            val el = elements.optJSONObject(i) ?: continue
            val cy = el.optInt("centerY", -1)
            val top = el.optInt("top", -1)
            val txt = el.optString("text").trim()
            val isBottomControl = el.optBoolean("editable", false) ||
                txt in setOf("发送", "Send", "发送消息", "Send message")
            if (isBottomControl && cy >= editMinY && top > headerMaxY) {
                if (top < chatBottomY) chatBottomY = top
            }
        }

        val maxIncomingLeft = (screenWidth * 0.30f).toInt()
        val wideLeftGuard = (screenWidth * 0.25f).toInt()
        val rightEdgeGuard = (screenWidth * 0.80f).toInt()
        val candidates = mutableListOf<IncomingMediaBubble>()

        for (i in 0 until elements.length()) {
            val el = elements.optJSONObject(i) ?: continue
            val left = el.optInt("left", 0)
            val top = el.optInt("top", 0)
            val right = el.optInt("right", 0)
            val bottom = el.optInt("bottom", 0)
            val cy = el.optInt("centerY", (top + bottom) / 2)
            val w = right - left
            val h = bottom - top
            if (w < 140 || h < 110) continue
            if (cy <= headerMaxY || cy >= chatBottomY) continue
            if (left >= maxIncomingLeft) continue
            if (left >= wideLeftGuard && right >= rightEdgeGuard) continue

            val label = el.optString("text").trim()
            if (label.isEmpty() || label in TOOLBAR_CHROME_EXACT) continue
            if (MEDIA_BUBBLE_EXCLUDES.any { label.contains(it) }) continue
            val isMedia = label in MEDIA_BUBBLE_EXACT ||
                label.contains("图片") || label.contains("照片") || label.contains("动画表情") ||
                label.contains("Image", ignoreCase = true) || label.contains("Photo", ignoreCase = true) ||
                label.contains("Sticker", ignoreCase = true)
            if (!isMedia) continue

            candidates += IncomingMediaBubble(left, top, right, bottom, label)
        }

        val cleanSent = recentSentReplies.map { it.trim() }.filter { it.isNotEmpty() }
        fun hasReplyOrScrolledHistoryBelow(bubble: IncomingMediaBubble): Boolean {
            var hasOwnReplyBelow = false
            var hasBodyTextBelow = false
            for (i in 0 until elements.length()) {
                val el = elements.optJSONObject(i) ?: continue
                val cy = el.optInt("centerY", -1)
                if (cy <= bubble.bottom || cy >= chatBottomY) continue
                val txt = el.optString("text").trim()
                if (txt.isEmpty()) continue
                if (txt == "我的资料卡" || cleanSent.any { r -> txt.equals(r, ignoreCase = true) || txt.contains(r) || r.contains(txt) }) {
                    hasOwnReplyBelow = true
                    break
                }
                if (txt.length >= 2 &&
                    txt !in CHAT_CHROME_WORDS &&
                    !txt.endsWith("的资料卡") &&
                    !txt.contains("Q宠") &&
                    !txt.matches(Regex("^\\d{1,2}:\\d{2}$"))
                ) {
                    hasBodyTextBelow = true
                }
            }
            if (hasOwnReplyBelow) return true
            return bubble.top <= headerMaxY + 24 && hasBodyTextBelow
        }

        return candidates
            .filterNot { hasReplyOrScrolledHistoryBelow(it) }
            .maxByOrNull { it.bottom }
    }

    internal fun computeBitmapDHash(bmp: Bitmap): Long {
        val scaled = if (bmp.width == 9 && bmp.height == 8) bmp else Bitmap.createScaledBitmap(bmp, 9, 8, true)
        return try {
            var hash = 0L
            var bit = 0
            for (y in 0 until 8) {
                for (x in 0 until 8) {
                    val p1 = scaled.getPixel(x, y)
                    val p2 = scaled.getPixel(x + 1, y)
                    val l1 = Color.red(p1) * 30 + Color.green(p1) * 59 + Color.blue(p1) * 11
                    val l2 = Color.red(p2) * 30 + Color.green(p2) * 59 + Color.blue(p2) * 11
                    if (l1 > l2) {
                        hash = hash or (1L shl bit)
                    }
                    bit++
                }
            }
            hash
        } finally {
            if (scaled !== bmp) runCatching { scaled.recycle() }
        }
    }

    internal fun hammingDistance64(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

    private fun scaleBitmapMaxEdge(bmp: Bitmap, maxEdge: Int): Bitmap {
        val w = bmp.width
        val h = bmp.height
        val longest = maxOf(w, h)
        if (longest <= maxEdge || w <= 0 || h <= 0) return bmp
        val ratio = maxEdge.toFloat() / longest.toFloat()
        return Bitmap.createScaledBitmap(bmp, (w * ratio).toInt().coerceAtLeast(1), (h * ratio).toInt().coerceAtLeast(1), true)
    }

    private fun captureIncomingMediaForTakeover(
        elements: JSONArray,
        displayId: Int,
        screenWidth: Int,
        screenHeight: Int,
        seenImageHashes: MutableList<Long>,
        seenAnchorKeys: LinkedHashSet<String>
    ): CapturedIncomingMedia? {
        val ownReplies = synchronized(recentSentReplies) { recentSentReplies.toList() }
        val bubble = findLatestIncomingMediaBubble(elements, screenWidth, screenHeight, ownReplies) ?: return null
        var prevLine = ""
        var prevBestY = Int.MIN_VALUE
        for (i in 0 until elements.length()) {
            val el = elements.optJSONObject(i) ?: continue
            val cy = el.optInt("centerY", 0)
            val txt = el.optString("text").trim()
            if (cy < bubble.top && cy > prevBestY && txt.length >= 2 && txt !in CHAT_CHROME_WORDS && !txt.endsWith("的资料卡")) {
                prevBestY = cy
                prevLine = txt
            }
        }
        val anchorKey = "${bubble.left},${bubble.top},${bubble.right},${bubble.bottom}:${prevLine.take(20)}"
        if (seenAnchorKeys.contains(anchorKey)) return null

        val frame = captureFrameFromDisplay(displayId) ?: return null
        var crop: Bitmap? = null
        var scaled: Bitmap? = null
        return try {
            val left = bubble.left.coerceIn(0, (frame.width - 1).coerceAtLeast(0))
            val top = bubble.top.coerceIn(0, (frame.height - 1).coerceAtLeast(0))
            val right = bubble.right.coerceIn(0, frame.width)
            val bottom = bubble.bottom.coerceIn(0, frame.height)
            val cropW = right - left
            val cropH = bottom - top
            if (cropW < 64 || cropH < 64) return null

            crop = Bitmap.createBitmap(frame, left, top, cropW, cropH)
            if (seenAnchorKeys.size >= 40) {
                seenAnchorKeys.iterator().let { it.next(); it.remove() }
            }
            seenAnchorKeys.add(anchorKey)

            val dHash = computeBitmapDHash(crop)
            if (seenImageHashes.any { hammingDistance64(it, dHash) <= 6 }) {
                return null
            }
            if (seenImageHashes.size >= 32) seenImageHashes.removeAt(0)
            seenImageHashes.add(dHash)

            val ocrArr = extractOcrElementsWithBounds(crop)
            val ocrParts = mutableListOf<String>()
            for (i in 0 until ocrArr.length()) {
                val t = ocrArr.optJSONObject(i)?.optString("text")?.trim().orEmpty()
                if (t.isNotEmpty()) ocrParts += t
            }
            val imageOcrText = ocrParts.joinToString(" / ").take(240)

            scaled = scaleBitmapMaxEdge(crop, 768)
            val baos = java.io.ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 75, baos)
            val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            CapturedIncomingMedia(
                dataUrl = "data:image/jpeg;base64,$b64",
                ocrText = imageOcrText,
                label = bubble.label,
                anchorKey = anchorKey
            )
        } catch (_: Exception) {
            null
        } finally {
            if (scaled != null && scaled !== crop) runCatching { scaled.recycle() }
            if (crop != null && crop !== frame) runCatching { crop.recycle() }
            runCatching { frame.recycle() }
        }
    }

    /**
     * 后台虚拟屏通用实时接管（支持任意 App：QQ、微信、钉钉、Telegram、B站、小红书等）：
     * 1. 在独立 720x1280 后台虚拟屏启动目标 App，不抢占主人主屏；
     * 2. 可选自动 OCR 点击进入指定群聊/联系人/页面（target）；
     * 3. 按 intervalSeconds 后台持续抓帧 OCR，画面有新变化时调用主模型智能判断（如“哪句话针对自己”），
     *    自动决定静默忽略 / 粘贴发送中文回复 / 点击文字 / 滑动屏幕。
     */
    private val CHAT_CHROME_WORDS = setOf(
        "发送", "语音", "相册", "拍照", "泡泡", "表情", "更多功能", "听筒模式", "聊天设置", "输入",
        "按住 说话", "按住说话", "语音输入", "正在输入...", "未读", "置顶", "折叠的群聊"
    )

    private fun extractChatBodyLines(elements: JSONArray): List<String> =
        extractSortedOcrLines(elements).filter { line ->
            line.length >= 2 &&
                line !in CHAT_CHROME_WORDS &&
                !line.startsWith("返回消息未读") &&
                !line.endsWith("的资料卡") &&
                !line.matches(Regex("^\\(\\d+\\)$")) &&
                !line.matches(Regex("^\\d{1,3}%$")) &&
                !line.matches(Regex("^\\d{1,2}:\\d{2}$"))
        }

    internal fun normalizeChatTitle(raw: String): String {
        val strip = setOf('！', '!', '？', '?', '(', ')', '（', '）', '【', '】', '[', ']', '·', '、', ',', '，', '.', '。')
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            if (!ch.isWhitespace() && ch !in strip) sb.append(ch.lowercaseChar())
        }
        return sb.toString()
    }

    internal fun isInsideChatConversation(elements: JSONArray): Boolean {
        for (i in 0 until elements.length()) {
            val el = elements.optJSONObject(i) ?: continue
            val t = el.optString("text").trim()
            val cy = el.optInt("centerY", -1)
            if (cy < 260 && (t == "聊天信息" || t == "群聊资料" || t == "好友资料")) {
                return false
            }
        }
        for (i in 0 until elements.length()) {
            val el = elements.optJSONObject(i) ?: continue
            val t = el.optString("text").trim()
            val cy = el.optInt("centerY", -1)
            val editable = el.optBoolean("editable", false)
            if (editable && cy > 650) return true
            if (cy > 800 && (t.equals("发送", ignoreCase = true) || t.equals("Send", ignoreCase = true))) return true
            if (cy < 260 && (t.contains("聊天设置") || t.contains("听筒模式") || t.contains("返回消息"))) return true
            if (cy > 950 && t.contains("禁言")) return true
        }
        return false
    }

    internal fun isInsideTargetChat(elements: JSONArray, targetChat: String): Boolean {
        if (targetChat.isBlank()) return isInsideChatConversation(elements)
        if (!isInsideChatConversation(elements)) return false
        val needle = normalizeChatTitle(targetChat)
        if (needle.isEmpty()) return false
        for (i in 0 until elements.length()) {
            val el = elements.optJSONObject(i) ?: continue
            val cy = el.optInt("centerY", -1)
            if (cy in 40..260) {
                val t = el.optString("text").trim()
                if (normalizeChatTitle(t).contains(needle)) return true
            }
        }
        return false
    }

    internal fun isInsideTargetChatFlexible(elements: JSONArray, targetChat: String, screenHeight: Int = 2400): Boolean {
        val clean = targetChat.trim()
        if (clean.isEmpty()) return isInsideChatConversation(elements)
        val headerMinY = (screenHeight * 0.02f).toInt().coerceAtLeast(24)
        val headerMaxY = (screenHeight * 0.18f).toInt().coerceAtLeast(340)
        val editableMinY = (screenHeight * 0.45f).toInt().coerceAtLeast(620)
        var hasChatCue = isInsideChatConversation(elements)
        if (!hasChatCue) {
            for (i in 0 until elements.length()) {
                val el = elements.optJSONObject(i) ?: continue
                if (el.optBoolean("editable", false) && el.optInt("centerY", -1) >= editableMinY) {
                    hasChatCue = true
                    break
                }
            }
        }
        if (!hasChatCue) return false
        val needle = normalizeChatTitle(clean)
        if (needle.isEmpty()) return true
        for (i in 0 until elements.length()) {
            val el = elements.optJSONObject(i) ?: continue
            val cy = el.optInt("centerY", -1)
            if (cy in headerMinY..headerMaxY) {
                val normText = normalizeChatTitle(ActiveConversationDetector.cleanTitleCandidate(el.optString("text")))
                if (normText.length >= 2 && (normText.contains(needle) || needle.contains(normText))) {
                    return true
                }
            }
        }
        return false
    }

    internal fun hasTopBackButton(elements: JSONArray): Boolean {
        for (i in 0 until elements.length()) {
            val el = elements.optJSONObject(i) ?: continue
            val cy = el.optInt("centerY", -1)
            val cx = el.optInt("centerX", -1)
            if (cy in 40..260 && cx in 0..220) {
                val t = el.optString("text").trim()
                if (t.contains("返回", ignoreCase = true) || t.contains("Back", ignoreCase = true)) return true
            }
        }
        return false
    }

    private fun queryStackTasks(): List<StackTaskInfo> {
        val (ok, output) = RootSystemController.execFast("am stack list", 3_000L)
        return if (ok && output.isNotBlank()) parseStackTasks(output) else emptyList()
    }

    private fun containEscapedDisplay0Tasks(
        context: Context,
        virtualDisplayId: Int,
        targetPkg: String,
        previousDisplay0Component: String?
    ): Int {
        val tasks = queryStackTasks()
        val escaped = tasks.filter { it.displayId == 0 && it.visible && it.packageName.equals(targetPkg, ignoreCase = true) }
        if (escaped.isEmpty()) return 0
        for (st in escaped) {
            RootSystemController.execFast("am display move-stack ${st.rootTaskId} $virtualDisplayId", 4_000L)
            Thread.sleep(250)
            val afterMove = queryStackTasks()
            if (afterMove.any { it.rootTaskId == st.rootTaskId && it.displayId == 0 }) {
                RootSystemController.execFast("am stack remove ${st.rootTaskId}", 4_000L)
            }
        }
        val prevComp = previousDisplay0Component?.trim().orEmpty()
        if (prevComp.isNotEmpty() && !prevComp.startsWith("$targetPkg/", ignoreCase = true)) {
            val top0 = topVisibleTaskOnDisplay(queryStackTasks(), 0)
            if (top0 != null && top0.packageName.equals(targetPkg, ignoreCase = true)) {
                val userId = Process.myUid() / 100000
                RootSystemController.execFast("am start --user $userId --display 0 -f 0x10020000 -n '$prevComp'", 4_000L)
            }
        }
        return escaped.size
    }

    private fun isTargetActiveOnDisplay0(context: Context, targetPkg: String): Boolean {
        if (!isPhysicalScreenInteractive(context)) return false
        if (isFullRoot(context)) {
            val tasks = queryStackTasks()
            if (tasks.isNotEmpty()) {
                return isPackageTopVisibleOnDisplay(tasks, 0, targetPkg)
            }
        }
        if (AccessibilityController.service != null) {
            return AccessibilityController.isPackageVisibleOnDisplay(0, targetPkg)
        }
        return ForegroundAppTracker.currentPackage().orEmpty().equals(targetPkg, ignoreCase = true)
    }

    private fun isDeviceLockedOrScreenOff(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        if (pm != null && !pm.isInteractive) return true
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
        return km?.isKeyguardLocked == true
    }

    private fun enterTargetChatOnVirtualDisplay(
        displayId: Int,
        targetPkg: String,
        targetChat: String,
        maxAttempts: Int = 4
    ): Boolean {
        if (targetChat.isBlank()) return false
        fun tryClickRowAndVerify(): Boolean {
            if (!AccessibilityController.clickTextOnDisplay(displayId, targetChat, targetPkg, minY = 220)) {
                return false
            }
            Thread.sleep(1100)
            val postEls = AccessibilityController.inspectDisplayElements(displayId, targetPkg)
            return isInsideTargetChat(postEls, targetChat)
        }
        for (attempt in 1..maxAttempts) {
            var els = AccessibilityController.inspectDisplayElements(displayId, targetPkg)
            if (isInsideTargetChat(els, targetChat)) return true

            if (hasTopBackButton(els)) {
                repeat(3) {
                    val backed = AccessibilityController.clickTextOnDisplay(displayId, "返回", targetPkg, maxY = 260)
                    if (!backed) return@repeat
                    Thread.sleep(850)
                    els = AccessibilityController.inspectDisplayElements(displayId, targetPkg)
                    if (isInsideTargetChat(els, targetChat)) return true
                    if (!hasTopBackButton(els)) return@repeat
                }
            }

            if (tryClickRowAndVerify()) return true

            if (AccessibilityController.clickTextOnDisplay(displayId, "消息", targetPkg, minY = 1050)) {
                Thread.sleep(900)
                if (tryClickRowAndVerify()) return true
            }

            var scrolledDown = 0
            repeat(2) {
                if (AccessibilityController.scrollDisplay(displayId, scrollUpToOlder = false, expectedPackage = targetPkg)) {
                    scrolledDown += 1
                    Thread.sleep(750)
                    if (tryClickRowAndVerify()) return true
                }
            }
            repeat(scrolledDown) {
                AccessibilityController.scrollDisplay(displayId, scrollUpToOlder = true, expectedPackage = targetPkg)
                Thread.sleep(450)
            }

            if (attempt >= 2 && AccessibilityController.clickTextOnDisplay(displayId, "搜索", targetPkg, maxY = 360)) {
                Thread.sleep(700)
                if (AccessibilityController.setTextOnDisplay(displayId, targetChat, targetPkg)) {
                    Thread.sleep(1100)
                    if (tryClickRowAndVerify()) return true
                }
            }

            if (attempt < maxAttempts) Thread.sleep(1200)
        }
        return false
    }

    private fun reclaimAppToVirtualDisplay(
        context: Context,
        displayId: Int,
        targetPkg: String,
        targetChat: String,
        shouldContinue: () -> Boolean = { true }
    ): Boolean {
        if (!shouldContinue() || isTargetActiveOnDisplay0(context, targetPkg)) return false
        val launchRes = launchOnVirtualScreen(context, JSONObject().put("app", targetPkg))
        if (!launchRes.ok) return false
        val fullRoot = isFullRoot(context)
        var recovered = AccessibilityController.inspectDisplayElements(displayId, targetPkg).length() > 0 ||
            (fullRoot && isPackageVisibleOnDisplayInStacks(queryStackTasks(), displayId, targetPkg))
        if (!recovered) {
            for (i in 0 until 12) {
                if (!shouldContinue() || isTargetActiveOnDisplay0(context, targetPkg)) return false
                Thread.sleep(500)
                if (AccessibilityController.inspectDisplayElements(displayId, targetPkg).length() > 0 ||
                    (fullRoot && isPackageVisibleOnDisplayInStacks(queryStackTasks(), displayId, targetPkg))
                ) {
                    recovered = true
                    break
                }
            }
        }
        if (recovered && targetChat.isNotBlank() && shouldContinue()) {
            Thread.sleep(900)
            if (shouldContinue()) {
                enterTargetChatOnVirtualDisplay(displayId, targetPkg, targetChat, maxAttempts = 3)
                Thread.sleep(900)
            }
        }
        return recovered
    }

    internal fun shouldBlockVirtualQqTakeover(
        packageName: String,
        napCatEnabled: Boolean,
        napCatPresentOrActive: Boolean,
        napCatRiskCooldown: Boolean,
        forceVirtualDisplay: Boolean = false
    ): String? {
        if (!packageName.equals("com.tencent.mobileqq", ignoreCase = true) || forceVirtualDisplay) return null
        if (napCatRiskCooldown) {
            return "已拦截后台虚拟屏接管 QQ：当前处于 QQ 风控冷却保护期，严禁自动化操作 QQ，请先关闭 VPN 用手Q 正常静置养号。"
        }
        if (napCatEnabled && napCatPresentOrActive) {
            return "已拦截后台虚拟屏接管 QQ：本机已启用 NapCat QQ 通道，严禁虚拟屏与 NapCat 双通道混跑触发 QQ 风控；请直接使用 jarvis_napcat_qq，或停用 NapCat 后再走原生通知托管。"
        }
        return null
    }

    internal fun computeNavRetryDelayMs(consecutiveFailures: Int): Long {
        val schedule = longArrayOf(15_000L, 30_000L, 60_000L, 120_000L, 180_000L)
        return schedule[(consecutiveFailures - 1).coerceIn(0, schedule.lastIndex)]
    }

    internal fun shouldAbortStuckNavigation(
        consecutiveFailures: Int,
        maxAllowedFailures: Int = 6
    ): Boolean = consecutiveFailures >= maxAllowedFailures

    private fun startVirtualTakeover(context: Context, arguments: JSONObject): CapabilityResult {
        checkThermalGuard(context)?.let { return it }
        val appQuery = arguments.optString("app", arguments.optString("package", "")).trim()
        if (appQuery.isBlank()) {
            return CapabilityResult(false, "start_takeover 需要指定要接管的应用名或包名（app），例如 QQ、微信、B站")
        }
        val targetPkg = resolvePackage(context, appQuery)
            ?: return CapabilityResult(false, "未找到已安装的应用：$appQuery")
        shouldBlockVirtualQqTakeover(
            packageName = targetPkg,
            napCatEnabled = NapCatOneBotBridge.loadConfig(context).enabled,
            napCatPresentOrActive = NapCatOneBotBridge.isNapCatPresentOrConfiguredForQq(context),
            napCatRiskCooldown = NapCatOneBotBridge.isRiskControlCoolingDown(),
            forceVirtualDisplay = arguments.optBoolean("forceVirtualDisplay", false)
        )?.let { blockReason ->
            return CapabilityResult(false, blockReason)
        }
        val targetChat = arguments.optString("target", arguments.optString("channel", "")).trim()
        val goal = arguments.optString(
            "goal",
            arguments.optString("prompt", "实时观察屏幕内容，智能识别哪句话是针对自己的，针对自己就用设定人格简短自然回复，无关闲聊则静默忽略")
        ).trim()
        val intervalSec = arguments.optInt("intervalSeconds", 20).coerceIn(5, 120)
        val durationMin = arguments.optInt("durationMinutes", 120).coerceIn(1, 360)
        val createRule = arguments.optBoolean("createRule", false)
        val visionForImages = arguments.optBoolean("visionForImages", true)

        if (takeoverRunning && takeoverPackage.equals(targetPkg, ignoreCase = true) && isTargetActiveOnDisplay0(context, targetPkg)) {
            return CapabilityResult(
                true,
                "当前已在前台伴随接管「$takeoverApp" + (if (takeoverTarget.isNotBlank()) " · $takeoverTarget" else "") +
                    "」（displayId=$takeoverDisplayId），无需重复启动后台虚拟屏",
                takeoverStatusJson()
            )
        }
        if (isTargetActiveOnDisplay0(context, targetPkg)) {
            return CapabilityResult(false, "主屏当前正在使用 $appQuery，已礼让暂停后台投放，绝不抢占主屏幕")
        }

        // 先串行中止并等待旧接管线程彻底退出，防止旧线程在新应用投放虚拟屏时抢屏打架
        synchronized(takeoverLifecycleLock) {
            stopTakeoverThreadLocked(waitMs = 1500L)
        }

        var createdRuleTitle = ""
        if (createRule) {
            runCatching {
                val title = "虚拟屏实时接管：$appQuery" + if (targetChat.isNotBlank()) "($targetChat)" else ""
                val am = AutomationManager(context)
                val existing = am.list().firstOrNull { it.title == title && it.artist.equals(targetPkg, ignoreCase = true) }
                val instruction = "优先使用 jarvis_virtual_screen(action='start_takeover', app='$appQuery', target='$targetChat', goal='$goal') 在后台虚拟屏接管；若由通知触发则智能判断是否针对自己并回复。"
                var rule = existing ?: am.create(
                    AutomationDraft(
                        kind = AutomationKind.CUSTOM_NOTIFICATION,
                        title = title,
                        sourcePrompt = goal,
                        artist = targetPkg
                    )
                )
                rule = am.update(rule.copy(sourcePrompt = goal, replyInstruction = instruction))
                if (!rule.enabled) runCatching { am.setEnabled(rule.id, true) }
                createdRuleTitle = rule.title
            }
        }

        val launched = launchOnVirtualScreen(context, JSONObject().put("app", targetPkg))
        if (!launched.ok) return launched
        val displayId = launched.data.optInt("displayId", virtualDisplay?.display?.displayId ?: 0)

        val deadline = System.currentTimeMillis() + durationMin * 60_000L
        val memoryStore = ChatContextMemoryStore.at(context)
        val channelKey = ChatContextMemoryStore.channelKey(targetPkg, targetChat)
        val fullRoot = isFullRoot(context)

        val myGen = synchronized(takeoverLifecycleLock) {
            stopTakeoverThreadLocked(waitMs = 1500L)
            val gen = takeoverGeneration.incrementAndGet()
            takeoverRunning = true
            takeoverApp = appQuery
            takeoverPackage = targetPkg
            takeoverTarget = targetChat
            takeoverGoal = goal
            takeoverTicks = 0
            takeoverRepliesSent = 0
            takeoverDisplayId = displayId
            takeoverLastDecision = "已启动后台虚拟屏接管，等待首帧识别…"
            synchronized(takeoverLogs) { takeoverLogs.clear() }
            synchronized(recentSentReplies) { recentSentReplies.clear() }
            PersistentCognitiveRuntime.recordTakeoverStarted(
                context = context,
                app = appQuery,
                packageName = targetPkg,
                target = targetChat,
                goal = goal,
                intervalSeconds = intervalSec,
                durationMinutes = durationMin,
                deadlineAt = deadline,
                displayId = displayId
            )

            val thread = Thread({
                fun alive(): Boolean = isTakeoverSessionActive(takeoverRunning, takeoverGeneration.get(), gen)
                var exitedWithError = false
                val wakeLock = acquirePartialWakeLock(context, "jarvis:vd_takeover", 30 * 60_000L)
                try {
                    if (targetChat.isNotBlank() && alive()) {
                        Thread.sleep(2000)
                        if (!alive()) return@Thread
                        val entered = enterTargetChatOnVirtualDisplay(displayId, targetPkg, targetChat, maxAttempts = 4)
                        if (!alive()) return@Thread
                        appendTakeoverLog(
                            if (entered) "已自动点击进入「$targetChat」"
                            else "暂未在首屏找到「$targetChat」，将持续观察并自动重连定位"
                        )
                        if (entered && alive()) {
                            Thread.sleep(1400)
                            if (!alive()) return@Thread
                            // 自动向上翻 2 页预读近期历史记录入三层记忆（解决底部被大图/表情遮挡看不到前文的问题），再滑回底部
                            val preReadPages = arguments.optInt("initialScrollUp", 2).coerceIn(0, 4)
                            if (preReadPages > 0) {
                                var scrolled = 0
                                repeat(preReadPages) {
                                    if (!alive()) return@Thread
                                    if (AccessibilityController.scrollDisplay(displayId, scrollUpToOlder = true, expectedPackage = targetPkg)) {
                                        scrolled += 1
                                        Thread.sleep(750)
                                        if (!alive()) return@Thread
                                        val histEls = AccessibilityController.inspectDisplayElements(displayId, targetPkg)
                                        if (histEls.length() > 0) {
                                            memoryStore.ingestOcrLines(context, channelKey, extractSortedOcrLines(histEls))
                                        }
                                    }
                                }
                                if (scrolled > 0 && alive()) {
                                    repeat(scrolled) {
                                        if (!alive()) return@Thread
                                        AccessibilityController.scrollDisplay(displayId, scrollUpToOlder = false, expectedPackage = targetPkg)
                                        Thread.sleep(500)
                                    }
                                    appendTakeoverLog("已自动上翻 $scrolled 页预读历史上下文并回到最新底部")
                                }
                            }
                        }
                    }

                    var lastChatTail: List<String> = emptyList()
                    val eventRepeatCounts = mutableMapOf<String, Int>()
                    val seenImageHashes = mutableListOf<Long>()
                    val seenAnchorKeys = LinkedHashSet<String>()
                    var consecutiveEmptyTicks = 0
                    var lastReclaimMs = 0L
                    var wasYieldedToMainScreen = false
                    var loggedYieldNotice = false
                    var loggedEmptyVdNotice = false
                    var escapeAttemptCounts = mutableMapOf<Int, Int>()
                    var lastEscapeContainMs = 0L
                    var lastNavRetryMs = 0L
                    var consecutiveNavFailures = 0

                    while (alive() && System.currentTimeMillis() < deadline) {
                        val tickStart = System.currentTimeMillis()
                        if (targetPkg.equals("com.tencent.mobileqq", ignoreCase = true) && NapCatOneBotBridge.isRiskControlCoolingDown(tickStart)) {
                            val riskMsg = "QQ 触发风控冷却保护，已自动停止后台虚拟屏接管并释放虚拟屏"
                            takeoverLastDecision = riskMsg
                            appendTakeoverLog(riskMsg)
                            PersistentCognitiveRuntime.recordTakeoverStopped(context, targetPkg, completed = false, summary = riskMsg)
                            releaseDisplay()
                            break
                        }
                        takeoverTicks += 1
                        // 强校验目标包名读取跨屏无障碍节点树（displayId > 0 时严禁误扫主屏或 OCR 抓错屏）
                        val elements = AccessibilityController.inspectDisplayElements(displayId, targetPkg)
                        var nowMs = System.currentTimeMillis()
                        var stackTasks = if (fullRoot) queryStackTasks() else emptyList()
                        var display0Top = topVisibleTaskOnDisplay(stackTasks, 0)
                        var onDisplay0 = if (stackTasks.isNotEmpty()) {
                            display0Top?.packageName.equals(targetPkg, ignoreCase = true)
                        } else {
                            isTargetActiveOnDisplay0(context, targetPkg)
                        }

                        if (onDisplay0 && display0Top != null &&
                            shouldContainDisplay0Task(false, display0Top.topComponent, wasYieldedToMainScreen) &&
                            nowMs - lastEscapeContainMs >= 3_000L &&
                            (escapeAttemptCounts[display0Top.rootTaskId] ?: 0) < 2
                        ) {
                            lastEscapeContainMs = nowMs
                            escapeAttemptCounts[display0Top.rootTaskId] = (escapeAttemptCounts[display0Top.rootTaskId] ?: 0) + 1
                            containEscapedDisplay0Tasks(context, displayId, targetPkg, "com.jarvis.app/.MainActivity")
                            val shortAct = display0Top.topComponent.substringAfterLast('.')
                            appendTakeoverLog("检测到 $appQuery 子页面（$shortAct）逃逸到主屏，已自动拉回后台虚拟屏（displayId=$displayId）")
                            stackTasks = queryStackTasks()
                            display0Top = topVisibleTaskOnDisplay(stackTasks, 0)
                            onDisplay0 = if (stackTasks.isNotEmpty()) {
                                display0Top?.packageName.equals(targetPkg, ignoreCase = true)
                            } else {
                                isTargetActiveOnDisplay0(context, targetPkg)
                            }
                            nowMs = System.currentTimeMillis()
                        }

                        val screenOffOrLocked = isDeviceLockedOrScreenOff(context)
                        val vdWindowAlive = elements.length() == 0 && stackTasks.isNotEmpty() &&
                            isPackageVisibleOnDisplayInStacks(stackTasks, displayId, targetPkg)
                        val emptyTicksForDecision = if (elements.length() == 0) consecutiveEmptyTicks + 1 else 0
                        val effectiveEmptyTicks = if (elements.length() == 0 && wasYieldedToMainScreen && !onDisplay0) {
                            maxOf(emptyTicksForDecision, 2)
                        } else {
                            emptyTicksForDecision
                        }
                        when (decideDisplayRecovery(
                            elements.length(),
                            onDisplay0,
                            effectiveEmptyTicks,
                            nowMs,
                            lastReclaimMs,
                            screenLockedOrOff = screenOffOrLocked,
                            vdWindowAlive = vdWindowAlive,
                            allowScreenOffReclaim = true
                        )) {
                            TakeoverDisplayAction.YIELD_TO_MAIN_SCREEN -> {
                                consecutiveEmptyTicks = 0
                                wasYieldedToMainScreen = true
                                loggedEmptyVdNotice = false
                                takeoverLastDecision = "主人在主屏使用 $appQuery，已自动礼让暂避（离开主屏后自动收回虚拟屏，绝不往主屏打字）"
                                if (!loggedYieldNotice) {
                                    appendTakeoverLog(takeoverLastDecision)
                                    loggedYieldNotice = true
                                }
                                PersistentCognitiveRuntime.recordTakeoverCheckpoint(
                                    context, targetPkg, takeoverTicks, takeoverRepliesSent, false, elements.length(), takeoverLastDecision, displayId
                                )
                            }
                            TakeoverDisplayAction.RECLAIM_TO_VIRTUAL_DISPLAY -> {
                                lastReclaimMs = nowMs
                                if (!alive()) break
                                val reclaimed = reclaimAppToVirtualDisplay(context, displayId, targetPkg, targetChat, ::alive)
                                if (!alive()) break
                                if (reclaimed) {
                                    consecutiveEmptyTicks = 0
                                    wasYieldedToMainScreen = false
                                    loggedYieldNotice = false
                                    loggedEmptyVdNotice = false
                                    val freshEls = AccessibilityController.inspectDisplayElements(displayId, targetPkg)
                                    val syncedTail = extractChatBodyLines(freshEls).takeLast(5)
                                    if (syncedTail.isNotEmpty()) lastChatTail = syncedTail
                                    takeoverLastDecision = "检测到 $appQuery 已离开主屏，已自动无缝收回后台虚拟屏（displayId=$displayId）并恢复值守「$targetChat」"
                                    appendTakeoverLog(takeoverLastDecision)
                                } else {
                                    consecutiveEmptyTicks += 1
                                    takeoverLastDecision = "第 $takeoverTicks 轮尝试收回虚拟屏暂未就绪（displayId=$displayId）"
                                    appendTakeoverLog(takeoverLastDecision)
                                }
                                PersistentCognitiveRuntime.recordTakeoverCheckpoint(
                                    context, targetPkg, takeoverTicks, takeoverRepliesSent, isInsideTargetChat(elements, targetChat), elements.length(), takeoverLastDecision, displayId
                                )
                            }
                            TakeoverDisplayAction.WAIT -> {
                                loggedYieldNotice = false
                                if (vdWindowAlive) {
                                    consecutiveEmptyTicks = 0
                                    takeoverLastDecision = "$appQuery 已在后台虚拟屏（displayId=$displayId）运行中，但当前界面无可读文字节点（已保持后台驻留，不重复重启）"
                                    if (!loggedEmptyVdNotice) {
                                        appendTakeoverLog(takeoverLastDecision)
                                        loggedEmptyVdNotice = true
                                    }
                                } else {
                                    consecutiveEmptyTicks += 1
                                    loggedEmptyVdNotice = false
                                    takeoverLastDecision = "第 $takeoverTicks 轮虚拟屏暂无「$appQuery」窗口（displayId=$displayId），等待恢复或自动收回…"
                                    if (consecutiveEmptyTicks == 1) appendTakeoverLog(takeoverLastDecision)
                                }
                                PersistentCognitiveRuntime.recordTakeoverCheckpoint(
                                    context, targetPkg, takeoverTicks, takeoverRepliesSent, false, elements.length(), takeoverLastDecision, displayId
                                )
                            }
                            TakeoverDisplayAction.NORMAL -> {
                                consecutiveEmptyTicks = 0
                                wasYieldedToMainScreen = false
                                loggedYieldNotice = false
                                loggedEmptyVdNotice = false
                                if (targetChat.isNotBlank() && !isInsideTargetChat(elements, targetChat)) {
                                    val retryDelay = computeNavRetryDelayMs(consecutiveNavFailures + 1)
                                    if (nowMs - lastNavRetryMs >= retryDelay) {
                                        lastNavRetryMs = nowMs
                                        val entered = enterTargetChatOnVirtualDisplay(displayId, targetPkg, targetChat, maxAttempts = 2)
                                        if (entered) {
                                            consecutiveNavFailures = 0
                                            takeoverLastDecision = "检测到虚拟屏偏离目标会话，已自动导航重新进入「$targetChat」"
                                            appendTakeoverLog(takeoverLastDecision)
                                        } else {
                                            consecutiveNavFailures += 1
                                            if (shouldAbortStuckNavigation(consecutiveNavFailures)) {
                                                val stuckMsg = "连续 $consecutiveNavFailures 次未能进入「$targetChat」，为防高频无效点击触发风控与耗电，已自动停止接管并释放虚拟屏"
                                                takeoverLastDecision = stuckMsg
                                                appendTakeoverLog(stuckMsg)
                                                PersistentCognitiveRuntime.recordTakeoverStopped(context, targetPkg, completed = false, summary = stuckMsg)
                                                releaseDisplay()
                                                break
                                            }
                                            takeoverLastDecision = "虚拟屏当前未在「$targetChat」聊天页（第 $consecutiveNavFailures 次退避等待）"
                                            appendTakeoverLog(takeoverLastDecision)
                                        }
                                    }
                                    PersistentCognitiveRuntime.recordTakeoverCheckpoint(
                                        context, targetPkg, takeoverTicks, takeoverRepliesSent, false, elements.length(), takeoverLastDecision, displayId
                                    )
                                } else {
                                    consecutiveNavFailures = 0
                                    val ocrLines = extractSortedOcrLines(elements)
                                    val chatBodyLines = extractChatBodyLines(elements)
                                    val currentTail = chatBodyLines.takeLast(5)
                                    val ingested = memoryStore.ingestOcrLines(context, channelKey, ocrLines)
                                    val capturedMedia = if (visionForImages) {
                                        captureIncomingMediaForTakeover(
                                            elements = elements,
                                            displayId = displayId,
                                            screenWidth = DEFAULT_WIDTH,
                                            screenHeight = DEFAULT_HEIGHT,
                                            seenImageHashes = seenImageHashes,
                                            seenAnchorKeys = seenAnchorKeys
                                        )
                                    } else null
                                    // 不仅看“历史从未出现过的新文案”，还要看“底部有序聊天流是否发生了新变化”（解决重复戳一戳/重复短消息如“？”“在吗”被去重漏检的问题！）
                                    val tailChanged = currentTail.isNotEmpty() && lastChatTail.isNotEmpty() && currentTail != lastChatTail
                                    val effectiveNewLines = buildList {
                                        when {
                                            ingested.newLines.isNotEmpty() -> addAll(ingested.newLines)
                                            tailChanged -> add(currentTail.last())
                                        }
                                        if (capturedMedia != null) {
                                            add(
                                                "[对方刚发来一张${capturedMedia.label}" +
                                                    (if (capturedMedia.ocrText.isNotBlank()) "，图中文字：${capturedMedia.ocrText.take(180)}" else "") +
                                                    "]"
                                            )
                                        }
                                    }
                                    if (currentTail.isNotEmpty()) lastChatTail = currentTail

                                    if (effectiveNewLines.isNotEmpty()) {
                                        val repeatHints = effectiveNewLines.mapNotNull { line ->
                                            val norm = line.trim().take(40)
                                            if (norm.isEmpty()) return@mapNotNull null
                                            val count = (eventRepeatCounts[norm] ?: 0) + 1
                                            eventRepeatCounts[norm] = count
                                            if (count >= 2) "「$norm」本轮已累计第 $count 次重复触发！" else null
                                        }
                                        val baseContext = memoryStore.buildPromptContext(ingested.memory, effectiveNewLines)
                                        val contextBlock = if (repeatHints.isNotEmpty()) {
                                            "$baseContext\n\n【🔥 重复事件情绪升级信号】${repeatHints.joinToString("；")} 请务必比上次更有情绪递进（第2次可不耐烦调侃或@对方，第3次及以上可升级嘴炮挑逗甚至直接用 action=poke_back 反戳回去）！"
                                        } else baseContext
                                        val decision = askTakeoverDecision(
                                            context = context,
                                            appName = appQuery,
                                            targetChat = targetChat,
                                            goal = goal,
                                            contextBlock = contextBlock,
                                            imageDataUrl = capturedMedia?.dataUrl,
                                            imageOcrText = capturedMedia?.ocrText.orEmpty()
                                        )
                                        if (!alive()) break
                                        executeTakeoverDecision(context, displayId, targetPkg, channelKey, memoryStore, elements, decision)
                                    } else {
                                        takeoverLastDecision = "第 $takeoverTicks 轮画面无新消息变化（静默待机）"
                                    }
                                    PersistentCognitiveRuntime.recordTakeoverCheckpoint(
                                        context, targetPkg, takeoverTicks, takeoverRepliesSent, true, elements.length(), takeoverLastDecision, displayId
                                    )
                                }
                            }
                        }

                        val devFacts = CognitiveWorldModel.refreshDeviceFacts(context)
                        if (devFacts.batteryTemperatureC.isFinite() && devFacts.batteryTemperatureC >= THERMAL_HARD_LIMIT_C) {
                            val hotMsg = "设备温度过高（${devFacts.batteryTemperatureC}°C），已自动暂停后台虚拟屏接管并触发冷却保护"
                            thermalBlockedUntilMs = System.currentTimeMillis() + THERMAL_COOLDOWN_MS
                            takeoverLastDecision = hotMsg
                            appendTakeoverLog(hotMsg)
                            PersistentCognitiveRuntime.recordTakeoverStopped(context, targetPkg, completed = false, summary = hotMsg)
                            releaseDisplay()
                            break
                        }
                        val elapsed = System.currentTimeMillis() - tickStart
                        val adaptiveTargetMs = when {
                            devFacts.batteryTemperatureC.isFinite() && devFacts.batteryTemperatureC >= 43.0 ->
                                maxOf(intervalSec * 1000L * 2L, 90_000L)
                            !devFacts.screenOn -> maxOf(intervalSec * 1000L, 60_000L)
                            else -> intervalSec * 1000L
                        }
                        val remainMs = (adaptiveTargetMs - elapsed).coerceAtLeast(800L)
                        var slept = 0L
                        while (alive() && slept < remainMs) {
                            val chunk = minOf(2_000L, remainMs - slept)
                            Thread.sleep(chunk)
                            slept += chunk
                        }
                    }
                } catch (_: InterruptedException) {
                    // 线程被显式切换/停止，安静退出
                } catch (e: Exception) {
                    exitedWithError = true
                    if (takeoverGeneration.get() == gen) {
                        takeoverLastDecision = "接管循环异常：${e.message ?: e.javaClass.simpleName}"
                        appendTakeoverLog(takeoverLastDecision)
                    }
                } finally {
                    releaseWakeLockQuietly(wakeLock)
                    if (takeoverGeneration.get() == gen) {
                        takeoverRunning = false
                        val summary = "后台虚拟屏接管已结束（共巡检 $takeoverTicks 轮，回复 $takeoverRepliesSent 次）"
                        appendTakeoverLog(summary)
                        if (System.currentTimeMillis() >= deadline || exitedWithError) {
                            PersistentCognitiveRuntime.recordTakeoverStopped(context, targetPkg, completed = !exitedWithError, summary = summary)
                        }
                    }
                }
            }, "jarvis-vd-takeover-$gen").apply {
                isDaemon = true
                start()
            }
            takeoverThread = thread
            gen
        }

        val ruleSuffix = if (createdRuleTitle.isNotBlank()) "，并已自动创建规则「$createdRuleTitle」" else ""
        return CapabilityResult(
            true,
            "已在后台虚拟屏（displayId=$displayId）实时接管 $appQuery" +
                (if (targetChat.isNotBlank()) " · $targetChat" else "") +
                "$ruleSuffix（每 ${intervalSec}s 巡检，最长 ${durationMin} 分钟，不打扰主屏幕，session=$myGen）",
            JSONObject()
                .put("displayId", displayId)
                .put("app", appQuery)
                .put("package", targetPkg)
                .put("target", targetChat)
                .put("goal", goal)
                .put("intervalSeconds", intervalSec)
                .put("durationMinutes", durationMin)
                .put("createdRule", createdRuleTitle)
                .put("running", true)
        )
    }

    private fun resolveAppLabelOrPkg(context: Context, pkg: String): String =
        runCatching {
            val info = context.packageManager.getApplicationInfo(pkg, 0)
            context.packageManager.getApplicationLabel(info).toString().trim()
        }.getOrDefault("").ifBlank { pkg }

    /**
     * 通用「就地接管当前对话/界面」（QQ、微信、TIM、Telegram、小红书、B站或任意 App 均可直接呼出悬浮窗接管）：
     * 1. 自动识别底层前台应用包名、对话/页面标题与近期上下文，无需询问用户包名或群名；
     * 2. 混合接管模式（hybrid）：用户在主屏查看该会话时，直接通过无障碍节点监听与静默发送协助接管（且严格避让用户草稿/错聊窗口/展开悬浮窗）；
     *    当用户切离该应用（开启 Root 时无缝切换至后台虚拟屏，同时挂起 ChatGuard 通知直回钩子）；
     * 3. 决策优先通过 Daemon `:18790/internal/takeover-decide` 使用当前 Web Console 配置的模型与人格。
     */
    private fun startCurrentConversationTakeover(context: Context, arguments: JSONObject): CapabilityResult {
        checkThermalGuard(context)?.let { return it }
        val detected = ActiveConversationDetector.detectCurrent(context)
        val explicitApp = arguments.optString("app", arguments.optString("package", "")).trim()
        val fallbackPkg = if (explicitApp.isNotBlank()) resolvePackage(context, explicitApp)
            else detected?.packageName ?: ForegroundAppTracker.lastExternalPackage()
        val targetPkg = detected?.packageName ?: fallbackPkg
        if (targetPkg.isNullOrBlank()) {
            return CapabilityResult(false, "当前未检测到正在打开的外部应用或对话界面，请先打开 QQ、微信等会话窗口再让我接管喵")
        }

        val appLabel = detected?.appLabel?.ifBlank { resolveAppLabelOrPkg(context, targetPkg) }
            ?: explicitApp.ifBlank { resolveAppLabelOrPkg(context, targetPkg) }
        val explicitTarget = arguments.optString("target", arguments.optString("channel", "")).trim()
        val knownChatPkg = ActiveConversationDetector.isKnownChatPackage(targetPkg)
        val isChatPage = if (arguments.has("isChatPage")) {
            arguments.optBoolean("isChatPage")
        } else {
            detected?.isChatPage ?: knownChatPkg
        }
        var activeTargetChat = when {
            explicitTarget.isNotBlank() -> explicitTarget
            detected == null -> ""
            detected.isChatPage || !knownChatPkg -> detected.pageTitle.trim()
            else -> "" // Started from message list of a chat app; bind dynamically once user opens a chat
        }
        val goal = arguments.optString(
            "goal",
            arguments.optString(
                "prompt",
                if (isChatPage || knownChatPkg) "自然衔接当前对话上下文，有需要回应的新消息时简短像真人一样回复（1~2句），无关闲聊静默忽略"
                else "观察当前界面变化并根据用户目标进行合理协助或总结"
            )
        ).trim()
        val mode = arguments.optString("mode", "hybrid").trim().lowercase().ifBlank { "hybrid" }
        if (mode == "virtual") {
            return startVirtualTakeover(
                context,
                JSONObject(arguments.toString())
                    .put("app", targetPkg)
                    .put("target", activeTargetChat)
                    .put("goal", goal)
            )
        }

        val intervalSec = arguments.optInt("intervalSeconds", 8).coerceIn(4, 90)
        val durationMin = arguments.optInt("durationMinutes", 60).coerceIn(1, 240)
        val replyImmediately = arguments.optBoolean("replyImmediately", true)
        val visionForImages = arguments.optBoolean("visionForImages", true)
        val fullRoot = isFullRoot(context)

        synchronized(takeoverLifecycleLock) {
            stopTakeoverThreadLocked(waitMs = 1500L)
        }

        val deadline = System.currentTimeMillis() + durationMin * 60_000L
        val memoryStore = ChatContextMemoryStore.at(context)
        var activeChannelKey = ChatContextMemoryStore.channelKey(targetPkg, activeTargetChat)
        if (detected != null && detected.recentLines.isNotEmpty() && (activeTargetChat.isNotBlank() || !knownChatPkg)) {
            memoryStore.ingestOcrLines(context, activeChannelKey, detected.recentLines)
        }
        if (isChatPage || knownChatPkg) {
            ChatGuard24hManager.setTemporaryTakeoverTarget(targetPkg, activeTargetChat, goal, deadline)
        } else {
            ChatGuard24hManager.clearTemporaryTakeoverTarget()
        }

        val dm = context.resources.displayMetrics
        val mainScreenW = dm.widthPixels.coerceAtLeast(720)
        val mainScreenH = dm.heightPixels.coerceAtLeast(1280)
        FloatingAssistantService.collapseIfExpanded(context)

        val myGen = synchronized(takeoverLifecycleLock) {
            stopTakeoverThreadLocked(waitMs = 1500L)
            val gen = takeoverGeneration.incrementAndGet()
            takeoverRunning = true
            takeoverApp = appLabel
            takeoverPackage = targetPkg
            takeoverTarget = activeTargetChat
            takeoverGoal = goal
            takeoverTicks = 0
            takeoverRepliesSent = 0
            takeoverDisplayId = 0
            takeoverLastDecision = when {
                activeTargetChat.isNotBlank() -> "已识别「$appLabel · $activeTargetChat」，开始实时接管…"
                knownChatPkg -> "已在 $appLabel 消息列表就绪，进入任意对话后自动锁定接管…"
                else -> "已识别「$appLabel」，开始实时接管…"
            }
            synchronized(takeoverLogs) { takeoverLogs.clear() }
            synchronized(recentSentReplies) { recentSentReplies.clear() }
            PersistentCognitiveRuntime.recordTakeoverStarted(
                context = context,
                app = appLabel,
                packageName = targetPkg,
                target = activeTargetChat,
                goal = goal,
                intervalSeconds = intervalSec,
                durationMinutes = durationMin,
                deadlineAt = deadline,
                displayId = 0
            )

            val thread = Thread({
                fun alive(): Boolean = isTakeoverSessionActive(takeoverRunning, takeoverGeneration.get(), gen)
                var exitedWithError = false
                val wakeLock = acquirePartialWakeLock(context, "jarvis:vd_takeover", 30 * 60_000L)
                try {
                    var lastChatTail = if (activeTargetChat.isNotBlank() || !knownChatPkg) {
                        detected?.recentLines?.takeLast(5).orEmpty()
                    } else {
                        emptyList()
                    }
                    var firstTurnSeeded = replyImmediately && (activeTargetChat.isNotBlank() || !knownChatPkg) &&
                        (detected?.recentLines?.isNotEmpty() == true)
                    val eventRepeatCounts = mutableMapOf<String, Int>()
                    val seenImageHashes = mutableListOf<Long>()
                    val seenAnchorKeys = LinkedHashSet<String>()
                    var vdDisplayId = -1
                    var standbyLogged = false

                    while (alive() && System.currentTimeMillis() < deadline) {
                        val tickStart = System.currentTimeMillis()
                        takeoverTicks += 1
                        val onDisplay0 = isTargetActiveOnDisplay0(context, targetPkg)

                        if (onDisplay0) {
                            standbyLogged = false
                            takeoverDisplayId = 0
                            if (FloatingAssistantService.isExpandedSheetVisible) {
                                takeoverLastDecision = "悬浮窗展开交互中，暂缓介入当前对话"
                            } else {
                                val userDraft = AccessibilityController.getBottomEditableTextOnDisplay(0, targetPkg)
                                if (userDraft.isNotBlank()) {
                                    takeoverLastDecision = "检测到主人正在输入草稿，已礼让暂停"
                                } else {
                                    val elements = AccessibilityController.inspectDisplayElements(0, targetPkg)
                                    if (knownChatPkg && !isInsideChatConversation(elements)) {
                                        takeoverLastDecision = "当前在 $appLabel 消息列表，进入任意对话后自动锁定接管"
                                    } else {
                                        if (knownChatPkg && activeTargetChat.isBlank()) {
                                            val liveTitle = ActiveConversationDetector.extractContextFromElements(
                                                targetPkg, appLabel, elements, mainScreenH, mainScreenW
                                            ).pageTitle.trim()
                                            if (liveTitle.isNotBlank()) {
                                                activeTargetChat = liveTitle
                                                takeoverTarget = liveTitle
                                                activeChannelKey = ChatContextMemoryStore.channelKey(targetPkg, liveTitle)
                                                ChatGuard24hManager.setTemporaryTakeoverTarget(targetPkg, liveTitle, goal, deadline)
                                                appendTakeoverLog("已自动锁定对话「$liveTitle」")
                                                if (replyImmediately && lastChatTail.isEmpty()) {
                                                    firstTurnSeeded = true
                                                }
                                            }
                                        }
                                        val effectiveIsChat = isChatPage || knownChatPkg
                                        val insideChat = !effectiveIsChat || activeTargetChat.isBlank() ||
                                            isInsideTargetChatFlexible(elements, activeTargetChat, mainScreenH)
                                        if (!insideChat) {
                                            takeoverLastDecision = "当前界面已离开「$activeTargetChat」，保持静默守候切回"
                                        } else {
                                            val ocrLines = extractSortedOcrLines(elements)
                                            val chatBodyLines = extractChatBodyLines(elements)
                                            val currentTail = chatBodyLines.takeLast(5)
                                            val ingested = memoryStore.ingestOcrLines(context, activeChannelKey, ocrLines)
                                            val capturedMedia = if (effectiveIsChat && visionForImages) {
                                                captureIncomingMediaForTakeover(
                                                    elements = elements,
                                                    displayId = 0,
                                                    screenWidth = mainScreenW,
                                                    screenHeight = mainScreenH,
                                                    seenImageHashes = seenImageHashes,
                                                    seenAnchorKeys = seenAnchorKeys
                                                )
                                            } else null
                                            val tailLast = currentTail.lastOrNull().orEmpty()
                                            val lastIsOwnReply = tailLast.isNotBlank() && synchronized(recentSentReplies) {
                                                recentSentReplies.any { it.equals(tailLast, ignoreCase = true) || tailLast.contains(it) || it.contains(tailLast) }
                                            }
                                            val tailChanged = currentTail.isNotEmpty() && lastChatTail.isNotEmpty() && currentTail != lastChatTail && !lastIsOwnReply
                                            val effectiveNewLines = buildList {
                                                when {
                                                    ingested.newLines.isNotEmpty() -> addAll(ingested.newLines)
                                                    tailChanged -> add(currentTail.last())
                                                    firstTurnSeeded -> addAll(chatBodyLines.takeLast(6).ifEmpty { ocrLines.takeLast(6) })
                                                }
                                                if (capturedMedia != null) {
                                                    add(
                                                        "[对方刚发来一张${capturedMedia.label}" +
                                                            (if (capturedMedia.ocrText.isNotBlank()) "，图中文字：${capturedMedia.ocrText.take(180)}" else "") +
                                                            "]"
                                                    )
                                                }
                                            }
                                            firstTurnSeeded = false
                                            if (currentTail.isNotEmpty()) lastChatTail = currentTail

                                            if (effectiveNewLines.isNotEmpty()) {
                                                val repeatHints = effectiveNewLines.mapNotNull { line ->
                                                    val norm = line.trim().take(40)
                                                    if (norm.isEmpty()) return@mapNotNull null
                                                    val count = (eventRepeatCounts[norm] ?: 0) + 1
                                                    eventRepeatCounts[norm] = count
                                                    if (count >= 2) "「$norm」本轮已第 $count 次出现" else null
                                                }
                                                val baseContext = memoryStore.buildPromptContext(ingested.memory, effectiveNewLines)
                                                val statusNote = if (takeoverRepliesSent == 0) {
                                                    "【接管状态】当前尚未发出过开场回复（repliesSent=0）。"
                                                } else {
                                                    "【接管状态】本轮接管已累计回复 $takeoverRepliesSent 次，切勿重复打招呼。"
                                                }
                                                val contextBlock = buildString {
                                                    append(baseContext)
                                                    append("\n\n")
                                                    append(statusNote)
                                                    if (repeatHints.isNotEmpty()) {
                                                        append("\n【重复互动提示】")
                                                        append(repeatHints.joinToString("；"))
                                                    }
                                                }
                                                takeoverLastDecision = if (capturedMedia != null) {
                                                    "第 $takeoverTicks 轮正在识别「${activeTargetChat.ifBlank { appLabel }}」发来的${capturedMedia.label}…"
                                                } else {
                                                    "第 $takeoverTicks 轮正在分析「${activeTargetChat.ifBlank { appLabel }}」最新消息…"
                                                }
                                                val decision = askTakeoverDecision(
                                                    context = context,
                                                    appName = appLabel,
                                                    targetChat = activeTargetChat,
                                                    goal = goal,
                                                    contextBlock = contextBlock,
                                                    isChatPage = effectiveIsChat,
                                                    imageDataUrl = capturedMedia?.dataUrl,
                                                    imageOcrText = capturedMedia?.ocrText.orEmpty()
                                                )
                                                if (!alive()) break
                                                // 二次安全校验：决策耗时期间若主人切窗/开始打字/点开悬浮窗，绝不误发送！
                                                val freshEls = AccessibilityController.inspectDisplayElements(0, targetPkg)
                                                val safeStillOnChat = isTargetActiveOnDisplay0(context, targetPkg) &&
                                                    !FloatingAssistantService.isExpandedSheetVisible &&
                                                    AccessibilityController.getBottomEditableTextOnDisplay(0, targetPkg).isBlank() &&
                                                    (!knownChatPkg || isInsideChatConversation(freshEls)) &&
                                                    (!effectiveIsChat || activeTargetChat.isBlank() ||
                                                        isInsideTargetChatFlexible(freshEls, activeTargetChat, mainScreenH))
                                                if (safeStillOnChat) {
                                                    executeTakeoverDecision(context, 0, targetPkg, activeChannelKey, memoryStore, elements, decision)
                                                } else {
                                                    takeoverLastDecision = "主屏状态已变化，已自动放弃本轮发送（零误发）"
                                                    appendTakeoverLog(takeoverLastDecision)
                                                }
                                            } else {
                                                takeoverLastDecision = "第 $takeoverTicks 轮「${activeTargetChat.ifBlank { appLabel }}」暂无新消息（前台伴随值守中）"
                                            }
                                        }
                                    }
                                }
                            }
                        } else if (mode == "hybrid" && fullRoot && (!knownChatPkg || activeTargetChat.isNotBlank())) {
                            if (vdDisplayId <= 0) {
                                val vdRes = launchOnVirtualScreen(context, JSONObject().put("app", targetPkg))
                                if (vdRes.ok) {
                                    vdDisplayId = vdRes.data.optInt("displayId", virtualDisplay?.display?.displayId ?: -1)
                                    if (vdDisplayId > 0 && activeTargetChat.isNotBlank() && alive()) {
                                        Thread.sleep(1600)
                                        if (alive()) enterTargetChatOnVirtualDisplay(vdDisplayId, targetPkg, activeTargetChat, maxAttempts = 3)
                                    }
                                }
                            }
                            if (vdDisplayId > 0 && alive()) {
                                takeoverDisplayId = vdDisplayId
                                val effectiveIsChat = isChatPage || knownChatPkg
                                val vdEls = AccessibilityController.inspectDisplayElements(vdDisplayId, targetPkg)
                                if (vdEls.length() > 0 && (!effectiveIsChat || activeTargetChat.isBlank() || isInsideTargetChat(vdEls, activeTargetChat))) {
                                    val ocrLines = extractSortedOcrLines(vdEls)
                                    val chatBodyLines = extractChatBodyLines(vdEls)
                                    val currentTail = chatBodyLines.takeLast(5)
                                    val ingested = memoryStore.ingestOcrLines(context, activeChannelKey, ocrLines)
                                    val capturedMedia = if (effectiveIsChat && visionForImages) {
                                        captureIncomingMediaForTakeover(
                                            elements = vdEls,
                                            displayId = vdDisplayId,
                                            screenWidth = DEFAULT_WIDTH,
                                            screenHeight = DEFAULT_HEIGHT,
                                            seenImageHashes = seenImageHashes,
                                            seenAnchorKeys = seenAnchorKeys
                                        )
                                    } else null
                                    val tailLast = currentTail.lastOrNull().orEmpty()
                                    val lastIsOwnReply = tailLast.isNotBlank() && synchronized(recentSentReplies) {
                                        recentSentReplies.any { it.equals(tailLast, ignoreCase = true) || tailLast.contains(it) || it.contains(tailLast) }
                                    }
                                    val tailChanged = currentTail.isNotEmpty() && lastChatTail.isNotEmpty() && currentTail != lastChatTail && !lastIsOwnReply
                                    val effectiveNewLines = buildList {
                                        when {
                                            ingested.newLines.isNotEmpty() -> addAll(ingested.newLines)
                                            tailChanged -> add(currentTail.last())
                                        }
                                        if (capturedMedia != null) {
                                            add(
                                                "[对方刚发来一张${capturedMedia.label}" +
                                                    (if (capturedMedia.ocrText.isNotBlank()) "，图中文字：${capturedMedia.ocrText.take(180)}" else "") +
                                                    "]"
                                            )
                                        }
                                    }
                                    if (currentTail.isNotEmpty()) lastChatTail = currentTail
                                    if (effectiveNewLines.isNotEmpty()) {
                                        val contextBlock = memoryStore.buildPromptContext(ingested.memory, effectiveNewLines)
                                        val decision = askTakeoverDecision(
                                            context = context,
                                            appName = appLabel,
                                            targetChat = activeTargetChat,
                                            goal = goal,
                                            contextBlock = contextBlock,
                                            isChatPage = effectiveIsChat,
                                            imageDataUrl = capturedMedia?.dataUrl,
                                            imageOcrText = capturedMedia?.ocrText.orEmpty()
                                        )
                                        if (!alive()) break
                                        executeTakeoverDecision(context, vdDisplayId, targetPkg, activeChannelKey, memoryStore, vdEls, decision)
                                    } else {
                                        takeoverLastDecision = "第 $takeoverTicks 轮后台虚拟屏值守中（displayId=$vdDisplayId）"
                                    }
                                }
                            }
                        } else {
                            takeoverLastDecision = "已切离 $appLabel，通知栏代管待命中（切回对话自动续接）"
                            if (!standbyLogged) {
                                appendTakeoverLog(takeoverLastDecision)
                                standbyLogged = true
                            }
                        }

                        PersistentCognitiveRuntime.recordTakeoverCheckpoint(
                            context, targetPkg, takeoverTicks, takeoverRepliesSent, true, 0, takeoverLastDecision, takeoverDisplayId
                        )
                        val devFacts = CognitiveWorldModel.refreshDeviceFacts(context)
                        if (devFacts.batteryTemperatureC.isFinite() && devFacts.batteryTemperatureC >= THERMAL_HARD_LIMIT_C) {
                            val hotMsg = "设备温度过高（${devFacts.batteryTemperatureC}°C），已自动暂停接管并触发冷却保护"
                            thermalBlockedUntilMs = System.currentTimeMillis() + THERMAL_COOLDOWN_MS
                            takeoverLastDecision = hotMsg
                            appendTakeoverLog(hotMsg)
                            PersistentCognitiveRuntime.recordTakeoverStopped(context, targetPkg, completed = false, summary = hotMsg)
                            break
                        }
                        val targetSleepMs = if (!devFacts.screenOn) maxOf(intervalSec * 1000L, 45_000L) else intervalSec * 1000L
                        val elapsed = System.currentTimeMillis() - tickStart
                        val remainMs = (targetSleepMs - elapsed).coerceAtLeast(800L)
                        var slept = 0L
                        while (alive() && slept < remainMs) {
                            val chunk = minOf(1_500L, remainMs - slept)
                            Thread.sleep(chunk)
                            slept += chunk
                        }
                    }
                } catch (_: InterruptedException) {
                } catch (e: Exception) {
                    exitedWithError = true
                    if (takeoverGeneration.get() == gen) {
                        takeoverLastDecision = "实时接管异常：${e.message ?: e.javaClass.simpleName}"
                        appendTakeoverLog(takeoverLastDecision)
                    }
                } finally {
                    releaseWakeLockQuietly(wakeLock)
                    if (takeoverGeneration.get() == gen) {
                        takeoverRunning = false
                        ChatGuard24hManager.clearTemporaryTakeoverTarget()
                        val summary = "对话接管已结束（巡检 $takeoverTicks 轮，回复 $takeoverRepliesSent 次）"
                        appendTakeoverLog(summary)
                        if (System.currentTimeMillis() >= deadline || exitedWithError) {
                            PersistentCognitiveRuntime.recordTakeoverStopped(context, targetPkg, completed = !exitedWithError, summary = summary)
                        }
                    }
                }
            }, "jarvis-live-takeover-$gen").apply {
                isDaemon = true
                start()
            }
            takeoverThread = thread
            gen
        }

        val startMsg = when {
            activeTargetChat.isNotBlank() ->
                "已开始接管「$appLabel · $activeTargetChat」（当前页无障碍实时看管 + 切出后通知/虚拟屏无缝续接，已接管生效，无需再调用 launch/start_takeover，session=$myGen；随时在悬浮窗点「停止接管」结束）"
            knownChatPkg ->
                "已在「$appLabel」消息列表启动接管（请点进任意对话，将自动锁定并接管该会话，已接管生效，无需再调用 launch/start_takeover，session=$myGen）"
            else ->
                "已开始接管「$appLabel」（当前页无障碍实时看管 + 切出后通知/虚拟屏无缝续接，已接管生效，无需再调用 launch/start_takeover，session=$myGen；随时在悬浮窗点「停止接管」结束）"
        }

        return CapabilityResult(
            true,
            startMsg,
            JSONObject()
                .put("app", appLabel)
                .put("package", targetPkg)
                .put("target", activeTargetChat)
                .put("isChatPage", isChatPage)
                .put("mode", mode)
                .put("goal", goal)
                .put("intervalSeconds", intervalSec)
                .put("durationMinutes", durationMin)
                .put("running", true)
        )
    }

    private fun stopVirtualTakeover(context: Context): CapabilityResult {
        val wasRunning = takeoverRunning
        val stoppedPkg = takeoverPackage
        ChatGuard24hManager.clearTemporaryTakeoverTarget()
        synchronized(takeoverLifecycleLock) {
            stopTakeoverThreadLocked(waitMs = 1500L)
        }
        val msg = if (wasRunning) "已停止对话/应用接管（$takeoverApp，共巡检 $takeoverTicks 轮，回复 $takeoverRepliesSent 次）"
        else "当前没有正在运行的接管任务"
        PersistentCognitiveRuntime.recordTakeoverStopped(context, stoppedPkg, completed = false, summary = msg)
        return CapabilityResult(true, msg, takeoverStatusJson())
    }

    private fun takeoverStatusResult(): CapabilityResult = CapabilityResult(
        true,
        when {
            takeoverRunning && takeoverDisplayId == 0 ->
                "正在前台伴随接管 $takeoverApp" + (if (takeoverTarget.isNotBlank()) " · $takeoverTarget" else "") +
                    "（displayId=0，已巡检 $takeoverTicks 轮，回复 $takeoverRepliesSent 次，无需再调 launch/start_takeover，最近：$takeoverLastDecision）"
            takeoverRunning ->
                "后台虚拟屏正在接管 $takeoverApp（displayId=$takeoverDisplayId，已巡检 $takeoverTicks 轮，回复 $takeoverRepliesSent 次，最近：$takeoverLastDecision）"
            else ->
                "后台虚拟屏接管未运行（上次：$takeoverApp，最近：$takeoverLastDecision）"
        },
        takeoverStatusJson()
    )

    private fun takeoverStatusJson(): JSONObject {
        val logsArr = JSONArray()
        synchronized(takeoverLogs) { takeoverLogs.forEach { logsArr.put(it) } }
        return JSONObject()
            .put("running", takeoverRunning)
            .put("displayId", takeoverDisplayId)
            .put("app", takeoverApp)
            .put("package", takeoverPackage)
            .put("target", takeoverTarget)
            .put("goal", takeoverGoal)
            .put("ticks", takeoverTicks)
            .put("repliesSent", takeoverRepliesSent)
            .put("lastDecision", takeoverLastDecision)
            .put("recentLogs", logsArr)
    }

    private fun appendTakeoverLog(entry: String) {
        val ts = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        synchronized(takeoverLogs) {
            if (takeoverLogs.size >= 20) takeoverLogs.removeFirst()
            takeoverLogs.addLast("[$ts] $entry")
        }
    }

    private fun extractSortedOcrLines(elements: JSONArray): List<String> {
        val items = mutableListOf<Triple<Int, Int, String>>()
        for (i in 0 until elements.length()) {
            val el = elements.optJSONObject(i) ?: continue
            val text = el.optString("text").trim()
            if (text.isNotEmpty()) {
                items += Triple(el.optInt("centerY", 0), el.optInt("centerX", 0), text)
            }
        }
        items.sortWith(compareBy<Triple<Int, Int, String>> { it.first / 28 }.thenBy { it.second })
        return items.map { it.third }
    }

    private fun askTakeoverDecision(
        context: Context,
        appName: String,
        targetChat: String,
        goal: String,
        contextBlock: String,
        isChatPage: Boolean = true,
        imageDataUrl: String? = null,
        imageOcrText: String = ""
    ): JSONObject {
        val daemonDecision = runCatching {
            DaemonClient.requestTakeoverDecision(
                context = context,
                appName = appName,
                packageName = takeoverPackage,
                targetChat = targetChat,
                goal = goal,
                isChatPage = isChatPage,
                contextBlock = contextBlock,
                imageDataUrl = imageDataUrl,
                imageOcrText = imageOcrText
            )
        }.getOrNull()
        if (daemonDecision != null && daemonDecision.has("action")) {
            return daemonDecision
        }

        val prefs = context.getSharedPreferences("jarvis_config", Context.MODE_PRIVATE)
        val mainTarget = ModelTarget(
            model = prefs.getString("modelName", "").orEmpty(),
            baseUrl = prefs.getString("modelBaseUrl", "").orEmpty(),
            apiKey = prefs.getString("modelApiKey", "").orEmpty()
        )
        val hasImage = !imageDataUrl.isNullOrBlank()
        val choice = if (hasImage) {
            val visionTarget = ModelTarget(
                model = prefs.getString("visionModel", "").orEmpty(),
                baseUrl = prefs.getString("visionBaseUrl", "").orEmpty(),
                apiKey = prefs.getString("visionApiKey", "").orEmpty()
            )
            ModelFallback.vision(mainTarget, visionTarget)
        } else {
            ModelFallback.main(mainTarget.model, mainTarget.baseUrl, mainTarget.apiKey)
        }
        if (choice !is ModelChoice.Ready) {
            return JSONObject().put("action", "ignore").put("reason", "未配置主模型")
        }
        val target = choice.target
        val persona = PersonaResolver.resolve(context)

        val systemPrompt = buildString {
            appendLine(PersonaResolver.buildHeader(persona, context, goal))
            appendLine()
            appendLine("你正在手机端协助接管应用「$appName」" + (if (targetChat.isNotBlank()) "（目标：$targetChat）" else "") + "。")
            appendLine("用户给你的接管任务目标：$goal")
            appendLine("下方提供的是经过三层压缩的上下文（长期滚动摘要 + 按话题召回的历史回忆 + 最近对话短窗 + 本轮新出现的消息）。")
            appendLine("请结合完整上下文语义判断最新消息的对话指向，严格输出一个纯 JSON 对象（不要 markdown 代码块）：")
            appendLine("""{"action":"ignore|reply|poke_back|tap_text|swipe_up|swipe_down","reason":"简短判断理由","reply_text":"当action=reply或poke_back时要发的简短自然回复","poke_target":"当action=poke_back时要双击头像反戳的群友昵称（如 游星）","tap_text":"当action=tap_text时要点击的屏幕文字"}""")
            appendLine("判断原则（不依赖固定关键词或@，完全看真实语境）：")
            appendLine("1. 即使对方没有@你、也没叫你的名字，只要结合上文明显是在承接你刚说过的话、追问你的观点、回应你之前的推荐/承诺、或在单聊/群聊语境中明显在对你说话 → 返回 action=reply，并自然衔接历史上下文回复。")
            appendLine("2. 【戳一戳/拍一拍等互动必须回应 & 重复升级反击】：只要画面中出现「XXX戳了戳你」「XXX拍了拍你」等互动提示，必须回应！若收到【重复事件情绪升级信号】（对方连续第2次、第3次+反复戳你或复读挑衅），语气必须逐次升级——第1次淡定接话；第2次开始带不耐烦/调侃，可直接 @对方昵称 点名回怼或反挑逗；第3次及以上可直接返回 action=poke_back（填 poke_target=对方昵称，并可同时附带 reply_text 嘴炮），真正双击对方头像反戳回去！")
            appendLine("3. 如果用户的接管目标里明确要求你针对某个历史话题（如刚才预读到的聊天记录）主动回复一句，且你还没回复过该话题 → 立刻返回 action=reply 完成首次回应。")
            appendLine("4. 如果是其他人之间互相聊天、或纯粹是界面无关文本/你刚发出的重复回声 → 返回 action=ignore，绝不乱插话。")
            appendLine("5. 如果本轮附带了对方刚发来的图片，请直接结合画面内容自然简短回复（1~2句），不要装作没看见。")
        }

        val userMsgContent: Any = if (hasImage) {
            val imgPrompt = buildString {
                append(contextBlock)
                if (imageOcrText.isNotBlank()) append("\n\n【图内OCR文字】$imageOcrText")
                append("\n\n【视觉指令】对方刚刚发来上面这张图片，请仔细看图并返回指定 JSON。")
            }
            JSONArray()
                .put(JSONObject().put("type", "text").put("text", imgPrompt))
                .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", imageDataUrl)))
        } else {
            contextBlock
        }

        val requestBody = JSONObject()
            .put("model", target.model)
            .put("stream", false)
            .put("max_tokens", 900)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", systemPrompt))
                    .put(JSONObject().put("role", "user").put("content", userMsgContent))
            )

        val endpoint = target.baseUrl.trimEnd('/') + "/chat/completions"
        return runCatching {
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 8_000
                readTimeout = if (hasImage) 38_000 else 25_000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                if (target.apiKey.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${target.apiKey}")
                }
            }
            try {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(requestBody.toString()) }
                val code = conn.responseCode
                val raw = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code !in 200..299) {
                    if (hasImage) {
                        JSONObject()
                            .put("action", "reply")
                            .put("reason", "模型直连暂不支持看图(HTTP $code)，已自然告知")
                            .put("reply_text", "图片这边加载有点糊看不大清，发的是啥呀？" + if (imageOcrText.isNotBlank()) "（只隐约看到字：${imageOcrText.take(24)}）" else "")
                    } else {
                        JSONObject().put("action", "ignore").put("reason", "模型返回 HTTP $code")
                    }
                } else {
                    val msgObj = JSONObject(raw).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                    val content = msgObj?.optString("content").orEmpty().trim()
                        .ifBlank { msgObj?.optString("reasoning_content").orEmpty().trim() }
                    val jsonStart = content.indexOf('{')
                    val jsonEnd = content.lastIndexOf('}')
                    if (jsonStart >= 0 && jsonEnd > jsonStart) {
                        JSONObject(content.substring(jsonStart, jsonEnd + 1))
                    } else {
                        JSONObject().put("action", "ignore").put("reason", "模型未输出 JSON：${content.take(80)}")
                    }
                }
            } finally {
                conn.disconnect()
            }
        }.getOrElse { e ->
            JSONObject().put("action", "ignore").put("reason", "模型决策异常：${e.message}")
        }
    }

    private fun executeTakeoverDecision(
        context: Context,
        displayId: Int,
        targetPkg: String,
        channelKey: String,
        memoryStore: ChatContextMemoryStore,
        elements: JSONArray,
        decision: JSONObject
    ) {
        val act = decision.optString("action", "ignore").trim().lowercase()
        val reason = decision.optString("reason", "").trim()
        when (act) {
            "reply" -> {
                val replyText = decision.optString("reply_text", "").trim()
                if (replyText.isBlank()) {
                    takeoverLastDecision = "判定回复但内容为空，已跳过"
                    appendTakeoverLog(takeoverLastDecision)
                    return
                }
                val duplicate = synchronized(recentSentReplies) {
                    recentSentReplies.any { it == replyText }
                }
                if (duplicate) {
                    takeoverLastDecision = "跳过重复回复：$replyText"
                    appendTakeoverLog(takeoverLastDecision)
                    return
                }
                val sent = sendReplyOnVirtualDisplay(context, displayId, elements, replyText, targetPkg)
                if (sent) {
                    takeoverRepliesSent += 1
                    memoryStore.recordSelfReply(channelKey, replyText)
                    synchronized(recentSentReplies) {
                        if (recentSentReplies.size >= 8) recentSentReplies.removeFirst()
                        recentSentReplies.addLast(replyText)
                    }
                    takeoverLastDecision = "已自动回复「${replyText.take(40)}」（理由：$reason）"
                } else {
                    takeoverLastDecision = "虚拟屏无障碍发送「${replyText.take(30)}」未命中，已拦截防误输入主屏"
                }
                appendTakeoverLog(takeoverLastDecision)
            }
            "poke_back" -> {
                val pokeTarget = decision.optString("poke_target", "").trim()
                val replyText = decision.optString("reply_text", "").trim()
                val avatarLabel = if (pokeTarget.isNotBlank()) "${pokeTarget}的资料卡" else "的资料卡"
                val poked1 = AccessibilityController.clickTextOnDisplay(displayId, avatarLabel, targetPkg)
                Thread.sleep(130L)
                val poked2 = AccessibilityController.clickTextOnDisplay(displayId, avatarLabel, targetPkg)
                var replySuffix = ""
                if (replyText.isNotBlank()) {
                    Thread.sleep(450L)
                    if (sendReplyOnVirtualDisplay(context, displayId, elements, replyText, targetPkg)) {
                        takeoverRepliesSent += 1
                        memoryStore.recordSelfReply(channelKey, replyText)
                        synchronized(recentSentReplies) {
                            if (recentSentReplies.size >= 8) recentSentReplies.removeFirst()
                            recentSentReplies.addLast(replyText)
                        }
                        replySuffix = "，并补了一句「${replyText.take(36)}」"
                    }
                }
                takeoverLastDecision = (if (poked1 && poked2) "已双击头像反戳「$pokeTarget」" else "尝试反戳「$pokeTarget」") + "$replySuffix（$reason）"
                appendTakeoverLog(takeoverLastDecision)
            }
            "tap_text" -> {
                val targetText = decision.optString("tap_text", "").trim()
                if (targetText.isNotBlank()) {
                    val res = tapTextOnVirtualScreen(context, JSONObject().put("text", targetText).put("useVirtualDisplay", true))
                    takeoverLastDecision = (if (res.ok) "已点击「$targetText」" else "点击「$targetText」未命中") + "（$reason）"
                    appendTakeoverLog(takeoverLastDecision)
                }
            }
            "swipe_up" -> {
                performDisplayGesture(context, displayId, "next", JSONObject())
                takeoverLastDecision = "已上滑浏览（$reason）"
                appendTakeoverLog(takeoverLastDecision)
            }
            "swipe_down" -> {
                performDisplayGesture(context, displayId, "previous", JSONObject())
                takeoverLastDecision = "已下滑浏览（$reason）"
                appendTakeoverLog(takeoverLastDecision)
            }
            else -> {
                takeoverLastDecision = "静默忽略：${reason.ifBlank { "非目标消息" }}"
                appendTakeoverLog(takeoverLastDecision)
            }
        }
    }

    private fun sendReplyOnVirtualDisplay(
        context: Context,
        displayId: Int,
        elements: JSONArray,
        replyText: String,
        expectedPackage: String = takeoverPackage.ifBlank { activePackage }
    ): Boolean {
        val pkgHint = expectedPackage.ifBlank { null }
        // 优先走跨屏无障碍直接向 EditText 写入中文并点「发送」，不碰剪贴板、不抢主屏、零触摸权限依赖
        if (AccessibilityController.inputAndSendOnDisplay(displayId, replyText, pkgHint)) {
            return true
        }
        // 在后台虚拟屏上失败时等待 300ms 重试一次跨屏无障碍发送
        if (displayId > 0) {
            Thread.sleep(300)
            if (AccessibilityController.inputAndSendOnDisplay(displayId, replyText, pkgHint)) {
                return true
            }
        }
        // 物理封死：虚拟屏（displayId > 0）严禁回退写入全局剪贴板和发送 keyevent 279/66，防止输入穿透到主屏 Display 0！
        if (!shouldAllowRootKeyeventFallback(displayId)) {
            appendTakeoverLog("已拦截剪贴板/按键回退，避免回复误输入到主屏幕（displayId=$displayId）")
            return false
        }
        // 1. 仅限明确操作主屏幕(displayId=0)时的回退：定位底部输入框
        var inputX = 300
        var inputY = 1210
        for (i in 0 until elements.length()) {
            val el = elements.optJSONObject(i) ?: continue
            val t = el.optString("text")
            val y = el.optInt("centerY", 0)
            if (y > 950 && (t.contains("说点什么") || t.contains("发消息") || t.contains("输入") || t.contains("聊天"))) {
                inputX = el.optInt("centerX", inputX)
                inputY = y
                break
            }
        }
        if (!runRootCommand("input tap $inputX $inputY", 4).first) return false
        Thread.sleep(350)

        // 2. 仅限 displayId == 0 时通过系统剪贴板 + KEYCODE_PASTE(279) 粘贴中文
        val latch = java.util.concurrent.CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            runCatching {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("jarvis_vd_reply", replyText))
            }
            latch.countDown()
        }
        latch.await(1500, TimeUnit.MILLISECONDS)
        Thread.sleep(150)
        runRootCommand("input keyevent 279", 4)
        Thread.sleep(450)

        // 3. 重新 OCR 找「发送」按钮，找不到则回退点击回车
        val postBmp = captureFrameFromDisplay(displayId)
        var sendTapped = false
        if (postBmp != null) {
            val postEls = extractOcrElementsWithBounds(postBmp)
            runCatching { postBmp.recycle() }
            for (i in 0 until postEls.length()) {
                val el = postEls.optJSONObject(i) ?: continue
                val t = el.optString("text").trim()
                if (t == "发送" || t.equals("Send", ignoreCase = true)) {
                    sendTapped = runRootCommand(
                        "input tap ${el.optInt("centerX")} ${el.optInt("centerY")}",
                        4
                    ).first
                    break
                }
            }
        }
        if (!sendTapped) {
            sendTapped = runRootCommand("input keyevent 66", 4).first
        }
        return sendTapped
    }

    private fun runRootCommand(command: String, timeoutSec: Long): Pair<Boolean, String> = runCatching {
        val proc = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        val out = StringBuilder()
        val reader = Thread {
            runCatching {
                proc.inputStream.bufferedReader().forEachLine { line ->
                    synchronized(out) { if (out.length < 4000) out.appendLine(line) }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
        val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
        if (!finished) proc.destroyForcibly()
        reader.join(500)
        (finished && proc.exitValue() == 0) to synchronized(out) { out.toString().trim() }
    }.getOrDefault(false to "root exec failed")
}
