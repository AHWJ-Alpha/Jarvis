package com.jarvis.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.util.Base64
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.OpenableColumns
import android.provider.Settings
import android.speech.RecognizerIntent
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.jarvis.app.runtime.AccessibilityStartupManager
import com.jarvis.app.runtime.ApkDeltaUpdater
import com.jarvis.app.runtime.BootstrapController
import com.jarvis.app.runtime.CustomArtworkStore
import com.jarvis.app.runtime.ServiceStartGuard
import com.jarvis.app.runtime.DaemonClient
import com.jarvis.app.runtime.FloatingAssistantService
import com.jarvis.app.runtime.FloatingLaunchAction
import com.jarvis.app.runtime.FloatingThemePalette
import com.jarvis.app.runtime.HapticScheduler
import com.jarvis.app.runtime.JarvisBridgeService
import com.jarvis.app.runtime.JarvisDaemonProcessManager
import com.jarvis.app.runtime.NotificationController
import com.jarvis.app.runtime.RootSystemController
import com.jarvis.app.runtime.ShizukuBridge
import com.jarvis.app.runtime.SocialWatchdogManager
import com.jarvis.app.runtime.VoicePlaybackManager
import com.jarvis.app.runtime.VoiceRecorderEngine
import com.jarvis.app.runtime.WirelessAdbBridge
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * 极薄显示端壳（WebView Host + 原生权限/语音/文件/SAF/Cookie 自动认证与崩溃兜底）：
 * 全部业务、会话、人格与记忆均由后台 :daemon 进程托管的 Node 服务 (:18790) 承担。
 */
class MainActivity : ComponentActivity() {
    private lateinit var webView: WebView
    private lateinit var overlayContainer: LinearLayout
    private lateinit var statusLabel: TextView
    private lateinit var logTailLabel: TextView
    private lateinit var retryButton: Button
    private lateinit var restartButton: Button

