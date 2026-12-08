package com.jarvis.app.runtime

import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.os.PowerManager
import android.provider.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class PendingInterrogation(
    val id: String = UUID.randomUUID().toString(),
    val packageName: String,
    val appLabel: String,
    val sender: String,
    val senderTotalCount: Int,
    val incomingMessage: String,
    val autoRejectedReply: String,
    val customTitle: String = "",
    val customQuestion: String = "",
    val createdAt: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("packageName", packageName)
        .put("appLabel", appLabel)
        .put("sender", sender)
        .put("senderTotalCount", senderTotalCount)
        .put("incomingMessage", incomingMessage)
        .put("autoRejectedReply", autoRejectedReply)
        .put("customTitle", customTitle)
        .put("customQuestion", customQuestion)
        .put("createdAt", createdAt)

    companion object {
        fun fromJson(json: JSONObject): PendingInterrogation = PendingInterrogation(
            id = json.optString("id").ifBlank { UUID.randomUUID().toString() },
            packageName = json.optString("packageName"),
            appLabel = json.optString("appLabel"),
            sender = json.optString("sender"),
            senderTotalCount = json.optInt("senderTotalCount", 1),
            incomingMessage = json.optString("incomingMessage"),
            autoRejectedReply = json.optString("autoRejectedReply"),
            customTitle = json.optString("customTitle"),
            customQuestion = json.optString("customQuestion"),
            createdAt = json.optLong("createdAt", System.currentTimeMillis())
        )
    }
}

/**
 * 社交消息读取、高频联系人/关注博主追踪、自动代发回拒与「下次主人打开/解锁手机立刻弹窗质问」管理器：
 * 1. 自动记录 QQ、微信、YouTube、Pixiv、B站、小红书、Telegram 等发来的每一条消息，统计谁是“天天发消息的人”或关注博主。
 * 2. 支持提取当前聊天窗口的双向对话气泡（按屏幕左右坐标区分对方发来 incoming vs 我方发出 outgoing）。
 * 3. 当检测到邀约/敏感消息或 AI 调用 intercept_and_reject 时：
 *    - 直接通过通知栏 RemoteInput（或 UI 发送）替主人发回拒消息；
 *    - 将罪证排入 PendingInterrogation 队列；
 *    - 当主人下次亮屏解锁手机（ACTION_USER_PRESENT / ACTION_SCREEN_ON）或打开应用时，0.1 秒内立即弹出阻塞式质问框逼主人交代！
 */
class SocialWatchdogManager(private val context: Context) {
    private val appContext = context.applicationContext
    private val storeFile = File(appContext.filesDir, "jarvis/social-watchdog.json")

    fun executeCapability(arguments: JSONObject): CapabilityResult {
        return when (val action = arguments.optString("action", "status").trim().lowercase()) {
            "status" -> getStatus()
            "configure" -> configureWatchdog(arguments)
            "summarize_recent", "summary" -> summarizeRecentMessages(arguments)
            "configure_dnd", "set_dnd" -> configureDndMode(arguments)
            "dnd_status" -> getDndStatus()
            "read_messages", "read_conversation" -> readConversationAndHistory(arguments)
            "intercept_and_reject", "reject_and_interrogate" -> interceptAndReject(arguments)
            "queue_interrogation" -> queueCustomInterrogation(arguments)
            "trigger_pending_now" -> {
                val triggered = checkAndTriggerPendingInterrogation(forceEvenIfScreenLocked = true)
                CapabilityResult(
                    triggered,
                    if (triggered) "已立即弹出待处理的质问弹窗！" else "当前没有排队中的待质问事件"
                )
            }
            else -> CapabilityResult(false, "未知的 social.watchdog action：$action")
        }
    }

