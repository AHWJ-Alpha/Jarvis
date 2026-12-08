package com.jarvis.ui.themes

import android.os.Build
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.CallSplit
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.automirrored.filled.Login
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.jarvis.app.R
import com.jarvis.app.runtime.ApiKeyProfile
import com.jarvis.app.runtime.ApiKeyProfileStore
import com.jarvis.app.runtime.ChatAttachmentHelper
import com.jarvis.app.runtime.ChatMessage
import com.jarvis.app.runtime.ChatMessageRole
import com.jarvis.app.runtime.CompanionMemoryCard
import com.jarvis.app.runtime.CompanionMemoryStore
import com.jarvis.app.runtime.ConversationStore
import com.jarvis.app.runtime.CustomArtworkStore
import com.jarvis.app.runtime.ModelEndpointProbe
import com.jarvis.app.runtime.OpenClawProcessManager
import com.jarvis.app.runtime.RuntimeDiagnostics
import com.jarvis.app.runtime.RuntimeState
import com.jarvis.app.runtime.VirtualDisplayController
import com.jarvis.app.runtime.SocialWatchdogManager
import com.jarvis.app.runtime.UploadedChatAttachment
import com.jarvis.app.runtime.WorkspaceProfile
import androidx.compose.ui.zIndex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.jarvis.ui.components.*
import com.jarvis.ui.theme.*
import com.jarvis.ui.tokens.*
import kotlinx.coroutines.launch
import org.json.JSONObject
import kotlin.math.roundToInt

/** 雾夜深色色板（WCAG 2.1 高对比度校验） */
private val MistDark = ThemePalette(
    primary = Color(0xFF8FA8C8),
    onPrimary = Color(0xFF0D1017),
    secondary = Color(0xFFA99CC4),
    onSecondary = Color(0xFF221C30),
    background = Color(0xFF0F1218),
    onBackground = Color(0xFFE8EAF2),
    surface = Color(0xE61A2029),
    onSurface = Color(0xFFE8EAF2),
    surfaceContainerLow = Color(0xFF141821),
    surfaceContainer = Color(0xFF212938),
    surfaceContainerHigh = Color(0xFF2B3446),
    onSurfaceVariant = Color(0xFF9AA1B4),
    outline = Color(0xFF4A5468),
    borderSubtle = Color(0xFF394154),
    divider = Color(0xFF2B3342),
    error = Color(0xFFFF9AA2),
    onError = Color(0xFF3B0B14),
    errorContainer = Color(0xFF4A1A22),
    onErrorContainer = Color(0xFFFFDDE1),
    scrim = Color(0xFF000000),
    accentSoft = Color(0xFF1E2739),
    glow = Color(0xFFD8B7BC),
    primaryContainer = Color(0xFF2A3550),
    onPrimaryContainer = Color(0xFFD9E4F4),
    tertiary = Color(0xFF9DB8E0),
    onTertiary = Color(0xFF10131A)
)

/** 雾散清晨浅色色板 */
private val MistLight = ThemePalette(
    primary = Color(0xFF4F6585),
    onPrimary = Color(0xFFFFFFFF),
    secondary = Color(0xFF6E62A3),
    onSecondary = Color(0xFFFFFFFF),
    background = Color(0xFFF4F5F9),
    onBackground = Color(0xFF2A2D38),
    surface = Color(0xE6FFFFFF),
    onSurface = Color(0xFF2A2D38),
    surfaceContainerLow = Color(0xFFFAFBFD),
    surfaceContainer = Color(0xFFEEF0F6),
    surfaceContainerHigh = Color(0xFFE3E7F0),
    onSurfaceVariant = Color(0xFF5E6578),
    outline = Color(0xFF8A93A8),
    borderSubtle = Color(0xFFC7CDDA),
    divider = Color(0xFFE1E5EE),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFF9DEDC),
    onErrorContainer = Color(0xFF410E0B),
    scrim = Color(0xFF000000),
    accentSoft = Color(0xFFE7EBF4),
    glow = Color(0xFFD8B7BC),
    primaryContainer = Color(0xFFDCE4F1),
    onPrimaryContainer = Color(0xFF2A3C58),
    tertiary = Color(0xFF56719E),
    onTertiary = Color(0xFFFFFFFF)
)

private val mistModeShort = listOf("跟随", "浅色", "深色")
private val mistModes = listOf(
    ThemeModeOverride.FOLLOW_SYSTEM, ThemeModeOverride.LIGHT, ThemeModeOverride.DARK
)
private val mistModeGlyphs: List<Pair<ImageVector, String>> = listOf(
    Icons.Default.Brightness6 to "明暗跟随系统",
    Icons.Default.LightMode to "明暗固定浅色",
    Icons.Default.DarkMode to "明暗固定深色"
)

/** iOS 液态玻璃透明度令牌 */
private object MistGlass {
    const val CARD = 0.68f
    const val COMPOSER = 0.74f
    const val BUBBLE_ME = 0.82f
    const val FIELD = 0.42f
    const val PILL = 0.56f
    const val HEADER = 0.66f
}

/**
 * 统一线性马达触觉振动引擎：无需额外权限，在小米/Android 线性马达上提供轻脆细腻的分级震感。
 */
private class MistHaptics(private val view: View) {
    /** 轻脆点击震动（按钮、开关、胶囊） */
    fun tap() {
        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    /** 棘轮刻度微震（滑动切页、分段切换、手势触发临界点） */
    fun tick() {
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    /** 确认反馈（发送消息、保存成功、滑入/滑出二级菜单） */
    fun confirm() {
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.CONTEXT_CLICK
        }
        view.performHapticFeedback(code)
    }

    /** 长按呼出菜单震动 */
    fun longPress() {
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }
}

@Composable
private fun rememberMistHaptics(): MistHaptics {
    val view = LocalView.current
    return remember(view) { MistHaptics(view) }
}

/**
 * iOS 液态玻璃核心材质：
 * 悬浮投影 + 对角线折射玻璃底色渐变 + 1.15dp 镜面高光棱边。
 */
@Composable
private fun Modifier.iosLiquidGlass(
    shape: Shape = JarvisShapes.xl,
    topAlpha: Float = 0.74f,
    bottomAlpha: Float = 0.50f,
    tinted: Boolean = false,
    elevation: Dp = 8.dp
): Modifier {
    val scheme = MaterialTheme.colorScheme
    val isDark = scheme.background.red < 0.5f
    val topColor = if (tinted) scheme.primaryContainer.copy(alpha = topAlpha) else scheme.surface.copy(alpha = topAlpha)
    val bottomColor = if (tinted) scheme.surfaceContainerHigh.copy(alpha = bottomAlpha) else scheme.surfaceContainerLow.copy(alpha = bottomAlpha)
    val rimTop = if (isDark) Color.White.copy(alpha = if (tinted) 0.36f else 0.24f) else Color.White.copy(alpha = 0.88f)
    val rimMid = scheme.primary.copy(alpha = if (tinted) 0.28f else 0.16f)
    val rimBottom = if (isDark) Color.White.copy(alpha = 0.05f) else scheme.outlineVariant.copy(alpha = 0.30f)
    val fillBrush = remember(topColor, bottomColor) { Brush.linearGradient(listOf(topColor, bottomColor)) }
    val rimBrush = remember(rimTop, rimMid, rimBottom) { Brush.linearGradient(listOf(rimTop, rimMid, rimBottom)) }
    val base = if (elevation >= 10.dp) {
        this.shadow(
            elevation = elevation.coerceAtMost(8.dp),
            shape = shape,
            clip = false,
            ambientColor = scheme.scrim.copy(alpha = if (isDark) 0.24f else 0.09f),
            spotColor = scheme.scrim.copy(alpha = if (isDark) 0.34f else 0.14f)
        )
    } else {
        this
    }
    return base
        .clip(shape)
        .background(fillBrush)
        .border(
            width = 1.15.dp,
            brush = rimBrush,
            shape = shape
        )
}

/** iOS 液态玻璃极光底板（使用缓存的径向渐变绘制，零离屏高斯模糊开销，满帧流畅） */
@Composable
private fun MistPage(
    glow: Color?,
    accent: Color?,
    content: @Composable ColumnScope.() -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val isDark = scheme.background.red < 0.5f
    val glowColor = glow ?: scheme.secondary
    val accentColor = accent ?: scheme.primary
    val midBg = if (isDark) Color(0xFF111827) else Color(0xFFEDF2FA)
    val orb1Color = accentColor.copy(alpha = if (isDark) 0.28f else 0.22f)
    val orb2Color = scheme.secondary.copy(alpha = if (isDark) 0.20f else 0.15f)
    val orb3Color = glowColor.copy(alpha = if (isDark) 0.18f else 0.13f)
    val orb4Color = accentColor.copy(alpha = if (isDark) 0.22f else 0.17f)
    Box(Modifier.fillMaxSize()) {
        Spacer(
            Modifier
                .matchParentSize()
                .drawWithCache {
                    val bgBrush = Brush.verticalGradient(listOf(scheme.background, midBg, scheme.background))
                    val c1 = Offset(size.width * 0.92f, size.height * 0.06f)
                    val r1 = size.width * 0.72f
                    val b1 = Brush.radialGradient(listOf(orb1Color, Color.Transparent), center = c1, radius = r1)

                    val c2 = Offset(size.width * 0.06f, size.height * 0.14f)
                    val r2 = size.width * 0.58f
                    val b2 = Brush.radialGradient(listOf(orb2Color, Color.Transparent), center = c2, radius = r2)

                    val c3 = Offset(size.width * 0.04f, size.height * 0.54f)
                    val r3 = size.width * 0.62f
                    val b3 = Brush.radialGradient(listOf(orb3Color, Color.Transparent), center = c3, radius = r3)

                    val c4 = Offset(size.width * 0.90f, size.height * 0.90f)
                    val r4 = size.width * 0.68f
                    val b4 = Brush.radialGradient(listOf(orb4Color, Color.Transparent), center = c4, radius = r4)

                    onDrawBehind {
                        drawRect(bgBrush)
                        drawCircle(b1, radius = r1, center = c1)
                        drawCircle(b2, radius = r2, center = c2)
                        drawCircle(b3, radius = r3, center = c3)
                        drawCircle(b4, radius = r4, center = c4)
                    }
                }
        )
        Column(Modifier.fillMaxSize(), content = content)
    }
}

private enum class SettingsPage(
    val title: String,
    val subtitle: String,
    val icon: ImageVector
) {
    APPEARANCE("外观与行为", "明暗主题 · 深度思考 · 命令通道", Icons.Default.Palette),
    MODEL("模型与人格", "API 配置 · 识图 · 全局提示词与世界书", Icons.Default.AutoAwesome),
    SAFETY("安全与 Root", "Root 权限 · 运行时 · 悬浮窗与无障碍", Icons.Default.Shield),
    FLOATING("悬浮球与手势", "尺寸形状 · 双击/三击快捷任务", Icons.Default.BubbleChart),
    REMOTE("远程控制台", "局域网网页配对 · 远程设备控制", Icons.Default.Language),
    MAINTENANCE("插件与维护", "运行时工具 · 社区插件 · 操作记忆", Icons.Default.Extension)
}

internal class MistNightTheme : JarvisThemeModule {
    override val id = "mist_night"
    override val label = "液态玻璃 · 雾夜"
    override val story = "Liquid Glass"
    override val description = "iOS 液态玻璃 · 极简手势"
    override val mode = ThemeMode.DARK
    override val artwork = ThemeArtwork(
        banner = R.drawable.theme_mist_night_banner,
        avatar = R.drawable.theme_avatar_anime,
        texture = R.drawable.theme_mist_night_texture
    )
    override val chrome = ChromeStyle.BOTTOM_BAR
    override val palette: ThemePalette = MistDark
    override val darkPalette: ThemePalette = MistDark
    override val lightPalette: ThemePalette = MistLight

    override fun floatingPalette() = FloatingPaletteSpec(
        panel = palette.surface, title = palette.onSurface, body = palette.onSurfaceVariant,
        accent = palette.primary, muted = palette.outline, bubbleRing = palette.borderSubtle
    )

    private val defaultEfforts = listOf("off", "minimal", "low", "medium", "high", "max")

    // =========================================================================
    // 1. 对话页：极简气泡（长按呼出操作）、左滑/上滑呼出二级快捷能力抽屉、紧凑输入胶囊
    // =========================================================================
    @Composable
    override fun ChatScreen(ctx: ChatUiContext) {
        val state = ctx.state
        val cb = ctx.callbacks
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val haptics = rememberMistHaptics()
        val imeVisible = WindowInsets.ime.asPaddingValues().calculateBottomPadding() > 0.dp
        val listState = rememberLazyListState()
        var quickHubOpen by remember { mutableStateOf(false) }
        var activeBubbleId by remember { mutableStateOf<String?>(null) }
        var topNotice by remember { mutableStateOf("") }
        var pendingAttachment by remember { mutableStateOf<UploadedChatAttachment?>(null) }
        var importingAttachment by remember { mutableStateOf(false) }

        val attachLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                importingAttachment = true
                scope.launch {
                    val imported = withContext(Dispatchers.IO) { ChatAttachmentHelper.importFromUri(context, uri) }
                    importingAttachment = false
                    if (imported != null) {
                        haptics.confirm()
                        pendingAttachment = imported
                    } else {
                        topNotice = "读取所选文件失败，请重试"
                    }
                }
            }
        }

        LaunchedEffect(state.conversationId, state.messages.size) {
            if (state.messages.isNotEmpty()) listState.scrollToItem(state.messages.lastIndex)
        }
        LaunchedEffect(topNotice) {
            if (topNotice.isNotBlank()) {
                kotlinx.coroutines.delay(2200)
                topNotice = ""
            }
        }

        var memorySheetOpen by remember { mutableStateOf(false) }

        // 侧滑返回优先收起二级抽屉/记忆面板/气泡菜单，不直接退出应用
        BackHandler(enabled = quickHubOpen || memorySheetOpen || activeBubbleId != null) {
            haptics.confirm()
            when {
                memorySheetOpen -> memorySheetOpen = false
                quickHubOpen -> quickHubOpen = false
                else -> activeBubbleId = null
            }
        }

        Box(Modifier.fillMaxSize()) {
            MistPage(palette.glow, palette.tertiary) {
                MistCompactHeader(
                    title = "对话",
                    shell = ctx.shell,
                    actions = {
                        JarvisIconAction(Icons.Default.Psychology, "长期记忆与继承", {
                            haptics.confirm()
                            memorySheetOpen = true
                        })
                        JarvisIconAction(Icons.Default.Widgets, "快捷能力抽屉", {
                            haptics.confirm()
                            quickHubOpen = true
                        }, tone = JarvisActionTone.ACCENT)
                        JarvisIconAction(Icons.Default.Add, "新建对话", {
                            haptics.confirm()
                            cb.onNewConversation()
                            pendingAttachment = null
                            topNotice = "已开启新对话"
                        })
                    }
                )

                if (topNotice.isNotBlank()) {
                    Box(Modifier.padding(horizontal = 16.dp, vertical = 2.dp)) {
                        NoticeLine(topNotice, tone = NoticeTone.SUCCESS)
                    }
                }

                // 主内容区支持向左滑动手势（dx < -72dp）直接呼出快捷能力二级抽屉
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .pointerInput(Unit) {
                            var totalDx = 0f
                            detectHorizontalDragGestures(
                                onDragStart = { totalDx = 0f },
                                onHorizontalDrag = { _, dragAmount -> totalDx += dragAmount },
                                onDragEnd = {
                                    if (totalDx < -140f) {
                                        haptics.confirm()
                                        quickHubOpen = true
                                    }
                                    totalDx = 0f
                                }
                            )
                        }
                ) {
                    if (state.messages.isEmpty()) {
                        Column(
                            Modifier.fillMaxSize()
                                .padding(horizontal = 16.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            AnimatedVisibility(
                                visible = !imeVisible,
                                enter = fadeIn(tween(180)),
                                exit = fadeOut(tween(140))
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    val artVersion by CustomArtworkStore.version.collectAsState()
                                    val context = LocalContext.current
                                    val customBanner = remember(artVersion) {
                                        CustomArtworkStore.loadBitmap(context, CustomArtworkStore.Slot.CHAT_BANNER)
                                    }
                                    Box(
                                        modifier = Modifier.fillMaxWidth().height(164.dp)
                                            .iosLiquidGlass(shape = JarvisShapes.xl, topAlpha = 0.72f, bottomAlpha = 0.48f, elevation = 12.dp)
                                    ) {
                                        if (customBanner != null) {
                                            Image(
                                                bitmap = customBanner.asImageBitmap(),
                                                contentDescription = null,
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier.fillMaxSize()
                                            )
                                        } else {
                                            Image(
                                                painter = painterResource(artwork.banner),
                                                contentDescription = null,
                                                contentScale = ContentScale.Crop,
                                                alignment = Alignment.CenterEnd,
                                                modifier = Modifier.fillMaxSize()
                                            )
                                        }
                                        Box(
                                            modifier = Modifier.fillMaxSize().background(
                                                Brush.verticalGradient(
                                                    listOf(
                                                        Color.White.copy(alpha = 0.06f),
                                                        Color.Transparent,
                                                        MaterialTheme.colorScheme.scrim.copy(alpha = 0.76f)
                                                    )
                                                )
                                            )
                                        )
                                        Column(
                                            modifier = Modifier.align(Alignment.BottomStart).padding(16.dp),
                                            verticalArrangement = Arrangement.spacedBy(2.dp)
                                        ) {
                                            Text(story, style = JarvisType.titleBlock, color = Color.White)
                                            Text("左滑打开快捷抽屉 · 长按气泡编辑撤销", style = JarvisType.bodyMeta, color = Color.White.copy(alpha = 0.80f))
                                        }
                                    }
                                    Spacer(Modifier.height(16.dp))
                                    Text("让想法，开始行动。", style = JarvisType.titleScreen,
                                        color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center)
                                }
                            }
                        }
                    } else {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            contentPadding = PaddingValues(top = 6.dp, bottom = 10.dp)
                        ) {
                            itemsIndexed(state.messages, key = { _, message -> message.id }) { _, message ->
                                MistMessageBubble(
                                    message = message,
                                    expandedActions = activeBubbleId == message.id,
                                    onToggleActions = {
                                        activeBubbleId = if (activeBubbleId == message.id) null else message.id
                                    },
                                    state = state,
                                    cb = cb
                                )
                            }
                        }
                    }
                }

