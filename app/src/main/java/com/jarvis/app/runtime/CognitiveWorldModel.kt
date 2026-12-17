package com.jarvis.app.runtime

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.BatteryManager
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class DeviceFacts(
    val batteryPercent: Int = -1,
    val charging: Boolean = false,
    val batteryTemperatureC: Double = Double.NaN,
    val thermalStatus: String = "unknown",
    val screenOn: Boolean = true,
    val keyguardLocked: Boolean = false,
    val inCall: Boolean = false,
    val ramTotalMb: Long = -1L,
    val ramAvailableMb: Long = -1L,
    val ramUsedPercent: Int = -1,
    val swapUsedMb: Long = 0L,
    val lowMemory: Boolean = false,
    val memoryPressure: String = "unknown",
    val cpuCores: Int = 0,
    val cpuUsagePercent: Int = -1,
    val cpuPressure: String = "unknown",
    val healthLevel: String = "unknown",
    val updatedAt: Long = 0L
) {
    fun isStale(nowMs: Long = System.currentTimeMillis(), maxAgeMs: Long = 180_000L): Boolean =
        updatedAt <= 0L || (nowMs - updatedAt) > maxAgeMs

    fun toJson(nowMs: Long = System.currentTimeMillis()): JSONObject = JSONObject()
        .put("batteryPercent", batteryPercent)
        .put("charging", charging)
        .put("batteryTemperatureC", if (batteryTemperatureC.isFinite()) batteryTemperatureC else JSONObject.NULL)
        .put("thermalStatus", thermalStatus)
        .put("screenOn", screenOn)
        .put("keyguardLocked", keyguardLocked)
        .put("inCall", inCall)
        .put("ramTotalMb", ramTotalMb)
        .put("ramAvailableMb", ramAvailableMb)
        .put("ramUsedPercent", ramUsedPercent)
        .put("swapUsedMb", swapUsedMb)
        .put("lowMemory", lowMemory)
        .put("memoryPressure", memoryPressure)
        .put("cpuCores", cpuCores)
        .put("cpuUsagePercent", cpuUsagePercent)
        .put("cpuPressure", cpuPressure)
        .put("healthLevel", healthLevel)
        .put("updatedAt", updatedAt)
        .put("stale", isStale(nowMs))
}

data class InteractionFacts(
    val foregroundApp: String = "",
    val foregroundSinceMs: Long = 0L,
    val lastInteractionAt: Long = 0L,
    val updatedAt: Long = 0L
) {
    fun idleDurationMs(nowMs: Long = System.currentTimeMillis()): Long =
        if (lastInteractionAt > 0L) (nowMs - lastInteractionAt).coerceAtLeast(0L) else 0L

    fun isStale(nowMs: Long = System.currentTimeMillis(), maxAgeMs: Long = 180_000L): Boolean =
        updatedAt <= 0L || (nowMs - updatedAt) > maxAgeMs

    fun toJson(nowMs: Long = System.currentTimeMillis()): JSONObject = JSONObject()
        .put("foregroundApp", foregroundApp)
        .put("foregroundSinceMs", foregroundSinceMs)
        .put("lastInteractionAt", lastInteractionAt)
        .put("idleDurationMs", idleDurationMs(nowMs))
        .put("updatedAt", updatedAt)
        .put("stale", isStale(nowMs))
}

data class VirtualDisplayFacts(
    val active: Boolean = false,
    val displayId: Int = -1,
    val activePackage: String = "",
    val takeoverRunning: Boolean = false,
    val takeoverApp: String = "",
    val takeoverTarget: String = "",
    val insideTargetChat: Boolean = false,
    val vdNodeCount: Int = 0,
    val lastDecision: String = "",
    val updatedAt: Long = 0L
) {
    fun isStale(nowMs: Long = System.currentTimeMillis(), maxAgeMs: Long = 180_000L): Boolean =
        updatedAt <= 0L || (nowMs - updatedAt) > maxAgeMs

    fun toJson(nowMs: Long = System.currentTimeMillis()): JSONObject = JSONObject()
        .put("active", active)
        .put("displayId", displayId)
        .put("activePackage", activePackage)
        .put("takeoverRunning", takeoverRunning)
        .put("takeoverApp", takeoverApp)
        .put("takeoverTarget", takeoverTarget)
        .put("insideTargetChat", insideTargetChat)
        .put("vdNodeCount", vdNodeCount)
        .put("lastDecision", lastDecision)
        .put("updatedAt", updatedAt)
        .put("stale", isStale(nowMs))
}