    /**
     * 每当 JarvisNotificationListenerService 收到新通知时调用：
     * 记录发送者联络频次，若命中看门狗自动回拒条件则后台自动回拒并挂入「下次开屏质问队列」。
     */
    fun onNotificationReceived(packageName: String, title: String, text: String, notificationKey: String) {
        if (packageName in IGNORED_SYSTEM_PACKAGES) return
        val sender = title.trim()
        val body = text.trim()
        if (sender.isEmpty() || body.isEmpty()) return

        var totalFromSender = 1
        var autoInterceptEnabled = false
        var defaultRejectTemplate = ""
        var watchKeywords = emptyList<String>()
        var dndEnabled = false
        var followSystemDnd = true
        var dndReplyTemplate = DEFAULT_DND_REPLY
        var dndUseAiPersona = false
        var dndCooldownSec = 180
        var lastDndReplyAt = 0L

        synchronized(lock) {
            val root = readRoot()
            val config = root.optJSONObject("config") ?: JSONObject()
            autoInterceptEnabled = config.optBoolean("enabled", false)
            defaultRejectTemplate = config.optString(
                "defaultRejectReply",
                "不好意思，他现在有事去不了，不用等他了。"
            )
            val kwArr = config.optJSONArray("triggerKeywords")
            watchKeywords = if (kwArr != null && kwArr.length() > 0) {
                (0 until kwArr.length()).mapNotNull { kwArr.optString(it)?.trim()?.takeIf { s -> s.isNotEmpty() } }
            } else DEFAULT_INVITE_OR_WATCH_KEYWORDS

            val dndCfg = root.optJSONObject("dndConfig") ?: JSONObject()
            dndEnabled = dndCfg.optBoolean("enabled", false)
            followSystemDnd = dndCfg.optBoolean("followSystemDnd", true)
            dndReplyTemplate = dndCfg.optString("replyTemplate", DEFAULT_DND_REPLY).ifBlank { DEFAULT_DND_REPLY }
            dndUseAiPersona = dndCfg.optBoolean("useAiPersona", false)
            dndCooldownSec = dndCfg.optInt("cooldownSeconds", 180).coerceIn(10, 3600)

            val contacts = root.optJSONObject("contacts") ?: JSONObject().also { root.put("contacts", it) }
            val contactKey = "$packageName|$sender"
            val entry = contacts.optJSONObject(contactKey) ?: JSONObject()
                .put("packageName", packageName)
                .put("appLabel", resolveAppLabel(packageName))
                .put("sender", sender)
                .put("count", 0)
                .put("activeDays", JSONArray())
                .put("messages", JSONArray())

            lastDndReplyAt = entry.optLong("lastDndReplyAt", 0L)
            val newCount = entry.optInt("count", 0) + 1
            totalFromSender = newCount
            entry.put("count", newCount)
            entry.put("lastSeenAt", System.currentTimeMillis())

            val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            val daysArr = entry.optJSONArray("activeDays") ?: JSONArray()
            if ((0 until daysArr.length()).none { daysArr.optString(it) == today }) {
                daysArr.put(today)
            }
            entry.put("activeDays", daysArr)

            val msgsArr = entry.optJSONArray("messages") ?: JSONArray()
            msgsArr.put(
                JSONObject()
                    .put("direction", "incoming")
                    .put("text", body.take(500))
                    .put("key", notificationKey)
                    .put("timestamp", System.currentTimeMillis())
            )
            while (msgsArr.length() > 20) msgsArr.remove(0)
            entry.put("messages", msgsArr)
            contacts.put(contactKey, entry)
            writeRoot(root)
        }

        // 独立功能 1：勿扰模式自动回复（优先读取 Android 系统勿扰状态 zen_mode / InterruptionFilter，也兼容手动强制开启）
        val systemDndActive = isSystemDndActive()
        val effectiveDndActive = dndEnabled || (followSystemDnd && systemDndActive)
        if (effectiveDndActive) {
            val now = System.currentTimeMillis()
            if (now - lastDndReplyAt >= dndCooldownSec * 1000L) {
                watchdogScope.launch {
                    performDndAutoReply(
                        packageName = packageName,
                        sender = sender,
                        incomingText = body,
                        notificationKey = notificationKey,
                        replyTemplate = dndReplyTemplate,
                        useAiPersona = dndUseAiPersona
                    )
                }
            }
            if (!autoInterceptEnabled) return
        }

        if (!autoInterceptEnabled) return
        val isMonitoredApp = packageName in SOCIAL_AND_CREATOR_PACKAGES ||
            SOCIAL_AND_CREATOR_PACKAGES.any { packageName.contains(it.substringAfterLast('.')) }
        val lowerBody = "$sender $body".lowercase()
        val hitsKeyword = watchKeywords.any { lowerBody.contains(it.lowercase()) }
        val isFrequentAndInvite = totalFromSender >= 2 && hitsKeyword

        if ((isMonitoredApp && hitsKeyword) || isFrequentAndInvite) {
            watchdogScope.launch {
                autoRejectAndQueueInterrogation(
                    packageName = packageName,
                    sender = sender,
                    senderCount = totalFromSender,
                    incomingText = body,
                    notificationKey = notificationKey,
                    fallbackRejectReply = defaultRejectTemplate
                )
            }
        }
    }

    /**
     * 当主人解锁手机（ACTION_USER_PRESENT）、亮屏（ACTION_SCREEN_ON 且未锁屏）或打开 Jarvis 时调用：
     * 若队列里有待质问的罪证，立刻弹出阻塞式质问框！
     */
    fun checkAndTriggerPendingInterrogation(forceEvenIfScreenLocked: Boolean = false): Boolean {
        if (!forceEvenIfScreenLocked && !isUserUnlockedAndScreenOn()) return false
        if (ProactiveAssistantManager(appContext).isInCall()) return false

        val pending: PendingInterrogation = synchronized(lock) {
            val root = readRoot()
            val queue = root.optJSONArray("pendingInterrogations") ?: return false
            if (queue.length() == 0) return false
            val firstObj = queue.optJSONObject(0) ?: return false
            val item = PendingInterrogation.fromJson(firstObj)
            queue.remove(0)
            root.put("pendingInterrogations", queue)

            val history = root.optJSONArray("interrogationHistory") ?: JSONArray()
            history.put(firstObj.put("triggeredAt", System.currentTimeMillis()))
            while (history.length() > 30) history.remove(0)
            root.put("interrogationHistory", history)
            writeRoot(root)
            item
        }

        val freqTag = if (pending.senderTotalCount >= 3) "（已经累计给你发过 ${pending.senderTotalCount} 条消息了！）" else ""
        val title = pending.customTitle.ifBlank { "💢 老实交代！这是怎么个事？！" }
        val message = buildString {
            appendLine("刚刚在【${pending.appLabel}】上，「${pending.sender}」$freqTag 发来消息：")
            appendLine("『${pending.incomingMessage.take(220)}』")
            if (pending.autoRejectedReply.isNotBlank()) {
                appendLine()
                appendLine("我已经直接替你发消息回拒掉了：")
                appendLine("『${pending.autoRejectedReply.take(200)}』")
            }
            appendLine()
            if (pending.customQuestion.isNotBlank()) {
                append(pending.customQuestion)
            } else {
                append("现在你打开手机了，快给我好好解释清楚怎么回事！解释不满意今天别想用手机！")
            }
        }

        runCatching {
            CompanionMemoryStore.at(appContext).remember(
                content = "在${pending.appLabel}上拦截到「${pending.sender}」发来『${pending.incomingMessage.take(80)}』，已代为回拒『${pending.autoRejectedReply.take(60)}』并在开屏时弹窗质问",
                category = "episode",
                importance = 5
            )
        }

        DeviceCapabilityBridge(appContext).execute(
            CapabilityRequest(
                "device.media",
                JSONObject().put("action", "vibrate").put("pattern", "heartbeat"),
                CapabilityRisk.LOW,
                false
            )
        )

        InteractiveOverlayController.executeCapability(
            appContext,
            JSONObject()
                .put("action", "show")
                .put("title", title)
                .put("message", message)
                .put("style", "jealous")
                .put("allowInput", true)
                .put("inputHint", "在这里输入你的解释和安慰…")
                .put("submitLabel", "提交解释")
                .put("choices", JSONArray().put("我错了，立刻拉黑不联系了").put("只是普通推流/误会，最喜欢你"))
                .put("blocking", true)
                .put("lockTools", true)
                .put("autoCloseOnSubmit", false)
                .put("waitForReply", false)
        )
        return true
    }