    @Volatile private var topInsetDp = 0
    @Volatile private var bottomInsetDp = 0
    @Volatile private var leftInsetDp = 0
    @Volatile private var rightInsetDp = 0
    @Volatile private var pendingQuickTask: String? = null
    @Volatile private var pendingMicStartAfterPermission = false
    @Volatile private var lastVoiceLevelEmitMs = 0L
    private val connecting = AtomicBoolean(false)
    private val voiceRecorder = VoiceRecorderEngine()

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == ShizukuBridge.REQUEST_CODE_PERMISSION) {
            val detail = JSONObject(JarvisNativeBridge().getPrivilegeStatus())
                .put("grantResult", grantResult)
            dispatchJsEvent("jarvis:privilege-changed", detail)
        }
    }

    private val recordPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val resumeVoice = pendingMicStartAfterPermission
        pendingMicStartAfterPermission = false
        dispatchJsEvent("jarvis:permissions", JSONObject(JarvisNativeBridge().getPermissionsStatus()))
        if (granted && resumeVoice) {
            startVoiceUi()
        } else if (!granted) {
            val openSettingsNeeded = !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
            if (openSettingsNeeded) {
                runCatching {
                    startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            }
            if (resumeVoice) {
                dispatchJsEvent(
                    "jarvis:voice-state",
                    JSONObject().put("state", "error").put("message", "未授予麦克风权限，请在系统设置中开启。")
                )
            }
        }
    }

    private val voiceLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val text = if (result.resultCode == RESULT_OK) {
            result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim().orEmpty()
        } else ""
        if (text.isNotBlank()) {
            dispatchJsEvent("jarvis:voice", JSONObject().put("text", text).put("provider", "system"))
        }
        dispatchJsEvent("jarvis:voice-state", JSONObject().put("state", "idle"))
    }

    private val pickFileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        Thread {
            runCatching {
                val uploadsDir = File(filesDir, "jarvis/uploads").apply { mkdirs() }
                val rawName = resolveDisplayName(uri) ?: "upload-${System.currentTimeMillis()}"
                val safeName = rawName.replace(Regex("[^A-Za-z0-9._\\-\\u4e00-\\u9fff]"), "_")
                val dest = File(uploadsDir, "${System.currentTimeMillis()}-$safeName")
                contentResolver.openInputStream(uri)?.use { input ->
                    dest.outputStream().use { output -> input.copyTo(output) }
                }
                val detail = JSONObject()
                    .put("name", safeName)
                    .put("path", dest.absolutePath)
                    .put("size", dest.length())
                runOnUiThread { dispatchJsEvent("jarvis:file", detail) }
            }
        }.apply { isDaemon = true; start() }
    }

    private val pickDirLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        getSharedPreferences("jarvis_saf", Context.MODE_PRIVATE).edit().putString("lastUri", uri.toString()).apply()
        dispatchJsEvent("jarvis:saf", JSONObject().put("uri", uri.toString()))
    }

    private val pickFloatingAvatarLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        Thread {
            runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                val maxSrc = 1280
                var sample = 1
                while ((bounds.outWidth / sample) > maxSrc * 2 || (bounds.outHeight / sample) > maxSrc * 2) {
                    sample *= 2
                }
                val decoded = contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
                } ?: return@runCatching
                val longest = maxOf(decoded.width, decoded.height).coerceAtLeast(1)
                val scaled = if (longest > maxSrc) {
                    val ratio = maxSrc.toFloat() / longest.toFloat()
                    Bitmap.createScaledBitmap(
                        decoded,
                        (decoded.width * ratio).toInt().coerceAtLeast(1),
                        (decoded.height * ratio).toInt().coerceAtLeast(1),
                        true
                    )
                } else decoded
                val baos = java.io.ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 88, baos)
                if (scaled !== decoded) scaled.recycle()
                decoded.recycle()
                val dataUrl = "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                runOnUiThread {
                    dispatchJsEvent("jarvis:floating-avatar-picked", JSONObject().put("dataUrl", dataUrl))
                }
            }
        }.apply { isDaemon = true; start() }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        val isDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isDark
            isAppearanceLightNavigationBars = !isDark
        }
        val baseBg = Color.parseColor(if (isDark) "#070B15" else "#EEF4FF")

        ShizukuBridge.initPackage(this)
        runCatching { Shizuku.addRequestPermissionResultListener(shizukuPermissionListener) }

        acceptFloatingIntent(intent)

        val root = FrameLayout(this).apply {
            setBackgroundColor(baseBg)
        }

        webView = WebView(this).apply {
            setBackgroundColor(baseBg)
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            addJavascriptInterface(JarvisNativeBridge(), "JarvisNative")
            webChromeClient = object : WebChromeClient() {
                override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                    AlertDialog.Builder(this@MainActivity)
                        .setMessage(message.orEmpty())
                        .setPositiveButton("确定") { _, _ -> result?.confirm() }
                        .setOnCancelListener { result?.cancel() }
                        .show()
                    return true
                }

                override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                    AlertDialog.Builder(this@MainActivity)
                        .setMessage(message.orEmpty())
                        .setPositiveButton("确定") { _, _ -> result?.confirm() }
                        .setNegativeButton("取消") { _, _ -> result?.cancel() }
                        .setOnCancelListener { result?.cancel() }
                        .show()
                    return true
                }

                override fun onJsPrompt(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    defaultValue: String?,
                    result: JsPromptResult?
                ): Boolean {
                    val edit = EditText(this@MainActivity).apply {
                        setText(defaultValue.orEmpty())
                        setSelection(text?.length ?: 0)
                    }
                    AlertDialog.Builder(this@MainActivity)
                        .setMessage(message.orEmpty())
                        .setView(edit)
                        .setPositiveButton("确定") { _, _ -> result?.confirm(edit.text?.toString().orEmpty()) }
                        .setNegativeButton("取消") { _, _ -> result?.cancel() }
                        .setOnCancelListener { result?.cancel() }
                        .show()
                    return true
                }
            }
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (url?.startsWith(DaemonClient.baseUrl()) == true) {
                        overlayContainer.visibility = View.GONE
                        injectInsetsCss()
                    }
                }

                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame == true) {
                        showRecoveryOverlay("控制台页面加载失败：${error?.description ?: "连接中断"}")
                    }
                }

                override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                    showRecoveryOverlay("WebView 渲染进程已重置，请重新连接。")
                    return true
                }
            }
        }

        overlayContainer = buildOverlayView()
        root.addView(webView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(overlayContainer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val density = resources.displayMetrics.density.coerceAtLeast(1f)
            topInsetDp = (bars.top / density).roundToInt()
            bottomInsetDp = if (ime.bottom > 0) 0 else (bars.bottom / density).roundToInt()
            leftInsetDp = (bars.left / density).roundToInt()
            rightInsetDp = (bars.right / density).roundToInt()
            root.setPadding(0, 0, 0, ime.bottom)
            injectInsetsCss()
            insets
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (this@MainActivity::webView.isInitialized && webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        // 用户在前台主动打开 App，force=true 无视退避窗口：这是人工操作，不是自动重试。
        ServiceStartGuard.requestStart(this, "main-activity", force = true)
        connectDaemonAndLoad()
    }

    override fun onStart() {
        super.onStart()
        val manager = AccessibilityStartupManager(this)
        if (manager.autoConnect && !manager.isEnabled()) {
            Thread { manager.connectWithRoot() }.apply { isDaemon = true; start() }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val isDark = (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isDark
            isAppearanceLightNavigationBars = !isDark
        }
        ViewCompat.requestApplyInsets(window.decorView)
        injectInsetsCss()
        dispatchJsEvent(
            "jarvis:orientation",
            JSONObject().put("landscape", newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE)
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acceptFloatingIntent(intent)
        dispatchPendingQuickTaskIfReady()
    }

    override fun onResume() {
        super.onResume()
        val enabled = getSharedPreferences("jarvis_config", Context.MODE_PRIVATE)
            .getBoolean("floatingAssistantEnabled", false)
        if (!enabled) FloatingAssistantService.hide(this)
        else if (Settings.canDrawOverlays(this)) {
            FloatingAssistantService.show(this)
        }
        runCatching {
            SocialWatchdogManager(this).checkAndTriggerPendingInterrogation()
        }
        if (this::webView.isInitialized) {
            webView.onResume()
            runCatching {
                dispatchJsEvent("jarvis:permissions", JSONObject(JarvisNativeBridge().getPermissionsStatus()))
                dispatchJsEvent("jarvis:resume", JSONObject())
            }
        }
    }

    override fun onPause() {
        if (this::webView.isInitialized) {
            webView.onPause()
        }
        super.onPause()
    }

    override fun onDestroy() {
        runCatching { Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener) }
        voiceRecorder.cancel()
        VoicePlaybackManager.stop()
        if (this::webView.isInitialized) webView.destroy()
        super.onDestroy()
    }

    private fun buildOverlayView(): LinearLayout {
        val isDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor(if (isDark) "#070B15" else "#EEF4FF"))
            setPadding(56, 72, 56, 72)
        }
        val title = TextView(this).apply {
            text = "Jarvis"
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor(if (isDark) "#EEF3FF" else "#161E31"))
        }
        statusLabel = TextView(this).apply {
            text = "正在连接 127.0.0.1:${JarvisDaemonProcessManager.PORT} ..."
            textSize = 14f
            setTextColor(Color.parseColor(if (isDark) "#98A8C7" else "#5D6C89"))
            setPadding(0, 16, 0, 20)
        }
        logTailLabel = TextView(this).apply {
            text = ""
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor(if (isDark) "#CBD5E1" else "#334155"))
            background = GradientDrawable().apply {
                cornerRadius = 36f
                setColor(Color.parseColor(if (isDark) "#B8131A2A" else "#CCFFFFFF"))
                setStroke(2, Color.parseColor(if (isDark) "#336366F1" else "#334F6EF7"))
            }
            setPadding(28, 22, 28, 22)
            visibility = View.GONE
        }
        val logScroll = ScrollView(this).apply {
            addView(logTailLabel)
        }
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 28, 0, 0)
        }
        restartButton = Button(this).apply {
            text = "重启守护进程"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = 999f
                setColor(Color.parseColor("#5B7FFF"))
            }
            setPadding(38, 18, 38, 18)
            setOnClickListener { triggerRestartDaemon() }
        }
        retryButton = Button(this).apply {
            text = "重新连接"
            isAllCaps = false
            setTextColor(Color.parseColor(if (isDark) "#EEF3FF" else "#161E31"))
            background = GradientDrawable().apply {
                cornerRadius = 999f
                setColor(Color.parseColor(if (isDark) "#22FFFFFF" else "#B8FFFFFF"))
                setStroke(2, Color.parseColor("#446366F1"))
            }
            setPadding(38, 18, 38, 18)
            setOnClickListener { connectDaemonAndLoad() }
        }
        btnRow.addView(restartButton)
        btnRow.addView(View(this), LinearLayout.LayoutParams(24, 1))
        btnRow.addView(retryButton)

        wrap.addView(title)
        wrap.addView(statusLabel)
        wrap.addView(logScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        wrap.addView(btnRow)
        return wrap
    }

    private fun connectDaemonAndLoad() {
        if (!connecting.compareAndSet(false, true)) return
        runOnUiThread {
            overlayContainer.visibility = View.VISIBLE
            statusLabel.text = "正在等待 :daemon 端口 ${JarvisDaemonProcessManager.PORT} 就绪..."
            logTailLabel.visibility = View.GONE
            retryButton.isEnabled = false
        }
        Thread {
            try {
                BootstrapController(this).prepareTokens()
                var ready = false
                for (i in 0 until 24) {
                    if (DaemonClient.isHealthy(800)) {
                        ready = true
                        break
                    }
                    Thread.sleep(500)
                }
                if (!ready) {
                    showRecoveryOverlay("未能连上 Jarvis Daemon (:${JarvisDaemonProcessManager.PORT})，可点击下方按钮尝试自愈重启。")
                    return@Thread
                }
                val cookie = DaemonClient.bootstrapLocalCookie(this)
                runOnUiThread {
                    if (cookie != null) {
                        val cm = CookieManager.getInstance()
                        cm.setAcceptCookie(true)
                        cm.setAcceptThirdPartyCookies(webView, true)
                        cm.setCookie(DaemonClient.baseUrl(), "$cookie; Path=/")
                        cm.flush()
                    }
                    statusLabel.text = "正在加载控制台..."
                    webView.loadUrl("${DaemonClient.baseUrl()}/")
                    retryButton.isEnabled = true
                }
                dispatchPendingQuickTaskIfReady()
            } finally {
                connecting.set(false)
            }
        }.apply { isDaemon = true; start() }
    }

    private fun showRecoveryOverlay(reason: String) {
        val tail = runCatching { JarvisDaemonProcessManager.get(this).latestLogTail(12).joinToString("\n") }.getOrDefault("")
        runOnUiThread {
            overlayContainer.visibility = View.VISIBLE
            statusLabel.text = reason
            retryButton.isEnabled = true
            if (tail.isNotBlank()) {
                logTailLabel.text = tail
                logTailLabel.visibility = View.VISIBLE
            } else {
                logTailLabel.visibility = View.GONE
            }
        }
    }

    private fun triggerRestartDaemon() {
        // 用户点「重启守护进程」是人工操作，同样绕过退避窗口。
        ServiceStartGuard.requestStart(this, "restart-daemon-button", force = true)
        runCatching {
            val intent = Intent(this, JarvisBridgeService::class.java).setAction(JarvisBridgeService.ACTION_RESTART_DAEMON)
            ContextCompat.startForegroundService(this, intent)
        }
        statusLabel.text = "已向 :daemon 发送重启指令，等待重连..."
        webView.postDelayed({ connectDaemonAndLoad() }, 1200)
    }

    private fun injectInsetsCss() {
        val top = topInsetDp
        val bottom = bottomInsetDp
        val left = leftInsetDp
        val right = rightInsetDp
        val js = "document.documentElement.style.setProperty('--safe-top','${top}px');" +
            "document.documentElement.style.setProperty('--safe-bottom','${bottom}px');" +
            "document.documentElement.style.setProperty('--safe-left','${left}px');" +
            "document.documentElement.style.setProperty('--safe-right','${right}px');" +
            "if(window.scrollY||window.scrollX)window.scrollTo(0,0);"
        runOnUiThread {
            if (this::webView.isInitialized) webView.evaluateJavascript(js, null)
        }
    }

    private fun dispatchJsEvent(name: String, detail: JSONObject) {
        val js = "window.dispatchEvent(new CustomEvent(${JSONObject.quote(name)},{detail:${detail}}));"
        runOnUiThread {
            if (this::webView.isInitialized) webView.evaluateJavascript(js, null)
        }
    }

    private fun dispatchPendingQuickTaskIfReady() {
        val taskText = pendingQuickTask?.takeIf { it.isNotBlank() } ?: return
        pendingQuickTask = null
        Thread {
            if (!DaemonClient.isHealthy(1500)) return@Thread
            val sid = DaemonClient.resolveActiveSessionId(this) ?: return@Thread
            DaemonClient.sendChatAndStream(this, sid, taskText, source = "app")
        }.apply { isDaemon = true; start() }
    }

    private fun acceptFloatingIntent(intent: Intent?) {
        if (intent == null) return
        intent.getStringExtra(EXTRA_QUICK_TASK)?.takeIf { it.isNotBlank() }?.let {
            pendingQuickTask = it
            intent.removeExtra(EXTRA_QUICK_TASK)
        }
        intent.getStringExtra(EXTRA_FLOATING_ACTION)?.let { value ->
            val act = FloatingLaunchAction.entries.firstOrNull { it.name == value }
            if (act == FloatingLaunchAction.VOICE_TASK) {
                startVoiceUi()
            }
            intent.removeExtra(EXTRA_FLOATING_ACTION)
        }
    }

    private fun startVoiceUi(autoVadStop: Boolean = true) {
        VoicePlaybackManager.stop()
        dispatchJsEvent("jarvis:tts-state", JSONObject().put("state", "idle").put("messageId", ""))

        if (voiceRecorder.isRecording()) {
            voiceRecorder.stopAndFinish()
            return
        }

        if (!VoiceRecorderEngine.hasRecordPermission(this)) {
            pendingMicStartAfterPermission = true
            recordPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }

        Thread {
            val st = DaemonClient.getVoiceStatus(this)
            val provider = st?.optJSONObject("settings")?.optString("sttProvider", "auto") ?: "auto"
            if (provider == "system") {
                if (VoiceRecorderEngine.isSystemSttAvailable(this)) {
                    runOnUiThread {
                        val speechIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                            putExtra(RecognizerIntent.EXTRA_PROMPT, "请说出要交给 Jarvis 执行的内容")
                        }
                        runCatching { voiceLauncher.launch(speechIntent) }.onFailure { err ->
                            dispatchJsEvent(
                                "jarvis:voice-state",
                                JSONObject().put("state", "error").put("message", "无法启动系统语音识别：${err.message}")
                            )
                        }
                    }
                } else {
                    dispatchJsEvent(
                        "jarvis:voice-state",
                        JSONObject().put("state", "error").put("message", "设备未提供系统语音识别服务，请在「系统 → 语音与播报」切为自动/离线识别。")
                    )
                }
                return@Thread
            }

            runOnUiThread { startNativeVoiceCapture(autoVadStop) }
        }.apply { isDaemon = true; start() }
    }

    private fun startNativeVoiceCapture(autoVadStop: Boolean = true) {
        voiceRecorder.start(this, autoVadStop = autoVadStop, object : VoiceRecorderEngine.Listener {
            override fun onStarted() {
                dispatchJsEvent(
                    "jarvis:voice-state",
                    JSONObject().put("state", "recording").put("level", 0.0).put("durationMs", 0)
                )
            }

            override fun onLevel(level: Float, durationMs: Long) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastVoiceLevelEmitMs < 75L) return
                lastVoiceLevelEmitMs = now
                dispatchJsEvent(
                    "jarvis:voice-level",
                    JSONObject().put("level", level.toDouble()).put("durationMs", durationMs)
                )
            }

            override fun onFinished(wavBytes: ByteArray, durationMs: Long) {
                dispatchJsEvent(
                    "jarvis:voice-state",
                    JSONObject().put("state", "transcribing").put("durationMs", durationMs)
                )
                Thread {
                    val res = DaemonClient.transcribeVoice(this@MainActivity, wavBytes)
                    if (res.optBoolean("ok", false)) {
                        val text = res.optString("text", "").trim()
                        if (text.isNotEmpty()) {
                            dispatchJsEvent(
                                "jarvis:voice",
                                JSONObject().put("text", text).put("provider", res.optString("provider", ""))
                            )
                            dispatchJsEvent("jarvis:voice-state", JSONObject().put("state", "idle"))
                        } else {
                            dispatchJsEvent(
                                "jarvis:voice-state",
                                JSONObject().put("state", "error").put("message", "没有听清语音内容，请再说一次喵")
                            )
                        }
                    } else {
                        val msg = res.optString("hint").ifBlank { res.optString("error", "语音识别失败") }
                        dispatchJsEvent(
                            "jarvis:voice-state",
                            JSONObject().put("state", "error").put("message", msg)
                        )
                    }
                }.apply { isDaemon = true; start() }
            }

            override fun onCancelled() {
                dispatchJsEvent("jarvis:voice-state", JSONObject().put("state", "idle"))
            }

            override fun onError(message: String) {
                dispatchJsEvent(
                    "jarvis:voice-state",
                    JSONObject().put("state", "error").put("message", message)
                )
            }
        })
    }

    private fun resolveDisplayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()

    inner class JarvisNativeBridge {
        @JavascriptInterface
        fun getPermissionsStatus(): String {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            val batteryIgnored = pm?.isIgnoringBatteryOptimizations(packageName) ?: false
            val rootEnabled = com.jarvis.app.runtime.RootSystemController.hasPrivilegedShell(this@MainActivity)
            return JSONObject()
                .put("accessibility", AccessibilityStartupManager(this@MainActivity).isEnabled())
                .put("overlay", Settings.canDrawOverlays(this@MainActivity))
                .put("notifications", com.jarvis.app.runtime.AutomationManager(this@MainActivity).hasNotificationAccess())
                .put("batteryIgnored", batteryIgnored)
                .put("root", rootEnabled)
                .put("microphone", VoiceRecorderEngine.hasRecordPermission(this@MainActivity))
                .toString()
        }

        @JavascriptInterface
        fun openPermissionPage(kind: String?) {
            val normalized = kind?.lowercase()?.trim().orEmpty()
            if (normalized == "microphone") {
                runOnUiThread {
                    if (VoiceRecorderEngine.hasRecordPermission(this@MainActivity)) {
                        val detail = JSONObject(getPermissionsStatus()).put("message", "麦克风权限已就绪")
                        dispatchJsEvent("jarvis:permissions", detail)
                    } else {
                        pendingMicStartAfterPermission = false
                        recordPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }
                return
            }
            if (normalized == "root") {
                Thread {
                    val res = RootSystemController.grantAllPermissions(this@MainActivity)
                    if (res.ok) {
                        getSharedPreferences("jarvis_config", Context.MODE_PRIVATE).edit()
                            .putInt("rootMode", 2)
                            .apply()
                    }
                    val detail = JSONObject(getPermissionsStatus()).put("message", res.message)
                    dispatchJsEvent("jarvis:permissions", detail)
                }.apply { isDaemon = true; start() }
                return
            }
            val intent = when (normalized) {
                "accessibility" -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                "overlay" -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                "notifications" -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                "battery" -> Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                else -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            }
            runOnUiThread {
                runCatching { startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
        }

        @JavascriptInterface
        fun pickFile(mimeType: String?) {
            val mime = mimeType?.takeIf { it.isNotBlank() } ?: "*/*"
            runOnUiThread { runCatching { pickFileLauncher.launch(arrayOf(mime)) } }
        }

        @JavascriptInterface
        fun pickSafDirectory() {
            runOnUiThread { runCatching { pickDirLauncher.launch(null) } }
        }

        @JavascriptInterface
        fun startVoiceInput() {
            runOnUiThread { startVoiceUi(true) }
        }

        @JavascriptInterface
        fun startVoiceInputMode(autoVadStop: Boolean) {
            runOnUiThread { startVoiceUi(autoVadStop) }
        }

        @JavascriptInterface
        fun stopVoiceInput() {
            runOnUiThread { voiceRecorder.stopAndFinish() }
        }

        @JavascriptInterface
        fun cancelVoiceInput() {
            runOnUiThread {
                voiceRecorder.cancel()
                dispatchJsEvent("jarvis:voice-state", JSONObject().put("state", "idle"))
            }
        }

        @JavascriptInterface
        fun setThemeMode(mode: String?) {
            val changed = FloatingThemePalette.syncModeOverride(this@MainActivity, mode)
            if (changed) {
                runOnUiThread {
                    val enabled = getSharedPreferences("jarvis_config", Context.MODE_PRIVATE)
                        .getBoolean("floatingAssistantEnabled", false)
                    if (enabled && Settings.canDrawOverlays(this@MainActivity)) {
                        FloatingAssistantService.refresh(this@MainActivity)
                    }
                }
            }
        }

        @JavascriptInterface
        fun speakText(text: String?, messageId: String?) {
            val clean = text?.trim().orEmpty()
            if (clean.isEmpty()) return
            VoicePlaybackManager.speak(
                context = this@MainActivity,
                text = clean,
                messageId = messageId?.trim().orEmpty()
            ) { st, id, info ->
                dispatchJsEvent(
                    "jarvis:tts-state",
                    JSONObject()
                        .put("state", st.name.lowercase())
                        .put("messageId", id)
                        .put("message", info)
                )
            }
        }

        @JavascriptInterface
        fun stopSpeaking() {
            VoicePlaybackManager.stop()
            dispatchJsEvent("jarvis:tts-state", JSONObject().put("state", "idle").put("messageId", ""))
        }

        @JavascriptInterface
        fun getVoiceCapabilities(): String =
            JSONObject()
                .put("recordPermission", VoiceRecorderEngine.hasRecordPermission(this@MainActivity))
                .put("systemStt", VoiceRecorderEngine.isSystemSttAvailable(this@MainActivity))
                .put("systemTts", VoiceRecorderEngine.isSystemTtsAvailable(this@MainActivity))
                .put("recording", voiceRecorder.isRecording())
                .put("speaking", VoicePlaybackManager.isSpeaking())
                .put("speakingMessageId", VoicePlaybackManager.currentMessageId())
                .toString()

        @JavascriptInterface
        fun setFloatingEnabled(enabled: Boolean) {
            getSharedPreferences("jarvis_config", Context.MODE_PRIVATE).edit()
                .putBoolean("floatingAssistantEnabled", enabled)
                .apply()
            runOnUiThread {
                if (!enabled) FloatingAssistantService.hide(this@MainActivity)
                else if (Settings.canDrawOverlays(this@MainActivity)) FloatingAssistantService.show(this@MainActivity)
                else openPermissionPage("overlay")
            }
        }

        @JavascriptInterface
        fun openFloatingOrb() {
            setFloatingEnabled(true)
        }

        @JavascriptInterface
        fun openAiBrowser() {
            runOnUiThread { com.jarvis.app.runtime.AiBrowserActivity.open(this@MainActivity) }
        }

        @JavascriptInterface
        fun restartDaemon() {
            runOnUiThread { triggerRestartDaemon() }
        }

        @JavascriptInterface
        fun rebootstrapAuth(): Boolean {
            val cookie = DaemonClient.bootstrapLocalCookie(this@MainActivity) ?: return false
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setCookie(DaemonClient.baseUrl(), cookie)
            cm.flush()
            return true
        }

        @JavascriptInterface
        fun haptic(style: String?) {
            HapticScheduler.playUi(this@MainActivity, style?.trim().orEmpty().ifBlank { "tick" })
        }

        @JavascriptInterface
        fun getThemeInset(): String =
            JSONObject()
                .put("top", topInsetDp)
                .put("bottom", bottomInsetDp)
                .put("left", leftInsetDp)
                .put("right", rightInsetDp)
                .toString()

        @JavascriptInterface
        fun getPrivilegeStatus(): String {
            ShizukuBridge.initPackage(this@MainActivity)
            WirelessAdbBridge.init(this@MainActivity)
            val rootMode = getSharedPreferences("jarvis_config", Context.MODE_PRIVATE).getInt("rootMode", 1)
            val backend = RootSystemController.activeBackend(this@MainActivity)
            val alive = ShizukuBridge.isBinderAlive()
            val granted = ShizukuBridge.hasPermission()
            return JSONObject()
                .put("backend", backend.key)
                .put("backendLabel", backend.label)
                .put("rootMode", rootMode)
                .put("shizukuInstalled", ShizukuBridge.isInstalled(this@MainActivity))
                .put("shizukuAlive", alive)
                .put("shizukuGranted", granted)
                .put("shizukuUid", if (alive) ShizukuBridge.shizukuUid() else -1)
                .put("wirelessAdb", WirelessAdbBridge.statusJson(this@MainActivity))
                .toString()
        }

        @JavascriptInterface
        fun startWirelessAdbDiscovery(): String {
            val ok = WirelessAdbBridge.startDiscovery(this@MainActivity)
            return WirelessAdbBridge.statusJson(this@MainActivity).put("ok", ok).toString()
        }

        @JavascriptInterface
        fun pairWirelessAdb(port: Int, code: String): String {
            val (ok, msg) = WirelessAdbBridge.pair(this@MainActivity, port, code)
            var connectMsg = ""
            if (ok) {
                val (_, cMsg) = WirelessAdbBridge.connect(this@MainActivity)
                connectMsg = cMsg
            }
            return JSONObject()
                .put("ok", ok)
                .put("message", if (connectMsg.isNotBlank()) "$msg $connectMsg" else msg)
                .put("wirelessAdb", WirelessAdbBridge.statusJson(this@MainActivity))
                .toString()
        }

        @JavascriptInterface
        fun connectWirelessAdb(port: Int): String {
            val (ok, msg) = WirelessAdbBridge.connect(this@MainActivity, port)
            return JSONObject()
                .put("ok", ok)
                .put("message", msg)
                .put("wirelessAdb", WirelessAdbBridge.statusJson(this@MainActivity))
                .toString()
        }

        @JavascriptInterface
        fun openDeveloperOptions(): Boolean = runCatching {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        }.getOrDefault(false)

        @JavascriptInterface
        fun requestShizukuPermission(): Boolean {
            ShizukuBridge.initPackage(this@MainActivity)
            return ShizukuBridge.requestPermission()
        }

        @JavascriptInterface
        fun openShizukuApp(): Boolean {
            val launch = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api") ?: return false
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return runCatching {
                startActivity(launch)
                true
            }.getOrDefault(false)
        }

        @JavascriptInterface
        fun grantAllPrivilegedPermissions(): String {
            val res = RootSystemController.grantAllPermissions(this@MainActivity)
            return JSONObject()
                .put("ok", res.ok)
                .put("message", res.message)
                .toString()
        }

        @JavascriptInterface
        fun getAppVersion(): String = BuildConfig.VERSION_NAME

        @JavascriptInterface
        fun pickFloatingAvatarImage(): Boolean {
            runOnUiThread {
                runCatching { pickFloatingAvatarLauncher.launch("image/*") }
            }
            return true
        }

        @JavascriptInterface
        fun saveFloatingAvatarCropped(dataUrl: String): Boolean {
            return CustomArtworkStore.saveFromBase64(this@MainActivity, CustomArtworkStore.Slot.FLOATING_AVATAR, dataUrl)
        }

        @JavascriptInterface
        fun resetFloatingAvatar(): Boolean {
            CustomArtworkStore.reset(this@MainActivity, CustomArtworkStore.Slot.FLOATING_AVATAR)
            return true
        }

        @JavascriptInterface
        fun getFloatingAvatarPreview(): String {
            val hasCustom = CustomArtworkStore.hasCustom(this@MainActivity, CustomArtworkStore.Slot.FLOATING_AVATAR)
            val dataUrl = if (hasCustom) CustomArtworkStore.loadBase64Preview(this@MainActivity, CustomArtworkStore.Slot.FLOATING_AVATAR) else ""
            return JSONObject()
                .put("hasCustom", hasCustom)
                .put("dataUrl", dataUrl)
                .toString()
        }

        @JavascriptInterface
        fun checkAppUpdate(force: Boolean) {
            Thread {
                val info = ApkDeltaUpdater.checkLatestRelease(this@MainActivity, forcePrompt = force)
                    .put("manualCheck", force)
                dispatchJsEvent("jarvis:update-info", info)
            }.apply { isDaemon = true; start() }
        }

        @JavascriptInterface
        fun skipUpdateForToday(): Boolean {
            ApkDeltaUpdater.skipForToday(this@MainActivity)
            return true
        }

        @JavascriptInterface
        fun startAppUpdate(downloadUrl: String, mode: String, expectedSha256: String, latestVersion: String) {
            Thread {
                ApkDeltaUpdater.startUpdate(
                    context = this@MainActivity,
                    downloadUrl = downloadUrl,
                    mode = mode,
                    expectedSha256 = expectedSha256,
                    latestVersion = latestVersion
                ) { stage, progress, message ->
                    dispatchJsEvent(
                        "jarvis:update-progress",
                        JSONObject()
                            .put("stage", stage)
                            .put("progress", progress)
                            .put("message", message)
                    )
                }
            }.apply { isDaemon = true; start() }
        }
    }

    companion object {
        const val EXTRA_QUICK_TASK = "com.jarvis.app.extra.QUICK_TASK"
        const val EXTRA_FLOATING_ACTION = "com.jarvis.app.extra.FLOATING_ACTION"
    }
}
