package com.jarvis.ui.components

import android.os.Build
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect
import android.graphics.Shader
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import com.jarvis.ui.tokens.JarvisGlass
import com.jarvis.ui.tokens.JarvisShapes
import com.jarvis.ui.tokens.JarvisSpacing

/**
 * 毛玻璃 modifier（冷雾新增，纯新增 API）。
 *
 * API 31+（Android 12）对**被修改元素自身图层**做 blur + 饱和度提升（[JarvisGlass.FrostBlurRadius] /
 * [JarvisGlass.FrostSaturation]）；API 31 以下按 token KDoc 约定静默回退为 no-op，调用方仍叠加
 * [GlassSurface] 玻璃底，观感不塌。
 *
 * 用法：Compose 没有真正的 backdrop blur，把它加在**要被虚化的背景图层**上（例如页面底图 Box），
 * 再在上面盖 [GlassSurface]，即得到毛玻璃卡片效果：
 * ```kotlin
 * Box(Modifier.fillMaxSize().jarvisFrost()) { ...背景图... }
 * GlassSurface { ...卡片内容... }
 * ```
 */
fun Modifier.jarvisFrost(
    radius: Dp = JarvisGlass.FrostBlurRadius,
    saturation: Float = JarvisGlass.FrostSaturation
): Modifier = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
    this.graphicsLayer {
        val px = radius.toPx()
        if (px > 0f) {
            val blur = RenderEffect.createBlurEffect(px, px, Shader.TileMode.CLAMP)
            // android.graphics.RenderEffect 无 createColorMatrixEffect（已核 android-35 android.jar），
            // 饱和度矩阵走 createColorFilterEffect(ColorFilter, input) 重载，input=blur 即先模糊后调色。
            val matrixFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(saturation) })
            renderEffect = RenderEffect.createColorFilterEffect(matrixFilter, blur).asComposeRenderEffect()
        }
    }
} else {
    this
}

/**
 * 玻璃表面（冷雾新增，纯新增 API）：低透明表面 + 1dp 白 6% 内描边 + 软影，圆角默认卡 16dp。
 *
 * - 低透明：底色按 [JarvisGlass.SurfaceAlpha]（0.90）叠在下层之上，下层隐约透出；
 * - 内描边：白 6%（[JarvisGlass.InnerStrokeColor]）画在 clip 之后、只留向内的 1dp
 *   （border 宽度取 2dp，外半被 clip 裁掉，可见厚度恰为 [JarvisGlass.InnerStrokeWidth]）；
 * - 软影：[JarvisGlass.SoftShadowElevation] 的深雾色阴影，不用方硬影。
 *
 * [onClick] 非空时整卡可点（Role.Button），与 [JarvisCard] 相同的可插拔风格；不传则为纯容器。
 * 不修改任何既有组件，仅供新界面与换肤调用点选用。
 */
@Composable
fun GlassSurface(
    modifier: Modifier = Modifier,
    shape: Shape = JarvisShapes.lg,
    color: Color = MaterialTheme.colorScheme.surface,
    contentPadding: Dp = JarvisSpacing.cardPadding,
    onClick: (() -> Unit)? = null,
    onClickLabel: String? = null,
    role: Role = Role.Button,
    content: @Composable ColumnScope.() -> Unit
) {
    val interactive = if (onClick == null) {
        Modifier
    } else {
        Modifier
            .clip(shape)
            .clickable(onClickLabel = onClickLabel, role = role, onClick = onClick)
    }
    Column(
        modifier = modifier
            .shadow(
                elevation = JarvisGlass.SoftShadowElevation,
                shape = shape,
                ambientColor = JarvisGlass.SoftShadowColor,
                spotColor = JarvisGlass.SoftShadowColor
            )
            .clip(shape)
            .background(color.copy(alpha = color.alpha * JarvisGlass.SurfaceAlpha))
            // 2dp 先画后 clip：外半裁掉，可见内描边 = JarvisGlass.InnerStrokeWidth（1dp）。
            .border(BorderStroke(JarvisGlass.InnerStrokeWidth * 2, JarvisGlass.InnerStrokeColor), shape)
            .then(interactive)
            .padding(contentPadding),
        content = content
    )
}