data class MoodVector(
    val positive: Double = 0.70,
    val concern: Double = 0.20,
    val playfulness: Double = 0.65,
    val focus: Double = 0.60,
    val energy: Double = 0.80,
    val updatedAt: Long = 0L
) {
    fun clamped(nowMs: Long = updatedAt): MoodVector = MoodVector(
        positive = positive.coerceIn(0.0, 1.0),
        concern = concern.coerceIn(0.0, 1.0),
        playfulness = playfulness.coerceIn(0.0, 1.0),
        focus = focus.coerceIn(0.0, 1.0),
        energy = energy.coerceIn(0.0, 1.0),
        updatedAt = nowMs
    )

    fun toJson(): JSONObject = JSONObject()
        .put("positive", positive)
        .put("concern", concern)
        .put("playfulness", playfulness)
        .put("focus", focus)
        .put("energy", energy)
        .put("updatedAt", updatedAt)
}

data class WorldEventSummary(
    val id: String,
    val type: String,
    val source: String,
    val summary: String,
    val importance: Double,
    val timestamp: Long
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("type", type)
        .put("source", source)
        .put("summary", summary)
        .put("importance", importance)
        .put("timestamp", timestamp)
}

data class SelfState(
    val currentFocus: String = "",
    val attentionSummary: String = "",
    val updatedAt: Long = 0L
) {
    fun toJson(): JSONObject = JSONObject()
        .put("currentFocus", currentFocus)
        .put("attentionSummary", attentionSummary)
        .put("updatedAt", updatedAt)
}

/**
 * 统一世界状态模型（CognitiveWorldModel）：
 * - Native 事件层写入带时间戳的客观现实事实（电量/温控/亮锁屏/通话/主屏与虚拟屏栈），带 stale 过期判定；
 * - Agent 仅可更新解释性的 selfState 与情绪向量 moodVector，绝不能改写真实设备或屏幕事实；
 * - 轻量节流原子落盘到 filesDir/jarvis/cognitive-world.json，供重启后恢复情境上下文。
 */
object CognitiveWorldModel {
    private val lock = Any()
    private const val MAX_EVENTS = 25
    private const val PERSIST_INTERVAL_MS = 15_000L

    private var loadedFromDisk = false
    private var lastPersistMs = 0L

    private var device = DeviceFacts()
    private var interaction = InteractionFacts()
    private var virtualDisplay = VirtualDisplayFacts()
    private var mood = MoodVector()
    private var self = SelfState()
    private val recentEvents = ArrayDeque<WorldEventSummary>()

    internal fun classifyThermalStatus(tempC: Double): String = when {
        !tempC.isFinite() || tempC <= 0.0 -> "unknown"
        tempC >= 42.5 -> "hot"
        tempC >= 38.0 -> "warm"
        else -> "normal"
    }

    internal fun resetForTest() = synchronized(lock) {
        loadedFromDisk = false
        lastPersistMs = 0L
        device = DeviceFacts()
        interaction = InteractionFacts()
        virtualDisplay = VirtualDisplayFacts()
        mood = MoodVector()
        self = SelfState()
        recentEvents.clear()
    }

    private fun worldFile(context: Context): File =
        File(context.applicationContext.filesDir, "jarvis/cognitive-world.json")