                // 紧凑底部输入区：已移除多余快捷按键行，仅保留附件预览（有附件时）+ 带上传文件按键的紧凑输入胶囊
                Column(
                    Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (state.editingLatest) {
                        NoticeLine("正在修改上一条；发送后替换原轮次。", tone = NoticeTone.SUCCESS)
                    }
                    if (state.speechNotice.isNotBlank()) NoticeLine(state.speechNotice)
                    if (state.voiceListening) NoticeLine("正在聆听…")
                    if (importingAttachment) JarvisLoading("正在解析上传的文件…")
                    pendingAttachment?.let { att ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .iosLiquidGlass(shape = JarvisShapes.pill, topAlpha = 0.78f, bottomAlpha = 0.58f, tinted = true, elevation = 4.dp)
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                when (att.kind) {
                                    "image" -> Icons.Default.Image
                                    "audio" -> Icons.Default.AudioFile
                                    else -> Icons.Default.Description
                                },
                                null,
                                Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                "${att.displayName} (${UploadedChatAttachment.formatSize(att.sizeBytes)})",
                                style = JarvisType.bodyMeta,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Box(
                                modifier = Modifier
                                    .size(24.dp)
                                    .clip(JarvisShapes.pill)
                                    .clickable(role = Role.Button) {
                                        haptics.tap()
                                        pendingAttachment = null
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Default.Close, "移除附件", Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
                            }
                        }
                    }
                    AnimatedVisibility(
                        visible = state.sending,
                        enter = fadeIn(tween(180)) + slideInVertically(tween(200)) { 6 },
                        exit = fadeOut(tween(160)) + slideOutVertically(tween(160)) { 6 }
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(horizontal = 4.dp)
                        ) {
                            MistBreathingDot(palette.glow)
                            JarvisLoading(if (state.streaming) "正在接收回复…" else "正在思考…")
                        }
                    }
                    MistCompactComposer(
                        draft = state.draft,
                        hasAttachment = pendingAttachment != null,
                        editing = state.editingLatest,
                        sending = state.sending,
                        onAttachFile = {
                            haptics.tap()
                            attachLauncher.launch(arrayOf("*/*"))
                        },
                        onSendWithAttachment = { text ->
                            val att = pendingAttachment
                            val finalPrompt = if (att != null) {
                                att.buildPromptPrefix() + text.ifBlank { "请帮我分析这份文件的内容。" }
                            } else {
                                text
                            }
                            pendingAttachment = null
                            cb.onSend(finalPrompt)
                        },
                        cb = cb
                    )
                }
                MistBottomBar(ctx.shell)
            }

            // 二级快捷能力抽屉（顶栏按钮或左滑呼出，右滑或点遮罩收起）
            MistQuickHubOverlay(
                visible = quickHubOpen,
                sending = state.sending,
                onDismiss = { quickHubOpen = false },
                cb = cb
            )

            // 长期记忆精缩、管理与本对话继承设定弹窗
            if (memorySheetOpen) {
                MistMemoryManagerDialog(
                    conversationId = state.conversationId,
                    sessionTitle = "",
                    messages = state.messages,
                    onDismiss = { memorySheetOpen = false }
                )
            }
        }
    }

    // =========================================================================
    // 2. 自动化页：分段胶囊（「快捷助手」|「自动化规则」）+ 紧凑权限条 + 规则左滑展开操作
    // =========================================================================
    @Composable
    override fun TasksScreen(ctx: TasksUiContext) {
        val state = ctx.state
        val cb = ctx.callbacks
        val haptics = rememberMistHaptics()
        val editing = state.rules.firstOrNull { it.id == state.editingRuleId }
        val kinds = state.ruleDraftKindOptions
        val isPixiv = state.ruleDraftKindKey.contains("PIXIV")
        var tabIndex by remember { mutableIntStateOf(0) }
        var expandedRuleId by remember { mutableStateOf<String?>(null) }

        // 进入新建或配置时自动切到「自动化规则」分段
        LaunchedEffect(state.creatingRule, state.editingRuleId) {
            if (state.creatingRule || state.editingRuleId != null) tabIndex = 1
        }

        // 侧滑返回上一步：取消表单 -> 回第一分段 -> 回主对话页
        BackHandler {
            haptics.confirm()
            when {
                state.creatingRule -> cb.onCreateRuleCancel()
                editing != null -> cb.onCancelRuleConfig()
                tabIndex != 0 -> tabIndex = 0
                else -> ctx.shell.onNavigate(0)
            }
        }

        MistPage(palette.glow, palette.tertiary) {
            MistCompactHeader(
                title = "自动化",
                shell = ctx.shell,
                actions = {
                    JarvisIconAction(Icons.Default.Refresh, "刷新", cb.onRefresh)
                    JarvisIconAction(Icons.Default.Add, "新建规则", {
                        tabIndex = 1
                        cb.onCreateRuleStart()
                    }, tone = JarvisActionTone.ACCENT)
                }
            )

            Column(
                Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // 紧凑权限状态条：全部就绪时仅占 1 细行，缺权限时直接提供授权胶囊
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .iosLiquidGlass(shape = JarvisShapes.pill, topAlpha = 0.60f, bottomAlpha = 0.42f, elevation = 4.dp)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        MistTinyStatusDot("通知", state.notificationAccess, palette.glow)
                        MistTinyStatusDot("无障碍", state.accessibilityGranted, palette.glow)
                        MistTinyStatusDot("运行时", state.runtimeReady, palette.glow)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (!state.notificationAccess) {
                            MistMiniPill("授权通知", accent = true) {
                                haptics.tap()
                                cb.onRequestNotificationAccess()
                            }
                        }
                        if (!state.accessibilityGranted) {
                            MistMiniPill("开无障碍", accent = true) {
                                haptics.tap()
                                cb.onRequestAccessibility()
                            }
                        }
                    }
                }

                MistSegmentedControl(
                    items = listOf("快捷助手", "自动化规则 (${state.rules.size})"),
                    selectedIndex = tabIndex,
                    onSelect = { tabIndex = it }
                )
            }

            Column(
                Modifier.weight(1f).fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (state.notice.isNotBlank()) NoticeLine(state.notice)

                if (tabIndex == 0) {
                    MistStandaloneMessagingCard()
                    if (state.recentEvents.isNotEmpty()) {
                        MistSectionCard(modifier = Modifier.fillMaxWidth(), contentPadding = 14.dp) {
                            Text("最近执行动态", style = JarvisType.titleItem, color = MaterialTheme.colorScheme.onSurface)
                            Spacer(Modifier.height(6.dp))
                            state.recentEvents.take(5).forEach { event ->
                                NoticeLine(
                                    text = (if (event.ok) "✓ " else "! ") + event.title + " · " + event.message,
                                    tone = if (event.ok) NoticeTone.SUCCESS else NoticeTone.ERROR
                                )
                            }
                        }
                    }
                } else {
                    if (state.creatingRule) {
                        MistCard("新建自动化规则", "创建后默认暂停，确认无误再开启") {
                            MistField(MistFieldSpec("规则标题", state.ruleDraftTitle,
                                cb.onCreateRuleTitleChange, placeholder = "例如：B 站回复我"))
                            if (kinds.isNotEmpty()) {
                                MistChipRow(
                                    kinds.map { it.label },
                                    kinds.indexOfFirst { it.key == state.ruleDraftKindKey },
                                    { index -> cb.onCreateRuleKindChange(kinds[index.coerceIn(0, kinds.lastIndex)].key) }
                                )
                            }
                            MistField(MistFieldSpec("触发要求", state.ruleDraftPrompt, cb.onCreateRulePromptChange, 2))
                            if (isPixiv) {
                                MistField(MistFieldSpec("Pixiv 画师名或 ID（可选）", state.ruleDraftArtist, cb.onCreateRuleArtistChange))
                            } else if (state.ruleDraftKindKey == "CUSTOM_NOTIFICATION") {
                                MistField(MistFieldSpec("包名或关键词过滤（可选）", state.ruleDraftArtist, cb.onCreateRuleArtistChange))
                            }
                            if (state.ruleDraftError.isNotBlank()) {
                                NoticeLine(state.ruleDraftError, tone = NoticeTone.ERROR)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                MistLabeledAction(Icons.Default.Check, "创建", { cb.onCreateRuleSubmit() },
                                    JarvisActionTone.ACCENT, enabled = state.ruleDraftTitle.isNotBlank())
                                MistLabeledAction(Icons.Default.Close, "取消", cb.onCreateRuleCancel)
                            }
                        }
                    }

                    if (editing != null) {
                        MistCard("编辑规则 · ${editing.title}", editing.sourcePrompt) {
                            if (editing.kindKey == "PIXIV_NEW_WORK") {
                                MistField(MistFieldSpec("Pixiv 画师名或 ID", state.artistDraft, cb.onArtistDraftChange))
                            } else if (editing.kindKey == "CUSTOM_NOTIFICATION") {
                                MistField(MistFieldSpec("应用包名或关键词过滤", state.artistDraft, cb.onArtistDraftChange))
                            }
                            if (editing.kindKey != "PIXIV_NEW_WORK") {
                                MistField(MistFieldSpec("执行/回复要求", state.replyDraft, cb.onReplyDraftChange, 2))
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                MistLabeledAction(Icons.Default.Check, "保存", {
                                    cb.onSaveRuleConfig(editing.id, state.artistDraft, state.replyDraft)
                                }, JarvisActionTone.ACCENT)
                                MistLabeledAction(Icons.Default.Close, "取消", { cb.onCancelRuleConfig() })
                            }
                        }
                    }

                    if (state.rules.isEmpty() && !state.creatingRule) {
                        MistSectionCard(modifier = Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            Text("还没有自动化规则", style = JarvisType.titleBlock, color = MaterialTheme.colorScheme.onSurface)
                            Spacer(Modifier.height(4.dp))
                            Text("点右上角 + 新建，或在对话中直接让 Jarvis 帮你创建。", style = JarvisType.bodyMeta, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.height(12.dp))
                            MistLabeledAction(Icons.Default.Add, "新建第一条规则", cb.onCreateRuleStart, JarvisActionTone.ACCENT)
                        }
                    }

                    state.rules.forEach { rule ->
                        val expanded = expandedRuleId == rule.id
                        MistSwipeableCard(
                            onSwipeLeft = {
                                haptics.tick()
                                expandedRuleId = if (expanded) null else rule.id
                            }
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth()
                                    .clickable {
                                        haptics.tap()
                                        expandedRuleId = if (expanded) null else rule.id
                                    },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(rule.title, style = JarvisType.titleItem, color = MaterialTheme.colorScheme.onSurface)
                                    Text(
                                        rule.kindLabel + if (rule.lastResult.isNotBlank()) " · ${rule.lastResult.take(28)}" else "",
                                        style = JarvisType.bodyMeta,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Switch(
                                    checked = rule.enabled,
                                    onCheckedChange = { enabled ->
                                        haptics.tap()
                                        cb.onToggleRule(rule.id, enabled)
                                    }
                                )
                            }
                            rule.readiness?.let { NoticeLine("启用前：$it", tone = NoticeTone.ERROR) }
                            AnimatedVisibility(visible = expanded) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    MistLabeledAction(Icons.Default.Tune, "配置", { cb.onConfigureRule(rule.id) }, JarvisActionTone.ACCENT)
                                    MistLabeledAction(Icons.Default.Delete, "删除", { cb.onDeleteRule(rule.id) }, JarvisActionTone.DANGER)
                                }
                            }
                        }
                    }
                }
            }
            MistBottomBar(ctx.shell)
        }
    }

    // =========================================================================
    // 3. 工作区页：三段式（「工作区」|「对话」|「目录」），左滑/点按展开二级操作，告别按钮堆砌
    // =========================================================================
    @Composable
    override fun WorkspaceScreen(ctx: WorkspaceUiContext) {
        val state = ctx.state
        val cb = ctx.callbacks
        val haptics = rememberMistHaptics()
        var tabIndex by remember { mutableIntStateOf(0) }
        var showCreateForm by remember { mutableStateOf(false) }
        var editing by remember { mutableStateOf<WorkspaceProfile?>(null) }
        var expandedWorkspace by remember { mutableStateOf<String?>(null) }
        var expandedConvId by remember { mutableStateOf<String?>(null) }
        var renamingId by remember { mutableStateOf<String?>(null) }
        var renameDraft by remember { mutableStateOf("") }
        var movingId by remember { mutableStateOf<String?>(null) }
        var openFile by remember { mutableStateOf<String?>(null) }

        val current = state.workspaces.firstOrNull { it.name == state.selectedWorkspace }
        val dirLabel = current?.dirLabel.orEmpty().ifBlank { "未绑定" }
        val hasDir = current?.hasDirectory == true
        val conversations = state.conversations.filter { it.workspace == state.selectedWorkspace }

        // 侧滑返回上一步：关闭表单 -> 回工作区分段 -> 回主对话页
        BackHandler {
            haptics.confirm()
            when {
                showCreateForm || editing != null -> {
                    showCreateForm = false
                    editing = null
                }
                tabIndex != 0 -> tabIndex = 0
                else -> ctx.shell.onNavigate(0)
            }
        }

        MistPage(palette.glow, palette.tertiary) {
            MistCompactHeader(
                title = "工作区",
                shell = ctx.shell,
                actions = {
                    if (tabIndex == 0) {
                        JarvisIconAction(
                            Icons.Default.Archive,
                            if (state.showArchived) "隐藏归档" else "显示归档",
                            { cb.onToggleShowArchived(!state.showArchived) },
                            tone = if (state.showArchived) JarvisActionTone.ACCENT else JarvisActionTone.NEUTRAL
                        )
                        JarvisIconAction(Icons.Default.Add, "新建工作区", {
                            editing = null
                            showCreateForm = !showCreateForm
                        }, tone = JarvisActionTone.ACCENT)
                    } else if (tabIndex == 2) {
                        JarvisIconAction(
                            if (hasDir) Icons.Default.FolderOpen else Icons.Default.CreateNewFolder,
                            if (hasDir) "更换目录" else "绑定目录",
                            { cb.onPickDirectory(state.selectedWorkspace) },
                            tone = JarvisActionTone.ACCENT
                        )
                    }
                }
            )

            Box(Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp)) {
                MistSegmentedControl(
                    items = listOf("工作区 (${state.workspaces.size})", "对话 (${conversations.size})", "目录"),
                    selectedIndex = tabIndex,
                    onSelect = { tabIndex = it }
                )
            }

            Column(
                Modifier.weight(1f).fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                when (tabIndex) {
                    0 -> {
                        if (showCreateForm || editing != null) {
                            MistWorkspaceForm(artwork, editing, state, cb) {
                                editing = null
                                showCreateForm = false
                            }
                        }
                        state.workspaces.forEach { profile ->
                            val count = state.conversationCountByWorkspace[profile.name] ?: 0
                            val isCurrent = profile.name == state.selectedWorkspace
                            val expanded = expandedWorkspace == profile.name
                            MistSwipeableCard(
                                tinted = isCurrent,
                                onSwipeLeft = {
                                    haptics.tick()
                                    expandedWorkspace = if (expanded) null else profile.name
                                }
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth()
                                        .clickable {
                                            haptics.tap()
                                            if (!isCurrent) cb.onSelect(profile.name)
                                            else expandedWorkspace = if (expanded) null else profile.name
                                        },
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text(profile.name, style = JarvisType.titleItem, color = MaterialTheme.colorScheme.onSurface)
                                            if (isCurrent) {
                                                MistMiniPill("当前", accent = true) {}
                                            }
                                            if (profile.createdByAi) {
                                                MistMiniPill("AI 自建", accent = true) {}
                                            }
                                            if (profile.archived) {
                                                MistMiniPill("已归档", accent = false) {}
                                            }
                                        }
                                        if (profile.description.isNotBlank()) {
                                            Text(
                                                profile.description,
                                                style = JarvisType.bodyMeta,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        Text(
                                            (if (profile.useGlobalPersona) "跟随全局人格" else "独立自定义人格") + " · $count 个对话",
                                            style = JarvisType.bodyMeta,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    JarvisIconAction(
                                        if (expanded) Icons.Default.ExpandLess else Icons.Default.MoreHoriz,
                                        "更多操作",
                                        { expandedWorkspace = if (expanded) null else profile.name }
                                    )
                                }
                                AnimatedVisibility(visible = expanded) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        if (!isCurrent) {
                                            MistLabeledAction(Icons.AutoMirrored.Filled.Login, "进入", { cb.onSelect(profile.name) }, JarvisActionTone.ACCENT)
                                        }
                                        MistLabeledAction(Icons.Default.Edit, "编辑", {
                                            editing = profile
                                            showCreateForm = false
                                        })
                                        if (profile.archived) {
                                            MistLabeledAction(Icons.Default.Unarchive, "还原", { cb.onUnarchive(profile.name) })
                                        } else if (profile.name != WorkspaceProfile.DEFAULT_NAME) {
                                            MistLabeledAction(Icons.Default.Archive, "归档", { cb.onArchive(profile.name) })
                                        }
                                        if (profile.name != WorkspaceProfile.DEFAULT_NAME) {
                                            MistLabeledAction(Icons.Default.Delete, "删除", { cb.onDelete(profile.name) }, JarvisActionTone.DANGER)
                                        }
                                    }
                                }
                            }
                        }
                        if (state.archivedWorkspaces.isNotEmpty()) {
                            MistSectionCard(modifier = Modifier.fillMaxWidth(), contentPadding = 14.dp) {
                                Text("已归档工作区 (${state.archivedWorkspaces.size})", style = JarvisType.titleItem, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                state.archivedWorkspaces.forEach { profile ->
                                    ListRow(
                                        title = profile.name,
                                        subtitle = "点击右侧还原",
                                        trailing = {
                                            JarvisIconAction(Icons.Default.Unarchive, "还原 " + profile.name, { cb.onUnarchive(profile.name) })
                                        }
                                    )
                                }
                            }
                        }
                    }

                    1 -> {
                        if (conversations.isEmpty()) {
                            MistSectionCard(modifier = Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                                Text("「${state.selectedWorkspace}」还没有对话。", style = JarvisType.bodyMeta, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        conversations.take(30).forEach { session ->
                            val archived = session.isArchived
                            val expanded = expandedConvId == session.id
                            MistSwipeableCard(
                                onSwipeLeft = {
                                    haptics.tick()
                                    expandedConvId = if (expanded) null else session.id
                                }
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth()
                                        .clickable {
                                            haptics.tap()
                                            expandedConvId = if (expanded) null else session.id
                                        },
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(session.title, style = JarvisType.titleItem, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(
                                            "${session.messages.size} 条消息" + if (archived) " · 已归档" else "",
                                            style = JarvisType.bodyMeta,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Icon(
                                        if (expanded) Icons.Default.ExpandLess else Icons.Default.ChevronRight,
                                        null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                AnimatedVisibility(visible = expanded) {
                                    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            MistLabeledAction(Icons.Default.DriveFileRenameOutline, "改名", {
                                                renamingId = if (renamingId == session.id) null else session.id
                                                renameDraft = session.title
                                            })
                                            MistLabeledAction(Icons.AutoMirrored.Filled.DriveFileMove, "移动", {
                                                movingId = if (movingId == session.id) null else session.id
                                            })
                                            if (archived) {
                                                MistLabeledAction(Icons.Default.Unarchive, "还原", { cb.onUnarchiveConversation(session.id) })
                                            } else {
                                                MistLabeledAction(Icons.Default.Archive, "归档", { cb.onArchiveConversation(session.id) })
                                            }
                                            JarvisIconAction(Icons.Default.Delete, "删除对话", { cb.onDeleteConversation(session.id) }, tone = JarvisActionTone.DANGER)
                                        }
                                        if (renamingId == session.id) {
                                            MistField(MistFieldSpec("新标题", renameDraft, { renameDraft = it }))
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                MistLabeledAction(Icons.Default.Check, "保存", {
                                                    cb.onRenameConversation(session.id, renameDraft.trim())
                                                    renamingId = null
                                                }, JarvisActionTone.ACCENT, enabled = renameDraft.isNotBlank())
                                                MistLabeledAction(Icons.Default.Close, "取消", { renamingId = null })
                                            }
                                        }
                                        if (movingId == session.id) {
                                            val targets = state.workspaces.map { it.name }.filter { it != session.workspace }
                                            if (targets.isEmpty()) {
                                                NoticeLine("没有其他工作区可移动。")
                                            } else {
                                                MistChipRow(targets, -1) { index ->
                                                    cb.onMoveConversation(session.id, targets[index])
                                                    movingId = null
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    2 -> {
                        MistSectionCard(modifier = Modifier.fillMaxWidth(), contentPadding = 14.dp) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("小屋目录 & 绑定目录", style = JarvisType.titleItem, color = MaterialTheme.colorScheme.onSurface)
                                    Text(
                                        if (hasDir) "AI 专属小屋 + 绑定目录：$dirLabel" else "AI 专属小屋目录（她的地盘，也可点右上角额外绑定本机目录）",
                                        style = JarvisType.bodyMeta,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (hasDir) {
                                    JarvisIconAction(Icons.Default.LinkOff, "解绑目录", { cb.onClearDirectory(state.selectedWorkspace) }, tone = JarvisActionTone.DANGER)
                                }
                            }
                            if (hasDir && !state.dirReady) NoticeLine("目录权限已失效，请重新绑定。", tone = NoticeTone.ERROR)
                            if (state.filesLoading) JarvisLoading("正在读取目录…")
                            if (state.filesNotice.isNotBlank()) NoticeLine(state.filesNotice)
                            if (state.files.isEmpty() && !state.filesLoading) {
                                Spacer(Modifier.height(6.dp))
                                Text("当前工作区小屋还没有文件。AI 可自主在这里写日记、小本本或计划，也可以点右上角绑定本机只读目录。", style = JarvisType.bodyMeta, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            state.files.forEach { file ->
                                val expanded = openFile == file.name
                                MistFileRow(file, expanded) { openFile = if (expanded) null else file.name }
                            }
                        }
                    }
                }
            }
            MistBottomBar(ctx.shell)
        }
    }

    // =========================================================================
    // 4. 设置页：原生 iOS 分组一级首页 + 左滑/点按进入二级菜单 + 右滑手势返回
    // =========================================================================
    @Composable
    @OptIn(ExperimentalLayoutApi::class)
    override fun SettingsScreen(ctx: SettingsUiContext) {
        val state = ctx.state
        val cb = ctx.callbacks
        val haptics = rememberMistHaptics()
        var currentPage by remember { mutableStateOf<SettingsPage?>(null) }
        var pluginDraft by remember { mutableStateOf("") }
        val efforts = state.reasoningEfforts.ifEmpty { defaultEfforts }

        // 侧滑返回上一步：二级设置页 -> 设置一级首页 -> 主对话页
        BackHandler {
            haptics.confirm()
            if (currentPage != null) {
                currentPage = null
            } else {
                ctx.shell.onNavigate(0)
            }
        }

        MistPage(palette.glow, palette.tertiary) {
            MistCompactHeader(
                title = currentPage?.title ?: "设置",
                shell = ctx.shell,
                onBack = if (currentPage != null) {
                    {
                        haptics.confirm()
                        currentPage = null
                    }
                } else null
            )

            AnimatedContent(
                targetState = currentPage,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                transitionSpec = {
                    if (targetState != null) {
                        (slideInHorizontally(tween(220)) { it / 3 } + fadeIn(tween(180)))
                            .togetherWith(slideOutHorizontally(tween(180)) { -it / 4 } + fadeOut(tween(140)))
                    } else {
                        (slideInHorizontally(tween(220)) { -it / 3 } + fadeIn(tween(180)))
                            .togetherWith(slideOutHorizontally(tween(180)) { it / 3 } + fadeOut(tween(140)))
                    }
                },
                label = "settings-nav"
            ) { page ->
                if (page == null) {
                    // ── 一级首页：极简液态玻璃入口目录，支持点击或左滑进入二级菜单 ──
                    LazyColumn(
                        Modifier.fillMaxSize().padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        contentPadding = PaddingValues(top = 4.dp, bottom = 16.dp)
                    ) {
                        item(key = "hero_status") {
                            MistSectionCard(modifier = Modifier.fillMaxWidth(), contentPadding = 14.dp) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(
                                        Modifier.size(40.dp).clip(JarvisShapes.pill)
                                            .background(MaterialTheme.colorScheme.primaryContainer),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(Icons.Default.AutoAwesome, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                                    }
                                    Spacer(Modifier.width(12.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text("Jarvis · ${state.versionName.ifBlank { state.bootstrapReport.runtimeVersion }}", style = JarvisType.titleItem, color = MaterialTheme.colorScheme.onSurface)
                                        Text(
                                            "运行时：${runtimeLabel(state.bootstrapReport.state)} · 模型：${state.modelName.ifBlank { "未配置" }}",
                                            style = JarvisType.bodyMeta,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    MistMiniPill(
                                        label = runtimeLabel(state.bootstrapReport.state),
                                        accent = runtimeActionTone(state.bootstrapReport.state) == JarvisActionTone.ACCENT
                                    ) {
                                        haptics.tap()
                                        currentPage = SettingsPage.SAFETY
                                    }
                                }
                            }
                        }

                        item(key = "nav_list") {
                            MistSectionCard(modifier = Modifier.fillMaxWidth(), contentPadding = 6.dp) {
                                SettingsPage.entries.forEachIndexed { idx, item ->
                                    val summary = when (item) {
                                        SettingsPage.APPEARANCE -> mistModeShort.getOrElse(mistModes.indexOf(state.modeOverride).coerceAtLeast(0)) { "跟随" } +
                                            if (state.deepThinkingEnabled) " · 深度思考:${state.reasoningEffort}" else ""
                                        SettingsPage.MODEL -> state.modelName.ifBlank { "点击配置模型与人格" }
                                        SettingsPage.SAFETY -> (state.rootModes.firstOrNull { it.key == state.rootModeKey }?.label ?: "权限") +
                                            " · " + (if (state.accessibilityGranted) "无障碍已连" else "无障碍未连")
                                        SettingsPage.FLOATING -> if (state.floatingEnabled) "已开启 · ${state.floatingSizeDp}dp" else "已关闭"
                                        SettingsPage.REMOTE -> if (state.serverRunning) "网页控制台运行中" else "未开启"
                                        SettingsPage.MAINTENANCE -> "内置 1 + 社区 ${state.plugins.size} 个插件 · ${state.memoryEntries.size} 条记忆"
                                    }
                                    MistNavRow(
                                        icon = item.icon,
                                        title = item.title,
                                        subtitle = summary,
                                        onOpen = {
                                            haptics.confirm()
                                            currentPage = item
                                        }
                                    )
                                    if (idx != SettingsPage.entries.lastIndex) {
                                        JarvisDivider(Modifier.padding(horizontal = 12.dp))
                                    }
                                }
                            }
                        }

                        item(key = "gesture_tip") {
                            Text(
                                "提示：点击或向左滑动任意条目进入二级菜单，在二级页面右滑即可返回。",
                                style = JarvisType.bodyMeta,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                            )
                        }
                    }
                } else {
                    // ── 二级菜单页面：支持全屏右滑返回 ──
                    MistSwipeBackContainer(
                        onSwipeBack = {
                            haptics.confirm()
                            currentPage = null
                        }
                    ) {
                        LazyColumn(
                            Modifier.fillMaxSize().padding(horizontal = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            contentPadding = PaddingValues(top = 4.dp, bottom = 20.dp)
                        ) {
                            when (page) {
                                SettingsPage.APPEARANCE -> item {
                                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                        MistCustomArtworkCard(artwork)
                                        MistSectionCard(modifier = Modifier.fillMaxWidth(), contentPadding = 14.dp) {
                                            ListRow(title = "视觉风格", subtitle = "iOS 液态玻璃 · 雾夜折射")
                                            JarvisDivider(Modifier.padding(vertical = 3.dp))
                                            val modeIndex = mistModes.indexOf(state.modeOverride).coerceAtLeast(0)
                                            MistSliderRow(
                                                title = "明暗模式",
                                                valueText = mistModeShort.getOrElse(modeIndex) { "" },
                                                steps = mistModes.size,
                                                index = modeIndex,
                                                onChange = { cb.onModeOverrideChange(mistModes[it]) }
                                            ) { i ->
                                                Icon(mistModeGlyphs[i].first, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                                            }
                                            JarvisDivider(Modifier.padding(vertical = 3.dp))
                                            SettingSwitchRow("限制模式", state.restrictionMode, cb.onRestrictionChange, subtitle = "控制高风险内容和动作")
                                            JarvisDivider(Modifier.padding(vertical = 3.dp))
                                            SettingSwitchRow("启用命令通道", state.commandChannelEnabled, cb.onCommandChange, subtitle = "指定会话可发送 /claw 命令")
                                            JarvisDivider(Modifier.padding(vertical = 3.dp))
                                            SettingSwitchRow("深度思考", state.deepThinkingEnabled, cb.onDeepThinkingChange, subtitle = "开启后由下方档位控制")
                                            val effortIndex = efforts.indexOf(state.reasoningEffort).coerceAtLeast(0)
                                            MistSliderRow(
                                                title = "思考档位",
                                                valueText = efforts.getOrElse(effortIndex) { "" },
                                                steps = efforts.size,
                                                index = effortIndex,
                                                onChange = { cb.onReasoningEffortChange(efforts[it]) }
                                            ) { MistStepDots(efforts.size, it) }
                                        }
                                    }
                                }

                                SettingsPage.MODEL -> item {
                                    val probeScope = rememberCoroutineScope()
                                    val probeHaptics = rememberMistHaptics()
                                    var speedTesting by remember { mutableStateOf(false) }
                                    var speedNotice by remember { mutableStateOf("") }
                                    var speedFailed by remember { mutableStateOf(false) }
                                    var fetchingModels by remember { mutableStateOf(false) }
                                    val probeContext = LocalContext.current
                                    var fetchedModels by remember { mutableStateOf<List<String>>(emptyList()) }
                                    var fetchNotice by remember { mutableStateOf("") }
                                    var fetchFailed by remember { mutableStateOf(false) }
                                    var pendingAutoApplyModel by remember { mutableStateOf<String?>(null) }

                                    LaunchedEffect(pendingAutoApplyModel, state.modelName) {
                                        val targetModel = pendingAutoApplyModel ?: return@LaunchedEffect
                                        if (state.modelName.trim() == targetModel) {
                                            pendingAutoApplyModel = null
                                            cb.onApply()
                                        }
                                    }

                                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                        MistApiKeyProfilesCard(state = state, cb = cb)
                                        MistSectionCard(modifier = Modifier.fillMaxWidth(), contentPadding = 14.dp) {
                                            MistField(MistFieldSpec("模型 Base URL", state.modelBaseUrl, cb.onModelBaseUrlChange))
                                            MistField(MistFieldSpec("模型名", state.modelName, cb.onModelNameChange))
                                            MistField(MistFieldSpec("模型 API Key", state.modelApiKey, cb.onModelApiKeyChange, secret = true))
                                            MistActionFlow {
                                                if (state.saving) {
                                                    JarvisLoading("生效中…")
                                                } else {
                                                    MistLabeledAction(Icons.Default.Save, "保存生效", {
                                                        probeHaptics.confirm()
                                                        // 同步把修改写回当前激活方案，省去再去点「更新方案」
                                                        val (list, activeId) = ApiKeyProfileStore.loadAll(probeContext)
                                                        list.firstOrNull { it.id == activeId }?.let { active ->
                                                            ApiKeyProfileStore.saveProfile(
                                                                probeContext,
                                                                active.copy(
                                                                    baseUrl = state.modelBaseUrl.trim(),
                                                                    modelName = state.modelName.trim(),
                                                                    apiKey = state.modelApiKey.trim().ifBlank { active.apiKey }
                                                                ),
                                                                markActive = true
                                                            )
                                                        }
                                                        cb.onApply()
                                                    }, JarvisActionTone.ACCENT)
                                                }
                                                if (speedTesting) {
                                                    JarvisLoading("测速中…")
                                                } else {
                                                    MistLabeledAction(Icons.Default.Speed, "测速", {
                                                        probeHaptics.tick()
                                                        speedTesting = true
                                                        speedNotice = ""
                                                        probeScope.launch {
                                                            val res = ModelEndpointProbe.speedTest(
                                                                state.modelBaseUrl,
                                                                state.modelApiKey,
                                                                state.modelName
                                                            )
                                                            speedNotice = res.message
                                                            speedFailed = !res.ok
                                                            speedTesting = false
                                                        }
                                                    })
                                                }
                                                if (fetchingModels) {
                                                    JarvisLoading("获取模型…")
                                                } else {
                                                    MistLabeledAction(Icons.Default.CloudDownload, "获取模型", {
                                                        probeHaptics.tick()
                                                        fetchingModels = true
                                                        fetchNotice = ""
                                                        probeScope.launch {
                                                            val res = ModelEndpointProbe.fetchModels(
                                                                state.modelBaseUrl,
                                                                state.modelApiKey
                                                            )
                                                            fetchedModels = res.models
                                                            fetchNotice = res.message
                                                            fetchFailed = !res.ok
                                                            fetchingModels = false
                                                        }
                                                    })
                                                }
                                            }
                                            if (state.applyNotice.isNotBlank()) {
                                                NoticeLine(state.applyNotice, tone = if (state.applyFailed) NoticeTone.ERROR else NoticeTone.SUCCESS)
                                            }
                                            if (speedNotice.isNotBlank()) {
                                                NoticeLine(speedNotice, tone = if (speedFailed) NoticeTone.ERROR else NoticeTone.SUCCESS)
                                            }
                                            if (fetchNotice.isNotBlank()) {
                                                NoticeLine(fetchNotice, tone = if (fetchFailed) NoticeTone.ERROR else NoticeTone.SUCCESS)
                                            }
                                            if (fetchedModels.isNotEmpty()) {
                                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                                    fetchedModels.take(30).forEach { modelId ->
                                                        val selected = state.modelName.trim() == modelId
                                                        val shape = RoundedCornerShape(12.dp)
                                                        Surface(
                                                            modifier = Modifier
                                                                .fillMaxWidth()
                                                                .clip(shape)
                                                                .clickable {
                                                                    probeHaptics.confirm()
                                                                    cb.onModelNameChange(modelId)
                                                                    val (list, activeId) = ApiKeyProfileStore.loadAll(probeContext)
                                                                    list.firstOrNull { it.id == activeId }?.let { active ->
                                                                        ApiKeyProfileStore.saveProfile(
                                                                            probeContext,
                                                                            active.copy(
                                                                                baseUrl = state.modelBaseUrl.trim().ifBlank { active.baseUrl },
                                                                                modelName = modelId,
                                                                                apiKey = state.modelApiKey.trim().ifBlank { active.apiKey }
                                                                            ),
                                                                            markActive = true
                                                                        )
                                                                    }
                                                                    pendingAutoApplyModel = modelId
                                                                    fetchNotice = "已选定 $modelId 并自动保存生效"
                                                                    fetchFailed = false
                                                                },
                                                            shape = shape,
                                                            color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                                                            else MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.6f),
                                                            border = BorderStroke(
                                                                1.dp,
                                                                if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                                                                else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                                                            )
                                                        ) {
                                                            Row(
                                                                Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                                                verticalAlignment = Alignment.CenterVertically,
                                                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                                                            ) {
                                                                Text(
                                                                    modelId,
                                                                    style = MaterialTheme.typography.bodyMedium,
                                                                    color = MaterialTheme.colorScheme.onSurface,
                                                                    maxLines = 1,
                                                                    overflow = TextOverflow.Ellipsis,
                                                                    modifier = Modifier.weight(1f)
                                                                )
                                                                if (selected) {
                                                                    Icon(
                                                                        Icons.Default.Check,
                                                                        contentDescription = "已选中",
                                                                        modifier = Modifier.size(16.dp),
                                                                        tint = MaterialTheme.colorScheme.primary
                                                                    )
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                            MistField(MistFieldSpec("命令前缀", state.commandPrefix, cb.onPrefixChange))
                                            MistField(MistFieldSpec("模型回退链（每行一个，可选）", state.modelChain, cb.onModelChainChange, 2))
                                            MistField(MistFieldSpec("深度思考模型（可选）", state.deepThinkingModel, cb.onDeepThinkingModelChange))
                                            MistField(MistFieldSpec("识图 Base URL（留空默认同对话模型）", state.visionBaseUrl, cb.onVisionBaseUrlChange))
                                            MistField(MistFieldSpec("识图模型名（留空默认使用对话模型）", state.visionModel, cb.onVisionModelChange))
                                            MistField(MistFieldSpec("识图 API Key（留空默认同对话 Key）", state.visionApiKey, cb.onVisionApiKeyChange, secret = true))
                                            MistField(MistFieldSpec("全局提示词", state.mentorPrompt, cb.onMentorPromptChange, 3))
                                            MistField(MistFieldSpec("全局世界书", state.worldBook, cb.onWorldBookChange, 3))
                                            if (state.importNotice.isNotBlank()) NoticeLine(state.importNotice, tone = NoticeTone.SUCCESS)
                                            if (state.exportNotice.isNotBlank()) NoticeLine(state.exportNotice)
                                            if (state.applyNotice.isNotBlank()) {
                                                NoticeLine(state.applyNotice, tone = if (state.applyFailed) NoticeTone.ERROR else NoticeTone.SUCCESS)
                                            }
                                            MistActionFlow {
                                                if (state.saving) JarvisLoading("应用中…")
                                                MistLabeledAction(Icons.Default.Save, "保存生效", { cb.onApply() }, JarvisActionTone.ACCENT)
                                                MistLabeledAction(Icons.Default.CheckCircle, "验证模型", { cb.onApplyAndVerify() })
                                                MistLabeledAction(Icons.Default.FileDownload, "导入", { cb.onImportAiClassroom() })
                                                MistLabeledAction(Icons.Default.FileUpload, "导出", { cb.onExportAiClassroom() })
                                            }
                                        }
                                    }
                                }

                                SettingsPage.SAFETY -> item {
                                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                        MistDiagnosticsCard(state = state, onRefreshRuntime = cb.onRefreshRuntime)
                                        MistButlerHubCard()
                                        MistChatGuard24hCard()
                                        MistSectionCard(modifier = Modifier.fillMaxWidth(), contentPadding = 14.dp) {
                                            state.rootModes.forEach { mode ->
                                                val current = mode.key == state.rootModeKey
                                                ListRow(
                                                    title = mode.label,
                                                    subtitle = if (current) "当前已启用" else "点击切换",
                                                    trailing = if (current) null else ({ JarvisGlyphLabel(Icons.Default.ChevronRight, "切换") }),
                                                    onClick = { cb.onRootModeRequest(mode) }
                                                )
                                                JarvisDivider(Modifier.padding(vertical = 2.dp))
                                            }
                                            val report = state.bootstrapReport
                                            ListRow(
                                                title = "Root / Bridge Token",
                                                subtitle = (if (report.rootAvailable) "已检测到" else "未检测到") + " · " +
                                                    (if (report.bridgeTokenReady) "已生成" else "缺失")
                                            )
                                            if (state.runtimeMessage.isNotBlank()) NoticeLine(state.runtimeMessage)
                                            MistActionFlow {
                                                MistLabeledAction(Icons.Default.PlayArrow, "启动服务", { cb.onStartRuntime() }, JarvisActionTone.ACCENT)
                                                MistLabeledAction(Icons.Default.Stop, "停止服务", { cb.onStopRuntime() })
                                                MistLabeledAction(Icons.Default.Refresh, "重检", { cb.onRefreshRuntime() })
                                            }
                                            JarvisDivider(Modifier.padding(vertical = 4.dp))
                                            NoticeLine("悬浮窗：" + (if (state.overlayGranted) "已授权" else "未授权") + " · 无障碍：" + (if (state.accessibilityGranted) "已启用" else "未启用"))
                                            MistActionFlow {
                                                MistLabeledAction(Icons.Default.PictureInPicture, "悬浮窗权限", { cb.onOverlayPermissionRequest() })
                                                MistLabeledAction(Icons.Default.Accessibility, "无障碍设置", { cb.onAccessibilitySettingsOpen() })
                                            }
                                            SettingSwitchRow("启动时自动连接无障碍", state.accessibilityAutoConnect, cb.onAccessibilityAutoConnectChange, subtitle = "需要 Root 完全模式")
                                        }
                                    }
                                }

                                SettingsPage.FLOATING -> item {
                                    MistSectionCard(modifier = Modifier.fillMaxWidth(), contentPadding = 14.dp) {
                                        MistArtworkPickerRow(
                                            slot = CustomArtworkStore.Slot.FLOATING_AVATAR,
                                            defaultRes = artwork.avatar,
                                            subtitle = "从手机相册自由更换悬浮球头像，实时生效"
                                        )
                                        JarvisDivider(Modifier.padding(vertical = 4.dp))
                                        SettingSwitchRow("启用悬浮球", state.floatingEnabled, cb.onFloatingEnabledChange, subtitle = "语音任务识别后直接交给 Jarvis 执行")
                                        JarvisDivider(Modifier.padding(vertical = 2.dp))
                                        MistSliderRow(
                                            title = "悬浮球边长",
                                            valueText = "${state.floatingSizeDp}dp",
                                            steps = state.avatarSizeChoices.size,
                                            index = state.avatarSizeChoices.indexOf(state.floatingSizeDp).coerceAtLeast(0),
                                            onChange = { cb.onFloatingSizeChange(state.avatarSizeChoices[it]) }
                                        )
                                        if (state.floatingShapes.isNotEmpty()) {
                                            val shapeIndex = state.floatingShapes.indexOfFirst { it.key == state.floatingShapeKey }.coerceAtLeast(0)
                                            MistChoiceRow(
                                                title = "悬浮球形状",
                                                valueText = state.floatingShapes.getOrNull(shapeIndex)?.label ?: "",
                                                options = state.floatingShapes.map { it.label },
                                                selectedIndex = shapeIndex,
                                                onSelect = { cb.onFloatingShapeChange(state.floatingShapes[it].key) }
                                            )
                                        }
                                        MistSliderRow(
                                            title = "双击/三击暂时隐藏",
                                            valueText = "${state.avatarHideSeconds}秒",
                                            steps = state.hideSecondChoices.size,
                                            index = state.hideSecondChoices.indexOf(state.avatarHideSeconds).coerceAtLeast(0),
                                            onChange = { cb.onAvatarHideSecondsChange(state.hideSecondChoices[it]) }
                                        )
                                        JarvisDivider(Modifier.padding(vertical = 2.dp))
                                        if (state.gestureOptions.isNotEmpty()) {
                                            val dblIndex = state.gestureOptions.indexOfFirst { it.key == state.doubleGestureKey }.coerceAtLeast(0)
                                            MistChoiceRow(
                                                title = "双击操作",
                                                valueText = state.gestureOptions.getOrNull(dblIndex)?.label ?: "",
                                                options = state.gestureOptions.map { it.label },
                                                selectedIndex = dblIndex,
                                                onSelect = { cb.onDoubleGestureChange(state.gestureOptions[it].key) }
                                            )
                                        }
                                        MistField(MistFieldSpec("双击执行任务", state.doubleTask, cb.onDoubleTaskChange))
                                        if (state.gestureOptions.isNotEmpty()) {
                                            val triIndex = state.gestureOptions.indexOfFirst { it.key == state.tripleGestureKey }.coerceAtLeast(0)
                                            MistChoiceRow(
                                                title = "三击操作",
                                                valueText = state.gestureOptions.getOrNull(triIndex)?.label ?: "",
                                                options = state.gestureOptions.map { it.label },
                                                selectedIndex = triIndex,
                                                onSelect = { cb.onTripleGestureChange(state.gestureOptions[it].key) }
                                            )
                                        }
                                        MistField(MistFieldSpec("三击执行任务", state.tripleTask, cb.onTripleTaskChange))
                                    }
                                }

                                SettingsPage.REMOTE -> item {
                                    MistSectionCard(modifier = Modifier.fillMaxWidth(), contentPadding = 14.dp) {
                                        SettingSwitchRow(
                                            "启用远程网页控制台",
                                            state.serverRunning,
                                            onCheckedChange = { enabled -> if (enabled) cb.onStartServer() else cb.onStopServer() },
                                            subtitle = "只允许已配对浏览器提交任务"
                                        )
                                        if (state.pairingCode.isNotBlank()) {
                                            NoticeLine("一次性配对码：${state.pairingCode}", tone = NoticeTone.SUCCESS)
                                            MistActionFlow {
                                                MistLabeledAction(Icons.Default.ContentCopy, "复制", { cb.onCopyPairingCode() })
                                                MistLabeledAction(Icons.Default.LinkOff, "撤销配对", { cb.onRevokePairing() }, JarvisActionTone.DANGER)
                                            }
                                        }
                                        MistActionFlow {
                                            MistLabeledAction(Icons.Default.QrCode2, "生成配对码", { cb.onNewPairingCode() }, JarvisActionTone.ACCENT)
                                            MistLabeledAction(Icons.Default.Refresh, "刷新地址", { cb.onRefreshRemoteUrls() })
                                        }
                                        state.remoteUrls.forEach { NoticeLine(it) }
                                        SettingSwitchRow("允许远程调用本机能力", state.remoteDeviceControl, cb.onRemoteDeviceControlChange)
                                    }
                                }

                                SettingsPage.MAINTENANCE -> item {
                                    MistSectionCard(modifier = Modifier.fillMaxWidth(), contentPadding = 14.dp) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text("运行时工具", style = JarvisType.titleItem, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
                                            if (state.checkingTools) JarvisLoading("检查中")
                                            else JarvisIconAction(Icons.Default.Refresh, "重检工具", { cb.onRefreshTools() })
                                        }
                                        NoticeLine("CMake：" + (if (state.cmakeReady) "可用" else "缺失") + " · FFmpeg：" + (if (state.ffmpegReady) "可用" else "缺失"))
                                        state.runtimeTools.forEach { tool ->
                                            val detail = state.tools.firstOrNull { it.id == tool.name || it.label == tool.name }
                                            ListRow(
                                                title = tool.name,
                                                subtitle = if (tool.installed) tool.version.ifBlank { "已安装" } else "未安装",
                                                trailing = if (tool.installed) null else ({
                                                    MistMiniPill("安装", accent = true) { cb.onInstallTool(detail?.id ?: tool.name) }
                                                })
                                            )
                                        }
                                        if (state.toolNotice.isNotBlank()) NoticeLine(state.toolNotice)
                                        JarvisDivider(Modifier.padding(vertical = 4.dp))
                                        MistBuiltinPluginBlock()
                                        JarvisDivider(Modifier.padding(vertical = 4.dp))
                                        ListRow(
                                            title = "社区插件 (${state.plugins.size})",
                                            subtitle = "启停或粘贴插件清单安装",
                                            trailing = {
                                                if (state.pluginBusy) JarvisLoading("处理中")
                                                else JarvisIconAction(Icons.Default.Refresh, "刷新插件", { cb.onRefreshPlugins() })
                                            }
                                        )
                                        state.plugins.forEach { plugin ->
                                            SettingSwitchRow(
                                                title = plugin.name,
                                                checked = plugin.enabled,
                                                subtitle = "${plugin.version} · ${plugin.tools.size} 个工具",
                                                onCheckedChange = { enabled -> cb.onTogglePlugin(plugin.id, enabled) }
                                            )
                                            MistLabeledAction(Icons.Default.Delete, "卸载 ${plugin.name}", { cb.onUninstallPlugin(plugin.id) }, JarvisActionTone.DANGER)
                                        }
                                        if (state.pluginNotice.isNotBlank()) NoticeLine(state.pluginNotice)
                                        MistField(MistFieldSpec("粘贴插件 JSON 草稿", pluginDraft, { pluginDraft = it }, 2))
                                        MistLabeledAction(
                                            Icons.Default.Extension, "安装插件",
                                            onClick = { cb.onInstallPlugin(pluginDraft); pluginDraft = "" },
                                            tone = JarvisActionTone.ACCENT,
                                            enabled = pluginDraft.isNotBlank()
                                        )
                                        JarvisDivider(Modifier.padding(vertical = 4.dp))
                                        ListRow(
                                            title = "操作记忆 (${state.memoryEntries.size})",
                                            subtitle = state.memoryStatus.ifBlank { "首次成功后学习，后续复用" },
                                            trailing = { JarvisIconAction(Icons.Default.Refresh, "刷新记忆", { cb.onRefreshMemory() }) }
                                        )
                                        state.memoryEntries.forEach { entry ->
                                            ListRow(
                                                title = entry.title,
                                                subtitle = (if (entry.ready) "可复用" else "已失效") + " · 成功 ${entry.successes} / 失败 ${entry.failures}",
                                                trailing = {
                                                    JarvisIconAction(Icons.Default.Delete, "删除记忆", { cb.onDeleteMemoryEntry(entry.id) }, tone = JarvisActionTone.DANGER)
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            MistBottomBar(ctx.shell)
        }
    }
}

// =============================================================================
// 通用 iOS 液态玻璃交互组件、手势容器与快捷抽屉
// =============================================================================

/** 紧凑单行 iOS 液态玻璃顶栏 */
@Composable
private fun MistCompactHeader(
    title: String,
    shell: ShellUiContext? = null,
    onBack: (() -> Unit)? = null,
    actions: (@Composable RowScope.() -> Unit)? = null
) {
    val scheme = MaterialTheme.colorScheme
    val haptics = rememberMistHaptics()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 8.dp)
            .iosLiquidGlass(
                shape = JarvisShapes.pill,
                topAlpha = MistGlass.HEADER + 0.08f,
                bottomAlpha = MistGlass.HEADER - 0.10f,
                tinted = false,
                elevation = 8.dp
            )
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (onBack != null) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(JarvisShapes.pill)
                    .background(scheme.surfaceContainerHigh.copy(alpha = 0.55f))
                    .clickable(role = Role.Button) {
                        haptics.tap()
                        onBack()
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Default.ChevronLeft, "返回", Modifier.size(20.dp), tint = scheme.onSurface)
            }
            Spacer(Modifier.width(8.dp))
        } else {
            Box(
                Modifier.padding(start = 4.dp, end = 8.dp)
                    .size(7.dp).clip(JarvisShapes.pill)
                    .background(if (shell?.privileged == true) scheme.error else scheme.primary)
            )
        }
        Text(
            text = title,
            style = JarvisType.titleBlock,
            color = scheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (actions != null) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
                content = actions
            )
        }
        if (shell != null) {
            JarvisIconAction(
                Icons.Default.BubbleChart,
                if (shell.floatingVisible) "隐藏悬浮球" else "显示悬浮球",
                onClick = shell.onFloatingToggle,
                tone = if (shell.floatingVisible) JarvisActionTone.ACCENT else JarvisActionTone.NEUTRAL
            )
        }
    }
}

/** iOS 液态玻璃分段控制器（带丝滑弹簧滑块与棘轮震动反馈） */
@Composable
private fun MistSegmentedControl(
    items: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit
) {
    if (items.isEmpty()) return
    val scheme = MaterialTheme.colorScheme
    val haptics = rememberMistHaptics()
    val density = LocalDensity.current
    var containerWidthPx by remember { mutableIntStateOf(0) }
    val itemWidthPx = if (containerWidthPx > 0) containerWidthPx.toFloat() / items.size else 0f
    val animatedIndex by animateFloatAsState(
        targetValue = selectedIndex.coerceIn(0, items.lastIndex).toFloat(),
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 480f),
        label = "seg-indicator"
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(40.dp)
            .iosLiquidGlass(shape = JarvisShapes.pill, topAlpha = 0.62f, bottomAlpha = 0.44f, elevation = 5.dp)
            .padding(3.dp)
            .onSizeChanged { containerWidthPx = it.width }
    ) {
        if (itemWidthPx > 0f) {
            Box(
                modifier = Modifier
                    .offset { IntOffset((animatedIndex * itemWidthPx).roundToInt(), 0) }
                    .width(with(density) { itemWidthPx.toDp() })
                    .fillMaxHeight()
                    .clip(JarvisShapes.pill)
                    .background(scheme.primaryContainer.copy(alpha = 0.90f))
                    .border(1.dp, Color.White.copy(alpha = 0.28f), JarvisShapes.pill)
            )
        }
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            items.forEachIndexed { index, label ->
                val active = index == selectedIndex
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(JarvisShapes.pill)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            role = Role.Tab
                        ) {
                            if (index != selectedIndex) {
                                haptics.tick()
                                onSelect(index)
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        style = JarvisType.bodyMeta,
                        color = if (active) scheme.onPrimaryContainer else scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/** 支持点击与左滑快捷进入二级菜单的 iOS 导航行 */
@Composable
private fun MistNavRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onOpen: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val haptics = rememberMistHaptics()
    var dragX by remember { mutableFloatStateOf(0f) }
    val offsetX by animateFloatAsState(
        targetValue = dragX.coerceIn(-48f, 0f),
        animationSpec = spring(dampingRatio = 0.7f, stiffness = 500f),
        label = "nav-row-drag"
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer { translationX = offsetX }
            .clip(JarvisShapes.md)
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onHorizontalDrag = { _, delta ->
                        if (delta < 0 || dragX < 0) dragX = (dragX + delta).coerceIn(-90f, 0f)
                    },
                    onDragEnd = {
                        if (dragX < -42f) onOpen()
                        dragX = 0f
                    },
                    onDragCancel = { dragX = 0f }
                )
            }
            .clickable(role = Role.Button) {
                haptics.tap()
                onOpen()
            }
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(34.dp).clip(RoundedCornerShape(10.dp))
                .background(scheme.primaryContainer.copy(alpha = 0.72f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, null, Modifier.size(18.dp), tint = scheme.primary)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(title, style = JarvisType.titleItem, color = scheme.onSurface)
            Text(subtitle, style = JarvisType.bodyMeta, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(Icons.Default.ChevronRight, null, Modifier.size(18.dp), tint = scheme.onSurfaceVariant)
    }
}

/** 二级页面右滑返回手势容器 */
@Composable
private fun MistSwipeBackContainer(
    onSwipeBack: () -> Unit,
    content: @Composable BoxScope.() -> Unit
) {
    var dragX by remember { mutableFloatStateOf(0f) }
    val animatedX by animateFloatAsState(
        targetValue = dragX.coerceAtLeast(0f),
        animationSpec = spring(dampingRatio = 0.75f, stiffness = 520f),
        label = "swipe-back"
    )
    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer { translationX = animatedX * 0.45f }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onHorizontalDrag = { _, delta ->
                        if (delta > 0 || dragX > 0) dragX = (dragX + delta).coerceAtLeast(0f)
                    },
                    onDragEnd = {
                        if (dragX > 140f) onSwipeBack()
                        dragX = 0f
                    },
                    onDragCancel = { dragX = 0f }
                )
            },
        content = content
    )
}

/** 支持左滑展开快捷操作的液态玻璃列表卡片 */
@Composable
private fun MistSwipeableCard(
    tinted: Boolean = false,
    onSwipeLeft: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    var dragX by remember { mutableFloatStateOf(0f) }
    val animatedX by animateFloatAsState(
        targetValue = dragX.coerceIn(-44f, 0f),
        animationSpec = spring(dampingRatio = 0.7f, stiffness = 520f),
        label = "swipe-card"
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer { translationX = animatedX }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onHorizontalDrag = { _, delta ->
                        if (delta < 0 || dragX < 0) dragX = (dragX + delta).coerceIn(-88f, 0f)
                    },
                    onDragEnd = {
                        if (dragX < -42f) onSwipeLeft()
                        dragX = 0f
                    },
                    onDragCancel = { dragX = 0f }
                )
            }
            .iosLiquidGlass(
                shape = RoundedCornerShape(20.dp),
                topAlpha = if (tinted) 0.78f else MistGlass.CARD,
                bottomAlpha = if (tinted) 0.56f else 0.48f,
                tinted = tinted,
                elevation = 6.dp
            )
            .padding(horizontal = 14.dp, vertical = 11.dp),
        content = content
    )
}

/** 聊天页右侧滑入的「iOS 液态玻璃快捷能力二级抽屉」 */
@Composable
private fun MistQuickHubOverlay(
    visible: Boolean,
    sending: Boolean,
    onDismiss: () -> Unit,
    cb: ChatUiContext.ChatCallbacks
) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val haptics = rememberMistHaptics()
    val manager = remember(context) { SocialWatchdogManager(context) }
    var dndEnabled by remember(visible) {
        mutableStateOf(manager.getDndStatus().data?.optJSONObject("dndConfig")?.optBoolean("enabled", false) ?: false)
    }
    var quickSummary by remember { mutableStateOf("") }

    AnimatedVisibility(
        visible = visible,
        modifier = Modifier.fillMaxSize().zIndex(50f),
        enter = fadeIn(tween(180)),
        exit = fadeOut(tween(150))
    ) {
        Box(
            Modifier.fillMaxSize()
                .background(scheme.scrim.copy(alpha = 0.45f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) {
                    haptics.tap()
                    onDismiss()
                }
        ) {
            Column(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 12.dp, start = 48.dp, top = 56.dp, bottom = 84.dp)
                    .fillMaxWidth()
                    .pointerInput(Unit) {
                        var dx = 0f
                        detectHorizontalDragGestures(
                            onDragStart = { dx = 0f },
                            onHorizontalDrag = { _, delta -> dx += delta },
                            onDragEnd = {
                                if (dx > 90f) {
                                    haptics.tap()
                                    onDismiss()
                                }
                            }
                        )
                    }
                    .iosLiquidGlass(shape = RoundedCornerShape(28.dp), topAlpha = 0.92f, bottomAlpha = 0.78f, elevation = 18.dp)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                    .padding(16.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("快捷能力中心", style = JarvisType.titleBlock, color = scheme.onSurface, modifier = Modifier.weight(1f))
                        JarvisIconAction(Icons.Default.Close, "关闭抽屉", onDismiss)
                    }
                    Text("右滑或点空白处收起", style = JarvisType.bodyMeta, color = scheme.onSurfaceVariant)

                    MistNavRow(
                        icon = Icons.Default.MarkEmailRead,
                        title = "一键读取并总结最近消息",
                        subtitle = "直接按应用与发送者聚合摘要"
                    ) {
                        haptics.confirm()
                        quickSummary = manager.summarizeRecentMessages().message
                    }

                    if (quickSummary.isNotBlank()) {
                        Column(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(scheme.surfaceContainerHigh.copy(alpha = 0.65f))
                                .padding(12.dp)
                        ) {
                            Text(quickSummary, style = JarvisType.bodyMeta, color = scheme.onSurface)
                        }
                    }

                    SettingSwitchRow(
                        title = if (dndEnabled) "🌙 勿扰自动代回 · 运行中" else "🌙 勿扰自动代回",
                        subtitle = "收到社交通知自动礼貌代回",
                        checked = dndEnabled,
                        onCheckedChange = { checked ->
                            haptics.confirm()
                            dndEnabled = checked
                            manager.configureDndMode(JSONObject().put("dndEnabled", checked))
                        }
                    )

                    JarvisDivider()

                    MistNavRow(
                        icon = Icons.Default.SmartDisplay,
                        title = "虚拟屏后台刷视频",
                        subtitle = "不打扰主屏，抽帧看懂视频内容"
                    ) {
                        if (!sending) {
                            haptics.confirm()
                            onDismiss()
                            cb.onSend("帮我在后台虚拟屏里刷一条短视频并告诉我视频讲了什么")
                        }
                    }
                    MistNavRow(
                        icon = Icons.Default.Build,
                        title = "打开完整工具箱",
                        subtitle = "查看并测试全部设备能力"
                    ) {
                        haptics.confirm()
                        onDismiss()
                        cb.onOpenTools()
                    }
                    MistNavRow(
                        icon = Icons.Default.AddComment,
                        title = "开启全新对话",
                        subtitle = "清空当前上下文重新开始"
                    ) {
                        haptics.confirm()
                        onDismiss()
                        cb.onNewConversation()
                    }
            }
        }
    }
}

/** 聊天页输入框上方的极简单行高频胶囊 */
@Composable
private fun MistLiquidQuickBar(
    sending: Boolean,
    onOpenHub: () -> Unit,
    cb: ChatUiContext.ChatCallbacks
) {
    val context = LocalContext.current
    val haptics = rememberMistHaptics()
    val motionOn = rememberMistMotionEnabled()
    var dndEnabled by remember {
        mutableStateOf(
            SocialWatchdogManager(context).getDndStatus().data?.optJSONObject("dndConfig")?.optBoolean("enabled", false) ?: false
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        MistLiquidPillButton("📩 总结消息", active = false, enabled = !sending, motionOn = motionOn) {
            haptics.confirm()
            cb.onSend("帮我调用 jarvis_social_watchdog 的 summarize_recent 读取并总结最近各个应用发来的所有消息")
        }
        MistLiquidPillButton(
            label = if (dndEnabled) "🌙 勿扰:开" else "🌙 勿扰:关",
            active = dndEnabled,
            enabled = true,
            motionOn = motionOn
        ) {
            haptics.confirm()
            val next = !dndEnabled
            SocialWatchdogManager(context).configureDndMode(JSONObject().put("dndEnabled", next))
            dndEnabled = next
        }
        MistLiquidPillButton("🎬 自动刷视频", active = false, enabled = !sending, motionOn = motionOn) {
            haptics.confirm()
            cb.onSend("帮我调用 jarvis_virtual_screen 的 auto_browse 在后台自动连续刷 3 条短视频并总结给我")
        }
        MistLiquidPillButton("✨ 更多", active = false, enabled = true, motionOn = motionOn, onClick = onOpenHub)
    }
}

@Composable
private fun MistLiquidPillButton(
    label: String,
    active: Boolean,
    enabled: Boolean,
    motionOn: Boolean,
    onClick: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && motionOn) 0.94f else 1f,
        animationSpec = spring(dampingRatio = 0.52f, stiffness = 680f),
        label = "pill-press"
    )
    Row(
        modifier = Modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .iosLiquidGlass(
                shape = JarvisShapes.pill,
                topAlpha = if (active) 0.86f else 0.64f,
                bottomAlpha = if (active) 0.64f else 0.44f,
                tinted = active,
                elevation = if (active) 6.dp else 3.dp
            )
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick
            )
            .padding(horizontal = 11.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = JarvisType.bodyMeta,
            color = if (active) scheme.onPrimaryContainer else scheme.onSurface,
            maxLines = 1
        )
    }
}

/** 极简 iOS 液态玻璃消息气泡：默认零冗余按键，长按带震动展开「分支 / 编辑 / 撤销」操作浮条 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MistMessageBubble(
    message: ChatMessage,
    expandedActions: Boolean,
    onToggleActions: () -> Unit,
    state: ChatUiContext.ChatState,
    cb: ChatUiContext.ChatCallbacks
) {
    val scheme = MaterialTheme.colorScheme
    val haptics = rememberMistHaptics()
    val isUser = message.role == ChatMessageRole.USER
    val lastUserId = state.messages.lastOrNull { it.role == ChatMessageRole.USER }?.id
    val bubbleShape = if (isUser) {
        RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp, bottomStart = 22.dp, bottomEnd = 6.dp)
    } else {
        RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp, bottomStart = 6.dp, bottomEnd = 22.dp)
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 310.dp)
                .iosLiquidGlass(
                    shape = bubbleShape,
                    topAlpha = if (isUser) MistGlass.BUBBLE_ME else MistGlass.CARD,
                    bottomAlpha = if (isUser) 0.60f else 0.46f,
                    tinted = isUser,
                    elevation = if (isUser) 8.dp else 6.dp
                )
                .combinedClickable(
                    onClick = {
                        if (expandedActions) {
                            haptics.tap()
                            onToggleActions()
                        }
                    },
                    onLongClick = {
                        haptics.longPress()
                        onToggleActions()
                    }
                )
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Text(
                text = message.content,
                style = JarvisType.bodyBase,
                color = if (isUser) scheme.onPrimaryContainer else scheme.onSurface
            )
        }

        AnimatedVisibility(
            visible = expandedActions,
            enter = fadeIn(tween(150)) + slideInVertically(tween(160)) { -8 },
            exit = fadeOut(tween(120))
        ) {
            Row(
                modifier = Modifier
                    .padding(top = 4.dp)
                    .iosLiquidGlass(shape = JarvisShapes.pill, topAlpha = 0.84f, bottomAlpha = 0.64f, elevation = 6.dp)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                JarvisIconAction(Icons.AutoMirrored.Filled.CallSplit, "创建分支", {
                    onToggleActions()
                    cb.onBranch(message.id)
                }, enabled = !state.sending)
                if (isUser && message.id == lastUserId) {
                    JarvisIconAction(
                        icon = if (state.editingLatest) Icons.Default.Close else Icons.Default.Edit,
                        contentDescription = if (state.editingLatest) "取消编辑" else "编辑消息",
                        onClick = {
                            onToggleActions()
                            if (state.editingLatest) cb.onCancelEdit() else cb.onEditLatest()
                        },
                        enabled = !state.sending && (state.editingLatest || state.canEditLatest)
                    )
                }
                if (message.id == state.messages.lastOrNull()?.id) {
                    JarvisIconAction(Icons.AutoMirrored.Filled.Undo, "撤销上一条", {
                        onToggleActions()
                        cb.onUndoLatest()
                    }, enabled = state.canUndoLatest)
                }
            }
        }
    }
}

/** 紧凑单行 iOS 液态玻璃输入胶囊（左上传文件 + 语音、中输文字、右圆形弹簧发送键） */
@Composable
private fun MistCompactComposer(
    draft: String,
    hasAttachment: Boolean,
    editing: Boolean,
    sending: Boolean,
    onAttachFile: () -> Unit,
    onSendWithAttachment: (String) -> Unit,
    cb: ChatUiContext.ChatCallbacks
) {
    val scheme = MaterialTheme.colorScheme
    val haptics = rememberMistHaptics()
    val motionOn = rememberMistMotionEnabled()
    val sendEnabled = !sending && (draft.isNotBlank() || hasAttachment)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .iosLiquidGlass(
                shape = RoundedCornerShape(26.dp),
                topAlpha = MistGlass.COMPOSER,
                bottomAlpha = 0.54f,
                tinted = false,
                elevation = 10.dp
            )
            .padding(start = 4.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        JarvisIconAction(
            Icons.Default.AttachFile,
            "上传图片、音频或文档",
            onAttachFile,
            tone = if (hasAttachment) JarvisActionTone.ACCENT else JarvisActionTone.NEUTRAL
        )
        JarvisIconAction(Icons.Default.Mic, "语音输入", cb.onVoiceInput)
        Box(
            Modifier.weight(1f)
                .heightIn(min = 36.dp)
                .padding(horizontal = 4.dp, vertical = 6.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            BasicTextField(
                value = draft,
                onValueChange = cb.onDraftChange,
                modifier = Modifier.fillMaxWidth(),
                textStyle = JarvisType.bodyBase.copy(color = scheme.onSurface),
                cursorBrush = SolidColor(scheme.primary),
                maxLines = 4,
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (draft.isEmpty()) {
                            Text(
                                text = when {
                                    editing -> "修改上一条后重发…"
                                    hasAttachment -> "输入对文件的分析或修改要求…"
                                    else -> "给 Jarvis 发消息…"
                                },
                                style = JarvisType.bodyBase,
                                color = scheme.onSurfaceVariant,
                                maxLines = 1
                            )
                        }
                        inner()
                    }
                }
            )
        }
        Spacer(Modifier.width(4.dp))
        val sendSource = remember { MutableInteractionSource() }
        val sendPressed by sendSource.collectIsPressedAsState()
        val sendScale by animateFloatAsState(
            targetValue = if (sendPressed && motionOn) 0.92f else 1f,
            animationSpec = spring(dampingRatio = 0.52f, stiffness = 680f),
            label = "send-press"
        )
        Box(
            Modifier.size(38.dp)
                .graphicsLayer { scaleX = sendScale; scaleY = sendScale }
                .clip(JarvisShapes.pill)
                .background(
                    if (sendEnabled) Brush.linearGradient(listOf(scheme.primary, scheme.tertiary))
                    else Brush.linearGradient(listOf(scheme.surfaceContainerHigh, scheme.surfaceContainer))
                )
                .border(
                    1.dp,
                    if (sendEnabled) Color.White.copy(alpha = 0.42f) else scheme.outlineVariant.copy(alpha = 0.25f),
                    JarvisShapes.pill
                )
                .clickable(
                    interactionSource = sendSource,
                    indication = null,
                    enabled = sendEnabled,
                    role = Role.Button
                ) {
                    haptics.confirm()
                    onSendWithAttachment(draft.trim())
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Default.ArrowUpward, "发送",
                modifier = Modifier.size(20.dp),
                tint = if (sendEnabled) scheme.onPrimary else scheme.onSurfaceVariant
            )
        }
    }
}

/** 自动化页「独立勿扰自动代回 & 消息总结」液态玻璃控制卡 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MistStandaloneMessagingCard() {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val haptics = rememberMistHaptics()
    val manager = remember(context) { SocialWatchdogManager(context) }

    val initialData = remember { manager.getDndStatus().data }
    val initialCfg = remember { initialData?.optJSONObject("dndConfig") }
    var followSystemDnd by remember { mutableStateOf(initialCfg?.optBoolean("followSystemDnd", true) ?: true) }
    var systemDndActive by remember { mutableStateOf(initialData?.optBoolean("systemDndActive", false) ?: false) }
    var dndEnabled by remember { mutableStateOf(initialCfg?.optBoolean("enabled", false) ?: false) }
    var dndUseAi by remember { mutableStateOf(initialCfg?.optBoolean("useAiPersona", false) ?: false) }
    var dndTemplate by remember {
        mutableStateOf(
            initialCfg?.optString("replyTemplate", SocialWatchdogManager.DEFAULT_DND_REPLY)
                ?: SocialWatchdogManager.DEFAULT_DND_REPLY
        )
    }
    var repliedCount by remember { mutableIntStateOf(initialData?.optInt("repliedCount", 0) ?: 0) }
    var summaryText by remember { mutableStateOf("") }
    var statusNotice by remember { mutableStateOf("") }

    MistCard(
        title = "🌙 勿扰自动代回 & 📩 消息总结",
        subtitle = "实时读取系统勿扰（当前：${if (systemDndActive) "系统勿扰已开启" else "系统勿扰未开启"}）"
    ) {
        SettingSwitchRow(
            title = "跟随系统勿扰状态自动代回",
            subtitle = "开启后只要下拉状态栏打开手机勿扰模式，AI 自动礼貌代回全部消息",
            checked = followSystemDnd,
            onCheckedChange = { checked ->
                haptics.confirm()
                followSystemDnd = checked
                val res = manager.configureDndMode(
                    JSONObject().put("followSystemDnd", checked).put("dndEnabled", dndEnabled).put("dndReplyTemplate", dndTemplate).put("dndUseAiPersona", dndUseAi)
                )
                systemDndActive = res.data?.optBoolean("systemDndActive", systemDndActive) ?: systemDndActive
                statusNotice = res.message
            }
        )
        SettingSwitchRow(
            title = if (dndEnabled) "手动强制勿扰代回 · 运行中（已代回 $repliedCount 条）" else "手动强制勿扰代回 · 关闭",
            subtitle = "即使未开系统勿扰也强制代回，带单人冷却防循环",
            checked = dndEnabled,
            onCheckedChange = { checked ->
                haptics.confirm()
                dndEnabled = checked
                val res = manager.configureDndMode(
                    JSONObject().put("followSystemDnd", followSystemDnd).put("dndEnabled", checked).put("dndReplyTemplate", dndTemplate).put("dndUseAiPersona", dndUseAi)
                )
                systemDndActive = res.data?.optBoolean("systemDndActive", systemDndActive) ?: systemDndActive
                statusNotice = res.message
            }
        )
        SettingSwitchRow(
            title = "AI 结合人设智能代回",
            subtitle = "关闭则秒回下方预设模板",
            checked = dndUseAi,
            onCheckedChange = { checked ->
                haptics.tap()
                dndUseAi = checked
                statusNotice = manager.configureDndMode(
                    JSONObject().put("dndEnabled", dndEnabled).put("dndReplyTemplate", dndTemplate).put("dndUseAiPersona", checked)
                ).message
            }
        )
        MistField(MistFieldSpec("勿扰自动回复话术", dndTemplate, { dndTemplate = it }, 2, SocialWatchdogManager.DEFAULT_DND_REPLY))
        MistActionFlow {
            MistLabeledAction(Icons.Default.Save, "保存话术", {
                haptics.confirm()
                statusNotice = manager.configureDndMode(
                    JSONObject().put("dndEnabled", dndEnabled).put("dndReplyTemplate", dndTemplate).put("dndUseAiPersona", dndUseAi)
                ).message
            }, JarvisActionTone.ACCENT)
            MistLabeledAction(Icons.Default.MarkEmailRead, "一键总结消息", {
                haptics.confirm()
                val res = manager.summarizeRecentMessages()
                summaryText = res.message
                repliedCount = res.data?.optInt("dndRepliedCount", repliedCount) ?: repliedCount
            })
        }
        if (statusNotice.isNotBlank()) NoticeLine(statusNotice, tone = NoticeTone.SUCCESS)
        if (summaryText.isNotBlank()) {
            Column(
                modifier = Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(scheme.surfaceContainerHigh.copy(alpha = 0.55f))
                    .padding(12.dp)
            ) {
                Text(summaryText, style = JarvisType.bodyMeta, color = scheme.onSurface)
            }
        }
    }
}

/** 浮动液态玻璃底栏：支持点击与 1:1 跟手横向滑动切页（向右滑切右侧页、向左滑切左侧页），每跨一格触发棘轮震动反馈 */
@Composable
private fun MistBottomBar(shell: ShellUiContext) {
    val scheme = MaterialTheme.colorScheme
    val haptics = rememberMistHaptics()
    val tabs = (if (shell.tabs.isEmpty()) ShellUiContext.DefaultTabs else shell.tabs)
        .filter { !it.opensFloating }
    val imeVisible = WindowInsets.ime.asPaddingValues().calculateBottomPadding() > 0.dp
    val scope = rememberCoroutineScope()
    var drag by remember { mutableFloatStateOf(0f) }
    val settle = remember { Animatable(shell.tabIndex.toFloat()) }
    var isDragging by remember { mutableStateOf(false) }
    var dockWidth by remember { mutableIntStateOf(0) }
    var lastHoveredIndex by remember { mutableIntStateOf(shell.tabIndex) }
    val currentTab by rememberUpdatedState(shell.tabIndex)
    val goTab by rememberUpdatedState<(Int) -> Unit> { shell.onNavigate(it) }
    val density = LocalDensity.current
    val gapPx = with(density) { 4.dp.toPx() }
    val itemWidthPx = if (tabs.isEmpty() || dockWidth <= 0) 0f
    else (dockWidth - gapPx * (tabs.size - 1)) / tabs.size

    LaunchedEffect(shell.tabIndex, isDragging) {
        if (!isDragging) {
            settle.animateTo(shell.tabIndex.toFloat(), spring(dampingRatio = 0.72f, stiffness = 500f))
        }
    }

    val indicatorPos = if (isDragging) {
        (currentTab + (if (itemWidthPx > 0f) drag / itemWidthPx else 0f))
            .coerceIn(0f, (tabs.size - 1).coerceAtLeast(0).toFloat())
    } else {
        settle.value.coerceIn(0f, (tabs.size - 1).coerceAtLeast(0).toFloat())
    }

    Row(
        Modifier.fillMaxWidth()
            .padding(
                start = 16.dp,
                end = 16.dp,
                top = 4.dp,
                bottom = if (imeVisible) 0.dp else 10.dp
            )
            .shadow(14.dp, JarvisShapes.pill, clip = false, ambientColor = scheme.scrim.copy(alpha = 0.32f), spotColor = scheme.scrim.copy(alpha = 0.50f))
            .clip(JarvisShapes.pill)
            .background(Brush.verticalGradient(listOf(scheme.surface.copy(alpha = 0.84f), scheme.surface.copy(alpha = 0.58f))))
            .border(1.1.dp, Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.24f), Color.White.copy(alpha = 0.04f))), JarvisShapes.pill)
            .draggable(
                orientation = Orientation.Horizontal,
                state = rememberDraggableState { delta ->
                    drag += delta
                    if (itemWidthPx > 0f) {
                        val hovered = (currentTab + (drag / itemWidthPx)).roundToInt().coerceIn(0, tabs.lastIndex)
                        if (hovered != lastHoveredIndex) {
                            lastHoveredIndex = hovered
                            haptics.tick()
                        }
                    }
                },
                onDragStarted = {
                    isDragging = true
                    drag = 0f
                    lastHoveredIndex = currentTab
                },
                onDragStopped = { velocity ->
                    val rawOffset = if (itemWidthPx > 0f) drag / itemWidthPx else 0f
                    val target = when {
                        kotlin.math.abs(rawOffset) >= 0.32f ->
                            (currentTab + rawOffset.roundToInt().let { if (it == 0) if (rawOffset > 0) 1 else -1 else it })
                                .coerceIn(0, tabs.lastIndex)
                        velocity > 280f -> (currentTab + 1).coerceIn(0, tabs.lastIndex)
                        velocity < -280f -> (currentTab - 1).coerceIn(0, tabs.lastIndex)
                        else -> currentTab
                    }
                    val from = indicatorPos
                    isDragging = false
                    drag = 0f
                    scope.launch {
                        settle.snapTo(from)
                        settle.animateTo(target.toFloat(), spring(dampingRatio = 0.72f, stiffness = 480f))
                    }
                    if (target != currentTab) {
                        haptics.confirm()
                        goTab(target)
                    }
                }
            )
            .padding(horizontal = 4.dp, vertical = if (imeVisible) 0.dp else 4.dp)
            .height(50.dp)
            .onSizeChanged { dockWidth = it.width },
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.weight(1f).fillMaxHeight()) {
            if (itemWidthPx > 0f) {
                Box(
                    Modifier
                        .offset { IntOffset((indicatorPos * (itemWidthPx + gapPx)).roundToInt(), 0) }
                        .width(with(density) { itemWidthPx.toDp() })
                        .fillMaxHeight()
                        .clip(JarvisShapes.pill)
                        .background(scheme.primaryContainer.copy(alpha = 0.88f))
                        .border(1.dp, Color.White.copy(alpha = 0.24f), JarvisShapes.pill)
                )
            }
            Row(
                Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                tabs.forEachIndexed { index, tab ->
                    val active = !tab.opensFloating && index == shell.tabIndex
                    val pressSource = remember { MutableInteractionSource() }
                    val pressed by pressSource.collectIsPressedAsState()
                    val tabScale by animateFloatAsState(
                        targetValue = if (pressed) 1.14f else 1f,
                        animationSpec = spring(dampingRatio = 0.45f, stiffness = 820f),
                        label = "dock-tab-scale"
                    )
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .graphicsLayer { scaleX = tabScale; scaleY = tabScale }
                            .clip(JarvisShapes.pill)
                            .clickable(interactionSource = pressSource, indication = null, role = Role.Tab) {
                                haptics.tap()
                                if (tab.opensFloating) shell.onOpenFloating() else shell.onNavigate(index)
                            }
                            .semantics { role = Role.Tab; selected = active },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            tab.icon ?: mistTabIcon(tab.key), tab.label,
                            modifier = Modifier.size(20.dp),
                            tint = if (active) scheme.primary else scheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(2.dp))
                        Box(
                            Modifier.size(4.dp).clip(JarvisShapes.pill)
                                .background(if (active) scheme.primary else Color.Transparent)
                        )
                    }
                }
            }
        }
    }
}

private fun mistTabIcon(key: String): ImageVector = when (key) {
    "chat" -> Icons.AutoMirrored.Filled.Chat
    "tasks" -> Icons.Default.Bolt
    "workspace" -> Icons.Default.Folder
    "settings" -> Icons.Default.Settings
    else -> Icons.AutoMirrored.Filled.OpenInNew
}

@Composable
private fun MistTinyStatusDot(label: String, ok: Boolean, okColor: Color) {
    val scheme = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.size(6.dp).clip(JarvisShapes.pill).background(if (ok) okColor else scheme.error))
        Text(label, style = JarvisType.bodyMeta, color = scheme.onSurfaceVariant)
    }
}

@Composable
private fun MistMiniPill(label: String, accent: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val haptics = rememberMistHaptics()
    Box(
        modifier = Modifier
            .clip(JarvisShapes.pill)
            .background(if (accent) scheme.primaryContainer else scheme.surfaceContainerHigh.copy(alpha = 0.7f))
            .clickable(role = Role.Button) {
                haptics.tap()
                onClick()
            }
            .padding(horizontal = 9.dp, vertical = 3.dp)
    ) {
        Text(
            label,
            style = JarvisType.bodyMeta,
            color = if (accent) scheme.onPrimaryContainer else scheme.onSurfaceVariant,
            maxLines = 1
        )
    }
}

@Composable
private fun MistFileRow(file: WorkspaceFileView, expanded: Boolean, onToggle: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        val kind = if (file.isDirectory) "目录" else mistBytes(file.sizeBytes)
        ListRow(
            title = file.name,
            subtitle = kind + if (file.previewable) " · 可预览" else "",
            trailing = if (file.previewable) ({
                JarvisIconAction(
                    icon = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (expanded) "收起预览" else "预览文件内容",
                    onClick = onToggle, tone = JarvisActionTone.ACCENT
                )
            }) else null,
            onClick = if (file.previewable) onToggle else null
        )
        if (expanded && file.previewText.isNotBlank()) {
            JarvisInsetCard(
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                contentPadding = 10.dp,
                border = BorderStroke(1.dp, scheme.outlineVariant)
            ) {
                Text(file.previewText.take(1200), style = JarvisType.codeInline, color = scheme.onSurfaceVariant)
            }
        }
        JarvisDivider()
    }
}

@Composable
private fun MistWorkspaceForm(
    artwork: ThemeArtwork,
    initial: WorkspaceProfile?,
    state: WorkspaceUiContext.WorkspaceState,
    cb: WorkspaceUiContext.WorkspaceCallbacks,
    onDismiss: () -> Unit
) {
    var name by remember(initial) { mutableStateOf(initial?.name ?: "") }
    var description by remember(initial) { mutableStateOf(initial?.description ?: "") }
    var useGlobal by remember(initial) { mutableStateOf(initial?.useGlobalPersona ?: true) }
    var persona by remember(initial) { mutableStateOf(initial?.mentorPrompt ?: "") }
    var worldBook by remember(initial) { mutableStateOf(initial?.worldBook ?: "") }
    val clean = name.trim()
    val scheme = MaterialTheme.colorScheme
    val context = LocalContext.current
    val artVersion by CustomArtworkStore.version.collectAsState()
    val customAvatar = remember(artVersion) {
        CustomArtworkStore.loadBitmap(context, CustomArtworkStore.Slot.ASSISTANT_AVATAR)
    }
    MistSectionCard(modifier = Modifier.fillMaxWidth(), contentPadding = 14.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (customAvatar != null) {
                Image(customAvatar.asImageBitmap(), null,
                    Modifier.size(34.dp).clip(JarvisShapes.pill), contentScale = ContentScale.Crop)
            } else {
                Image(painterResource(artwork.avatar), null,
                    Modifier.size(34.dp).clip(JarvisShapes.pill), contentScale = ContentScale.Crop)
            }
            Spacer(Modifier.width(10.dp))
            Text(if (initial == null) "新建工作区" else "编辑工作区", style = JarvisType.titleBlock, color = scheme.onSurface, modifier = Modifier.weight(1f))
            JarvisIconAction(Icons.Default.Close, "关闭表单", onDismiss)
        }
        MistField(MistFieldSpec("工作区名称", name, { name = it.take(60) }))
        MistField(MistFieldSpec("地盘说明 / 招牌（可选）", description, { description = it.take(240) }, 2))
        SettingSwitchRow(
            title = "使用全局人格与世界书",
            subtitle = if (useGlobal) "跟随全局设置" else "使用下方独立设定",
            checked = useGlobal,
            onCheckedChange = { useGlobal = it }
        )
        if (!useGlobal) {
            MistField(MistFieldSpec("自定义人格 / 提示词", persona.ifBlank { state.globalPersona }, { persona = it }, 3))
            MistField(MistFieldSpec("自定义世界书", worldBook.ifBlank { state.globalWorldBook }, { worldBook = it }, 3))
        }
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MistLabeledAction(
                Icons.Default.Check,
                if (initial == null) "创建并进入" else "保存",
                onClick = {
                    cb.onSave(
                        (initial ?: WorkspaceProfile(name = clean)).copy(
                            name = clean,
                            useGlobalPersona = useGlobal,
                            mentorPrompt = if (useGlobal) "" else persona.trim(),
                            worldBook = if (useGlobal) "" else worldBook.trim(),
                            description = description.trim(),
                            updatedAt = System.currentTimeMillis()
                        ),
                        initial?.name
                    )
                    onDismiss()
                },
                tone = JarvisActionTone.ACCENT,
                enabled = clean.isNotEmpty()
            )
            MistLabeledAction(Icons.Default.Close, "取消", onDismiss)
        }
    }
}

private fun runtimeLabel(state: RuntimeState): String = when (state) {
    RuntimeState.READY -> "就绪"
    RuntimeState.RUNNING -> "运行中"
    RuntimeState.DEGRADED -> "兼容"
    RuntimeState.NOT_CONFIGURED -> "未配置"
    RuntimeState.ERROR -> "出错"
}

private fun runtimeActionTone(state: RuntimeState): JarvisActionTone = when (state) {
    RuntimeState.READY, RuntimeState.RUNNING -> JarvisActionTone.ACCENT
    RuntimeState.DEGRADED, RuntimeState.ERROR -> JarvisActionTone.DANGER
    RuntimeState.NOT_CONFIGURED -> JarvisActionTone.NEUTRAL
}

private fun mistBytes(bytes: Long): String = when {
    bytes < 0L -> "未知"
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> String.format("%.1f KB", bytes / 1024.0)
    else -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
}

@Composable
private fun rememberMistMotionEnabled(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        try {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f
        } catch (_: Exception) {
            true
        }
    }
}

