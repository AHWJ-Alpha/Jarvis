package com.jarvis.ui.themes

import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.jarvis.app.R
import com.jarvis.app.runtime.ChatMessage
import com.jarvis.app.runtime.ChatMessageRole
import kotlin.math.abs
import kotlin.math.roundToInt
import com.jarvis.app.runtime.ChatSession
import com.jarvis.app.runtime.RuntimeState
import com.jarvis.app.runtime.WorkspaceProfile
import com.jarvis.ui.components.*
import com.jarvis.ui.theme.*
import com.jarvis.ui.tokens.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntOffset
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * 雾夜缠影的两套手写色板（22 个必填字段全给，另补 primaryContainer/onPrimaryContainer/tertiary/onTertiary）。
 *
 * 色板方向：主色雾蓝（暗 #8FA8C8 / 亮 #4F6585）、辅色淡紫 #A99CC4、点缀灰粉 #D8B7BC（仅呼吸光点等
 * 小面积元素，面积占比 < 5%）、深背景 #0F1218~#171420、浅背景 #F4F5F9、文字 #E8EAF2 / #2A2D38、
 * 次文字 #9AA1B4、强调 #9DB8E0（本主题 tertiary，顶栏薄雾 6~10% 透明度专用）。
 *
 * 对比度自检（WCAG 2.1 相对亮度，脚本随交接报告；surface 均为 alpha 0.90 叠在 background 上）：
 *  - 暗色：surface 叠后 #191F27 · ΔL*(surface,background) 6.08（目标 >= 2.5）·
 *    onSurface/surface 13.80 · onSurfaceVariant/surface 6.42 · onPrimary/primary 7.80 ·
 *    onSecondary/secondary 6.45 · borderSubtle/surface 1.62（目标 1.6~2.2）·
 *    onPrimaryContainer/primaryContainer 9.49 · onBackground/background 15.61 · onError/error 8.36。
 *  - 亮色：surface 叠后 #FEFEFE · ΔL*(surface,background) 3.09（目标 >= 3.0）·
 *    onSurface/surface 13.60 · onSurfaceVariant/surface 5.77 · onPrimary/primary 5.94 ·
 *    onSecondary/secondary 5.33 · borderSubtle/surface 1.58（目标 1.5~2.0）·
 *    onPrimaryContainer/primaryContainer 8.70 · onBackground/background 12.59 · onError/error 6.54。
 *  - 微调记录：亮色次文字若照抄规范值 #9AA1B4 在 #FEFEFE 上只有 2.56:1，压深为 #5E6578（5.77:1）；
 *    亮色辅色 #A99CC4 配白字只有 2.55:1，压深为 #6E62A3（5.33:1）；两处均不改色相，只动明度。
 */

/** 雾夜：身份底色，雾蓝压住的深夜。也是 palette 的兼容回落目标。 */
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

/** 雾散清晨：底纸提亮成雾白，雾蓝压深到 #4F6585 承担行动色，淡紫同步压深保对比。 */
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

/** 明暗三档的短标签：滑块右侧只放得下两个字，长描述留给无障碍。 */
private val mistModeShort = listOf("跟随", "浅色", "深色")

/** 设置页的明暗三档，顺序与 [ThemeModeOverride] 的语义一一对应。 */
private val mistModes = listOf(
    ThemeModeOverride.FOLLOW_SYSTEM, ThemeModeOverride.LIGHT, ThemeModeOverride.DARK
)
/** 三档的图标与无障碍说明：与 SakuraNight 同一套交互，只换主题私有命名。 */
private val mistModeGlyphs: List<Pair<ImageVector, String>> = listOf(
    Icons.Default.Brightness6 to "明暗跟随系统",
    Icons.Default.LightMode to "明暗固定浅色",
    Icons.Default.DarkMode to "明暗固定深色"
)

/**
 * 雾夜缠影：玻璃棱边卡片（0.90 不透明表面 + 1dp 内描边）+ 半透明顶栏薄雾 + 宽一档留白。
 *
 * 层次由底色明度差承担：卡片 surface（0.90 透明度）叠 background 出 #191F27，ΔL* 6.08；
 * 内嵌块 surfaceContainer、输入区 surfaceContainerHigh（0.85 透明度近似半透明）；
 * 卡片 1dp 描边（JarvisElevation.level1 上限）取 borderSubtle，clip 后内露发丝即玻璃棱边。
 */
/** 玻璃层透明度令牌：越靠近用户操作的层越实，越靠后越透。 */
private object MistGlass {
    /** 普通卡片 */
    const val CARD = 0.62f
    /** 输入区：要压得住正文，比普通卡片实一点。 */
    const val COMPOSER = 0.52f
    /** 用户自己的消息：更实，和 Jarvis 的回复分得开。 */
    const val BUBBLE_ME = 0.70f
    /** 输入字段：最透，靠描边定位边界。 */
    const val FIELD = 0.42f
    /** 小胶囊（状态、标签）：轻到像贴在雾气上。 */
    const val PILL = 0.45f
    /** 页头 */
    const val HEADER = 0.55f
    /** 底栏 */
    const val DOCK = 0.66f
}

/**
 * 页面底板：底色 + 三团高斯模糊的冷雾光斑，再叠内容。
 *
 * 卡片改成半透明（[MistGlass.CARD]）之后，背后必须有东西可透——这三团雾光就是"透出来的内容"，
 * 玻璃质感才成立。API 26–30 上 blur 无效但不会崩，退化为纯色底。
 */
@Composable
private fun MistPage(
    glow: Color?,
    accent: Color?,
    content: @Composable ColumnScope.() -> Unit
) {
    val glowColor = glow ?: Color.Transparent
    val accentColor = accent ?: Color.Transparent
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.matchParentSize().background(MaterialTheme.colorScheme.background))
        Box(
            Modifier.size(320.dp).align(Alignment.TopEnd).offset(x = 90.dp, y = (-70).dp)
                .blur(90.dp, BlurredEdgeTreatment.Unbounded)
                .background(accentColor.copy(alpha = 0.26f), JarvisShapes.pill)
        )
        Box(
            Modifier.size(260.dp).align(Alignment.CenterStart).offset(x = (-110).dp)
                .blur(80.dp, BlurredEdgeTreatment.Unbounded)
                .background(glowColor.copy(alpha = 0.18f), JarvisShapes.pill)
        )
        Box(
            Modifier.size(300.dp).align(Alignment.BottomEnd).offset(x = 100.dp, y = 60.dp)
                .blur(90.dp, BlurredEdgeTreatment.Unbounded)
                .background(accentColor.copy(alpha = 0.18f), JarvisShapes.pill)
        )
        Column(Modifier.fillMaxSize(), content = content)
    }
}