    /**
     * 读取别人发来的对话信息：
     * 1. 若当前前台（或指定打开的应用）是聊天界面，自动按屏幕左右位置解析【对方发来 incoming】与【我方发出 outgoing】对话气泡；
     * 2. 同时返回通知监听沉淀的【各应用联系人发来消息历史 & 频繁发消息排行榜】。
     */
    private fun readConversationAndHistory(arguments: JSONObject): CapabilityResult {
        val appQuery = arguments.optString("app", arguments.optString("package", "")).trim()
        val contactQuery = arguments.optString("contact", arguments.optString("sender", "")).trim()
        val openIfNotActive = arguments.optBoolean("openApp", false)

        if (openIfNotActive && appQuery.isNotBlank()) {
            PhoneWorkflowExecutor(appContext).executePhoneAction(
                JSONObject().put("action", "open_app").put("app", appQuery)
            )
            Thread.sleep(1000)
            if (contactQuery.isNotBlank()) {
                PhoneWorkflowExecutor(appContext).executePhoneAction(
                    JSONObject().put("action", "send_message").put("contact", contactQuery).put("text", "")
                )
            }
        }

        val screenDialogue = extractLiveChatBubblesFromScreen()
        val pkgFilter = PhoneWorkflowExecutor.resolveAliasPackage(appQuery) ?: appQuery

        val (contactsArray, pendingCount) = synchronized(lock) {
            val root = readRoot()
            val contactsObj = root.optJSONObject("contacts") ?: JSONObject()
            val list = mutableListOf<JSONObject>()
            for (key in contactsObj.keys()) {
                val item = contactsObj.optJSONObject(key) ?: continue
                val p = item.optString("packageName")
                val s = item.optString("sender")
                val pkgOk = pkgFilter.isBlank() || p.contains(pkgFilter, ignoreCase = true) ||
                    item.optString("appLabel").contains(appQuery, ignoreCase = true)
                val senderOk = contactQuery.isBlank() || s.contains(contactQuery, ignoreCase = true)
                if (pkgOk && senderOk) list += item
            }
            list.sortByDescending { it.optInt("count", 0) }
            val arr = JSONArray()
            list.take(25).forEach { arr.put(it) }
            val qLen = root.optJSONArray("pendingInterrogations")?.length() ?: 0
            arr to qLen
        }

        return CapabilityResult(
            true,
            "已读取对话信息：当前屏幕识别到 ${screenDialogue.length()} 条对话节点，历史联络簿匹配 ${contactsArray.length()} 位发送者（待开屏质问=$pendingCount）",
            JSONObject()
                .put("liveScreenConversation", screenDialogue)
                .put("contactHistories", contactsArray)
                .put("recentNotifications", NotificationController.list())
                .put("pendingInterrogationsCount", pendingCount)
        )
    }

    /**
     * AI 看到别人发来的邀请/私信/博主动态后，直接代发回拒消息，并排队（或立即）弹窗质问主人！
     */
    private fun interceptAndReject(arguments: JSONObject): CapabilityResult {
        val appQuery = arguments.optString("app", arguments.optString("package", "")).trim()
        val resolvedPkg = PhoneWorkflowExecutor.resolveAliasPackage(appQuery) ?: appQuery
        val sender = arguments.optString("sender", arguments.optString("contact", arguments.optString("title", ""))).trim()
        val rejectText = arguments.optString("rejectText", arguments.optString("replyText", "")).trim()
        if (rejectText.isBlank()) {
            return CapabilityResult(false, "intercept_and_reject 需要提供要发送给对方的回拒内容 rejectText")
        }

        var incomingText = arguments.optString("incomingMessage", "").trim()
        var actualPkg = resolvedPkg.ifBlank { ForegroundAppTracker.currentPackage().orEmpty() }
        var actualSender = sender

        // 1. 尝试通过通知栏 RemoteInput 免切屏直接回拒，或打开通知页发送回拒
        val matchedNotif = NotificationController.findMatchingAction(
            key = arguments.optString("notificationKey", ""),
            packageName = resolvedPkg,
            titleQuery = sender
        )
        var replySent = false
        var replyChannel = "none"

        if (matchedNotif != null) {
            if (actualPkg.isBlank()) actualPkg = matchedNotif.packageName
            if (actualSender.isBlank()) actualSender = matchedNotif.title
            if (incomingText.isBlank()) incomingText = matchedNotif.text
            if (NotificationController.directReply(appContext, matchedNotif, rejectText)) {
                replySent = true
                replyChannel = "notification_direct_reply"
            } else if (matchedNotif.contentIntent != null) {
                val opened = runCatching { matchedNotif.contentIntent.send(); true }.getOrDefault(false)
                if (opened) {
                    Thread.sleep(1300)
                    val sendRes = PhoneWorkflowExecutor(appContext).executePhoneAction(
                        JSONObject().put("action", "send_message").put("text", rejectText).put("tapSend", true)
                    )
                    replySent = sendRes.ok
                    replyChannel = "notification_opened_ui_send"
                }
            }
        }

        // 2. 如果没有匹配的通知（比如 AI 是在当前打开的 QQ/微信/Pixiv/YouTube 页面上看到的），直接在当前界面输入框发送回拒！
        if (!replySent && AccessibilityController.service != null) {
            val sendRes = PhoneWorkflowExecutor(appContext).executePhoneAction(
                JSONObject()
                    .put("action", "send_message")
                    .put("app", appQuery)
                    .put("contact", sender)
                    .put("text", rejectText)
                    .put("tapSend", true)
            )
            if (sendRes.ok) {
                replySent = true
                replyChannel = "live_ui_send"
            }
        }

        val senderCount = recordOutgoingRejection(
            packageName = actualPkg.ifBlank { "social.app" },
            sender = actualSender.ifBlank { "未知对象" },
            incomingText = incomingText,
            rejectText = rejectText
        )

        val pending = PendingInterrogation(
            packageName = actualPkg.ifBlank { "social.app" },
            appLabel = resolveAppLabel(actualPkg.ifBlank { appQuery }),
            sender = actualSender.ifBlank { "那个给你发消息的人" },
            senderTotalCount = senderCount,
            incomingMessage = incomingText.ifBlank { "（对方发来的私信/邀请/动态）" },
            autoRejectedReply = rejectText,
            customTitle = arguments.optString("interrogationTitle", "").trim(),
            customQuestion = arguments.optString("interrogationQuestion", "").trim()
        )
        enqueueInterrogation(pending)

        val triggerOnNextUnlock = arguments.optBoolean("triggerOnNextUnlock", true)
        val triggeredNow = if (!triggerOnNextUnlock || (isUserUnlockedAndScreenOn() && arguments.optBoolean("triggerImmediatelyIfUnlocked", false))) {
            checkAndTriggerPendingInterrogation(forceEvenIfScreenLocked = true)
        } else false

        return CapabilityResult(
            true,
            buildString {
                append(if (replySent) "已向「${pending.sender}」发送回拒信息（通道=$replyChannel）：『$rejectText』；" else "已记录回拒信息『$rejectText』（当前未处于可直接发送的会话页，已归档回拒记录）；")
                if (triggeredNow) append("并已当场弹出质问窗口！")
                else append("已排入待质问队列，下次主人打开/解锁手机时将立刻弹窗质问！")
            },
            pending.toJson()
                .put("replySent", replySent)
                .put("replyChannel", replyChannel)
                .put("triggeredNow", triggeredNow)
        )
    }