/** iOS 弹簧按压反馈 */
private fun Modifier.mistPressScale(enabled: Boolean): Modifier = composed {
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.94f else 1f,
        animationSpec = spring(dampingRatio = 0.52f, stiffness = 680f),
        label = "mist-press-scale"
    )
    graphicsLayer { scaleX = scale; scaleY = scale }
        .pointerInput(enabled) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                pressed = true
                try {
                    waitForUpOrCancellation()
                } finally {
                    pressed = false
                }
            }
        }
}

@Composable
private fun MistBreathingDot(glow: Color) {
    val motionOn = rememberMistMotionEnabled()
    val alphaState = if (motionOn) {
        val transition = rememberInfiniteTransition(label = "mist-breathe")
        transition.animateFloat(
            initialValue = 0.55f,
            targetValue = 0.95f,
            animationSpec = infiniteRepeatable(tween(2400, easing = LinearEasing), RepeatMode.Reverse),
            label = "mist-breathe-alpha"
        )
    } else null
    Box(
        Modifier
            .size(8.dp)
            .graphicsLayer { alpha = alphaState?.value ?: 0.72f }
            .clip(JarvisShapes.pill)
            .background(glow)
    )
}

@Composable
private fun MistChipRow(items: List<String>, selectedIndex: Int, onSelect: (Int) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val haptics = rememberMistHaptics()
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp).horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        items.forEachIndexed { index, label ->
            FilterChip(
                selected = index == selectedIndex,
                onClick = { haptics.tick(); onSelect(index) },
                border = null,
                label = { Text(label, style = JarvisType.bodyMeta, maxLines = 1) },
                colors = FilterChipDefaults.filterChipColors(
                    containerColor = scheme.surfaceContainer,
                    labelColor = scheme.onSurfaceVariant,
                    selectedContainerColor = scheme.primaryContainer,
                    selectedLabelColor = scheme.onPrimaryContainer
                )
            )
        }
    }
}

