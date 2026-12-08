package com.jarvis.app.runtime

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import com.jarvis.ui.theme.ThemeMode

/**
 * 主 App（app.css HyperOS 超级小爱珍珠玻璃 / MistNight）配色镜像，供悬浮窗、语音窗及全部原生弹窗共享。
 */
internal data class XiaoAiOverlayPalette(
    val isDark: Boolean,
    val panelTop: Int,
    val panelBottom: Int,
    val cardBg: Int,
    val softBg: Int,
    val inputBg: Int,
    val border: Int,
    val borderSubtle: Int,
    val textPrimary: Int,
    val textMuted: Int,
    val accent: Int,
    val accentSoft: Int,
    val rose: Int,
    val roseSoft: Int,
    val red: Int,
    val redSoft: Int,
    val scrim: Int,
    val handleColor: Int,
    val ripple: Int
)

internal enum class XiaoAiIconKind {
    MIC,
    STOP,
    SPEAKER,
    SEND,
    EXPAND_MAIN,
    CLOSE,
    SCAN,
    SPARKLE,
    HEART,
    CHAT,
    BOLT,
    ALERT
}

internal object XiaoAiOverlayTheme {
    val IRIDESCENT_RIM = intArrayOf(0xB838BDF8.toInt(), 0xC86366F1.toInt(), 0xD0A855F7.toInt(), 0xB8F472B6.toInt())
    val ROSE_RIM = intArrayOf(0xCCFB7185.toInt(), 0xD8EC4899.toInt(), 0xCCA855F7.toInt())
    val GHOST_RIM = intArrayOf(0xCCF43F5E.toInt(), 0xCCB91C1C.toInt(), 0xCC7C3AED.toInt())
    val GLITCH_RIM = intArrayOf(0xCC22D3EE.toInt(), 0xCC10B981.toInt(), 0xCC6366F1.toInt())
    val QUESTION_RIM = intArrayOf(0xCC38BDF8.toInt(), 0xCC4F6EF7.toInt(), 0xCC818CF8.toInt())

    fun paletteFor(isDark: Boolean): XiaoAiOverlayPalette = if (isDark) {
        XiaoAiOverlayPalette(
            isDark = true,
            panelTop = 0xF2121A30.toInt(),
            panelBottom = 0xEE162038.toInt(),
            cardBg = 0xE61B2540.toInt(),
            softBg = 0xB81E2A45.toInt(),
            inputBg = 0xDE0E1528.toInt(),
            border = 0x3394A3B8.toInt(),
            borderSubtle = 0x2294A3B8.toInt(),
            textPrimary = 0xFFEEF3FF.toInt(),
            textMuted = 0xFF98A8C7.toInt(),
            accent = 0xFF7C9BFF.toInt(),
            accentSoft = 0x2E7C9BFF.toInt(),
            rose = 0xFFF472B6.toInt(),
            roseSoft = 0x2EF472B6.toInt(),
            red = 0xFFF87171.toInt(),
            redSoft = 0x2EF87171.toInt(),
            scrim = 0x7A050814.toInt(),
            handleColor = 0x44CBD5E1.toInt(),
            ripple = 0x3D7C9BFF.toInt()
        )
    } else {
        XiaoAiOverlayPalette(
            isDark = false,
            panelTop = 0xF5F7FAFF.toInt(),
            panelBottom = 0xF0EEF4FF.toInt(),
            cardBg = 0xF7FFFFFF.toInt(),
            softBg = 0xD8EEF3FF.toInt(),
            inputBg = 0xF2FFFFFF.toInt(),
            border = 0x2B6376A5.toInt(),
            borderSubtle = 0x1F6376A5.toInt(),
            textPrimary = 0xFF161E31.toInt(),
            textMuted = 0xFF5D6C89.toInt(),
            accent = 0xFF4F6EF7.toInt(),
            accentSoft = 0x204F6EF7.toInt(),
            rose = 0xFFDB2777.toInt(),
            roseSoft = 0x1FDB2777.toInt(),
            red = 0xFFDC2626.toInt(),
            redSoft = 0x1FDC2626.toInt(),
            scrim = 0x520F172A.toInt(),
            handleColor = 0x385D6C89.toInt(),
            ripple = 0x334F6EF7.toInt()
        )
    }

