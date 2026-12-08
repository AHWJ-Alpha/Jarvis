package com.jarvis.app.runtime

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import java.util.Locale

internal data class HapticWaveformSpec(
    val timingsMs: LongArray,
    val amplitudes: IntArray,
    val prebakedEffectId: Int? = null,
    val isUiTick: Boolean = false
)

/**
 * 线性马达（LRA）高精度触觉调度器：
 * - 以短促调幅微包络（8–24ms/步）+ 系统预置硬件波形（TICK / CLICK / DOUBLE_CLICK / HEAVY_CLICK）
 *   替代传统“长方波 100% 满振幅”的转子马达嗡嗡震感。
 * - 自动节流合并高频滑动/连击（28ms UI 刻度防抖、450ms AI 律动防撞车），标注准确 Usage，避免 UNKNOWN 通道失真。
 */
object HapticScheduler {
    private const val UI_THROTTLE_MS = 28L
    private const val PATTERN_THROTTLE_MS = 450L
    private const val MAX_LRA_PULSE_MS = 30L

    private val scheduleLock = Any()
    @Volatile private var lastUiPlayMs = 0L
    @Volatile private var lastPatternPlayMs = 0L

    internal fun buildSpec(patternKey: String, durationMs: Long = 0L): HapticWaveformSpec {
        val key = patternKey.trim().lowercase(Locale.ROOT)
        return when (key) {
            "tick", "dock_scrub", "scrub" -> HapticWaveformSpec(
                timingsMs = longArrayOf(0L, 8L),
                amplitudes = intArrayOf(0, 95),
                prebakedEffectId = VibrationEffect.EFFECT_TICK,
                isUiTick = true
            )
            "click", "tap" -> HapticWaveformSpec(
                timingsMs = longArrayOf(0L, 12L),
                amplitudes = intArrayOf(0, 150),
                prebakedEffectId = VibrationEffect.EFFECT_CLICK,
                isUiTick = true
            )
            "confirm", "double_tap", "double_click" -> HapticWaveformSpec(
                timingsMs = longArrayOf(0L, 12L, 55L, 16L),
                amplitudes = intArrayOf(0, 145, 0, 210),
                prebakedEffectId = VibrationEffect.EFFECT_DOUBLE_CLICK,
                isUiTick = true
            )
            "heavy", "heavy_click", "snap" -> HapticWaveformSpec(
                timingsMs = longArrayOf(0L, 18L),
                amplitudes = intArrayOf(0, 220),
                prebakedEffectId = VibrationEffect.EFFECT_HEAVY_CLICK,
                isUiTick = true
            )
            "pulse", "nudge" -> HapticWaveformSpec(
                timingsMs = longArrayOf(0L, 12L, 60L, 16L, 10L),
                amplitudes = intArrayOf(0, 125, 0, 200, 65),
                isUiTick = false
            )
            "heartbeat" -> HapticWaveformSpec(
                // 双击柔起振-主振-收尾心律包络（每段起振 <= 18ms，彻底告别转子长嗡鸣）
                timingsMs = longArrayOf(0L, 12L, 14L, 10L, 95L, 12L, 18L, 12L, 340L, 12L, 14L, 10L, 95L, 12L, 16L, 10L),
                amplitudes = intArrayOf(0, 85, 150, 55, 0, 120, 225, 70, 0, 75, 135, 50, 0, 110, 200, 60),
                isUiTick = false
            )
            "purr" -> HapticWaveformSpec(
                // 轻柔猫呼噜微脉冲涟漪（低振幅 <= 110，避免刺手）
                timingsMs = longArrayOf(0L, 14L, 24L, 16L, 24L, 18L, 24L, 16L, 24L, 14L, 110L, 14L, 24L, 16L, 24L, 18L, 24L, 14L),
                amplitudes = intArrayOf(0, 50, 0, 80, 0, 110, 0, 85, 0, 55, 0, 48, 0, 78, 0, 105, 0, 52),
                isUiTick = false
            )
            "spooky" -> HapticWaveformSpec(
                // 渐强四连清脆叩击包络，干脆利落
                timingsMs = longArrayOf(0L, 14L, 85L, 16L, 70L, 18L, 55L, 24L, 12L),
                amplitudes = intArrayOf(0, 90, 0, 145, 0, 200, 0, 245, 80),
                isUiTick = false
            )
            else -> when {
                durationMs in 1L..25L -> HapticWaveformSpec(
                    timingsMs = longArrayOf(0L, 8L),
                    amplitudes = intArrayOf(0, 95),
                    prebakedEffectId = VibrationEffect.EFFECT_TICK,
                    isUiTick = true
                )
                durationMs <= 55L -> HapticWaveformSpec(
                    timingsMs = longArrayOf(0L, 12L),
                    amplitudes = intArrayOf(0, 150),
                    prebakedEffectId = VibrationEffect.EFFECT_CLICK,
                    isUiTick = true
                )
                else -> HapticWaveformSpec(
                    timingsMs = longArrayOf(0L, 14L, 24L, 14L),
                    amplitudes = intArrayOf(0, 110, 185, 65),
                    isUiTick = false
                )
            }
        }
    }

