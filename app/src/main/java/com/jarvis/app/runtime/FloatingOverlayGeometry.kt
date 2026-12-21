package com.jarvis.app.runtime

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * 悬浮控制岛三档形态：
 * - BUBBLE：48dp 侧边悬浮球（闲置 3 秒自动半藏出屏边）
 * - CAPSULE：48dp 顶部居中动态胶囊（两行进度 + 点击展开卡片 + 停止/最小化）
 * - CARD：完整玻璃态对话与操控卡片（支持执行中随时中途插话）
 */
enum class OverlayMode {
    BUBBLE,
    CAPSULE,
    CARD
}

object FloatingOverlayGeometry {
    const val BUBBLE_EDGE_PEEK_IDLE_MS = 3000L
    const val IME_AVOID_ANIM_MS = 240L
    const val CAPSULE_HEIGHT_DP = 48
    const val SAFE_GAP_DP = 12

    /**
     * 胶囊宽度按 8dp 取整，限制在 [184dp, min(屏宽 - 24dp, 368dp)]。
     */
    fun computeCapsuleWidthPx(
        screenWidthPx: Int,
        density: Float,
        headline: String,
        subline: String
    ): Int {
        val d = density.coerceAtLeast(1f)
        val minW = (184f * d).toInt()
        val maxW = min(screenWidthPx - (24f * d).toInt(), (368f * d).toInt()).coerceAtLeast(minW)
        val longestChars = max(headline.length, subline.length)
        // 头像 + 双按钮 + 边距约 116dp，每字符约 11dp 估算
        val estDp = 116f + longestChars * 10.5f
        val snappedDp = (ceil(estDp / 8.0).toInt() * 8)
        return (snappedDp * d).toInt().coerceIn(minW, maxW)
    }

    /**
     * 侧边小球闲置 3s 后半藏出屏边的偏移量（负值表示向贴边方向缩进 36%）。
     */
    fun computeEdgePeekX(bubbleSizePx: Int): Int {
        return -(bubbleSizePx * 0.36f).toInt().coerceAtLeast(1)
    }

    /**
     * 键盘或底部确认卡弹出时计算避让后的顶部 Y 坐标：
     * 保证悬浮体底部距键盘上沿 >= keyboardGapPx，且顶部不越过状态栏下方 statusBarGuardPx。
     */
    fun computeImeAvoidedY(
        desiredY: Int,
        overlayHeightPx: Int,
        contentHeightPx: Int,
        imeHeightPx: Int,
        statusBarGuardPx: Int,
        keyboardGapPx: Int
    ): Int {
        val maxBaseY = (contentHeightPx - overlayHeightPx).coerceAtLeast(statusBarGuardPx)
        val clampedDesired = desiredY.coerceIn(statusBarGuardPx, maxBaseY)
        if (imeHeightPx <= 0 || imeHeightPx >= contentHeightPx) {
            return clampedDesired
        }
        val aboveImeY = (contentHeightPx - imeHeightPx - overlayHeightPx - keyboardGapPx)
            .coerceIn(statusBarGuardPx, maxBaseY)
        return if (clampedDesired > aboveImeY) {
            aboveImeY
        } else {
            val topSide = statusBarGuardPx
            if (abs(clampedDesired - aboveImeY) <= abs(clampedDesired - topSide)) clampedDesired else clampedDesired
        }
    }
}