@Composable
private fun MistChoiceRow(
    title: String,
    valueText: String,
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit
) {
    if (options.isEmpty()) return
    val scheme = MaterialTheme.colorScheme
    val haptics = rememberMistHaptics()
    var open by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth()
                .clickable(role = Role.Button) { haptics.tap(); open = true }
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(title, style = JarvisType.titleItem, color = scheme.onSurface, modifier = Modifier.weight(1f))
            Text(valueText, style = JarvisType.bodyMeta, color = scheme.primary, maxLines = 1)
            Spacer(Modifier.width(4.dp))
            Icon(Icons.Default.ChevronRight, null, Modifier.size(16.dp), tint = scheme.onSurfaceVariant)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEachIndexed { index, label ->
                DropdownMenuItem(
                    text = { Text(label, style = JarvisType.bodyBase) },
                    onClick = { haptics.tick(); onSelect(index); open = false },
                    trailingIcon = {
                        if (index == selectedIndex) {
                            Icon(Icons.Default.Check, null, Modifier.size(16.dp), tint = scheme.primary)
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun MistSliderRow(
    title: String,
    valueText: String,
    steps: Int,
    index: Int,
    onChange: (Int) -> Unit,
    preview: (@Composable (Int) -> Unit)? = null
) {
    if (steps <= 1) return
    val scheme = MaterialTheme.colorScheme
    val haptics = rememberMistHaptics()
    val safeIndex = index.coerceIn(0, steps - 1)
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = JarvisType.titleItem, color = scheme.onSurface, modifier = Modifier.weight(1f))
            Text(valueText, style = JarvisType.bodyMeta, color = scheme.primary, maxLines = 1)
        }
        Slider(
            value = safeIndex.toFloat(),
            onValueChange = {
                val next = it.roundToInt().coerceIn(0, steps - 1)
                if (next != safeIndex) haptics.tick()
                onChange(next)
            },
            valueRange = 0f..(steps - 1).toFloat(),
            steps = (steps - 2).coerceAtLeast(0),
            colors = SliderDefaults.colors(
                thumbColor = scheme.primary,
                activeTrackColor = scheme.primary.copy(alpha = 0.85f),
                inactiveTrackColor = scheme.outlineVariant.copy(alpha = 0.45f)
            ),
            modifier = Modifier.fillMaxWidth()
        )
        if (preview != null) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { preview(safeIndex) }
        }
    }
}

@Composable
private fun MistStepDots(count: Int, index: Int) {
    val scheme = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        repeat(count) { i ->
            Box(
                Modifier.size(if (i == index) 8.dp else 5.dp).clip(JarvisShapes.pill)
                    .background(if (i == index) scheme.primary else scheme.outline.copy(alpha = 0.45f))
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MistActionFlow(content: @Composable FlowRowScope.() -> Unit) {
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content
    )
}

@Composable
private fun MistLabeledAction(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    tone: JarvisActionTone = JarvisActionTone.NEUTRAL,
    enabled: Boolean = true
) {
    val scheme = MaterialTheme.colorScheme
    val haptics = rememberMistHaptics()
    val motionOn = rememberMistMotionEnabled()
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && motionOn) 0.94f else 1f,
        animationSpec = spring(dampingRatio = 0.52f, stiffness = 680f),
        label = "labeled-press"
    )
    val accent = tone == JarvisActionTone.ACCENT
    val danger = tone == JarvisActionTone.DANGER
    Row(
        modifier = Modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .iosLiquidGlass(
                shape = JarvisShapes.pill,
                topAlpha = if (accent) 0.84f else 0.62f,
                bottomAlpha = if (accent) 0.62f else 0.42f,
                tinted = accent,
                elevation = if (accent) 6.dp else 3.dp
            )
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Button
            ) {
                haptics.tap()
                onClick()
            }
            .padding(horizontal = 13.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Icon(
            icon, null, Modifier.size(16.dp),
            tint = when {
                danger -> scheme.error
                accent -> scheme.onPrimaryContainer
                else -> scheme.onSurface
            }
        )
        Text(
            label, style = JarvisType.bodyMeta,
            color = when {
                danger -> scheme.error
                accent -> scheme.onPrimaryContainer
                else -> scheme.onSurface
            }
        )
    }
}

private data class MistFieldSpec(
    val label: String,
    val value: String,
    val onChange: (String) -> Unit,
    val minLines: Int = 1,
    val placeholder: String = "",
    val secret: Boolean = false
)

@Composable
private fun MistField(spec: MistFieldSpec) {
    val scheme = MaterialTheme.colorScheme
    val container = scheme.surfaceContainerHigh.copy(alpha = MistGlass.FIELD)
    if (spec.secret) {
        JarvisSecretField(
            label = spec.label, value = spec.value, onValueChange = spec.onChange,
            labelStyle = JarvisType.bodyMeta, valueStyle = JarvisType.bodyBase,
            labelColor = scheme.onSurfaceVariant, valueColor = scheme.onSurface,
            containerColor = container, accentColor = scheme.primary
        )
        return
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(spec.label, style = JarvisType.bodyMeta, color = scheme.onSurfaceVariant)
        BasicTextField(
            value = spec.value,
            onValueChange = spec.onChange,
            modifier = Modifier.fillMaxWidth()
                .heightIn(min = 40.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(container)
                .border(1.dp, scheme.outlineVariant.copy(alpha = 0.28f), RoundedCornerShape(14.dp))
                .padding(horizontal = 12.dp, vertical = 9.dp),
            textStyle = JarvisType.bodyBase.copy(color = scheme.onSurface),
            cursorBrush = SolidColor(scheme.primary),
            minLines = spec.minLines,
            decorationBox = { inner ->
                Box {
                    if (spec.value.isEmpty() && spec.placeholder.isNotBlank()) {
                        Text(spec.placeholder, style = JarvisType.bodyBase, color = scheme.onSurfaceVariant)
                    }
                    inner()
                }
            }
        )
    }
}

@Composable
private fun MistCard(title: String, subtitle: String, content: @Composable ColumnScope.() -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .iosLiquidGlass(shape = JarvisShapes.xl, topAlpha = MistGlass.CARD + 0.08f, bottomAlpha = MistGlass.CARD - 0.14f, elevation = 8.dp)
            .padding(14.dp)
    ) {
        Text(title, style = JarvisType.titleBlock, color = scheme.onSurface)
        if (subtitle.isNotBlank()) {
            Spacer(Modifier.height(2.dp))
            Text(subtitle, style = JarvisType.bodyMeta, color = scheme.onSurfaceVariant)
        }
        Spacer(Modifier.height(8.dp))
        content()
    }
}

@Composable
private fun MistSectionCard(
    modifier: Modifier = Modifier,
    contentPadding: Dp = 14.dp,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = modifier
            .iosLiquidGlass(shape = JarvisShapes.xl, topAlpha = MistGlass.CARD + 0.08f, bottomAlpha = MistGlass.CARD - 0.14f, elevation = 8.dp)
            .padding(contentPadding),
        content = content
    )
}

