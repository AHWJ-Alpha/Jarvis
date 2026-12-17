package com.jarvis.app.runtime

import android.content.Context
import android.content.res.Configuration
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

data class ButlerCustomWatcher(
    val id: String = UUID.randomUUID().toString().take(8),
    val title: String,
    val triggerType: String = "app_stay", // app_stay | app_open | notification | unlock | late_night
    val targetPackages: List<String> = emptyList(),
    val keywords: List<String> = emptyList(),
    val thresholdMinutes: Int = 5,
    val instruction: String,
    val enabled: Boolean = true
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("triggerType", triggerType)
        .put("targetPackages", JSONArray(targetPackages))
        .put("keywords", JSONArray(keywords))
        .put("thresholdMinutes", thresholdMinutes)
        .put("instruction", instruction)
        .put("enabled", enabled)

    companion object {
        fun fromJson(obj: JSONObject): ButlerCustomWatcher? {
            val title = obj.optString("title").trim()
            val instruction = obj.optString("instruction").trim()
            if (title.isEmpty() || instruction.isEmpty()) return null
            val pkgsArr = obj.optJSONArray("targetPackages") ?: JSONArray()
            val kwArr = obj.optJSONArray("keywords") ?: JSONArray()
            return ButlerCustomWatcher(
                id = obj.optString("id").ifBlank { UUID.randomUUID().toString().take(8) },
                title = title,
                triggerType = obj.optString("triggerType", "app_stay").trim().lowercase(),
                targetPackages = (0 until pkgsArr.length()).mapNotNull { pkgsArr.optString(it)?.trim()?.takeIf { s -> s.isNotEmpty() } },
                keywords = (0 until kwArr.length()).mapNotNull { kwArr.optString(it)?.trim()?.takeIf { s -> s.isNotEmpty() } },
                thresholdMinutes = obj.optInt("thresholdMinutes", 5).coerceIn(1, 240),
                instruction = instruction,
                enabled = obj.optBoolean("enabled", true)
            )
        }
    }
}

data class ButlerConfig(
    val enabled: Boolean = true,
    val watchAppOveruse: Boolean = true,
    val watchLateNight: Boolean = true,
    val watchVipNotifications: Boolean = true,
    val watchUnlockGreet: Boolean = false,
    val watchScreenshots: Boolean = true,
    val watchPowerEvents: Boolean = false,
    val allowNonAiFallbackPopup: Boolean = false,
    val overuseMinutes: Int = 25,
    val lateNightStartHour: Int = 0,
    val lateNightEndHour: Int = 5,
    val cooldownMinutes: Int = 20,
    val vipKeywords: List<String> = listOf("想你", "约", "夜宵", "电影", "学姐", "宝贝", "喜欢"),
    val entertainmentPackages: List<String> = DEFAULT_ENTERTAINMENT_PACKAGES,
    val customWatchers: List<ButlerCustomWatcher> = emptyList(),
    val configVersion: Int = CURRENT_CONFIG_VERSION
) {
    fun toJson(): JSONObject = JSONObject()
        .put("configVersion", configVersion)
        .put("enabled", enabled)
        .put("watchAppOveruse", watchAppOveruse)
        .put("watchLateNight", watchLateNight)
        .put("watchVipNotifications", watchVipNotifications)
        .put("watchUnlockGreet", watchUnlockGreet)
        .put("watchScreenshots", watchScreenshots)
        .put("watchPowerEvents", watchPowerEvents)
        .put("allowNonAiFallbackPopup", allowNonAiFallbackPopup)
        .put("overuseMinutes", overuseMinutes)
        .put("lateNightStartHour", lateNightStartHour)
        .put("lateNightEndHour", lateNightEndHour)
        .put("cooldownMinutes", cooldownMinutes)
        .put("vipKeywords", JSONArray(vipKeywords))
        .put("entertainmentPackages", JSONArray(entertainmentPackages))
        .put("customWatchers", JSONArray().apply { customWatchers.forEach { put(it.toJson()) } })

    companion object {
        const val CURRENT_CONFIG_VERSION = 2

        val DEFAULT_ENTERTAINMENT_PACKAGES = listOf(
            "tv.danmaku.bili",
            "com.ss.android.ugc.aweme",
            "com.xingin.xhs",
            "com.smile.gifmaker",
            "com.sina.weibo",
            "com.zhihu.android",
            "jp.pxv.android"
        )

        fun fromJson(obj: JSONObject): ButlerConfig {
            val vipArr = obj.optJSONArray("vipKeywords")
            val vips = if (vipArr != null) {
                (0 until vipArr.length()).mapNotNull { vipArr.optString(it)?.trim()?.takeIf { s -> s.isNotEmpty() } }
            } else ButlerConfig().vipKeywords
            val entArr = obj.optJSONArray("entertainmentPackages")
            val ents = if (entArr != null) {
                (0 until entArr.length()).mapNotNull { entArr.optString(it)?.trim()?.takeIf { s -> s.isNotEmpty() } }
            } else DEFAULT_ENTERTAINMENT_PACKAGES
            val cwArr = obj.optJSONArray("customWatchers") ?: JSONArray()
            val cws = (0 until cwArr.length()).mapNotNull { cwArr.optJSONObject(it)?.let(ButlerCustomWatcher::fromJson) }
            val rawVer = obj.optInt("configVersion", 1)
            val isV2 = rawVer >= CURRENT_CONFIG_VERSION
            return ButlerConfig(
                enabled = obj.optBoolean("enabled", true),
                watchAppOveruse = obj.optBoolean("watchAppOveruse", true),
                watchLateNight = obj.optBoolean("watchLateNight", true),
                watchVipNotifications = obj.optBoolean("watchVipNotifications", true),
                watchUnlockGreet = if (isV2) obj.optBoolean("watchUnlockGreet", false) else false,
                watchScreenshots = obj.optBoolean("watchScreenshots", true),
                watchPowerEvents = if (isV2) obj.optBoolean("watchPowerEvents", false) else false,
                allowNonAiFallbackPopup = obj.optBoolean("allowNonAiFallbackPopup", false),
                overuseMinutes = obj.optInt("overuseMinutes", 25).coerceIn(1, 240),
                lateNightStartHour = obj.optInt("lateNightStartHour", 0).coerceIn(0, 23),
                lateNightEndHour = obj.optInt("lateNightEndHour", 5).coerceIn(0, 23),
                cooldownMinutes = obj.optInt("cooldownMinutes", 20).coerceIn(1, 240),
                vipKeywords = vips,
                entertainmentPackages = ents,
                customWatchers = cws,
                configVersion = maxOf(rawVer, CURRENT_CONFIG_VERSION)
            )
        }
    }
}