    fun resolvePalette(context: Context): XiaoAiOverlayPalette {
        val colors = FloatingThemePalette.read(context)
        return paletteFor(colors.mode == ThemeMode.DARK)
    }

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    fun glassPanelDrawable(
        context: Context,
        palette: XiaoAiOverlayPalette,
        cornerDp: Int = 24,
        rimColors: IntArray = IRIDESCENT_RIM
    ): Drawable = XiaoAiGlassPanelDrawable(
        palette = palette,
        cornerPx = dp(context, cornerDp).toFloat(),
        rimStrokePx = dp(context, 2).toFloat().coerceAtLeast(3f),
        rimColors = rimColors
    )

    fun primaryPillDrawable(
        context: Context,
        radiusDp: Int = 999,
        rippleColor: Int = 0x3DFFFFFF.toInt()
    ): Drawable {
        val radius = dp(context, radiusDp).toFloat()
        val content = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFF4F6EF7.toInt(), 0xFF7C5CFF.toInt())
        ).apply { cornerRadius = radius }
        val mask = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = radius
        }
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    fun rosePillDrawable(
        context: Context,
        radiusDp: Int = 999,
        rippleColor: Int = 0x3DFFFFFF.toInt()
    ): Drawable {
        val radius = dp(context, radiusDp).toFloat()
        val content = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFFF43F5E.toInt(), 0xFFEC4899.toInt())
        ).apply { cornerRadius = radius }
        val mask = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = radius
        }
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    fun softPillDrawable(
        context: Context,
        fill: Int,
        stroke: Int?,
        radiusDp: Int = 999,
        rippleColor: Int
    ): Drawable {
        val radius = dp(context, radiusDp).toFloat()
        val content = GradientDrawable().apply {
            setColor(fill)
            cornerRadius = radius
            if (stroke != null) setStroke(dp(context, 1).coerceAtLeast(1), stroke)
        }
        val mask = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = radius
        }
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    fun createAvatarHaloView(
        context: Context,
        sizeDp: Int,
        ringColors: IntArray = IRIDESCENT_RIM
    ): FrameLayout {
        val theme = FloatingThemePalette.read(context)
        val ring = FrameLayout(context).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, ringColors).apply {
                shape = GradientDrawable.OVAL
            }
            val pad = dp(context, 2).coerceAtLeast(2)
            setPadding(pad, pad, pad, pad)
        }
        val avatar = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            val customBmp = CustomArtworkStore.loadBitmap(context, CustomArtworkStore.Slot.FLOATING_AVATAR)
            if (customBmp != null) setImageBitmap(customBmp) else setImageResource(theme.avatarRes)
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
            clipToOutline = true
        }
        val sizePx = dp(context, sizeDp)
        ring.addView(avatar, FrameLayout.LayoutParams(-1, -1))
        ring.layoutParams = android.view.ViewGroup.LayoutParams(sizePx, sizePx)
        return ring
    }

    fun createStyleBadge(context: Context, label: String, bg: Int, fg: Int): TextView =
        TextView(context).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(fg)
            setSingleLine(true)
            setPadding(dp(context, 9), dp(context, 3), dp(context, 9), dp(context, 3))
            background = GradientDrawable().apply {
                setColor(bg)
                cornerRadius = dp(context, 999).toFloat()
            }
        }

    fun createCircleIconButton(
        context: Context,
        icon: XiaoAiIconKind,
        fill: Int,
        iconTint: Int,
        ripple: Int,
        stroke: Int? = null,
        contentDesc: String = "",
        iconPadDp: Int = 7,
        onClick: () -> Unit
    ): ImageButton = ImageButton(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        isClickable = true
        isFocusable = true
        if (contentDesc.isNotBlank()) contentDescription = contentDesc
        val p = dp(context, iconPadDp)
        setPadding(p, p, p, p)
        styleCircleIconButton(this, context, icon, fill, iconTint, ripple, stroke)
        setOnClickListener {
            HapticScheduler.fallbackPerformHaptic(this, "tick")
            onClick()
        }
    }

    fun styleCircleIconButton(
        btn: ImageButton,
        context: Context,
        icon: XiaoAiIconKind,
        fill: Int,
        iconTint: Int,
        ripple: Int,
        stroke: Int? = null
    ) {
        btn.setImageDrawable(XiaoAiVectorIconDrawable(icon, iconTint, context.resources.displayMetrics.density))
        btn.background = softPillDrawable(context, fill, stroke, radiusDp = 999, rippleColor = ripple)
    }
}