/** 内置核心插件展示块：清晰列出 jarvis-device-bridge 常驻加载的全部本机能力工具 */
@Composable
private fun MistBuiltinPluginBlock() {
    val capabilities = remember { com.jarvis.app.runtime.DeviceCapabilityBridge.capabilityNames() }
    var expanded by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        ListRow(
            title = "内置核心插件 · jarvis-device-bridge",
            subtitle = "已启用 · 常驻提供 ${capabilities.size} 项本机能力工具",
            trailing = {
                MistMiniPill(if (expanded) "收起" else "查看 ${capabilities.size} 项", accent = true) {
                    expanded = !expanded
                }
            },
            onClick = { expanded = !expanded }
        )
        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp, bottom = 4.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(scheme.surfaceContainerHigh.copy(alpha = 0.45f))
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                capabilities.forEach { cap ->
                    Text(
                        text = "• $cap — ${builtinCapabilityLabel(cap)}",
                        style = JarvisType.bodyMeta,
                        color = scheme.onSurface
                    )
                }
            }
        }
    }
}

private fun builtinCapabilityLabel(cap: String): String = when (cap) {
    "device.info" -> "设备信息与用户环境"
    "root.system" -> "常驻 Root 管道、全权限自授与 KernelSU 模块"
    "root.exec" -> "Root 命令行执行"
    "virtual.screen" -> "后台虚拟屏选专栏、搜索、连刷与四宫格识图"
    "social.watchdog" -> "总结最近消息、系统勿扰代回、查岗与开屏质问"
    "app.settings" -> "AI 按意图修改全应用设置（严禁触碰 API Key）"
    "skill.handbook" -> "8 章技能宝典检索与 AI 自创玩法学习库"
    "ui.inject" -> "向屏幕顶层注入互动弹窗并读取用户回复"
    "phone.action" -> "搜应用、发消息、通知栏直回、剪贴板"
    "plugin.manage" -> "自主编写、安装与管理 OpenClaw 插件"
    "companion.memory" -> "伴侣长期记忆沉淀与预算召回"
    "persona.prompts" -> "自主修改人格、世界书与互动台词"
    "assistant.overlay" -> "悬浮冒泡、整蛊浮层与吃醋罢工锁"
    "automation.manage" -> "通用通知自动化与主动心跳巡检"
    "device.media" -> "音量、线性马达节奏震动与媒体键"
    "runtime.tools" -> "Python/FFmpeg/Clang/CMake/Git 等本地武器库"
    "operation.memory" -> "UI 操作路径学习与复用记忆"
    "accessibility.inspect" -> "读取前台应用界面节点树"
    "accessibility.perform" -> "按精准选择器点击或输入"
    "accessibility.click" -> "屏幕坐标点击"
    "accessibility.input" -> "屏幕焦点文本输入"
    "accessibility.swipe" -> "屏幕手势滑动"
    "accessibility.global" -> "返回/桌面/最近任务/通知栏"
    "app.launch" -> "启动已安装应用"
    "intent.open" -> "打开链接/视频 DeepLink"
    "ocr.read" -> "屏幕中文 OCR 文字识别"
    "notification.read" -> "读取当前通知栏消息"
    "camera.capture" -> "调用本机相机拍照"
    else -> "内置本机能力"
}