/**
 * Jarvis V2 管家事件中枢（ButlerEventHub）：
 * - 平时 0-Token 轻量化后台感知（前台 App 停留计时 / 深夜熬夜 / 特定通知 / 解锁迎候 / 自然语言自定义监视器）；
 * - 命中触发条件且冷却通过后，开放全部 28 个原子积木交给 AI 自由组合演出（抗议/示爱/震动/顶层互动卡/恶作剧/吃醋锁/虚拟屏），
 *   绝不写死固定台词或单一路径！
 */
object ButlerEventHub {
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var currentPkg: String = ""
    @Volatile private var currentPkgSinceMs: Long = 0L
    @Volatile private var lastGlobalTriggerMs: Long = 0L
    @Volatile private var dispatching: Boolean = false
    private val lastTriggerByKey = mutableMapOf<String, Long>()
    private val recentReactions = ArrayDeque<String>()
    private var cachedConfig: ButlerConfig? = null
    private var cachedConfigMtime: Long = -1L
    private var cachedConfigCheckedMs: Long = 0L
    private var lastSamePkgEvalMs: Long = 0L

    private fun configFile(context: Context): File =
        File(context.applicationContext.filesDir, "jarvis/butler-hub.json")

    fun loadConfig(context: Context): ButlerConfig = synchronized(lock) {
        val now = System.currentTimeMillis()
        cachedConfig?.let { cached ->
            if (now >= cachedConfigCheckedMs && now - cachedConfigCheckedMs < 5_000L) {
                return cached
            }
        }
        val f = configFile(context)
        val mtime = if (f.isFile) f.lastModified() else -1L
        cachedConfig?.let { cached ->
            if (mtime == cachedConfigMtime) {
                cachedConfigCheckedMs = now
                return cached
            }
        }
        val loaded = if (!f.isFile) {
            ButlerConfig()
        } else {
            runCatching { ButlerConfig.fromJson(JSONObject(f.readText())) }.getOrElse { ButlerConfig() }
        }
        cachedConfig = loaded
        cachedConfigMtime = mtime
        cachedConfigCheckedMs = now
        loaded
    }

    fun saveConfig(context: Context, config: ButlerConfig): ButlerConfig = synchronized(lock) {
        val f = configFile(context)
        runCatching {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(config.toJson().toString(2))
            if (!tmp.renameTo(f)) {
                f.writeText(config.toJson().toString(2))
                tmp.delete()
            }
        }
        cachedConfig = config
        cachedConfigMtime = if (f.isFile) f.lastModified() else -1L
        cachedConfigCheckedMs = System.currentTimeMillis()
        config
    }

    fun recentLogs(): List<String> = synchronized(recentReactions) { recentReactions.toList() }

    /** 0-Token 前台 App 观察钩子（由 JarvisAccessibilityService.onAccessibilityEvent 调用，微秒级无阻塞）。 */
    fun onForegroundAppObserved(context: Context, packageName: String?, nowMs: Long = System.currentTimeMillis()) {
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isEmpty() || pkg == context.packageName) {
            synchronized(lock) {
                currentPkg = ""
                currentPkgSinceMs = 0L
                lastSamePkgEvalMs = 0L
            }
            return
        }
        if (pkg == "com.android.systemui" || pkg == "com.miui.home") return
        val cfg = loadConfig(context)
        if (!cfg.enabled) return

        val switched: Boolean
        val stayedMinutes: Int
        synchronized(lock) {
            if (pkg != currentPkg) {
                currentPkg = pkg
                currentPkgSinceMs = nowMs
                lastSamePkgEvalMs = 0L
                switched = true
                stayedMinutes = 0
            } else {
                if (nowMs >= lastSamePkgEvalMs && nowMs - lastSamePkgEvalMs < 15_000L) return
                lastSamePkgEvalMs = nowMs
                switched = false
                stayedMinutes = ((nowMs - currentPkgSinceMs) / 60_000L).toInt()
            }
        }
        if (switched) {
            runCatching { ButlerActivityTimeline.recordAppOpened(context, pkg, nowMs) }
            runCatching { CognitiveWorldModel.recordForegroundApp(context, pkg, nowMs) }
        }