internal class MistNightTheme : JarvisThemeModule {
    override val id = "mist_night"
    override val label = "雾夜缠影"
    override val story = "雾夜低语"
    override val description = "雾蓝 · 玻璃棱边"
    override val mode = ThemeMode.DARK
    override val artwork = ThemeArtwork(
        banner = R.drawable.theme_mist_night_banner,
        avatar = R.drawable.theme_mist_night_avatar,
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

    @Composable
    override fun ChatScreen(ctx: ChatUiContext) {
        val state = ctx.state
        val cb = ctx.callbacks
        val efforts = state.reasoningEfforts.ifEmpty { defaultEfforts }
        // 键盘可见与否：空态装饰和底栏避让都要看它。
        val imeVisible = WindowInsets.ime.asPaddingValues().calculateBottomPadding() > 0.dp
        val listState = rememberLazyListState()
        LaunchedEffect(state.conversationId, state.messages.size) {
            if (state.messages.isNotEmpty()) listState.scrollToItem(state.messages.lastIndex)
        }
        MistPage(palette.glow, palette.tertiary) {
            MistHeader("对话", subtitle = "在消息下方编辑、撤销或创建分支",
                shell = ctx.shell,
                actions = {
                    // 思考深度是 6 档循环，图标轮换看不出档位，已移到设置页用滑动条控制。
                    MistLabeledAction(Icons.Default.Build, "工具", cb.onOpenTools)
                    JarvisIconAction(Icons.Default.Add, "新建对话", cb.onNewConversation)
                })
            if (state.messages.isEmpty()) {
                Column(
                    Modifier.fillMaxWidth().weight(1f)
                        .padding(horizontal = JarvisSpacing.pageHorizontal),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    // 键盘弹出时整段空态装饰收起：输入时只看输入框，中间留白透气。
                    AnimatedVisibility(
                        visible = !imeVisible,
                        enter = fadeIn(tween(180)),
                        exit = fadeOut(tween(140))
                    ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    // 空态 hero 卡：banner 全幅铺满、圆角 24 玻璃卡，底部左侧压主题自己的 story/description。
                    Box(
                        modifier = Modifier.fillMaxWidth().height(180.dp)
                            .clip(JarvisShapes.xl)
                            .border(1.dp, palette.borderSubtle, JarvisShapes.xl)
                    ) {
                        Image(
                            painter = painterResource(artwork.banner),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            alignment = Alignment.CenterEnd,
                            modifier = Modifier.fillMaxSize()
                        )
                        Box(
                            modifier = Modifier.fillMaxSize().background(
                                Brush.verticalGradient(
                                    listOf(
                                        Color.Transparent,
                                        MaterialTheme.colorScheme.scrim.copy(alpha = 0.72f)
                                    )
                                )
                            )
                        )
                        Column(
                            modifier = Modifier.align(Alignment.BottomStart)
                                .padding(JarvisSpacing.space5),
                            verticalArrangement = Arrangement.spacedBy(JarvisSpacing.space2)
                        ) {
                            Text(story, style = JarvisType.titleBlock,
                                color = MaterialTheme.colorScheme.onSurface)
                            Text(description, style = JarvisType.bodyMeta,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Spacer(Modifier.height(JarvisSpacing.space5))
                    Text("让想法，\n开始行动。", style = JarvisType.titleScreen,
                        color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(JarvisSpacing.space3))
                    Text("交给 Jarvis，逐步完成。", style = JarvisType.bodyMeta,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                    }
                    }
                }
            } else {
                LazyColumn(state = listState,
                    modifier = Modifier.weight(1f).padding(horizontal = JarvisSpacing.pageHorizontal),
                    verticalArrangement = Arrangement.spacedBy(JarvisSpacing.cardGap + 4.dp),
                    contentPadding = PaddingValues(vertical = JarvisSpacing.space4)) {
                    itemsIndexed(state.messages, key = { _, message -> message.id }) { index, message ->
                        MistMessageCard(message, state, cb)
                        if (index != state.messages.lastIndex) MistHazeDivider()
                    }
                }
            }
            Column(Modifier.jarvisScreenPadding(),
                verticalArrangement = Arrangement.spacedBy(JarvisSpacing.space4)) {
                if (state.editingLatest) {
                    NoticeLine("正在修改上一条；发送后才会替换原对话轮次。", tone = NoticeTone.SUCCESS)
                }
                if (state.speechNotice.isNotBlank()) NoticeLine(state.speechNotice)
                if (state.voiceListening) NoticeLine("正在听…")
                MistComposer(state.draft, state.editingLatest, state.sending, cb)
                // 等待态：进出场 180~240ms 淡入淡出 + 6px 位移（规范上限），并挂一枚灰粉呼吸光点。
                AnimatedVisibility(
                    visible = state.sending,
                    enter = fadeIn(tween(200)) + slideInVertically(tween(220)) { 6 },
                    exit = fadeOut(tween(180)) + slideOutVertically(tween(180)) { 6 }
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(JarvisSpacing.space3)) {
                        MistBreathingDot(palette.glow)
                        JarvisLoading(if (state.streaming) "正在接收回复…" else "正在请求模型…")
                    }
                }
            }
            MistBottomBar(ctx.shell)
        }
    }

    @Composable
    override fun TasksScreen(ctx: TasksUiContext) {
        val state = ctx.state
        val cb = ctx.callbacks
        val editing = state.rules.firstOrNull { it.id == state.editingRuleId }
        val kinds = state.ruleDraftKindOptions
        val isPixiv = state.ruleDraftKindKey.contains("PIXIV")
        MistPage(palette.glow, palette.tertiary) {
            MistHeader("自动化",
                subtitle = "管理触发规则与执行记录",
                shell = ctx.shell,
                actions = {
                    JarvisIconAction(Icons.Default.Refresh, "刷新自动化", cb.onRefresh)
                    JarvisIconAction(Icons.Default.Add, "新建规则", cb.onCreateRuleStart)
                })
            // 将准备状态压成可扫描的两行；缺失权限时给出带文字的操作入口。
            val leftBody: @Composable ColumnScope.() -> Unit = {
                MistSectionCard(modifier = Modifier.fillMaxWidth(),
                    contentPadding = JarvisSpacing.cardPadding) {
                    Text("运行准备", style = JarvisType.titleItem,
                        color = MaterialTheme.colorScheme.onSurface)
                    Spacer(Modifier.height(JarvisSpacing.space3))
                    MistStatusPills(
                        listOf(
                            "通知" to state.notificationAccess,
                            "无障碍" to state.accessibilityGranted,
                            "运行时" to state.runtimeReady
                        ),
                        okColor = palette.glow
                    )
                    if (!state.notificationAccess || !state.accessibilityGranted) {
                        Row(Modifier.fillMaxWidth().padding(top = JarvisSpacing.space3),
                            horizontalArrangement = Arrangement.spacedBy(JarvisSpacing.space3)) {
                            if (!state.notificationAccess) TextButton(onClick = cb.onRequestNotificationAccess) {
                                Icon(Icons.Default.Notifications, null, Modifier.size(JarvisSize.toolbarIcon))
                                Spacer(Modifier.width(JarvisSpacing.space2))
                                Text("授权通知")
                            }
                            if (!state.accessibilityGranted) TextButton(onClick = cb.onRequestAccessibility) {
                                Icon(Icons.Default.Accessibility, null, Modifier.size(JarvisSize.toolbarIcon))
                                Spacer(Modifier.width(JarvisSpacing.space2))
                                Text("开启无障碍")
                            }
                        }
                    }
                    if (!state.runtimeReady) NoticeLine("运行时未就绪，规则暂不能执行。", tone = NoticeTone.ERROR)
                    if (state.notice.isNotBlank()) NoticeLine(state.notice)
                }
                if (state.rules.isEmpty() && !state.creatingRule) {
                    MistSectionCard(modifier = Modifier.fillMaxWidth(),
                        contentPadding = JarvisSpacing.cardPadding) {
                        Text("还没有自动化", style = JarvisType.titleBlock,
                            color = MaterialTheme.colorScheme.onSurface)
                        Spacer(Modifier.height(JarvisSpacing.space2))
                        Text("创建后默认暂停，确认规则后再启用。",
                            style = JarvisType.bodyMeta,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(JarvisSpacing.space4))
                        Box(Modifier.fillMaxWidth().aspectRatio(1536f / 640f).clip(JarvisShapes.md)) {
                            Image(
                                painter = painterResource(R.drawable.theme_mist_night_task_wide),
                                contentDescription = "自动化页面的二次元人物插画",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                            // 冷雾统一：叠一层主题雾光 + 底部渐隐到卡面，压掉写实厚涂的割裂感，
                            // 图不再是"贴上去的照片"，而是从雾里浮出来的一块。
                            Box(Modifier.fillMaxSize().background(
                                Brush.verticalGradient(
                                    0.0f to palette.glow.copy(alpha = 0.14f),
                                    0.45f to Color.Transparent,
                                    1.0f to MaterialTheme.colorScheme.surface.copy(alpha = 0.62f)
                                )
                            ))
                        }
                        Spacer(Modifier.height(JarvisSpacing.space3))
                        Text("也可以在对话中描述触发条件，Jarvis 会先生成一条暂停的规则。",
                            modifier = Modifier.fillMaxWidth().padding(end = 72.dp),
                            style = JarvisType.bodyMeta,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(JarvisSpacing.space4))
                        Button(onClick = cb.onCreateRuleStart) {
                            Icon(Icons.Default.Add, null, Modifier.size(JarvisSize.toolbarIcon))
                            Spacer(Modifier.width(JarvisSpacing.space2))
                            Text("新建规则")
                        }
                    }
                }
                // 新建草案表单：画师字段只在 Pixiv 类型时出现，校验失败回填 ruleDraftError。
                if (state.creatingRule) {
                    MistCard("新建规则", "先选类型，再写触发要求；创建后默认暂停，回到列表里启用。") {
                        MistField(MistFieldSpec("规则标题", state.ruleDraftTitle,
                            cb.onCreateRuleTitleChange, placeholder = "例如：B 站回复我"))
                        if (kinds.isNotEmpty()) {
                            Text("规则类型", style = JarvisType.titleItem,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            MistChipRow(kinds.map { it.label },
                                kinds.indexOfFirst { it.key == state.ruleDraftKindKey },
                                { index -> cb.onCreateRuleKindChange(kinds[index.coerceIn(0, kinds.lastIndex)].key) })
                        }
                        MistField(MistFieldSpec(
                            "触发要求（例如：当有人在哔哩哔哩回复我，就立刻回复他）",
                            state.ruleDraftPrompt, cb.onCreateRulePromptChange, 3))
                        if (isPixiv) {
                            MistField(MistFieldSpec(
                                "Pixiv 画师名称或用户 ID（可留空）",
                                state.ruleDraftArtist, cb.onCreateRuleArtistChange))
                        }
                        if (state.ruleDraftError.isNotBlank()) {
                            NoticeLine(state.ruleDraftError, tone = NoticeTone.ERROR)
                        }
                        JarvisIconRow(Modifier.heightIn(min = JarvisSize.denseRowHeight)) {
                            JarvisIconAction(Icons.Default.Check, "创建规则",
                                onClick = { cb.onCreateRuleSubmit() },
                                enabled = state.ruleDraftTitle.isNotBlank(),
                                tone = JarvisActionTone.ACCENT)
                            JarvisIconAction(Icons.Default.Close, "取消新建", cb.onCreateRuleCancel)
                        }
                    }
                }
                state.rules.forEach { rule ->
                    MistCard(rule.title, rule.kindLabel) {
                        SettingSwitchRow(
                            title = if (rule.enabled) "已启用 · 等待目标应用通知" else "已暂停 · 不会自动操作",
                            checked = rule.enabled,
                            onCheckedChange = { enabled -> cb.onToggleRule(rule.id, enabled) })
                        rule.readiness?.let { NoticeLine("启用前：" + it, tone = NoticeTone.ERROR) }
                        if (rule.lastResult.isNotBlank()) NoticeLine("最近结果：" + rule.lastResult)
                        MistHazeDivider()
                        JarvisIconRow(Modifier.heightIn(min = JarvisSize.denseRowHeight)) {
                            JarvisIconAction(Icons.Default.Settings, "配置这条规则",
                                onClick = { cb.onConfigureRule(rule.id) })
                            JarvisIconAction(Icons.Default.Delete, "删除这条规则",
                                onClick = { cb.onDeleteRule(rule.id) }, tone = JarvisActionTone.DANGER)
                        }
                    }
                }
                if (editing != null) {
                    MistCard("配置自动化", editing.title) {
                        NoticeLine("原始要求：" + editing.sourcePrompt)
                        if (editing.kindKey == "PIXIV_NEW_WORK") {
                            MistField(MistFieldSpec(
                                "Pixiv 画师名称或用户 ID", state.artistDraft, cb.onArtistDraftChange))
                        }
                        if (editing.kindKey == "BILIBILI_REPLY") {
                            MistField(MistFieldSpec(
                                "回复风格要求", state.replyDraft, cb.onReplyDraftChange, 2))
                        }
                        NoticeLine("启用前还需要目标应用通知访问和 Jarvis 无障碍服务。")
                        JarvisIconRow(Modifier.heightIn(min = JarvisSize.denseRowHeight)) {
                            JarvisIconAction(Icons.Default.Check, "保存配置", tone = JarvisActionTone.ACCENT,
                                onClick = { cb.onSaveRuleConfig(editing.id, state.artistDraft, state.replyDraft) })
                            JarvisIconAction(Icons.Default.Close, "取消配置", { cb.onCancelRuleConfig() })
                        }
                    }
                }
                if (state.recentEvents.isNotEmpty()) {
                    SectionHeader("最近执行")
                    state.recentEvents.take(6).forEach { event ->
                        NoticeLine(
                            text = (if (event.ok) "✓ " else "! ") + event.title + " · " + event.message,
                            tone = if (event.ok) NoticeTone.SUCCESS else NoticeTone.ERROR)
                    }
                }
                Spacer(Modifier.height(JarvisSpacing.space5))
            }
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = JarvisSpacing.pageHorizontal)
                .padding(bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(JarvisSpacing.space5)) {
                leftBody()
            }
            MistBottomBar(ctx.shell)
        }
    }

    @Composable
    override fun WorkspaceScreen(ctx: WorkspaceUiContext) {
        val state = ctx.state
        val cb = ctx.callbacks
        var editing by remember { mutableStateOf<WorkspaceProfile?>(null) }
        var renamingId by remember { mutableStateOf<String?>(null) }
        var renameDraft by remember { mutableStateOf("") }
        var movingId by remember { mutableStateOf<String?>(null) }
        var openFile by remember { mutableStateOf<String?>(null) }
        val current = state.workspaces.firstOrNull { it.name == state.selectedWorkspace }
        val dirLabel = current?.dirLabel.orEmpty().ifBlank { "未绑定" }
        val hasDir = current?.hasDirectory == true
        val conversations = state.conversations.filter { it.workspace == state.selectedWorkspace }
        MistPage(palette.glow, palette.tertiary) {
            MistHeader("工作区",
                subtitle = "为每个工作区选择共同设定，或单独编辑人格与世界书。",
                shell = ctx.shell)
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())
                .padding(horizontal = JarvisSpacing.pageHorizontal),
                verticalArrangement = Arrangement.spacedBy(JarvisSpacing.space5)) {
                MistCard("归档",
                    "已归档工作区 " + state.archivedWorkspaces.size + " 个 · 已归档对话 " +
                        state.archivedConversationIds.size + " 条") {
                    SettingSwitchRow("显示已归档", state.showArchived, cb.onToggleShowArchived,
                        subtitle = if (state.showArchived) {
                            "列表里同时显示归档项，随时可以还原。"
                        } else {
                            "列表只显示未归档项；归档不删数据，随时可以还原。"
                        })
                    if (state.archivedWorkspaces.isNotEmpty()) {
                        MistHazeDivider()
                        state.archivedWorkspaces.forEach { profile ->
                            ListRow(title = profile.name,
                                subtitle = "已归档 · 档案与对话都还在",
                                trailing = ({
                                    JarvisIconAction(Icons.Default.Unarchive, "还原 " + profile.name,
                                        onClick = { cb.onUnarchive(profile.name) })
                                }))
                        }
                    }
                }
                state.workspaces.forEach { profile ->
                    val count = state.conversationCountByWorkspace[profile.name] ?: 0
                    val persona = if (profile.useGlobalPersona) "共同人格与世界书" else "自定义人格与世界书"
                    MistCard(profile.name, persona + " · " + count + " 个会话") {
                        if (profile.name == state.selectedWorkspace || profile.archived) {
                            JarvisIconRow(Modifier.heightIn(min = JarvisSize.denseRowHeight)) {
                                if (profile.name == state.selectedWorkspace) {
                                    JarvisGlyphLabel(Icons.Default.CheckCircle, "当前",
                                        tone = JarvisActionTone.ACCENT)
                                }
                                if (profile.archived) {
                                    JarvisGlyphLabel(Icons.Default.Archive, "已归档")
                                }
                            }
                        }
                        JarvisIconRow(Modifier.fillMaxWidth().heightIn(min = JarvisSize.denseRowHeight)) {
                            JarvisIconAction(Icons.Default.Login, "进入 " + profile.name,
                                onClick = { cb.onSelect(profile.name) }, tone = JarvisActionTone.ACCENT)
                            JarvisIconAction(Icons.Default.Edit, "编辑 " + profile.name,
                                onClick = { editing = profile })
                            if (profile.archived) {
                                JarvisIconAction(Icons.Default.Unarchive, "还原 " + profile.name,
                                    onClick = { cb.onUnarchive(profile.name) })
                            } else if (profile.name != WorkspaceProfile.DEFAULT_NAME) {
                                JarvisIconAction(Icons.Default.Archive, "归档 " + profile.name,
                                    onClick = { cb.onArchive(profile.name) })
                            }
                            JarvisIconAction(Icons.Default.Delete, "删除 " + profile.name,
                                onClick = { cb.onDelete(profile.name) }, tone = JarvisActionTone.DANGER)
                        }
                    }
                }
                // 目录绑定 + 只读文件清单：排在当前工作区下面，避免每个工作区各挂一份长清单。
                MistCard("目录文件", "当前目录：" + dirLabel) {
                    JarvisIconRow(Modifier.fillMaxWidth().heightIn(min = JarvisSize.denseRowHeight)) {
                        JarvisIconAction(
                            icon = if (hasDir) Icons.Default.FolderOpen else Icons.Default.CreateNewFolder,
                            contentDescription = if (hasDir) "更换目录" else "绑定目录",
                            onClick = { cb.onPickDirectory(state.selectedWorkspace) })
                        if (hasDir) {
                            JarvisIconAction(Icons.Default.LinkOff, "解绑目录",
                                onClick = { cb.onClearDirectory(state.selectedWorkspace) })
                        }
                    }
                    if (hasDir && !state.dirReady) {
                        NoticeLine("目录读取权限已失效，请重新绑定目录。", tone = NoticeTone.ERROR)
                    }
                    if (state.filesLoading) JarvisLoading("正在读取目录")
                    if (state.filesNotice.isNotBlank()) NoticeLine(state.filesNotice)
                    if (state.files.isEmpty() && !state.filesLoading) {
                        NoticeLine("这个目录还没有可显示的条目；清单只读，最多 200 条。")
                    }
                    state.files.forEach { file ->
                        val expanded = openFile == file.name
                        MistFileRow(file, expanded) {
                            openFile = if (expanded) null else file.name
                        }
                    }
                }
                MistCard("对话", "「" + state.selectedWorkspace + "」下 " + conversations.size +
                    " 条；改名、移动、归档、删除都在这里。") {
                    if (conversations.isEmpty()) NoticeLine("这个工作区还没有对话。")
                    conversations.take(20).forEach { session ->
                        val archived = session.isArchived
                        ListRow(title = session.title,
                            subtitle = session.messages.size.toString() + " 条消息" +
                                (if (archived) " · 已归档" else ""),
                            trailing = if (archived) ({
                                JarvisGlyphLabel(Icons.Default.Archive, "已归档")
                            }) else null)
                        JarvisIconRow(Modifier.fillMaxWidth().heightIn(min = JarvisSize.denseRowHeight)) {
                            JarvisIconAction(Icons.Default.DriveFileRenameOutline, "给这条对话改名",
                                onClick = {
                                    renamingId = if (renamingId == session.id) null else session.id
                                    renameDraft = session.title
                                })
                            JarvisIconAction(Icons.Default.DriveFileMove, "把这条对话移动到别的工作区",
                                onClick = { movingId = if (movingId == session.id) null else session.id })
                            if (archived) {
                                JarvisIconAction(Icons.Default.Unarchive, "还原这条对话",
                                    onClick = { cb.onUnarchiveConversation(session.id) })
                            } else {
                                JarvisIconAction(Icons.Default.Archive, "归档这条对话",
                                    onClick = { cb.onArchiveConversation(session.id) })
                            }
                            JarvisIconAction(Icons.Default.Delete, "删除这条对话",
                                onClick = { cb.onDeleteConversation(session.id) },
                                tone = JarvisActionTone.DANGER)
                        }
                        if (renamingId == session.id) {
                            MistField(MistFieldSpec("新标题", renameDraft, { renameDraft = it }))
                            JarvisIconRow(Modifier.fillMaxWidth().heightIn(min = JarvisSize.denseRowHeight)) {
                                JarvisIconAction(Icons.Default.Check, "保存标题",
                                    onClick = {
                                        cb.onRenameConversation(session.id, renameDraft.trim())
                                        renamingId = null
                                    },
                                    enabled = renameDraft.isNotBlank(),
                                    tone = JarvisActionTone.ACCENT)
                                JarvisIconAction(Icons.Default.Close, "取消改名",
                                    onClick = { renamingId = null })
                            }
                        }
                        if (movingId == session.id) {
                            val targets = state.workspaces.map { it.name }
                                .filter { it != session.workspace }
                            if (targets.isEmpty()) {
                                NoticeLine("没有别的工作区可以移动。")
                            } else {
                                Text("移动到", style = JarvisType.titleItem,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                MistChipRow(targets, -1, { index ->
                                    cb.onMoveConversation(session.id, targets[index])
                                    movingId = null
                                })
                            }
                        }
                        JarvisDivider(Modifier.padding(vertical = 3.dp))
                    }
                }
                MistWorkspaceForm(artwork, editing, state, cb) { editing = null }
                Spacer(Modifier.height(JarvisSpacing.space5))
            }
            MistBottomBar(ctx.shell)
        }
    }

    @Composable
    @OptIn(ExperimentalLayoutApi::class)
    override fun SettingsScreen(ctx: SettingsUiContext) {
        val state = ctx.state
        val cb = ctx.callbacks
        var pluginDraft by remember { mutableStateOf("") }
        val efforts = state.reasoningEfforts.ifEmpty { defaultEfforts }
        MistPage(palette.glow, palette.tertiary) {
            MistHeader("设置",
                subtitle = state.versionName.ifBlank { "模型、权限与设备连接" },
                shell = ctx.shell)
            LazyColumn(Modifier.weight(1f)
                .padding(horizontal = JarvisSpacing.pageHorizontal),
                verticalArrangement = Arrangement.spacedBy(JarvisSpacing.space5),
                // 底部避让：末节卡原本被胶囊底栏压住，末段文字（"墙形法律"）从栏缝里漏出来。
                contentPadding = PaddingValues(bottom = 96.dp)) {
                item(key = "appearance") {
                    Column(verticalArrangement = Arrangement.spacedBy(JarvisSpacing.space5)) {
                        SectionHeader("显示")
                        MistSectionCard(modifier = Modifier.fillMaxWidth(),
                    contentPadding = JarvisSpacing.space4) {
                    ListRow(title = "主题", subtitle = "雾夜缠影 · 唯一可选")
                    JarvisDivider(Modifier.padding(vertical = 3.dp))
                    // 明暗偏好：三档直接给三枚图标（跟随/浅/深），当前档用主色，交互与 SakuraNight 一致。
                    val modeIndex = mistModes.indexOf(state.modeOverride).coerceAtLeast(0)
                    MistSliderRow(
                        title = "明暗",
                        valueText = mistModeShort.getOrElse(modeIndex) { "" },
                        steps = mistModes.size,
                        index = modeIndex,
                        onChange = { cb.onModeOverrideChange(mistModes[it]) }
                    ) { i ->
                        // 演示：走到哪档就显示那档的图标（跟随/浅色/深色）。
                        Icon(mistModeGlyphs[i].first, null, Modifier.size(22.dp),
                            tint = MaterialTheme.colorScheme.primary)
                    }
                    JarvisDivider(Modifier.padding(vertical = 3.dp))
                    ListRow(title = "版本",
                        subtitle = state.versionName.ifBlank { state.bootstrapReport.runtimeVersion },
                        trailing = {
                            // 状态改成纯文字：一个孤立的小图标读不出含义，还得猜。
                            Text(
                                runtimeLabel(state.bootstrapReport.state),
                                style = JarvisType.bodyMeta,
                                color = when (runtimeActionTone(state.bootstrapReport.state)) {
                                    JarvisActionTone.DANGER -> MaterialTheme.colorScheme.error
                                    JarvisActionTone.ACCENT -> MaterialTheme.colorScheme.primary
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        })
                }
                    }
                }
                item(key = "behavior_controls") {
                    Column(verticalArrangement = Arrangement.spacedBy(JarvisSpacing.space5)) {
                        SectionHeader("行为")
                        MistSectionCard(modifier = Modifier.fillMaxWidth(),
                    contentPadding = JarvisSpacing.space4) {
                    SettingSwitchRow("限制模式", state.restrictionMode, cb.onRestrictionChange,
                        subtitle = "默认开启，控制高风险内容和动作")
                    JarvisDivider(Modifier.padding(vertical = 3.dp))
                    SettingSwitchRow("启用命令通道", state.commandChannelEnabled, cb.onCommandChange,
                        subtitle = "指定会话可发送 /claw 命令，其余消息走普通人格")
                    JarvisDivider(Modifier.padding(vertical = 3.dp))
                    SettingSwitchRow("深度思考", state.deepThinkingEnabled, cb.onDeepThinkingChange,
                        subtitle = "开启后由下方档位控制")
                    val effortIndex = efforts.indexOf(state.reasoningEffort).coerceAtLeast(0)
                    MistSliderRow(
                        title = "档位",
                        valueText = efforts.getOrElse(effortIndex) { "" },
                        steps = efforts.size,
                        index = effortIndex,
                        onChange = { cb.onReasoningEffortChange(efforts[it]) }
                    ) { MistStepDots(efforts.size, it) }
                }
                    }
                }
                item(key = "model_settings") {
                    Column(verticalArrangement = Arrangement.spacedBy(JarvisSpacing.space5)) {
                        SectionHeader("模型连接")
                        MistSectionCard(modifier = Modifier.fillMaxWidth(),
                            contentPadding = JarvisSpacing.space4) {
                    MistField(MistFieldSpec("模型 Base URL", state.modelBaseUrl, cb.onModelBaseUrlChange))
                    MistField(MistFieldSpec("模型名", state.modelName, cb.onModelNameChange))
                    MistField(MistFieldSpec("模型 API Key", state.modelApiKey, cb.onModelApiKeyChange, secret = true))
                    MistField(MistFieldSpec("命令前缀", state.commandPrefix, cb.onPrefixChange))
                    MistField(MistFieldSpec("模型回退链（每行一个，可选）", state.modelChain,
                        cb.onModelChainChange, 3))
                    MistField(MistFieldSpec("深度思考模型（可选）", state.deepThinkingModel,
                        cb.onDeepThinkingModelChange))
                    MistField(MistFieldSpec("识图 Base URL", state.visionBaseUrl, cb.onVisionBaseUrlChange))
                    MistField(MistFieldSpec("识图模型名", state.visionModel, cb.onVisionModelChange))
                    MistField(MistFieldSpec("识图 API Key", state.visionApiKey, cb.onVisionApiKeyChange, secret = true))
                    MistField(MistFieldSpec("全局提示词", state.mentorPrompt, cb.onMentorPromptChange, 3))
                    MistField(MistFieldSpec("全局世界书", state.worldBook, cb.onWorldBookChange, 3))
                    if (state.importNotice.isNotBlank()) NoticeLine(state.importNotice, tone = NoticeTone.SUCCESS)
                    if (state.exportNotice.isNotBlank()) NoticeLine(state.exportNotice)
                        MistActionFlow {
                            MistLabeledAction(Icons.Default.FileDownload, "导入数据",
                                { cb.onImportAiClassroom() })
                            MistLabeledAction(Icons.Default.FileUpload, "导出数据",
                                { cb.onExportAiClassroom() })
                        }
                    if (state.applyNotice.isNotBlank()) {
                        NoticeLine(state.applyNotice,
                            tone = if (state.applyFailed) NoticeTone.ERROR else NoticeTone.SUCCESS)
                    }
                    MistActionFlow {
                        if (state.saving) JarvisLoading("应用中…")
                        MistLabeledAction(Icons.Default.Save, "保存生效",
                            { cb.onApply() }, JarvisActionTone.ACCENT)
                        MistLabeledAction(Icons.Default.CheckCircle, "验证模型",
                            { cb.onApplyAndVerify() })
                    }
                        }
                    }
                }
                item(key = "safety") {
                    Column(verticalArrangement = Arrangement.spacedBy(JarvisSpacing.space5)) {
                        SectionHeader("安全")
                        MistSectionCard(modifier = Modifier.fillMaxWidth(),
                    contentPadding = JarvisSpacing.space4) {
                    state.rootModes.forEach { mode ->
                        val current = mode.key == state.rootModeKey
                        ListRow(title = mode.label,
                            subtitle = if (current) "当前：" + mode.label else "完全模式会在启用前显示三秒警告",
                            trailing = if (current) null else ({
                                JarvisGlyphLabel(Icons.Default.ChevronRight, "切换")
                            }),
                            onClick = { cb.onRootModeRequest(mode) })
                        JarvisDivider(Modifier.padding(vertical = 3.dp))
                    }
                    val report = state.bootstrapReport
                    ListRow(title = "root / Bridge Token",
                        subtitle = (if (report.rootAvailable) "已检测到" else "未检测到") + " · " +
                            (if (report.bridgeTokenReady) "已生成" else "缺失"))
                    ListRow(title = "插件目录", subtitle = report.pluginDirectory)
                    if (state.runtimeMessage.isNotBlank()) NoticeLine(state.runtimeMessage)
                    MistActionFlow {
                        MistLabeledAction(Icons.Default.PlayArrow, "启动服务",
                            { cb.onStartRuntime() }, JarvisActionTone.ACCENT)
                        MistLabeledAction(Icons.Default.Stop, "停止服务",
                            { cb.onStopRuntime() })
                        MistLabeledAction(Icons.Default.Refresh, "重新检查",
                            { cb.onRefreshRuntime() })
                    }
                    JarvisDivider(Modifier.padding(vertical = 3.dp))
                    val overlay = if (state.overlayGranted) "已授权" else "未授权"
                    val a11y = if (state.accessibilityGranted) "已启用" else "未启用"
                    NoticeLine("悬浮窗：" + overlay + " · 无障碍：" + a11y)
                    MistActionFlow {
                        MistLabeledAction(Icons.Default.PictureInPicture, "悬浮窗权限",
                            { cb.onOverlayPermissionRequest() })
                        MistLabeledAction(Icons.Default.Accessibility, "无障碍设置",
                            { cb.onAccessibilitySettingsOpen() })
                    }
                    SettingSwitchRow("打开 Jarvis 时自动连接", state.accessibilityAutoConnect,
                        cb.onAccessibilityAutoConnectChange, subtitle = "需要 root 完全模式；关闭不会撤销已有授权")
                }
                    }
                }
                item(key = "floating") {
                    Column(verticalArrangement = Arrangement.spacedBy(JarvisSpacing.space5)) {
                        SectionHeader("浮窗与手势")
                // 卡片A「头像边长」：横排尺寸卡；值与标签沿用现网 avatarSizeChoices，选中＝primary 描边＋右上对勾。
                // 「头像边长」已删除：与下方「悬浮球边长」是同一个值，摆两份只是重复。
                // 卡片B「浮球功能」：现网浮球开关（自安全分节搬入，键与语义零变化）+ 浮窗行为控件原样保留。
                MistSectionCard(modifier = Modifier.fillMaxWidth(),
                    contentPadding = JarvisSpacing.space4) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(40.dp).clip(JarvisShapes.sm)
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                            contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.PictureInPicture, null,
                                Modifier.size(JarvisSize.toolbarIcon),
                                tint = MaterialTheme.colorScheme.primary)
                        }
                        Spacer(Modifier.width(JarvisSpacing.space3))
                        SettingSwitchRow("启用悬浮球", state.floatingEnabled, cb.onFloatingEnabledChange,
                            subtitle = "语音任务识别后会直接交给 Jarvis 执行",
                            modifier = Modifier.weight(1f))
                    }
                    JarvisDivider(Modifier.padding(vertical = 3.dp))
                    MistSliderRow(
                        title = "悬浮球边长",
                        valueText = state.floatingSizeDp.toString() + "dp",
                        steps = state.avatarSizeChoices.size,
                        index = state.avatarSizeChoices.indexOf(state.floatingSizeDp).coerceAtLeast(0),
                        onChange = { cb.onFloatingSizeChange(state.avatarSizeChoices[it]) }
                    ) { i ->
                        Box(
                            Modifier.size(state.avatarSizeChoices[i].dp).clip(JarvisShapes.pill)
                                .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.75f))
                                .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f),
                                    JarvisShapes.pill)
                        )
                    }
                    if (state.floatingShapes.isNotEmpty()) {
                        JarvisDivider(Modifier.padding(vertical = 3.dp))
                        val shapeIndex =
                            state.floatingShapes.indexOfFirst { it.key == state.floatingShapeKey }
                                .coerceAtLeast(0)
                        MistChoiceRow(
                            title = "悬浮球形状",
                            valueText = state.floatingShapes.getOrNull(shapeIndex)?.label ?: "",
                            options = state.floatingShapes.map { it.label },
                            selectedIndex = shapeIndex,
                            onSelect = { cb.onFloatingShapeChange(state.floatingShapes[it].key) }
                        )
                    }
                    JarvisDivider(Modifier.padding(vertical = 3.dp))
                    MistSliderRow(
                        title = "双击/三击暂时隐藏",
                        valueText = state.avatarHideSeconds.toString() + "秒",
                        steps = state.hideSecondChoices.size,
                        index = state.hideSecondChoices.indexOf(state.avatarHideSeconds).coerceAtLeast(0),
                        onChange = { cb.onAvatarHideSecondsChange(state.hideSecondChoices[it]) }
                    ) { MistStepDots(state.hideSecondChoices.size, it) }
                    JarvisDivider(Modifier.padding(vertical = 3.dp))
                    if (state.gestureOptions.isNotEmpty()) {
                        val dblIndex = state.gestureOptions
                            .indexOfFirst { it.key == state.doubleGestureKey }.coerceAtLeast(0)
                        MistChoiceRow(
                            title = "双击操作",
                            valueText = state.gestureOptions.getOrNull(dblIndex)?.label ?: "",
                            options = state.gestureOptions.map { it.label },
                            selectedIndex = dblIndex,
                            onSelect = { cb.onDoubleGestureChange(state.gestureOptions[it].key) }
                        )
                    }
                    MistField(MistFieldSpec("双击时执行的任务", state.doubleTask, cb.onDoubleTaskChange))
                    state.savedAutomations.take(3).forEach { rule ->
                        ListRow(title = rule.title, subtitle = "双击选用 · " + rule.kindLabel) {
                            cb.onSelectAutomationForGesture(state.doubleGestureKey, rule.id)
                        }
                    }
                    JarvisDivider(Modifier.padding(vertical = 3.dp))
                    if (state.gestureOptions.isNotEmpty()) {
                        val triIndex = state.gestureOptions
                            .indexOfFirst { it.key == state.tripleGestureKey }.coerceAtLeast(0)
                        MistChoiceRow(
                            title = "三击操作",
                            valueText = state.gestureOptions.getOrNull(triIndex)?.label ?: "",
                            options = state.gestureOptions.map { it.label },
                            selectedIndex = triIndex,
                            onSelect = { cb.onTripleGestureChange(state.gestureOptions[it].key) }
                        )
                    }
                    MistField(MistFieldSpec("三击时执行的任务", state.tripleTask, cb.onTripleTaskChange))
                    state.savedAutomations.take(3).forEach { rule ->
                        ListRow(title = rule.title, subtitle = "三击选用 · " + rule.kindLabel) {
                            cb.onSelectAutomationForGesture(state.tripleGestureKey, rule.id)
                        }
                    }
                }
                    }
                }
                item(key = "connection") {
                    Column(verticalArrangement = Arrangement.spacedBy(JarvisSpacing.space5)) {
                        SectionHeader("连接")
                        MistSectionCard(modifier = Modifier.fillMaxWidth(),
                    contentPadding = JarvisSpacing.space4) {
                    SettingSwitchRow("启用远程网页控制台", state.serverRunning,
                        onCheckedChange = { enabled -> if (enabled) cb.onStartServer() else cb.onStopServer() },
                        subtitle = "默认关闭；只允许已配对的浏览器提交任务")
                    if (state.pairingCode.isNotBlank()) {
                        NoticeLine("一次性配对码：" + state.pairingCode, tone = NoticeTone.SUCCESS)
                        MistActionFlow {
                            MistLabeledAction(Icons.Default.ContentCopy, "复制配对码",
                                { cb.onCopyPairingCode() })
                            MistLabeledAction(Icons.Default.LinkOff, "撤销配对",
                                { cb.onRevokePairing() }, JarvisActionTone.DANGER)
                        }
                    }
                    MistActionFlow {
                        MistLabeledAction(Icons.Default.QrCode2, "生成配对码",
                            { cb.onNewPairingCode() }, JarvisActionTone.ACCENT)
                        MistLabeledAction(Icons.Default.Refresh, "刷新地址",
                            { cb.onRefreshRemoteUrls() })
                    }
                    state.remoteUrls.forEach { NoticeLine(it) }
                    SettingSwitchRow("允许远程设备调用本机能力", state.remoteDeviceControl,
                        cb.onRemoteDeviceControlChange)
                }
                    }
                }
                item(key = "maintenance") {
                    Column(verticalArrangement = Arrangement.spacedBy(JarvisSpacing.space5)) {
                        SectionHeader("维护")
                        MistSectionCard(modifier = Modifier.fillMaxWidth(),
                    contentPadding = JarvisSpacing.space4) {
                    if (state.checkingTools) {
                        JarvisLoading("正在检查工具路径")
                    } else {
                        JarvisIconAction(Icons.Default.Refresh, "重新检查工具路径",
                            onClick = { cb.onRefreshTools() })
                    }
                    NoticeLine("CMake：" + (if (state.cmakeReady) "可用" else "缺失") + " · FFmpeg：" +
                        (if (state.ffmpegReady) "可用" else "缺失"))
                    state.runtimeTools.forEach { tool ->
                        val detail = state.tools.firstOrNull { it.id == tool.name || it.label == tool.name }
                        val source = detail?.sourceLabel.orEmpty()
                        val subtitle = if (tool.installed) tool.version.ifBlank { "已安装" } else "未安装"
                        ListRow(
                            title = tool.name,
                            subtitle = if (source.isBlank() || subtitle.contains(source)) {
                                subtitle
                            } else {
                                subtitle + " · " + source
                            },
                            trailing = if (tool.installed) null else ({
                                // 单个下载箭头看不出是干什么的，换成带文字的方框。
                                MistLabeledAction(Icons.Default.Download, "安装",
                                    { cb.onInstallTool(detail?.id ?: tool.name) })
                            })
                        )
                    }
                    if (state.toolNotice.isNotBlank()) NoticeLine(state.toolNotice)
                    JarvisDivider(Modifier.padding(vertical = 3.dp))
                    ListRow(title = "社区插件", subtitle = state.plugins.size.toString() + " 个已安装",
                        trailing = {
                            if (state.pluginBusy) {
                                JarvisLoading("处理中")
                            } else {
                                MistLabeledAction(Icons.Default.Refresh, "刷新",
                                    { cb.onRefreshPlugins() })
                            }
                        })
                    state.plugins.forEach { plugin ->
                        SettingSwitchRow(title = plugin.name, checked = plugin.enabled,
                            subtitle = plugin.version + " · " + plugin.tools.size.toString() + " 个工具",
                            onCheckedChange = { enabled -> cb.onTogglePlugin(plugin.id, enabled) })
                        MistActionFlow {
                            MistLabeledAction(Icons.Default.Delete, "卸载 " + plugin.name,
                                { cb.onUninstallPlugin(plugin.id) }, JarvisActionTone.DANGER)
                        }
                    }
                    if (state.pluginNotice.isNotBlank()) NoticeLine(state.pluginNotice)
                    MistField(MistFieldSpec("粘贴插件草稿（JSON 或清单文本）", pluginDraft,
                        { pluginDraft = it }, 2))
                    MistActionFlow {
                        MistLabeledAction(
                            Icons.Default.Extension, "安装插件",
                            onClick = {
                                cb.onInstallPlugin(pluginDraft)
                                pluginDraft = ""
                            },
                            tone = JarvisActionTone.ACCENT,
                            enabled = pluginDraft.isNotBlank()
                        )
                    }
                    JarvisDivider(Modifier.padding(vertical = 3.dp))
                    ListRow(title = "操作记忆",
                        subtitle = state.memoryStatus.ifBlank { "首次成功后学习，后续优先复用" },
                        trailing = {
                            MistLabeledAction(Icons.Default.Refresh, "刷新",
                                { cb.onRefreshMemory() })
                        })
                    state.memoryEntries.forEach { entry ->
                        ListRow(title = entry.title,
                            subtitle = (if (entry.ready) "可复用" else "已失效") + " · 成功 " +
                                entry.successes.toString() + " / 失败 " + entry.failures.toString(),
                            trailing = {
                                JarvisIconAction(Icons.Default.Delete, "删除这条操作记忆",
                                    onClick = { cb.onDeleteMemoryEntry(entry.id) },
                                    tone = JarvisActionTone.DANGER)
                            })
                    }
                }
                    }
                }
                item(key = "end") { Spacer(Modifier.height(JarvisSpacing.space5)) }
            }
            MistBottomBar(ctx.shell)
        }
    }


}

