package com.jarvis.app.runtime

import android.Manifest
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.speech.RecognizerIntent
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import java.util.Locale

/**
 * Translucent foreground voice capture sheet for Jarvis floating assistant & overlays.
 * Styled to match the main app (HyperOS Super XiaoAi Pearl Glass / MistNight) and supports
 * adaptive AudioRecord + Sherpa-ONNX STT as well as optional system speech fallback.
 */
class FloatingVoiceActivity : ComponentActivity() {
    companion object {
        const val EXTRA_AUTO_SUBMIT_MODE = "com.jarvis.app.extra.VOICE_AUTO_SUBMIT"
        const val EXTRA_TARGET_POPUP = "com.jarvis.app.extra.VOICE_TARGET_POPUP"
        @Volatile var popupResultCallback: ((String) -> Unit)? = null
        @Volatile var popupDismissCallback: (() -> Unit)? = null
    }

    private val recorder = VoiceRecorderEngine()
    private lateinit var palette: XiaoAiOverlayPalette
    private lateinit var badgeLabel: TextView
    private lateinit var titleLabel: TextView
    private lateinit var statusLabel: TextView
    private lateinit var timerLabel: TextView
    private lateinit var waveformView: XiaoAiVoiceWaveformView
    private lateinit var previewLabel: TextView
    private lateinit var finishBtn: Button
    private lateinit var cancelBtn: Button
    private var startedRecording = false
    private var finishedHandled = false
    private var autoSubmitToFloating = true
    private var targetPopup = false