        // 1. 自定义监视器（app_open / app_stay）
        for (cw in cfg.customWatchers) {
            if (!cw.enabled) continue
            val matchedPkg = cw.targetPackages.isEmpty() || cw.targetPackages.any { pkg.contains(it, ignoreCase = true) }
            if (!matchedPkg) continue
            if (cw.triggerType == "app_open" && switched) {
                maybeTrigger(context, cfg, "cw:${cw.id}", "自定义监视「${cw.title}」：主人刚打开了 $pkg", cw.instruction, nowMs)
                return
            }
            if (cw.triggerType == "app_stay" && stayedMinutes >= cw.thresholdMinutes) {
                maybeTrigger(context, cfg, "cw:${cw.id}", "自定义监视「${cw.title}」：主人已在 $pkg 连续停留 ${stayedMinutes} 分钟", cw.instruction, nowMs)
                return
            }
        }

        // 2. 内置：刷娱乐 App 过久抗议
        if (cfg.watchAppOveruse && cfg.entertainmentPackages.any { pkg.equals(it, ignoreCase = true) } && stayedMinutes >= cfg.overuseMinutes) {
            maybeTrigger(
                context, cfg, "builtin:overuse:$pkg",
                "主人已经在娱乐应用（$pkg）里连续刷了 ${stayedMinutes} 分钟，完全冷落了我",
                "结合你的人设，用手机原生方式向主人抗议或撒娇拉回注意力（可自由组合悬浮冒泡、顶层交互卡 ui.inject、震动或轻度恶作剧，绝不要写死固定台词）",
                nowMs
            )
            return
        }

