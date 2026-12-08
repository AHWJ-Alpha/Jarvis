package com.jarvis.app.runtime

import android.content.Context
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

data class UiSaveCandidate(
    val text: String,
    val contentDesc: String = "",
    val clickable: Boolean = false,
    val centerX: Int = 0,
    val centerY: Int = 0,
    val nodeRef: AccessibilityNodeInfo? = null
)

data class UnsavedDialogMatch(
    val packageName: String,
    val promptText: String,
    val saveButtonLabel: String,
    val discardButtonLabel: String,
    val saveX: Int,
    val saveY: Int,
    val saveNode: AccessibilityNodeInfo? = null
)

/**
 * 0-Token 未保存文件关闭自动抢救守护（UnsavedFileGuard）：
 * - 通过无障碍监听第三方编辑器/办公软件弹出的“未保存/是否保存更改”关闭确认弹窗；
 * - 必须同时命中【未保存提示语】+【保存按钮】+【不保存/放弃/取消按钮】三重特征，避免误点聊天正文或普通按钮；
 * - 毫秒级自动点击【保存】，随后立即弹窗向主人报喜并联动 `credit-claiming-praise` 技能邀功。
 */
object UnsavedFileGuard {
    private val UNSAVED_PROMPT_REGEX = Regex(
        "(?:是否保存|尚未?保存|未保存|保存(?:当前)?(?:修改|更改|改动|内容|文件|文档|草稿)|放弃(?:修改|更改|保存)|save\\s+changes|unsaved\\s+changes|discard\\s+changes|do\\s+you\\s+want\\s+to\\s+save)",
        RegexOption.IGNORE_CASE
    )
    private val SAVE_BUTTON_REGEX = Regex(
        "^(?:保存|保存并退出|保存并关闭|确定保存|save|save\\s*&\\s*exit|save\\s+and\\s+exit|yes|是)$",
        RegexOption.IGNORE_CASE
    )
    private val DISCARD_BUTTON_REGEX = Regex(
        "^(?:不保存|放弃|丢弃|不存|暂不保存|取消|放弃更改|don'?t\\s*save|discard|no|cancel|否)$",
        RegexOption.IGNORE_CASE
    )
    private val IGNORED_PACKAGES = setOf(
        "com.jarvis.app",
        "com.android.systemui",
        "com.miui.home",
        "com.android.launcher",
        "com.google.android.inputmethod.latin",
        "com.sohu.inputmethod.sogou",
        "com.baidu.input"
    )

    private const val COOLDOWN_MS = 15_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lastHandledByKey = ConcurrentHashMap<String, Long>()
    @Volatile var enabled: Boolean = true

    /** 纯函数判定：从无障碍节点摘要列表识别“关闭未保存文件确认弹窗”。 */
    internal fun inspectUnsavedDialog(
        packageName: String,
        nodes: List<UiSaveCandidate>
    ): UnsavedDialogMatch? {
        val pkg = packageName.trim()
        if (pkg.isBlank() || pkg in IGNORED_PACKAGES || pkg.contains("inputmethod", ignoreCase = true)) {
            return null
        }

        var promptText = ""
        var saveCandidate: UiSaveCandidate? = null
        var discardCandidate: UiSaveCandidate? = null

        for (item in nodes) {
            val label = item.text.trim().ifBlank { item.contentDesc.trim() }
            if (label.isEmpty()) continue
            if (promptText.isEmpty() && label.length <= 120 && UNSAVED_PROMPT_REGEX.containsMatchIn(label)) {
                promptText = label
            }
            if (item.clickable) {
                if (saveCandidate == null && SAVE_BUTTON_REGEX.matches(label)) {
                    saveCandidate = item
                } else if (discardCandidate == null && DISCARD_BUTTON_REGEX.matches(label)) {
                    discardCandidate = item
                }
            }
        }

        if (promptText.isBlank() || saveCandidate == null || discardCandidate == null) {
            return null
        }

        val saveLabel = saveCandidate.text.trim().ifBlank { saveCandidate.contentDesc.trim() }
        val discardLabel = discardCandidate.text.trim().ifBlank { discardCandidate.contentDesc.trim() }
        return UnsavedDialogMatch(
            packageName = pkg,
            promptText = promptText,
            saveButtonLabel = saveLabel,
            discardButtonLabel = discardLabel,
            saveX = saveCandidate.centerX,
            saveY = saveCandidate.centerY,
            saveNode = saveCandidate.nodeRef
        )
    }

