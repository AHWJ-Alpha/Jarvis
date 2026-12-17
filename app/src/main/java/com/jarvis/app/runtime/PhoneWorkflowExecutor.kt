package com.jarvis.app.runtime

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Process
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 手机高频工作流执行器：
 * 1. phone.action（jarvis_phone_action）：
 *    - list_apps：搜索或列出已安装应用（含常用中文别名映射：抖音/快手/B站/微信/QQ/小红书等）。
 *    - open_app：按中文应用名、别名或包名直接拉起应用。
 *    - scroll_video：刷短视频/信息流（next/previous/like/pause_resume/open_comments，支持连刷 count 条并自动读取当前视频文字）。
 *    - send_message：在当前聊天界面或目标应用中自动定位输入框、填入消息并点击「发送/发表/回复」按钮。
 *    - reply_notification：通过通知栏 RemoteInput 免切屏秒回 QQ/微信/短信等消息，若不支持则自动打开该通知页面并发送。
 *    - clipboard：读取或写入系统剪贴板。
 * 2. plugin.manage（jarvis_plugin_manage）：
 *    - list / install_generated / install_zip / toggle / remove OpenClaw 插件并自动同步 GatewayConfig。
 */
class PhoneWorkflowExecutor(private val context: Context) {

    fun executePhoneAction(arguments: JSONObject): CapabilityResult {
        return when (val action = arguments.optString("action", "list_apps").trim().lowercase()) {
            "list_apps" -> listApps(arguments.optString("query", "").trim())
            "open_app" -> openAppByNameOrPackage(arguments.optString("app", arguments.optString("query", "")).trim())
            "scroll_video", "watch_video" -> scrollVideo(arguments)
            "send_message" -> sendMessage(arguments)
            "reply_notification" -> replyNotification(arguments)
            "qq_post_qzone" -> postQqQzone(arguments)
            "qq_add_friend" -> addQqFriend(arguments)
            "clipboard" -> handleClipboard(arguments)
            else -> CapabilityResult(false, "未知的 phone.action：$action")
        }
    }

    fun executePluginManage(arguments: JSONObject): CapabilityResult {
        val manager = CommunityPluginManager(context)
        val action = arguments.optString("action", "list").trim().lowercase()
        return when (action) {
            "list" -> {
                val plugins = JSONArray()
                manager.list().forEach { p ->
                    plugins.put(
                        JSONObject()
                            .put("id", p.id)
                            .put("name", p.name)
                            .put("version", p.version)
                            .put("description", p.description)
                            .put("tools", JSONArray(p.tools))
                            .put("enabled", p.enabled)
                            .put("source", p.source)
                    )
                }
                CapabilityResult(true, "已读取已安装的 OpenClaw 插件（共 ${plugins.length()} 个）", JSONObject().put("plugins", plugins))
            }
            "install_generated" -> {
                val id = arguments.optString("id").trim().lowercase()
                val name = arguments.optString("name").trim()
                val version = arguments.optString("version", "1.0.0").trim().ifBlank { "1.0.0" }
                val description = arguments.optString("description").trim()
                val source = arguments.optString("source").trim()
                val toolsArr = arguments.optJSONArray("tools") ?: JSONArray()
                val tools = (0 until toolsArr.length()).mapNotNull { toolsArr.optString(it)?.trim()?.takeIf { s -> s.isNotEmpty() } }
                val enableNow = arguments.optBoolean("enabled", true)
                runCatching {
                    if (manager.list().any { it.id == id } && arguments.optBoolean("overwrite", true)) {
                        manager.remove(id)
                    }
                    val installed = manager.installGenerated(
                        GeneratedOpenClawPlugin(
                            id = id,
                            name = name,
                            version = version,
                            description = description,
                            tools = tools,
                            source = source
                        )
                    )
                    if (enableNow) {
                        manager.setEnabled(installed.id, true)
                    }
                    GatewayConfig(context).synchronize()
                    installed
                }.fold(
                    onSuccess = { plugin ->
                        CapabilityResult(
                            true,
                            "已安装${if (enableNow) "并启用" else ""}插件「${plugin.name}」（id=${plugin.id}，工具=${plugin.tools.joinToString(",")}）",
                            JSONObject().put("id", plugin.id).put("name", plugin.name).put("enabled", enableNow)
                        )
                    },
                    onFailure = { error -> CapabilityResult(false, "安装生成插件失败：${error.message}") }
                )
            }
            "install_zip" -> {
                val path = arguments.optString("path").trim()
                val file = File(path)
                if (path.isBlank() || !file.isFile) {
                    return CapabilityResult(false, "插件 ZIP 文件不存在：$path")
                }
                val enableNow = arguments.optBoolean("enabled", true)
                runCatching {
                    val installed = file.inputStream().use { manager.installArchive(it) }
                    if (enableNow) manager.setEnabled(installed.id, true)
                    GatewayConfig(context).synchronize()
                    installed
                }.fold(
                    onSuccess = { plugin ->
                        CapabilityResult(
                            true,
                            "已从 ZIP 安装${if (enableNow) "并启用" else ""}插件「${plugin.name}」（id=${plugin.id}）",
                            JSONObject().put("id", plugin.id).put("name", plugin.name).put("enabled", enableNow)
                        )
                    },
                    onFailure = { error -> CapabilityResult(false, "ZIP 插件安装失败：${error.message}") }
                )
            }
            "toggle" -> {
                val id = arguments.optString("id").trim()
                val enabled = arguments.optBoolean("enabled", true)
                runCatching {
                    manager.setEnabled(id, enabled)
                    GatewayConfig(context).synchronize()
                }.fold(
                    onSuccess = { CapabilityResult(true, "插件 $id 已${if (enabled) "启用" else "停用"}并同步到 Gateway 配置") },
                    onFailure = { CapabilityResult(false, "切换插件失败：${it.message}") }
                )
            }
            "remove", "uninstall" -> {
                val id = arguments.optString("id").trim()
                runCatching {
                    manager.remove(id)
                    GatewayConfig(context).synchronize()
                }.fold(
                    onSuccess = { CapabilityResult(true, "已卸载插件 $id") },
                    onFailure = { CapabilityResult(false, "卸载插件失败：${it.message}") }
                )
            }
            else -> CapabilityResult(false, "未知的 plugin.manage action：$action")
        }
    }