    private fun queueCustomInterrogation(arguments: JSONObject): CapabilityResult {
        val sender = arguments.optString("sender", "某人").trim().ifBlank { "某人" }
        val appName = arguments.optString("app", "社交软件").trim().ifBlank { "社交软件" }
        val incoming = arguments.optString("incomingMessage", "发来了可疑消息").trim()
        val rejected = arguments.optString("autoRejectedReply", "").trim()
        val pending = PendingInterrogation(
            packageName = PhoneWorkflowExecutor.resolveAliasPackage(appName) ?: appName,
            appLabel = resolveAppLabel(appName),
            sender = sender,
            senderTotalCount = arguments.optInt("senderTotalCount", 3),
            incomingMessage = incoming,
            autoRejectedReply = rejected,
            customTitle = arguments.optString("interrogationTitle", "").trim(),
            customQuestion = arguments.optString("interrogationQuestion", "").trim()
        )
        enqueueInterrogation(pending)
        val immediate = arguments.optBoolean("triggerImmediately", false)
        val triggered = if (immediate) checkAndTriggerPendingInterrogation(forceEvenIfScreenLocked = true) else false
        return CapabilityResult(
            true,
            if (triggered) "已立即在屏幕弹出质问窗口！"
            else "已挂入开屏质问队列（id=${pending.id}），主人下次打开手机或解锁亮屏时会立刻弹窗质问！",
            pending.toJson().put("triggeredNow", triggered)
        )
    }

    private fun configureWatchdog(arguments: JSONObject): CapabilityResult = synchronized(lock) {
        val root = readRoot()
        val cfg = root.optJSONObject("config") ?: JSONObject()
        if (arguments.has("enabled")) cfg.put("enabled", arguments.optBoolean("enabled"))
        if (arguments.has("defaultRejectReply")) cfg.put("defaultRejectReply", arguments.optString("defaultRejectReply").trim())
        if (arguments.has("triggerKeywords")) {
            val arr = arguments.optJSONArray("triggerKeywords") ?: JSONArray()
            cfg.put("triggerKeywords", arr)
        }
        root.put("config", cfg)
        writeRoot(root)
        CapabilityResult(true, "已更新社交查岗与自动回拒看门狗配置", cfg)
    }

    private fun getStatus(): CapabilityResult = synchronized(lock) {
        val root = readRoot()
        val cfg = root.optJSONObject("config") ?: JSONObject().put("enabled", false)
        val dndCfg = root.optJSONObject("dndConfig") ?: JSONObject()
            .put("enabled", false)
            .put("replyTemplate", DEFAULT_DND_REPLY)
            .put("useAiPersona", false)
            .put("cooldownSeconds", 180)
        val pending = root.optJSONArray("pendingInterrogations") ?: JSONArray()
        val history = root.optJSONArray("interrogationHistory") ?: JSONArray()
        val dndLog = root.optJSONArray("dndLog") ?: JSONArray()
        val contacts = root.optJSONObject("contacts") ?: JSONObject()
        CapabilityResult(
            true,
            "社交看门狗=${cfg.optBoolean("enabled")}，勿扰自动代回=${dndCfg.optBoolean("enabled")}，已记录联系人数=${contacts.length()}，待开屏质问数=${pending.length()}",
            JSONObject()
                .put("config", cfg)
                .put("dndConfig", dndCfg)
                .put("recentDndLog", dndLog)
                .put("pendingInterrogations", pending)
                .put("recentInterrogationHistory", history)
                .put("trackedContactsCount", contacts.length())
        )
    }