@Composable
private fun MistMessageCard(
    message: ChatMessage,
    state: ChatUiContext.ChatState,
    cb: ChatUiContext.ChatCallbacks
) {
    val scheme = MaterialTheme.colorScheme
    val isUser = message.role == ChatMessageRole.USER
    val lastUserId = state.messages.lastOrNull { it.role == ChatMessageRole.USER }?.id
    JarvisCard(modifier = Modifier.fillMaxWidth(),
        contentPadding = JarvisSpacing.space4,
        containerColor = scheme.surface.copy(
            alpha = if (isUser) MistGlass.BUBBLE_ME else MistGlass.CARD
        ),
        border = BorderStroke(JarvisElevation.level1, scheme.outlineVariant.copy(alpha = 0.5f))) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(6.dp).clip(JarvisShapes.pill)
                .background(if (isUser) scheme.secondary else scheme.primary))
            Spacer(Modifier.width(JarvisSpacing.space3))
            Text(if (isUser) "你" else "Jarvis", style = JarvisType.titleItem,
                color = if (isUser) scheme.secondary else scheme.primary)
        }
        JarvisCardHeaderGap()
        Text(message.content, style = JarvisType.bodyBase, color = scheme.onSurface)
        Spacer(Modifier.height(JarvisSpacing.space3))
        Row(
            Modifier.fillMaxWidth().height(MistMessageActionIcon),
            horizontalArrangement = Arrangement.spacedBy(JarvisSpacing.space2, Alignment.End),
            verticalAlignment = Alignment.CenterVertically
        ) {
            MistMessageAction(Icons.Default.CallSplit, "从这条消息创建分支",
                onClick = { cb.onBranch(message.id) }, enabled = !state.sending)
            if (isUser && message.id == lastUserId) {
                MistMessageAction(
                    icon = if (state.editingLatest) Icons.Default.Close else Icons.Default.Edit,
                    contentDescription = if (state.editingLatest) "取消编辑" else "编辑这条消息",
                    onClick = { if (state.editingLatest) cb.onCancelEdit() else cb.onEditLatest() },
                    enabled = !state.sending && (state.editingLatest || state.canEditLatest))
            }
            if (message.id == state.messages.lastOrNull()?.id) {
                MistMessageAction(Icons.Default.Undo, "撤销上一条",
                    onClick = cb.onUndoLatest, enabled = state.canUndoLatest)
            }
        }
    }
}