    private fun ensureLoadedLocked(context: Context?) {
        if (loadedFromDisk || context == null) return
        loadedFromDisk = true
        val file = worldFile(context)
        if (!file.isFile) return
        runCatching {
            val root = JSONObject(file.readText())
            root.optJSONObject("selfState")?.let { obj ->
                self = SelfState(
                    currentFocus = obj.optString("currentFocus", ""),
                    attentionSummary = obj.optString("attentionSummary", ""),
                    updatedAt = obj.optLong("updatedAt", 0L)
                )
            }
            root.optJSONObject("moodVector")?.let { obj ->
                mood = MoodVector(
                    positive = obj.optDouble("positive", 0.70),
                    concern = obj.optDouble("concern", 0.20),
                    playfulness = obj.optDouble("playfulness", 0.65),
                    focus = obj.optDouble("focus", 0.60),
                    energy = obj.optDouble("energy", 0.80),
                    updatedAt = obj.optLong("updatedAt", 0L)
                ).clamped()
            }
            root.optJSONArray("recentEvents")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val summary = obj.optString("summary").trim()
                    if (summary.isEmpty()) continue
                    if (recentEvents.size >= MAX_EVENTS) recentEvents.removeFirst()
                    recentEvents.addLast(
                        WorldEventSummary(
                            id = obj.optString("id").ifBlank { UUID.randomUUID().toString().take(8) },
                            type = obj.optString("type", "event"),
                            source = obj.optString("source", "native"),
                            summary = summary.take(160),
                            importance = obj.optDouble("importance", 0.5).coerceIn(0.0, 1.0),
                            timestamp = obj.optLong("timestamp", 0L)
                        )
                    )
                }
            }
        }
    }

    private fun persistLocked(context: Context?, force: Boolean, nowMs: Long) {
        val ctx = context ?: return
        if (!force && lastPersistMs > 0L && nowMs - lastPersistMs < PERSIST_INTERVAL_MS) return
        lastPersistMs = nowMs
        runCatching {
            val file = worldFile(ctx)
            file.parentFile?.mkdirs()
            val payload = snapshotJsonLocked(nowMs).toString(2)
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(payload)
            if (!tmp.renameTo(file)) {
                file.writeText(payload)
                tmp.delete()
            }
        }
    }

    fun refreshDeviceFacts(context: Context, nowMs: Long = System.currentTimeMillis()): DeviceFacts {
        val batteryIntent = runCatching {
            context.applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val bm = runCatching { context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager }.getOrNull()
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) {
            ((level * 100f) / scale).toInt().coerceIn(0, 100)
        } else {
            bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 } ?: -1
        }
        val plugged = batteryIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val charging = plugged > 0 || (bm?.isCharging == true)
        val rawTemp = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val tempC = if (rawTemp != Int.MIN_VALUE && rawTemp > 0) rawTemp / 10.0 else Double.NaN
        val thermal = classifyThermalStatus(tempC)

        val pm = runCatching { context.getSystemService(Context.POWER_SERVICE) as? PowerManager }.getOrNull()
        val screenOn = pm?.isInteractive ?: true
        val km = runCatching { context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager }.getOrNull()
        val locked = km?.isKeyguardLocked == true
        val am = runCatching { context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }.getOrNull()
        val inCall = am != null && (am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_IN_COMMUNICATION)

        val vitals = runCatching {
            SystemHealthManager.sampleVitals(context, tempC, thermal, allowQuickCpuWindow = false)
        }.getOrNull()

        synchronized(lock) {
            ensureLoadedLocked(context)
            device = DeviceFacts(
                batteryPercent = pct,
                charging = charging,
                batteryTemperatureC = tempC,
                thermalStatus = thermal,
                screenOn = screenOn,
                keyguardLocked = locked,
                inCall = inCall,
                ramTotalMb = vitals?.ramTotalMb ?: -1L,
                ramAvailableMb = vitals?.ramAvailableMb ?: -1L,
                ramUsedPercent = vitals?.ramUsedPercent ?: -1,
                swapUsedMb = vitals?.swapUsedMb ?: 0L,
                lowMemory = vitals?.lowMemory ?: false,
                memoryPressure = vitals?.memoryPressure ?: "unknown",
                cpuCores = vitals?.cpuCores ?: 0,
                cpuUsagePercent = vitals?.cpuUsagePercent ?: -1,
                cpuPressure = vitals?.cpuPressure ?: "unknown",
                healthLevel = vitals?.healthLevel ?: "unknown",
                updatedAt = nowMs
            )
            var nextEnergy = if (pct in 0..100) pct / 100.0 else mood.energy
            var nextConcern = mood.concern
            when (device.healthLevel) {
                "critical" -> {
                    nextEnergy = minOf(nextEnergy, 0.30)
                    nextConcern = maxOf(nextConcern, 0.70)
                }
                "danger" -> {
                    nextEnergy = minOf(nextEnergy, 0.45)
                    nextConcern = maxOf(nextConcern, 0.55)
                }
            }
            if (pct in 0..100 || device.healthLevel in setOf("critical", "danger")) {
                mood = mood.copy(energy = nextEnergy, concern = nextConcern, updatedAt = nowMs).clamped(nowMs)
            }
            persistLocked(context, force = false, nowMs = nowMs)
            return device
        }
    }

    fun recordPowerEvent(context: Context, connected: Boolean, batteryPct: Int, nowMs: Long = System.currentTimeMillis()) {
        val refreshed = refreshDeviceFacts(context, nowMs)
        val pct = if (batteryPct in 0..100) batteryPct else refreshed.batteryPercent
        synchronized(lock) {
            ensureLoadedLocked(context)
            device = device.copy(batteryPercent = pct, charging = connected, updatedAt = nowMs)
            appendEventLocked(
                type = if (connected) "device.power.connected" else "device.power.low",
                source = "android-native",
                summary = if (connected) "接入电源充电（${pct}%）" else "低电量提醒（${pct}%）",
                importance = if (connected) 0.5 else 0.85,
                nowMs = nowMs
            )
            persistLocked(context, force = true, nowMs = nowMs)
        }
    }

    fun recordScreenState(
        context: Context?,
        screenOn: Boolean,
        keyguardLocked: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ) = synchronized(lock) {
        ensureLoadedLocked(context)
        device = device.copy(screenOn = screenOn, keyguardLocked = keyguardLocked, updatedAt = nowMs)
        if (!screenOn) {
            appendEventLocked("device.screen.off", "android-native", "手机已息屏", 0.25, nowMs)
        } else if (!keyguardLocked) {
            interaction = interaction.copy(lastInteractionAt = nowMs, updatedAt = nowMs)
            appendEventLocked("device.screen.unlocked", "android-native", "主人已解锁亮屏", 0.55, nowMs)
        }
        persistLocked(context, force = false, nowMs = nowMs)
    }

    fun recordForegroundApp(context: Context, packageName: String, nowMs: Long = System.currentTimeMillis()) = synchronized(lock) {
        ensureLoadedLocked(context)
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return@synchronized
        val changed = !pkg.equals(interaction.foregroundApp, ignoreCase = true)
        interaction = interaction.copy(
            foregroundApp = pkg,
            foregroundSinceMs = if (changed) nowMs else interaction.foregroundSinceMs.takeIf { it > 0L } ?: nowMs,
            lastInteractionAt = nowMs,
            updatedAt = nowMs
        )
        if (changed) {
            appendEventLocked("interaction.foreground.changed", "accessibility", "主屏前台切换至 $pkg", 0.35, nowMs)
        }
        persistLocked(context, force = false, nowMs = nowMs)
    }

    fun recordVirtualDisplayState(
        context: Context?,
        active: Boolean,
        displayId: Int,
        activePackage: String,
        takeoverRunning: Boolean,
        takeoverApp: String,
        takeoverTarget: String,
        insideTargetChat: Boolean,
        vdNodeCount: Int,
        lastDecision: String,
        nowMs: Long = System.currentTimeMillis()
    ) = synchronized(lock) {
        ensureLoadedLocked(context)
        virtualDisplay = VirtualDisplayFacts(
            active = active,
            displayId = displayId,
            activePackage = activePackage,
            takeoverRunning = takeoverRunning,
            takeoverApp = takeoverApp,
            takeoverTarget = takeoverTarget,
            insideTargetChat = insideTargetChat,
            vdNodeCount = vdNodeCount,
            lastDecision = lastDecision.take(160),
            updatedAt = nowMs
        )
        persistLocked(context, force = false, nowMs = nowMs)
    }

    fun recordEventSummary(
        context: Context?,
        type: String,
        source: String,
        summary: String,
        importance: Double = 0.5,
        nowMs: Long = System.currentTimeMillis()
    ) = synchronized(lock) {
        ensureLoadedLocked(context)
        appendEventLocked(type, source, summary, importance, nowMs)
        persistLocked(context, force = false, nowMs = nowMs)
    }

    fun updateSelfState(
        context: Context?,
        currentFocus: String? = null,
        attentionSummary: String? = null,
        moodDelta: Map<String, Double> = emptyMap(),
        nowMs: Long = System.currentTimeMillis()
    ): SelfState = synchronized(lock) {
        ensureLoadedLocked(context)
        self = SelfState(
            currentFocus = currentFocus?.trim()?.take(160) ?: self.currentFocus,
            attentionSummary = attentionSummary?.trim()?.take(240) ?: self.attentionSummary,
            updatedAt = nowMs
        )
        if (moodDelta.isNotEmpty()) {
            mood = MoodVector(
                positive = mood.positive + (moodDelta["positive"] ?: 0.0),
                concern = mood.concern + (moodDelta["concern"] ?: 0.0),
                playfulness = mood.playfulness + (moodDelta["playfulness"] ?: 0.0),
                focus = mood.focus + (moodDelta["focus"] ?: 0.0),
                energy = mood.energy + (moodDelta["energy"] ?: 0.0),
                updatedAt = nowMs
            ).clamped(nowMs)
        }
        persistLocked(context, force = true, nowMs = nowMs)
        self
    }

    fun deviceFacts(): DeviceFacts = synchronized(lock) { device }
    fun interactionFacts(): InteractionFacts = synchronized(lock) { interaction }
    fun virtualDisplayFacts(): VirtualDisplayFacts = synchronized(lock) { virtualDisplay }
    fun selfState(): SelfState = synchronized(lock) { self }
    fun moodVector(): MoodVector = synchronized(lock) { mood }

    fun snapshotJson(context: Context? = null, nowMs: Long = System.currentTimeMillis()): JSONObject {
        if (context != null) {
            val needRefresh = synchronized(lock) { device.isStale(nowMs, 30_000L) }
            if (needRefresh) refreshDeviceFacts(context, nowMs)
        }
        return synchronized(lock) {
            ensureLoadedLocked(context)
            snapshotJsonLocked(nowMs)
        }
    }

    private fun appendEventLocked(type: String, source: String, summary: String, importance: Double, nowMs: Long) {
        val clean = summary.trim().take(160)
        if (clean.isEmpty()) return
        if (recentEvents.size >= MAX_EVENTS) recentEvents.removeFirst()
        recentEvents.addLast(
            WorldEventSummary(
                id = UUID.randomUUID().toString().take(8),
                type = type,
                source = source,
                summary = clean,
                importance = importance.coerceIn(0.0, 1.0),
                timestamp = nowMs
            )
        )
    }

    private fun snapshotJsonLocked(nowMs: Long): JSONObject {
        val eventsArr = JSONArray()
        recentEvents.forEach { eventsArr.put(it.toJson()) }
        return JSONObject()
            .put("device", device.toJson(nowMs))
            .put("interaction", interaction.toJson(nowMs))
            .put("virtualDisplay", virtualDisplay.toJson(nowMs))
            .put("moodVector", mood.toJson())
            .put("selfState", self.toJson())
            .put("recentEvents", eventsArr)
            .put("updatedAt", nowMs)
    }
}