private class XiaoAiGlassPanelDrawable(
    private val palette: XiaoAiOverlayPalette,
    private val cornerPx: Float,
    private val rimStrokePx: Float,
    private val rimColors: IntArray
) : Drawable() {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = rimStrokePx
    }
    private val rect = RectF()

    override fun draw(canvas: Canvas) {
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        if (w <= 0f || h <= 0f) return
        val inset = rimStrokePx / 2f
        rect.set(bounds.left + inset, bounds.top + inset, bounds.right - inset, bounds.bottom - inset)

        fillPaint.shader = LinearGradient(
            rect.left, rect.top, rect.right, rect.bottom,
            palette.panelTop, palette.panelBottom, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, cornerPx, cornerPx, fillPaint)

        highlightPaint.shader = LinearGradient(
            0f, rect.top, 0f, rect.top + h * 0.24f,
            Color.argb(if (palette.isDark) 32 else 110, 255, 255, 255),
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, cornerPx, cornerPx, highlightPaint)

        val positions = FloatArray(rimColors.size) { i ->
            if (rimColors.size <= 1) 0f else i.toFloat() / (rimColors.size - 1)
        }
        rimPaint.shader = LinearGradient(
            rect.left, rect.top, rect.right, rect.bottom,
            rimColors, positions, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, cornerPx, cornerPx, rimPaint)
    }

    override fun getOutline(outline: Outline) {
        outline.setRoundRect(bounds, cornerPx)
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
        highlightPaint.alpha = alpha
        rimPaint.alpha = alpha
    }

    override fun setColorFilter(filter: ColorFilter?) {
        fillPaint.colorFilter = filter
        highlightPaint.colorFilter = filter
        rimPaint.colorFilter = filter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

internal class XiaoAiVectorIconDrawable(
    private val kind: XiaoAiIconKind,
    tint: Int,
    private val density: Float
) : Drawable() {
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tint
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tint
        style = Paint.Style.FILL
    }
    private val path = Path()
    private val rect = RectF()

    override fun draw(canvas: Canvas) {
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        if (w <= 0f || h <= 0f) return
        val side = minOf(w, h)
        val ox = bounds.left + (w - side) / 2f
        val oy = bounds.top + (h - side) / 2f
        val u = side / 24f
        strokePaint.strokeWidth = maxOf(2f * density, 2.1f * u)

        fun px(x: Float) = ox + x * u
        fun py(y: Float) = oy + y * u

        when (kind) {
            XiaoAiIconKind.MIC -> {
                rect.set(px(9f), py(2.5f), px(15f), py(13.5f))
                canvas.drawRoundRect(rect, 3f * u, 3f * u, strokePaint)
                rect.set(px(5f), py(3.5f), px(19f), py(17.5f))
                canvas.drawArc(rect, 0f, 180f, false, strokePaint)
                canvas.drawLine(px(12f), py(17.5f), px(12f), py(21.5f), strokePaint)
                canvas.drawLine(px(8.5f), py(21.5f), px(15.5f), py(21.5f), strokePaint)
            }
            XiaoAiIconKind.STOP -> {
                rect.set(px(6f), py(6f), px(18f), py(18f))
                canvas.drawRoundRect(rect, 3.2f * u, 3.2f * u, fillPaint)
            }
            XiaoAiIconKind.SPEAKER -> {
                path.reset()
                path.moveTo(px(11f), py(5f))
                path.lineTo(px(6.5f), py(9f))
                path.lineTo(px(2.5f), py(9f))
                path.lineTo(px(2.5f), py(15f))
                path.lineTo(px(6.5f), py(15f))
                path.lineTo(px(11f), py(19f))
                path.close()
                canvas.drawPath(path, strokePaint)
                rect.set(px(11.5f), py(8f), px(16.5f), py(16f))
                canvas.drawArc(rect, -52f, 104f, false, strokePaint)
                rect.set(px(13.5f), py(5f), px(20.5f), py(19f))
                canvas.drawArc(rect, -52f, 104f, false, strokePaint)
            }
            XiaoAiIconKind.SEND -> {
                canvas.drawLine(px(12f), py(19f), px(12f), py(5f), strokePaint)
                path.reset()
                path.moveTo(px(6f), py(11f))
                path.lineTo(px(12f), py(5f))
                path.lineTo(px(18f), py(11f))
                canvas.drawPath(path, strokePaint)
            }
            XiaoAiIconKind.EXPAND_MAIN -> {
                path.reset()
                path.moveTo(px(14f), py(5f))
                path.lineTo(px(19f), py(5f))
                path.lineTo(px(19f), py(10f))
                canvas.drawPath(path, strokePaint)
                canvas.drawLine(px(19f), py(5f), px(11.5f), py(12.5f), strokePaint)
                path.reset()
                path.moveTo(px(18f), py(14f))
                path.lineTo(px(18f), py(17f))
                path.quadTo(px(18f), py(19f), px(16f), py(19f))
                path.lineTo(px(7f), py(19f))
                path.quadTo(px(5f), py(19f), px(5f), py(17f))
                path.lineTo(px(5f), py(8f))
                path.quadTo(px(5f), py(6f), px(7f), py(6f))
                path.lineTo(px(10f), py(6f))
                canvas.drawPath(path, strokePaint)
            }
            XiaoAiIconKind.CLOSE -> {
                canvas.drawLine(px(6.5f), py(6.5f), px(17.5f), py(17.5f), strokePaint)
                canvas.drawLine(px(17.5f), py(6.5f), px(6.5f), py(17.5f), strokePaint)
            }
            XiaoAiIconKind.SCAN -> {
                path.reset()
                path.moveTo(px(4f), py(8.5f)); path.lineTo(px(4f), py(5f)); path.lineTo(px(8.5f), py(5f))
                path.moveTo(px(15.5f), py(5f)); path.lineTo(px(20f), py(5f)); path.lineTo(px(20f), py(8.5f))
                path.moveTo(px(4f), py(15.5f)); path.lineTo(px(4f), py(19f)); path.lineTo(px(8.5f), py(19f))
                path.moveTo(px(15.5f), py(19f)); path.lineTo(px(20f), py(19f)); path.lineTo(px(20f), py(15.5f))
                canvas.drawPath(path, strokePaint)
                canvas.drawLine(px(6f), py(12f), px(18f), py(12f), strokePaint)
            }
            XiaoAiIconKind.SPARKLE -> {
                path.reset()
                path.moveTo(px(12f), py(3f))
                path.quadTo(px(12.5f), py(11.5f), px(21f), py(12f))
                path.quadTo(px(12.5f), py(12.5f), px(12f), py(21f))
                path.quadTo(px(11.5f), py(12.5f), px(3f), py(12f))
                path.quadTo(px(11.5f), py(11.5f), px(12f), py(3f))
                path.close()
                canvas.drawPath(path, strokePaint)
            }
            XiaoAiIconKind.HEART -> {
                path.reset()
                path.moveTo(px(12f), py(20f))
                path.cubicTo(px(4f), py(14.5f), px(3.5f), py(8f), px(7.5f), py(5.5f))
                path.cubicTo(px(9.8f), py(4f), px(11.5f), py(5.8f), px(12f), py(7.2f))
                path.cubicTo(px(12.5f), py(5.8f), px(14.2f), py(4f), px(16.5f), py(5.5f))
                path.cubicTo(px(20.5f), py(8f), px(20f), py(14.5f), px(12f), py(20f))
                path.close()
                canvas.drawPath(path, strokePaint)
            }
            XiaoAiIconKind.CHAT -> {
                path.reset()
                path.moveTo(px(5f), py(6f))
                path.quadTo(px(4f), py(6f), px(4f), py(8f))
                path.lineTo(px(4f), py(15f))
                path.quadTo(px(4f), py(17f), px(6f), py(17f))
                path.lineTo(px(8f), py(17f))
                path.lineTo(px(7.5f), py(20.5f))
                path.lineTo(px(12f), py(17f))
                path.lineTo(px(18f), py(17f))
                path.quadTo(px(20f), py(17f), px(20f), py(15f))
                path.lineTo(px(20f), py(8f))
                path.quadTo(px(20f), py(6f), px(18f), py(6f))
                path.close()
                canvas.drawPath(path, strokePaint)
            }
            XiaoAiIconKind.BOLT -> {
                path.reset()
                path.moveTo(px(13f), py(3f))
                path.lineTo(px(6f), py(13.5f))
                path.lineTo(px(11.5f), py(13.5f))
                path.lineTo(px(10.5f), py(21f))
                path.lineTo(px(18f), py(10.5f))
                path.lineTo(px(12.5f), py(10.5f))
                path.close()
                canvas.drawPath(path, strokePaint)
            }
            XiaoAiIconKind.ALERT -> {
                path.reset()
                path.moveTo(px(12f), py(3.5f))
                path.lineTo(px(20.5f), py(19f))
                path.lineTo(px(3.5f), py(19f))
                path.close()
                canvas.drawPath(path, strokePaint)
                canvas.drawLine(px(12f), py(9.5f), px(12f), py(14f), strokePaint)
                canvas.drawCircle(px(12f), py(16.6f), 0.9f * u, fillPaint)
            }
        }
    }

    override fun setAlpha(alpha: Int) {
        strokePaint.alpha = alpha
        fillPaint.alpha = alpha
    }

    override fun setColorFilter(filter: ColorFilter?) {
        strokePaint.colorFilter = filter
        fillPaint.colorFilter = filter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

internal class XiaoAiVoiceWaveformView(context: Context) : View(context) {
    private val weights = floatArrayOf(0.52f, 0.84f, 1.0f, 0.84f, 0.52f)
    private var level = 0.15f
    private var transcribing = false
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val barRect = RectF()

    fun setLevel(rms: Float) {
        transcribing = false
        level = rms.coerceIn(0f, 1f)
        invalidate()
    }

    fun setTranscribing(active: Boolean) {
        transcribing = active
        if (active) level = 0.35f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val density = resources.displayMetrics.density
        val barW = (3.5f * density).coerceAtLeast(4f)
        val gap = (3.5f * density).coerceAtLeast(4f)
        val totalW = weights.size * barW + (weights.size - 1) * gap
        var startX = (w - totalW) / 2f
        val minH = (6f * density).coerceAtMost(h * 0.4f)
        val maxSpan = (h - minH).coerceAtLeast(minH)

        paint.shader = LinearGradient(
            0f, 0f, w, h,
            intArrayOf(0xFF38BDF8.toInt(), 0xFF6366F1.toInt(), 0xFFA855F7.toInt(), 0xFFF472B6.toInt()),
            null,
            Shader.TileMode.CLAMP
        )

        weights.forEach { weight ->
            val ratio = if (transcribing) 0.32f * weight else (level * weight + 0.14f).coerceIn(0.14f, 1f)
            val barH = (minH + maxSpan * ratio).coerceAtMost(h)
            val top = (h - barH) / 2f
            barRect.set(startX, top, startX + barW, top + barH)
            canvas.drawRoundRect(barRect, barW / 2f, barW / 2f, paint)
            startX += barW + gap
        }
    }
}