    private val systemSpeechLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val transcript = if (result.resultCode == RESULT_OK) {
                result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim().orEmpty()
            } else ""
            when {
                transcript.isNotBlank() -> deliverTranscript(transcript)
                result.resultCode == RESULT_CANCELED -> {
                    clearRouteOrigin()
                    finish()
                }
                else -> {
                    clearRouteOrigin()
                    if (!targetPopup) {
                        FloatingAssistantController.reportLaunchFailure("未识别到语音内容，请重试。")
                    }
                    finish()
                }
            }
        }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                beginVoiceFlow()
            } else {
                clearRouteOrigin()
                if (!targetPopup) {
                    FloatingAssistantController.reportLaunchFailure("未授予麦克风权限，无法进行语音输入。")
                }
                finish()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        autoSubmitToFloating = intent?.getBooleanExtra(EXTRA_AUTO_SUBMIT_MODE, true) ?: true
        targetPopup = intent?.getBooleanExtra(EXTRA_TARGET_POPUP, false) ?: false

        if (!targetPopup) {
            FloatingAssistantService.collapseIfExpanded(this)
        }
        buildUi()
        VoicePlaybackManager.stop()

        if (!VoiceRecorderEngine.hasRecordPermission(this)) {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            beginVoiceFlow()
        }
    }

    override fun onDestroy() {
        recorder.cancel()
        if (targetPopup && !finishedHandled) {
            popupResultCallback = null
        }
        val dismissCb = popupDismissCallback
        popupDismissCallback = null
        dismissCb?.invoke()
        super.onDestroy()
    }

    private fun buildUi() {
        palette = XiaoAiOverlayTheme.resolvePalette(this)
        val p = palette

        val scrim = FrameLayout(this).apply {
            setBackgroundColor(p.scrim)
            setOnClickListener {
                recorder.cancel()
                clearRouteOrigin()
                finish()
            }
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(22), dp(20), dp(22), dp(18))
            isClickable = true
            background = XiaoAiOverlayTheme.glassPanelDrawable(this@FloatingVoiceActivity, p, 26)
        }

        val avatarHalo = XiaoAiOverlayTheme.createAvatarHaloView(this, 48)
        badgeLabel = XiaoAiOverlayTheme.createStyleBadge(this, "正在聆听", p.accentSoft, p.accent)

        titleLabel = TextView(this).apply {
            text = "请说话，我在听喵"
            textSize = 16.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(4))
        }
        statusLabel = TextView(this).apply {
            text = "说完后停顿约 1.4 秒将自动识别，或点击完成"
            textSize = 12f
            setTextColor(p.textMuted)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(12))
        }

        waveformView = XiaoAiVoiceWaveformView(this)
        timerLabel = TextView(this).apply {
            text = "00:00"
            textSize = 18f
            typeface = Typeface.MONOSPACE
            setTextColor(p.accent)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        }

        previewLabel = TextView(this).apply {
            textSize = 13f
            setTextColor(p.textPrimary)
            gravity = Gravity.CENTER
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(p.softBg)
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1).coerceAtLeast(1), p.border)
            }
            visibility = View.GONE
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, 0)
        }
        cancelBtn = Button(this).apply {
            text = "取消"
            isAllCaps = false
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.textPrimary)
            background = XiaoAiOverlayTheme.softPillDrawable(
                this@FloatingVoiceActivity,
                fill = p.softBg,
                stroke = p.border,
                radiusDp = 999,
                rippleColor = p.ripple
            )
            setPadding(dp(22), dp(8), dp(22), dp(8))
            minHeight = 0
            minimumHeight = 0
            setOnClickListener {
                HapticScheduler.fallbackPerformHaptic(this, "tick")
                recorder.cancel()
                clearRouteOrigin()
                finish()
            }
        }
        finishBtn = Button(this).apply {
            text = "完成识别"
            isAllCaps = false
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = XiaoAiOverlayTheme.primaryPillDrawable(this@FloatingVoiceActivity, 999, p.ripple)
            setPadding(dp(22), dp(8), dp(22), dp(8))
            minHeight = 0
            minimumHeight = 0
            setOnClickListener {
                HapticScheduler.fallbackPerformHaptic(this, "click")
                if (startedRecording) {
                    isEnabled = false
                    badgeLabel.text = "正在识别"
                    statusLabel.text = "正在将语音转为文字…"
                    waveformView.setTranscribing(true)
                    recorder.stopAndFinish()
                }
            }
        }
        btnRow.addView(cancelBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)).apply {
            marginEnd = dp(12)
        })
        btnRow.addView(finishBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)))

        card.addView(avatarHalo)
        card.addView(badgeLabel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })
        card.addView(titleLabel)
        card.addView(statusLabel)
        card.addView(waveformView, LinearLayout.LayoutParams(dp(120), dp(34)))
        card.addView(timerLabel)
        card.addView(previewLabel, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })
        card.addView(btnRow)

        val cardW = minOf(dp(328), (resources.displayMetrics.widthPixels - dp(32)).coerceAtLeast(dp(256)))
        val cardLp = FrameLayout.LayoutParams(cardW, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        scrim.addView(card, cardLp)
        setContentView(scrim)
    }

    private fun clearRouteOrigin() {
        if (targetPopup) {
            popupResultCallback = null
        } else {
            FloatingAssistantController.clearVoiceOrigin()
        }
    }

    private fun deliverTranscript(transcript: String) {
        badgeLabel.text = "已识别"
        statusLabel.text = "识别完成，正在填入"
        waveformView.setTranscribing(false)
        previewLabel.text = "「$transcript」"
        previewLabel.visibility = View.VISIBLE
        cancelBtn.isEnabled = false
        finishBtn.isEnabled = false

        val cb = popupResultCallback
        if (targetPopup && cb != null) {
            popupResultCallback = null
            statusLabel.postDelayed({
                if (!isFinishing) {
                    cb.invoke(transcript)
                    finish()
                }
            }, 320L)
        } else {
            statusLabel.postDelayed({
                if (!isFinishing) {
                    FloatingAssistantService.stageVoiceResult(this, transcript)
                    finish()
                }
            }, 320L)
        }
    }

    private fun beginVoiceFlow() {
        Thread {
            val status = DaemonClient.getVoiceStatus(this)
            val provider = status?.optJSONObject("settings")?.optString("sttProvider", "auto") ?: "auto"
            if (provider == "system" && VoiceRecorderEngine.isSystemSttAvailable(this)) {
                runOnUiThread {
                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                        putExtra(RecognizerIntent.EXTRA_PROMPT, "请说出要交给 Jarvis 执行的任务")
                    }
                    runCatching { systemSpeechLauncher.launch(intent) }.onFailure {
                        startNativeRecorder()
                    }
                }
            } else {
                runOnUiThread { startNativeRecorder() }
            }
        }.apply { isDaemon = true; start() }
    }

    private fun startNativeRecorder() {
        val ok = recorder.start(this, autoVadStop = true, object : VoiceRecorderEngine.Listener {
            override fun onStarted() {
                startedRecording = true
            }

            override fun onLevel(level: Float, durationMs: Long) {
                val secs = (durationMs / 1000).toInt()
                timerLabel.text = String.format(Locale.US, "%02d:%02d", secs / 60, secs % 60)
                waveformView.setLevel(level)
            }

            override fun onFinished(wavBytes: ByteArray, durationMs: Long) {
                if (finishedHandled) return
                finishedHandled = true
                finishBtn.isEnabled = false
                badgeLabel.text = "正在识别"
                statusLabel.text = "正在将语音转为文字…"
                waveformView.setTranscribing(true)
                Thread {
                    val res = DaemonClient.transcribeVoice(this@FloatingVoiceActivity, wavBytes)
                    runOnUiThread {
                        if (res.optBoolean("ok", false)) {
                            val text = res.optString("text", "").trim()
                            if (text.isNotEmpty()) {
                                deliverTranscript(text)
                                return@runOnUiThread
                            }
                        }
                        val errMsg = res.optString("hint").ifBlank { res.optString("error", "未识别到语音内容") }
                        clearRouteOrigin()
                        if (!targetPopup) {
                            FloatingAssistantController.reportLaunchFailure(errMsg)
                        }
                        finish()
                    }
                }.apply { isDaemon = true; start() }
            }

            override fun onCancelled() {
                if (!isFinishing) {
                    clearRouteOrigin()
                    finish()
                }
            }

            override fun onError(message: String) {
                if (finishedHandled) return
                finishedHandled = true
                clearRouteOrigin()
                if (!targetPopup) {
                    FloatingAssistantController.reportLaunchFailure(message)
                }
                finish()
            }
        })
        if (!ok && !isFinishing) {
            clearRouteOrigin()
            finish()
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
