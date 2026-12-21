package com.jarvis.app.runtime

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.jarvis.ui.theme.ThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/** 悬浮球柔光投影的中心浓度（29% 黑）：太深会脏，太浅看不出浮起。 */
private const val SHADOW_CORE = 0x4A000000.toInt()

/** A small system overlay for voice tasks, quick chat and accessibility progress. */
class FloatingAssistantService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var windowManager: WindowManager
    private var content: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var expanded = false
    private var appearance = FloatingAssistantPreferences()
    private var bubbleView: ImageView? = null
    /** 气泡外圈的柔光投影层（自绘径向渐变）。overlay 窗口用 elevation 会把圆球投成方框影。 */
    private var bubbleShadowView: View? = null
    private var errorBadge: TextView? = null
    private var errorText: String? = null
    private var acknowledgedResult = ""
    private var compactProgress: TextView? = null
    private var capsuleContainer: LinearLayout? = null
    private var capsuleTitleText: TextView? = null
    private var capsuleSubText: TextView? = null
    private var capsuleStopButton: ImageButton? = null
    private var capsuleMinimizeButton: ImageButton? = null
    private var compactForTask = false
    private var overlayMode: OverlayMode = OverlayMode.BUBBLE
    private var bubbleEdgePeeked = false
    private var autoMinimizedForAccessibility = false
    private var imeAvoidAnimator: ValueAnimator? = null
    private val bubbleEdgePeekRunnable = Runnable { applyBubbleEdgePeek() }
    private val restoreTouchAfterA11yRunnable = Runnable { restoreBubbleTouchabilityAfterAccessibility() }
    private var hiddenUntil = 0L
    private var pendingVoiceText: String? = null
    private var pendingVoiceSubmit: Runnable? = null
    private val bubbleGesture = BubbleGestureInterpreter()
    private var themeColors: FloatingThemeColors? = null
    private var panelBackground: Drawable? = null
    @Volatile private var taskRunning = false
    @Volatile private var daemonRemoteRunning = false
    @Volatile private var activeStreamingText: String? = null
    private val floatingRunSeq = AtomicLong(0L)
    @Volatile private var activeStreamCancel: (() -> Unit)? = null
    @Volatile private var activeDaemonSessionId: String? = null
    /** 折叠态气泡的窗口 y（屏幕坐标）；-1 表示尚未定位。 */
    private var bubbleY = -1
    /** 用户手动拖动过气泡：此时位置优先于默认停靠点（P1 修复：只在没拖过时回默认位）。 */
    private var bubbleMoved = false
    private var bubbleDockLeft = false
    private var bubbleSnapAnimator: ValueAnimator? = null
    /** 当前软键盘高度（px），用于把气泡挡在键盘上沿之上；0 表示无键盘。 */
    private var imeHeight = 0
    @Volatile private var submittedTask: String? = null
    private val history = mutableListOf<Pair<Boolean, String>>()
    @Volatile private var sseDisposer: (() -> Unit)? = null
    private val sseRefreshRunnable = Runnable { syncHistoryFromDaemonIfReady() }

    @Volatile private var stealthHidden = false
    private var savedWindowAlpha = 1f
    private var savedWindowFlags = 0
    private var savedContentVisibility = View.VISIBLE
    private var savedPrankVisibility: Int? = null

    private var headerRow: LinearLayout? = null
    private var handlePillView: View? = null
    private var titleText: TextView? = null
    private var returnLabel: TextView? = null
    private val themedButtons = mutableListOf<Button>()
    private val quickChipButtons = mutableListOf<Button>()
    private var statusText: TextView? = null
    private var resultText: TextView? = null
    private var chatScrollView: ScrollView? = null
    private var messageListLayout: LinearLayout? = null
    private var quickChipsRow: LinearLayout? = null
    private var takeoverChipButton: Button? = null
    private var composerBox: LinearLayout? = null
    private var voiceBar: LinearLayout? = null
    private var voiceWaveformView: XiaoAiVoiceWaveformView? = null
    private var voiceBarLabel: TextView? = null
    private var voiceBarCancelBtn: Button? = null
    private var voiceBarDoneBtn: Button? = null
    private var floatingHoldVoice = false
    private var screenOcrButton: Button? = null
    private var progressText: TextView? = null
    private var inputText: EditText? = null
    private var returnRow: LinearLayout? = null
    private var returnButton: Button? = null
    private var voiceButton: ImageButton? = null
    private var speakButton: ImageButton? = null
    private var openMainButton: ImageButton? = null
    private var collapseButton: ImageButton? = null
    private var chatButton: Button? = null
    private var stopButton: ImageButton? = null
    private var sendButton: ImageButton? = null
    private var prankOverlayView: View? = null
    private var prankDismissRunnable: Runnable? = null
    private val voiceRecorder = VoiceRecorderEngine()
    @Volatile private var popupRecordingActive = false
    @Volatile private var voiceAutoSpeakEnabled = false
    @Volatile private var voiceAutoSendEnabled = false

    private val observer: (FloatingAssistantSnapshot) -> Unit = { state -> mainHandler.post { render(state) } }

    private val stealthHandler = object : FloatingAssistantController.OverlayStealthHandler {
        override fun hideForCapture(): Boolean {
            val runHide: () -> Boolean = {
                val root = content
                val window = params
                var hidAny = false
                if (root != null && window != null && !stealthHidden) {
                    savedContentVisibility = root.visibility
                    savedWindowAlpha = window.alpha
                    savedWindowFlags = window.flags
                    root.animate().cancel()
                    root.visibility = View.GONE
                    window.alpha = 0f
                    window.flags = window.flags or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    runCatching { windowManager.updateViewLayout(root, window) }
                    stealthHidden = true
                    hidAny = true
                }
                prankOverlayView?.let { pv ->
                    if (pv.visibility == View.VISIBLE) {
                        savedPrankVisibility = pv.visibility
                        pv.visibility = View.GONE
                        hidAny = true
                    }
                }
                hidAny
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                return runHide()
            }
            var result = false
            val latch = CountDownLatch(1)
            mainHandler.post {
                result = runCatching { runHide() }.getOrDefault(false)
                latch.countDown()
            }
            runCatching { latch.await(450, TimeUnit.MILLISECONDS) }
            return result
        }

        override fun restoreAfterCapture() {
            val runRestore: () -> Unit = {
                val root = content
                val window = params
                if (stealthHidden && root != null && window != null) {
                    stealthHidden = false
                    root.visibility = savedContentVisibility
                    window.alpha = savedWindowAlpha
                    window.flags = savedWindowFlags
                    runCatching { windowManager.updateViewLayout(root, window) }
                }
                savedPrankVisibility?.let { vis ->
                    savedPrankVisibility = null
                    prankOverlayView?.visibility = vis
                }
                Unit
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                runRestore()
            } else {
                mainHandler.post(runRestore)
            }
        }
    }

    /**
     * 主题切换的唯一可靠触发点：设置页只写 jarvis_config/theme_id，浮窗可能长时间收不到任何
     * 快照事件，只靠 render() 首行的 syncTheme() 会把旧头像/旧配色一直挂着。这里直接监听该键。
     */
    private val themePrefs by lazy {
        applicationContext.getSharedPreferences(CONFIG_PREFS, Context.MODE_PRIVATE)
    }
    private val themeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        // theme_id（换主题）与 mode_override（换明暗）任一变化都要重上色：只切明暗时 themeId 不变，
        // 靠 themeId 比较会漏掉，所以两个键走同一条重绘路径，判断交给 syncTheme 里的 (id, mode) 比较。
        if (key != KEY_THEME_ID && key != KEY_MODE_OVERRIDE) return@OnSharedPreferenceChangeListener
        mainHandler.post {
            if (syncTheme()) applyBubblePosition(force = true)
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        appearance = FloatingAssistantPreferences.load(this)
        restoreBubblePosition()
        loadHistory()
        startBaseForegroundService()
        themePrefs.registerOnSharedPreferenceChangeListener(themeListener)
        FloatingAssistantController.registerStealthHandler(stealthHandler)
        FloatingAssistantController.observe(observer)
        if (Settings.canDrawOverlays(this)) attachWindow() else {
            FloatingAssistantController.reportLaunchFailure("悬浮窗权限未开启")
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_HIDE -> {
                removeWindow()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            ACTION_SHOW -> if (Settings.canDrawOverlays(this)) { attachWindow(); refreshAppearance() }
            ACTION_REFRESH -> refreshAppearance()
            ACTION_OPEN_CHAT -> { attachWindow(); expand() }
            ACTION_COLLAPSE -> if (expanded) collapse()
            ACTION_VOICE -> openVoiceCapture(fromBubble = true)
            ACTION_MAIN_CHAT -> openMainActivity(FloatingLaunchAction.OPEN_MAIN_CHAT)
            ACTION_QUICK_TASK -> {
                attachWindow()
                expand()
                intent?.getStringExtra(EXTRA_QUICK_TASK)?.trim()?.takeIf { it.isNotBlank() }?.let { prompt ->
                    val taskId = intent.getStringExtra(EXTRA_TASK_ID)
                    if (taskId != null && submittedTask == taskId) return@let
                    submittedTask = taskId
                    mainHandler.post {
                        inputText?.setText(prompt)
                        submitPrompt()
                    }
                }
            }
            ACTION_VOICE_RESULT -> {
                val transcript = intent.getStringExtra(EXTRA_QUICK_TASK)?.trim().orEmpty()
                if (transcript.isNotBlank()) stageVoiceResult(transcript)
            }
            ACTION_BUBBLE_MESSAGE -> {
                if (Settings.canDrawOverlays(this)) {
                    attachWindow()
                    val msg = intent.getStringExtra(EXTRA_OVERLAY_MESSAGE)?.trim().orEmpty()
                    val title = intent.getStringExtra(EXTRA_OVERLAY_TITLE)?.trim().orEmpty()
                    if (msg.isNotBlank()) showBubblePopup(title, msg)
                }
            }
            ACTION_PRANK_OVERLAY -> {
                if (Settings.canDrawOverlays(this)) {
                    attachWindow()
                    val style = intent.getStringExtra(EXTRA_OVERLAY_STYLE)?.trim().orEmpty().ifBlank { "cat_pounce" }
                    val title = intent.getStringExtra(EXTRA_OVERLAY_TITLE)?.trim().orEmpty()
                    val msg = intent.getStringExtra(EXTRA_OVERLAY_MESSAGE)?.trim().orEmpty()
                    val durationMs = intent.getLongExtra(EXTRA_OVERLAY_DURATION, 2600L).coerceIn(800L, 8000L)
                    showPrankOverlay(style, title, msg, durationMs)
                }
            }
            ACTION_JEALOUSY_LOCK -> {
                if (Settings.canDrawOverlays(this)) {
                    attachWindow()
                    val reason = intent.getStringExtra(EXTRA_OVERLAY_MESSAGE)?.trim().orEmpty()
                    showJealousyLockWindow(reason)
                }
            }
            ACTION_INJECTED_UI -> {
                if (Settings.canDrawOverlays(this)) {
                    attachWindow()
                    showInjectedUiWindow()
                }
            }
            ACTION_CLOSE_INJECTED_UI -> {
                val title = intent.getStringExtra(EXTRA_OVERLAY_TITLE)?.trim().orEmpty()
                val farewell = intent.getStringExtra(EXTRA_OVERLAY_MESSAGE)?.trim().orEmpty()
                closeInjectedUiWindow(title, farewell)
            }
            ACTION_DISMISS_PRANK -> dismissPrankOverlay()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isWindowAttached = false
        isExpandedSheetVisible = false
        voiceRecorder.cancel()
        VoicePlaybackManager.stop()
        stopFloatingSseSync()
        mainHandler.removeCallbacks(sseRefreshRunnable)
        bubbleSnapAnimator?.cancel()
        FloatingAssistantController.registerStealthHandler(null)
        themePrefs.unregisterOnSharedPreferenceChangeListener(themeListener)
        FloatingAssistantController.removeObserver(observer)
        pendingVoiceSubmit?.let(mainHandler::removeCallbacks)
        dismissPrankOverlay()
        removeWindow()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** 旋转/分辨率变化后屏幕高度变了，安全区间要重算；拖过的位置保留（只做 clamp，不回默认位）。 */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        imeHeight = 0
        mainHandler.post {
            // follow 模式下系统切深浅色不会写 prefs，只能靠配置变化触发重算。
            syncTheme()
            applyBubblePosition(force = true)
            if (expanded) {
                content?.let { root ->
                    params?.let { window ->
                        applyExpandedPanelBounds(root, window)
                        runCatching { windowManager.updateViewLayout(root, window) }
                    }
                }
            }
        }
    }

    private fun attachWindow() {
        val existing = content
        if (existing != null) {
            if (existing.isAttachedToWindow) {
                isWindowAttached = true
                return
            }
            runCatching { windowManager.removeViewImmediate(existing) }
            content = null
            params = null
            isWindowAttached = false
        }
        val view = buildWindow()
        val overlayParams = WindowManager.LayoutParams(
            bubbleWindowPx(), bubbleWindowPx(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or if (bubbleDockLeft) Gravity.START else Gravity.END
            x = dp(10)
            y = if (bubbleY >= 0) bubbleY else defaultBubbleY()
        }
        runCatching {
            windowManager.addView(view, overlayParams)
            content = view
            params = overlayParams
            isWindowAttached = true
            // The window is first attached at bubble size. Hide the panel children
            // before drawing so they cannot cover the bubble or receive stray taps.
            collapse()
        }.onFailure {
            isWindowAttached = false
            FloatingAssistantController.reportLaunchFailure("无法显示悬浮窗：${it.message ?: "系统拒绝"}")
        }
        render(FloatingAssistantController.snapshot)
    }

    private fun buildWindow(): View {
        themedButtons.clear()
        quickChipButtons.clear()
        val colors = colors()
        val palette = XiaoAiOverlayTheme.paletteFor(colors.mode == ThemeMode.DARK)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = panelDrawable(colors)
            clipToOutline = true
        }
        root.setOnApplyWindowInsetsListener { view, insets ->
            val keyboard = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.ime()).bottom
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetBottom
            }
            if (keyboard != imeHeight) {
                imeHeight = keyboard
                when (overlayMode) {
                    OverlayMode.BUBBLE -> applyBubblePosition(force = true, animate = true)
                    OverlayMode.CAPSULE -> applyCapsuleImeAvoidance()
                    OverlayMode.CARD -> applyCardImeAvoidance()
                }
            }
            view.onApplyWindowInsets(insets)
        }
        panelBackground = root.background

        compactProgress = TextView(this).apply {
            text = "Jarvis 正在操作…"
            textSize = 11.5f
            setTextColor(palette.textPrimary)
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }

        // 灵动胶囊（三档形态之 CAPSULE：48dp 顶部居中，两行进度 + 点击展开卡片 + 停止/收起）
        val capsule = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(4), dp(8), dp(4))
            background = XiaoAiOverlayTheme.softPillDrawable(
                this@FloatingAssistantService,
                fill = palette.cardBg,
                stroke = palette.border,
                radiusDp = 24,
                rippleColor = palette.ripple
            )
            visibility = View.GONE
        }
        val capsuleAvatar = XiaoAiOverlayTheme.createAvatarHaloView(this, 28)
        capsule.addView(capsuleAvatar, LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(8) })

        val capsuleTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setOnClickListener { expand() }
        }
        val cTitle = TextView(this).apply {
            text = "Jarvis · 执行中"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.textPrimary)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        val cSub = TextView(this).apply {
            text = "点击展开卡片或随时插话"
            textSize = 10.5f
            setTextColor(palette.textMuted)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        capsuleTitleText = cTitle
        capsuleSubText = cSub
        capsuleTextCol.addView(cTitle)
        capsuleTextCol.addView(cSub)
        capsule.addView(capsuleTextCol, LinearLayout.LayoutParams(0, WindowManager.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(6)
        })

        val cStop = XiaoAiOverlayTheme.createCircleIconButton(
            context = this,
            icon = XiaoAiIconKind.STOP,
            fill = palette.redSoft,
            iconTint = palette.red,
            ripple = palette.ripple,
            stroke = palette.borderSubtle,
            contentDesc = "停止当前任务"
        ) { stopFloatingTask() }
        capsuleStopButton = cStop
        capsule.addView(cStop, LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(4) })

        val cMin = XiaoAiOverlayTheme.createCircleIconButton(
            context = this,
            icon = XiaoAiIconKind.CLOSE,
            fill = palette.softBg,
            iconTint = palette.textPrimary,
            ripple = palette.ripple,
            stroke = palette.borderSubtle,
            contentDesc = "收起为侧边小球"
        ) { collapse() }
        capsuleMinimizeButton = cMin
        capsule.addView(cMin, LinearLayout.LayoutParams(dp(28), dp(28)))

        capsuleContainer = capsule
        root.addView(capsule, LinearLayout.LayoutParams(-1, dp(FloatingOverlayGeometry.CAPSULE_HEIGHT_DP)))

        // 0. 顶部超小爱拖拽把手条（向下轻扫直接收起）
        val handlePill = View(this).apply {
            background = rounded(palette.handleColor, 4)
        }
        handlePillView = handlePill
        root.addView(handlePill, LinearLayout.LayoutParams(dp(38), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(8)
            bottomMargin = dp(2)
        })

        // 1. 主 App 风格超小爱玻璃顶栏：圆形虹彩头像 + 标题/状态双行 + 「识屏」+ 矢量圆钮
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(6), dp(12), dp(8))
            background = ColorDrawable(Color.TRANSPARENT)
        }
        headerRow = header

        val avatarRing = XiaoAiOverlayTheme.createAvatarHaloView(this, 34)
        header.addView(avatarRing, LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(10) })

        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val title = TextView(this).apply {
            text = "Jarvis"
            setTextColor(palette.textPrimary)
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setSingleLine(true)
        }
        titleText = title
        statusText = TextView(this).apply {
            text = "隐身识屏 · 随时待命"
            setTextColor(palette.textMuted)
            textSize = 11f
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(title)
        titleCol.addView(statusText)
        header.addView(titleCol, LinearLayout.LayoutParams(0, WindowManager.LayoutParams.WRAP_CONTENT, 1f))

        val screenBtn = Button(this).apply {
            text = "识屏"
            isAllCaps = false
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = XiaoAiOverlayTheme.primaryPillDrawable(this@FloatingAssistantService, 999, palette.ripple)
            setPadding(dp(12), 0, dp(12), 0)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setOnClickListener {
                HapticScheduler.fallbackPerformHaptic(this, "click")
                triggerQuickPrompt("请调用截屏识图（ocr.read）看看当前屏幕内容，并用简短清晰的话总结给我喵")
            }
        }
        screenOcrButton = screenBtn

        val speakBtn = XiaoAiOverlayTheme.createCircleIconButton(
            context = this,
            icon = XiaoAiIconKind.SPEAKER,
            fill = palette.softBg,
            iconTint = palette.textPrimary,
            ripple = palette.ripple,
            stroke = palette.borderSubtle,
            contentDesc = "朗读最新回复"
        ) { toggleSpeakLatestReply() }
        speakButton = speakBtn

        val mainBtn = XiaoAiOverlayTheme.createCircleIconButton(
            context = this,
            icon = XiaoAiIconKind.EXPAND_MAIN,
            fill = palette.softBg,
            iconTint = palette.textPrimary,
            ripple = palette.ripple,
            stroke = palette.borderSubtle,
            contentDesc = "进入主界面"
        ) {
            collapse()
            runCatching {
                startActivity(
                    Intent(this, com.jarvis.app.MainActivity::class.java).addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    )
                )
            }
        }
        openMainButton = mainBtn

        val closeBtn = XiaoAiOverlayTheme.createCircleIconButton(
            context = this,
            icon = XiaoAiIconKind.CLOSE,
            fill = palette.softBg,
            iconTint = palette.textPrimary,
            ripple = palette.ripple,
            stroke = palette.borderSubtle,
            contentDesc = "收起悬浮窗"
        ) {
            val snap = FloatingAssistantController.snapshot
            if (isRunActive() || snap.busy) {
                compactProgress(snap)
            } else {
                collapse()
            }
        }
        collapseButton = closeBtn

        header.addView(screenBtn, LinearLayout.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, dp(30)).apply { marginEnd = dp(6) })
        header.addView(speakBtn, LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(6) })
        header.addView(mainBtn, LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(6) })
        header.addView(closeBtn, LinearLayout.LayoutParams(dp(30), dp(30)))

        // 顶栏支持左右移动与向下轻扫收起底部浮窗
        var panelDownX = 0f
        var panelDownY = 0f
        var panelOriginX = 0
        var panelOriginY = 0
        var panelCollapsedBySwipe = false
        val dragTouchListener = View.OnTouchListener { _, event ->
            val window = params ?: return@OnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    panelDownX = event.rawX; panelDownY = event.rawY
                    panelOriginX = window.x; panelOriginY = window.y
                    panelCollapsedBySwipe = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (panelCollapsedBySwipe) return@OnTouchListener true
                    val dx = (event.rawX - panelDownX).toInt()
                    val dy = (event.rawY - panelDownY).toInt()
                    if (dy > dp(72) && abs(dy) > abs(dx)) {
                        panelCollapsedBySwipe = true
                        collapse()
                        return@OnTouchListener true
                    }
                    window.x = panelOriginX + dx
                    window.y = (panelOriginY - dy).coerceAtLeast(dp(8))
                    runCatching { windowManager.updateViewLayout(content, window) }
                    true
                }
                else -> false
            }
        }
        handlePill.setOnTouchListener(dragTouchListener)
        header.setOnTouchListener(dragTouchListener)
        root.addView(header)

        // 2. 动态进度胶囊（空闲时完全隐藏）
        progressText = TextView(this).apply {
            setTextColor(palette.accent)
            textSize = 11.5f
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = rounded(palette.accentSoft, 14)
            visibility = View.GONE
        }
        root.addView(progressText, LinearLayout.LayoutParams(-1, WindowManager.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(12), 0, dp(12), dp(6))
        })

        // 3. 主 App 风格聊天气泡滚动区（助手带头像玻璃气泡 + 用户渐变气泡）
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            background = ColorDrawable(Color.TRANSPARENT)
            isVerticalScrollBarEnabled = false
        }
        chatScrollView = scroll
        val msgList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(6))
        }
        messageListLayout = msgList
        scroll.addView(msgList)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        updateChatMessagesUi()

        // 4. 切回原应用提示胶囊（仅需要时显示）
        returnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(8), dp(6))
            background = rounded(palette.softBg, 14, palette.border)
            visibility = View.GONE
        }
        returnLabel = TextView(this).apply {
            text = "操作完成，切回原应用？"
            setTextColor(palette.textPrimary)
            textSize = 11.5f
        }
        returnRow?.addView(returnLabel, LinearLayout.LayoutParams(0, WindowManager.LayoutParams.WRAP_CONTENT, 1f))
        returnButton = button("切回") { returnToPreviousApp() }
        val stayBtn = button("留下") { FloatingAssistantController.dismissReturnChoice() }
        returnRow?.addView(stayBtn, LinearLayout.LayoutParams(dp(46), dp(30)).apply { marginEnd = dp(4) })
        returnRow?.addView(returnButton, LinearLayout.LayoutParams(dp(48), dp(30)))
        root.addView(returnRow, LinearLayout.LayoutParams(-1, WindowManager.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(12), 0, dp(12), dp(6))
        })

        // 5. 超小爱快捷指令胶囊行（支持横向滚动，新增一键切换 AI 内置浏览器）
        val chipsScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        val chipsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(2), dp(12), dp(6))
        }
        quickChipsRow = chipsRow
        val quickActions = listOf(
            "识屏解读" to "请调用截屏识图（ocr.read）看看当前屏幕内容，并用简短清晰的话总结给我喵",
            "接管对话" to "DIRECT_TAKEOVER",
            "浏览器" to "DIRECT_BROWSER",
            "提炼重点" to "帮我提炼刚才屏幕或这段对话的关键重点",
            "记住一条" to "帮我把刚才屏幕或对话里最重要的内容记一条长期记忆"
        )
        quickActions.forEachIndexed { idx, (label, prompt) ->
            val chipBtn = Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 11.5f
                setTextColor(palette.textPrimary)
                background = XiaoAiOverlayTheme.softPillDrawable(
                    this@FloatingAssistantService,
                    fill = palette.softBg,
                    stroke = palette.border,
                    radiusDp = 999,
                    rippleColor = palette.ripple
                )
                setPadding(dp(10), 0, dp(10), 0)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setOnClickListener {
                    HapticScheduler.fallbackPerformHaptic(this, "tick")
                    when (prompt) {
                        "DIRECT_TAKEOVER" -> onTakeoverChipClicked()
                        "DIRECT_BROWSER" -> {
                            collapse()
                            AiBrowserActivity.open(this@FloatingAssistantService)
                        }
                        else -> triggerQuickPrompt(prompt)
                    }
                }
            }
            if (prompt == "DIRECT_TAKEOVER") takeoverChipButton = chipBtn
            quickChipButtons += chipBtn
            chipsRow.addView(chipBtn, LinearLayout.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, dp(28)).apply {
                if (idx < quickActions.lastIndex) marginEnd = dp(6)
            })
        }
        chipsScroll.addView(chipsRow, LinearLayout.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT))
        root.addView(chipsScroll, LinearLayout.LayoutParams(-1, WindowManager.LayoutParams.WRAP_CONTENT))

        // 6. 主 App 同款内联语音波浪识别栏（仅录音/识别中显示）
        val vBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(palette.cardBg)
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1).coerceAtLeast(1), palette.accent)
            }
            visibility = View.GONE
        }
        voiceBar = vBar
        val wf = XiaoAiVoiceWaveformView(this)
        voiceWaveformView = wf
        val vLabel = TextView(this).apply {
            text = "正在聆听 00:00"
            setTextColor(palette.textPrimary)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        voiceBarLabel = vLabel
        val vCancel = Button(this).apply {
            text = "取消"
            isAllCaps = false
            textSize = 11.5f
            setTextColor(palette.textPrimary)
            background = XiaoAiOverlayTheme.softPillDrawable(
                this@FloatingAssistantService,
                fill = palette.softBg,
                stroke = palette.border,
                radiusDp = 999,
                rippleColor = palette.ripple
            )
            setPadding(dp(10), 0, dp(10), 0)
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            setOnClickListener {
                floatingHoldVoice = false
                voiceRecorder.cancel()
                restoreBaseForegroundService()
                resetVoiceButtonUi()
            }
        }
        voiceBarCancelBtn = vCancel
        val vDone = Button(this).apply {
            text = "完成"
            isAllCaps = false
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = XiaoAiOverlayTheme.primaryPillDrawable(this@FloatingAssistantService, 999, palette.ripple)
            setPadding(dp(11), 0, dp(11), 0)
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            setOnClickListener {
                floatingHoldVoice = false
                voiceWaveformView?.setTranscribing(true)
                voiceBarLabel?.text = "正在识别语音…"
                isEnabled = false
                voiceRecorder.stopAndFinish()
            }
        }
        voiceBarDoneBtn = vDone
        vBar.addView(wf, LinearLayout.LayoutParams(dp(42), dp(22)).apply { marginEnd = dp(8) })
        vBar.addView(vLabel, LinearLayout.LayoutParams(0, WindowManager.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        vBar.addView(vCancel, LinearLayout.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, dp(28)).apply { marginEnd = dp(6) })
        vBar.addView(vDone, LinearLayout.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, dp(28)))
        root.addView(vBar, LinearLayout.LayoutParams(-1, WindowManager.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(12), 0, dp(12), dp(6))
        })

        // 7. 超级小爱单行胶囊输入栏（支持轻点说话与长按松手立即识别）
        val composer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(5), dp(6), dp(5))
            background = GradientDrawable().apply {
                setColor(palette.inputBg)
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1).coerceAtLeast(1), palette.border)
            }
        }
        composerBox = composer
        val vBtn = XiaoAiOverlayTheme.createCircleIconButton(
            context = this,
            icon = XiaoAiIconKind.MIC,
            fill = palette.softBg,
            iconTint = palette.textPrimary,
            ripple = palette.ripple,
            stroke = palette.borderSubtle,
            contentDesc = "轻点录音，长按松手识别",
            iconPadDp = 8
        ) {}
        attachSheetMicTouchHandler(vBtn)
        voiceButton = vBtn
        chatButton = null
        inputText = EditText(this).apply {
            hint = "说点什么，或长按左键说话…"
            setTextColor(palette.textPrimary)
            setHintTextColor(palette.textMuted)
            textSize = 13f
            minLines = 1
            maxLines = 3
            imeOptions = EditorInfo.IME_ACTION_SEND
            background = ColorDrawable(Color.TRANSPARENT)
            setPadding(dp(8), dp(6), dp(6), dp(6))
            setOnClickListener { focusChatInput() }
            setOnEditorActionListener { _, action, _ ->
                if (action == EditorInfo.IME_ACTION_SEND) { submitPrompt(); true } else false
            }
        }
        val stBtn = XiaoAiOverlayTheme.createCircleIconButton(
            context = this,
            icon = XiaoAiIconKind.STOP,
            fill = palette.rose,
            iconTint = Color.WHITE,
            ripple = palette.ripple,
            contentDesc = "停止当前执行",
            iconPadDp = 8
        ) { stopFloatingTask() }.apply {
            visibility = if (taskRunning) View.VISIBLE else View.GONE
        }
        stopButton = stBtn
        val sBtn = XiaoAiOverlayTheme.createCircleIconButton(
            context = this,
            icon = XiaoAiIconKind.SEND,
            fill = palette.accent,
            iconTint = Color.WHITE,
            ripple = palette.ripple,
            contentDesc = "发送",
            iconPadDp = 8
        ) { submitPrompt() }.apply {
            background = XiaoAiOverlayTheme.primaryPillDrawable(this@FloatingAssistantService, 999, palette.ripple)
        }
        sendButton = sBtn

        composer.addView(vBtn, LinearLayout.LayoutParams(dp(34), dp(34)))
        composer.addView(inputText, LinearLayout.LayoutParams(0, WindowManager.LayoutParams.WRAP_CONTENT, 1f))
        composer.addView(stBtn, LinearLayout.LayoutParams(dp(32), dp(32)).apply { rightMargin = dp(6) })
        composer.addView(sBtn, LinearLayout.LayoutParams(dp(34), dp(34)))
        root.addView(composer, LinearLayout.LayoutParams(-1, WindowManager.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(12), 0, dp(12), dp(12))
        })

        val bubble = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = "Jarvis 悬浮助手。单点打开，长按语音输入，拖动松手磁吸贴边"
        }
        bubbleView = bubble
        styleBubble(bubble)
        bubble.setOnTouchListener(makeDragListener(bubble))
        val wrap = FrameLayout(this).apply { clipChildren = false }
        val shadow = View(this).apply { background = BubbleShadowDrawable() }
        bubbleShadowView = shadow
        wrap.addView(shadow, FrameLayout.LayoutParams(-1, -1))
        wrap.addView(bubble, FrameLayout.LayoutParams(dp(appearance.sizeDp), dp(appearance.sizeDp), Gravity.CENTER))
        errorBadge = TextView(this).apply {
            text = "!"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(colors.onError)
            background = rounded(colors.error, 9, colors.panel)
            contentDescription = "出错了，点开悬浮球查看详情"
            visibility = View.GONE
        }
        wrap.addView(errorBadge, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.TOP or Gravity.END))
        root.tag = wrap
        root.addView(wrap, LinearLayout.LayoutParams(bubbleWindowPx(), bubbleWindowPx()))
        root.visibility = View.VISIBLE
        syncVoicePreferencesAsync()
        return root
    }

    private fun attachSheetMicTouchHandler(micBtn: ImageButton) {
        var heldTriggered = false
        val holdRunnable = Runnable {
            if (voiceRecorder.isRecording()) return@Runnable
            heldTriggered = true
            floatingHoldVoice = true
            HapticScheduler.fallbackPerformHaptic(micBtn, "click")
            openVoiceCapture(fromBubble = false, autoVadStop = false)
        }
        micBtn.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    heldTriggered = false
                    mainHandler.removeCallbacks(holdRunnable)
                    if (!voiceRecorder.isRecording()) {
                        mainHandler.postDelayed(holdRunnable, 280L)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.isPressed = false
                    mainHandler.removeCallbacks(holdRunnable)
                    if (heldTriggered) {
                        heldTriggered = false
                        floatingHoldVoice = false
                        if (voiceRecorder.isRecording()) {
                            voiceWaveformView?.setTranscribing(true)
                            voiceBarLabel?.text = "正在识别语音…"
                            voiceBarDoneBtn?.isEnabled = false
                            voiceRecorder.stopAndFinish()
                        }
                    } else {
                        floatingHoldVoice = false
                        HapticScheduler.fallbackPerformHaptic(v, "tick")
                        openVoiceCapture(fromBubble = false, autoVadStop = true)
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    mainHandler.removeCallbacks(holdRunnable)
                    if (heldTriggered) {
                        heldTriggered = false
                        floatingHoldVoice = false
                        voiceRecorder.cancel()
                        restoreBaseForegroundService()
                        resetVoiceButtonUi()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun triggerQuickPrompt(prompt: String) {
        if (isRunActive()) return
        inputText?.setText(prompt)
        submitPrompt()
    }

    private fun onTakeoverChipClicked() {
        val snap = VirtualDisplayController.takeoverSnapshot()
        if (snap.optBoolean("running", false)) {
            scope.launch {
                val res = VirtualDisplayController.executeCapability(
                    this@FloatingAssistantService,
                    JSONObject().put("action", "stop_takeover")
                )
                mainHandler.post {
                    appendHistory(false, res.message)
                    updateChatMessagesUi()
                    refreshTakeoverUi()
                }
            }
            return
        }
        triggerQuickPrompt("帮我接管当前正在打开的这个对话，先读一下上下文自然接话并持续帮我盯住喵")
    }

    private fun refreshTakeoverUi() {
        val snap = VirtualDisplayController.takeoverSnapshot()
        val running = snap.optBoolean("running", false)
        val palette = XiaoAiOverlayTheme.resolvePalette(this)
        val chip = takeoverChipButton
        if (chip != null) {
            if (running) {
                chip.text = "停止接管"
                chip.setTextColor(palette.rose)
                chip.background = XiaoAiOverlayTheme.softPillDrawable(
                    this, palette.roseSoft, withAlpha(palette.rose, 0x88), 999, palette.ripple
                )
            } else {
                chip.text = "接管对话"
                chip.setTextColor(palette.textPrimary)
                chip.background = XiaoAiOverlayTheme.softPillDrawable(
                    this, palette.softBg, palette.border, 999, palette.ripple
                )
            }
        }
        if (running && !taskRunning && !voiceRecorder.isRecording()) {
            val app = snap.optString("app").ifBlank { snap.optString("package") }
            val target = snap.optString("target")
            val label = if (target.isNotBlank()) "$app · $target" else app
            statusText?.text = "正在接管 · $label"
        }
    }

    private fun makeDragListener(bubble: View) = object : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var absStartLeftX = 0
        private var originY = 0
        private var moved = false
        private var longPressed = false
        private val longPress = Runnable {
            if (!moved && !longPressed) {
                longPressed = true
                bubbleGesture.reset(mainHandler)
                openVoiceCapture(fromBubble = true)
            }
        }
        override fun onTouch(view: View, event: MotionEvent): Boolean {
            val window = params ?: return false
            val screenW = resources.displayMetrics.widthPixels
            val bw = bubbleWindowPx()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    bubbleSnapAnimator?.cancel()
                    downX = event.rawX; downY = event.rawY
                    absStartLeftX = if ((window.gravity and Gravity.END) == Gravity.END) {
                        (screenW - bw - window.x).coerceAtLeast(0)
                    } else window.x
                    originY = window.y; moved = false; longPressed = false
                    mainHandler.postDelayed(longPress, 500)
                    pressDown(view)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (abs(dx) + abs(dy) > dp(8)) {
                        moved = true
                        mainHandler.removeCallbacks(longPress)
                    }
                    if (moved) {
                        window.gravity = Gravity.TOP or Gravity.START
                        window.x = (absStartLeftX + dx).coerceIn(dp(4), (screenW - bw - dp(4)).coerceAtLeast(dp(4)))
                        window.y = clampBubbleY(originY + dy)
                        bubbleY = window.y
                        bubbleMoved = true
                        runCatching { windowManager.updateViewLayout(content, window) }
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    mainHandler.removeCallbacks(longPress)
                    pressUp(view)
                    if (moved) {
                        val center = window.x + bw / 2
                        val snapLeft = center < screenW / 2
                        bubbleDockLeft = snapLeft
                        val targetLeftX = if (snapLeft) dp(10) else (screenW - bw - dp(10)).coerceAtLeast(dp(10))
                        snapBubbleToEdge(window, window.x, targetLeftX, snapLeft)
                        persistBubblePosition(bubbleY, snapLeft)
                    } else if (bubbleEdgePeeked) {
                        wakeBubbleFromEdgePeek()
                    }
                    if (!moved && !longPressed) {
                        if (pendingVoiceText != null) editPendingVoice()
                        else bubbleGesture.tap(System.currentTimeMillis(), mainHandler) { count ->
                            when (count) {
                                1 -> expand()
                                2 -> performGesture(appearance.doubleTap, appearance.doubleTapTask)
                                3 -> performGesture(appearance.tripleTap, appearance.tripleTapTask)
                            }
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPress)
                    pressUp(view)
                    if (moved) persistBubblePosition(bubbleY, bubbleDockLeft)
                    return true
                }
            }
            return false
        }
    }

    private fun snapBubbleToEdge(window: WindowManager.LayoutParams, startLeftX: Int, targetLeftX: Int, dockLeft: Boolean) {
        bubbleSnapAnimator?.cancel()
        bubbleSnapAnimator = ValueAnimator.ofInt(startLeftX, targetLeftX).apply {
            duration = 220L
            interpolator = OvershootInterpolator(0.85f)
            addUpdateListener { anim ->
                if (expanded || compactForTask) return@addUpdateListener
                window.gravity = Gravity.TOP or Gravity.START
                window.x = anim.animatedValue as Int
                runCatching { windowManager.updateViewLayout(content, window) }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (expanded || compactForTask) return
                    window.gravity = Gravity.TOP or if (dockLeft) Gravity.START else Gravity.END
                    window.x = dp(10)
                    runCatching { windowManager.updateViewLayout(content, window) }
                    scheduleBubbleEdgePeek()
                }
            })
            start()
        }
    }

    private fun expand() {
        val root = content as? LinearLayout ?: return
        val window = params ?: return
        cancelBubbleEdgePeek()
        bubbleSnapAnimator?.cancel()
        imeAvoidAnimator?.cancel()
        compactForTask = false
        overlayMode = OverlayMode.CARD
        root.visibility = View.VISIBLE
        expanded = true
        isExpandedSheetVisible = true
        acknowledgedResult = FloatingAssistantController.snapshot.result
        clearError()
        val colors = colors()
        panelBackground = panelDrawable(colors)
        root.background = panelBackground
        root.clipToOutline = true
        for (index in 0 until root.childCount) {
            val child = root.getChildAt(index)
            val keepHidden = child === root.tag || child === compactProgress || child === capsuleContainer ||
                child === voiceBar || child === progressText || child === returnRow
            child.visibility = if (keepHidden) View.GONE else View.VISIBLE
        }
        if (voiceRecorder.isRecording() && !popupRecordingActive) {
            voiceBar?.visibility = View.VISIBLE
        }
        applyExpandedPanelBounds(root, window)
        window.flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        window.alpha = 1f
        @Suppress("DEPRECATION")
        window.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        runCatching { windowManager.updateViewLayout(root, window) }
        render(FloatingAssistantController.snapshot)
        syncHistoryFromDaemonIfReady()
        syncVoicePreferencesAsync()
        startFloatingSseSync()
        root.animate().cancel()
        root.alpha = 0f
        root.scaleX = 0.94f
        root.scaleY = 0.94f
        root.translationY = dp(36).toFloat()
        root.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .translationY(0f)
            .setDuration(250L)
            .setInterpolator(OvershootInterpolator(0.85f))
            .start()
    }

    private fun applyExpandedPanelBounds(root: View, window: WindowManager.LayoutParams) {
        val dm = resources.displayMetrics
        val spec = computeExpandedPanelSpec(dm.widthPixels, dm.heightPixels, contentAreaHeight(), dm.density)
        window.width = spec.widthPx
        window.height = spec.heightPx
        window.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        window.x = 0
        window.y = spec.bottomMarginPx
        root.clipToOutline = true
    }

    private fun isRunActive(): Boolean = taskRunning || daemonRemoteRunning

    private fun updateRunControlsUi() {
        val activeRun = isRunActive()
        voiceButton?.isEnabled = true
        chatButton?.isEnabled = !FloatingAssistantController.snapshot.busy && !activeRun
        sendButton?.isEnabled = true
        screenOcrButton?.isEnabled = !FloatingAssistantController.snapshot.busy && !activeRun
        stopButton?.visibility = if (activeRun) View.VISIBLE else View.GONE
        inputText?.hint = if (activeRun) {
            "执行中：可直接发消息补充调整…"
        } else {
            "说点什么，或长按左键说话…"
        }
        if (daemonRemoteRunning && !taskRunning && !voiceRecorder.isRecording()) {
            statusText?.text = "主界面/后台执行中 · 可直接发消息调整"
        }
    }

    private fun startFloatingSseSync() {
        stopFloatingSseSync()
        sseDisposer = DaemonClient.subscribeEvents(this) { eventName, eventSid ->
            if (!expanded) return@subscribeEvents
            if (eventName == "active_session_changed") {
                if (eventSid.isNotBlank()) activeDaemonSessionId = eventSid
                if (!taskRunning) {
                    mainHandler.removeCallbacks(sseRefreshRunnable)
                    mainHandler.postDelayed(sseRefreshRunnable, 120L)
                }
                return@subscribeEvents
            }
            val currentSid = activeDaemonSessionId
            if (!currentSid.isNullOrBlank() && eventSid.isNotBlank() && eventSid != currentSid) {
                return@subscribeEvents
            }
            when (eventName) {
                "run_start", "run_steered" -> {
                    mainHandler.post {
                        if (expanded && !taskRunning) {
                            daemonRemoteRunning = true
                            updateRunControlsUi()
                        }
                    }
                    if (!taskRunning) {
                        mainHandler.removeCallbacks(sseRefreshRunnable)
                        mainHandler.postDelayed(sseRefreshRunnable, 150L)
                    }
                }
                "message_done", "run_error" -> {
                    mainHandler.post {
                        if (!taskRunning) {
                            daemonRemoteRunning = false
                            updateRunControlsUi()
                            statusText?.text = "隐身识屏 · 可继续对话"
                        }
                    }
                    if (!taskRunning) {
                        mainHandler.removeCallbacks(sseRefreshRunnable)
                        mainHandler.postDelayed(sseRefreshRunnable, 120L)
                    }
                }
                "run_aborted", "user_message", "session_compacted" -> {
                    if (!taskRunning) {
                        mainHandler.removeCallbacks(sseRefreshRunnable)
                        mainHandler.postDelayed(sseRefreshRunnable, 150L)
                    }
                }
            }
        }
    }

    private fun stopFloatingSseSync() {
        mainHandler.removeCallbacks(sseRefreshRunnable)
        sseDisposer?.invoke()
        sseDisposer = null
    }

    private fun syncHistoryFromDaemonIfReady() {
        if (taskRunning) return
        scope.launch {
            if (!DaemonClient.isHealthy(600)) return@launch
            val sid = DaemonClient.resolveActiveSessionId(this@FloatingAssistantService) ?: return@launch
            val snapshot = DaemonClient.loadSessionHistory(this@FloatingAssistantService, sid, limit = 20) ?: return@launch
            mainHandler.post {
                if (!taskRunning) {
                    activeDaemonSessionId = sid
                    daemonRemoteRunning = snapshot.running
                    history.clear()
                    snapshot.messages.takeLast(20).forEach { (isUser, msg) -> history += isUser to msg }
                    persistHistorySnapshot()
                    updateChatMessagesUi()
                    updateRunControlsUi()
                    if (!snapshot.running && statusText?.text?.toString()?.contains("主界面/后台执行中") == true) {
                        statusText?.text = "隐身识屏 · 可继续对话"
                    }
                }
            }
        }
    }

    private fun collapse() {
        val root = content as? LinearLayout ?: return
        val window = params ?: return
        if (voiceRecorder.isRecording()) {
            voiceRecorder.cancel()
            restoreBaseForegroundService()
            resetVoiceButtonUi()
        }
        stopFloatingSseSync()
        cancelBubbleEdgePeek()
        bubbleSnapAnimator?.cancel()
        imeAvoidAnimator?.cancel()
        root.animate().cancel()
        root.alpha = 1f
        root.scaleX = 1f
        root.scaleY = 1f
        root.translationY = 0f
        expanded = false
        isExpandedSheetVisible = false
        compactForTask = false
        overlayMode = OverlayMode.BUBBLE
        root.visibility = View.VISIBLE
        hideKeyboard()
        root.background = ColorDrawable(Color.TRANSPARENT)
        root.clipToOutline = false
        val bubble = root.tag as? View
        for (index in 0 until root.childCount) {
            root.getChildAt(index).visibility = if (root.getChildAt(index) === bubble) View.VISIBLE else View.GONE
        }
        window.width = bubbleWindowPx()
        window.height = bubbleWindowPx()
        window.gravity = Gravity.TOP or if (bubbleDockLeft) Gravity.START else Gravity.END
        window.x = dp(10)
        bubbleY = clampBubbleY(if (bubbleY >= 0) bubbleY else defaultBubbleY())
        window.y = bubbleY
        window.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        window.alpha = 1f
        inputText?.clearFocus()
        runCatching { windowManager.updateViewLayout(root, window) }
        // 键盘还开着时先让开输入区；键盘收起后这次调用会把气泡放回用户位置。
        applyBubblePosition(force = true)
        scheduleBubbleEdgePeek()
    }

    private fun compactProgress(state: FloatingAssistantSnapshot) {
        val root = content as? LinearLayout ?: return
        val window = params ?: return
        cancelBubbleEdgePeek()
        if (!compactForTask) {
            hideKeyboard()
            inputText?.clearFocus()
        }
        compactForTask = true
        expanded = false
        isExpandedSheetVisible = false
        overlayMode = OverlayMode.CAPSULE
        root.visibility = View.VISIBLE
        root.background = ColorDrawable(android.graphics.Color.TRANSPARENT)
        root.clipToOutline = false
        for (index in 0 until root.childCount) {
            root.getChildAt(index).visibility = if (root.getChildAt(index) === capsuleContainer) View.VISIBLE else View.GONE
        }
        val headline = "Jarvis · ${operationLabel(state.operation.ifBlank { "执行中" })}"
        val stepLine = if (state.attemptedOperations > 0) {
            "步骤 ${state.completedOperations}/${state.attemptedOperations} · 点此展开/插话"
        } else {
            state.taskLabel.ifBlank { "点击展开卡片或随时插话" }
        }
        capsuleTitleText?.text = headline
        capsuleSubText?.text = stepLine
        compactProgress?.text = "$headline  ${state.completedOperations}/${state.attemptedOperations}"
        val dm = resources.displayMetrics
        window.width = FloatingOverlayGeometry.computeCapsuleWidthPx(dm.widthPixels, dm.density, headline, stepLine)
        window.height = dp(FloatingOverlayGeometry.CAPSULE_HEIGHT_DP)
        window.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        window.x = 0
        window.y = FloatingOverlayGeometry.computeImeAvoidedY(
            desiredY = dp(FloatingOverlayGeometry.SAFE_GAP_DP),
            overlayHeightPx = window.height,
            contentHeightPx = contentAreaHeight(),
            imeHeightPx = imeHeight,
            statusBarGuardPx = dp(FloatingOverlayGeometry.SAFE_GAP_DP),
            keyboardGapPx = dp(FloatingOverlayGeometry.SAFE_GAP_DP)
        )
        // 可交互胶囊：允许用户点击文字展开卡片/插话，或点停止/收起
        window.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        window.alpha = 0.96f
        runCatching { windowManager.updateViewLayout(root, window) }
        android.util.Log.i("JarvisFloating", "capsule progress: ${state.taskLabel} ${state.operation}")
    }

    private fun scheduleBubbleEdgePeek() {
        mainHandler.removeCallbacks(bubbleEdgePeekRunnable)
        if (overlayMode != OverlayMode.BUBBLE || expanded || compactForTask) return
        mainHandler.postDelayed(bubbleEdgePeekRunnable, FloatingOverlayGeometry.BUBBLE_EDGE_PEEK_IDLE_MS)
    }

    private fun cancelBubbleEdgePeek() {
        mainHandler.removeCallbacks(bubbleEdgePeekRunnable)
        if (bubbleEdgePeeked) {
            bubbleEdgePeeked = false
            params?.let { w ->
                if (overlayMode == OverlayMode.BUBBLE) {
                    w.x = dp(10)
                    w.alpha = 1f
                    runCatching { windowManager.updateViewLayout(content, w) }
                }
            }
        }
    }

    private fun wakeBubbleFromEdgePeek() {
        cancelBubbleEdgePeek()
        scheduleBubbleEdgePeek()
    }

    private fun applyBubbleEdgePeek() {
        if (overlayMode != OverlayMode.BUBBLE || expanded || compactForTask || stealthHidden) return
        val root = content ?: return
        val window = params ?: return
        bubbleEdgePeeked = true
        val startX = window.x
        val targetX = FloatingOverlayGeometry.computeEdgePeekX(bubbleWindowPx())
        bubbleSnapAnimator?.cancel()
        bubbleSnapAnimator = ValueAnimator.ofInt(startX, targetX).apply {
            duration = FloatingOverlayGeometry.IME_AVOID_ANIM_MS
            addUpdateListener { anim ->
                if (overlayMode != OverlayMode.BUBBLE || !bubbleEdgePeeked) return@addUpdateListener
                window.x = anim.animatedValue as Int
                window.alpha = 1f - 0.28f * anim.animatedFraction
                runCatching { windowManager.updateViewLayout(root, window) }
            }
            start()
        }
    }

    private fun applyCapsuleImeAvoidance() {
        if (overlayMode != OverlayMode.CAPSULE) return
        val root = content ?: return
        val window = params ?: return
        val targetY = FloatingOverlayGeometry.computeImeAvoidedY(
            desiredY = window.y,
            overlayHeightPx = window.height,
            contentHeightPx = contentAreaHeight(),
            imeHeightPx = imeHeight,
            statusBarGuardPx = dp(FloatingOverlayGeometry.SAFE_GAP_DP),
            keyboardGapPx = dp(FloatingOverlayGeometry.SAFE_GAP_DP)
        )
        animateWindowY(root, window, targetY)
    }

    private fun applyCardImeAvoidance() {
        if (overlayMode != OverlayMode.CARD) return
        val root = content ?: return
        val window = params ?: return
        val dm = resources.displayMetrics
        val spec = computeExpandedPanelSpec(dm.widthPixels, dm.heightPixels, contentAreaHeight(), dm.density)
        val targetBottom = if (imeHeight > 0) imeHeight + dp(FloatingOverlayGeometry.SAFE_GAP_DP) else spec.bottomMarginPx
        animateWindowY(root, window, targetBottom)
    }

    private fun animateWindowY(root: View, window: WindowManager.LayoutParams, targetY: Int) {
        if (window.y == targetY) return
        imeAvoidAnimator?.cancel()
        imeAvoidAnimator = ValueAnimator.ofInt(window.y, targetY).apply {
            duration = FloatingOverlayGeometry.IME_AVOID_ANIM_MS
            addUpdateListener { anim ->
                window.y = anim.animatedValue as Int
                runCatching { windowManager.updateViewLayout(root, window) }
            }
            start()
        }
    }

    /**
     * 执行无障碍/屏幕操作时自动最小化悬浮窗：
     * 1. 收起展开卡片/胶囊并关闭软键盘，避免遮挡目标 App 界面；
     * 2. 贴边半藏 + 透传触摸（FLAG_NOT_TOUCHABLE），避免无障碍点击误触自己。
     */
    private fun minimizeForAccessibilityTask(operationName: String = "") {
        val root = content as? LinearLayout ?: return
        val window = params ?: return
        mainHandler.removeCallbacks(restoreTouchAfterA11yRunnable)
        mainHandler.removeCallbacks(bubbleEdgePeekRunnable)
        autoMinimizedForAccessibility = true
        if (expanded || compactForTask) {
            stopFloatingSseSync()
            hideKeyboard()
            inputText?.clearFocus()
        }
        bubbleSnapAnimator?.cancel()
        imeAvoidAnimator?.cancel()
        root.animate().cancel()
        root.alpha = 1f
        root.scaleX = 1f
        root.scaleY = 1f
        root.translationY = 0f
        expanded = false
        isExpandedSheetVisible = false
        compactForTask = false
        overlayMode = OverlayMode.BUBBLE
        bubbleEdgePeeked = true
        root.visibility = View.VISIBLE
        root.background = ColorDrawable(Color.TRANSPARENT)
        root.clipToOutline = false
        val bubble = root.tag as? View
        for (index in 0 until root.childCount) {
            root.getChildAt(index).visibility = if (root.getChildAt(index) === bubble) View.VISIBLE else View.GONE
        }
        val size = bubbleWindowPx()
        window.width = size
        window.height = size
        window.gravity = Gravity.TOP or if (bubbleDockLeft) Gravity.START else Gravity.END
        window.x = FloatingOverlayGeometry.computeEdgePeekX(size)
        bubbleY = clampBubbleY(if (bubbleY >= 0) bubbleY else defaultBubbleY())
        window.y = imeAvoidY(bubbleY)
        window.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        window.alpha = 0.45f
        runCatching { windowManager.updateViewLayout(root, window) }
        android.util.Log.i("JarvisFloating", "auto-minimized for accessibility op=$operationName")
    }

    private fun scheduleRestoreAfterAccessibility(delayMs: Long = 1500L) {
        mainHandler.removeCallbacks(restoreTouchAfterA11yRunnable)
        mainHandler.postDelayed(restoreTouchAfterA11yRunnable, delayMs.coerceAtLeast(150L))
    }

    private fun restoreBubbleTouchabilityAfterAccessibility() {
        if (!autoMinimizedForAccessibility) return
        if (FloatingAssistantController.snapshot.accessibilityActive || taskRunning) return
        autoMinimizedForAccessibility = false
        if (overlayMode != OverlayMode.BUBBLE || expanded || compactForTask) return
        val root = content ?: return
        val window = params ?: return
        bubbleEdgePeeked = false
        window.x = dp(10)
        window.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        window.alpha = 1f
        runCatching { windowManager.updateViewLayout(root, window) }
        scheduleBubbleEdgePeek()
    }

    private fun styleBubble(bubble: ImageView) {
        val customBitmap = CustomArtworkStore.loadBitmap(this, CustomArtworkStore.Slot.FLOATING_AVATAR)
        if (customBitmap != null) {
            bubble.setImageBitmap(customBitmap)
        } else {
            bubble.setImageResource(colors().avatarRes)
        }
        val radius = when (appearance.shape) {
            FloatingShape.Circle -> appearance.sizeDp / 2f
            FloatingShape.Rounded -> appearance.sizeDp * .28f
            FloatingShape.Square -> 5f
        }
        bubble.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dp(radius.toInt()).toFloat())
            }
        }
        bubble.clipToOutline = true
        bubble.invalidateOutline()
        bubbleShadowView?.let { shadow ->
            shadow.background = BubbleShadowDrawable()
            shadow.invalidate()
        }
    }

    private fun colors(): FloatingThemeColors =
        themeColors ?: FloatingThemePalette.read(this).also { themeColors = it }

    /**
     * 主题可能在设置页被切走（装配代理写 jarvis_config/theme_id）。每次 render 重读一次缓存里的
     * SharedPreferences，themeId 变了就整套重上色，没变 immediate 返回。
     */
    private fun syncTheme(): Boolean {
        val next = FloatingThemePalette.read(this)
        if (next.themeId == themeColors?.themeId && next.mode == themeColors?.mode && panelBackground != null) return false
        themeColors = next
        applyTheme(next)
        return true
    }

    private fun updateChatMessagesUi(streamingAssistantText: String? = null) {
        val list = messageListLayout ?: return
        val colors = colors()
        val palette = XiaoAiOverlayTheme.paletteFor(colors.mode == ThemeMode.DARK)
        list.removeAllViews()

        val items = mutableListOf<Pair<Boolean, String>>()
        items += history.takeLast(20)
        if (!streamingAssistantText.isNullOrBlank()) {
            items += false to streamingAssistantText
        }

        val customAvatarBmp = CustomArtworkStore.loadBitmap(this, CustomArtworkStore.Slot.FLOATING_AVATAR)

        fun buildMiniAvatar(sizeDp: Int): FrameLayout {
            val sizePx = dp(sizeDp)
            val ring = FrameLayout(this).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    XiaoAiOverlayTheme.IRIDESCENT_RIM
                ).apply { shape = GradientDrawable.OVAL }
                val p = dp(1).coerceAtLeast(2)
                setPadding(p, p, p, p)
            }
            val img = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                if (customAvatarBmp != null) setImageBitmap(customAvatarBmp) else setImageResource(colors.avatarRes)
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setOval(0, 0, view.width, view.height)
                    }
                }
                clipToOutline = true
            }
            ring.addView(img, FrameLayout.LayoutParams(-1, -1))
            ring.layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
            return ring
        }

        if (items.isEmpty()) {
            val emptyCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = GradientDrawable().apply {
                    setColor(palette.cardBg)
                    cornerRadius = dp(18).toFloat()
                    setStroke(dp(1).coerceAtLeast(1), palette.border)
                }
            }
            val head = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            head.addView(buildMiniAvatar(26), LinearLayout.LayoutParams(dp(26), dp(26)).apply { marginEnd = dp(8) })
            val hello = TextView(this).apply {
                text = "Hi，我在听喵"
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(palette.textPrimary)
            }
            head.addView(hello)
            val desc = TextView(this).apply {
                text = "点右上「识屏」可隐身读取当前画面，轻点或按住左下麦克风即可直接语音交互。"
                textSize = 12f
                setTextColor(palette.textMuted)
                setLineSpacing(dp(3).toFloat(), 1f)
                setPadding(0, dp(6), 0, 0)
            }
            emptyCard.addView(head)
            emptyCard.addView(desc)
            list.addView(emptyCard, LinearLayout.LayoutParams(-1, WindowManager.LayoutParams.WRAP_CONTENT))
        } else {
            items.forEachIndexed { idx, (isUser, msgText) ->
                val rowWrap = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = if (isUser) Gravity.END else Gravity.BOTTOM
                }
                if (!isUser) {
                    val av = buildMiniAvatar(24)
                    rowWrap.addView(av, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(8) })
                }
                val bubbleView = TextView(this).apply {
                    text = msgText
                    textSize = 13f
                    setLineSpacing(dp(2).toFloat(), 1f)
                    maxWidth = if (isUser) dp(292) else dp(282)
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    if (isUser) {
                        setTextColor(Color.WHITE)
                        background = GradientDrawable(
                            GradientDrawable.Orientation.TL_BR,
                            intArrayOf(0xFF4F6EF7.toInt(), 0xFF7C5CFF.toInt())
                        ).apply {
                            val r = dp(18).toFloat()
                            val tail = dp(5).toFloat()
                            cornerRadii = floatArrayOf(r, r, r, r, tail, tail, r, r)
                        }
                    } else {
                        setTextColor(palette.textPrimary)
                        val r = dp(18).toFloat()
                        val tail = dp(5).toFloat()
                        background = GradientDrawable().apply {
                            setColor(palette.cardBg)
                            setStroke(dp(1).coerceAtLeast(1), palette.border)
                            cornerRadii = floatArrayOf(tail, tail, r, r, r, r, r, r)
                        }
                    }
                }
                rowWrap.addView(bubbleView, LinearLayout.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT))
                list.addView(rowWrap, LinearLayout.LayoutParams(-1, WindowManager.LayoutParams.WRAP_CONTENT).apply {
                    if (idx < items.lastIndex) bottomMargin = dp(8)
                })
            }
        }
        chatScrollView?.post { chatScrollView?.fullScroll(View.FOCUS_DOWN) }
    }

    private fun applyTheme(colors: FloatingThemeColors) {
        val palette = XiaoAiOverlayTheme.paletteFor(colors.mode == ThemeMode.DARK)
        panelBackground = panelDrawable(colors)
        applyPanelBackground()
        headerRow?.background = ColorDrawable(Color.TRANSPARENT)
        handlePillView?.background = rounded(palette.handleColor, 4)
        titleText?.setTextColor(palette.textPrimary)
        statusText?.setTextColor(palette.textMuted)
        composerBox?.background = GradientDrawable().apply {
            setColor(palette.inputBg)
            cornerRadius = dp(24).toFloat()
            setStroke(dp(1).coerceAtLeast(1), palette.border)
        }
        voiceBar?.background = GradientDrawable().apply {
            setColor(palette.cardBg)
            cornerRadius = dp(18).toFloat()
            setStroke(dp(1).coerceAtLeast(1), palette.accent)
        }
        voiceBarLabel?.setTextColor(palette.textPrimary)
        voiceBarCancelBtn?.apply {
            setTextColor(palette.textPrimary)
            background = XiaoAiOverlayTheme.softPillDrawable(
                this@FloatingAssistantService, palette.softBg, palette.border, 999, palette.ripple
            )
        }
        voiceBarDoneBtn?.apply {
            setTextColor(Color.WHITE)
            background = XiaoAiOverlayTheme.primaryPillDrawable(this@FloatingAssistantService, 999, palette.ripple)
        }
        progressText?.apply {
            setTextColor(palette.accent)
            background = rounded(palette.accentSoft, 14)
        }
        compactProgress?.apply {
            setTextColor(palette.textPrimary)
            background = XiaoAiOverlayTheme.softPillDrawable(
                this@FloatingAssistantService, palette.cardBg, palette.border, 16, palette.ripple
            )
        }
        returnRow?.background = rounded(palette.softBg, 14, palette.border)
        returnLabel?.setTextColor(palette.textPrimary)
        inputText?.apply {
            setTextColor(palette.textPrimary)
            setHintTextColor(palette.textMuted)
            background = ColorDrawable(Color.TRANSPARENT)
        }
        themedButtons.forEach { restyleButton(it, colors) }
        quickChipButtons.forEach { chip ->
            chip.setTextColor(palette.textPrimary)
            chip.background = XiaoAiOverlayTheme.softPillDrawable(
                this, palette.softBg, palette.border, 999, palette.ripple
            )
        }
        updateSpeakButtonUi(VoicePlaybackManager.isSpeaking())
        openMainButton?.let {
            XiaoAiOverlayTheme.styleCircleIconButton(
                it, this, XiaoAiIconKind.EXPAND_MAIN, palette.softBg, palette.textPrimary, palette.ripple, palette.borderSubtle
            )
        }
        collapseButton?.let {
            XiaoAiOverlayTheme.styleCircleIconButton(
                it, this, XiaoAiIconKind.CLOSE, palette.softBg, palette.textPrimary, palette.ripple, palette.borderSubtle
            )
        }
        stopButton?.let {
            XiaoAiOverlayTheme.styleCircleIconButton(
                it, this, XiaoAiIconKind.STOP, palette.rose, Color.WHITE, palette.ripple
            )
        }
        sendButton?.let {
            XiaoAiOverlayTheme.styleCircleIconButton(
                it, this, XiaoAiIconKind.SEND, palette.accent, Color.WHITE, palette.ripple
            )
            it.background = XiaoAiOverlayTheme.primaryPillDrawable(this, 999, palette.ripple)
        }
        if (!voiceRecorder.isRecording()) {
            resetVoiceButtonUi()
        }
        errorBadge?.apply {
            setTextColor(colors.onError)
            background = rounded(colors.error, 9, colors.panel)
        }
        bubbleView?.let { styleBubble(it) }
        updateChatMessagesUi(if (taskRunning) activeStreamingText else null)
        refreshTakeoverUi()
    }

    /** 只有展开态才让面板底色可见；折叠/进度态下 root 必须是透明的（否则会挡住下面应用）。 */
    private fun applyPanelBackground() {
        val root = content as? LinearLayout ?: return
        if (!expanded) return
        root.background = panelBackground
        root.clipToOutline = true
    }

    private fun restyleButton(button: Button, colors: FloatingThemeColors) {
        button.setTextColor(colors.title)
        button.background = pressable(colors.buttonFill, 12, colors.ripple)
    }

    private fun pressDown(view: View) {
        view.animate().scaleX(0.94f).scaleY(0.94f).setDuration(120).start()
    }

    private fun pressUp(view: View) {
        view.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
    }

    private fun markError(message: String) {
        if (message == errorText) return
        errorText = message
        errorBadge?.visibility = View.VISIBLE
        errorBadge?.contentDescription = "出错：${message.take(40)}。点开悬浮球查看详情"
    }

    private fun clearError() {
        if (errorText == null && errorBadge?.visibility == View.GONE) return
        errorText = null
        errorBadge?.visibility = View.GONE
        errorBadge?.contentDescription = "出错了，点开悬浮球查看详情"
    }

    /** 折叠态才看得见气泡；错误文案只能落在角标上。 */
    private fun updateErrorBadge(state: FloatingAssistantSnapshot) {
        if (state.busy || state.result.isBlank()) return
        if (looksLikeError(state.result)) {
            if (state.result != acknowledgedResult) markError(state.result)
        } else if (errorText != null) {
            acknowledgedResult = state.result
            clearError()
        }
    }

    private fun looksLikeError(value: String): Boolean = ERROR_HINTS.any { value.contains(it) }

    private fun refreshAppearance() {
        syncTheme()
        appearance = FloatingAssistantPreferences.load(this)
        if (applyBubbleSize() != null) bubbleView?.let { styleBubble(it) }
        if (!expanded) collapse()
    }

    /**
     * 折叠态的气泡层级是 root(LinearLayout) → wrap(FrameLayout) → bubble(ImageView) + errorBadge。
     * 尺寸必须两层一起改，且各自按父容器的 LayoutParams 类型取参数——气泡的 lp 是 FrameLayout 的，
     * 拿它去强转 LinearLayout.LayoutParams 会抛 ClassCastException 直接打死进程。
     * @return 尺寸更新后的气泡；气泡尚未创建时返回 null。
     */
    private fun applyBubbleSize(): ImageView? {
        val bubble = bubbleView ?: return null
        val size = dp(appearance.sizeDp)
        val windowSize = bubbleWindowPx()
        val wrap = bubble.parent as? View
        if (wrap != null) {
            val wrapLp = wrap.layoutParams as? LinearLayout.LayoutParams
                ?: LinearLayout.LayoutParams(windowSize, windowSize)
            wrapLp.width = windowSize
            wrapLp.height = windowSize
            wrap.layoutParams = wrapLp
        }
        val bubbleLp = bubble.layoutParams as? FrameLayout.LayoutParams
            ?: FrameLayout.LayoutParams(size, size, Gravity.CENTER)
        bubbleLp.width = size
        bubbleLp.height = size
        bubbleLp.gravity = Gravity.CENTER
        bubble.layoutParams = bubbleLp
        return bubble
    }

    private fun screenHeightPx(): Int = resources.displayMetrics.heightPixels

    /**
     * 气泡可移动区间 = [statusBar 下沿, 导航栏上沿]，即系统栏之间的内容区（全屏自由拖动）。
     * overlay 窗口不带 FLAG_LAYOUT_IN_SCREEN，y 原点就是内容区顶（statusBar 下沿），
     * 所以区间下界为 0、上界为「内容区高 - 气泡高」；insets 取不到时退化为整屏高。
     */
    private fun contentAreaHeight(): Int {
        val screen = screenHeightPx()
        val available = screen - statusBarOffset() - navigationBarHeight()
        return available.coerceAtLeast(dp(120))
    }

    /**
     * overlay 窗口的 y 原点就是 statusBar 下沿（系统把窗口 fit 在系统栏之间），所以顶偏移要按
     * 「视图实际落点 - params.y」反推：rootWindowInsets 对 overlay 窗口报 0（insets 已被父 frame 吃掉）。
     */
    private fun statusBarOffset(): Int {
        val root = content ?: return 0
        val window = params ?: return 0
        return runCatching {
            val loc = IntArray(2)
            root.getLocationOnScreen(loc)
            (loc[1] - window.y).coerceIn(0, dp(160))
        }.getOrDefault(0)
    }

    /** 导航栏高度：insets 报了真实值就用它，否则读系统维度资源（overlay 上 insets 常为 0）。 */
    private fun navigationBarHeight(): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bottom = runCatching {
                content?.rootWindowInsets?.getInsets(WindowInsets.Type.navigationBars())?.bottom ?: 0
            }.getOrDefault(0)
            if (bottom > 0) return bottom
        }
        return runCatching {
            val id = resources.getIdentifier("navigation_bar_height", "dimen", "android")
            if (id > 0) resources.getDimensionPixelSize(id) else 0
        }.getOrDefault(0)
    }

    private fun bubbleRange(): IntRange {
        val size = bubbleWindowPx()
        return 0..(contentAreaHeight() - size).coerceAtLeast(0)
    }

    /** 默认停靠点：内容区 62% 处（气泡垂直居中于该点）。只在用户没拖过时使用。 */
    private fun defaultBubbleY(): Int {
        val height = contentAreaHeight()
        val size = bubbleWindowPx()
        return ((height * DEFAULT_DOCK_RATIO).toInt() - size / 2).coerceIn(bubbleRange())
    }

    private fun clampBubbleY(value: Int): Int = value.coerceIn(bubbleRange())

    /**
     * 键盘弹出时给气泡挑一侧让位：键盘上沿之上 或 屏幕顶侧，取离用户位置更近的一侧。
     * 只改窗口的临时 y，不写回 bubbleY —— 键盘收起后气泡回到用户原来的位置。
     */
    private fun imeAvoidY(desired: Int): Int {
        val keyboard = imeHeight
        val height = contentAreaHeight()
        if (keyboard <= 0 || keyboard >= height) return desired
        val size = bubbleWindowPx()
        val aboveKeyboard = (height - keyboard - size - dp(8)).coerceIn(bubbleRange())
        val topSide = bubbleRange().first
        return if (abs(desired - aboveKeyboard) <= abs(desired - topSide)) aboveKeyboard else topSide
    }

    private fun restoreBubblePosition() {
        val prefs = getSharedPreferences(POSITION_PREFS, Context.MODE_PRIVATE)
        bubbleMoved = prefs.getBoolean(KEY_BUBBLE_MOVED, false)
        bubbleDockLeft = prefs.getBoolean(KEY_BUBBLE_LEFT, false)
        val saved = prefs.getInt(KEY_BUBBLE_Y, -1)
        bubbleY = if (bubbleMoved && saved >= 0) clampBubbleY(saved) else defaultBubbleY()
    }

    private fun persistBubblePosition(y: Int, dockLeft: Boolean = bubbleDockLeft) {
        getSharedPreferences(POSITION_PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_BUBBLE_MOVED, true)
            .putBoolean(KEY_BUBBLE_LEFT, dockLeft)
            .putInt(KEY_BUBBLE_Y, y)
            .apply()
    }

    /** 折叠态下把气泡放到 [用户位置 › 键盘避让] 算出的窗口 y；展开/进度态不管（窗口尺寸另有语义）。 */
    private fun applyBubblePosition(force: Boolean = false, animate: Boolean = false) {
        if (expanded || compactForTask) return
        val window = params ?: return
        val root = content ?: return
        bubbleY = clampBubbleY(if (bubbleY >= 0) bubbleY else defaultBubbleY())
        val next = imeAvoidY(bubbleY)
        val expectedGravity = Gravity.TOP or if (bubbleDockLeft) Gravity.START else Gravity.END
        if (force) android.util.Log.i("JarvisFloating", "bubble y=" + next + " left=" + bubbleDockLeft + " user=" + bubbleY + " ime=" + imeHeight)
        if (!force && window.y == next && window.gravity == expectedGravity) return
        window.gravity = expectedGravity
        if (animate && window.y != next) {
            animateWindowY(root, window, next)
        } else {
            window.y = next
            runCatching { windowManager.updateViewLayout(root, window) }
        }
    }

    private fun performGesture(action: FloatingGestureAction, task: String) {
        when (action) {
            FloatingGestureAction.None -> Unit
            FloatingGestureAction.Hide -> {
                content?.visibility = View.GONE
                hiddenUntil = System.currentTimeMillis() + appearance.hideSeconds * 1000L
                mainHandler.postDelayed({
                    if (System.currentTimeMillis() >= hiddenUntil) content?.visibility = View.VISIBLE
                }, appearance.hideSeconds * 1000L)
            }
            FloatingGestureAction.Rotate -> bubbleView?.animate()?.rotationBy(360f)?.setDuration(550)?.start()
            FloatingGestureAction.Task -> if (task.isNotBlank()) {
                expand()
                inputText?.setText(task)
                submitPrompt()
            } else FloatingAssistantController.reportLaunchFailure("请先在设置中填写该手势的任务内容")
        }
    }

    private fun stageVoiceResult(transcript: String) {
        attachWindow()
        pendingVoiceSubmit?.let(mainHandler::removeCallbacks)
        pendingVoiceSubmit = null
        pendingVoiceText = null
        expand()
        val clean = transcript.take(4000).trim()
        if (clean.isEmpty()) return
        if (voiceAutoSendEnabled) {
            inputText?.setText(clean)
            statusText?.text = if (taskRunning) "已识别语音，正在发送调整指令…" else "已识别语音，正在发送…"
            submitPrompt()
        } else {
            val prev = inputText?.text?.toString().orEmpty()
            val combined = if (prev.isBlank()) clean else "$prev $clean"
            inputText?.setText(combined)
            inputText?.setSelection(combined.length)
            statusText?.text = if (taskRunning) "执行中：可直接发送调整" else "已识别语音，可直接编辑或发送"
            focusChatInput()
        }
    }

    private fun editPendingVoice() {
        pendingVoiceSubmit?.let(mainHandler::removeCallbacks)
        pendingVoiceSubmit = null
        val text = pendingVoiceText.orEmpty()
        pendingVoiceText = null
        bubbleView?.animate()?.scaleX(1f)?.scaleY(1f)?.setDuration(180)?.start()
        expand()
        inputText?.setText(text)
        inputText?.setSelection(text.length)
        focusChatInput()
    }

    private fun stopFloatingTask() {
        floatingRunSeq.incrementAndGet()
        activeStreamCancel?.invoke()
        activeStreamCancel = null
        val cachedSid = activeDaemonSessionId
        taskRunning = false
        daemonRemoteRunning = false
        activeStreamingText = null
        updateRunControlsUi()
        updateChatMessagesUi()
        statusText?.text = "已停止当前执行"
        scope.launch {
            val sid = cachedSid ?: DaemonClient.resolveActiveSessionId(this@FloatingAssistantService)
            if (!sid.isNullOrBlank()) {
                DaemonClient.abortActiveRun(this@FloatingAssistantService, sid)
            }
        }
    }

    private fun submitPrompt() {
        val prompt = inputText?.text?.toString()?.trim().orEmpty()
        if (prompt.isBlank()) {
            statusText?.text = "请输入消息后再发送。"
            markError("请输入消息后再发送")
            return
        }
        if (prompt.length > 4000) {
            statusText?.text = "任务太长，请控制在 4000 字以内。"
            markError("任务太长，未发送")
            return
        }
        inputText?.setText("")
        hideKeyboard()
        inputText?.clearFocus()
        clearError()
        val jealousy = JealousyManager(this)
        if (jealousy.isSulking()) {
            appendHistory(true, prompt)
            val coax = jealousy.tryCoax(prompt)
            if (!coax.forgiven) {
                appendHistory(false, coax.replyMessage)
                updateChatMessagesUi()
                statusText?.text = "吃醋罢工中 · 请输入安慰语句哄好 TA"
                val appCtx = applicationContext
                scope.launch {
                    DaemonClient.appendToActiveSession(appCtx, "user", prompt, "jealousy")
                    DaemonClient.appendToActiveSession(appCtx, "assistant", coax.replyMessage, "jealousy")
                }
                return
            }
        } else {
            val observed = jealousy.observeUserPrompt(prompt)
            if (observed.sulking) {
                appendHistory(true, prompt)
                val strikeMsg = "吃醋生气了（${observed.reason}）！现在罢工暂停操作，除非在输入框里输入温柔的安慰话哄好我！"
                appendHistory(false, strikeMsg)
                updateChatMessagesUi()
                statusText?.text = "吃醋罢工中 · 请输入安慰语句哄好 TA"
                val appCtx = applicationContext
                scope.launch {
                    DaemonClient.appendToActiveSession(appCtx, "user", prompt, "jealousy")
                    DaemonClient.appendToActiveSession(appCtx, "assistant", strikeMsg, "jealousy")
                }
                return
            }
        }
        CompanionMemoryStore.at(this).autoCaptureFromUserPrompt(prompt)
        val wasRunning = isRunActive()
        val mySeq = floatingRunSeq.incrementAndGet()
        if (wasRunning) {
            activeStreamCancel?.invoke()
            activeStreamCancel = null
        }
        daemonRemoteRunning = false
        taskRunning = true
        val initialHint = if (wasRunning) "已发送调整指令，正在衔接处理喵…" else "正在隐身准备与思考喵…"
        activeStreamingText = initialHint
        android.util.Log.i("JarvisFloating", "small-window message accepted (${prompt.length} chars, wasRunning=$wasRunning)")
        updateRunControlsUi()
        appendHistory(true, prompt)
        updateChatMessagesUi(initialHint)
        statusText?.text = if (wasRunning) "已发送调整指令…" else "思考中…"
        scope.launch {
            val daemonReply = runCatching {
                if (DaemonClient.isHealthy(800)) {
                    val sid = DaemonClient.resolveActiveSessionId(this@FloatingAssistantService)
                    if (sid != null) {
                        activeDaemonSessionId = sid
                        var hasContentToken = false
                        var lastThinkingUiAt = 0L
                        DaemonClient.sendChatAndStream(
                            context = this@FloatingAssistantService,
                            sessionId = sid,
                            prompt = prompt,
                            source = "floating",
                            onDelta = { partial ->
                                hasContentToken = partial.isNotEmpty()
                                if (mySeq == floatingRunSeq.get()) {
                                    mainHandler.post {
                                        if (mySeq == floatingRunSeq.get()) {
                                            activeStreamingText = partial
                                            updateChatMessagesUi(partial)
                                        }
                                    }
                                }
                            },
                            onThinking = { thinking ->
                                val now = System.currentTimeMillis()
                                if (!hasContentToken && mySeq == floatingRunSeq.get() && now - lastThinkingUiAt >= 200L) {
                                    lastThinkingUiAt = now
                                    val preview = thinking.trim().replace(Regex("\\s+"), " ").takeLast(60)
                                    val len = thinking.length
                                    mainHandler.post {
                                        if (!hasContentToken && mySeq == floatingRunSeq.get()) {
                                            statusText?.text = "正在思考…（${len}字）"
                                            val hint = if (preview.isNotEmpty()) "思考中：$preview" else "正在思考…"
                                            activeStreamingText = hint
                                            updateChatMessagesUi(hint)
                                        }
                                    }
                                }
                            },
                            onTool = { toolName ->
                                if (mySeq == floatingRunSeq.get()) {
                                    mainHandler.post {
                                        if (mySeq == floatingRunSeq.get()) {
                                            statusText?.text = "正在执行 $toolName..."
                                            if (FloatingAssistantController.isAccessibilityInterferingOperation(toolName)) {
                                                minimizeForAccessibilityTask(toolName)
                                            }
                                        }
                                    }
                                }
                            },
                            onCancelHook = { cancelFn ->
                                if (mySeq == floatingRunSeq.get()) {
                                    activeStreamCancel = cancelFn
                                } else {
                                    cancelFn()
                                }
                            }
                        )
                    } else null
                } else null
            }.getOrNull()

            if (mySeq != floatingRunSeq.get()) return@launch

            val response = daemonReply ?: runCatching {
                if (FloatingAssistantController.snapshot.busy) {
                    "当前本地工具忙且守护进程暂不可达，请稍后再试或点停止。"
                } else {
                    val task = RemoteTask(
                        id = UUID.randomUUID().toString(),
                        sessionId = "floating-local",
                        prompt = buildPromptWithHistory(prompt),
                        state = RemoteTaskState.RUNNING,
                        result = "",
                        createdAt = System.currentTimeMillis(),
                        updatedAt = System.currentTimeMillis()
                    )
                    DeviceTaskCoordinator.run("悬浮窗对话") {
                        RemoteTaskAgent(this@FloatingAssistantService).run(task, allowDeviceControl = true, source = TaskSource.FLOATING)
                    }
                }
            }.getOrElse { error -> "任务失败：${error.message ?: error.javaClass.simpleName}" }
            mainHandler.post {
                if (mySeq != floatingRunSeq.get()) return@post
                activeStreamCancel = null
                activeStreamingText = null
                appendHistory(false, response)
                taskRunning = false
                daemonRemoteRunning = false
                if (autoMinimizedForAccessibility) {
                    scheduleRestoreAfterAccessibility(450L)
                }
                updateRunControlsUi()
                updateChatMessagesUi()
                statusText?.text = "隐身识屏 · 可继续对话"
                if (daemonReply != null) {
                    syncHistoryFromDaemonIfReady()
                }
                if (voiceAutoSpeakEnabled && response.isNotBlank() && !looksLikeError(response)) {
                    speakFloatingText(response)
                }
            }
        }
    }

    private fun buildPromptWithHistory(prompt: String): String = buildString {
        if (history.size > 1) {
            appendLine("小窗对话最近消息：")
            history.dropLast(1).takeLast(10).forEach { (user, text) ->
                appendLine("${if (user) "用户" else "Jarvis"}：${text.take(1200)}")
            }
            appendLine("请延续上下文回答，并优先使用可用的 Jarvis 工具完成明确任务。")
        }
        append("用户当前请求：").append(prompt)
    }

    private fun persistHistorySnapshot() {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_HISTORY, JSONArray().apply {
            history.forEach { (isUser, text) -> put(JSONObject().put("user", isUser).put("text", text)) }
        }.toString()).apply()
    }

    private fun appendHistory(user: Boolean, value: String) {
        history += user to value.take(1800)
        while (history.size > 20) history.removeAt(0)
        persistHistorySnapshot()
    }

    private fun loadHistory() {
        val json = getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_HISTORY, "[]") ?: "[]"
        runCatching { JSONArray(json) }.getOrNull()?.let { items ->
            for (index in 0 until items.length()) {
                val item = items.optJSONObject(index) ?: continue
                val text = item.optString("text").take(1800)
                if (text.isNotBlank()) history += item.optBoolean("user") to text
            }
        }
        while (history.size > 20) history.removeAt(0)
    }

    private fun historyText(): String = history.joinToString("\n\n") { (user, text) ->
        "${if (user) "你" else "Jarvis"}：$text"
    }

    private fun render(state: FloatingAssistantSnapshot) {
        syncTheme()
        bubbleView?.let { styleBubble(it) }
        // 主题切换/重组也会走 render：只有用户没拖过才回默认位，拖过的仅做区间 clamp，位置不回弹。
        if (!bubbleMoved) bubbleY = defaultBubbleY()
        applyBubblePosition()
        updateErrorBadge(state)
        val allowKeepOpenForOcr = state.taskLabel == "悬浮窗对话" && state.operation == "ocr.read" && !state.hadAccessibilityOperation
        val shouldAutoMinimizeA11y = !allowKeepOpenForOcr && (
            state.accessibilityActive ||
                (state.busy && (state.hadAccessibilityOperation || FloatingAssistantController.isAccessibilityInterferingOperation(state.operation)))
            )
        if (shouldAutoMinimizeA11y) {
            minimizeForAccessibilityTask(state.operation.ifBlank { state.taskLabel })
            return
        }
        if (autoMinimizedForAccessibility && !state.accessibilityActive && !state.busy && !taskRunning) {
            scheduleRestoreAfterAccessibility(1200L)
        }
        if (state.taskLabel == "本机对话") {
            if (compactForTask || expanded) collapse()
            return
        }
        if (state.busy && state.taskLabel != "悬浮窗对话") {
            if (compactForTask || expanded) collapse()
            return
        }
        if (compactForTask) {
            collapse()
            if (state.taskLabel == "悬浮窗对话" && !state.busy) expand()
        }
        val activeRun = isRunActive()
        if (!activeRun || state.busy) {
            statusText?.text = when {
                state.busy -> "执行中 · ${state.taskLabel}"
                state.result.isNotBlank() -> "隐身识屏 · 可继续对话"
                else -> "隐身识屏 · 随时待命"
            }
        }
        val progMsg = when {
            state.busy && state.operation.isNotBlank() -> "● ${operationLabel(state.operation)} (${state.completedOperations}/${state.attemptedOperations})"
            state.busy -> "◌ 正在连接 Jarvis…"
            else -> ""
        }
        progressText?.text = progMsg
        progressText?.visibility = if (expanded && progMsg.isNotBlank()) View.VISIBLE else View.GONE
        if (taskRunning) {
            updateChatMessagesUi(activeStreamingText)
        }
        returnRow?.visibility = if (expanded && state.showReturnChoice) View.VISIBLE else View.GONE
        val returnPackage = state.returnPackage
        returnButton?.isEnabled = !returnPackage.isNullOrBlank()
        if (state.showReturnChoice && returnPackage.isNullOrBlank()) {
            returnButton?.text = "未找到原应用"
        } else returnButton?.text = "切回原应用"
        updateRunControlsUi()
        refreshTakeoverUi()
        if (state.busy && state.taskLabel == "悬浮窗对话" && !expanded) expand()
    }

    private fun returnToPreviousApp() {
        val packageName = FloatingAssistantController.snapshot.returnPackage
        if (packageName.isNullOrBlank()) {
            FloatingAssistantController.reportLaunchFailure("没有记录到可返回的原应用")
            return
        }
        FloatingAssistantController.dismissReturnChoice()
        if (ForegroundAppTracker.launch(this, packageName)) {
            // Keep the assistant available for the next task, but collapse it so
            // the app the user chose to return to is unobstructed.
            collapse()
        } else {
            FloatingAssistantController.reportLaunchFailure("无法切回原应用；它可能已卸载或没有可恢复的入口")
        }
    }

    private fun openMainActivity(action: FloatingLaunchAction) {
        val target = Intent(this, com.jarvis.app.MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(com.jarvis.app.MainActivity.EXTRA_FLOATING_ACTION, action.name)
        }
        runCatching { startActivity(target) }.onFailure {
            FloatingAssistantController.reportLaunchFailure("无法打开 Jarvis：${it.message ?: "系统拒绝"}")
        }
    }

    private fun startBaseForegroundService() {
        val fgType = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), fgType)
        }.onFailure {
            startForeground(NOTIFICATION_ID, buildNotification())
        }
    }

    private fun tryUpgradeMicrophoneForegroundService(): Boolean {
        if (Build.VERSION.SDK_INT < 34) return true
        if (!VoiceRecorderEngine.hasRecordPermission(this)) return false
        return runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
            true
        }.getOrDefault(false)
    }

    private fun restoreBaseForegroundService() {
        if (Build.VERSION.SDK_INT >= 34) {
            runCatching {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            }
        }
    }

    private fun syncVoicePreferencesAsync() {
        scope.launch {
            if (!DaemonClient.isHealthy(600)) return@launch
            val st = DaemonClient.getVoiceStatus(this@FloatingAssistantService)
            val cfg = st?.optJSONObject("settings")
            if (cfg != null) {
                voiceAutoSpeakEnabled = cfg.optBoolean("voiceAutoSpeak", false)
                voiceAutoSendEnabled = cfg.optBoolean("voiceAutoSend", false)
            }
            val fullSettings = DaemonClient.getSettings(this@FloatingAssistantService)
            val themeMode = (fullSettings?.optString("themeMode")?.takeIf { it.isNotBlank() }
                ?: cfg?.optString("themeMode")?.takeIf { it.isNotBlank() })?.trim()?.lowercase()
            if ((themeMode == "light" || themeMode == "dark") &&
                FloatingThemePalette.syncModeOverride(this@FloatingAssistantService, themeMode)
            ) {
                mainHandler.post {
                    if (syncTheme()) applyBubblePosition(force = true)
                }
            }
        }
    }

    private fun updateSpeakButtonUi(speaking: Boolean) {
        val btn = speakButton ?: return
        val palette = XiaoAiOverlayTheme.resolvePalette(this)
        if (speaking) {
            XiaoAiOverlayTheme.styleCircleIconButton(
                btn, this, XiaoAiIconKind.STOP, palette.accentSoft, palette.accent, palette.ripple, palette.accent
            )
        } else {
            XiaoAiOverlayTheme.styleCircleIconButton(
                btn, this, XiaoAiIconKind.SPEAKER, palette.softBg, palette.textPrimary, palette.ripple, palette.borderSubtle
            )
        }
    }

    private fun toggleSpeakLatestReply() {
        if (VoicePlaybackManager.isSpeaking()) {
            VoicePlaybackManager.stop()
            updateSpeakButtonUi(false)
            statusText?.text = "隐身识屏 · 已停止朗读"
            return
        }
        val latest = history.lastOrNull { !it.first && it.second.isNotBlank() }?.second.orEmpty().trim()
        if (latest.isBlank()) {
            statusText?.text = "暂无可朗读的回复"
            return
        }
        speakFloatingText(latest)
    }

    private fun speakFloatingText(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        updateSpeakButtonUi(true)
        statusText?.text = "正在准备语音播报…"
        VoicePlaybackManager.speak(
            context = this,
            text = clean
        ) { st, _, info ->
            mainHandler.post {
                when (st) {
                    VoicePlaybackManager.PlayState.LOADING -> {
                        updateSpeakButtonUi(true)
                        statusText?.text = "正在合成语音…"
                    }
                    VoicePlaybackManager.PlayState.PLAYING -> {
                        updateSpeakButtonUi(true)
                        statusText?.text = "正在语音播报（点右上停止）"
                    }
                    VoicePlaybackManager.PlayState.IDLE -> {
                        updateSpeakButtonUi(false)
                        if (!taskRunning && !voiceRecorder.isRecording()) {
                            statusText?.text = "隐身识屏 · 可继续对话"
                        }
                    }
                    VoicePlaybackManager.PlayState.ERROR -> {
                        updateSpeakButtonUi(false)
                        statusText?.text = "播报失败：${info.take(28)}"
                    }
                }
            }
        }
    }

    private fun resetVoiceButtonUi() {
        val palette = XiaoAiOverlayTheme.resolvePalette(this)
        voiceBar?.visibility = View.GONE
        voiceWaveformView?.setTranscribing(false)
        voiceWaveformView?.setLevel(0.15f)
        voiceBarDoneBtn?.isEnabled = true
        voiceBarDoneBtn?.visibility = View.VISIBLE
        voiceButton?.let { btn ->
            btn.isEnabled = true
            XiaoAiOverlayTheme.styleCircleIconButton(
                btn, this, XiaoAiIconKind.MIC, palette.softBg, palette.textPrimary, palette.ripple, palette.borderSubtle
            )
        }
    }

    private fun launchVoiceActivityFallback(targetPopup: Boolean = false) {
        if (targetPopup) {
            prankOverlayView?.visibility = View.GONE
            FloatingVoiceActivity.popupDismissCallback = {
                mainHandler.post { prankOverlayView?.visibility = View.VISIBLE }
            }
        } else {
            if (expanded) collapse()
            FloatingAssistantController.rememberVoiceOrigin()
        }
        val target = Intent(this, FloatingVoiceActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(FloatingVoiceActivity.EXTRA_TARGET_POPUP, targetPopup)
        }
        runCatching { startActivity(target) }.onFailure {
            if (targetPopup) {
                FloatingVoiceActivity.popupResultCallback = null
                FloatingVoiceActivity.popupDismissCallback = null
                prankOverlayView?.visibility = View.VISIBLE
            } else {
                FloatingAssistantController.clearVoiceOrigin()
            }
            FloatingAssistantController.reportLaunchFailure("无法打开语音捕捉：${it.message ?: "系统拒绝"}")
        }
    }

    private fun openVoiceCapture(fromBubble: Boolean = true, autoVadStop: Boolean = true) {
        VoicePlaybackManager.stop()
        updateSpeakButtonUi(false)

        if (voiceRecorder.isRecording() && !popupRecordingActive) {
            voiceWaveformView?.setTranscribing(true)
            voiceBarLabel?.text = "正在识别语音…"
            voiceBarDoneBtn?.isEnabled = false
            voiceRecorder.stopAndFinish()
            return
        }

        if (fromBubble || !expanded || !VoiceRecorderEngine.hasRecordPermission(this) || !tryUpgradeMicrophoneForegroundService()) {
            launchVoiceActivityFallback(targetPopup = false)
            return
        }

        val palette = XiaoAiOverlayTheme.resolvePalette(this)
        popupRecordingActive = false
        var handedOffToActivity = false
        val started = voiceRecorder.start(this, autoVadStop = autoVadStop, object : VoiceRecorderEngine.Listener {
            override fun onStarted() {
                voiceButton?.let { btn ->
                    XiaoAiOverlayTheme.styleCircleIconButton(
                        btn, this@FloatingAssistantService, XiaoAiIconKind.STOP, 0xFFE11D48.toInt(), Color.WHITE, palette.ripple
                    )
                }
                voiceBar?.visibility = View.VISIBLE
                voiceBarDoneBtn?.visibility = View.VISIBLE
                voiceBarDoneBtn?.isEnabled = true
                voiceWaveformView?.setLevel(0.18f)
                voiceBarLabel?.text = if (floatingHoldVoice) "松开立即识别 00:00" else "正在聆听 00:00"
                statusText?.text = if (floatingHoldVoice) "正在按住说话…" else "正在聆听… 停顿自动识别"
            }

            override fun onLevel(level: Float, durationMs: Long) {
                val secs = (durationMs / 1000).toInt()
                val timeStr = String.format(Locale.US, "%02d:%02d", secs / 60, secs % 60)
                voiceWaveformView?.setLevel(level)
                voiceBarLabel?.text = "${if (floatingHoldVoice) "松开立即识别" else "正在聆听"} $timeStr"
            }

            override fun onBackgroundSilenced() {
                if (handedOffToActivity) return
                handedOffToActivity = true
                floatingHoldVoice = false
                voiceRecorder.cancel()
                restoreBaseForegroundService()
                resetVoiceButtonUi()
                statusText?.text = "正在切换到前台语音窗…"
                launchVoiceActivityFallback(targetPopup = false)
            }

            override fun onFinished(wavBytes: ByteArray, durationMs: Long) {
                restoreBaseForegroundService()
                if (handedOffToActivity) return
                floatingHoldVoice = false
                voiceBar?.visibility = View.VISIBLE
                voiceWaveformView?.setTranscribing(true)
                voiceBarLabel?.text = "正在识别语音…"
                voiceBarDoneBtn?.visibility = View.GONE
                statusText?.text = "正在识别语音内容…"
                scope.launch {
                    val res = DaemonClient.transcribeVoice(this@FloatingAssistantService, wavBytes)
                    val ok = res.optBoolean("ok", false)
                    val text = res.optString("text", "").trim()
                    val errMsg = res.optString("hint").ifBlank { res.optString("error", "未识别到语音") }
                    mainHandler.post {
                        resetVoiceButtonUi()
                        if (ok && text.isNotEmpty()) {
                            statusText?.text = "已识别语音（${res.optString("provider", "")}）"
                            if (voiceAutoSendEnabled) {
                                inputText?.setText(text)
                                submitPrompt()
                            } else {
                                val prev = inputText?.text?.toString().orEmpty()
                                val combined = if (prev.isBlank()) text else "$prev $text"
                                inputText?.setText(combined)
                                inputText?.setSelection(combined.length)
                                focusChatInput()
                            }
                        } else {
                            statusText?.text = errMsg.take(36)
                        }
                    }
                }
            }

            override fun onCancelled() {
                restoreBaseForegroundService()
                floatingHoldVoice = false
                if (!handedOffToActivity) {
                    resetVoiceButtonUi()
                    statusText?.text = "已取消语音输入"
                }
            }

            override fun onError(message: String) {
                restoreBaseForegroundService()
                floatingHoldVoice = false
                if (handedOffToActivity) return
                resetVoiceButtonUi()
                statusText?.text = message.take(36)
            }
        })
        if (!started) {
            restoreBaseForegroundService()
            launchVoiceActivityFallback(targetPopup = false)
        }
    }

    private fun focusChatInput() {
        val field = inputText ?: return
        setWindowFocusable(true)
        field.requestFocus()
        field.post {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            imm?.showSoftInput(field, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun hideKeyboard() {
        val view = inputText ?: return
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager ?: return
        imm.hideSoftInputFromWindow(view.windowToken, 0)
    }

    private fun setWindowFocusable(focusable: Boolean) {
        val root = content ?: return
        val window = params ?: return
        window.flags = if (focusable) {
            window.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            window.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        runCatching { windowManager.updateViewLayout(root, window) }
    }

    private fun findScroll(view: View): ScrollView? {
        if (view is ScrollView) return view
        if (view is android.view.ViewGroup) for (index in 0 until view.childCount) {
            findScroll(view.getChildAt(index))?.let { return it }
        }
        return null
    }

    private fun removeWindow() {
        content?.let { view -> runCatching { windowManager.removeView(view) } }
        content = null
        params = null
        isWindowAttached = false
    }

    private fun button(text: String, action: () -> Unit) = Button(this).apply {
        val colors = colors()
        this.text = text
        isAllCaps = false
        textSize = 11f
        setTextColor(colors.title)
        background = pressable(colors.buttonFill, 12, colors.ripple)
        setPadding(dp(4), 0, dp(4), 0)
        themedButtons += this
        setOnClickListener {
            HapticScheduler.fallbackPerformHaptic(this, "tick")
            action()
        }
    }

    /** 超级小爱柔光玻璃面板：使用与主 App 统一的双端明暗玻璃 + 虹彩流光描边。 */
    private fun panelDrawable(colors: FloatingThemeColors): Drawable =
        XiaoAiOverlayTheme.glassPanelDrawable(
            context = this,
            palette = XiaoAiOverlayTheme.paletteFor(colors.mode == ThemeMode.DARK),
            cornerDp = 26
        )

    /** 投影外扩的像素：气泡窗口比气泡本体四周各多出这么多，柔影就画在这一圈里。 */
    private fun shadowPadPx(): Int = dp(7)

    /** 气泡窗口边长：气泡本体 + 两侧投影留白。 */
    private fun bubbleWindowPx(): Int = dp(appearance.sizeDp) + shadowPadPx() * 2

    /**
     * 气泡的柔光投影：自绘径向渐变，中心实心暗、到窗口边缘渐隐成全透明。
     * 只有气泡外的那一圈 [shadowPadPx] 会露出来，所以观感是一层淡淡的浮起感，不是描边。
     */
    private inner class BubbleShadowDrawable : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun draw(canvas: Canvas) {
            val pad = shadowPadPx().toFloat()
            val cx = bounds.exactCenterX()
            // 光从上方来，阴影整体下沉一点点，浮起感才自然。
            val cy = bounds.exactCenterY() + pad * 0.28f
            val outer = minOf(bounds.width(), bounds.height()) / 2f
            val fadeStart = ((outer - pad) / outer).coerceIn(0.5f, 0.97f)
            paint.shader = RadialGradient(
                cx, cy, outer,
                intArrayOf(SHADOW_CORE, SHADOW_CORE, Color.TRANSPARENT),
                floatArrayOf(0f, fadeStart, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, outer, paint)
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter }
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun liquidGlassCard(baseColor: Int, radiusDp: Int, strokeColor: Int): GradientDrawable {
        val alphaTop = ((Color.alpha(baseColor) * 0.94f).toInt()).coerceIn(180, 238)
        val alphaBottom = ((Color.alpha(baseColor) * 0.78f).toInt()).coerceIn(150, 212)
        val top = Color.argb(
            alphaTop,
            (Color.red(baseColor) + 22).coerceAtMost(255),
            (Color.green(baseColor) + 26).coerceAtMost(255),
            (Color.blue(baseColor) + 36).coerceAtMost(255)
        )
        val bottom = Color.argb(
            alphaBottom,
            Color.red(baseColor),
            Color.green(baseColor),
            Color.blue(baseColor)
        )
        return GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(top, bottom)).apply {
            cornerRadius = dp(radiusDp).toFloat()
            setStroke((resources.displayMetrics.density * 1.25f).toInt().coerceAtLeast(2), strokeColor)
        }
    }

    private fun rounded(color: Int, radiusDp: Int, strokeColor: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
        if (strokeColor != null) setStroke(dp(1), strokeColor)
    }

    /** 圆角 + 涟漪：RippleDrawable 的 mask 与内容同圆角，涟漪不会溢出到圆角外的直角区域。 */
    private fun pressable(fill: Int, radiusDp: Int, ripple: Int, strokeColor: Int? = null): Drawable =
        RippleDrawable(
            ColorStateList.valueOf(ripple),
            rounded(fill, radiusDp, strokeColor),
            rounded(0xffffffff.toInt(), radiusDp)
        )

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun operationLabel(value: String): String = when (value) {
        "accessibility.inspect" -> "读取屏幕"
        "accessibility.click" -> "点击屏幕"
        "accessibility.input" -> "输入文字"
        "accessibility.global" -> "执行系统操作"
        "accessibility.perform" -> "执行无障碍操作"
        "accessibility.swipe" -> "滑动屏幕"
        "app.launch" -> "打开应用"
        "camera.capture" -> "调用相机"
        "ocr.read" -> "识别屏幕文字"
        "notification.read" -> "读取通知"
        "root.exec" -> "运行命令"
        "runtime.tools" -> "使用运行时工具"
        "intent.open" -> "打开链接/媒体"
        "device.media" -> "控制音量/震动"
        "assistant.overlay" -> "悬浮互动/奇袭"
        "automation.manage" -> "管理自动化"
        "companion.memory" -> "读写长期记忆"
        "persona.prompts" -> "调整人格与台词"
        "phone.action" -> "刷视频/发消息/控机"
        "plugin.manage" -> "安装/管理插件"
        "virtual.screen" -> "后台虚拟屏刷视频"
        "ui.inject" -> "插入互动界面/读回复"
        "root.system" -> "系统级Root提权/守护"
        "social.watchdog" -> "查消息/代回拒/开屏质问"
        else -> value
    }

    private fun showBubblePopup(title: String, message: String) {
        val fullText = if (title.isNotBlank()) "【$title】$message" else message
        appendHistory(false, fullText)
        FloatingAssistantController.showBubbleMessage(fullText)
        expand()
        updateChatMessagesUi()
        statusText?.text = title.ifBlank { "Jarvis 主动消息" }
    }

    private data class PrankStyleSpec(
        val rimColors: IntArray,
        val badgeSoft: Int,
        val badgeFg: Int,
        val badgeLabel: String,
        val icon: XiaoAiIconKind,
        val defaultTitle: String
    )

    private fun showPrankOverlay(style: String, title: String, message: String, durationMs: Long) {
        dismissPrankOverlay()
        val palette = XiaoAiOverlayTheme.resolvePalette(this)
        val dynamic = PersonaPromptManager(this).loadDynamicPrompts()
        val spec = when (style.lowercase()) {
            "ghost" -> PrankStyleSpec(
                XiaoAiOverlayTheme.GHOST_RIM, palette.redSoft, palette.red, "奇袭提醒", XiaoAiIconKind.ALERT, "背后凉飕飕…"
            )
            "glitch" -> PrankStyleSpec(
                XiaoAiOverlayTheme.GLITCH_RIM, palette.accentSoft, palette.accent, "系统接入", XiaoAiIconKind.BOLT, "系统已被接管！"
            )
            "sweet" -> PrankStyleSpec(
                XiaoAiOverlayTheme.ROSE_RIM, palette.roseSoft, palette.rose, "贴贴互动", XiaoAiIconKind.HEART, "突袭贴贴~"
            )
            else -> PrankStyleSpec(
                XiaoAiOverlayTheme.IRIDESCENT_RIM, palette.accentSoft, palette.accent, "Jarvis 提醒", XiaoAiIconKind.SPARKLE, dynamic.prankDefaultTitle
            )
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(22), dp(20), dp(22), dp(18))
            background = XiaoAiOverlayTheme.glassPanelDrawable(this@FloatingAssistantService, palette, 24, spec.rimColors)
            alpha = 0f
            scaleX = 0.88f
            scaleY = 0.88f
            setOnClickListener { dismissPrankOverlay() }
        }
        val iconBadge = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            val p = dp(10)
            setPadding(p, p, p, p)
            setImageDrawable(XiaoAiVectorIconDrawable(spec.icon, spec.badgeFg, resources.displayMetrics.density))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(spec.badgeSoft)
            }
        }
        val chip = XiaoAiOverlayTheme.createStyleBadge(this, spec.badgeLabel, spec.badgeSoft, spec.badgeFg)
        val titleView = TextView(this).apply {
            text = title.ifBlank { spec.defaultTitle }
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.textPrimary)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(6))
        }
        val bodyView = TextView(this).apply {
            text = message.ifBlank { dynamic.prankDefaultMessage }
            textSize = 13.5f
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextColor(palette.textMuted)
            gravity = Gravity.CENTER
        }
        val hintView = TextView(this).apply {
            text = "轻触屏幕立刻收起"
            textSize = 11f
            setTextColor(palette.textMuted)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = rounded(palette.softBg, 999, palette.borderSubtle)
        }
        card.addView(iconBadge, LinearLayout.LayoutParams(dp(44), dp(44)))
        card.addView(chip, LinearLayout.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        card.addView(titleView)
        card.addView(bodyView)
        card.addView(hintView, LinearLayout.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
        })

        val lp = WindowManager.LayoutParams(
            minOf(dp(336), (resources.displayMetrics.widthPixels - dp(32)).coerceAtLeast(dp(248))),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }
        runCatching {
            windowManager.addView(card, lp)
            prankOverlayView = card
            card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(190).start()
            appendHistory(false, "${title.ifBlank { spec.defaultTitle }}：${bodyView.text}")
            val dismiss = Runnable { dismissPrankOverlay() }
            prankDismissRunnable = dismiss
            mainHandler.postDelayed(dismiss, durationMs)
        }.onFailure {
            FloatingAssistantController.reportLaunchFailure("无法展示特效浮层：${it.message}")
        }
    }

    private fun dismissPrankOverlay() {
        prankDismissRunnable?.let(mainHandler::removeCallbacks)
        prankDismissRunnable = null
        FloatingVoiceActivity.popupResultCallback = null
        FloatingVoiceActivity.popupDismissCallback = null
        if (popupRecordingActive) {
            popupRecordingActive = false
            voiceRecorder.cancel()
            restoreBaseForegroundService()
        }
        val view = prankOverlayView ?: return
        prankOverlayView = null
        runCatching { windowManager.removeView(view) }
    }

    private fun appendPopupVoiceText(targetInput: EditText, spokenText: String) {
        val clean = spokenText.trim()
        if (clean.isEmpty()) return
        val prev = targetInput.text?.toString().orEmpty()
        val combined = if (prev.isBlank()) clean else "$prev $clean"
        targetInput.setText(combined)
        targetInput.setSelection(combined.length)
        targetInput.requestFocus()
    }

    private fun bindPopupVoiceButton(
        micBtn: ImageButton,
        targetInput: EditText,
        feedbackView: TextView,
        palette: XiaoAiOverlayPalette,
        idleFill: Int,
        idleTint: Int
    ) {
        fun resetMic() {
            popupRecordingActive = false
            XiaoAiOverlayTheme.styleCircleIconButton(
                micBtn, this, XiaoAiIconKind.MIC, idleFill, idleTint, palette.ripple, palette.borderSubtle
            )
        }

        fun launchPopupActivity() {
            FloatingVoiceActivity.popupResultCallback = { text ->
                mainHandler.post {
                    appendPopupVoiceText(targetInput, text)
                    feedbackView.setTextColor(palette.accent)
                    feedbackView.text = "已填入语音识别内容"
                    feedbackView.visibility = View.VISIBLE
                }
            }
            launchVoiceActivityFallback(targetPopup = true)
        }

        micBtn.setOnClickListener {
            HapticScheduler.fallbackPerformHaptic(micBtn, "tick")
            VoicePlaybackManager.stop()
            if (voiceRecorder.isRecording() && popupRecordingActive) {
                feedbackView.setTextColor(palette.accent)
                feedbackView.text = "正在识别语音…"
                feedbackView.visibility = View.VISIBLE
                voiceRecorder.stopAndFinish()
                return@setOnClickListener
            }
            if (voiceRecorder.isRecording()) {
                voiceRecorder.cancel()
                restoreBaseForegroundService()
                resetVoiceButtonUi()
            }
            if (!VoiceRecorderEngine.hasRecordPermission(this) || !tryUpgradeMicrophoneForegroundService()) {
                launchPopupActivity()
                return@setOnClickListener
            }
            var handedOff = false
            popupRecordingActive = true
            val started = voiceRecorder.start(this, autoVadStop = true, object : VoiceRecorderEngine.Listener {
                override fun onStarted() {
                    XiaoAiOverlayTheme.styleCircleIconButton(
                        micBtn, this@FloatingAssistantService, XiaoAiIconKind.STOP, 0xFFE11D48.toInt(), Color.WHITE, palette.ripple
                    )
                    feedbackView.setTextColor(palette.accent)
                    feedbackView.text = "正在聆听… 停顿自动识别"
                    feedbackView.visibility = View.VISIBLE
                }

                override fun onLevel(level: Float, durationMs: Long) {
                    val secs = (durationMs / 1000).toInt()
                    feedbackView.text = String.format(Locale.US, "正在聆听 %02d:%02d（再点结束）", secs / 60, secs % 60)
                }

                override fun onBackgroundSilenced() {
                    if (handedOff) return
                    handedOff = true
                    voiceRecorder.cancel()
                    restoreBaseForegroundService()
                    resetMic()
                    launchPopupActivity()
                }

                override fun onFinished(wavBytes: ByteArray, durationMs: Long) {
                    restoreBaseForegroundService()
                    if (handedOff) return
                    resetMic()
                    feedbackView.setTextColor(palette.accent)
                    feedbackView.text = "正在识别语音…"
                    feedbackView.visibility = View.VISIBLE
                    scope.launch {
                        val res = DaemonClient.transcribeVoice(this@FloatingAssistantService, wavBytes)
                        val ok = res.optBoolean("ok", false)
                        val text = res.optString("text", "").trim()
                        val errMsg = res.optString("hint").ifBlank { res.optString("error", "未识别到语音") }
                        mainHandler.post {
                            if (ok && text.isNotEmpty()) {
                                appendPopupVoiceText(targetInput, text)
                                feedbackView.setTextColor(palette.accent)
                                feedbackView.text = "已填入语音识别内容"
                                feedbackView.visibility = View.VISIBLE
                            } else {
                                feedbackView.setTextColor(palette.red)
                                feedbackView.text = errMsg.take(36)
                                feedbackView.visibility = View.VISIBLE
                            }
                        }
                    }
                }

                override fun onCancelled() {
                    restoreBaseForegroundService()
                    if (!handedOff) resetMic()
                }

                override fun onError(message: String) {
                    restoreBaseForegroundService()
                    if (handedOff) return
                    resetMic()
                    feedbackView.setTextColor(palette.red)
                    feedbackView.text = message.take(36)
                    feedbackView.visibility = View.VISIBLE
                }
            })
            if (!started) {
                restoreBaseForegroundService()
                resetMic()
                launchPopupActivity()
            }
        }
    }

    /**
     * 吃醋生气霸屏拦截框：主 App 风格玫瑰柔光玻璃弹窗，支持文字与语音哄好校验。
     */
    private fun showJealousyLockWindow(reason: String) {
        dismissPrankOverlay()
        val palette = XiaoAiOverlayTheme.resolvePalette(this)
        val dynamic = PersonaPromptManager(this).loadDynamicPrompts()
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(22), dp(20), dp(22), dp(18))
            background = XiaoAiOverlayTheme.glassPanelDrawable(
                this@FloatingAssistantService, palette, 26, XiaoAiOverlayTheme.ROSE_RIM
            )
            alpha = 0f
            scaleX = 0.90f
            scaleY = 0.90f
        }
        val avatarHalo = XiaoAiOverlayTheme.createAvatarHaloView(this, 44, XiaoAiOverlayTheme.ROSE_RIM)
        val stateBadge = XiaoAiOverlayTheme.createStyleBadge(this, "吃醋中", palette.roseSoft, palette.rose)
        val titleView = TextView(this).apply {
            text = dynamic.jealousyTitle
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.rose)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(6))
        }
        val bodyView = TextView(this).apply {
            val cleanReason = reason.ifBlank { "总是在看别人的美图、还使唤我下载别人的图" }
            text = dynamic.formatJealousyBody(cleanReason)
            textSize = 13.5f
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextColor(palette.textPrimary)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(10))
        }
        val feedbackView = TextView(this).apply {
            text = ""
            textSize = 12f
            setTextColor(palette.rose)
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(0, 0, 0, dp(8))
        }
        val inputCapsule = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(4), dp(6), dp(4))
            background = GradientDrawable().apply {
                setColor(palette.inputBg)
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1).coerceAtLeast(1), withAlpha(palette.rose, 0x66))
            }
        }
        val coaxInput = EditText(this).apply {
            hint = "输入或语音说安慰的话…"
            setTextColor(palette.textPrimary)
            setHintTextColor(palette.textMuted)
            textSize = 13f
            minLines = 1
            maxLines = 2
            imeOptions = EditorInfo.IME_ACTION_SEND
            background = ColorDrawable(Color.TRANSPARENT)
            setPadding(dp(4), dp(6), dp(6), dp(6))
        }
        val micBtn = XiaoAiOverlayTheme.createCircleIconButton(
            context = this,
            icon = XiaoAiIconKind.MIC,
            fill = palette.roseSoft,
            iconTint = palette.rose,
            ripple = palette.ripple,
            stroke = palette.borderSubtle,
            contentDesc = "语音哄好 TA",
            iconPadDp = 8
        ) {}
        bindPopupVoiceButton(micBtn, coaxInput, feedbackView, palette, palette.roseSoft, palette.rose)
        inputCapsule.addView(coaxInput, LinearLayout.LayoutParams(0, WindowManager.LayoutParams.WRAP_CONTENT, 1f))
        inputCapsule.addView(micBtn, LinearLayout.LayoutParams(dp(34), dp(34)))

        val coaxButton = Button(this).apply {
            text = "发送安慰话哄好 TA"
            isAllCaps = false
            textSize = 13.5f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            background = XiaoAiOverlayTheme.rosePillDrawable(this@FloatingAssistantService, 999, palette.ripple)
            minHeight = 0
            minimumHeight = 0
        }
        fun submitCoax() {
            val text = coaxInput.text?.toString()?.trim().orEmpty()
            if (text.isBlank()) {
                feedbackView.setTextColor(palette.rose)
                feedbackView.text = "一句话都不写就想敷衍过去吗？快写安慰的话！"
                feedbackView.visibility = View.VISIBLE
                return
            }
            val res = JealousyManager(this).tryCoax(text)
            if (res.forgiven) {
                appendHistory(true, text)
                appendHistory(false, res.replyMessage)
                updateChatMessagesUi()
                val appCtx = applicationContext
                scope.launch {
                    DaemonClient.appendToActiveSession(appCtx, "user", text, "jealousy")
                    DaemonClient.appendToActiveSession(appCtx, "assistant", res.replyMessage, "jealousy")
                }
                stateBadge.text = "已消气"
                titleView.text = "勉强原谅你啦~"
                bodyView.text = res.replyMessage
                feedbackView.visibility = View.GONE
                inputCapsule.visibility = View.GONE
                coaxButton.visibility = View.GONE
                val imm = getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                imm?.hideSoftInputFromWindow(coaxInput.windowToken, 0)
                prankDismissRunnable?.let(mainHandler::removeCallbacks)
                val dismiss = Runnable { dismissPrankOverlay() }
                prankDismissRunnable = dismiss
                mainHandler.postDelayed(dismiss, 1300L)
            } else {
                feedbackView.setTextColor(palette.accent)
                feedbackView.text = "正在把你的话发给 TA 听…"
                feedbackView.visibility = View.VISIBLE
                InteractiveOverlayController.onUserSubmittedFromUi(this, text, fromChoice = false)
            }
        }
        coaxInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) { submitCoax(); true } else false
        }
        coaxButton.setOnClickListener { submitCoax() }

        card.addView(avatarHalo)
        card.addView(stateBadge, LinearLayout.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        card.addView(titleView)
        card.addView(bodyView)
        card.addView(feedbackView)
        card.addView(inputCapsule, LinearLayout.LayoutParams(-1, WindowManager.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })
        card.addView(coaxButton, LinearLayout.LayoutParams(-1, dp(42)))

        val lp = WindowManager.LayoutParams(
            minOf(dp(348), (resources.displayMetrics.widthPixels - dp(28)).coerceAtLeast(dp(248))),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        runCatching {
            windowManager.addView(card, lp)
            prankOverlayView = card
            card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200).start()
            val hardTimeout = Runnable { dismissPrankOverlay() }
            prankDismissRunnable = hardTimeout
            mainHandler.postDelayed(hardTimeout, OVERLAY_HARD_TIMEOUT_MS)
        }.onFailure {
            FloatingAssistantController.reportLaunchFailure("无法展示吃醋浮层：${it.message}")
        }
    }

    private data class InjectedStyleSpec(
        val rimColors: IntArray,
        val accentFg: Int,
        val badgeSoft: Int,
        val badgeLabel: String,
        val useRoseAction: Boolean = false
    )

    /**
     * 渲染 AI 通用自主插入的交互界面（主 App 同款珍珠玻璃 / MistNight 卡片，支持选项、文字及语音回答）。
     */
    private fun showInjectedUiWindow() {
        val spec = InteractiveOverlayController.currentSpec ?: run {
            dismissPrankOverlay()
            return
        }
        dismissPrankOverlay()
        val palette = XiaoAiOverlayTheme.resolvePalette(this)
        val styleSpec = when (spec.style.lowercase()) {
            "jealous" -> InjectedStyleSpec(XiaoAiOverlayTheme.ROSE_RIM, palette.rose, palette.roseSoft, "小情绪", useRoseAction = true)
            "sweet" -> InjectedStyleSpec(XiaoAiOverlayTheme.ROSE_RIM, palette.rose, palette.roseSoft, "贴贴互动", useRoseAction = true)
            "ghost" -> InjectedStyleSpec(XiaoAiOverlayTheme.GHOST_RIM, palette.red, palette.redSoft, "奇袭提醒", useRoseAction = true)
            "glitch" -> InjectedStyleSpec(XiaoAiOverlayTheme.GLITCH_RIM, palette.accent, palette.accentSoft, "系统接入")
            "question" -> InjectedStyleSpec(XiaoAiOverlayTheme.QUESTION_RIM, palette.accent, palette.accentSoft, "互动确认")
            else -> InjectedStyleSpec(XiaoAiOverlayTheme.IRIDESCENT_RIM, palette.accent, palette.accentSoft, "Jarvis 互动")
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
            background = XiaoAiOverlayTheme.glassPanelDrawable(
                this@FloatingAssistantService, palette, 24, styleSpec.rimColors
            )
            alpha = 0f
            scaleX = 0.90f
            scaleY = 0.90f
        }
        val headerRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            orientation = LinearLayout.HORIZONTAL
        }
        val avatarHalo = XiaoAiOverlayTheme.createAvatarHaloView(this, 36, styleSpec.rimColors)
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(6), 0)
        }
        val titleView = TextView(this).apply {
            text = spec.title
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.textPrimary)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val badgeView = XiaoAiOverlayTheme.createStyleBadge(this, styleSpec.badgeLabel, styleSpec.badgeSoft, styleSpec.accentFg)
        titleCol.addView(badgeView, LinearLayout.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(3)
        })
        titleCol.addView(titleView)

        headerRow.addView(avatarHalo, LinearLayout.LayoutParams(dp(36), dp(36)))
        headerRow.addView(titleCol, LinearLayout.LayoutParams(0, WindowManager.LayoutParams.WRAP_CONTENT, 1f))
        if (!spec.blocking) {
            val closeBtn = XiaoAiOverlayTheme.createCircleIconButton(
                context = this,
                icon = XiaoAiIconKind.CLOSE,
                fill = palette.softBg,
                iconTint = palette.textMuted,
                ripple = palette.ripple,
                stroke = palette.borderSubtle,
                contentDesc = "关闭弹窗"
            ) { InteractiveOverlayController.closeUi(this@FloatingAssistantService) }
            headerRow.addView(closeBtn, LinearLayout.LayoutParams(dp(30), dp(30)))
        }
        card.addView(headerRow, LinearLayout.LayoutParams(-1, WindowManager.LayoutParams.WRAP_CONTENT))

        if (spec.message.isNotBlank()) {
            val bodyView = TextView(this).apply {
                text = spec.message
                textSize = 13.5f
                setLineSpacing(dp(3).toFloat(), 1f)
                setTextColor(palette.textPrimary)
                setPadding(0, dp(10), 0, dp(10))
            }
            card.addView(bodyView, LinearLayout.LayoutParams(-1, WindowManager.LayoutParams.WRAP_CONTENT))
        }

        val feedbackView = TextView(this).apply {
            text = spec.feedbackText
            textSize = 12f
            setTextColor(if (spec.waitingForAiJudge) palette.accent else palette.rose)
            visibility = if (spec.feedbackText.isNotBlank()) View.VISIBLE else View.GONE
            setPadding(0, 0, 0, dp(8))
        }
        card.addView(feedbackView, LinearLayout.LayoutParams(-1, WindowManager.LayoutParams.WRAP_CONTENT))

        if (spec.choices.isNotEmpty()) {
            val choicesWrap = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, 0, dp(8))
            }
            spec.choices.forEach { choiceText ->
                val choiceBtn = Button(this).apply {
                    text = choiceText
                    isAllCaps = false
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(palette.textPrimary)
                    background = XiaoAiOverlayTheme.softPillDrawable(
                        this@FloatingAssistantService,
                        fill = palette.softBg,
                        stroke = palette.border,
                        radiusDp = 14,
                        rippleColor = palette.ripple
                    )
                    minHeight = 0
                    minimumHeight = 0
                    isEnabled = !spec.waitingForAiJudge
                    setOnClickListener {
                        HapticScheduler.fallbackPerformHaptic(this, "click")
                        InteractiveOverlayController.onUserSubmittedFromUi(
                            this@FloatingAssistantService,
                            choiceText,
                            fromChoice = true
                        )
                        if (expanded) syncHistoryFromDaemonIfReady()
                    }
                }
                choicesWrap.addView(
                    choiceBtn,
                    LinearLayout.LayoutParams(-1, dp(40)).apply { bottomMargin = dp(6) }
                )
            }
            card.addView(choicesWrap, LinearLayout.LayoutParams(-1, WindowManager.LayoutParams.WRAP_CONTENT))
        }

        if (spec.allowInput) {
            val inputCapsule = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(4), dp(6), dp(4))
                background = GradientDrawable().apply {
                    setColor(palette.inputBg)
                    cornerRadius = dp(18).toFloat()
                    setStroke(dp(1).coerceAtLeast(1), palette.border)
                }
            }
            val replyInput = EditText(this).apply {
                hint = spec.inputHint
                setTextColor(palette.textPrimary)
                setHintTextColor(palette.textMuted)
                textSize = 13f
                minLines = 1
                maxLines = 3
                isEnabled = !spec.waitingForAiJudge
                imeOptions = EditorInfo.IME_ACTION_SEND
                background = ColorDrawable(Color.TRANSPARENT)
                setPadding(dp(4), dp(6), dp(6), dp(6))
            }
            val micBtn = XiaoAiOverlayTheme.createCircleIconButton(
                context = this,
                icon = XiaoAiIconKind.MIC,
                fill = palette.softBg,
                iconTint = palette.textPrimary,
                ripple = palette.ripple,
                stroke = palette.borderSubtle,
                contentDesc = "语音输入回复",
                iconPadDp = 8
            ) {}
            micBtn.isEnabled = !spec.waitingForAiJudge
            bindPopupVoiceButton(micBtn, replyInput, feedbackView, palette, palette.softBg, palette.textPrimary)
            inputCapsule.addView(replyInput, LinearLayout.LayoutParams(0, WindowManager.LayoutParams.WRAP_CONTENT, 1f))
            inputCapsule.addView(micBtn, LinearLayout.LayoutParams(dp(34), dp(34)))

            val submitBtn = Button(this).apply {
                text = if (spec.waitingForAiJudge) "等待回应中…" else spec.submitLabel
                isAllCaps = false
                textSize = 13.5f
                isEnabled = !spec.waitingForAiJudge
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
                background = if (styleSpec.useRoseAction) {
                    XiaoAiOverlayTheme.rosePillDrawable(this@FloatingAssistantService, 999, palette.ripple)
                } else {
                    XiaoAiOverlayTheme.primaryPillDrawable(this@FloatingAssistantService, 999, palette.ripple)
                }
                minHeight = 0
                minimumHeight = 0
            }
            fun submitText() {
                val text = replyInput.text?.toString()?.trim().orEmpty()
                if (text.isBlank()) {
                    feedbackView.setTextColor(palette.rose)
                    feedbackView.text = "请先输入或说出内容再发送~"
                    feedbackView.visibility = View.VISIBLE
                    return
                }
                val imm = getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                imm?.hideSoftInputFromWindow(replyInput.windowToken, 0)
                InteractiveOverlayController.onUserSubmittedFromUi(
                    this@FloatingAssistantService,
                    text,
                    fromChoice = false
                )
                if (expanded) syncHistoryFromDaemonIfReady()
            }
            replyInput.setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) { submitText(); true } else false
            }
            submitBtn.setOnClickListener {
                HapticScheduler.fallbackPerformHaptic(it, "click")
                submitText()
            }

            card.addView(inputCapsule, LinearLayout.LayoutParams(-1, WindowManager.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            })
            card.addView(submitBtn, LinearLayout.LayoutParams(-1, dp(42)))
        }

        val flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            if (spec.allowInput) 0 else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        val lp = WindowManager.LayoutParams(
            minOf(dp(348), (resources.displayMetrics.widthPixels - dp(28)).coerceAtLeast(dp(248))),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        runCatching {
            windowManager.addView(card, lp)
            prankOverlayView = card
            card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).start()
            val hardTimeout = Runnable { dismissPrankOverlay() }
            prankDismissRunnable = hardTimeout
            mainHandler.postDelayed(hardTimeout, OVERLAY_HARD_TIMEOUT_MS)
        }.onFailure {
            FloatingAssistantController.reportLaunchFailure("无法展示插入界面：${it.message}")
        }
    }

    private fun closeInjectedUiWindow(title: String, farewell: String) {
        if (farewell.isBlank()) {
            dismissPrankOverlay()
            return
        }
        if (expanded) syncHistoryFromDaemonIfReady()
        showPrankOverlay("sweet", title.ifBlank { "回应" }, farewell, 1400L)
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Jarvis 悬浮助手", NotificationManager.IMPORTANCE_LOW))
        val intent = Intent(this, com.jarvis.app.MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(this, 18792, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(com.jarvis.app.R.drawable.ic_notification_jarvis)
            .setContentTitle("Jarvis 悬浮助手运行中")
            .setContentText("点按悬浮球语音下达任务，或打开小窗对话")
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    companion object {
        @Volatile var isWindowAttached: Boolean = false
        @Volatile var isExpandedSheetVisible: Boolean = false
        const val ACTION_SHOW = "com.jarvis.app.action.SHOW_FLOATING"
        const val ACTION_HIDE = "com.jarvis.app.action.HIDE_FLOATING"
        const val ACTION_OPEN_CHAT = "com.jarvis.app.action.OPEN_FLOATING_CHAT"
        const val ACTION_COLLAPSE = "com.jarvis.app.action.COLLAPSE_FLOATING"
        const val ACTION_VOICE = "com.jarvis.app.action.FLOATING_VOICE"
        const val ACTION_MAIN_CHAT = "com.jarvis.app.action.FLOATING_MAIN_CHAT"
        const val ACTION_QUICK_TASK = "com.jarvis.app.action.FLOATING_QUICK_TASK"
        const val ACTION_VOICE_RESULT = "com.jarvis.app.action.FLOATING_VOICE_RESULT"
        const val ACTION_REFRESH = "com.jarvis.app.action.FLOATING_REFRESH"
        const val ACTION_BUBBLE_MESSAGE = "com.jarvis.app.action.FLOATING_BUBBLE_MESSAGE"
        const val ACTION_PRANK_OVERLAY = "com.jarvis.app.action.FLOATING_PRANK_OVERLAY"
        const val ACTION_JEALOUSY_LOCK = "com.jarvis.app.action.FLOATING_JEALOUSY_LOCK"
        const val ACTION_INJECTED_UI = "com.jarvis.app.action.FLOATING_INJECTED_UI"
        const val ACTION_CLOSE_INJECTED_UI = "com.jarvis.app.action.FLOATING_CLOSE_INJECTED_UI"
        const val ACTION_DISMISS_PRANK = "com.jarvis.app.action.FLOATING_DISMISS_PRANK"
        const val EXTRA_QUICK_TASK = "com.jarvis.app.extra.FLOATING_QUICK_TASK"
        const val EXTRA_OVERLAY_TITLE = "com.jarvis.app.extra.FLOATING_OVERLAY_TITLE"
        const val EXTRA_OVERLAY_MESSAGE = "com.jarvis.app.extra.FLOATING_OVERLAY_MESSAGE"
        const val EXTRA_OVERLAY_STYLE = "com.jarvis.app.extra.FLOATING_OVERLAY_STYLE"
        const val EXTRA_OVERLAY_DURATION = "com.jarvis.app.extra.FLOATING_OVERLAY_DURATION"
        private const val EXTRA_TASK_ID = "com.jarvis.app.extra.FLOATING_TASK_ID"
        private const val CHANNEL = "jarvis_floating"
        private const val NOTIFICATION_ID = 18792
        private const val PREFS = "jarvis_floating_chat"
        /** 主界面装配层写主题的 prefs 名与键（与 FloatingThemePalette 保持一致）。 */
        private const val CONFIG_PREFS = "jarvis_config"
        private const val KEY_THEME_ID = "theme_id"
        private const val KEY_MODE_OVERRIDE = "mode_override"
        private const val KEY_HISTORY = "messages"
        /** 气泡停靠位置单独存，避免被设置页保存外观时覆盖。 */
        private const val POSITION_PREFS = "jarvis_floating_position"
        private const val KEY_BUBBLE_MOVED = "bubbleMoved"
        private const val KEY_BUBBLE_LEFT = "bubbleDockLeft"
        private const val KEY_BUBBLE_Y = "bubbleY"
        private const val DEFAULT_DOCK_RATIO = 0.62f

        internal data class ExpandedPanelSpec(
            val widthPx: Int,
            val heightPx: Int,
            val bottomMarginPx: Int,
            val isLandscape: Boolean
        )

        internal fun computeExpandedPanelSpec(
            screenW: Int,
            screenH: Int,
            contentH: Int,
            density: Float
        ): ExpandedPanelSpec {
            val d = density.coerceAtLeast(1f)
            fun dpPx(v: Int): Int = (v * d).toInt()
            val landscape = screenW > screenH
            return if (landscape) {
                ExpandedPanelSpec(
                    widthPx = minOf(dpPx(560), (screenW * 0.66f).toInt().coerceAtLeast(dpPx(320))),
                    heightPx = minOf(dpPx(296), (contentH * 0.78f).toInt().coerceAtLeast(dpPx(200))).coerceAtMost(contentH.coerceAtLeast(dpPx(200))),
                    bottomMarginPx = dpPx(8),
                    isLandscape = true
                )
            } else {
                ExpandedPanelSpec(
                    widthPx = minOf(dpPx(396), (screenW - dpPx(24)).coerceAtLeast(dpPx(280))),
                    heightPx = minOf(dpPx(410), (screenH * 0.48f).toInt().coerceAtLeast(dpPx(300))),
                    bottomMarginPx = dpPx(18),
                    isLandscape = false
                )
            }
        }
        private const val OVERLAY_HARD_TIMEOUT_MS = 180_000L
        /** 快照没有 error 位（FloatingAssistantController 不在本阶段改动范围内），只能按文案判定失败。 */
        private val ERROR_HINTS = listOf("失败", "错误", "无法", "未开启", "未找到", "超时", "拒绝", "异常", "请先", "error", "failed")

        fun show(context: Context) = start(context, ACTION_SHOW)
        fun refresh(context: Context) = start(context, ACTION_REFRESH)
        fun collapseIfExpanded(context: Context) = start(context, ACTION_COLLAPSE)
        fun stageVoiceResult(context: Context, transcript: String) {
            val intent = Intent(context, FloatingAssistantService::class.java)
                .setAction(ACTION_VOICE_RESULT)
                .putExtra(EXTRA_QUICK_TASK, transcript)
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { FloatingAssistantController.reportLaunchFailure("无法暂存语音识别结果：${it.message ?: it.javaClass.simpleName}") }
        }
        fun submitTask(context: Context, prompt: String) {
            val intent = Intent(context, FloatingAssistantService::class.java)
                .setAction(ACTION_QUICK_TASK)
                .putExtra(EXTRA_QUICK_TASK, prompt)
                .putExtra(EXTRA_TASK_ID, UUID.randomUUID().toString())
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { FloatingAssistantController.reportLaunchFailure("无法提交语音任务：${it.message ?: it.javaClass.simpleName}") }
        }
        fun hide(context: Context) {
            context.stopService(Intent(context, FloatingAssistantService::class.java))
        }

        fun bubbleMessage(context: Context, title: String, message: String) {
            val intent = Intent(context, FloatingAssistantService::class.java)
                .setAction(ACTION_BUBBLE_MESSAGE)
                .putExtra(EXTRA_OVERLAY_TITLE, title)
                .putExtra(EXTRA_OVERLAY_MESSAGE, message)
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { FloatingAssistantController.reportLaunchFailure("无法弹出悬浮消息：${it.message}") }
        }

        fun prankOverlay(context: Context, style: String, title: String, message: String, durationMs: Long = 2600L) {
            val intent = Intent(context, FloatingAssistantService::class.java)
                .setAction(ACTION_PRANK_OVERLAY)
                .putExtra(EXTRA_OVERLAY_STYLE, style)
                .putExtra(EXTRA_OVERLAY_TITLE, title)
                .putExtra(EXTRA_OVERLAY_MESSAGE, message)
                .putExtra(EXTRA_OVERLAY_DURATION, durationMs)
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { FloatingAssistantController.reportLaunchFailure("无法弹出整蛊浮层：${it.message}") }
        }

        fun jealousyLockOverlay(context: Context, reason: String) {
            val intent = Intent(context, FloatingAssistantService::class.java)
                .setAction(ACTION_JEALOUSY_LOCK)
                .putExtra(EXTRA_OVERLAY_MESSAGE, reason)
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { FloatingAssistantController.reportLaunchFailure("无法弹出吃醋锁屏框：${it.message}") }
        }

        fun showInjectedUi(context: Context) = start(context, ACTION_INJECTED_UI)

        fun closeInjectedUi(context: Context, title: String, farewell: String) {
            val intent = Intent(context, FloatingAssistantService::class.java)
                .setAction(ACTION_CLOSE_INJECTED_UI)
                .putExtra(EXTRA_OVERLAY_TITLE, title)
                .putExtra(EXTRA_OVERLAY_MESSAGE, farewell)
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun dismissPrank(context: Context) = start(context, ACTION_DISMISS_PRANK)

        private fun start(context: Context, action: String) {
            val intent = Intent(context, FloatingAssistantService::class.java).setAction(action)
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { FloatingAssistantController.reportLaunchFailure("悬浮助手启动失败：${it.message ?: it.javaClass.simpleName}") }
        }
    }
}