/** 多 API Key 方案管理卡片：支持添加多个 API Key（可附带独立 Base URL / 模型名），点击即刻切换生效 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MistApiKeyProfilesCard(
    state: SettingsUiContext.SettingsState,
    cb: SettingsUiContext.SettingsCallbacks
) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val haptics = rememberMistHaptics()
    val loaded = remember { ApiKeyProfileStore.loadAll(context) }
    var profiles by remember { mutableStateOf(loaded.first) }
    var activeId by remember { mutableStateOf(loaded.second) }
    var adding by remember { mutableStateOf(false) }
    var draftLabel by remember { mutableStateOf("") }
    var draftKey by remember { mutableStateOf("") }
    var draftBaseUrl by remember { mutableStateOf("") }
    var draftModel by remember { mutableStateOf("") }
    var cardNotice by remember { mutableStateOf("") }
    var pendingApplyProfile by remember { mutableStateOf<ApiKeyProfile?>(null) }

    // 等 MainActivity 通过 AppSettingsManager.version 重载完 state 后，再触发 onApply()，避免旧内存 config 反向覆盖
    LaunchedEffect(pendingApplyProfile, state.modelApiKey, state.modelBaseUrl, state.modelName) {
        val target = pendingApplyProfile ?: return@LaunchedEffect
        val keySynced = state.modelApiKey == target.apiKey
        val baseSynced = target.baseUrl.isBlank() || state.modelBaseUrl == target.baseUrl
        val modelSynced = state.modelName == target.modelName
        if (keySynced && baseSynced && modelSynced) {
            pendingApplyProfile = null
            if (state.modelBaseUrl.isNotBlank() && state.modelName.isNotBlank()) {
                cb.onApply()
            }
        }
    }

    MistCard(
        title = "🔑 多 API Key 方案",
        subtitle = "可保存多个 API Key 与接口方案，点一下直接切换并生效"
    ) {
        if (profiles.isEmpty() && !adding) {
            Text(
                "还没有保存的 API Key 方案。可以点击下方添加，或直接将当前填写的配置存为一个方案。",
                style = JarvisType.bodyMeta,
                color = scheme.onSurfaceVariant
            )
            Spacer(Modifier.height(6.dp))
        }

        profiles.forEach { profile ->
            val isActive = profile.id == activeId ||
                (activeId.isBlank() && profile.apiKey == state.modelApiKey && profile.apiKey.isNotBlank())
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
                    .iosLiquidGlass(
                        shape = RoundedCornerShape(16.dp),
                        topAlpha = if (isActive) 0.84f else 0.56f,
                        bottomAlpha = if (isActive) 0.62f else 0.40f,
                        tinted = isActive,
                        elevation = if (isActive) 6.dp else 2.dp
                    )
                    .clickable(role = Role.Button) {
                        haptics.confirm()
                        ApiKeyProfileStore.setActive(context, profile.id)
                        activeId = profile.id
                        // 原子写入 jarvis_config，通知 MainActivity 重载到下方表单，绝不立刻用旧 state 调 cb.onApply() 覆盖
                        val editor = context.getSharedPreferences("jarvis_config", android.content.Context.MODE_PRIVATE).edit()
                            .putString("modelApiKey", profile.apiKey)
                            .putString("modelName", profile.modelName)
                        if (profile.baseUrl.isNotBlank()) {
                            editor.putString("modelBaseUrl", profile.baseUrl)
                        }
                        editor.commit()
                        pendingApplyProfile = profile
                        com.jarvis.app.runtime.AppSettingsManager.notifyChanged()
                        cardNotice = if (profile.modelName.isBlank()) {
                            "已切到「${profile.label}」并填入下方，可点「获取模型」选定后保存"
                        } else {
                            "已切换到「${profile.label}」并同步到下方设置"
                        }
                    }
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            profile.label,
                            style = JarvisType.titleItem,
                            color = if (isActive) scheme.onPrimaryContainer else scheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (isActive) {
                            MistMiniPill("当前", accent = true) {}
                        }
                    }
                    val meta = buildList {
                        add(profile.maskedKey())
                        if (profile.modelName.isNotBlank()) add(profile.modelName)
                    }.joinToString(" · ")
                    Text(
                        meta,
                        style = JarvisType.bodyMeta,
                        color = if (isActive) scheme.onPrimaryContainer.copy(alpha = 0.8f) else scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                JarvisIconAction(
                    Icons.Default.Delete,
                    "删除 ${profile.label}",
                    onClick = {
                        profiles = ApiKeyProfileStore.deleteProfile(context, profile.id)
                        if (activeId == profile.id) activeId = ""
                        cardNotice = "已删除方案「${profile.label}」"
                    },
                    tone = JarvisActionTone.DANGER
                )
            }
        }

        if (adding) {
            Spacer(Modifier.height(4.dp))
            MistField(MistFieldSpec("方案名称", draftLabel, { draftLabel = it.take(40) }, placeholder = "例如：DeepSeek 主力 / 备用线路"))
            MistField(MistFieldSpec("API Key", draftKey, { draftKey = it.trim() }, secret = true))
            MistField(MistFieldSpec("Base URL（可选，留空沿用当前）", draftBaseUrl, { draftBaseUrl = it.trim() }))
            MistField(MistFieldSpec("模型名（可选，留空沿用当前）", draftModel, { draftModel = it.trim() }))
            MistActionFlow {
                MistLabeledAction(
                    Icons.Default.Check,
                    "保存方案",
                    onClick = {
                        val key = draftKey.trim()
                        if (key.isBlank()) {
                            cardNotice = "请先填写 API Key"
                            return@MistLabeledAction
                        }
                        val label = draftLabel.trim().ifBlank { "方案 ${profiles.size + 1}" }
                        val item = ApiKeyProfile(
                            label = label,
                            apiKey = key,
                            baseUrl = draftBaseUrl.trim(),
                            modelName = draftModel.trim()
                        )
                        profiles = ApiKeyProfileStore.saveProfile(context, item, markActive = false)
                        draftLabel = ""; draftKey = ""; draftBaseUrl = ""; draftModel = ""
                        adding = false
                        haptics.confirm()
                        cardNotice = "已添加「$label」，点击即可切换"
                    },
                    tone = JarvisActionTone.ACCENT
                )
                MistLabeledAction(Icons.Default.Close, "取消", { adding = false })
            }
        } else {
            MistActionFlow {
                MistLabeledAction(Icons.Default.Add, "添加 API Key", {
                    draftLabel = ""
                    draftKey = ""
                    draftBaseUrl = state.modelBaseUrl
                    draftModel = state.modelName
                    adding = true
                }, JarvisActionTone.ACCENT)
                if (state.modelApiKey.isNotBlank()) {
                    val activeProfile = profiles.firstOrNull { it.id == activeId }
                    if (activeProfile != null) {
                        MistLabeledAction(Icons.Default.SaveAs, "更新「${activeProfile.label}」", {
                            val updated = activeProfile.copy(
                                apiKey = state.modelApiKey.trim(),
                                baseUrl = state.modelBaseUrl.trim(),
                                modelName = state.modelName.trim()
                            )
                            profiles = ApiKeyProfileStore.saveProfile(context, updated, markActive = true)
                            activeId = updated.id
                            haptics.confirm()
                            cardNotice = "已将下方修改写回方案「${updated.label}」"
                        })
                    }
                    MistLabeledAction(Icons.Default.BookmarkAdd, "另存为方案", {
                        val label = state.modelName.ifBlank { "方案 ${profiles.size + 1}" }
                        val item = ApiKeyProfile(
                            label = label,
                            apiKey = state.modelApiKey.trim(),
                            baseUrl = state.modelBaseUrl.trim(),
                            modelName = state.modelName.trim()
                        )
                        profiles = ApiKeyProfileStore.saveProfile(context, item, markActive = true)
                        activeId = item.id
                        haptics.confirm()
                        cardNotice = "已将当前配置另存为「$label」"
                    })
                }
            }
        }

        if (cardNotice.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            NoticeLine(cardNotice, tone = NoticeTone.SUCCESS)
        }
    }
}

/** 自定义应用图片卡片：支持悬浮球头像、对话页封面图、助手头像全部从相册自由替换 */
@Composable
private fun MistCustomArtworkCard(artwork: ThemeArtwork) {
    MistCard(
        title = "🖼️ 自定义应用图片",
        subtitle = "悬浮球、对话封面与助手头像均支持从相册自由更换"
    ) {
        MistArtworkPickerRow(
            slot = CustomArtworkStore.Slot.FLOATING_AVATAR,
            defaultRes = artwork.avatar,
            subtitle = "实时更新悬浮球头像"
        )
        JarvisDivider(Modifier.padding(vertical = 4.dp))
        MistArtworkPickerRow(
            slot = CustomArtworkStore.Slot.CHAT_BANNER,
            defaultRes = artwork.banner,
            subtitle = "对话页液态玻璃封面图"
        )
        JarvisDivider(Modifier.padding(vertical = 4.dp))
        MistArtworkPickerRow(
            slot = CustomArtworkStore.Slot.ASSISTANT_AVATAR,
            defaultRes = artwork.avatar,
            subtitle = "工作区与助手头像"
        )
    }
}

