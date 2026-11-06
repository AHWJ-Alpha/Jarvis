package com.jarvis.ui.components

import android.provider.Settings
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.animation.core.Spring
import com.jarvis.ui.tokens.JarvisMotion

/**
 * 呼吸光点（冷雾新增，纯新增 API）：透明度在 [JarvisMotion.BreathAlphaMin]↔
 * [JarvisMotion.BreathAlphaMax]（0.55↔0.9）之间按 [JarvisMotion.BreathHalfCycleMs] 半周期往返，
 * 一个完整呼吸 5s，落在规范 4–6s 内。
 *
 * 尊重系统「动画时长」缩放：ANIMATOR_DURATION_SCALE=0（减少动画）时完全静止在区间中值，
 * 不做任何透明度变化；>0 时正常呼吸。
 */
@Composable
fun BreathingDot(
    modifier: Modifier = Modifier,
    size: Dp = 10.dp,
    color: Color = MaterialTheme.colorScheme.primary
) {
    val context = LocalContext.current
    val animatorScale = remember(context) {
        runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            )
        }.getOrDefault(1f)
    }
    val transition = rememberInfiniteTransition(label = "breathing-dot")
    val t by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(JarvisMotion.BreathHalfCycleMs, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "breathing-dot-t"
    )
    val mid = (JarvisMotion.BreathAlphaMin + JarvisMotion.BreathAlphaMax) / 2f
    val alpha = if (animatorScale <= 0f) {
        mid
    } else {
        JarvisMotion.BreathAlphaMin +
            (JarvisMotion.BreathAlphaMax - JarvisMotion.BreathAlphaMin) * t
    }
    Box(
        modifier = modifier
            .size(size)
            .graphicsLayer { this.alpha = alpha }
            .background(color, CircleShape)
    )
}

/**
 * 柔和淡入（进出场上半）：[JarvisMotion.EnterMs]（200ms）+ 自底 [JarvisMotion.EnterRise]（6px）升入。
 * 用法：`AnimatedVisibility(visible) { ... }` 传 `enter = jarvisEnterTransition()`。
 */
@Composable
fun jarvisEnterTransition(): EnterTransition {
    val rise = with(LocalDensity.current) { JarvisMotion.EnterRise.roundToPx() }
    val slide: androidx.compose.animation.core.FiniteAnimationSpec<IntOffset> =
        tween(JarvisMotion.EnterMs, easing = FastOutSlowInEasing)
    return fadeIn(tween(JarvisMotion.EnterMs, easing = FastOutSlowInEasing)) +
        slideInVertically(slide) { rise }
}

/**
 * 柔和淡出（进出场下半）：[JarvisMotion.ExitMs]（180ms）+ 向下 [JarvisMotion.EnterRise]（6px）落出，
 * 与入场同一段位移距离，规范「滑入滑出都从这个距离起落」。
 */
@Composable
fun jarvisExitTransition(): ExitTransition {
    val rise = with(LocalDensity.current) { JarvisMotion.EnterRise.roundToPx() }
    val slide: androidx.compose.animation.core.FiniteAnimationSpec<IntOffset> =
        tween(JarvisMotion.ExitMs, easing = FastOutSlowInEasing)
    return fadeOut(tween(JarvisMotion.ExitMs, easing = FastOutSlowInEasing)) +
        slideOutVertically(slide) { rise }
}

/**
 * 无需 AnimatedVisibility 的柔和进出场 modifier：元素留在组合里，可见性切换时
 * 透明度 0↔1 + 纵向 6px 位移，时长分别取 [JarvisMotion.EnterMs]/[JarvisMotion.ExitMs]。
 *
 * 隐藏态在透明度为 0 之外还用 pointerInput 吃掉点击，避免不可见元素穿透点击。
 */
@Composable
fun Modifier.jarvisEnterExit(visible: Boolean): Modifier {
    val progress by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = tween(
            if (visible) JarvisMotion.EnterMs else JarvisMotion.ExitMs,
            easing = FastOutSlowInEasing
        ),
        label = "jarvis-enter-exit"
    )
    val risePx = with(LocalDensity.current) { JarvisMotion.EnterRise.toPx() }
    val hidden = !visible
    return this
        .pointerInput(hidden) {
            // 吞掉点击，隐藏元素不把点击漏给下层；可见分支不注册手势、不拦截任何输入。
            if (hidden) detectTapGestures(onTap = { })
        }
        .graphicsLayer {
            alpha = progress
            translationY = (1f - progress) * risePx
        }
}

/**
 * 冷雾按压缩放（0.98，规范值）：与既有 [com.jarvis.ui.tokens.jarvisPressScale]（0.96，老组件手感）
 * 并存，新增调用点按需选用；纯新增，不改既有实现。
 */
fun Modifier.jarvisSoftPressScale(): Modifier = composed {
    val pressed = remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (pressed.value) JarvisMotion.SoftPressScale else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "soft-press-scale"
    )
    graphicsLayer {
        scaleX = scale
        scaleY = scale
    }.pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false)
            pressed.value = true
            try {
                waitForUpOrCancellation()
            } finally {
                pressed.value = false
            }
        }
    }
}