/** 消息动作的图标视觉边长 24dp；触达仍是 [JarvisSize.minTouch]，靠 [requiredSize] 溢出 24dp 行带。 */
private val MistMessageActionIcon = 24.dp

/** 气泡右下角的消息动作：与 SakuraMessageAction 同一交互（24dp 图标 + 44dp 触达、无底无描边）。 */
@Composable
private fun MistMessageAction(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    enabled: Boolean = true
) {
    require(contentDescription.isNotBlank()) { "图标动作必须带 contentDescription，否则无障碍丢失语义" }
    val scheme = MaterialTheme.colorScheme
    Box(
        Modifier
            .requiredSize(JarvisSize.minTouch)
            .clip(JarvisShapes.pill)
            .clickable(role = Role.Button, enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (enabled) scheme.onSurfaceVariant else scheme.onSurface.copy(alpha = 0.38f),
            modifier = Modifier.size(MistMessageActionIcon)
        )
    }
}

/** 输入区：卡片带玻璃棱边，输入容器 surfaceContainerHigh @ 0.85 半透明，发送键 0.98 按压反馈。 */
@Composable
private fun MistComposer(
    draft: String,
    editing: Boolean,
    sending: Boolean,
    cb: ChatUiContext.ChatCallbacks
) {
    val scheme = MaterialTheme.colorScheme
    val motionOn = rememberMistMotionEnabled()
    val sendEnabled = !sending && draft.isNotBlank()
    JarvisCard(modifier = Modifier.fillMaxWidth(),
        contentPadding = JarvisSpacing.space4,
        containerColor = scheme.surface.copy(alpha = MistGlass.COMPOSER),
        border = BorderStroke(JarvisElevation.level1, scheme.outlineVariant.copy(alpha = 0.5f))) {
        Column(verticalArrangement = Arrangement.spacedBy(JarvisSpacing.space3)) {
            Box(
                Modifier.fillMaxWidth()
                    .heightIn(min = JarvisSize.rowMinHeight)
            ) {
                BasicTextField(
                    value = draft, onValueChange = cb.onDraftChange,
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = JarvisType.bodyBase.copy(color = scheme.onSurface),
                    cursorBrush = SolidColor(scheme.primary), maxLines = 4,
                    decorationBox = { inner ->
                        Box {
                            if (draft.isEmpty()) {
                                Text(
                                    text = if (editing) "修改上一条消息后重新发送…" else "给 Jarvis 发消息，或描述一个任务…",
                                    style = JarvisType.bodyBase, color = scheme.onSurfaceVariant)
                            }
                            inner()
                        }
                    }
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                JarvisIconAction(Icons.Default.Mic, "语音转文字", cb.onVoiceInput)
                Spacer(Modifier.weight(1f))
                Box(
                Modifier.size(JarvisSize.sendButton).clip(JarvisShapes.pill)
                    .background(if (sendEnabled) scheme.primary else scheme.surfaceContainerHigh)
                    .mistPressScale(motionOn)
                    .clickable(enabled = sendEnabled, role = Role.Button) { cb.onSend(draft.trim()) },
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Default.Send, "发送", modifier = Modifier.size(JarvisSize.toolbarIcon),
                    tint = if (sendEnabled) scheme.onPrimary else scheme.onSurfaceVariant)
            }
        }
    }
}
}