    private fun listApps(query: String): CapabilityResult {
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { pm.queryIntentActivities(mainIntent, 0) }.getOrDefault(emptyList())
        val queryLower = query.lowercase()
        val aliasPkg = resolveAliasPackage(query)
        val items = resolved.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
            val label = runCatching { info.loadLabel(pm).toString().trim() }.getOrDefault(pkg)
            pkg to label
        }.distinctBy { it.first }
            .filter { (pkg, label) ->
                queryLower.isEmpty() ||
                    pkg.lowercase().contains(queryLower) ||
                    label.lowercase().contains(queryLower) ||
                    (aliasPkg != null && pkg.equals(aliasPkg, ignoreCase = true))
            }
            .sortedBy { it.second.lowercase() }
            .take(80)

        val arr = JSONArray()
        items.forEach { (pkg, label) ->
            arr.put(JSONObject().put("package", pkg).put("label", label))
        }
        return CapabilityResult(
            true,
            if (query.isBlank()) "已列出手机上可启动的 ${arr.length()} 个应用"
            else "找到 ${arr.length()} 个匹配「$query」的应用",
            JSONObject().put("apps", arr)
        )
    }

    private fun openAppByNameOrPackage(appQuery: String): CapabilityResult {
        if (appQuery.isBlank()) return CapabilityResult(false, "请提供应用名称或包名（app）")
        val targetPkg = resolveInstalledPackage(appQuery)
            ?: return CapabilityResult(false, "未在当前手机上找到匹配「$appQuery」的应用，可先用 list_apps 查看已安装应用")
        if (VirtualDisplayController.isTakingOver(targetPkg)) {
            val vdId = VirtualDisplayController.currentTakeoverDisplayId()
            return CapabilityResult(
                true,
                "「$appQuery」正在后台虚拟屏（displayId=$vdId）接管中，已拦截前台打开防止抢主屏；请直接用 jarvis_virtual_screen 在后台操作",
                JSONObject().put("package", targetPkg).put("displayId", vdId).put("blockedForeground", true)
            )
        }
        val launched = DeviceCapabilityBridge(context).execute(
            CapabilityRequest("app.launch", JSONObject().put("package", targetPkg), CapabilityRisk.MEDIUM, false)
        )
        if (!launched.ok) return launched
        Thread.sleep(900)
        val screen = AccessibilityController.inspect()
        return CapabilityResult(
            true,
            "已打开应用「$appQuery」（$targetPkg）",
            JSONObject().put("package", targetPkg).put("screen", screen)
        )
    }

    /**
     * 刷短视频与互动（上滑下一条、下滑上一条、双击点赞、暂停/播放、打开评论区）。
     */
    private fun scrollVideo(arguments: JSONObject): CapabilityResult {
        val videoAction = arguments.optString("videoAction", "next").trim().lowercase()
        val appTarget = arguments.optString("app", "").trim()
        if (appTarget.isNotBlank()) {
            val pkg = resolveInstalledPackage(appTarget)
            if (pkg != null && ForegroundAppTracker.currentPackage() != pkg) {
                openAppByNameOrPackage(pkg)
                Thread.sleep(1500)
            }
        }
        val dm = context.resources.displayMetrics
        val width = dm.widthPixels.coerceAtLeast(720)
        val height = dm.heightPixels.coerceAtLeast(1280)
        val centerX = width * 0.52f
        val fullRoot = context.getSharedPreferences("jarvis_config", Context.MODE_PRIVATE).getInt("rootMode", 1) == 2

        fun swipeScreen(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Long): Boolean {
            if (AccessibilityController.service != null) {
                val ok = AccessibilityController.swipe(
                    JSONObject().put("x", startX).put("y", startY)
                        .put("endX", endX).put("endY", endY)
                        .put("durationMs", durationMs)
                )
                if (ok) return true
            }
            if (fullRoot) {
                return runRootInput("input swipe ${startX.toInt()} ${startY.toInt()} ${endX.toInt()} ${endY.toInt()} $durationMs")
            }
            return false
        }

        fun tapScreen(x: Float, y: Float): Boolean {
            if (AccessibilityController.service != null && AccessibilityController.click(x, y)) return true
            if (fullRoot) return runRootInput("input tap ${x.toInt()} ${y.toInt()}")
            return false
        }

        return when (videoAction) {
            "next" -> {
                val count = arguments.optInt("count", 1).coerceIn(1, 10)
                val watchSeconds = arguments.optInt("watchSeconds", 2).coerceIn(1, 20)
                var succeeded = 0
                for (i in 1..count) {
                    val ok = swipeScreen(centerX, height * 0.78f, centerX, height * 0.20f, 260L)
                    if (ok) succeeded++
                    if (i < count || watchSeconds > 0) {
                        Thread.sleep(watchSeconds * 1000L)
                    }
                }
                if (arguments.optBoolean("like", false)) {
                    tapScreen(width * 0.55f, height * 0.48f)
                    Thread.sleep(90)
                    tapScreen(width * 0.55f, height * 0.48f)
                }
                val screen = AccessibilityController.inspect()
                CapabilityResult(
                    succeeded > 0,
                    if (succeeded > 0) "已上滑刷了 $succeeded 条视频（每条停留 ${watchSeconds}s）"
                    else "无法滑动屏幕，请确认已开启 Jarvis 无障碍服务或完全 root 模式",
                    JSONObject().put("scrolled", succeeded).put("screen", screen)
                )
            }
            "previous", "prev" -> {
                val ok = swipeScreen(centerX, height * 0.24f, centerX, height * 0.80f, 280L)
                Thread.sleep(800)
                CapabilityResult(ok, if (ok) "已下滑回到上一条视频" else "下滑失败", JSONObject().put("screen", AccessibilityController.inspect()))
            }
            "like" -> {
                val x = width * 0.54f
                val y = height * 0.48f
                val first = tapScreen(x, y)
                Thread.sleep(85)
                val second = tapScreen(x, y)
                CapabilityResult(first && second, if (first && second) "已在屏幕中央双击点赞视频" else "双击点赞失败")
            }
            "pause_resume" -> {
                val ok = tapScreen(centerX, height * 0.48f)
                CapabilityResult(ok, if (ok) "已点击屏幕中央暂停/继续视频播放" else "点击失败")
            }
            "open_comments" -> {
                val clickedNode = clickVisibleNodeByKeywords(listOf("评论", "comment", "热评", "条评论"))
                if (!clickedNode) {
                    tapScreen(width * 0.91f, height * 0.62f)
                }
                Thread.sleep(900)
                CapabilityResult(true, "已尝试打开当前视频评论区", JSONObject().put("screen", AccessibilityController.inspect()))
            }
            else -> CapabilityResult(false, "未知的 videoAction：$videoAction")
        }
    }

    /**
     * 在当前聊天窗口或指定应用中自动输入文字并点击「发送/发表/回复」按钮。
     */
    private fun sendMessage(arguments: JSONObject): CapabilityResult {
        val text = arguments.optString("text").trim()
        if (text.isBlank()) return CapabilityResult(false, "send_message 需要提供非空的 text 消息内容")
        val appTarget = arguments.optString("app", "").trim()
        val contact = arguments.optString("contact", "").trim()
        if (appTarget.isNotBlank()) {
            val pkg = resolveInstalledPackage(appTarget)
            if (pkg != null && VirtualDisplayController.isTakingOver(pkg)) {
                val vdId = VirtualDisplayController.currentTakeoverDisplayId()
                if (vdId > 0) {
                    if (contact.isNotBlank()) {
                        AccessibilityController.clickTextOnDisplay(vdId, contact, pkg)
                        Thread.sleep(900)
                    }
                    val sent = AccessibilityController.inputAndSendOnDisplay(vdId, text, pkg)
                    var verified = false
                    var vdNodesAfter = 0
                    val snippet = text.trim().take(6)
                    if (sent) {
                        Thread.sleep(350)
                        val postEls = AccessibilityController.inspectDisplayElements(vdId, pkg)
                        vdNodesAfter = postEls.length()
                        for (i in 0 until vdNodesAfter) {
                            val t = postEls.optJSONObject(i)?.optString("text").orEmpty()
                            if (snippet.isNotEmpty() && t.contains(snippet, ignoreCase = true)) {
                                verified = true
                                break
                            }
                        }
                    }
                    val evidence = JSONObject()
                        .put("verified", verified)
                        .put("displayId", vdId)
                        .put("nodeCount", vdNodesAfter)
                        .put("matchedSnippet", if (verified) snippet else "")
                    return CapabilityResult(
                        sent,
                        if (sent) "已在后台虚拟屏（displayId=$vdId，零抢主屏）发送消息：「${text.take(60)}」"
                        else "后台虚拟屏发送失败（已阻止抢占主屏）",
                        JSONObject()
                            .put("displayId", vdId)
                            .put("package", pkg)
                            .put("mode", "virtual_display_direct")
                            .put("evidence", evidence)
                    )
                }
            }
            if (pkg != null && ForegroundAppTracker.currentPackage() != pkg) {
                openAppByNameOrPackage(pkg)
                Thread.sleep(1200)
            }
        }
        if (contact.isNotBlank()) {
            clickVisibleNodeByKeywords(listOf(contact))
            Thread.sleep(900)
        }

        if (AccessibilityController.service == null) {
            return CapabilityResult(false, "发消息需要启用 Jarvis 无障碍服务以定位输入框和发送按钮")
        }
        var inputOk = AccessibilityController.input(text)
        if (!inputOk) {
            clickEditableOrHintNode()
            Thread.sleep(450)
            inputOk = AccessibilityController.input(text)
        }
        if (!inputOk) {
            return CapabilityResult(
                false,
                "未在当前界面找到可写入的聊天输入框；请先打开对应的聊天会话窗口",
                JSONObject().put("screen", AccessibilityController.inspect())
            )
        }
        Thread.sleep(350)
        val autoTapSend = arguments.optBoolean("tapSend", true)
        val sent = if (autoTapSend) {
            clickVisibleNodeByKeywords(SEND_BUTTON_KEYWORDS, exactFirst = true)
        } else false
        Thread.sleep(500)
        val afterScreen = AccessibilityController.inspect()
        return CapabilityResult(
            true,
            if (sent) "已填入消息并点击发送按钮：「${text.take(60)}」"
            else "已将消息填入输入框：「${text.take(60)}」（未自动匹配到发送按钮，请核对界面后点击发送）",
            JSONObject().put("inputSuccess", true).put("sendClicked", sent).put("screen", afterScreen)
        )
    }

    /**
     * 回复最新通知（优先走 Android RemoteInput 免切屏秒回；若该通知无快捷回复入口，则自动打开通知跳转页并填入发送）。
     */
    private fun replyNotification(arguments: JSONObject): CapabilityResult {
        val replyText = arguments.optString("text").trim()
        if (replyText.isBlank()) return CapabilityResult(false, "reply_notification 需要提供 text 回复内容")
        val key = arguments.optString("key", "").trim()
        val pkgQuery = arguments.optString("package", arguments.optString("app", "")).trim()
        val resolvedPkg = resolveAliasPackage(pkgQuery) ?: pkgQuery
        val titleQuery = arguments.optString("title", arguments.optString("contact", "")).trim()
        val allowForegroundOpen = arguments.optBoolean("allowForegroundOpen", false)

        val target = NotificationController.findMatchingAction(key, resolvedPkg, titleQuery)

        // 优先级 1：通知栏 RemoteInput 后台直回（0.2s 秒发、零切屏、绝不抢占主屏）
        if (target != null && NotificationController.directReply(context, target, replyText)) {
            return CapabilityResult(
                true,
                "已通过通知栏快捷回复（免切屏）向「${target.title}」发送：${replyText.take(80)}",
                JSONObject().put("mode", "direct_remote_input").put("package", target.packageName).put("title", target.title)
            )
        }

        // 优先级 2：若该应用正在后台虚拟屏接管中，直接走跨屏无障碍回复，严禁把 App 弹到主屏前台！
        val targetPkg = target?.packageName?.takeIf { it.isNotBlank() } ?: resolvedPkg
        if (targetPkg.isNotBlank() && VirtualDisplayController.isTakingOver(targetPkg)) {
            val vdId = VirtualDisplayController.currentTakeoverDisplayId()
            if (vdId > 0 && AccessibilityController.inputAndSendOnDisplay(vdId, replyText, targetPkg)) {
                return CapabilityResult(
                    true,
                    "已通过后台虚拟屏（displayId=$vdId，零抢主屏）发送回复：${replyText.take(80)}",
                    JSONObject().put("mode", "virtual_display_direct").put("displayId", vdId).put("package", targetPkg)
                )
            }
            return CapabilityResult(
                false,
                "目标应用正在后台虚拟屏接管中（displayId=$vdId），已阻止抢占主屏；请确认虚拟屏内已停留在对应聊天页"
            )
        }

        if (!allowForegroundOpen) {
            return CapabilityResult(false, "已禁止后台静默守护抢占主屏幕发送（通知不支持 RemoteInput 且未在虚拟屏就绪）")
        }

        if (target == null) {
            return CapabilityResult(false, "未找到匹配的最近通知（package=$resolvedPkg, title=$titleQuery），可先用 jarvis_notification_read 查看通知列表或改用后台虚拟屏接管")
        }

        // 优先级 3：仅当通知既不支持直回也不在虚拟屏接管中时，才允许打开通知页发送
        val contentIntent = target.contentIntent
        if (contentIntent != null) {
            val opened = runCatching { contentIntent.send(); true }.getOrDefault(false)
            if (opened) {
                Thread.sleep(1400)
                val uiSent = sendMessage(JSONObject().put("text", replyText).put("tapSend", true))
                return CapabilityResult(
                    uiSent.ok,
                    "通知不支持后台直回，已打开「${target.title}」页面并执行发送：${uiSent.message}",
                    uiSent.data.put("mode", "opened_notification_ui")
                )
            }
        }
        return CapabilityResult(false, "该通知既不支持快捷回复，也没有可跳转的页面入口")
    }

    private fun handleClipboard(arguments: JSONObject): CapabilityResult {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return CapabilityResult(false, "系统剪贴板服务不可用")
        val sub = arguments.optString("clipboardAction", "get").trim().lowercase()
        return when (sub) {
            "set", "write", "copy" -> {
                val text = arguments.optString("text")
                clipboard.setPrimaryClip(ClipData.newPlainText("Jarvis", text))
                CapabilityResult(true, "已写入剪贴板（${text.length} 字符）")
            }
            else -> {
                val text = runCatching {
                    clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                }.getOrDefault("")
                CapabilityResult(true, "已读取剪贴板", JSONObject().put("text", text))
            }
        }
    }

    /**
     * 原生 QQ 空间发说说（弥补 NapCat OneBot 协议不支持 QQ 空间发帖的短板）：
     * 自动打开 QQ -> 动态 -> 好友动态 -> 写说说 -> 填入正文 -> 点击发表（支持 WebView/H5 OCR 兜底）。
     */
    private fun postQqQzone(arguments: JSONObject): CapabilityResult {
        val text = arguments.optString("text", arguments.optString("content", "")).trim()
        if (text.isBlank() || text.length > 2000) {
            return CapabilityResult(false, "qq_post_qzone 需要提供 1~2000 字的说说正文（text）")
        }
        if (AccessibilityController.service == null) {
            return CapabilityResult(false, "发 QQ 空间说说需要启用 Jarvis 无障碍服务")
        }
        val submit = arguments.optBoolean("submit", true)
        val screenH = context.resources.displayMetrics.heightPixels.coerceAtLeast(1280)
        val steps = mutableListOf<String>()

        if (ForegroundAppTracker.currentPackage() != QQ_PACKAGE) {
            val openRes = DeviceCapabilityBridge(context).execute(
                CapabilityRequest("app.launch", JSONObject().put("package", QQ_PACKAGE).put("forceForeground", true), CapabilityRisk.MEDIUM, false)
            )
            if (!openRes.ok) return openRes
            steps += "启动QQ"
            Thread.sleep(1200)
        }

        fun isOnComposePage(): Boolean =
            hasEditableField(listOf("说点什么", "此刻", "新鲜事", "分享")) ||
                hasAnyVisibleKeyword(listOf("写说说", "公开")) && hasEditableField()

        if (!isOnComposePage()) {
            if (tapKeywordUiOrOcr(listOf("写说说", "发表说说"), exactFirst = true, useOcrFallback = true)) {
                steps += "进入写说说"
                Thread.sleep(1100)
            } else {
                if (!hasAnyVisibleKeyword(listOf("好友动态"))) {
                    if (tapKeywordUiOrOcr(listOf("动态"), minY = (screenH * 0.78f).toInt(), exactFirst = true, useOcrFallback = false)) {
                        steps += "点击动态Tab"
                        Thread.sleep(900)
                    }
                }
                if (tapKeywordUiOrOcr(listOf("好友动态"), exactFirst = true, useOcrFallback = true)) {
                    steps += "进入好友动态"
                    Thread.sleep(1400)
                }
                if (!isOnComposePage()) {
                    if (tapKeywordUiOrOcr(listOf("写说说", "发表说说", "说说", "+"), exactFirst = true, useOcrFallback = true)) {
                        steps += "触发写说说入口"
                        Thread.sleep(1000)
                    }
                    if (!isOnComposePage()) {
                        if (tapKeywordUiOrOcr(listOf("写说说", "说说"), exactFirst = true, useOcrFallback = true)) {
                            steps += "选择说说类型"
                            Thread.sleep(900)
                        }
                    }
                }
            }
        }

        val editables = findEditableNodes()
        val composeBox = editables.firstOrNull()
        if (composeBox != null) {
            val b = composeBox.optJSONObject("bounds")
            if (b != null) {
                AccessibilityController.click((b.optInt("left") + b.optInt("right")) / 2f, (b.optInt("top") + b.optInt("bottom")) / 2f)
                Thread.sleep(300)
            }
        } else {
            tapKeywordUiOrOcr(listOf("分享新鲜事", "说点什么", "此刻的想法"), exactFirst = false, useOcrFallback = true)
            Thread.sleep(300)
        }

        if (!AccessibilityController.input(text, context)) {
            return CapabilityResult(
                false,
                "未能在 QQ 空间页面定位说说输入框，已中止发表以免误操作（steps=${steps.joinToString("->")}）",
                JSONObject().put("steps", JSONArray(steps)).put("screen", AccessibilityController.inspect())
            )
        }
        steps += "写入正文(${text.length}字)"
        Thread.sleep(450)

        if (!submit) {
            return CapabilityResult(
                true,
                "已打开 QQ 空间说说编辑页并填入正文（submit=false，暂未点击发表）：${text.take(60)}",
                JSONObject().put("steps", JSONArray(steps)).put("submitted", false).put("screen", AccessibilityController.inspect())
            )
        }

        val published = tapKeywordUiOrOcr(listOf("发表", "发布"), maxY = (screenH * 0.30f).toInt(), exactFirst = true, useOcrFallback = true) ||
            tapKeywordUiOrOcr(listOf("发表", "发布"), exactFirst = true, useOcrFallback = true)
        Thread.sleep(1300)
        if (published) steps += "点击发表"
        val afterScreen = AccessibilityController.inspect()
        return CapabilityResult(
            published,
            if (published) "已通过原生 QQ 空间发表说说：「${text.take(60)}」"
            else "已填入说说内容，但未匹配到「发表」按钮，请检查当前界面后手动确认",
            JSONObject()
                .put("steps", JSONArray(steps))
                .put("submitted", published)
                .put("screen", afterScreen)
        )
    }

    /**
     * 原生 QQ 搜索并添加好友（弥补 NapCat OneBot 协议无法主动搜人加好友的短板）：
     * 优先走 mqqapi 资料卡 DeepLink 直达；若非纯数字 QQ 号或未直达则自动走 QQ 搜索加好友流程。
     */
    private fun addQqFriend(arguments: JSONObject): CapabilityResult {
        val account = arguments.optString("account", arguments.optString("qq", arguments.optString("user", ""))).trim()
        if (account.isBlank() || account.length > 120) {
            return CapabilityResult(false, "qq_add_friend 需要提供目标 QQ 号、手机号或昵称（account）")
        }
        if (AccessibilityController.service == null) {
            return CapabilityResult(false, "QQ 加好友需要启用 Jarvis 无障碍服务")
        }
        val greeting = arguments.optString("greeting", "").trim().take(200)
        val remark = arguments.optString("remark", "").trim().take(80)
        val submit = arguments.optBoolean("submit", true)
        val screenH = context.resources.displayMetrics.heightPixels.coerceAtLeast(1280)
        val steps = mutableListOf<String>()

        var onProfileCard = false
        val deepLink = buildQqProfileDeepLink(account)
        if (deepLink != null) {
            val openCard = DeviceCapabilityBridge(context).execute(
                CapabilityRequest(
                    "intent.open",
                    JSONObject().put("uri", deepLink).put("package", QQ_PACKAGE).put("forceForeground", true),
                    CapabilityRisk.MEDIUM,
                    false
                )
            )
            if (openCard.ok) {
                steps += "DeepLink跳转资料卡"
                Thread.sleep(1400)
                onProfileCard = hasAnyVisibleKeyword(listOf("加好友", "添加好友", "发消息", "音视频通话"))
            }
        }

        if (!onProfileCard) {
            if (ForegroundAppTracker.currentPackage() != QQ_PACKAGE) {
                val launchRes = DeviceCapabilityBridge(context).execute(
                    CapabilityRequest("app.launch", JSONObject().put("package", QQ_PACKAGE).put("forceForeground", true), CapabilityRisk.MEDIUM, false)
                )
                if (!launchRes.ok) return launchRes
                steps += "启动QQ"
                Thread.sleep(1200)
            }
            if (tapKeywordUiOrOcr(listOf("快捷入口", "更多", "+"), maxY = (screenH * 0.22f).toInt(), exactFirst = true, useOcrFallback = true)) {
                steps += "展开右上角菜单"
                Thread.sleep(750)
            }
            if (tapKeywordUiOrOcr(listOf("加好友/群", "加好友", "添加好友"), exactFirst = false, useOcrFallback = true)) {
                steps += "进入加好友搜索"
                Thread.sleep(900)
            }
            val edit = findEditableNodes().firstOrNull()
            if (edit != null) {
                val b = edit.optJSONObject("bounds")
                if (b != null) {
                    AccessibilityController.click((b.optInt("left") + b.optInt("right")) / 2f, (b.optInt("top") + b.optInt("bottom")) / 2f)
                    Thread.sleep(300)
                }
            } else {
                tapKeywordUiOrOcr(listOf("QQ号", "QID", "手机号", "搜索"), maxY = (screenH * 0.35f).toInt(), exactFirst = false, useOcrFallback = true)
                Thread.sleep(300)
            }
            if (!AccessibilityController.input(account, context)) {
                return CapabilityResult(
                    false,
                    "未能在 QQ 加好友页面输入账号「$account」（steps=${steps.joinToString("->")}）",
                    JSONObject().put("steps", JSONArray(steps)).put("screen", AccessibilityController.inspect())
                )
            }
            steps += "输入账号($account)"
            Thread.sleep(900)
            if (tapKeywordUiOrOcr(listOf("找人:", "找人：", "搜索"), exactFirst = false, useOcrFallback = true)) {
                steps += "点击搜索结果"
                Thread.sleep(1200)
            }
        }

        val hasAddBtn = hasAnyVisibleKeyword(listOf("加好友", "添加好友"))
        val hasSendMsgBtn = hasAnyVisibleKeyword(listOf("发消息"))
        if (!hasAddBtn && hasSendMsgBtn) {
            return CapabilityResult(
                true,
                "账号「$account」已经是你的 QQ 好友，无需重复添加",
                JSONObject().put("alreadyFriend", true).put("steps", JSONArray(steps)).put("screen", AccessibilityController.inspect())
            )
        }

        val clickedAdd = tapKeywordUiOrOcr(listOf("加好友", "添加好友"), exactFirst = true, useOcrFallback = true)
        if (!clickedAdd) {
            return CapabilityResult(
                false,
                "未能在资料卡找到「加好友」按钮，请检查账号「$account」是否存在或有隐私限制",
                JSONObject().put("steps", JSONArray(steps)).put("screen", AccessibilityController.inspect())
            )
        }
        steps += "点击加好友"
        Thread.sleep(1000)

        val verifyEditables = findEditableNodes()
        if (greeting.isNotBlank() && verifyEditables.isNotEmpty()) {
            verifyEditables[0].optJSONObject("bounds")?.let { b ->
                AccessibilityController.click((b.optInt("left") + b.optInt("right")) / 2f, (b.optInt("top") + b.optInt("bottom")) / 2f)
                Thread.sleep(250)
            }
            if (AccessibilityController.input(greeting, context)) steps += "填写验证消息"
            Thread.sleep(250)
        }
        if (remark.isNotBlank() && verifyEditables.size >= 2) {
            verifyEditables[1].optJSONObject("bounds")?.let { b ->
                AccessibilityController.click((b.optInt("left") + b.optInt("right")) / 2f, (b.optInt("top") + b.optInt("bottom")) / 2f)
                Thread.sleep(250)
            }
            if (AccessibilityController.input(remark, context)) steps += "填写备注"
            Thread.sleep(250)
        }

        if (!submit) {
            return CapabilityResult(
                true,
                "已进入「$account」加好友验证页面并准备好申请（submit=false，暂未发送）",
                JSONObject().put("steps", JSONArray(steps)).put("submitted", false).put("screen", AccessibilityController.inspect())
            )
        }

        val sent = tapKeywordUiOrOcr(listOf("发送", "添加"), exactFirst = true, useOcrFallback = true)
        Thread.sleep(1000)
        if (sent) steps += "发送好友申请"
        return CapabilityResult(
            sent,
            if (sent) "已向 QQ「$account」发出好友申请" + (if (greeting.isNotBlank()) "（验证语：${greeting.take(30)}）" else "")
            else "已填好验证页但未找到「发送」按钮，请核对界面",
            JSONObject().put("steps", JSONArray(steps)).put("submitted", sent).put("screen", AccessibilityController.inspect())
        )
    }

    private fun hasAnyVisibleKeyword(keywords: List<String>): Boolean {
        val nodes = AccessibilityController.inspect().optJSONArray("nodes") ?: return false
        val lowered = keywords.map { it.lowercase() }
        for (i in 0 until nodes.length()) {
            val n = nodes.optJSONObject(i) ?: continue
            val t = n.optString("text").trim().lowercase()
            val d = n.optString("description").trim().lowercase()
            if (lowered.any { kw -> (t.isNotEmpty() && t.contains(kw)) || (d.isNotEmpty() && d.contains(kw)) }) return true
        }
        return false
    }

    private fun hasEditableField(hintKeywords: List<String> = emptyList()): Boolean {
        val nodes = AccessibilityController.inspect().optJSONArray("nodes") ?: return false
        val lowered = hintKeywords.map { it.lowercase() }
        for (i in 0 until nodes.length()) {
            val n = nodes.optJSONObject(i) ?: continue
            if (!n.optBoolean("editable", false)) continue
            if (lowered.isEmpty()) return true
            val combined = "${n.optString("text")} ${n.optString("hint")} ${n.optString("description")}".lowercase()
            if (lowered.any { combined.contains(it) }) return true
        }
        return false
    }

    private fun findEditableNodes(): List<JSONObject> {
        val nodes = AccessibilityController.inspect().optJSONArray("nodes") ?: return emptyList()
        val list = mutableListOf<JSONObject>()
        for (i in 0 until nodes.length()) {
            val n = nodes.optJSONObject(i) ?: continue
            if (n.optBoolean("editable", false)) list += n
        }
        return list.sortedBy { it.optJSONObject("bounds")?.optInt("top", 0) ?: 0 }
    }

    private fun tapKeywordUiOrOcr(
        keywords: List<String>,
        minY: Int = 0,
        maxY: Int = Int.MAX_VALUE,
        exactFirst: Boolean = true,
        useOcrFallback: Boolean = true
    ): Boolean {
        val nodes = AccessibilityController.inspect().optJSONArray("nodes")
        val lowered = keywords.map { it.lowercase() }
        if (nodes != null) {
            fun matchNodes(exact: Boolean): JSONObject? {
                for (i in 0 until nodes.length()) {
                    val node = nodes.optJSONObject(i) ?: continue
                    val b = node.optJSONObject("bounds") ?: continue
                    val cy = (b.optInt("top") + b.optInt("bottom")) / 2
                    if (cy < minY || cy > maxY) continue
                    val text = node.optString("text").trim().lowercase()
                    val desc = node.optString("description").trim().lowercase()
                    val hint = node.optString("hint").trim().lowercase()
                    val matched = if (exact) {
                        lowered.any { kw -> text == kw || desc == kw }
                    } else {
                        lowered.any { kw ->
                            (text.isNotEmpty() && text.contains(kw)) ||
                                (desc.isNotEmpty() && desc.contains(kw)) ||
                                (hint.isNotEmpty() && hint.contains(kw))
                        }
                    }
                    if (matched) return node
                }
                return null
            }
            val found = (if (exactFirst) matchNodes(true) else null) ?: matchNodes(false)
            if (found != null) {
                val b = found.optJSONObject("bounds")
                if (b != null) {
                    val cx = (b.optInt("left") + b.optInt("right")) / 2f
                    val cy = (b.optInt("top") + b.optInt("bottom")) / 2f
                    if (cx > 0f && cy > 0f && AccessibilityController.click(cx, cy)) return true
                }
            }
        }
        if (!useOcrFallback) return false
        val ocr = AccessibilityController.screenshotOcr(context)
        val elements = ocr.optJSONArray("elements") ?: return false
        fun matchOcr(exact: Boolean): JSONObject? {
            for (i in 0 until elements.length()) {
                val el = elements.optJSONObject(i) ?: continue
                val cy = el.optInt("centerY", -1)
                if (cy < minY || cy > maxY) continue
                val t = el.optString("text").trim().lowercase()
                val ok = if (exact) lowered.any { t == it } else lowered.any { t.contains(it) }
                if (ok) return el
            }
            return null
        }
        val ocrTarget = (if (exactFirst) matchOcr(true) else null) ?: matchOcr(false) ?: return false
        val cx = ocrTarget.optInt("centerX", -1).toFloat()
        val cy = ocrTarget.optInt("centerY", -1).toFloat()
        return cx > 0f && cy > 0f && AccessibilityController.click(cx, cy)
    }

    private fun clickVisibleNodeByKeywords(keywords: List<String>, exactFirst: Boolean = false): Boolean {
        val snapshot = AccessibilityController.inspect()
        val nodes = snapshot.optJSONArray("nodes") ?: return false
        val lowered = keywords.map { it.lowercase() }

        fun findMatch(exact: Boolean): JSONObject? {
            for (i in 0 until nodes.length()) {
                val node = nodes.optJSONObject(i) ?: continue
                val text = node.optString("text").trim().lowercase()
                val desc = node.optString("description").trim().lowercase()
                val matched = if (exact) {
                    lowered.any { kw -> text == kw || desc == kw }
                } else {
                    lowered.any { kw -> (text.isNotEmpty() && text.contains(kw)) || (desc.isNotEmpty() && desc.contains(kw)) }
                }
                if (matched) return node
            }
            return null
        }

        val target = (if (exactFirst) findMatch(true) else null) ?: findMatch(false) ?: return false
        val bounds = target.optJSONObject("bounds") ?: return false
        val cx = (bounds.optInt("left") + bounds.optInt("right")) / 2f
        val cy = (bounds.optInt("top") + bounds.optInt("bottom")) / 2f
        if (cx <= 0f || cy <= 0f) return false
        return AccessibilityController.click(cx, cy)
    }

    private fun clickEditableOrHintNode(): Boolean {
        val snapshot = AccessibilityController.inspect()
        val nodes = snapshot.optJSONArray("nodes") ?: return false
        for (i in 0 until nodes.length()) {
            val node = nodes.optJSONObject(i) ?: continue
            val isEditable = node.optBoolean("editable", false)
            val text = node.optString("text").lowercase()
            val desc = node.optString("description").lowercase()
            if (isEditable || INPUT_HINT_KEYWORDS.any { text.contains(it) || desc.contains(it) }) {
                val bounds = node.optJSONObject("bounds") ?: continue
                val cx = (bounds.optInt("left") + bounds.optInt("right")) / 2f
                val cy = (bounds.optInt("top") + bounds.optInt("bottom")) / 2f
                if (cx > 0f && cy > 0f && AccessibilityController.click(cx, cy)) return true
            }
        }
        return false
    }

    private fun resolveInstalledPackage(appQuery: String): String? {
        val clean = appQuery.trim()
        if (clean.isEmpty()) return null
        val pm = context.packageManager
        if (clean.contains('.') && runCatching { pm.getLaunchIntentForPackage(clean) }.getOrNull() != null) {
            return clean
        }
        resolveAliasPackage(clean)?.let { aliasPkg ->
            if (runCatching { pm.getLaunchIntentForPackage(aliasPkg) }.getOrNull() != null) return aliasPkg
        }
        val mainIntent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { pm.queryIntentActivities(mainIntent, 0) }.getOrDefault(emptyList())
        val lower = clean.lowercase()
        for (info in resolved) {
            val pkg = info.activityInfo?.packageName ?: continue
            val label = runCatching { info.loadLabel(pm).toString().trim() }.getOrDefault("")
            if (label.equals(clean, ignoreCase = true) || pkg.equals(clean, ignoreCase = true)) return pkg
        }
        for (info in resolved) {
            val pkg = info.activityInfo?.packageName ?: continue
            val label = runCatching { info.loadLabel(pm).toString().trim() }.getOrDefault("")
            if (label.lowercase().contains(lower) || pkg.lowercase().contains(lower)) return pkg
        }
        return resolveAliasPackage(clean)
    }

    private fun runRootInput(cmd: String): Boolean = runCatching {
        val proc = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        val finished = proc.waitFor(4, TimeUnit.SECONDS)
        if (!finished) proc.destroyForcibly()
        finished && proc.exitValue() == 0
    }.getOrDefault(false)

    companion object {
        private const val QQ_PACKAGE = "com.tencent.mobileqq"
        private val SEND_BUTTON_KEYWORDS = listOf("发送", "send", "发表", "发布", "回复", "提交")
        private val INPUT_HINT_KEYWORDS = listOf("发消息", "输入", "说点什么", "发条评论", "回复", "message")

        /** 为纯数字 QQ 号生成个人资料卡 DeepLink，非纯数字返回 null（走 UI 搜索流程）。 */
        internal fun buildQqProfileDeepLink(account: String): String? {
            val clean = account.trim()
            if (!clean.matches(Regex("^[1-9][0-9]{4,11}$"))) return null
            return "mqqapi://card/show_pslcard?src_type=internal&version=1&uin=$clean&card_type=person&source=qrcode"
        }

        private val APP_ALIASES = mapOf(
            "微信" to "com.tencent.mm",
            "wechat" to "com.tencent.mm",
            "qq" to "com.tencent.mobileqq",
            "腾讯qq" to "com.tencent.mobileqq",
            "tim" to "com.tencent.tim",
            "哔哩哔哩" to "tv.danmaku.bili",
            "b站" to "tv.danmaku.bili",
            "bilibili" to "tv.danmaku.bili",
            "抖音" to "com.ss.android.ugc.aweme",
            "douyin" to "com.ss.android.ugc.aweme",
            "快手" to "com.smile.gifmaker",
            "小红书" to "com.xingin.xhs",
            "pixiv" to "jp.pxv.android",
            "p站" to "jp.pxv.android",
            "youtube" to "com.google.android.youtube",
            "油管" to "com.google.android.youtube",
            "微博" to "com.sina.weibo",
            "知乎" to "com.zhihu.android",
            "贴吧" to "com.baidu.tieba",
            "百度贴吧" to "com.baidu.tieba",
            "淘宝" to "com.taobao.taobao",
            "闲鱼" to "com.taobao.idlefish",
            "支付宝" to "com.eg.android.AlipayGphone",
            "京东" to "com.jingdong.app.mall",
            "拼多多" to "com.xunmeng.pinduoduo",
            "美团" to "com.sankuai.meituan",
            "高德地图" to "com.autonavi.minimap",
            "网易云音乐" to "com.netease.cloudmusic",
            "网易云" to "com.netease.cloudmusic",
            "qq音乐" to "com.tencent.qqmusic",
            "termux" to "com.termux",
            "telegram" to "org.telegram.messenger"
        )

        fun resolveAliasPackage(query: String): String? =
            APP_ALIASES[query.trim().lowercase()]
    }
}