@Composable
private fun MistArtworkPickerRow(
    slot: CustomArtworkStore.Slot,
    defaultRes: Int,
    subtitle: String
) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val haptics = rememberMistHaptics()
    val artVersion by CustomArtworkStore.version.collectAsState()
    var notice by remember { mutableStateOf("") }
    val customBitmap = remember(artVersion, slot) { CustomArtworkStore.loadBitmap(context, slot) }
    val hasCustom = remember(artVersion, slot) { CustomArtworkStore.hasCustom(context, slot) }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            val ok = CustomArtworkStore.saveFromUri(context, slot, uri)
            if (ok) {
                haptics.confirm()
                notice = "已更新${slot.label}"
            } else {
                notice = "读取图片失败，请换一张重试"
            }
        }
    }

    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val previewShape = if (slot == CustomArtworkStore.Slot.CHAT_BANNER) RoundedCornerShape(10.dp) else JarvisShapes.pill
            val previewModifier = if (slot == CustomArtworkStore.Slot.CHAT_BANNER) {
                Modifier.width(56.dp).height(36.dp).clip(previewShape).border(1.dp, Color.White.copy(alpha = 0.25f), previewShape)
            } else {
                Modifier.size(40.dp).clip(previewShape).border(1.dp, Color.White.copy(alpha = 0.25f), previewShape)
            }
            if (customBitmap != null) {
                Image(customBitmap.asImageBitmap(), slot.label, previewModifier, contentScale = ContentScale.Crop)
            } else {
                Image(painterResource(defaultRes), slot.label, previewModifier, contentScale = ContentScale.Crop)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(slot.label, style = JarvisType.titleItem, color = scheme.onSurface)
                Text(
                    if (hasCustom) "已使用自定义图片" else subtitle,
                    style = JarvisType.bodyMeta,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                MistMiniPill("换图", accent = true) {
                    haptics.tap()
                    launcher.launch("image/*")
                }
                if (hasCustom) {
                    MistMiniPill("还原", accent = false) {
                        haptics.tap()
                        CustomArtworkStore.reset(context, slot)
                        notice = "已恢复默认${slot.label}"
                    }
                }
            }
        }
        if (notice.isNotBlank()) {
            NoticeLine(notice, tone = NoticeTone.SUCCESS)
        }
    }
}