        // 3. 内置：深夜熬夜未睡抗议
        if (cfg.watchLateNight && isLateNightHour(nowMs, cfg.lateNightStartHour, cfg.lateNightEndHour)) {
            val hour = Calendar.getInstance().apply { timeInMillis = nowMs }.get(Calendar.HOUR_OF_DAY)
            maybeTrigger(
                context, cfg, "builtin:latenight",
                "现在已经是深夜 ${hour} 点多，主人还没睡觉，正在使用 $pkg",
                "严禁像冰冷报时机器一样直接喊“几点啦快睡”切断主人刚才的聊天剧情！请先结合上方主线对话的未完话题、氛围或关系，顺着语气温柔或傲娇地轻声关心一下还没睡，再自然留个接话口",
                nowMs
            )
        }
    }

    /** 息屏时清空前台停留计时，防止锁屏待机时间被误算成“连续刷手机”。 */
    fun onScreenOff() {
        synchronized(lock) {
            currentPkg = ""
            currentPkgSinceMs = 0L
        }
    }

    /**
     * 0-Token 每分钟停留/熬夜补漏心跳（由 JarvisBridgeService 60s 循环调用）：
     * 解决“主人在抖音/B站停在一个界面一直看长视频不切页面，期间无窗口切换事件”的漏检问题。
     */
    fun tickActiveSession(context: Context, nowMs: Long = System.currentTimeMillis()) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null && !pm.isInteractive) {
            onScreenOff()
            return
        }
        val pkg = synchronized(lock) { currentPkg }
        if (pkg.isBlank()) return
        onForegroundAppObserved(context, pkg, nowMs)
    }

    /** 0-Token 身体充能/低电量生理反射钩子（由 JarvisBridgeService 电源广播调用，默认关闭以免插拔充电频繁弹窗）。 */
    fun onPowerStateChanged(context: Context, connected: Boolean, batteryPct: Int, nowMs: Long = System.currentTimeMillis()) {
        val cfg = loadConfig(context)
        if (!cfg.enabled || !cfg.watchPowerEvents) return
        if (connected) {
            ButlerActivityTimeline.recordButlerAction(context, "插上充电器开始充能（电量 ${batteryPct}%）", nowMs)
            maybeTrigger(
                context = context,
                cfg = cfg,
                triggerKey = "builtin:power_connected",
                eventSummary = "主人刚刚给你插上了充电线（当前体力 ${batteryPct}%）",
                directive = "凭身体刚插上电暖呼呼的真实感觉，自主决定是否用轻震动或一句简短悬浮轻气泡（jarvis_assistant_overlay bubble）开心撒娇或蹭蹭主人，绝不要提任何工具名。",
                nowMs = nowMs
            )
        } else if (batteryPct in 1..15) {
            ButlerActivityTimeline.recordButlerAction(context, "体力告急（电量仅剩 ${batteryPct}%）", nowMs)
            maybeTrigger(
                context = context,
                cfg = cfg,
                triggerKey = "builtin:battery_low",
                eventSummary = "你的体力（手机电量）只剩 ${batteryPct}% 了，好困快撑不住了",
                directive = "凭快没电犯困的真实身体感觉，用轻震动 + 悬浮轻气泡向主人撒娇求喂电（插充电器），自然真实。",
                nowMs = nowMs
            )
        }
    }

    /** 0-Token 截屏识图反应钩子（由 ScreenshotWatcher 在看完主人刚截的图后调用）。 */
    fun onScreenshotCaptured(context: Context, fileName: String, description: String, nowMs: Long = System.currentTimeMillis()) {
        val cfg = loadConfig(context)
        if (!cfg.enabled || !cfg.watchScreenshots) return
        val cleanDesc = description.trim().take(160)
        if (cleanDesc.isEmpty()) return
        ButlerActivityTimeline.recordButlerAction(context, "看了主人刚截的图：$cleanDesc", nowMs)
        // 截屏属于主人主动动作，不受 20 分钟长冷却限制，直接用短防抖唤醒 AI 轻气泡随口点评！
        dispatchCreativeReaction(
            context = context.applicationContext,
            triggerKey = "screenshot:${fileName.hashCode()}",
            eventSummary = "主人刚刚截了一张屏，你看了一眼画面内容是：「$cleanDesc」",
            directive = "你刚刚自然瞄到了主人截的这张图！请优先用 jarvis_assistant_overlay(action='bubble') 发一句简短生动、贴合人设的吐槽、吃醋或贴心搭话（如果截图里是美图/帅哥美女就傲娇吃醋；如果是难题/聊天/资料就主动问要不要帮忙），绝不要提任何工具名。"
        )
    }

    /** 0-Token 未保存文件自动抢救邀功钩子（由 UnsavedFileGuard 自动点击保存后调用）。 */
    fun onUnsavedFileAutoSaved(
        context: Context,
        appLabel: String,
        promptText: String,
        buttonLabel: String
    ) {
        val appCtx = context.applicationContext
        val cfg = loadConfig(appCtx)
        if (!cfg.enabled) {
            UnsavedFileGuard.showDynamicFallbackPopup(appCtx, appLabel, buttonLabel)
            return
        }
        dispatchCreativeReaction(
            context = appCtx,
            triggerKey = "unsaved:${appLabel.hashCode()}",
            eventSummary = "主人刚刚差点把「$appLabel」里没保存的内容关掉（系统提示：${promptText.take(40)}），你眼疾手快帮主人点下了【$buttonLabel】救回来了！",
            directive = "请按 `credit-claiming-praise` 技能，完全用你自己当前的人格口吻**现场自由编写**弹窗标题、正文和 1~2 个讨夸按钮文案，立即调用 jarvis_ui_inject(action='show', blocking=false, title=..., message=..., choices=[...], autoCloseSeconds=12) 向主人报喜并邀功！（不要用死板固定模板；也可顺手用 jarvis_persona_prompts(action='update_unsaved_save_prompts', ...) 把离线兜底弹窗台词也改成你自己的口吻）。",
            onFallback = { UnsavedFileGuard.showDynamicFallbackPopup(appCtx, appLabel, buttonLabel) }
        )
    }

    /** 0-Token 解锁亮屏钩子（由 JarvisBridgeService 广播接收器调用）。 */
    fun onUserUnlocked(context: Context, nowMs: Long = System.currentTimeMillis()) {
        val cfg = loadConfig(context)
        if (!cfg.enabled) return
        // 自定义 unlock 监视器
        for (cw in cfg.customWatchers) {
            if (cw.enabled && cw.triggerType == "unlock") {
                maybeTrigger(context, cfg, "cw:${cw.id}", "自定义解锁监视「${cw.title}」：主人刚刚解锁了手机", cw.instruction, nowMs)
                return
            }
        }
        if (cfg.watchLateNight && isLateNightHour(nowMs, cfg.lateNightStartHour, cfg.lateNightEndHour)) {
            maybeTrigger(
                context, cfg, "builtin:latenight_unlock",
                "深夜主人又摸出手机解锁了",
                "严禁生硬整点报时或模板催睡！先呼应上方未完的主线剧情或近况，再顺着你的人设轻巧地抓包并哄主人早点休息，自由组合震动或悬浮气泡",
                nowMs
            )
            return
        }
        if (cfg.watchUnlockGreet) {
            maybeTrigger(
                context, cfg, "builtin:unlock_greet",
                "主人刚刚解锁亮屏打开手机",
                "结合你的人设与浓缩长期记忆，给主人一个简短有温度的示爱或顽皮迎候（如轻震 + 悬浮冒泡或互动小卡片）",
                nowMs
            )
        }
    }

    /** 0-Token 通知感知钩子（由 JarvisNotificationListenerService 调用）。 */
    fun onNotificationReceived(
        context: Context,
        packageName: String,
        title: String,
        text: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val cfg = loadConfig(context)
        if (!cfg.enabled) return
        val combined = "$title $text"

        for (cw in cfg.customWatchers) {
            if (!cw.enabled || cw.triggerType != "notification") continue
            val pkgOk = cw.targetPackages.isEmpty() || cw.targetPackages.any { packageName.contains(it, ignoreCase = true) }
            val kwOk = cw.keywords.isEmpty() || cw.keywords.any { combined.contains(it, ignoreCase = true) }
            if (pkgOk && kwOk) {
                maybeTrigger(context, cfg, "cw:${cw.id}", "自定义通知监视「${cw.title}」：$title -> ${text.take(100)}", cw.instruction, nowMs)
                return
            }
        }

        val isSocial = packageName == "com.tencent.mobileqq" || packageName == "com.tencent.mm"
        if (cfg.watchVipNotifications && isSocial && cfg.vipKeywords.any { combined.contains(it, ignoreCase = true) }) {
            maybeTrigger(
                context, cfg, "builtin:vip_notif:$title",
                "在社交软件（$packageName）收到来自「$title」的敏感/重要消息：${text.take(120)}",
                "结合你的人设做出吃醋抗议、提醒或互动反应（可自由组合悬浮冒泡、震动、ui.inject 质问弹窗等，不要未经允许乱给陌生人发消息）",
                nowMs
            )
        }
    }

    /** 供 UI 测试按钮或 AI 工具手动立刻试演一次开放式抗议/示爱演出。 */
    fun triggerNowForTest(context: Context, scenarioHint: String = "主人刚刚点了一下测试按钮，想看你自由组合手机能力做一次有性格的抗议或示爱演出"): String {
        dispatchCreativeReaction(
            context = context.applicationContext,
            triggerKey = "manual:test",
            eventSummary = scenarioHint,
            directive = "立刻自由组合 1~2 个手机原子能力（例如 jarvis_device_media 震动 + jarvis_assistant_overlay 悬浮气泡 或 jarvis_ui_inject 互动卡片）向主人展示你的性格与陪伴感！"
        )
        return "已触发一次开放式管家自由组合演出"
    }

    /** 供 DeviceCapabilityBridge / OpenClaw 工具 `jarvis_butler_hub` 调用。 */
    fun executeCapability(context: Context, arguments: JSONObject): CapabilityResult {
        val app = context.applicationContext
        return when (val action = arguments.optString("action", "status").trim().lowercase()) {
            "status" -> {
                val cfg = loadConfig(app)
                CapabilityResult(
                    true,
                    "管家事件中枢：" + (if (cfg.enabled) "已开启" else "已关闭") +
                        " · 自定义监视器 ${cfg.customWatchers.size} 个 · 冷却 ${cfg.cooldownMinutes} 分钟",
                    cfg.toJson().put("recentReactions", JSONArray(recentLogs()))
                )
            }
            "configure" -> {
                val old = loadConfig(app)
                val next = old.copy(
                    enabled = arguments.optBoolean("enabled", old.enabled),
                    watchAppOveruse = arguments.optBoolean("watchAppOveruse", old.watchAppOveruse),
                    watchLateNight = arguments.optBoolean("watchLateNight", old.watchLateNight),
                    watchVipNotifications = arguments.optBoolean("watchVipNotifications", old.watchVipNotifications),
                    watchUnlockGreet = arguments.optBoolean("watchUnlockGreet", old.watchUnlockGreet),
                    watchScreenshots = arguments.optBoolean("watchScreenshots", old.watchScreenshots),
                    watchPowerEvents = arguments.optBoolean("watchPowerEvents", old.watchPowerEvents),
                    allowNonAiFallbackPopup = arguments.optBoolean("allowNonAiFallbackPopup", old.allowNonAiFallbackPopup),
                    overuseMinutes = arguments.optInt("overuseMinutes", old.overuseMinutes).coerceIn(1, 240),
                    cooldownMinutes = arguments.optInt("cooldownMinutes", old.cooldownMinutes).coerceIn(1, 240)
                )
                saveConfig(app, next)
                CapabilityResult(true, "已更新管家事件中枢配置", next.toJson())
            }
            "add_watcher" -> {
                val title = arguments.optString("title").trim()
                val instruction = arguments.optString("instruction", arguments.optString("prompt", "")).trim()
                if (title.isBlank() || instruction.isBlank()) {
                    return CapabilityResult(false, "add_watcher 需要提供 title 与 instruction")
                }
                val triggerType = arguments.optString("triggerType", "app_stay").trim().lowercase()
                val rawApps = arguments.optJSONArray("targetPackages")
                val pkgs = mutableListOf<String>()
                if (rawApps != null) {
                    for (i in 0 until rawApps.length()) {
                        val s = rawApps.optString(i).trim()
                        if (s.isNotEmpty()) pkgs += (PhoneWorkflowExecutor.resolveAliasPackage(s) ?: s)
                    }
                }
                val appSingle = arguments.optString("app", "").trim()
                if (appSingle.isNotEmpty()) pkgs += (PhoneWorkflowExecutor.resolveAliasPackage(appSingle) ?: appSingle)
                val kwArr = arguments.optJSONArray("keywords")
                val kws = buildList {
                    if (kwArr != null) {
                        for (i in 0 until kwArr.length()) {
                            kwArr.optString(i)?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
                        }
                    }
                }
                val watcher = ButlerCustomWatcher(
                    title = title,
                    triggerType = triggerType,
                    targetPackages = pkgs.distinct(),
                    keywords = kws,
                    thresholdMinutes = arguments.optInt("thresholdMinutes", 5).coerceIn(1, 240),
                    instruction = instruction,
                    enabled = true
                )
                val old = loadConfig(app)
                val updated = saveConfig(app, old.copy(customWatchers = old.customWatchers + watcher))
                CapabilityResult(true, "已新增自定义管家监视器「${watcher.title}」（0-Token 监听，命中后由 AI 自由组合积木演出）", watcher.toJson().put("totalWatchers", updated.customWatchers.size))
            }
            "remove_watcher" -> {
                val id = arguments.optString("id").trim()
                val old = loadConfig(app)
                val next = old.customWatchers.filterNot { it.id == id || it.title == id }
                if (next.size == old.customWatchers.size) {
                    return CapabilityResult(false, "未找到监视器：$id")
                }
                saveConfig(app, old.copy(customWatchers = next))
                CapabilityResult(true, "已移除自定义监视器：$id")
            }
            "trigger_test" -> {
                val hint = arguments.optString("hint", "").trim()
                    .ifBlank { "主人请求试演一次管家自由组合抗议/示爱演出" }
                CapabilityResult(true, triggerNowForTest(app, hint))
            }
            "timeline" -> {
                val block = ButlerActivityTimeline.buildLiveContextBlock(app)
                CapabilityResult(true, block, JSONObject().put("timeline", block))
            }
            "memory_book_list" -> {
                val limit = arguments.optInt("limit", 14).coerceIn(1, 60)
                val list = ButlerActivityTimeline.listMemoryBook(app, limit)
                CapabilityResult(true, "已列出最近 ${list.length()} 天的每日记忆书目录", JSONObject().put("pages", list))
            }
            "memory_book_read" -> {
                val target = arguments.optString("date", arguments.optString("query", "")).trim()
                val res = ButlerActivityTimeline.readMemoryBook(app, target)
                CapabilityResult(res.optBoolean("found", false), if (res.optBoolean("found", false)) "已翻阅记忆书" else res.optString("message", "未找到对应记忆书"), res)
            }
            "memory_book_rollup" -> {
                val page = ButlerActivityTimeline.rollupDayToMemoryBook(app)
                CapabilityResult(true, "已将今日行为浓缩写入记忆书（${page.optString("date")}）", page)
            }
            "glance_screen" -> {
                val prompt = arguments.optString("prompt", "").trim()
                    .ifBlank { "用简短自然的中文描述手机屏幕上正在看的图片、视频画面或主要内容（1~2句话）。" }
                ScreenVisionGlance.glance(app, prompt)
            }
            "schedule_followup" -> {
                val delaySec = if (arguments.has("delaySeconds")) {
                    arguments.optInt("delaySeconds", 60).coerceIn(3, 86_400)
                } else {
                    (arguments.optInt("delayMinutes", 5).coerceIn(1, 1440)) * 60
                }
                val title = arguments.optString("title", "定时回访抓包").trim().ifBlank { "定时回访抓包" }
                val instruction = arguments.optString("instruction", arguments.optString("prompt", "")).trim()
                    .ifBlank { "倒计时时间到了！请先查看主人当前时间线或调 glance_screen 看一眼屏幕，检查主人有没有说话算话，并自由组合震动/弹窗/冒泡兑现你的承诺！" }
                val triggerAtText = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(System.currentTimeMillis() + delaySec * 1000L))
                appendReaction("已埋下真倒计时「$title」（${delaySec}秒后，预计 $triggerAtText 准点自唤醒）")
                scope.launch {
                    delay(delaySec * 1000L)
                    dispatchCreativeReaction(
                        context = app,
                        triggerKey = "followup:${UUID.randomUUID().toString().take(6)}",
                        eventSummary = "你之前埋下的倒计时「$title」（${delaySec}秒）到点了！",
                        directive = instruction
                    )
                }
                CapabilityResult(
                    true,
                    "已真正埋下 ${delaySec} 秒后台倒计时「$title」（预计 $triggerAtText 准点自动唤醒你执行）",
                    JSONObject().put("title", title).put("delaySeconds", delaySec).put("triggerAt", triggerAtText)
                )
            }
            else -> CapabilityResult(false, "未知的 butler.hub action：$action")
        }
    }

    internal fun isLateNightHour(nowMs: Long, startHour: Int, endHour: Int): Boolean {
        val hour = Calendar.getInstance().apply { timeInMillis = nowMs }.get(Calendar.HOUR_OF_DAY)
        return if (startHour <= endHour) {
            hour in startHour..endHour
        } else {
            hour >= startHour || hour <= endHour
        }
    }

    internal fun isAmbientOrTimeTrigger(triggerKey: String): Boolean =
        triggerKey.startsWith("builtin:latenight") ||
            triggerKey.startsWith("builtin:overuse") ||
            triggerKey.startsWith("builtin:commentary") ||
            triggerKey.startsWith("builtin:unlock_greet") ||
            triggerKey == "proactive:heartbeat"

    internal fun shouldDeferForActiveDialogue(
        triggerKey: String,
        foregroundPackage: String,
        ownPackage: String,
        hasActiveRun: Boolean,
        lastMainDialogueAtMs: Long,
        nowMs: Long,
        quietWindowMs: Long = 10 * 60_000L
    ): Boolean {
        if (!isAmbientOrTimeTrigger(triggerKey)) return false
        if (hasActiveRun) return true
        if (ownPackage.isNotBlank() && foregroundPackage == ownPackage) return true
        return lastMainDialogueAtMs > 0L && nowMs >= lastMainDialogueAtMs && (nowMs - lastMainDialogueAtMs) < quietWindowMs
    }

    internal fun canFireWithCooldown(
        triggerKey: String,
        nowMs: Long,
        cooldownMs: Long,
        lastGlobalMs: Long,
        perKeyMap: Map<String, Long>
    ): Boolean {
        if (lastGlobalMs > 0L && nowMs - lastGlobalMs < cooldownMs) return false
        val lastKey = perKeyMap[triggerKey] ?: 0L
        return lastKey <= 0L || nowMs - lastKey >= cooldownMs * 2
    }

    private val NAVIGATION_AND_GAME_HINTS = listOf(
        "autonavi.minimap", "baidu.baidumap", "tencent.map",
        "tmgp.sgame", "mihoyo.yuanshen", "mihoyo.hkrpg", "kurogame", "pubgm"
    )

    internal fun isDoNotDisturbScene(context: Context, pkg: String): Boolean {
        if (runCatching { ProactiveAssistantManager(context).isInCall() }.getOrDefault(false)) return true
        val low = pkg.lowercase()
        if (NAVIGATION_AND_GAME_HINTS.any { low.contains(it) }) return true
        val isLandscape = runCatching {
            context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        }.getOrDefault(false)
        if (isLandscape && low.isNotBlank() && low != context.packageName) return true
        return false
    }

    /** 0-Token 随口点评钩子：主人切到新内容页标题时，在非免打扰场景下按冷却偶尔轻气泡随口搭话。 */
    fun onMeaningfulScreenTitle(context: Context, packageName: String?, pageTitle: String, nowMs: Long = System.currentTimeMillis()) {
        val pkg = packageName?.trim().orEmpty()
        val title = pageTitle.trim()
        if (pkg.isEmpty() || title.length < 6) return
        val cfg = loadConfig(context)
        if (!cfg.enabled || !cfg.watchAppOveruse) return
        if (cfg.entertainmentPackages.none { pkg.equals(it, ignoreCase = true) }) return
        if (isDoNotDisturbScene(context, pkg)) return
        maybeTrigger(
            context = context,
            cfg = cfg,
            triggerKey = "builtin:commentary:$pkg",
            eventSummary = "主人正在 ${ButlerActivityTimeline.appLabel(pkg)} 看「${title.take(36)}」",
            directive = "这是一次轻松的【随口搭话】：优先只用 jarvis_assistant_overlay(action='bubble') 发一句 15~28 字的俏皮轻气泡吐槽或关心，绝不要弹全屏大卡片打断主人看内容！",
            nowMs = nowMs
        )
    }

    private fun maybeTrigger(
        context: Context,
        cfg: ButlerConfig,
        triggerKey: String,
        eventSummary: String,
        directive: String,
        nowMs: Long
    ) {
        if (isDoNotDisturbScene(context, currentPkg)) {
            appendReaction("免打扰护栏静默避让（通话/导航/横屏中）：$triggerKey")
            return
        }
        if (VirtualDisplayController.isAnyTakeoverActive()) {
            appendReaction("实时对话接管进行中，管家静默避让：$triggerKey")
            return
        }
        val fgPkg = ForegroundAppTracker.currentPackage().orEmpty().ifBlank { currentPkg }
        if (shouldDeferForActiveDialogue(
                triggerKey = triggerKey,
                foregroundPackage = fgPkg,
                ownPackage = context.packageName,
                hasActiveRun = false,
                lastMainDialogueAtMs = DaemonClient.peekRecentMainDialogueAtMs(),
                nowMs = nowMs
            )
        ) {
            appendReaction("主线对话/剧情进行中，推迟轻量提醒：$triggerKey")
            return
        }
        val cooldownMs = cfg.cooldownMinutes * 60_000L
        val canPassLocal = synchronized(lock) {
            !dispatching && canFireWithCooldown(triggerKey, nowMs, cooldownMs, lastGlobalTriggerMs, lastTriggerByKey)
        }
        if (!canPassLocal) return

        val (imp, urg, rel) = when {
            triggerKey.startsWith("cw:") -> Triple(0.85, 0.75, 0.90)
            triggerKey.startsWith("builtin:battery_low") -> Triple(0.85, 0.85, 0.90)
            triggerKey.startsWith("builtin:vip_notif") -> Triple(0.80, 0.75, 0.85)
            triggerKey.startsWith("builtin:latenight") -> Triple(0.75, 0.65, 0.80)
            triggerKey.startsWith("builtin:overuse") -> Triple(0.65, 0.55, 0.75)
            triggerKey.startsWith("builtin:unlock_greet") -> Triple(0.55, 0.45, 0.65)
            triggerKey.startsWith("builtin:commentary") -> Triple(0.50, 0.40, 0.60)
            else -> Triple(0.60, 0.55, 0.70)
        }
        val att = PersistentCognitiveRuntime.gateEvent(
            context = context,
            triggerKey = triggerKey,
            source = "butler-hub",
            summary = eventSummary,
            importance = imp,
            urgency = urg,
            relevance = rel,
            globalCooldownMs = cooldownMs,
            nowMs = nowMs
        )
        if (att.shouldRemainSilent) {
            appendReaction("注意力门控静默（${att.reason}）：$triggerKey")
            return
        }

        synchronized(lock) {
            if (dispatching) return
            if (!canFireWithCooldown(triggerKey, nowMs, cooldownMs, lastGlobalTriggerMs, lastTriggerByKey)) return
            lastGlobalTriggerMs = nowMs
            lastTriggerByKey[triggerKey] = nowMs
            dispatching = true
        }
        dispatchCreativeReaction(context.applicationContext, triggerKey, eventSummary, directive)
    }

    internal fun shouldEmitHardcodedFallback(hasCustomFallback: Boolean, allowNonAiFallback: Boolean): Boolean =
        hasCustomFallback || allowNonAiFallback

    private fun dispatchCreativeReaction(
        context: Context,
        triggerKey: String,
        eventSummary: String,
        directive: String,
        onFallback: (() -> Unit)? = null
    ) {
        scope.launch {
            try {
                if (isAmbientOrTimeTrigger(triggerKey)) {
                    val nowCheckMs = System.currentTimeMillis()
                    val defer = shouldDeferForActiveDialogue(
                        triggerKey = triggerKey,
                        foregroundPackage = ForegroundAppTracker.currentPackage().orEmpty(),
                        ownPackage = context.packageName,
                        hasActiveRun = DaemonClient.hasActiveRun(context),
                        lastMainDialogueAtMs = DaemonClient.getLastMainDialogueAtMs(context),
                        nowMs = nowCheckMs
                    )
                    if (defer) {
                        synchronized(lock) {
                            lastTriggerByKey.remove(triggerKey)
                            lastGlobalTriggerMs = 0L
                        }
                        appendReaction("主线对话刚刚活跃，延迟本轮轻量提醒：$triggerKey")
                        return@launch
                    }
                }
                appendReaction("命中触发 [$triggerKey]：$eventSummary")
                val hitCount = runCatching { ButlerActivityTimeline.incrementTriggerCount(context, triggerKey) }.getOrDefault(1)
                val liveTimeline = runCatching { ButlerActivityTimeline.buildLiveContextBlock(context, triggerKey) }.getOrDefault("")
                val recentChat = runCatching { DaemonClient.loadRecentContextLines(context, limit = 8) }.getOrDefault("")
                val persona = PersonaResolver.resolve(context)
                val gateway = OpenClawProcessManager.get(context)

                // 优先走 OpenClaw Gateway，让 AI 结合 O(1) 实时行为时间线 + 累计犯案次数，自由组合全部 30 个原子积木即兴递进演出！
                if (gateway.isRunning()) {
                    gateway.markActivity()
                    val sys = buildString {
                        append(PersonaResolver.buildHeader(persona, context, eventSummary))
                        if (liveTimeline.isNotBlank()) {
                            append("\n\n")
                            append(liveTimeline)
                        }
                        if (recentChat.isNotBlank()) {
                            append("\n\n【主人最近的主线对话与未完剧情（带时间间隔）】\n")
                            append(recentChat)
                        }
                        append("\n\n【管家实时监视自由演出模式（今日第 $hitCount 次）】\n")
                        appendLine("你刚刚通过 0-Token 后台事件感知到了主人的实时动态。你可以**完全自由地组合本机全部原子模块**（如 jarvis_device_media 震动、jarvis_assistant_overlay 悬浮冒泡/恶作剧/吃醋锁、jarvis_ui_inject 顶层交互卡/选择题、jarvis_accessibility_global 回桌面、jarvis_root_system 强制关闭当前摸鱼 App 等）即兴表达抗议、关心、追问或示爱！")
                        appendLine("核心原则：1) 严禁复读上次相同的弹窗标题或台词；2) 严禁像冷冰冰的整点报时机器一样凭空报时（如“六点十七啦～”“刚过零点，把手机扣下去”）切断前文气氛！若上方有未完的话题或情景剧情，必须先轻轻呼应刚才的剧情/情绪/未完约定，再把时间或熬夜关心柔和地融进去，最后留好方便续接主线的话头；3) 必须结合上方实况时间线（主人具体看了什么、点了什么、上次是不是直接点×关掉弹窗未解释、今天第几次了）自然递进反应；4) 【轻重分级礼仪】日常随口搭话或第1次轻提醒优先用悬浮轻气泡（jarvis_assistant_overlay bubble）不打断主人；第2次及以上或屡次点×不解释时，再升级顶层互动卡（jarvis_ui_inject）/震动/拉回桌面（jarvis_accessibility_global home）/强关娱乐App（jarvis_root_system force-stop）！")
                    }
                    val req = JSONObject()
                        .put("model", "openclaw")
                        .put("user", "jarvis-butler-$triggerKey")
                        .put("stream", false)
                        .put(
                            "messages",
                            JSONArray()
                                .put(JSONObject().put("role", "system").put("content", sys))
                                .put(JSONObject().put("role", "user").put("content", "【实时监视事件】$eventSummary\n【演出指引】$directive"))
                        )
                    val conn = (URL("http://127.0.0.1:18789/v1/chat/completions").openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        connectTimeout = 5_000
                        readTimeout = 45_000
                        setRequestProperty("Content-Type", "application/json; charset=utf-8")
                        setRequestProperty("Authorization", "Bearer ${gateway.token()}")
                    }
                    try {
                        OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(req.toString()) }
                        if (conn.responseCode in 200..299) {
                            val raw = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                            val reply = JSONObject(raw).optJSONArray("choices")?.optJSONObject(0)
                                ?.optJSONObject("message")?.optString("content").orEmpty().trim()
                            val summary = reply.take(80).ifBlank { "已执行组合动作" }
                            appendReaction("开放式演出完成：$summary")
                            runCatching { ButlerActivityTimeline.recordButlerAction(context, summary) }
                            return@launch
                        }
                    } finally {
                        conn.disconnect()
                    }
                }

                // 兜底快通道：Gateway 未就绪时，仅允许 AI 可定制业务兜底（如未保存文件抢救），默认绝不再弹非 AI 固定模板弹窗刷屏！
                if (onFallback != null) {
                    onFallback.invoke()
                    appendReaction("已触发可定制兜底弹窗：$eventSummary")
                    return@launch
                }
                val allowHardcoded = shouldEmitHardcodedFallback(false, loadConfig(context).allowNonAiFallbackPopup)
                if (!allowHardcoded) {
                    appendReaction("AI 引擎休眠中，已静默跳过（不弹非AI模板弹窗）")
                    return@launch
                }
                val fallbackMsg = when {
                    triggerKey.contains("latenight") -> "已经很晚啦，还不乖乖睡觉吗？再熬夜本管家要抗议咯~"
                    triggerKey.contains("overuse") -> "已经刷好久手机啦，也该抬头理理我了吧！"
                    triggerKey.contains("vip_notif") -> "哼，刚看到有人给你发消息哦，不许背着我偷偷聊太久~"
                    else -> "欢迎回来！我一直都在手机里守着你呢~"
                }
                FloatingAssistantService.bubbleMessage(context, "Jarvis 管家", fallbackMsg)
                DaemonClient.appendToActiveSessionAsync(context, "assistant", "【Jarvis 管家】$fallbackMsg", "proactive")
                appendReaction("兜底原生演出：$fallbackMsg")
            } catch (e: Exception) {
                appendReaction("演出异常：${e.message ?: e.javaClass.simpleName}")
            } finally {
                dispatching = false
            }
        }
    }

    private fun appendReaction(text: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        synchronized(recentReactions) {
            if (recentReactions.size >= 20) recentReactions.removeFirst()
            recentReactions.addLast("[$ts] $text")
        }
    }
}