/**
 * 浮动 dock 底栏：离屏幕边缘悬起的一枚半透明胶囊，栏内可**横向滑动**切换页面
 * （左滑下一项、右滑上一项），也可以直接点。选中项用雾光胶囊托住，其余只留图标。
 */
@Composable
private fun MistBottomBar(shell: ShellUiContext) {
    val scheme = MaterialTheme.colorScheme
    val tabs = (if (shell.tabs.isEmpty()) ShellUiContext.DefaultTabs else shell.tabs)
        .filter { !it.opensFloating }
    // 键盘可见时取消 dock 的悬浮边距：那圈留白会变成底栏与键盘之间的一条死白。
    val imeVisible = WindowInsets.ime.asPaddingValues().calculateBottomPadding() > 0.dp
    val scope = rememberCoroutineScope()
    // 拖动位移分两路：drag 是**同步**累加的实时值（松手判定必须读它，读动画值会拿到旧的），
    // settle 只负责松手后的回弹视觉。
    var drag by remember { mutableFloatStateOf(0f) }
    val settle = remember { Animatable(0f) }
    var settling by remember { mutableStateOf(false) }
    var dockWidth by remember { mutableIntStateOf(0) }
    val currentTab by rememberUpdatedState(shell.tabIndex)
    val goTab by rememberUpdatedState<(Int) -> Unit> { shell.onNavigate(it) }
    val density = LocalDensity.current
    val gapPx = with(density) { JarvisSpacing.space2.toPx() }
    // 一格宽度：内容宽减去格间距后均分。
    val itemWidthPx = if (tabs.isEmpty() || dockWidth <= 0) 0f
    else (dockWidth - gapPx * (tabs.size - 1)) / tabs.size
    // 选中方框的位置（格单位的连续值）：拖动时跟手，松手吸附到目标格。
    val indicatorPos = if (settling) settle.value
    else currentTab - (if (itemWidthPx > 0f) drag / itemWidthPx else 0f)
    Row(
        Modifier.fillMaxWidth()
            .padding(
                start = JarvisSpacing.pageHorizontal,
                end = JarvisSpacing.pageHorizontal,
                top = JarvisSpacing.space3,
                bottom = if (imeVisible) 0.dp else JarvisSpacing.space3
            )
            // 液态玻璃：先铺一层柔和外投影让它真的浮起来，再上玻璃底与高光边。
            .shadow(
                elevation = 14.dp,
                shape = JarvisShapes.pill,
                clip = false,
                ambientColor = scheme.scrim.copy(alpha = 0.35f),
                spotColor = scheme.scrim.copy(alpha = 0.55f)
            )
            .clip(JarvisShapes.pill)
            .background(
                Brush.verticalGradient(
                    listOf(
                        scheme.surface.copy(alpha = 0.82f),
                        scheme.surface.copy(alpha = 0.55f)
                    )
                )
            )
            // 上缘一道亮线、下缘一道暗线，玻璃的「棱」才立得住。
            .border(
                1.dp,
                Brush.verticalGradient(
                    listOf(
                        scheme.onSurface.copy(alpha = 0.14f),
                        scheme.onSurface.copy(alpha = 0.04f)
                    )
                ),
                JarvisShapes.pill
            )
            // 跟手拖动的是**选中方框**，图标本身不动（用户要求：
            // 滑的是那个高亮框，不是整条 dock 平移）。
            .draggable(
                orientation = Orientation.Horizontal,
                state = rememberDraggableState { delta -> drag += delta },
                onDragStarted = { settling = false },
                onDragStopped = {
                    val slid = if (tabs.isEmpty() || itemWidthPx <= 0f) 0
                    else (drag / itemWidthPx).roundToInt().coerceIn(-1, 1)
                    val target = (currentTab - slid).coerceIn(0, tabs.lastIndex)
                    val from = indicatorPos
                    scope.launch {
                        settle.snapTo(from)
                        settling = true
                        drag = 0f
                        settle.animateTo(
                            target.toFloat(),
                            spring(dampingRatio = 0.7f, stiffness = 420f)
                        )
                        settling = false
                    }
                    if (target != currentTab) goTab(target)
                }
            )
            .padding(
                horizontal = JarvisSpacing.space2,
                vertical = if (imeVisible) 0.dp else JarvisSpacing.space2
            )
            .height(JarvisSize.bottomBarHeight)
            // 量最内层宽度：选中方框的格宽由它均分得出。
            .onSizeChanged { dockWidth = it.width },
        horizontalArrangement = Arrangement.spacedBy(JarvisSpacing.space2),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // 选中方框先画、图标后画：滑动时只有方框在动，四个图标始终待在原位。
        Box(Modifier.weight(1f).fillMaxHeight()) {
            if (itemWidthPx > 0f) {
                Box(
                    Modifier
                        .offset { IntOffset((indicatorPos * itemWidthPx).roundToInt(), 0) }
                        .width(with(density) { itemWidthPx.toDp() })
                        .fillMaxHeight()
                        .clip(JarvisShapes.pill)
                        .background(scheme.primaryContainer)
                )
            }
            Row(
                Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(JarvisSpacing.space2),
                verticalAlignment = Alignment.CenterVertically
            ) {
        tabs.forEachIndexed { index, tab ->
            val active = !tab.opensFloating && index == shell.tabIndex
            // 按下放大：液态玻璃那种弹性反馈。
            val pressSource = remember { MutableInteractionSource() }
            val pressed by pressSource.collectIsPressedAsState()
            val tabScale by animateFloatAsState(
                targetValue = if (pressed) 1.16f else 1f,
                animationSpec = spring(dampingRatio = 0.42f, stiffness = 900f),
                label = "dock-tab-scale"
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    // 图标本身不横移，只做按下/选中的弹性缩放。
                    .graphicsLayer {
                        scaleX = tabScale
                        scaleY = tabScale
                    }
                    .clip(JarvisShapes.pill)
                    .clickable(
                        interactionSource = pressSource,
                        indication = null,
                        role = Role.Tab
                    ) {
                        if (tab.opensFloating) shell.onOpenFloating() else shell.onNavigate(index)
                    }
                    .semantics {
                        role = Role.Tab
                        selected = active
                    },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(tab.icon ?: mistTabIcon(tab.key), tab.label,
                    modifier = Modifier.size(JarvisSize.toolbarIcon),
                    tint = if (active) scheme.primary else scheme.onSurfaceVariant)
                Spacer(Modifier.height(JarvisSpacing.space2))
                Box(Modifier.size(4.dp).clip(JarvisShapes.pill)
                    .background(if (active) scheme.primary else Color.Transparent))
            }
        }
            }
        }
    }
}

