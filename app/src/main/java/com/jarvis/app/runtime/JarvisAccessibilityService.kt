package com.jarvis.app.runtime

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal data class OcrLineBox(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
)

internal object MlKitSupport {
    @Volatile private var initialized = false
    @Volatile private var chineseClient: TextRecognizer? = null

    fun ensureInitialized(context: Context?) {
        if (initialized || context == null) return
        synchronized(this) {
            if (!initialized) {
                try {
                    com.google.mlkit.common.MlKit.initialize(context.applicationContext)
                    initialized = true
                } catch (_: IllegalStateException) {
                    initialized = true
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun chineseRecognizer(context: Context? = null): TextRecognizer {
        ensureInitialized(context)
        return chineseClient ?: synchronized(this) {
            chineseClient ?: TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()).also {
                chineseClient = it
            }
        }
    }
}

object AccessibilityController {
    @Volatile var service: JarvisAccessibilityService? = null

    private fun resolveForegroundAppRoot(current: JarvisAccessibilityService): AccessibilityNodeInfo? {
        val active = current.rootInActiveWindow
        if (active == null) return rootForDisplay(0)
        val isOverlay = runCatching {
            active.window?.let { it.type != AccessibilityWindowInfo.TYPE_APPLICATION } ?: false
        }.getOrDefault(false)
        return if (isOverlay) rootForDisplay(0) ?: active else active
    }

    fun inspect(): JSONObject {
        val current = service ?: return JSONObject().put("active", false)
        val root = resolveForegroundAppRoot(current)
        val bounds = Rect().also { root?.getBoundsInScreen(it) }
        val orientation = if (bounds.width() > bounds.height()) "landscape" else "portrait"
        val result = JSONObject().put("active", true)
            .put("package", root?.packageName ?: JSONObject.NULL)
            .put("orientation", orientation)
            .put("bounds", JSONObject().put("left", bounds.left).put("top", bounds.top)
                .put("right", bounds.right).put("bottom", bounds.bottom))
            .put("nodes", root?.let { collect(it, bounds) } ?: JSONArray())
        return result.put("fingerprint", OperationMemory.fingerprint(result))
    }

    /**
     * 跨屏幕读取指定 displayId（含后台 VirtualDisplay）的实时无障碍节点树。
     * Android 11+ 通过 windowsOnAllDisplays 直接拿到后台虚拟屏上第三方 App 的完整文字、气泡与控件，
     * 完美绕过 Android 14+ 非信任虚拟屏 ImageReader 黑屏限制，且零 OCR 误差。
     */
    fun rootForDisplay(displayId: Int, expectedPackage: String? = null): AccessibilityNodeInfo? {
        val current = service ?: return null
        val pkgNeedle = expectedPackage?.trim().orEmpty()
        if (displayId <= 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val windows = runCatching { current.windowsOnAllDisplays.get(0) }.getOrNull()
            if (!windows.isNullOrEmpty()) {
                val appWin = windows.filter { win ->
                    val r = win.root ?: return@filter false
                    win.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION &&
                        (pkgNeedle.isEmpty() || r.packageName?.toString().equals(pkgNeedle, ignoreCase = true))
                }.maxByOrNull { win ->
                    (if (win.isFocused || win.isActive) 10_000 else 0) + win.layer * 10 + (win.root?.childCount ?: 0)
                }
                if (appWin?.root != null) return appWin.root
                if (pkgNeedle.isNotEmpty()) return null
            }
        }
        if (displayId <= 0) {
            val root = current.rootInActiveWindow ?: return null
            if (pkgNeedle.isNotEmpty() && !root.packageName?.toString().equals(pkgNeedle, ignoreCase = true)) {
                return null
            }
            return root
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val windows = runCatching { current.windowsOnAllDisplays.get(displayId) }.getOrNull()
            if (!windows.isNullOrEmpty()) {
                val candidates = windows.filter { win ->
                    val r = win.root ?: return@filter false
                    pkgNeedle.isEmpty() || r.packageName?.toString().equals(pkgNeedle, ignoreCase = true)
                }
                val appWin = candidates.maxByOrNull { win ->
                    val typeBonus = if (win.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) 1000 else 0
                    typeBonus + (win.root?.childCount ?: 0)
                }
                if (appWin?.root != null) return appWin.root
            }
        }
        return null
    }

    fun isPackageVisibleOnDisplay(displayId: Int, packageName: String): Boolean {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return false
        return rootForDisplay(displayId, pkg) != null
    }

    /** 读取指定 displayId 的全部可见文字节点（返回与 VirtualDisplayController OCR 兼容的 elements 数组）。 */
    fun inspectDisplayElements(displayId: Int, expectedPackage: String? = null): JSONArray {
        val root = rootForDisplay(displayId, expectedPackage) ?: return JSONArray()
        val out = JSONArray()
        fun appendNode(node: AccessibilityNodeInfo, label: String, r: Rect) {
            out.put(
                JSONObject()
                    .put("text", label)
                    .put("centerX", r.centerX())
                    .put("centerY", r.centerY())
                    .put("left", r.left)
                    .put("top", r.top)
                    .put("right", r.right)
                    .put("bottom", r.bottom)
                    .put("clickable", node.isClickable)
                    .put("editable", node.isEditable)
            )
        }
        fun visit(node: AccessibilityNodeInfo, requireVisibleToUser: Boolean, allowViewIdFallback: Boolean) {
            if (out.length() >= 220) return
            val txt = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val resName = if (allowViewIdFallback && txt.isEmpty() && desc.isEmpty() && (node.isClickable || node.isEditable)) {
                node.viewIdResourceName?.substringAfterLast('/')?.trim().orEmpty()
            } else ""
            val label = txt.ifBlank { desc }.ifBlank { resName }
            if (label.isNotEmpty() || node.isEditable) {
                val r = Rect()
                node.getBoundsInScreen(r)
                val visibleOk = if (requireVisibleToUser) node.isVisibleToUser else (!r.isEmpty && r.width() > 0 && r.height() > 0)
                if (visibleOk) {
                    appendNode(node, label, r)
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { visit(it, requireVisibleToUser, allowViewIdFallback) }
            }
        }
        visit(root, requireVisibleToUser = true, allowViewIdFallback = false)
        if (out.length() == 0 && displayId > 0) {
            visit(root, requireVisibleToUser = false, allowViewIdFallback = false)
        }
        if (out.length() == 0 && displayId > 0) {
            visit(root, requireVisibleToUser = false, allowViewIdFallback = true)
        }
        return out
    }

    private fun normalizeMatchText(raw: String): String {
        val strip = setOf('！', '!', '？', '?', '(', ')', '（', '）', '【', '】', '[', ']', '·', '、', ',', '，', '.', '。')
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            if (!ch.isWhitespace() && ch !in strip) sb.append(ch.lowercaseChar())
        }
        return sb.toString()
    }

    /** 在指定 displayId 上按文字直接触发 ACTION_CLICK（不依赖触摸注入权限，后台虚拟屏同样可用）。 */
    fun clickTextOnDisplay(
        displayId: Int,
        targetText: String,
        expectedPackage: String? = null,
        minY: Int = Int.MIN_VALUE,
        maxY: Int = Int.MAX_VALUE
    ): Boolean {
        val needle = targetText.trim()
        if (needle.isEmpty()) return false
        val root = rootForDisplay(displayId, expectedPackage) ?: return false
        val normNeedle = normalizeMatchText(needle)
        var exactMatch: AccessibilityNodeInfo? = null
        var containsMatch: AccessibilityNodeInfo? = null
        val r = Rect()
        fun visit(node: AccessibilityNodeInfo) {
            if (exactMatch != null) return
            val txt = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            if (node.isVisibleToUser && (txt.isNotEmpty() || desc.isNotEmpty())) {
                node.getBoundsInScreen(r)
                if (r.centerY() in minY..maxY) {
                    if (txt.equals(needle, ignoreCase = true) || desc.equals(needle, ignoreCase = true)) {
                        exactMatch = node
                        return
                    }
                    if (containsMatch == null) {
                        val rawContains = txt.contains(needle, ignoreCase = true) || desc.contains(needle, ignoreCase = true)
                        val normContains = normNeedle.length >= 2 &&
                            (normalizeMatchText(txt).contains(normNeedle) || normalizeMatchText(desc).contains(normNeedle))
                        if (rawContains || normContains) {
                            containsMatch = node
                        }
                    }
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(::visit)
            }
        }
        visit(root)
        val matched = exactMatch ?: containsMatch ?: return false
        var clickable: AccessibilityNodeInfo? = matched
        while (clickable != null && !clickable.isClickable) clickable = clickable.parent
        return (clickable ?: matched).performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    /** 仅通过跨屏无障碍 ACTION_SET_TEXT 向指定 displayId 最底部的可编辑输入框写入文本（避开顶部搜索框，绝不碰剪贴板）。 */
    fun setTextOnDisplay(displayId: Int, text: String, expectedPackage: String? = null): Boolean {
        if (text.isEmpty()) return false
        val root = rootForDisplay(displayId, expectedPackage) ?: return false
        val targetInput = findBottomEditableNode(root) ?: return false
        targetInput.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return targetInput.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /** 读取指定 displayId 最底部可编辑输入框当前的用户草稿文本（用于接管时防止打断用户打字）。 */
    fun getBottomEditableTextOnDisplay(displayId: Int, expectedPackage: String? = null): String {
        val root = rootForDisplay(displayId, expectedPackage) ?: return ""
        val node = findBottomEditableNode(root) ?: return ""
        val txt = node.text?.toString()?.trim().orEmpty()
        if (txt.isEmpty()) return ""
        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) node.hintText?.toString()?.trim().orEmpty() else ""
        if (hint.isNotEmpty() && txt.equals(hint, ignoreCase = true)) return ""
        if (txt in DEFAULT_INPUT_PLACEHOLDERS) return ""
        return txt
    }

    private fun findBottomEditableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestY = Int.MIN_VALUE
        val r = Rect()
        fun visit(node: AccessibilityNodeInfo) {
            if (node.isVisibleToUser && node.isEditable) {
                node.getBoundsInScreen(r)
                val cy = if (r.isEmpty) 0 else r.centerY()
                if (best == null || cy >= bestY) {
                    best = node
                    bestY = cy
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(::visit)
            }
        }
        visit(root)
        return best
    }

    private val DEFAULT_INPUT_PLACEHOLDERS = setOf(
        "发消息", "发消息...", "说点什么", "说点什么...", "说点什么，或长按左键说话…",
        "输入内容", "请输入", "输入消息", "回复", "写评论", "发条友善的评论", "Message"
    )

    /** 在指定 displayId 上直接向可编辑输入框写入中文并点击「发送」按钮（完全不碰剪贴板、不抢主屏焦点）。 */
    fun inputAndSendOnDisplay(displayId: Int, replyText: String, expectedPackage: String? = null): Boolean {
        val text = replyText.trim()
        if (text.isEmpty()) return false
        if (!setTextOnDisplay(displayId, text, expectedPackage)) return false
        Thread.sleep(280)
        val root = rootForDisplay(displayId, expectedPackage)
        val rootBounds = Rect().also { root?.getBoundsInScreen(it) }
        val minSendY = (rootBounds.height() * 0.42f).toInt().coerceAtLeast(350)
        val sendLabels = listOf("发送", "Send", "发送消息", "Send message", "回复", "发布", "发表", "提交")
        for (lbl in sendLabels) {
            if (clickTextOnDisplay(displayId, lbl, expectedPackage, minY = minSendY)) {
                return true
            }
        }
        val editable = root?.let { findBottomEditableNode(it) }
        if (editable != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (editable.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
                return true
            }
        }
        return false
    }

    /** 在指定 displayId 上提交搜索（优先 ACTION_IME_ENTER，再无障碍点击「搜索/Search」，绝不发送全局 keyevent 66）。 */
    fun submitSearchOnDisplay(displayId: Int, expectedPackage: String? = null): Boolean {
        val root = rootForDisplay(displayId, expectedPackage) ?: return false
        var focusedEditable: AccessibilityNodeInfo? = null
        var anyEditable: AccessibilityNodeInfo? = null
        var anyFocused: AccessibilityNodeInfo? = null
        fun findTarget(node: AccessibilityNodeInfo) {
            if (focusedEditable != null) return
            if (node.isEditable && node.isFocused) {
                focusedEditable = node
                return
            }
            if (anyEditable == null && node.isEditable) anyEditable = node
            if (anyFocused == null && node.isFocused) anyFocused = node
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(::findTarget)
            }
        }
        findTarget(root)
        val candidate = focusedEditable ?: anyEditable ?: anyFocused
        if (candidate != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (candidate.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
                return true
            }
        }
        return clickTextOnDisplay(displayId, "搜索", expectedPackage) ||
            clickTextOnDisplay(displayId, "Search", expectedPackage)
    }

    /**
     * 在指定 displayId（含后台 touch=NONE 的 VirtualDisplay）上直接触发无障碍滚动（ACTION_SCROLL_BACKWARD / FORWARD）。
     * 解决 Android 虚拟屏 touch=NONE 时 `input -d <id> swipe` 被 InputDispatcher 忽略、无法往上翻聊天记录的问题！
     */
    fun scrollDisplay(displayId: Int, scrollUpToOlder: Boolean, expectedPackage: String? = null): Boolean {
        val root = rootForDisplay(displayId, expectedPackage) ?: return false
        var best: AccessibilityNodeInfo? = null
        var bestArea = -1
        fun visit(node: AccessibilityNodeInfo) {
            if (node.isVisibleToUser && node.isScrollable) {
                val r = Rect()
                node.getBoundsInScreen(r)
                val area = r.width().coerceAtLeast(0) * r.height().coerceAtLeast(0)
                if (area > bestArea) {
                    bestArea = area
                    best = node
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(::visit)
            }
        }
        visit(root)
        val target = best ?: return false
        val action = if (scrollUpToOlder) {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        }
        return target.performAction(action)
    }

    /** Match exactly one live node; never silently fall back to a different field or old coordinate. */
    fun perform(arguments: JSONObject): CapabilityResult {
        val current = service ?: return CapabilityResult(false, "需要启用无障碍服务")
        val root = resolveForegroundAppRoot(current) ?: return CapabilityResult(false, "当前窗口不可读取")
        val expectedPkg = arguments.optString("package", "").trim()
        if (expectedPkg.isNotEmpty() && root.packageName?.toString() != expectedPkg) {
            return CapabilityResult(false, "当前应用不匹配")
        }
        val selector = arguments.optJSONObject("selector") ?: JSONObject().apply {
            val t = arguments.optString("text", "").trim()
            val d = arguments.optString("desc", arguments.optString("description", "")).trim()
            val vid = arguments.optString("viewId", "").trim()
            if (t.isNotEmpty()) put("text", t)
            if (d.isNotEmpty()) put("description", d)
            if (vid.isNotEmpty()) put("viewId", vid)
        }
        if (selector.length() == 0) return CapabilityResult(false, "缺少 selector（请提供 text/desc/viewId）")
        val screenBounds = Rect().also { root.getBoundsInScreen(it) }
        val found = mutableListOf<AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo) {
            val itemBounds = Rect().also { node.getBoundsInScreen(it) }
            val visibleOrInBounds = node.isVisibleToUser ||
                (!itemBounds.isEmpty && itemBounds.width() > 0 && itemBounds.height() > 0 &&
                    (screenBounds.isEmpty || Rect.intersects(screenBounds, itemBounds)))
            if (visibleOrInBounds && OperationMemory.matches(describe(node), selector)) found.add(node)
            for (i in 0 until node.childCount) node.getChild(i)?.let(::visit)
        }
        visit(root)
        if (found.isEmpty()) return CapabilityResult(false, "选择器必须恰好匹配一个可见控件，实际 0 个")
        val target = if (arguments.has("index")) {
            val idx = arguments.optInt("index", -1)
            if (idx !in found.indices) {
                return CapabilityResult(false, "index=$idx 超出匹配控件范围（共 ${found.size} 个）")
            }
            found[idx]
        } else {
            if (found.size != 1) return CapabilityResult(false, "选择器必须恰好匹配一个可见控件，实际 ${found.size} 个")
            found.single()
        }
        val ok = when (arguments.optString("action").trim().lowercase()) {
            "input" -> target.isEditable && arguments.optString("text").length <= 4000 && target.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, arguments.optString("text")) })
            "click" -> {
                var clickable: AccessibilityNodeInfo? = target
                while (clickable != null && !clickable.isClickable) clickable = clickable.parent
                if (clickable?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) true else {
                    val bounds = Rect().also { target.getBoundsInScreen(it) }
                    bounds.width() > 0 && bounds.height() > 0 && gesture(bounds.exactCenterX(), bounds.exactCenterY())
                }
            }
            "long_press", "long_click" -> {
                val holdMs = arguments.optLong("durationMs", 3200L).coerceIn(400L, 6000L)
                val bounds = Rect().also { target.getBoundsInScreen(it) }
                bounds.width() > 0 && bounds.height() > 0 && gesture(
                    bounds.exactCenterX(),
                    bounds.exactCenterY(),
                    bounds.exactCenterX(),
                    bounds.exactCenterY(),
                    holdMs
                )
            }
            else -> return CapabilityResult(false, "action 仅支持 click、long_press 或 input")
        }
        return CapabilityResult(ok, if (ok) "已对唯一匹配控件执行操作；需核实后续界面" else "目标控件拒绝操作")
    }

    internal fun parseSwipeCoords(arguments: JSONObject): FloatArray? {
        val x = if (arguments.has("x")) arguments.optDouble("x", Double.NaN) else arguments.optDouble("x1", Double.NaN)
        val y = if (arguments.has("y")) arguments.optDouble("y", Double.NaN) else arguments.optDouble("y1", Double.NaN)
        val endX = if (arguments.has("endX")) arguments.optDouble("endX", Double.NaN) else arguments.optDouble("x2", Double.NaN)
        val endY = if (arguments.has("endY")) arguments.optDouble("endY", Double.NaN) else arguments.optDouble("y2", Double.NaN)
        if (x.isNaN() || y.isNaN() || endX.isNaN() || endY.isNaN()) return null
        return floatArrayOf(x.toFloat(), y.toFloat(), endX.toFloat(), endY.toFloat())
    }

    fun swipe(arguments: JSONObject): Boolean {
        val coords = parseSwipeCoords(arguments) ?: return false
        return gesture(
            coords[0], coords[1], coords[2], coords[3],
            arguments.optLong("durationMs", 350).coerceIn(100, 1500)
        )
    }

    private fun gesture(x: Float, y: Float, endX: Float = x, endY: Float = y, duration: Long = 80): Boolean {
        val current = service ?: return false
        val latch = CountDownLatch(1)
        var completed = false
        val path = Path().apply { moveTo(x, y); if (x != endX || y != endY) lineTo(endX, endY) }
        val submitted = current.dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, duration)).build(),
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) { completed = true; latch.countDown() }
                override fun onCancelled(gestureDescription: GestureDescription?) { latch.countDown() }
            }, null)
        return submitted && latch.await(duration + 2000, TimeUnit.MILLISECONDS) && completed
    }

    fun click(x: Float, y: Float, durationMs: Long = 80L): Boolean {
        return gesture(x, y, x, y, durationMs.coerceIn(50L, 6000L))
    }

    fun input(
        text: String,
        context: Context? = null,
        preferredViewId: String = "",
        preferBottomNonSearch: Boolean = false
    ): Boolean {
        val current = service ?: return false
        val root = resolveForegroundAppRoot(current) ?: return false
        val searchKeywords = listOf("搜索", "search", "查找", "筛选", "query")
        val editables = mutableListOf<AccessibilityNodeInfo>()
        fun collectEditables(node: AccessibilityNodeInfo) {
            if (node.isEditable) editables += node
            for (index in 0 until node.childCount) {
                node.getChild(index)?.let(::collectEditables)
            }
        }
        collectEditables(root)
        if (editables.isEmpty()) return false

        fun isSearchBox(n: AccessibilityNodeInfo): Boolean {
            val hint = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) n.hintText?.toString().orEmpty() else "").lowercase()
            val desc = n.contentDescription?.toString().orEmpty().lowercase()
            val vid = n.viewIdResourceName.orEmpty().lowercase()
            return searchKeywords.any { hint.contains(it) || desc.contains(it) || vid.contains(it) }
        }

        fun bottomOf(n: AccessibilityNodeInfo): Int {
            val r = Rect()
            n.getBoundsInScreen(r)
            return r.bottom
        }

        val target = when {
            preferredViewId.isNotBlank() -> {
                editables.filter { it.viewIdResourceName == preferredViewId }
                    .maxByOrNull(::bottomOf)
                    ?: editables.filterNot(::isSearchBox).maxByOrNull(::bottomOf)
                    ?: editables.last()
            }
            preferBottomNonSearch -> {
                editables.filterNot(::isSearchBox).maxByOrNull(::bottomOf)
                    ?: editables.maxByOrNull(::bottomOf)
                    ?: editables.last()
            }
            else -> {
                root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
                    ?: editables.firstOrNull { !isSearchBox(it) }
                    ?: editables.first()
            }
        }
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val setOk = target.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        )
        if (setOk) return true
        // Fallback for Chromium/WebView inputs that ignore ACTION_SET_TEXT
        if (context != null) {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText("jarvis_input", text))
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                Thread.sleep(100)
                if (target.performAction(AccessibilityNodeInfo.ACTION_PASTE)) return true
            }
        }
        return false
    }

    fun global(action: String): Boolean {
        val id = when (action.lowercase()) {
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            else -> return false
        }
        return service?.performGlobalAction(id) == true
    }

    internal fun buildOcrElementsJson(lines: List<OcrLineBox>): JSONArray {
        val sorted = lines
            .filter { it.text.isNotBlank() }
            .sortedWith(compareBy<OcrLineBox> { it.top / 24 }.thenBy { it.left })
        return JSONArray().apply {
            sorted.forEach { box ->
                put(
                    JSONObject()
                        .put("text", box.text.trim())
                        .put("centerX", (box.left + box.right) / 2)
                        .put("centerY", (box.top + box.bottom) / 2)
                        .put(
                            "bounds",
                            JSONObject()
                                .put("left", box.left)
                                .put("top", box.top)
                                .put("right", box.right)
                                .put("bottom", box.bottom)
                        )
                )
            }
        }
    }

    private fun recognizeBitmapWithMlKit(
        bitmap: Bitmap,
        context: Context? = null,
        coordScale: Int = 1
    ): Pair<String, JSONArray> {
        val recognizer = MlKitSupport.chineseRecognizer(context ?: service)
        val scale = coordScale.coerceAtLeast(1)
        val visionText = Tasks.await(recognizer.process(InputImage.fromBitmap(bitmap, 0)), 10, TimeUnit.SECONDS)
        val lineBoxes = mutableListOf<OcrLineBox>()
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue
                val lineText = line.text.trim()
                if (lineText.isNotEmpty()) {
                    lineBoxes += OcrLineBox(
                        lineText,
                        box.left * scale,
                        box.top * scale,
                        box.right * scale,
                        box.bottom * scale
                    )
                }
            }
        }
        return visionText.text to buildOcrElementsJson(lineBoxes)
    }

    private fun captureDisplay0ViaRootScreencap(): Pair<Bitmap, Int>? = runCatching {
        val bytes = RootSystemController.execBinary("screencap -p", 5_000L) ?: return null
        if (bytes.size < 128) return null
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
        val sample = if (boundsOpts.outWidth > 1440) 2 else 1
        val decodeOpts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.RGB_565
            inSampleSize = sample
        }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: return null
        bmp to sample
    }.getOrNull()

    /** 对主屏 Bitmap 指定纵向区域运行离线中文 OCR（速度 ~150-250ms/帧，用于视频抽帧字幕速览）。 */
    fun ocrBitmapRegion(
        bitmap: Bitmap,
        context: Context? = null,
        topRatio: Float = 0f,
        bottomRatio: Float = 1f,
        maxLines: Int = 18
    ): List<String> {
        val h = bitmap.height
        val w = bitmap.width
        if (w <= 0 || h <= 0) return emptyList()
        val yStart = (h * topRatio.coerceIn(0f, 0.95f)).toInt().coerceIn(0, h - 1)
        val yEnd = (h * bottomRatio.coerceIn(topRatio + 0.05f, 1f)).toInt().coerceIn(yStart + 1, h)
        val crop = if (yStart == 0 && yEnd == h) {
            bitmap
        } else {
            runCatching { Bitmap.createBitmap(bitmap, 0, yStart, w, yEnd - yStart) }.getOrNull() ?: bitmap
        }
        return try {
            val recognizer = MlKitSupport.chineseRecognizer(context ?: service)
            val visionText = Tasks.await(recognizer.process(InputImage.fromBitmap(crop, 0)), 8, TimeUnit.SECONDS)
            val seen = LinkedHashSet<String>()
            for (block in visionText.textBlocks) {
                for (line in block.lines) {
                    val clean = line.text.trim().replace(Regex("\\s+"), " ").take(100)
                    if (clean.length >= 2 && seen.add(clean) && seen.size >= maxLines) break
                }
                if (seen.size >= maxLines) break
            }
            seen.toList()
        } catch (_: Throwable) {
            emptyList()
        } finally {
            if (crop !== bitmap) runCatching { crop.recycle() }
        }
    }

    /** 快速截取主屏单帧 Bitmap（不运行 OCR，供像素级状态检测如 B站三连点亮校验使用）。 */
    fun captureDisplay0Bitmap(context: Context? = null): Bitmap? {
        val current = service ?: return null
        return FloatingAssistantController.withOverlayHiddenForCapture(120L) {
            var bmp: Bitmap? = null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val latch = CountDownLatch(1)
                val executor = Executors.newSingleThreadExecutor()
                current.takeScreenshot(0, executor, object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        try {
                            val wrapped = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                            bmp = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                            runCatching { wrapped?.recycle() }
                        } catch (_: Throwable) {
                        } finally {
                            runCatching { screenshot.hardwareBuffer.close() }
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        latch.countDown()
                    }
                })
                latch.await(6, TimeUnit.SECONDS)
                executor.shutdownNow()
            }
            if (bmp == null && context != null && RootSystemController.hasPrivilegedShell(context)) {
                bmp = captureDisplay0ViaRootScreencap()?.first
            }
            bmp
        }
    }

    fun screenshotOcr(context: Context? = null): JSONObject {
        val current = service ?: return JSONObject().put("active", false).put("error", "accessibility service inactive")
        MlKitSupport.ensureInitialized(context ?: current)
        val result = JSONObject().put("active", true).put("text", "")
        var coordScale = 1
        val captured = FloatingAssistantController.withOverlayHiddenForCapture(160L) {
            var bmp: Bitmap? = null
            var captureSource = ""
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val latch = CountDownLatch(1)
                val executor = Executors.newSingleThreadExecutor()
                current.takeScreenshot(0, executor, object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        try {
                            val wrapped = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                            bmp = wrapped?.copy(Bitmap.Config.RGB_565, false)
                                ?: wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                            runCatching { wrapped?.recycle() }
                            if (bmp == null) {
                                result.put("error", "screenshot bitmap unavailable")
                            } else {
                                captureSource = "accessibility_screenshot_ocr"
                            }
                        } catch (error: Exception) {
                            result.put("error", error.message ?: "screenshot decode failed")
                        } finally {
                            runCatching { screenshot.hardwareBuffer.close() }
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        result.put("error", "screenshot failed: $errorCode")
                        latch.countDown()
                    }
                })
                val awaited = latch.await(12, TimeUnit.SECONDS)
                executor.shutdownNow()
                if (!awaited && !result.has("error")) result.put("error", "screenshot timeout")
            } else {
                result.put("error", "screenshot API requires Android 11+")
            }

            if (bmp == null && context != null) {
                if (RootSystemController.hasPrivilegedShell(context)) {
                    captureDisplay0ViaRootScreencap()?.let { (decoded, sample) ->
                        bmp = decoded
                        coordScale = sample
                        captureSource = "root_screencap_ocr"
                    }
                }
            }
            bmp to captureSource
        }

        val capturedBitmap = captured.first
        val captureSource = captured.second
        if (capturedBitmap != null) {
            try {
                val (text, elements) = recognizeBitmapWithMlKit(capturedBitmap, context ?: current, coordScale)
                result.remove("error")
                result.put("source", captureSource.ifBlank { "accessibility_screenshot_ocr" })
                    .put("width", capturedBitmap.width * coordScale)
                    .put("height", capturedBitmap.height * coordScale)
                    .put("text", text)
                    .put("elements", elements)
            } catch (error: Exception) {
                result.put("error", error.message ?: "OCR failed")
            } finally {
                capturedBitmap.recycle()
            }
        }
        return result
    }

    internal fun extractNodeLabel(text: String, description: String, labeledBy: String, hint: String): String =
        text.trim().ifBlank { description.trim() }.ifBlank { labeledBy.trim() }.ifBlank { hint.trim() }

    internal fun shouldIncludeInspectNode(
        visibleOrInBounds: Boolean,
        label: String,
        clickable: Boolean,
        editable: Boolean,
        checkable: Boolean
    ): Boolean = visibleOrInBounds && (label.isNotEmpty() || clickable || editable || checkable)

    internal fun isToggleControlCheckable(isCheckable: Boolean, className: String?): Boolean {
        if (isCheckable) return true
        val cls = className.orEmpty()
        return cls.endsWith("RadioButton") ||
            cls.endsWith("CheckBox") ||
            cls.endsWith("Switch") ||
            cls.endsWith("ToggleButton")
    }

    private fun collect(node: AccessibilityNodeInfo, screenBounds: Rect = Rect()): JSONArray {
        val output = JSONArray()
        fun visit(item: AccessibilityNodeInfo) {
            if (output.length() >= 260) return
            val text = if (item.isPassword) "" else item.text?.toString().orEmpty()
            val description = item.contentDescription?.toString().orEmpty()
            val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) item.hintText?.toString().orEmpty() else ""
            val labeledByText = runCatching {
                item.labeledBy?.let { lbl ->
                    lbl.text?.toString()?.trim().orEmpty().ifBlank { lbl.contentDescription?.toString()?.trim().orEmpty() }
                }.orEmpty()
            }.getOrDefault("")
            val itemBounds = Rect().also { item.getBoundsInScreen(it) }
            val hasValidBounds = !itemBounds.isEmpty && itemBounds.width() > 0 && itemBounds.height() > 0 &&
                (screenBounds.isEmpty || Rect.intersects(screenBounds, itemBounds))
            val effectiveCheckable = isToggleControlCheckable(item.isCheckable, item.className?.toString())
            val visibleOrInBounds = hasValidBounds && (item.isVisibleToUser || item.isEditable || effectiveCheckable)
            val label = extractNodeLabel(text, description, labeledByText, hint)
            if (shouldIncludeInspectNode(visibleOrInBounds, label, item.isClickable, item.isEditable, effectiveCheckable)) {
                output.put(describe(item, hint, labeledByText))
            }
            for (index in 0 until item.childCount) item.getChild(index)?.let(::visit)
        }
        visit(node)
        return output
    }

    private fun describe(
        item: AccessibilityNodeInfo,
        hintOverride: String? = null,
        labeledByOverride: String? = null
    ): JSONObject {
        val bounds = Rect().also { item.getBoundsInScreen(it) }
        val rawText = if (item.isPassword) "" else item.text?.toString().orEmpty()
        val desc = item.contentDescription?.toString().orEmpty()
        val hint = hintOverride ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) item.hintText?.toString().orEmpty() else ""
        val labeledBy = labeledByOverride ?: runCatching {
            item.labeledBy?.let { lbl ->
                lbl.text?.toString()?.trim().orEmpty().ifBlank { lbl.contentDescription?.toString()?.trim().orEmpty() }
            }.orEmpty()
        }.getOrDefault("")
        val stateDesc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) item.stateDescription?.toString().orEmpty() else ""
        val effectiveCheckable = isToggleControlCheckable(item.isCheckable, item.className?.toString())
        val effectiveText = if (effectiveCheckable && rawText.isBlank()) {
            labeledBy.ifBlank { desc }.ifBlank { hint }
        } else rawText
        return JSONObject()
            .put("text", effectiveText)
            .put("description", desc)
            .put("viewId", item.viewIdResourceName ?: "")
            .put("class", item.className ?: "")
            .put("clickable", item.isClickable)
            .put("editable", item.isEditable)
            .put("password", item.isPassword)
            .put("bounds", JSONObject().put("left", bounds.left).put("top", bounds.top)
                .put("right", bounds.right).put("bottom", bounds.bottom))
            .apply {
                if (hint.isNotBlank()) put("hint", hint)
                if (labeledBy.isNotBlank()) put("labeledBy", labeledBy)
                if (stateDesc.isNotBlank()) put("stateDescription", stateDesc)
                if (effectiveCheckable) {
                    put("checkable", true)
                    put("checked", item.isChecked)
                }
                if (item.isSelected) put("selected", true)
            }
    }
}