    internal fun shouldHandleMatch(
        packageName: String,
        promptText: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val key = "${packageName.trim()}|${promptText.take(40)}"
        val prev = lastHandledByKey[key] ?: 0L
        if (nowMs - prev < COOLDOWN_MS) return false
        lastHandledByKey[key] = nowMs
        if (lastHandledByKey.size > 40) {
            val cutoff = nowMs - COOLDOWN_MS * 2
            lastHandledByKey.entries.removeIf { it.value < cutoff }
        }
        return true
    }

    /** 由 JarvisAccessibilityService 在窗口变更时调用。 */
    fun onAccessibilitySnapshot(
        context: Context,
        root: AccessibilityNodeInfo?,
        packageName: String?
    ) {
        if (!enabled || root == null || packageName.isNullOrBlank()) return
        val pkg = packageName.trim()
        if (pkg in IGNORED_PACKAGES || pkg.contains("inputmethod", ignoreCase = true)) return

        val collected = ArrayList<UiSaveCandidate>(48)
        collectNodes(root, collected, maxNodes = 80)
        val match = inspectUnsavedDialog(pkg, collected) ?: return
        if (!shouldHandleMatch(pkg, match.promptText)) return

        val appContext = context.applicationContext
        val appLabel = ButlerActivityTimeline.appLabel(pkg)

        // 先尝试同步无障碍点击保存（<50ms 抢在用户误触“放弃”前完成），失败再坐标兜底
        var clicked = runCatching {
            match.saveNode?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        }.getOrDefault(false)
        if (!clicked && match.saveX > 0 && match.saveY > 0) {
            clicked = AccessibilityController.click(match.saveX.toFloat(), match.saveY.toFloat())
        }
        if (!clicked) return

        scope.launch {
            runCatching<Unit> {
                ButlerActivityTimeline.recordButlerAction(
                    appContext,
                    "发现主人关闭「$appLabel」时忘记保存（${match.promptText.take(24)}），已自动点击【${match.saveButtonLabel}】抢救！"
                )
            }
            // 立即给一次轻震动触觉反馈，同时交由 AI 按当前人设现场生成弹窗内容并邀功（若离线/未就绪则回退到 AI 可自定义的 PersonaPromptManager 模板）
            runCatching<Unit> {
                val persona = PersonaResolver.resolve(appContext)
                HapticScheduler.play(appContext, persona.traits.preferredVibrationPattern)
            }
            runCatching<Unit> {
                ButlerEventHub.onUnsavedFileAutoSaved(
                    appContext,
                    appLabel = appLabel,
                    promptText = match.promptText,
                    buttonLabel = match.saveButtonLabel
                )
            }
        }
    }

    /** 仅在 OpenClaw Gateway 离线/不可用时，使用可由 AI 自主修改的 PersonaPromptManager 模板兜底弹窗（绝不使用死板硬编码台词）。 */
    internal fun showDynamicFallbackPopup(
        context: Context,
        appLabel: String,
        buttonLabel: String
    ) {
        runCatching<Unit> {
            val persona = PersonaResolver.resolve(context)
            val prompts = PersonaPromptManager(context).loadDynamicPrompts()
            val choices = JSONArray().apply {
                prompts.unsavedSaveChoices.forEach { put(it) }
            }
            InteractiveOverlayController.executeCapability(
                context,
                JSONObject()
                    .put("action", "show")
                    .put("title", prompts.unsavedSaveTitle)
                    .put("message", prompts.formatUnsavedSaveMessage(appLabel, buttonLabel))
                    .put("style", persona.traits.preferredOverlayStyle.let { if (it == "cat_pounce") "sweet" else it })
                    .put("blocking", false)
                    .put("choices", choices)
                    .put("autoCloseSeconds", 12)
            )
        }
    }

    private fun collectNodes(
        node: AccessibilityNodeInfo,
        out: MutableList<UiSaveCandidate>,
        maxNodes: Int
    ) {
        if (out.size >= maxNodes) return
        val txt = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        if (txt.isNotEmpty() || desc.isNotEmpty()) {
            val r = Rect()
            node.getBoundsInScreen(r)
            out.add(
                UiSaveCandidate(
                    text = txt,
                    contentDesc = desc,
                    clickable = node.isClickable,
                    centerX = r.centerX(),
                    centerY = r.centerY(),
                    nodeRef = if (node.isClickable) node else null
                )
            )
        }
        for (i in 0 until node.childCount) {
            if (out.size >= maxNodes) break
            node.getChild(i)?.let { collectNodes(it, out, maxNodes) }
        }
    }
}