private fun mistTabIcon(key: String): ImageVector = when (key) {
    "chat" -> Icons.Default.Chat
    "tasks" -> Icons.Default.Bolt
    "workspace" -> Icons.Default.Folder
    "settings" -> Icons.Default.Settings
    else -> Icons.Default.OpenInNew
}

/** 目录清单的一行：只读；previewable 时整行可点展开预览文本（交互与 SakuraFileRow 一致）。 */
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
                    onClick = onToggle, tone = JarvisActionTone.ACCENT)
            }) else null,
            onClick = if (file.previewable) onToggle else null
        )
        if (expanded && file.previewText.isNotBlank()) {
            JarvisInsetCard(
                modifier = Modifier.fillMaxWidth().padding(bottom = JarvisSpacing.space3),
                contentPadding = JarvisSpacing.insetCardPadding,
                border = BorderStroke(JarvisElevation.level1, scheme.outlineVariant)
            ) {
                Text(file.previewText.take(1200), style = JarvisType.codeInline,
                    color = scheme.onSurfaceVariant)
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
    var useGlobal by remember(initial) { mutableStateOf(initial?.useGlobalPersona ?: true) }
    var persona by remember(initial) { mutableStateOf(initial?.mentorPrompt ?: "") }
    var worldBook by remember(initial) { mutableStateOf(initial?.worldBook ?: "") }
    val clean = name.trim()
    val scheme = MaterialTheme.colorScheme
    JarvisCard(modifier = Modifier.fillMaxWidth(),
        contentPadding = JarvisSpacing.space4,
        border = BorderStroke(JarvisElevation.level1, scheme.outlineVariant)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(artwork.avatar), null,
                Modifier.size(40.dp).clip(JarvisShapes.pill), contentScale = ContentScale.Crop)
            Spacer(Modifier.width(JarvisSpacing.space3))
            Text(if (initial == null) "新建工作区" else "编辑工作区",
                style = JarvisType.titleBlock, color = scheme.onSurface)
        }
        JarvisCardHeaderGap()
        MistField(MistFieldSpec("工作区名称", name, { name = it.take(60) }))
        SettingSwitchRow(
            title = "使用共同设定",
            subtitle = if (useGlobal) "此工作区会跟随设置中的全局人格与世界书。" else "使用下方自定义人格与世界书。",
            checked = useGlobal, onCheckedChange = { useGlobal = it })
        if (!useGlobal) {
            MistField(MistFieldSpec("自定义人格 / 提示词", persona.ifBlank { state.globalPersona },
                { persona = it }, 3))
            MistField(MistFieldSpec("自定义世界书", worldBook.ifBlank { state.globalWorldBook },
                { worldBook = it }, 3))
            state.personaSources.take(3).forEach { source ->
                ListRow(title = source.title, subtitle = "从其他对话粘贴 · " + source.workspace) {
                    persona = source.mentorPrompt
                    worldBook = source.worldBook
                }
            }
        }
        Spacer(Modifier.height(JarvisSpacing.rowGap))
        JarvisIconRow(Modifier.heightIn(min = JarvisSize.denseRowHeight)) {
            JarvisIconAction(Icons.Default.Check,
                contentDescription = if (initial == null) "创建并进入" else "保存工作区",
                enabled = clean.isNotEmpty(),
                tone = JarvisActionTone.ACCENT,
                onClick = {
                    cb.onSave(
                        WorkspaceProfile(
                            name = clean, useGlobalPersona = useGlobal,
                            mentorPrompt = if (useGlobal) "" else persona.trim(),
                            worldBook = if (useGlobal) "" else worldBook.trim()),
                        initial?.name)
                })
            if (initial != null) {
                JarvisIconAction(Icons.Default.Close, "取消编辑工作区", onClick = onDismiss)
            }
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

/** 运行时状态用「图标 + 2~4 字」表达，颜色由 [runtimeActionTone] 承担。 */
private fun runtimeIcon(state: RuntimeState): ImageVector = when (state) {
    RuntimeState.READY, RuntimeState.RUNNING -> Icons.Default.CheckCircle
    RuntimeState.DEGRADED -> Icons.Default.Warning
    RuntimeState.ERROR -> Icons.Default.Error
    RuntimeState.NOT_CONFIGURED -> Icons.Default.Info
}

private fun runtimeActionTone(state: RuntimeState): JarvisActionTone = when (state) {
    RuntimeState.READY, RuntimeState.RUNNING -> JarvisActionTone.ACCENT
    RuntimeState.DEGRADED, RuntimeState.ERROR -> JarvisActionTone.DANGER
    RuntimeState.NOT_CONFIGURED -> JarvisActionTone.NEUTRAL
}

/** 字节数：-1 表示提供方没给（与 0 字节区分开）。 */
private fun mistBytes(bytes: Long): String = when {
    bytes < 0L -> "大小未知"
    bytes < 1024L -> bytes.toString() + " B"
    bytes < 1024L * 1024L -> (bytes / 1024.0).let { String.format("%.1f KB", it) }
    else -> (bytes / (1024.0 * 1024.0)).let { String.format("%.1f MB", it) }
}


/**
 * 系统「减少动画」闸门：项目里没有现成的 reduce-motion 模式（grep rememberInfiniteTransition /
 * AccessibilityManager / 减少动画均无命中），这里读一次 animator_duration_scale：为 0 即系统级
 * 关闭动画，本主题全部动效退化为静止（呼吸光定格 0.72、进出场直接就位、按压不缩放）；
 * 读取失败按开启处理，不阻塞渲染。
 */
@Composable
private fun rememberMistMotionEnabled(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        try {
            Settings.Global.getFloat(
                context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f
        } catch (e: Exception) {
            true
        }
    }
}

/**
 * 进场：200ms 淡入 + 6px 上移（规范 180~240ms、位移 <= 6px、无弹跳，用线性 tween 不用弹簧）。
 * 减少动画时初始即 shown，直接就位。
 */
private fun Modifier.mistEnter(enabled: Boolean): Modifier = composed {
    var shown by remember { mutableStateOf(!enabled) }
    // 局部值不叫 alpha/rise：graphicsLayer 的接收者 GraphicsLayerScope 自带 alpha 属性，
    // 同名会遮蔽外层局部值，把进场动画变成静默空操作。
    val mistAlpha by animateFloatAsState(if (shown) 1f else 0f, tween(200), label = "mist-enter-alpha")
    val mistRise by animateFloatAsState(if (shown) 0f else 6f, tween(220), label = "mist-enter-rise")
    if (enabled) {
        LaunchedEffect(Unit) { shown = true }
    }
    graphicsLayer {
        this.alpha = mistAlpha
        this.translationY = mistRise
    }
}

/**
 * 按压：1f -> 0.98f（规范 0.98），150ms 线性收放、无弹跳；减少动画时保持 1f。
 * 只贴在本主题自绘的可点件上（发送键、底栏页签），共享组件不动。
 */
private fun Modifier.mistPressScale(enabled: Boolean): Modifier = composed {
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        if (pressed && enabled) 0.98f else 1f, tween(150), label = "mist-press-scale")
    graphicsLayer {
        scaleX = scale
        scaleY = scale
    }.pointerInput(enabled) {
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

/**
 * 灰粉呼吸光点（聊天等待态专用）：5s 一个来回（规范 4~6s），透明度 0.55 <-> 0.9（规范值）；
 * 减少动画时不开 transition，定格 0.72。8dp 圆点，灰粉 #D8B7BC 全主题面积占比 < 5%。
 */
@Composable
private fun MistBreathingDot(glow: Color) {
    val motionOn = rememberMistMotionEnabled()
    val alpha = if (motionOn) {
        val transition = rememberInfiniteTransition(label = "mist-breathe")
        transition.animateFloat(
            initialValue = 0.55f,
            targetValue = 0.9f,
            animationSpec = infiniteRepeatable(tween(5000, easing = LinearEasing), RepeatMode.Reverse),
            label = "mist-breathe-alpha"
        ).value
    } else {
        0.72f
    }
    Box(
        Modifier.size(8.dp).clip(JarvisShapes.pill)
            .background(glow.copy(alpha = alpha))
    )
}

/**
 * 页头：与 SakuraHeader 同构（标题行只放操作、副标题单独一行、同一组 actions），
 * 外加一层 tertiary（强调 #9DB8E0）0.10 -> 0 的雾夜薄雾（氛围元素 1/屏，透明度上限 10%，
 * 渐变只落在标题带、正文区不受影响），并挂 200ms 淡入进场；留白比 Sakura 宽一档（8 -> 16dp）。
 */
@Composable
private fun MistHeader(
    title: String,
    subtitle: String? = null,
    shell: ShellUiContext? = null,
    actions: (@Composable RowScope.() -> Unit)? = null
) {
    val scheme = MaterialTheme.colorScheme
    Box(Modifier.fillMaxWidth()) {
        Box(
            Modifier.fillMaxWidth().background(
                Brush.verticalGradient(
                    listOf(
                        scheme.surface.copy(alpha = MistGlass.HEADER),
                        scheme.tertiary.copy(alpha = 0.07f),
                        scheme.tertiary.copy(alpha = 0f)
                    ))
            )
        ) {
            Column(
                Modifier.fillMaxWidth()
                    .padding(horizontal = JarvisSpacing.pageHorizontal, vertical = JarvisSpacing.space4)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, style = JarvisType.titleScreen, color = scheme.onSurface,
                        modifier = Modifier.weight(1f))
                    if (actions != null) {
                        Spacer(Modifier.width(JarvisSpacing.space3))
                        JarvisIconRow(actions = actions)
                    }
                    // 悬浮球开关常驻最右：单击即时显示/隐藏；开着用雾光主色，关掉降为中性。
                    if (shell != null) {
                        Spacer(Modifier.width(JarvisSpacing.space2))
                        JarvisIconAction(
                            Icons.Default.BubbleChart,
                            if (shell.floatingVisible) "隐藏悬浮球" else "显示悬浮球",
                            onClick = shell.onFloatingToggle,
                            tone = if (shell.floatingVisible) JarvisActionTone.ACCENT
                            else JarvisActionTone.NEUTRAL
                        )
                    }
                }
                if (subtitle != null) {
                    Spacer(Modifier.height(JarvisSpacing.space3))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // 权限档位点：完全模式打告警色、个人助理打雾光主色。
                        Box(
                            Modifier.size(5.dp).clip(JarvisShapes.pill).background(
                                if (shell?.privileged == true) scheme.error else scheme.primary
                            )
                        )
                        Spacer(Modifier.width(JarvisSpacing.space2))
                        Text(subtitle, style = JarvisType.bodyMeta, color = scheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

/** chip 行：交互逻辑与 SakuraChipRow 逐行一致（含选中项滚入可视区），只换主题配色与私有命名。 */
@Composable
private fun MistChipRow(items: List<String>, selectedIndex: Int, onSelect: (Int) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val scrollState = rememberScrollState()
    val positions = remember { mutableStateMapOf<Int, Pair<Int, Int>>() }
    val edgeMargin = with(LocalDensity.current) { JarvisSpacing.space3.roundToPx() }
    LaunchedEffect(selectedIndex, items.size) {
        if (items.isEmpty()) return@LaunchedEffect
        val target = selectedIndex.coerceIn(0, items.lastIndex)
        val (start, width) = snapshotFlow { positions[target] }.first { it != null }!!
        val visibleStart = scrollState.value
        val visibleEnd = visibleStart + scrollState.viewportSize
        if (start < visibleStart || start + width > visibleEnd) {
            scrollState.animateScrollTo((start - edgeMargin).coerceIn(0, scrollState.maxValue))
        }
    }
    Row(
        Modifier.fillMaxWidth().padding(vertical = JarvisSpacing.space3).horizontalScroll(scrollState),
        horizontalArrangement = Arrangement.spacedBy(JarvisSpacing.space3),
        verticalAlignment = Alignment.CenterVertically
    ) {
        items.forEachIndexed { index, label ->
            FilterChip(
                selected = index == selectedIndex,
                onClick = { onSelect(index) },
                border = null,
                label = { Text(label, style = JarvisType.titleItem, maxLines = 1) },
                colors = FilterChipDefaults.filterChipColors(
                    containerColor = scheme.surfaceContainer,
                    labelColor = scheme.onSurfaceVariant,
                    selectedContainerColor = scheme.primaryContainer,
                    selectedLabelColor = scheme.onPrimaryContainer
                ),
                modifier = Modifier
                    .height(JarvisSize.chipHeight)
                    .onGloballyPositioned { coordinates ->
                        val next = coordinates.positionInParent().x.toInt() to coordinates.size.width
                        if (positions[index] != next) positions[index] = next
                    }
            )
        }
    }
}

/**
 * 可点选的设置行：右侧当前值 + 箭头，点一下弹出二级小菜单任选其一。
 *
 * 形状、手势这类**有限枚举**不该用滑块：滑块要一格一格摸，选项名还看不见。
 * 数值型（边长、秒数、档位）才归 [MistSliderRow]。
 */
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
    var open by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth()
                .clickable(role = Role.Button) { open = true }
                .padding(vertical = JarvisSpacing.space3),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(title, style = JarvisType.titleItem, color = scheme.onSurface,
                modifier = Modifier.weight(1f))
            Text(valueText, style = JarvisType.bodyMeta, color = scheme.primary, maxLines = 1)
            Spacer(Modifier.width(JarvisSpacing.space2))
            Icon(Icons.Default.ChevronRight, null, Modifier.size(16.dp),
                tint = scheme.onSurfaceVariant)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEachIndexed { index, label ->
                DropdownMenuItem(
                    text = { Text(label, style = JarvisType.bodyBase) },
                    onClick = { onSelect(index); open = false },
                    trailingIcon = {
                        if (index == selectedIndex) {
                            Icon(Icons.Default.Check, null, Modifier.size(16.dp),
                                tint = scheme.primary)
                        }
                    }
                )
            }
        }
    }
}

/**
 * 一体化滑块行：左侧标题 + 右侧当前值，下面直接接滑块与演示。
 *
 * 设置页原来写成「ListRow 一行 + 独立控件一行」，一行标题占满整行、中间还塞 16dp 空档，
 * 整页就是被这种两段式撑开的。合并之后一档只占一块，值也不用去下方找。
 */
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
    val safeIndex = index.coerceIn(0, steps - 1)
    Column(Modifier.fillMaxWidth().padding(vertical = JarvisSpacing.space2)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = JarvisType.titleItem, color = scheme.onSurface,
                modifier = Modifier.weight(1f))
            Text(valueText, style = JarvisType.bodyMeta, color = scheme.primary, maxLines = 1)
        }
        Slider(
            value = safeIndex.toFloat(),
            onValueChange = { onChange(it.roundToInt().coerceIn(0, steps - 1)) },
            valueRange = 0f..(steps - 1).toFloat(),
            steps = (steps - 2).coerceAtLeast(0),
            colors = SliderDefaults.colors(
                thumbColor = scheme.primary,
                activeTrackColor = scheme.primary.copy(alpha = 0.8f),
                inactiveTrackColor = scheme.outlineVariant.copy(alpha = 0.45f)
            ),
            modifier = Modifier.fillMaxWidth()
        )
        if (preview != null) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { preview(safeIndex) }
        }
    }
}

