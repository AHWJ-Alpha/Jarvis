package com.jarvis.app.runtime

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque

data class CachedNotificationAction(
    val key: String,
    val packageName: String,
    val title: String,
    val text: String,
    val timestamp: Long,
    val contentIntent: PendingIntent?,
    val replyIntent: PendingIntent?,
    val remoteInputs: Array<RemoteInput>?
)

object NotificationController {
    private val recent = ConcurrentLinkedDeque<JSONObject>()
    private val actionsByKey = ConcurrentHashMap<String, CachedNotificationAction>()
    @Volatile var active = false

    fun list(): JSONArray = JSONArray(recent.toList())

    fun add(item: JSONObject, action: CachedNotificationAction? = null) {
        recent.addFirst(item)
        if (action != null) {
            actionsByKey[action.key] = action
        }
        while (recent.size > 100) {
            val removed = recent.pollLast()
            val oldKey = removed?.optString("key").orEmpty()
            if (oldKey.isNotBlank()) actionsByKey.remove(oldKey)
        }
    }

    fun findMatchingAction(key: String = "", packageName: String = "", titleQuery: String = ""): CachedNotificationAction? {
        if (key.isNotBlank()) actionsByKey[key]?.let { return it }
        val pkgLower = packageName.trim().lowercase()
        val titleLower = titleQuery.trim().lowercase()
        return actionsByKey.values
            .sortedByDescending { it.timestamp }
            .firstOrNull { candidate ->
                val pkgOk = pkgLower.isEmpty() || candidate.packageName.lowercase().contains(pkgLower)
                val titleOk = titleLower.isEmpty() ||
                    candidate.title.lowercase().contains(titleLower) ||
                    candidate.text.lowercase().contains(titleLower)
                pkgOk && titleOk
            }
    }

    /**
     * 通过通知栏 RemoteInput 直接后台秒回消息（支持 QQ、微信、短信、Telegram 等带快捷回复的通知）。
     */
    fun directReply(context: Context, target: CachedNotificationAction, replyText: String): Boolean {
        val intent = target.replyIntent ?: return false
        val inputs = target.remoteInputs?.takeIf { it.isNotEmpty() } ?: return false
        return runCatching {
            val bundle = Bundle()
            for (input in inputs) {
                bundle.putCharSequence(input.resultKey, replyText)
            }
            val fillInIntent = Intent().addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            RemoteInput.addResultsToIntent(inputs, fillInIntent, bundle)
            intent.send(context, 0, fillInIntent)
            true
        }.getOrDefault(false)
    }
}

class JarvisNotificationListenerService : NotificationListenerService() {
    private val automationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val automationMutex = Mutex()

    override fun onListenerConnected() {
        NotificationController.active = true
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val extras = sbn.notification.extras
        val title = extras.getCharSequence("android.title")?.toString().orEmpty()
        val text = extras.getCharSequence("android.text")?.toString().orEmpty()
        val replyPair = findReplyAction(sbn.notification)
        val cachedAction = CachedNotificationAction(
            key = sbn.key,
            packageName = sbn.packageName,
            title = title,
            text = text,
            timestamp = sbn.postTime,
            contentIntent = sbn.notification.contentIntent,
            replyIntent = replyPair?.first,
            remoteInputs = replyPair?.second
        )
        NotificationController.add(
            JSONObject().apply {
                put("key", sbn.key)
                put("package", sbn.packageName)
                put("title", title)
                put("text", text)
                put("canDirectReply", replyPair != null)
                put("canOpen", sbn.notification.contentIntent != null)
                put("timestamp", sbn.postTime)
            },
            cachedAction
        )
        runCatching {
            SocialWatchdogManager(this).onNotificationReceived(sbn.packageName, title, text, sbn.key)
        }
        runCatching {
            ButlerEventHub.onNotificationReceived(this, sbn.packageName, title, text)
        }
        runCatching {
            ChatGuard24hManager.onNotificationArrived(this, sbn.packageName, title, text, sbn.key)
        }

        // 若该应用正在后台虚拟屏实时接管中，直接避让，绝不触发前台通知跳转抢主屏
        if (VirtualDisplayController.isTakingOver(sbn.packageName)) return

        val events = AutomationManager(this).acceptNotification(
            sbn.packageName, title, text, sbn.key
        )
        val openNotification = sbn.notification.contentIntent
        if (events.isEmpty()) return
        // 仅 B站/Pixiv 强依赖打开通知页的规则才允许跳转前台；通用通知（QQ/微信等）绝不强行把 App 拉到主屏！
        val needsForegroundOpen = events.any {
            it.rule.kind == AutomationKind.BILIBILI_REPLY || it.rule.kind == AutomationKind.PIXIV_NEW_WORK
        }
        val notificationOpened = if (!needsForegroundOpen || openNotification == null) false
        else runCatching { openNotification.send(); true }.getOrDefault(false)
        events.forEach { event ->
            automationScope.launch {
                automationMutex.withLock {
                    val manager = AutomationManager(this@JarvisNotificationListenerService)
                    val requiresOpen = event.rule.kind == AutomationKind.BILIBILI_REPLY ||
                        event.rule.kind == AutomationKind.PIXIV_NEW_WORK
                    if (!notificationOpened && requiresOpen) {
                        manager.record(event, "未执行：目标通知没有可打开的页面入口")
                    } else {
                        if (notificationOpened) delay(1400)
                        runCatching {
                            val openedEvent = event.copy(notificationOpened = notificationOpened)
                            manager.markPending(openedEvent)
                            AutomationWorker.enqueue(this@JarvisNotificationListenerService, openedEvent)
                        }.onFailure {
                            manager.record(event, "未执行：无法排入后台任务：${it.message}")
                        }
                    }
                }
            }
        }
    }

    override fun onListenerDisconnected() {
        NotificationController.active = false
    }

    override fun onDestroy() {
        automationScope.cancel()
        super.onDestroy()
    }

    private fun findReplyAction(notification: Notification): Pair<PendingIntent, Array<RemoteInput>>? {
        val actions = notification.actions ?: return null
        for (action in actions) {
            val inputs = action.remoteInputs
            val intent = action.actionIntent
            if (intent != null && !inputs.isNullOrEmpty() && inputs.any { it.allowFreeFormInput }) {
                return intent to inputs
            }
        }
        return null
    }
}
