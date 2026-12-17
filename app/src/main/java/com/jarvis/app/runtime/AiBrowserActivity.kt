package com.jarvis.app.runtime

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * 用户随时可切换进入的 Jarvis 内置 AI 浏览器界面（与后台 AI 共享同一枚 live WebView）：
 * - 用户可自由手动浏览、搜索、点选、输入、前进/后退；
 * - 点击右上「隐身后台」或系统返回（无历史时）即可收起，WebView 会话继续留在后台供 AI 使用。
 */
class AiBrowserActivity : ComponentActivity(), JarvisWebBrowserManager.UiListener {

    private lateinit var rootLayout: LinearLayout
    private lateinit var webContainer: FrameLayout
    private lateinit var urlInput: EditText
    private lateinit var titleChip: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var backBtn: Button
    private lateinit var forwardBtn: Button
    private lateinit var reloadBtn: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val palette = XiaoAiOverlayTheme.resolvePalette(this)
        window.statusBarColor = palette.panelTop
        window.navigationBarColor = palette.panelBottom
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !palette.isDark
            isAppearanceLightNavigationBars = !palette.isDark
        }

        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(palette.panelTop)
        }
        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(6))
        }

        backBtn = navBtn("‹", palette) { JarvisWebBrowserManager.goBackFromUi() }
        forwardBtn = navBtn("›", palette) { JarvisWebBrowserManager.goForwardFromUi() }
        reloadBtn = navBtn("↻", palette) { JarvisWebBrowserManager.reloadOrStopFromUi() }

        urlInput = EditText(this).apply {
            hint = "输入网址或搜索关键词…"
            setTextColor(palette.textPrimary)
            setHintTextColor(palette.textMuted)
            textSize = 13f
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            imeOptions = EditorInfo.IME_ACTION_GO
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = GradientDrawable().apply {
                setColor(palette.inputBg)
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1).coerceAtLeast(1), palette.border)
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                    JarvisWebBrowserManager.navigateFromUi(this@AiBrowserActivity, text?.toString().orEmpty())
                    clearFocus()
                    true
                } else false
            }
        }

        val hideBtn = Button(this).apply {
            text = "后台"
            isAllCaps = false
            textSize = 12f
            setTextColor(Color.WHITE)
            background = XiaoAiOverlayTheme.primaryPillDrawable(this@AiBrowserActivity, 999, palette.ripple)
            setPadding(dp(12), 0, dp(12), 0)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setOnClickListener { finish() }
        }

        topBar.addView(backBtn, LinearLayout.LayoutParams(dp(32), dp(34)).apply { marginEnd = dp(4) })
        topBar.addView(forwardBtn, LinearLayout.LayoutParams(dp(32), dp(34)).apply { marginEnd = dp(4) })
        topBar.addView(reloadBtn, LinearLayout.LayoutParams(dp(32), dp(34)).apply { marginEnd = dp(6) })
        topBar.addView(urlInput, LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(6) })
        topBar.addView(hideBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)))
        rootLayout.addView(topBar, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))

        titleChip = TextView(this).apply {
            text = "Jarvis 内置浏览器 · 与 AI 共享会话（切回后台不中断）"
            textSize = 11f
            setTextColor(palette.textMuted)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), 0, dp(12), dp(4))
        }
        rootLayout.addView(titleChip, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
        updateLandscapeChrome(resources.configuration.orientation)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        rootLayout.addView(progressBar, LinearLayout.LayoutParams(-1, dp(3)))

        webContainer = FrameLayout(this)
        rootLayout.addView(webContainer, LinearLayout.LayoutParams(-1, 0, 1f))

        setContentView(rootLayout)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!JarvisWebBrowserManager.goBackFromUi()) {
                    finish()
                }
            }
        })
    }

    override fun onStart() {
        super.onStart()
        JarvisWebBrowserManager.attachToActivity(this, webContainer)
        JarvisWebBrowserManager.setUiListener(this)
    }

    override fun onStop() {
        JarvisWebBrowserManager.setUiListener(null)
        JarvisWebBrowserManager.detachFromActivity(this, webContainer)
        super.onStop()
    }

    override fun onStateChanged(url: String, title: String, progress: Int, loading: Boolean) {
        if (!urlInput.isFocused && url.isNotBlank() && url != "about:blank") {
            urlInput.setText(url)
        }
        val cleanTitle = title.ifBlank { if (url == "about:blank") "空白页 · 随时可搜索或交由 AI 浏览" else url }
        titleChip.text = "🌐 $cleanTitle · 切回后台继续保留会话"
        progressBar.visibility = if (loading && progress < 100) View.VISIBLE else View.GONE
        progressBar.progress = progress.coerceIn(0, 100)
        reloadBtn.text = if (loading) "✕" else "↻"
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateLandscapeChrome(newConfig.orientation)
    }

    private fun updateLandscapeChrome(orientation: Int) {
        if (this::titleChip.isInitialized) {
            titleChip.visibility = if (orientation == Configuration.ORIENTATION_LANDSCAPE) View.GONE else View.VISIBLE
        }
    }

    private fun navBtn(label: String, palette: XiaoAiOverlayPalette, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 15f
            setTextColor(palette.textPrimary)
            background = XiaoAiOverlayTheme.softPillDrawable(
                this@AiBrowserActivity,
                fill = palette.softBg,
                stroke = palette.borderSubtle,
                radiusDp = 999,
                rippleColor = palette.ripple
            )
            setPadding(0, 0, 0, 0)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setOnClickListener { onClick() }
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        fun open(context: Context) {
            val intent = Intent(context, AiBrowserActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            }
            runCatching { context.startActivity(intent) }
        }
    }
}