/**
 * 离散档位滑块：替掉一排 chip。拖着走比逐个点更省地方，也不必读一串文字。
 * [preview] 收到实时档位下标，用来演示当前效果（点阵、真实尺寸圆、明暗图标）。
 */
@Composable
private fun MistStepper(
    steps: Int,
    index: Int,
    onChange: (Int) -> Unit,
    preview: (@Composable (Int) -> Unit)? = null
) {
    if (steps <= 1) return
    val scheme = MaterialTheme.colorScheme
    val safeIndex = index.coerceIn(0, steps - 1)
    Column(Modifier.fillMaxWidth()) {
        Slider(
            value = safeIndex.toFloat(),
            onValueChange = { onChange(it.roundToInt().coerceIn(0, steps - 1)) },
            valueRange = 0f..(steps - 1).toFloat(),
            steps = (steps - 2).coerceAtLeast(0),
            colors = SliderDefaults.colors(
                thumbColor = scheme.primary,
                activeTrackColor = scheme.primary.copy(alpha = 0.8f),
                inactiveTrackColor = scheme.outlineVariant.copy(alpha = 0.45f)
            ),
            modifier = Modifier.fillMaxWidth()
        )
        if (preview != null) {
            Box(Modifier.fillMaxWidth().padding(top = JarvisSpacing.space2),
                contentAlignment = Alignment.Center) { preview(safeIndex) }
        }
    }
}