    internal fun shouldThrottle(nowMs: Long, lastMs: Long, isUiTick: Boolean): Boolean {
        if (lastMs <= 0L || nowMs < lastMs) return false
        val windowMs = if (isUiTick) UI_THROTTLE_MS else PATTERN_THROTTLE_MS
        return (nowMs - lastMs) < windowMs
    }

    fun playUi(context: Context, style: String = "tick"): Boolean =
        play(context, style.ifBlank { "tick" }, 0L)

    fun play(context: Context, patternKey: String, durationMs: Long = 0L): Boolean {
        if (ProactiveAssistantManager(context).isInCall()) return false
        val spec = buildSpec(patternKey, durationMs)
        val now = SystemClock.elapsedRealtime()
        synchronized(scheduleLock) {
            val last = if (spec.isUiTick) lastUiPlayMs else lastPatternPlayMs
            if (shouldThrottle(now, last, spec.isUiTick)) return true
            if (spec.isUiTick) lastUiPlayMs = now else lastPatternPlayMs = now
        }

        val vibrator = resolveVibrator(context) ?: return false
        if (!vibrator.hasVibrator()) return false

        return runCatching {
            if (!spec.isUiTick) vibrator.cancel()
            val effect = buildVibrationEffect(vibrator, spec)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val attrs = VibrationAttributes.Builder()
                    .setUsage(VibrationAttributes.USAGE_TOUCH)
                    .build()
                vibrator.vibrate(effect, attrs)
            } else {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                @Suppress("DEPRECATION")
                vibrator.vibrate(effect, attrs)
            }
            true
        }.getOrDefault(false)
    }

    private fun resolveVibrator(context: Context): Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }

    private fun buildVibrationEffect(vibrator: Vibrator, spec: HapticWaveformSpec): VibrationEffect {
        val effectId = spec.prebakedEffectId
        if (effectId != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val supported = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    vibrator.areEffectsSupported(effectId).firstOrNull() == Vibrator.VIBRATION_EFFECT_SUPPORT_YES
                }.getOrDefault(false)
            } else true
            if (supported) {
                runCatching { return VibrationEffect.createPredefined(effectId) }
            }
        }
        return if (vibrator.hasAmplitudeControl()) {
            VibrationEffect.createWaveform(spec.timingsMs, spec.amplitudes, -1)
        } else {
            val compactTimings = LongArray(spec.timingsMs.size) { i ->
                if (spec.amplitudes[i] > 0) spec.timingsMs[i].coerceAtMost(MAX_LRA_PULSE_MS) else spec.timingsMs[i]
            }
            VibrationEffect.createWaveform(compactTimings, -1)
        }
    }

    fun fallbackPerformHaptic(view: android.view.View, style: String = "tick") {
        val context = view.context
        if (!playUi(context, style)) {
            val code = when (style) {
                "heavy" -> HapticFeedbackConstants.LONG_PRESS
                "tick" -> HapticFeedbackConstants.CLOCK_TICK
                else -> HapticFeedbackConstants.KEYBOARD_TAP
            }
            view.performHapticFeedback(code)
        }
    }
}