class JarvisAccessibilityService : AccessibilityService() {
    @Volatile private var lastObservedPkg = ""
    @Volatile private var lastContentDispatchMs = 0L
    @Volatile private var lastGlobalThrottleMs = 0L
    @Volatile private var lastDisplay0CheckPkg = ""
    @Volatile private var lastDisplay0CheckMs = 0L
    @Volatile private var lastDisplay0Visible = true
    @Volatile private var lastChatGuardSnapshotMs = 0L
    private val snapshotExecutor = Executors.newSingleThreadExecutor()
    private val snapshotRunning = AtomicBoolean(false)

    override fun onServiceConnected() {
        super.onServiceConnected()
        AccessibilityController.service = this
        MlKitSupport.ensureInitialized(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event?.let { current ->
            val evtType = current.eventType
            if (evtType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || evtType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
                val now = System.currentTimeMillis()
                if (now - lastGlobalThrottleMs < 1_000L) return
                lastGlobalThrottleMs = now
            }
            val pkg = current.packageName?.toString()
            if (evtType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
                runCatching {
                    val src = current.source
                    if (src == null || !src.isPassword) {
                        val txt = current.text?.joinToString(" ")?.trim().orEmpty()
                            .ifBlank { current.contentDescription?.toString()?.trim().orEmpty() }
                            .ifBlank { src?.text?.toString()?.trim().orEmpty() }
                            .ifBlank { src?.contentDescription?.toString()?.trim().orEmpty() }
                        if (txt.isNotBlank()) {
                            ButlerActivityTimeline.recordUserClick(this, pkg, txt)
                        }
                    }
                }
                return
            }
            if (current.eventType in setOf(
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                    AccessibilityEvent.TYPE_WINDOWS_CHANGED,
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                )) {
                val nowMs = System.currentTimeMillis()
                if (current.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
                    if (pkg.isNullOrBlank()) return
                    if (pkg == lastObservedPkg && nowMs - lastContentDispatchMs < 3_000L) return
                }
                val eventDisplayId = runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) current.source?.window?.displayId else 0
                }.getOrNull()
                val visibleOnDisplay0 = if (!pkg.isNullOrBlank() && VirtualDisplayController.isTakingOver(pkg)) {
                    if (current.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
                        pkg == lastDisplay0CheckPkg && nowMs - lastDisplay0CheckMs < 2_000L
                    ) {
                        lastDisplay0Visible
                    } else {
                        val v = AccessibilityController.isPackageVisibleOnDisplay(0, pkg)
                        lastDisplay0CheckPkg = pkg
                        lastDisplay0CheckMs = nowMs
                        lastDisplay0Visible = v
                        v
                    }
                } else {
                    true
                }
                val isDisplay0Event = (eventDisplayId == null || eventDisplayId == android.view.Display.DEFAULT_DISPLAY) &&
                    (!pkg.isNullOrBlank() && (!VirtualDisplayController.isTakingOver(pkg) || visibleOnDisplay0))
                if (isDisplay0Event) {
                    val fgChanged = !pkg.equals(lastObservedPkg, ignoreCase = true)
                    lastObservedPkg = pkg!!
                    lastContentDispatchMs = nowMs
                    ForegroundAppTracker.record(pkg)
                    if (fgChanged) {
                        runCatching { CognitiveWorldModel.recordForegroundApp(this, pkg, nowMs) }
                        JarvisBridgeService.reportForegroundApp(this, pkg)
                    }
                    if (pkg.equals(AutomationManager.PIXIV_PACKAGE, ignoreCase = true)) {
                        runCatching { JealousyManager(this).onForegroundPackageObserved(pkg) }
                    }
                    runCatching {
                        val saveRoot = AccessibilityController.rootForDisplay(0, pkg) ?: current.source ?: rootInActiveWindow
                        UnsavedFileGuard.onAccessibilitySnapshot(this, saveRoot, pkg)
                    }
                    runCatching { ButlerEventHub.onForegroundAppObserved(this, pkg, nowMs) }
                    runCatching {
                        if (ChatGuard24hManager.isWatchedPackageCandidate(this, pkg) &&
                            nowMs - lastChatGuardSnapshotMs >= 2_500L &&
                            snapshotRunning.compareAndSet(false, true)
                        ) {
                            lastChatGuardSnapshotMs = nowMs
                            val pkgCopy = pkg
                            snapshotExecutor.execute {
                                try {
                                    val snap = AccessibilityController.inspect()
                                    ChatGuard24hManager.onForegroundChatSnapshot(this, pkgCopy, snap, System.currentTimeMillis())
                                } catch (_: Throwable) {
                                } finally {
                                    snapshotRunning.set(false)
                                }
                            }
                        }
                    }
                }
                if (current.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                    runCatching {
                        val pageTitle = current.text?.firstOrNull()?.toString()?.trim().orEmpty()
                            .ifBlank { current.contentDescription?.toString()?.trim().orEmpty() }
                        if (pageTitle.isNotBlank()) {
                            ButlerActivityTimeline.recordScreenView(this, pkg, pageTitle)
                            ButlerEventHub.onMeaningfulScreenTitle(this, pkg, pageTitle)
                        }
                    }
                }
            }
        }
    }

    override fun onInterrupt() {
        if (AccessibilityController.service === this) AccessibilityController.service = null
        runCatching {
            val a11y = AccessibilityStartupManager(this)
            if (a11y.autoConnect) a11y.ensureKeepAliveInBackground(this)
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (AccessibilityController.service === this) AccessibilityController.service = null
        runCatching {
            val a11y = AccessibilityStartupManager(this)
            if (a11y.autoConnect) a11y.ensureKeepAliveInBackground(this)
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        runCatching { snapshotExecutor.shutdownNow() }
        if (AccessibilityController.service === this) AccessibilityController.service = null
        runCatching {
            val a11y = AccessibilityStartupManager(this)
            if (a11y.autoConnect) a11y.ensureKeepAliveInBackground(this)
        }
        super.onDestroy()
    }
}