/** 档位点阵演示：当前档实心大点，其余小空心点——不用文字也知道走到第几档。 */
@Composable
private fun MistStepDots(count: Int, index: Int) {
    val scheme = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(JarvisSpacing.space3)) {
        repeat(count) { i ->
            Box(
                Modifier.size(if (i == index) 9.dp else 6.dp).clip(JarvisShapes.pill)
                    .background(if (i == index) scheme.primary else scheme.outline.copy(alpha = 0.45f))
            )
        }
    }
}

/** 方框动作的换行容器：一行放不下就折行，不会把标签挤成省略号。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MistActionFlow(content: @Composable FlowRowScope.() -> Unit) {
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(top = JarvisSpacing.space2),
        horizontalArrangement = Arrangement.spacedBy(JarvisSpacing.space3),
        verticalArrangement = Arrangement.spacedBy(JarvisSpacing.space3),
        content = content
    )
}

/**
 * 带文字的方框动作：图标 + 短标签装在描边方框里。
 * 纯图标按钮（扳手、人头齿轮）语义太模糊，这里统一改成能读懂的方块。
 */
@Composable
private fun MistLabeledAction(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    tone: JarvisActionTone = JarvisActionTone.NEUTRAL,
    enabled: Boolean = true
) {
    val scheme = MaterialTheme.colorScheme
    val accent = tone == JarvisActionTone.ACCENT
    Row(
        modifier = Modifier
            .clip(JarvisShapes.md)
            .background(
                if (accent) scheme.primaryContainer.copy(alpha = 0.72f)
                else scheme.surfaceContainerHigh.copy(alpha = 0.5f)
            )
            .border(
                1.dp,
                if (accent) scheme.primary.copy(alpha = 0.42f)
                else scheme.outlineVariant.copy(alpha = 0.42f),
                JarvisShapes.md
            )
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = JarvisSpacing.space4, vertical = JarvisSpacing.space2),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(JarvisSpacing.space2)
    ) {
        Icon(
            icon, null, Modifier.size(JarvisSize.toolbarIcon),
            tint = if (accent) scheme.onPrimaryContainer else scheme.onSurfaceVariant
        )
        Text(
            label, style = JarvisType.bodyMeta,
            color = if (accent) scheme.onPrimaryContainer else scheme.onSurfaceVariant
        )
    }
}

/**
 * 换行版 chip：档位这类「项多、文案短」的集合用它。MistChipRow 是横向滚动，末项会被裁出屏幕
 * 只剩半颗，视觉上像布局溢出；换行后每颗都完整可见。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MistChipFlow(items: List<String>, selectedIndex: Int, onSelect: (Int) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(top = JarvisSpacing.space3),
        horizontalArrangement = Arrangement.spacedBy(JarvisSpacing.space3),
        verticalArrangement = Arrangement.spacedBy(JarvisSpacing.space3)
    ) {
        items.forEachIndexed { index, label ->
            FilterChip(
                selected = index == selectedIndex,
                onClick = { onSelect(index) },
                border = null,
                label = { Text(label, style = JarvisType.titleItem, maxLines = 1) },
                colors = FilterChipDefaults.filterChipColors(
                    containerColor = scheme.surfaceContainer,
                    labelColor = scheme.onSurfaceVariant,
                    selectedContainerColor = scheme.primaryContainer,
                    selectedLabelColor = scheme.onPrimaryContainer
                ),
                modifier = Modifier.height(JarvisSize.chipHeight)
            )
        }
    }
}

/**
 * 运行准备状态：一行小胶囊（雾色圆点 + 名称）。就绪用主题主色点，缺失用告警色点。
 * 比原来「通知 已授权 · 无障碍 已连接 · 运行时 就绪」的长句更容易一眼扫完。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MistStatusPills(items: List<Pair<String, Boolean>>, okColor: Color) {
    val scheme = MaterialTheme.colorScheme
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(JarvisSpacing.space3),
        verticalArrangement = Arrangement.spacedBy(JarvisSpacing.space3)
    ) {
        items.forEach { (label, ok) ->
            Row(
                modifier = Modifier
                    .clip(JarvisShapes.pill)
                    .background(scheme.surfaceContainerHigh.copy(alpha = MistGlass.PILL))
                    .border(1.dp, scheme.outlineVariant.copy(alpha = 0.35f), JarvisShapes.pill)
                    .padding(horizontal = JarvisSpacing.space4, vertical = JarvisSpacing.space2),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(JarvisSpacing.space2)
            ) {
                Box(
                    Modifier.size(6.dp).clip(JarvisShapes.pill)
                        .background(if (ok) okColor else scheme.error)
                )
                Text(label, style = JarvisType.bodyMeta,
                    color = scheme.onSurfaceVariant, maxLines = 1)
            }
        }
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

/** 输入框：容器取 surfaceContainerHigh @ 0.85 透明度（半透明近似，不引入新依赖），无边框靠明度差成块。 */
@Composable
private fun MistField(spec: MistFieldSpec) {
    val scheme = MaterialTheme.colorScheme
    val container = scheme.surfaceContainerHigh.copy(alpha = MistGlass.FIELD)
    if (spec.secret) {
        JarvisSecretField(
            label = spec.label, value = spec.value, onValueChange = spec.onChange,
            labelStyle = JarvisType.titleItem, valueStyle = JarvisType.bodyBase,
            labelColor = scheme.onSurfaceVariant, valueColor = scheme.onSurface,
            containerColor = container, accentColor = scheme.primary)
        return
    }
    Column(Modifier.fillMaxWidth().padding(vertical = JarvisSpacing.space3),
        verticalArrangement = Arrangement.spacedBy(JarvisSpacing.space3)) {
        Text(spec.label, style = JarvisType.titleItem, color = scheme.onSurfaceVariant)
        BasicTextField(
            value = spec.value,
            onValueChange = spec.onChange,
            modifier = Modifier.fillMaxWidth()
                .heightIn(min = JarvisSize.rowMinHeight)
                .clip(JarvisShapes.sm)
                .background(container)
                .padding(horizontal = JarvisSpacing.space4, vertical = JarvisSpacing.space3),
            textStyle = JarvisType.bodyBase.copy(color = scheme.onSurface),
            cursorBrush = SolidColor(scheme.primary),
            minLines = spec.minLines,
            decorationBox = { inner ->
                Box {
                    if (spec.value.isEmpty() && spec.placeholder.isNotBlank()) {
                        Text(spec.placeholder, style = JarvisType.bodyBase,
                            color = scheme.onSurfaceVariant)
                    }
                    inner()
                }
            }
        )
    }
}

/** 雾点分隔：三枚圆点（中点略大），代替列表分割线，取 borderSubtle 压低视觉权重。 */
@Composable
private fun MistHazeDivider() {
    Row(Modifier.fillMaxWidth().padding(vertical = JarvisSpacing.space3),
        horizontalArrangement = Arrangement.spacedBy(JarvisSpacing.space3, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically) {
        repeat(3) { index ->
            Box(Modifier.size(if (index == 1) 6.dp else 4.dp).clip(JarvisShapes.pill)
                .background(MaterialTheme.colorScheme.outlineVariant))
        }
    }
}

/**
 * 卡片：0.90 不透明 surface（玻璃面）+ 1dp borderSubtle 内描边（JarvisElevation.level1 上限；
 * clip 后外半被裁、内露发丝即玻璃棱边，对比度 1.62/1.58 正落 ThemePalette 规定带内）。
 * 卡内边距 20dp（Sakura 16dp，宽一档）。
 */
@Composable
private fun MistCard(title: String, subtitle: String, content: @Composable ColumnScope.() -> Unit) {
    val scheme = MaterialTheme.colorScheme
    JarvisCard(modifier = Modifier.fillMaxWidth(),
        contentPadding = JarvisSpacing.space4,
        containerColor = scheme.surface.copy(alpha = MistGlass.CARD),
        border = BorderStroke(JarvisElevation.level1, scheme.outlineVariant.copy(alpha = 0.55f))) {
        Text(title, style = JarvisType.titleBlock, color = scheme.onSurface)
        Spacer(Modifier.height(JarvisSpacing.space3))
        Text(subtitle, style = JarvisType.bodyMeta, color = scheme.onSurfaceVariant)
        JarvisCardHeaderGap()
        content()
    }
}

/** 设置页分节卡：等价 Sakura 里的裸 JarvisCard 调用，只补玻璃棱边。 */
@Composable
private fun MistSectionCard(
    modifier: Modifier = Modifier,
    contentPadding: Dp = JarvisSpacing.cardPadding,
    content: @Composable ColumnScope.() -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    JarvisCard(modifier = modifier, contentPadding = contentPadding,
        containerColor = scheme.surface.copy(alpha = MistGlass.CARD),
        border = BorderStroke(JarvisElevation.level1, scheme.outlineVariant.copy(alpha = 0.55f)),
        content = content)
}