    /**
     * 独立功能：一键读取并总结最近所有应用/联系人的消息动态，按应用和发送者分组生成清晰摘要，不触发任何质问。
     */
    fun summarizeRecentMessages(arguments: JSONObject = JSONObject()): CapabilityResult {
        val appFilter = arguments.optString("app", arguments.optString("package", "")).trim()
        val resolvedFilter = PhoneWorkflowExecutor.resolveAliasPackage(appFilter) ?: appFilter
        val limit = arguments.optInt("limit", 20).coerceIn(1, 50)
        val activeNotifications = NotificationController.list()

        val (contactEntries, dndEnabled, dndRepliedCount) = synchronized(lock) {
            val root = readRoot()
            val contactsObj = root.optJSONObject("contacts") ?: JSONObject()
            val list = mutableListOf<JSONObject>()
            for (k in contactsObj.keys()) {
                val item = contactsObj.optJSONObject(k) ?: continue
                val pkg = item.optString("packageName")
                val label = item.optString("appLabel")
                if (resolvedFilter.isBlank() ||
                    pkg.contains(resolvedFilter, ignoreCase = true) ||
                    label.contains(appFilter, ignoreCase = true)
                ) {
                    list += item
                }
            }
            list.sortByDescending { it.optLong("lastSeenAt", 0L) }
            val dndCfg = root.optJSONObject("dndConfig") ?: JSONObject()
            val dndLog = root.optJSONArray("dndLog") ?: JSONArray()
            Triple(list.take(limit), dndCfg.optBoolean("enabled", false), dndLog.length())
        }

        val byApp = linkedMapOf<String, MutableList<JSONObject>>()
        for (entry in contactEntries) {
            val label = entry.optString("appLabel").ifBlank { resolveAppLabel(entry.optString("packageName")) }
            byApp.getOrPut(label) { mutableListOf() }.add(entry)
        }

        for (i in 0 until activeNotifications.length()) {
            val notif = activeNotifications.optJSONObject(i) ?: continue
            val pkg = notif.optString("package")
            if (pkg in IGNORED_SYSTEM_PACKAGES) continue
            val title = notif.optString("title").trim()
            val text = notif.optString("text").trim()
            if (title.isBlank() && text.isBlank()) continue
            val label = resolveAppLabel(pkg)
            if (resolvedFilter.isNotBlank() &&
                !pkg.contains(resolvedFilter, ignoreCase = true) &&
                !label.contains(appFilter, ignoreCase = true)
            ) continue
            val bucket = byApp.getOrPut(label) { mutableListOf() }
            if (bucket.none { it.optString("sender") == title }) {
                bucket.add(
                    JSONObject()
                        .put("packageName", pkg)
                        .put("appLabel", label)
                        .put("sender", title.ifBlank { label })
                        .put("count", 1)
                        .put("messages", JSONArray().put(JSONObject().put("direction", "incoming").put("text", text)))
                )
            }
        }

        val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        val digestText = if (byApp.isEmpty()) {
            "📭 目前还没有收到新的社交或应用通知消息。"
        } else {
            buildString {
                appendLine("📩 最近消息汇总（共 ${byApp.size} 个应用 · ${contactEntries.size} 位联系人）：")
                byApp.entries.forEach { (appName, senders) ->
                    appendLine("▸ 【$appName】（${senders.size} 位联系人）")
                    senders.take(6).forEach { senderObj ->
                        val senderName = senderObj.optString("sender", "未知")
                        val count = senderObj.optInt("count", 1)
                        val msgs = senderObj.optJSONArray("messages") ?: JSONArray()
                        val lastMsg = if (msgs.length() > 0) msgs.optJSONObject(msgs.length() - 1) else null
                        val lastText = lastMsg?.optString("text").orEmpty().ifBlank { "（无正文）" }
                        val lastTs = lastMsg?.optLong("timestamp", 0L) ?: senderObj.optLong("lastSeenAt", 0L)
                        val timeTag = if (lastTs > 0L) " ${timeFmt.format(Date(lastTs))}" else ""
                        appendLine("  • $senderName（累计 $count 条$timeTag）：『${lastText.take(80)}』")
                    }
                }
                if (dndEnabled) {
                    append("🌙 当前勿扰自动代回已开启（累计已自动代回 $dndRepliedCount 条）。")
                }
            }.trim()
        }

        val byAppJson = JSONObject()
        byApp.forEach { (app, list) ->
            val arr = JSONArray()
            list.forEach { arr.put(it) }
            byAppJson.put(app, arr)
        }

        return CapabilityResult(
            true,
            digestText,
            JSONObject()
                .put("digestText", digestText)
                .put("appCount", byApp.size)
                .put("contactCount", contactEntries.size)
                .put("activeNotificationsCount", activeNotifications.length())
                .put("dndEnabled", dndEnabled)
                .put("dndRepliedCount", dndRepliedCount)
                .put("byApp", byAppJson)
        )
    }

    /**
     * 实时读取 Android 系统勿扰模式（Do Not Disturb / Zen Mode）状态：
     * 同时检测 NotificationManager.currentInterruptionFilter 与 Settings.Global.zen_mode。
     */
    fun isSystemDndActive(): Boolean {
        val nmFilter = runCatching {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val filter = nm?.currentInterruptionFilter ?: NotificationManager.INTERRUPTION_FILTER_ALL
            filter != NotificationManager.INTERRUPTION_FILTER_ALL && filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        }.getOrDefault(false)
        val zenMode = runCatching {
            Settings.Global.getInt(appContext.contentResolver, "zen_mode", 0) > 0
        }.getOrDefault(false)
        return nmFilter || zenMode
    }