/**
 * 手机端可视化实时诊断与自愈卡片（设置 → 安全与 Root 顶部）：
 * 一眼看清 Gateway/Bridge/权限/模型/后台虚拟屏接管状态 + 最近执行日志，支持一键清锁自愈重启与测速。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MistDiagnosticsCard(
    state: SettingsUiContext.SettingsState,
    onRefreshRuntime: () -> Unit
) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val haptics = rememberMistHaptics()
    val scope = rememberCoroutineScope()

    var snapshot by remember { mutableStateOf<com.jarvis.app.runtime.DiagnosticsSnapshot?>(null) }
    var busyText by remember { mutableStateOf("") }
    var actionNotice by remember { mutableStateOf("") }
    var actionError by remember { mutableStateOf(false) }

    fun reload() {
        scope.launch {
            snapshot = RuntimeDiagnostics.collect(context)
        }
    }

    LaunchedEffect(Unit) { reload() }

    MistCard(
        title = "🩺 实时诊断与一键自愈",
        subtitle = "在手机端直接查看核心端口、虚拟屏接管与最近日志，无需连电脑查 logcat"
    ) {
        val s = snapshot
        if (s == null) {
            JarvisLoading("正在探测本机服务状态…")
        } else {
            val statusColorOk = Color(0xFF4ADE80)
            val statusColorBad = Color(0xFFF87171)

            // 4 项核心健康胶囊行
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf(
                    "Gateway 18789" to s.gatewayReady,
                    "Bridge 18791" to s.bridgeReady,
                    "无障碍" to s.accessibilityReady,
                    "通知监听" to s.notificationReady
                ).forEach { (label, ok) ->
                    Surface(
                        shape = JarvisShapes.pill,
                        color = (if (ok) statusColorOk else statusColorBad).copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, (if (ok) statusColorOk else statusColorBad).copy(alpha = 0.45f))
                    ) {
                        Row(
                            Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Box(
                                Modifier
                                    .size(7.dp)
                                    .clip(JarvisShapes.pill)
                                    .background(if (ok) statusColorOk else statusColorBad)
                            )
                            Text(
                                label,
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.onSurface
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(6.dp))
            Text(
                "当前模型：${s.modelName} · ${s.modelBaseUrl}",
                style = JarvisType.bodyMeta,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                "后台虚拟屏接管：${s.takeoverSummary}",
                style = JarvisType.bodyMeta,
                color = if (s.takeoverRunning) scheme.primary else scheme.onSurfaceVariant
            )
            if (s.lastCleanedLocks > 0) {
                Text(
                    "最近一次启动已自动清理 ${s.lastCleanedLocks} 个残留锁文件",
                    style = MaterialTheme.typography.labelSmall,
                    color = statusColorOk
                )
            }

            Spacer(Modifier.height(6.dp))
            MistActionFlow {
                if (busyText.isNotBlank()) {
                    JarvisLoading(busyText)
                } else {
                    MistLabeledAction(Icons.Default.Healing, "一键自愈重启", {
                        haptics.confirm()
                        busyText = "清锁重启中…"
                        actionNotice = ""
                        scope.launch {
                            val res = OpenClawProcessManager.get(context).selfHealRestart()
                            busyText = ""
                            actionNotice = res.message
                            actionError = !res.started
                            onRefreshRuntime()
                            reload()
                        }
                    }, JarvisActionTone.ACCENT)
                    MistLabeledAction(Icons.Default.Speed, "接口测速", {
                        haptics.tick()
                        busyText = "测速中…"
                        actionNotice = ""
                        scope.launch {
                            val res = ModelEndpointProbe.speedTest(
                                state.modelBaseUrl,
                                state.modelApiKey,
                                state.modelName
                            )
                            busyText = ""
                            actionNotice = res.message
                            actionError = !res.ok
                            reload()
                        }
                    })
                    if (s.takeoverRunning) {
                        MistLabeledAction(Icons.Default.StopCircle, "停止接管", {
                            haptics.confirm()
                            VirtualDisplayController.executeCapability(
                                context,
                                JSONObject().put("action", "stop_takeover")
                            )
                            actionNotice = "已停止后台虚拟屏接管"
                            actionError = false
                            reload()
                        }, JarvisActionTone.DANGER)
                    }
                    MistLabeledAction(Icons.Default.Refresh, "刷新", {
                        haptics.tap()
                        reload()
                    })
                }
            }

            if (actionNotice.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                NoticeLine(actionNotice, tone = if (actionError) NoticeTone.ERROR else NoticeTone.SUCCESS)
            }

            if (s.recentTakeoverLogs.isNotEmpty() || s.gatewayLogTail.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                JarvisDivider()
                Spacer(Modifier.height(4.dp))
                Text(
                    "最近运行动态",
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.primary
                )
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    s.recentTakeoverLogs.takeLast(4).forEach { line ->
                        Text(
                            line,
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    s.gatewayLogTail.takeLast(3).forEach { line ->
                        Text(
                            line,
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

/**
 * 管家实时监视中枢卡片（Phase 2：0-Token 事件感知 + 开放式积木创意演出）：
 * 开关实时感知（刷娱乐过久 / 深夜熬夜 / VIP 敏感消息 / 解锁迎候）、管理自然语言自定义监视器，并支持一键试演。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MistButlerHubCard() {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val haptics = rememberMistHaptics()
    var config by remember { mutableStateOf(com.jarvis.app.runtime.ButlerEventHub.loadConfig(context)) }
    var logs by remember { mutableStateOf(com.jarvis.app.runtime.ButlerEventHub.recentLogs()) }
    var memoryPages by remember { mutableStateOf(com.jarvis.app.runtime.ButlerActivityTimeline.listMemoryBook(context, 7)) }
    var expandedDate by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }

    fun update(next: com.jarvis.app.runtime.ButlerConfig) {
        config = com.jarvis.app.runtime.ButlerEventHub.saveConfig(context, next)
    }

    MistCard(
        title = "🐾 管家实时监视中枢（0-Token）",
        subtitle = "平时 0 耗电本地感知，命中事件后由 AI 自由组合全部积木抗议或示爱"
    ) {
        SettingSwitchRow(
            title = "启用管家实时监视中枢",
            subtitle = if (config.enabled) "监听中 · 冷却 ${config.cooldownMinutes} 分钟 · 娱乐阈值 ${config.overuseMinutes} 分钟" else "已暂停实时监视",
            checked = config.enabled,
            onCheckedChange = { checked ->
                haptics.confirm()
                update(config.copy(enabled = checked))
                notice = if (checked) "管家实时监视中枢已开启" else "管家实时监视中枢已暂停"
            }
        )
        if (config.enabled) {
            JarvisDivider(Modifier.padding(vertical = 2.dp))
            SettingSwitchRow(
                title = "刷娱乐 App 过久抗议",
                subtitle = "连续刷 B站/抖音/小红书/Pixiv 等满 ${config.overuseMinutes} 分钟即兴抗议",
                checked = config.watchAppOveruse,
                onCheckedChange = {
                    haptics.tap()
                    update(config.copy(watchAppOveruse = it))
                }
            )
            SettingSwitchRow(
                title = "深夜熬夜未睡抗议",
                subtitle = "${config.lateNightStartHour}:00 ~ ${config.lateNightEndHour}:00 仍在玩手机时督促早睡",
                checked = config.watchLateNight,
                onCheckedChange = {
                    haptics.tap()
                    update(config.copy(watchLateNight = it))
                }
            )
            SettingSwitchRow(
                title = "特定人/敏感消息感知",
                subtitle = "收到含敏感关键词的社交通知时吃醋/互动提醒",
                checked = config.watchVipNotifications,
                onCheckedChange = {
                    haptics.tap()
                    update(config.copy(watchVipNotifications = it))
                }
            )
            SettingSwitchRow(
                title = "解锁亮屏迎候",
                subtitle = "主人解锁手机时按冷却节奏温柔打招呼或示爱",
                checked = config.watchUnlockGreet,
                onCheckedChange = {
                    haptics.tap()
                    update(config.copy(watchUnlockGreet = it))
                }
            )
            SettingSwitchRow(
                title = "每次截屏让 AI 看一眼",
                subtitle = "主人手动截屏时自动压缩传给识图模型，AI 看一眼立刻冒泡吐槽或搭话",
                checked = config.watchScreenshots,
                onCheckedChange = {
                    haptics.tap()
                    update(config.copy(watchScreenshots = it))
                }
            )

            // 紧凑阈值调节行
            val overuseChoices = listOf(10, 15, 25, 40, 60)
            val cooldownChoices = listOf(5, 10, 20, 30, 60)
            MistChoiceRow(
                title = "娱乐超时阈值",
                valueText = "${config.overuseMinutes} 分钟",
                options = overuseChoices.map { "${it}分钟" },
                selectedIndex = overuseChoices.indexOf(config.overuseMinutes).let { if (it >= 0) it else 2 },
                onSelect = { idx ->
                    haptics.tap()
                    update(config.copy(overuseMinutes = overuseChoices[idx]))
                }
            )
            MistChoiceRow(
                title = "主动触发冷却",
                valueText = "${config.cooldownMinutes} 分钟",
                options = cooldownChoices.map { "${it}分钟" },
                selectedIndex = cooldownChoices.indexOf(config.cooldownMinutes).let { if (it >= 0) it else 2 },
                onSelect = { idx ->
                    haptics.tap()
                    update(config.copy(cooldownMinutes = cooldownChoices[idx]))
                }
            )
        }

        if (config.customWatchers.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            JarvisDivider()
            Spacer(Modifier.height(4.dp))
            Text(
                "自定义自然语言监视器（${config.customWatchers.size}）",
                style = MaterialTheme.typography.labelSmall,
                color = scheme.primary
            )
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                config.customWatchers.forEach { watcher ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(scheme.surfaceContainerHigh.copy(alpha = 0.55f))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                "${watcher.title} · ${watcher.triggerType}",
                                style = JarvisType.bodyMeta,
                                color = scheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                watcher.instruction,
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        JarvisIconAction(Icons.Default.Delete, "删除监视器", onClick = {
                            haptics.confirm()
                            update(config.copy(customWatchers = config.customWatchers.filterNot { it.id == watcher.id }))
                            notice = "已删除监视器「${watcher.title}」"
                        })
                    }
                }
            }
        }

        Spacer(Modifier.height(6.dp))
        MistActionFlow {
            MistLabeledAction(Icons.Default.AutoStories, "浓缩今日入记忆书", {
                haptics.confirm()
                val page = com.jarvis.app.runtime.ButlerActivityTimeline.rollupDayToMemoryBook(context)
                memoryPages = com.jarvis.app.runtime.ButlerActivityTimeline.listMemoryBook(context, 7)
                notice = "已将今日行为浓缩写入记忆书（${page.optString("date")}）"
            }, JarvisActionTone.ACCENT)
            MistLabeledAction(Icons.Default.Refresh, "刷新记录", {
                haptics.tap()
                config = com.jarvis.app.runtime.ButlerEventHub.loadConfig(context)
                logs = com.jarvis.app.runtime.ButlerEventHub.recentLogs()
                memoryPages = com.jarvis.app.runtime.ButlerActivityTimeline.listMemoryBook(context, 7)
            })
        }

        if (memoryPages.length() > 0) {
            Spacer(Modifier.height(6.dp))
            JarvisDivider()
            Spacer(Modifier.height(4.dp))
            Text(
                "📖 每日记忆书（AI 随时可翻阅，共 ${memoryPages.length()} 篇）",
                style = MaterialTheme.typography.labelSmall,
                color = scheme.primary
            )
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                for (i in 0 until memoryPages.length()) {
                    val item = memoryPages.optJSONObject(i) ?: continue
                    val date = item.optString("date")
                    val summary = item.optString("summary")
                    val isExpanded = expandedDate == date
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(scheme.surfaceContainerHigh.copy(alpha = 0.50f))
                            .clickable {
                                haptics.tap()
                                expandedDate = if (isExpanded) "" else date
                            }
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(date, style = MaterialTheme.typography.labelSmall, color = scheme.primary)
                        Text(
                            summary,
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurface,
                            maxLines = if (isExpanded) 8 else 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        if (notice.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            NoticeLine(notice, tone = NoticeTone.SUCCESS)
        }

        if (logs.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            JarvisDivider()
            Spacer(Modifier.height(4.dp))
            Text(
                "最近管家演出记录",
                style = MaterialTheme.typography.labelSmall,
                color = scheme.primary
            )
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                logs.takeLast(4).forEach { line ->
                    Text(
                        line,
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/**
 * 24h 群聊/私聊常驻守护与 Root 保活卡片（设置 → 安全与 Root）：
 * 通知栏 0-Token 瞬时唤醒 + 拟人随机延迟 + 双通道无感回复（RemoteInput / 后台虚拟屏）+ Root 电池白名单保活。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MistChatGuard24hCard() {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val haptics = rememberMistHaptics()
    val scope = rememberCoroutineScope()

    var config by remember { mutableStateOf(com.jarvis.app.runtime.ChatGuard24hManager.loadConfig(context)) }
    var logs by remember { mutableStateOf(com.jarvis.app.runtime.ChatGuard24hManager.recentLogs()) }
    var newChatDraft by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    var noticeError by remember { mutableStateOf(false) }

    fun update(next: com.jarvis.app.runtime.ChatGuard24hConfig) {
        config = com.jarvis.app.runtime.ChatGuard24hManager.saveConfig(context, next)
    }

    MistCard(
        title = "🌙 24h 群聊常驻实时守护",
        subtitle = "通知栏 0-Token 息屏秒醒 + 拟人延迟 + 双通道无感直回，掉线自动续命"
    ) {
        SettingSwitchRow(
            title = "开启 24h 实时群聊守护",
            subtitle = if (config.enabled) "守护中 · 目标 ${config.watchedChats.size} 个 · 延迟 ${config.minDelaySeconds}~${config.maxDelaySeconds}s · 冷却 ${config.cooldownSeconds}s" else "已关闭",
            checked = config.enabled,
            onCheckedChange = { checked ->
                haptics.confirm()
                update(config.copy(enabled = checked))
                notice = if (checked) "已开启 24h 群聊常驻守护" else "已暂停 24h 群聊守护"
                noticeError = false
            }
        )
        SettingSwitchRow(
            title = "仅被 @ / 戳一戳时回复",
            subtitle = "关闭则对下方白名单群聊自然接话；开启则仅在被 @ 或戳一戳时开口",
            checked = config.replyOnlyWhenMentioned,
            onCheckedChange = {
                haptics.tap()
                update(config.copy(replyOnlyWhenMentioned = it))
            }
        )

        val cooldownChoices = listOf(10, 15, 30, 60, 120)
        MistChoiceRow(
            title = "单群防风控冷却",
            valueText = "${config.cooldownSeconds} 秒",
            options = cooldownChoices.map { "${it}秒" },
            selectedIndex = cooldownChoices.indexOf(config.cooldownSeconds).let { if (it >= 0) it else 1 },
            onSelect = { idx ->
                haptics.tap()
                update(config.copy(cooldownSeconds = cooldownChoices[idx]))
            }
        )

        // 守护目标群聊白名单增删
        MistField(
            MistFieldSpec(
                label = "添加守护群聊/联系人关键词",
                value = newChatDraft,
                onChange = { newChatDraft = it.take(60) },
                placeholder = "例如：暗黑无界、0721"
            )
        )
        MistActionFlow {
            MistLabeledAction(Icons.Default.Add, "加入守护", {
                val t = newChatDraft.trim()
                if (t.isEmpty()) return@MistLabeledAction
                haptics.confirm()
                update(config.copy(enabled = true, watchedChats = (config.watchedChats + t).distinct()))
                newChatDraft = ""
                notice = "已将「$t」加入 24h 实时守护"
                noticeError = false
            }, JarvisActionTone.ACCENT)
            if (busy) {
                JarvisLoading("配置保活中…")
            } else {
                MistLabeledAction(Icons.Default.Security, "一键 Root 24h 保活", {
                    haptics.confirm()
                    busy = true
                    notice = ""
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            com.jarvis.app.runtime.ChatGuard24hManager.apply24hKeepAlive(context)
                        }
                        busy = false
                        notice = res.message
                        noticeError = !res.ok
                        logs = com.jarvis.app.runtime.ChatGuard24hManager.recentLogs()
                    }
                })
            }
            MistLabeledAction(Icons.Default.Refresh, "刷新", {
                haptics.tap()
                config = com.jarvis.app.runtime.ChatGuard24hManager.loadConfig(context)
                logs = com.jarvis.app.runtime.ChatGuard24hManager.recentLogs()
            })
        }

        if (config.watchedChats.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                config.watchedChats.forEach { chat ->
                    Surface(
                        shape = JarvisShapes.pill,
                        color = scheme.primary.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, scheme.primary.copy(alpha = 0.45f)),
                        modifier = Modifier
                            .clip(JarvisShapes.pill)
                            .clickable {
                                haptics.confirm()
                                update(config.copy(watchedChats = config.watchedChats.filterNot { it == chat }))
                                notice = "已移除守护目标「$chat」"
                                noticeError = false
                            }
                    ) {
                        Row(
                            Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(chat, style = MaterialTheme.typography.labelSmall, color = scheme.onSurface)
                            Icon(
                                Icons.Default.Close,
                                contentDescription = "移除",
                                modifier = Modifier.size(13.dp),
                                tint = scheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        if (notice.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            NoticeLine(notice, tone = if (noticeError) NoticeTone.ERROR else NoticeTone.SUCCESS)
        }

        if (logs.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            JarvisDivider()
            Spacer(Modifier.height(4.dp))
            Text("最近 24h 守护动态", style = MaterialTheme.typography.labelSmall, color = scheme.primary)
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                logs.takeLast(4).forEach { line ->
                    Text(
                        line,
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/**
 * 长期记忆精缩、管理与「本对话记忆继承策略」弹窗：
 * 1. 支持在任意对话自由切换：继承全部记忆 / 仅继承勾选的特定记忆 / 不继承记忆；
 * 2. 支持一键把当前聊天记录与角色模拟剧情精缩为一条长期记忆卡片；
 * 3. 支持手动新增、浏览与删除任意长期记忆。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MistMemoryManagerDialog(
    conversationId: String,
    sessionTitle: String,
    messages: List<ChatMessage>,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val haptics = rememberMistHaptics()
    val scope = rememberCoroutineScope()
    val memoryStore = remember { CompanionMemoryStore.at(context) }
    val convStore = remember { ConversationStore(context) }

    var cards by remember { mutableStateOf(memoryStore.list(workspace = "*", limit = 100)) }
    val initialPolicy = remember(conversationId) { convStore.getMemoryPolicy(conversationId) }
    var memoryMode by remember(conversationId) { mutableStateOf(initialPolicy.first) }
    var selectedIds by remember(conversationId) { mutableStateOf(initialPolicy.second.toSet()) }
    var distilling by remember { mutableStateOf(false) }
    var addingManual by remember { mutableStateOf(false) }
    var manualText by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    var noticeError by remember { mutableStateOf(false) }

    fun persistPolicy(nextMode: String, nextIds: Set<String>) {
        memoryMode = nextMode
        selectedIds = nextIds
        convStore.updateMemoryPolicy(conversationId, nextMode, nextIds.toList())
    }

    fun categoryZh(cat: String): String = when (cat) {
        "preference" -> "喜好"
        "habit" -> "习惯"
        "promise" -> "约定"
        "episode" -> "剧情"
        else -> "事实"
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.56f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss
            )
            .padding(horizontal = 16.dp, vertical = 42.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.86f)
                .iosLiquidGlass(shape = RoundedCornerShape(26.dp), topAlpha = 0.94f, bottomAlpha = 0.84f, elevation = 12.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {}
                )
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(Modifier.weight(1f)) {
                    Text("🧠 长期记忆与本对话继承", style = JarvisType.titleItem, color = scheme.onSurface)
                    Text(
                        "可把聊天/模拟剧情精缩为记忆，并按对话自由勾选继承",
                        style = JarvisType.bodyMeta,
                        color = scheme.onSurfaceVariant
                    )
                }
                JarvisIconAction(Icons.Default.Close, "关闭记忆管理", onDismiss)
            }

            // 1. 本对话记忆继承模式（3 枚胶囊）
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf("all" to "继承全部", "selected" to "仅指定记忆", "none" to "不继承").forEach { (modeKey, label) ->
                    val active = memoryMode == modeKey
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .clip(JarvisShapes.pill)
                            .clickable {
                                haptics.confirm()
                                persistPolicy(modeKey, selectedIds)
                                notice = when (modeKey) {
                                    "all" -> "本对话将自动继承全部长期记忆"
                                    "selected" -> "本对话仅继承下方勾选的 ${selectedIds.size} 条记忆"
                                    else -> "本对话已设为不继承任何历史记忆（纯净模式）"
                                }
                                noticeError = false
                            },
                        shape = JarvisShapes.pill,
                        color = if (active) scheme.primary.copy(alpha = 0.22f) else scheme.surfaceContainerHigh.copy(alpha = 0.55f),
                        border = BorderStroke(1.dp, if (active) scheme.primary.copy(alpha = 0.65f) else scheme.outlineVariant.copy(alpha = 0.4f))
                    ) {
                        Text(
                            label,
                            style = JarvisType.bodyMeta,
                            color = if (active) scheme.primary else scheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            modifier = Modifier.padding(vertical = 8.dp, horizontal = 6.dp)
                        )
                    }
                }
            }

            // 2. 一键精缩当前对话为记忆 + 手动新增
            MistActionFlow {
                if (distilling) {
                    JarvisLoading("精缩对话中…")
                } else {
                    MistLabeledAction(
                        Icons.Default.AutoAwesome,
                        "精缩当前对话为记忆",
                        onClick = {
                            if (messages.isEmpty()) {
                                notice = "当前对话还没有聊天记录可精缩"
                                noticeError = true
                                return@MistLabeledAction
                            }
                            haptics.confirm()
                            distilling = true
                            notice = ""
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    runCatching {
                                        memoryStore.distillMessagesToMemory(
                                            context = context,
                                            messages = messages,
                                            sessionTitle = sessionTitle,
                                            workspace = "*"
                                        )
                                    }
                                }
                                distilling = false
                                result.onSuccess { created ->
                                    cards = memoryStore.list(workspace = "*", limit = 100)
                                    if (memoryMode == "selected") {
                                        persistPolicy("selected", selectedIds + created.id)
                                    }
                                    notice = "已将当前对话精缩为长期记忆"
                                    noticeError = false
                                }.onFailure { err ->
                                    notice = "精缩失败：${err.message ?: "未知错误"}"
                                    noticeError = true
                                }
                            }
                        },
                        tone = JarvisActionTone.ACCENT
                    )
                }
                MistLabeledAction(Icons.Default.Compress, "同类浓缩合并", {
                    haptics.confirm()
                    distilling = true
                    notice = ""
                    scope.launch {
                        val before = cards.size
                        val nextCards = withContext(Dispatchers.IO) {
                            memoryStore.consolidateByCategory(context)
                        }
                        distilling = false
                        cards = nextCards
                        val validIds = nextCards.map { it.id }.toSet()
                        if (selectedIds.any { it !in validIds }) {
                            persistPolicy(memoryMode, selectedIds.intersect(validIds))
                        }
                        notice = if (nextCards.size < before) {
                            "已将 $before 条零散记忆按类型浓缩为 ${nextCards.size} 块"
                        } else {
                            "各类型记忆均已是浓缩单块（共 ${nextCards.size} 块）"
                        }
                        noticeError = false
                    }
                })
                MistLabeledAction(Icons.Default.Add, if (addingManual) "收起" else "手动添加", {
                    haptics.tick()
                    addingManual = !addingManual
                })
            }

            if (addingManual) {
                MistField(MistFieldSpec("新增一条长期记忆", manualText, { manualText = it.take(400) }, 2, placeholder = "例如：主人喜欢被叫笨蛋主人、约定周末一起看番…"))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MistLabeledAction(Icons.Default.Check, "保存记忆", {
                        val t = manualText.trim()
                        if (t.isBlank()) return@MistLabeledAction
                        val created = memoryStore.remember(content = t, category = "episode", importance = 4)
                        cards = memoryStore.list(workspace = "*", limit = 100)
                        if (memoryMode == "selected") {
                            persistPolicy("selected", selectedIds + created.id)
                        }
                        manualText = ""
                        addingManual = false
                        haptics.confirm()
                        notice = "已保存到长期记忆"
                        noticeError = false
                    }, JarvisActionTone.ACCENT)
                    MistLabeledAction(Icons.Default.Close, "取消", { addingManual = false })
                }
            }

            if (notice.isNotBlank()) {
                NoticeLine(notice, tone = if (noticeError) NoticeTone.ERROR else NoticeTone.SUCCESS)
            }

            JarvisDivider()

            // 3. 长期记忆列表（支持勾选继承 + 删除）
            if (cards.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text(
                        "记忆库还是空的，点上方「精缩当前对话为记忆」或「手动添加」吧~",
                        style = JarvisType.bodyMeta,
                        color = scheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    itemsIndexed(cards, key = { _, c -> c.id }) { _, card ->
                        val checked = card.id in selectedIds
                        val isSelectMode = memoryMode == "selected"
                        val cardShape = RoundedCornerShape(14.dp)
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(cardShape)
                                .clickable {
                                    haptics.tap()
                                    if (!isSelectMode) {
                                        // 直接点卡片时自动切到「仅指定记忆」并勾选该条，体验更顺手
                                        persistPolicy("selected", setOf(card.id))
                                        notice = "已切换为「仅指定记忆」并勾选此条"
                                        noticeError = false
                                    } else {
                                        val next = if (checked) selectedIds - card.id else selectedIds + card.id
                                        persistPolicy("selected", next)
                                    }
                                },
                            shape = cardShape,
                            color = if (isSelectMode && checked) scheme.primary.copy(alpha = 0.16f)
                            else scheme.surfaceContainerHigh.copy(alpha = 0.55f),
                            border = BorderStroke(
                                1.dp,
                                if (isSelectMode && checked) scheme.primary.copy(alpha = 0.55f)
                                else scheme.outlineVariant.copy(alpha = 0.38f)
                            )
                        ) {
                            Row(
                                Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                if (isSelectMode) {
                                    Icon(
                                        if (checked) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                                        contentDescription = if (checked) "已勾选继承" else "未勾选",
                                        modifier = Modifier.padding(top = 2.dp).size(18.dp),
                                        tint = if (checked) scheme.primary else scheme.onSurfaceVariant
                                    )
                                }
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(
                                        "[${categoryZh(card.category)} · 重要度${card.importance}]",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = scheme.primary
                                    )
                                    Text(
                                        card.content,
                                        style = JarvisType.bodyMeta,
                                        color = scheme.onSurface
                                    )
                                }
                                JarvisIconAction(
                                    Icons.Default.Delete,
                                    "删除该条记忆",
                                    onClick = {
                                        haptics.confirm()
                                        memoryStore.forget(card.id)
                                        cards = memoryStore.list(workspace = "*", limit = 100)
                                        if (card.id in selectedIds) {
                                            persistPolicy(memoryMode, selectedIds - card.id)
                                        }
                                        notice = "已删除该条记忆"
                                        noticeError = false
                                    },
                                    tone = JarvisActionTone.DANGER
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