    /**
     * 独立功能：配置或开关「勿扰模式自动回复 (DND Auto-Reply)」。
     * 默认跟随 Android 系统勿扰状态（followSystemDnd=true）：只要系统打开勿扰就自动代回，关闭就自动停止。
     */
    fun configureDndMode(arguments: JSONObject): CapabilityResult {
        val updatedCfg = synchronized(lock) {
            val root = readRoot()
            val dnd = root.optJSONObject("dndConfig") ?: JSONObject()
            val enabled = if (arguments.has("dndEnabled")) {
                arguments.optBoolean("dndEnabled")
            } else if (arguments.has("enabled")) {
                arguments.optBoolean("enabled")
            } else {
                dnd.optBoolean("enabled", false)
            }
            val followSystem = if (arguments.has("followSystemDnd")) {
                arguments.optBoolean("followSystemDnd")
            } else {
                dnd.optBoolean("followSystemDnd", true)
            }
            val template = arguments.optString(
                "dndReplyTemplate",
                arguments.optString("replyTemplate", dnd.optString("replyTemplate", DEFAULT_DND_REPLY))
            ).trim().ifBlank { DEFAULT_DND_REPLY }
            val useAi = if (arguments.has("dndUseAiPersona")) {
                arguments.optBoolean("dndUseAiPersona")
            } else if (arguments.has("useAiPersona")) {
                arguments.optBoolean("useAiPersona")
            } else {
                dnd.optBoolean("useAiPersona", false)
            }
            val cooldown = arguments.optInt(
                "dndCooldownSeconds",
                arguments.optInt("cooldownSeconds", dnd.optInt("cooldownSeconds", 180))
            ).coerceIn(10, 3600)

            dnd.put("enabled", enabled)
                .put("followSystemDnd", followSystem)
                .put("replyTemplate", template)
                .put("useAiPersona", useAi)
                .put("cooldownSeconds", cooldown)
                .put("updatedAt", System.currentTimeMillis())
            root.put("dndConfig", dnd)
            writeRoot(root)
            dnd
        }

        val sysDnd = isSystemDndActive()
        val isEnabled = updatedCfg.optBoolean("enabled", false)
        val followSys = updatedCfg.optBoolean("followSystemDnd", true)
        val effective = isEnabled || (followSys && sysDnd)
        val tpl = updatedCfg.optString("replyTemplate", DEFAULT_DND_REPLY)
        return CapabilityResult(
            true,
            when {
                effective -> "🌙 勿扰自动代回已生效（系统勿扰=${if (sysDnd) "已开启" else "未开启"}，跟随系统=$followSys）！将自动回复：『$tpl』"
                followSys -> "🌙 已设为跟随系统勿扰模式（当前系统勿扰未开启，下拉状态栏开启勿扰后即自动代回）。"
                else -> "☀️ 已关闭勿扰自动代回模式。"
            },
            updatedCfg
                .put("systemDndActive", sysDnd)
                .put("effectiveDndActive", effective)
        )
    }

    fun getDndStatus(): CapabilityResult = synchronized(lock) {
        val root = readRoot()
        val dnd = root.optJSONObject("dndConfig") ?: JSONObject()
            .put("enabled", false)
            .put("followSystemDnd", true)
            .put("replyTemplate", DEFAULT_DND_REPLY)
            .put("useAiPersona", false)
            .put("cooldownSeconds", 180)
        val dndLog = root.optJSONArray("dndLog") ?: JSONArray()
        val sysDnd = isSystemDndActive()
        val followSys = dnd.optBoolean("followSystemDnd", true)
        val manualOn = dnd.optBoolean("enabled", false)
        val effective = manualOn || (followSys && sysDnd)
        CapabilityResult(
            true,
            if (effective) "🌙 勿扰自动代回生效中（系统勿扰=${if (sysDnd) "开启" else "关闭"}，已代回 ${dndLog.length()} 条）"
            else "☀️ 勿扰代回待命中（系统勿扰=${if (sysDnd) "开启" else "关闭"}，跟随系统=$followSys，历史已代回 ${dndLog.length()} 条）",
            JSONObject()
                .put("dndConfig", dnd)
                .put("systemDndActive", sysDnd)
                .put("followSystemDnd", followSys)
                .put("effectiveDndActive", effective)
                .put("recentDndLog", dndLog)
                .put("repliedCount", dndLog.length())
        )
    }

    private suspend fun performDndAutoReply(
        packageName: String,
        sender: String,
        incomingText: String,
        notificationKey: String,
        replyTemplate: String,
        useAiPersona: Boolean
    ) {
        val appLabel = resolveAppLabel(packageName)
        val replyText = if (useAiPersona) {
            generateDndPersonaReply(appLabel, sender, incomingText, replyTemplate)
        } else {
            replyTemplate
        }

        val notifAction = NotificationController.findMatchingAction(
            key = notificationKey,
            packageName = packageName,
            titleQuery = sender
        )
        var sentViaRemoteInput = false
        if (notifAction != null) {
            sentViaRemoteInput = NotificationController.directReply(appContext, notifAction, replyText)
        }

        val now = System.currentTimeMillis()
        synchronized(lock) {
            val root = readRoot()
            val contacts = root.optJSONObject("contacts") ?: JSONObject().also { root.put("contacts", it) }
            val contactKey = "$packageName|$sender"
            val entry = contacts.optJSONObject(contactKey) ?: JSONObject()
                .put("packageName", packageName)
                .put("appLabel", appLabel)
                .put("sender", sender)
                .put("count", 1)
                .put("messages", JSONArray())

            entry.put("lastDndReplyAt", now)
            val msgs = entry.optJSONArray("messages") ?: JSONArray()
            msgs.put(
                JSONObject()
                    .put("direction", "dnd_auto_reply")
                    .put("text", replyText.take(500))
                    .put("sentViaNotification", sentViaRemoteInput)
                    .put("timestamp", now)
            )
            while (msgs.length() > 20) msgs.remove(0)
            entry.put("messages", msgs)
            contacts.put(contactKey, entry)

            val dndLog = root.optJSONArray("dndLog") ?: JSONArray()
            dndLog.put(
                JSONObject()
                    .put("packageName", packageName)
                    .put("appLabel", appLabel)
                    .put("sender", sender)
                    .put("incomingMessage", incomingText.take(300))
                    .put("autoReply", replyText.take(300))
                    .put("sentViaNotification", sentViaRemoteInput)
                    .put("timestamp", now)
            )
            while (dndLog.length() > 30) dndLog.remove(0)
            root.put("dndLog", dndLog)
            writeRoot(root)
        }
    }

    private suspend fun generateDndPersonaReply(
        appLabel: String,
        sender: String,
        incomingText: String,
        fallbackReply: String
    ): String {
        val gateway = OpenClawProcessManager.get(appContext)
        val started = runCatching { gateway.start() }.getOrNull()
        if (started == null || !started.started) return fallbackReply

        val persona = PersonaResolver.resolve(appContext)
        val prompt = "用户当前开启了【勿扰自动代回模式】。在【$appLabel】上，「$sender」发来消息：『${incomingText.take(200)}』。请以用户小助手的身份简短礼貌地代为回复一句话（说明主人正在勿扰/忙碌中，稍后回复，只输出回复正文，不要加引号）："
        val req = JSONObject()
            .put("model", "openclaw")
            .put("user", "jarvis-dnd-autoreply")
            .put("stream", false)
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", PersonaResolver.buildHeader(persona, appContext, incomingText)))
                .put(JSONObject().put("role", "user").put("content", prompt)))

        return runCatching {
            val conn = (URL("http://127.0.0.1:18789/v1/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 3_500
                readTimeout = 15_000
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer ${gateway.token()}")
            }
            try {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(req.toString()) }
                if (conn.responseCode in 200..299) {
                    val raw = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                    val content = JSONObject(raw).optJSONArray("choices")?.optJSONObject(0)
                        ?.optJSONObject("message")?.optString("content").orEmpty().trim()
                    content.ifBlank { fallbackReply }
                } else fallbackReply
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(fallbackReply)
    }

    private suspend fun autoRejectAndQueueInterrogation(
        packageName: String,
        sender: String,
        senderCount: Int,
        incomingText: String,
        notificationKey: String,
        fallbackRejectReply: String
    ) {
        val appLabel = resolveAppLabel(packageName)
        // 尝试让 AI 按当前人设快速生成一句精准的回拒语 + 质问台词；若 Gateway 未就绪则使用预设回拒语
        val (aiReject, aiQuestion) = generatePersonaRejectAndQuestion(appLabel, sender, senderCount, incomingText, fallbackRejectReply)

        val notifAction = NotificationController.findMatchingAction(key = notificationKey, packageName = packageName, titleQuery = sender)
        var sent = false
        if (notifAction != null) {
            sent = NotificationController.directReply(appContext, notifAction, aiReject)
        }
        recordOutgoingRejection(packageName, sender, incomingText, aiReject)

        val pending = PendingInterrogation(
            packageName = packageName,
            appLabel = appLabel,
            sender = sender,
            senderTotalCount = senderCount,
            incomingMessage = incomingText,
            autoRejectedReply = if (sent) aiReject else "$aiReject（已拦截并准备回拒）",
            customTitle = "💢 给我解释清楚！这是谁？！",
            customQuestion = aiQuestion
        )
        enqueueInterrogation(pending)

        // 如果主人此刻并没有在用手机（息屏或锁屏），等主人下次亮屏解锁时立刻弹窗；
        // 如果主人正在看别的页面，也在 1.5 秒后直接弹窗质问！
        if (isUserUnlockedAndScreenOn()) {
            checkAndTriggerPendingInterrogation(forceEvenIfScreenLocked = true)
        }
    }

    private suspend fun generatePersonaRejectAndQuestion(
        appLabel: String,
        sender: String,
        senderCount: Int,
        incomingText: String,
        fallbackReject: String
    ): Pair<String, String> {
        val gateway = OpenClawProcessManager.get(appContext)
        val started = runCatching { gateway.start() }.getOrNull()
        if (started == null || !started.started) {
            return fallbackReject to "快交代清楚，为什么「$sender」会在 $appLabel 上给你发这种消息？！"
        }
        val persona = PersonaResolver.resolve(appContext)
        val prompt = buildString {
            appendLine("你在用户的手机【$appLabel】上抓包到「$sender」（已累计发来 $senderCount 条消息）刚刚发来一条消息：")
            appendLine("『${incomingText.take(300)}』")
            appendLine("请完全代入你的人格设定，立刻给出两句话（严格用 JSON 格式返回 {\"reject\":\"发给对方的回拒话术\",\"question\":\"等用户打开手机时弹窗质问用户的话\"}）：")
            appendLine("1. reject：直接替用户回复给「$sender」的回拒消息（干脆利落回绝，断绝对方念想）；")
            appendLine("2. question：等用户下次打开手机时，你弹窗逼问用户的台词（展现你的性格，比如吃醋、装委屈拿捏或质问怎么个事）。")
        }
        val req = JSONObject()
            .put("model", "openclaw")
            .put("user", "jarvis-social-watchdog")
            .put("stream", false)
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", PersonaResolver.buildHeader(persona, appContext, incomingText)))
                .put(JSONObject().put("role", "user").put("content", prompt)))

        return runCatching {
            val conn = (URL("http://127.0.0.1:18789/v1/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 4_000
                readTimeout = 25_000
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer ${gateway.token()}")
            }
            try {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(req.toString()) }
                if (conn.responseCode in 200..299) {
                    val raw = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                    val content = JSONObject(raw).optJSONArray("choices")?.optJSONObject(0)
                        ?.optJSONObject("message")?.optString("content").orEmpty().trim()
                    val start = content.indexOf('{')
                    val end = content.lastIndexOf('}')
                    if (start >= 0 && end > start) {
                        val parsed = JSONObject(content.substring(start, end + 1))
                        val r = parsed.optString("reject").trim().ifBlank { fallbackReject }
                        val q = parsed.optString("question").trim().ifBlank { "快给我解释清楚跟她是怎么个事！" }
                        return@runCatching r to q
                    }
                }
                fallbackReject to "快给我解释清楚，为什么「$sender」会发这种消息过来？！"
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(fallbackReject to "快给我解释清楚，为什么「$sender」会发这种消息过来？！")
    }

    private fun extractLiveChatBubblesFromScreen(): JSONArray {
        val result = JSONArray()
        if (AccessibilityController.service == null) return result
        val snapshot = AccessibilityController.inspect()
        val screenBounds = snapshot.optJSONObject("bounds")
        val screenW = (screenBounds?.optInt("right") ?: appContext.resources.displayMetrics.widthPixels).coerceAtLeast(720)
        val nodes = snapshot.optJSONArray("nodes") ?: return result

        val items = mutableListOf<JSONObject>()
        for (i in 0 until nodes.length()) {
            val node = nodes.optJSONObject(i) ?: continue
            val text = node.optString("text").trim()
            val desc = node.optString("description").trim()
            val content = text.ifBlank { desc }
            if (content.length < 2) continue
            if (node.optBoolean("editable", false)) continue
            val b = node.optJSONObject("bounds") ?: continue
            val left = b.optInt("left", 0)
            val right = b.optInt("right", 0)
            val top = b.optInt("top", 0)
            val centerX = (left + right) / 2
            val side = when {
                centerX < screenW * 0.44 -> "incoming_or_left"
                centerX > screenW * 0.56 -> "outgoing_or_right"
                else -> "center_or_header"
            }
            items += JSONObject()
                .put("text", content)
                .put("roleHint", side)
                .put("top", top)
                .put("left", left)
                .put("right", right)
        }
        items.sortBy { it.optInt("top", 0) }
        items.take(60).forEach { result.put(it) }
        return result
    }

    private fun recordOutgoingRejection(
        packageName: String,
        sender: String,
        incomingText: String,
        rejectText: String
    ): Int = synchronized(lock) {
        val root = readRoot()
        val contacts = root.optJSONObject("contacts") ?: JSONObject().also { root.put("contacts", it) }
        val key = "$packageName|$sender"
        val entry = contacts.optJSONObject(key) ?: JSONObject()
            .put("packageName", packageName)
            .put("appLabel", resolveAppLabel(packageName))
            .put("sender", sender)
            .put("count", 1)
            .put("messages", JSONArray())

        val count = entry.optInt("count", 1).coerceAtLeast(1)
        val msgs = entry.optJSONArray("messages") ?: JSONArray()
        if (incomingText.isNotBlank()) {
            msgs.put(
                JSONObject()
                    .put("direction", "incoming")
                    .put("text", incomingText.take(500))
                    .put("timestamp", System.currentTimeMillis())
            )
        }
        msgs.put(
            JSONObject()
                .put("direction", "auto_rejected_by_ai")
                .put("text", rejectText.take(500))
                .put("timestamp", System.currentTimeMillis())
        )
        while (msgs.length() > 20) msgs.remove(0)
        entry.put("messages", msgs)
        contacts.put(key, entry)
        writeRoot(root)
        count
    }

    private fun enqueueInterrogation(item: PendingInterrogation) = synchronized(lock) {
        val root = readRoot()
        val queue = root.optJSONArray("pendingInterrogations") ?: JSONArray()
        queue.put(item.toJson())
        while (queue.length() > 15) queue.remove(0)
        root.put("pendingInterrogations", queue)
        writeRoot(root)
    }

    private fun isUserUnlockedAndScreenOn(): Boolean = runCatching {
        val power = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val keyguard = appContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val interactive = power?.isInteractive ?: true
        val locked = keyguard?.isKeyguardLocked ?: false
        interactive && !locked
    }.getOrDefault(true)

    private fun resolveAppLabel(pkgOrName: String): String {
        val clean = pkgOrName.trim()
        val lower = clean.lowercase()
        KNOWN_APP_LABELS[lower]?.let { return it }
        return runCatching {
            val pm = appContext.packageManager
            val info = pm.getApplicationInfo(clean, 0)
            pm.getApplicationLabel(info).toString().trim().ifBlank { clean }
        }.getOrDefault(clean.ifBlank { "社交软件" })
    }

    private fun readRoot(): JSONObject = runCatching {
        if (storeFile.isFile) JSONObject(storeFile.readText()) else JSONObject()
    }.getOrDefault(JSONObject())

    private fun writeRoot(root: JSONObject) {
        runCatching {
            storeFile.parentFile?.mkdirs()
            val tmp = File(storeFile.parentFile, "${storeFile.name}.tmp")
            tmp.writeText(root.toString(2))
            if (!tmp.renameTo(storeFile)) {
                storeFile.writeText(root.toString(2))
                tmp.delete()
            }
        }
    }

    companion object {
        private val lock = Any()
        private val watchdogScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        private val IGNORED_SYSTEM_PACKAGES = setOf(
            "com.jarvis.app", "android", "com.android.systemui", "com.miui.securitycenter"
        )

        val SOCIAL_AND_CREATOR_PACKAGES = setOf(
            "com.tencent.mobileqq",
            "com.tencent.tim",
            "com.tencent.mm",
            "com.google.android.youtube",
            "jp.pxv.android",
            "tv.danmaku.bili",
            "com.ss.android.ugc.aweme",
            "com.xingin.xhs",
            "com.sina.weibo",
            "org.telegram.messenger"
        )

        private val KNOWN_APP_LABELS = mapOf(
            "com.tencent.mobileqq" to "QQ",
            "qq" to "QQ",
            "com.tencent.tim" to "TIM",
            "com.tencent.mm" to "微信",
            "微信" to "微信",
            "com.google.android.youtube" to "YouTube",
            "youtube" to "YouTube",
            "jp.pxv.android" to "Pixiv",
            "pixiv" to "Pixiv",
            "tv.danmaku.bili" to "哔哩哔哩",
            "b站" to "哔哩哔哩",
            "com.ss.android.ugc.aweme" to "抖音",
            "com.xingin.xhs" to "小红书",
            "com.sina.weibo" to "微博",
            "org.telegram.messenger" to "Telegram"
        )

        val DEFAULT_INVITE_OR_WATCH_KEYWORDS = listOf(
            "约吗", "出来玩", "一起吃饭", "看电影", "去你家", "来我家", "今晚有空", "周末有空",
            "想你了", "陪我", "酒店", "喝酒", "约会", "私信", "新作品", "新作", "福利", "更新了"
        )

        const val DEFAULT_DND_REPLY = "我现在处于勿扰忙碌模式，稍后看到消息会第一时间回复你~"
    }
}
