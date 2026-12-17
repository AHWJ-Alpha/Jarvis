package com.jarvis.app.runtime

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class ButlerEventHubTest {

    @Test
    fun enforcesGlobalAndPerKeyCooldownsAndLateNightWindow() {
        val now = 10_000_000L
        val cooldown = 20 * 60_000L

        // Cold start: allowed
        assertTrue(ButlerEventHub.canFireWithCooldown("builtin:overuse", now, cooldown, 0L, emptyMap()))

        // Within global cooldown: blocked
        assertFalse(ButlerEventHub.canFireWithCooldown("builtin:unlock", now, cooldown, now - 60_000L, emptyMap()))

        // Past global cooldown, within 2x per-key cooldown: blocked for same key, allowed for different key
        val pastGlobal = now - cooldown - 10_000L
        val map = mapOf("builtin:overuse" to pastGlobal)
        assertFalse(ButlerEventHub.canFireWithCooldown("builtin:overuse", now, cooldown, pastGlobal, map))
        assertTrue(ButlerEventHub.canFireWithCooldown("builtin:unlock", now, cooldown, pastGlobal, map))

        // Late-night hour check (0:00..5:00)
        val cal2am = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, 2); set(Calendar.MINUTE, 15) }
        val cal2pm = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, 14); set(Calendar.MINUTE, 15) }
        assertTrue(ButlerEventHub.isLateNightHour(cal2am.timeInMillis, 0, 5))
        assertFalse(ButlerEventHub.isLateNightHour(cal2pm.timeInMillis, 0, 5))
    }

    @Test
    fun defaultsAndMigratesUnlockPowerAndNonAiFallbackPopupsOff() {
        val def = ButlerConfig()
        assertFalse(def.watchUnlockGreet)
        assertFalse(def.watchPowerEvents)
        assertFalse(def.allowNonAiFallbackPopup)
        assertEquals(ButlerConfig.CURRENT_CONFIG_VERSION, def.configVersion)

        // Legacy v1 config on existing phones had watchUnlockGreet=true and customWatchers;
        // v2 migration turns off non-AI screen/power spam while preserving customWatchers.
        val legacyJson = JSONObject()
            .put("enabled", true)
            .put("watchUnlockGreet", true)
            .put("customWatchers", JSONArray().put(
                JSONObject()
                    .put("id", "w1")
                    .put("title", "自定义规则")
                    .put("triggerType", "app_open")
                    .put("instruction", "提醒一下")
            ))
        val migrated = ButlerConfig.fromJson(legacyJson)
        assertFalse(migrated.watchUnlockGreet)
        assertFalse(migrated.watchPowerEvents)
        assertFalse(migrated.allowNonAiFallbackPopup)
        assertEquals(1, migrated.customWatchers.size)

        // Explicit v2 opt-in stays respected
        val explicitV2 = ButlerConfig.fromJson(
            JSONObject()
                .put("configVersion", 2)
                .put("watchUnlockGreet", true)
                .put("watchPowerEvents", true)
        )
        assertTrue(explicitV2.watchUnlockGreet)
        assertTrue(explicitV2.watchPowerEvents)

        // Hardcoded fallback requires explicit allowNonAiFallback or custom callback
        assertFalse(ButlerEventHub.shouldEmitHardcodedFallback(hasCustomFallback = false, allowNonAiFallback = false))
        assertTrue(ButlerEventHub.shouldEmitHardcodedFallback(hasCustomFallback = true, allowNonAiFallback = false))
        assertTrue(ButlerEventHub.shouldEmitHardcodedFallback(hasCustomFallback = false, allowNonAiFallback = true))
    }

    @Test
    fun defersAmbientTimeRemindersDuringActiveDialogueWithoutBlockingUrgentTriggers() {
        val now = 20_000_000L
        // 1. Inside Jarvis app -> defer ambient/time/heartbeat triggers
        assertTrue(
            ButlerEventHub.shouldDeferForActiveDialogue(
                triggerKey = "builtin:latenight",
                foregroundPackage = "com.jarvis.app",
                ownPackage = "com.jarvis.app",
                hasActiveRun = false,
                lastMainDialogueAtMs = 0L,
                nowMs = now
            )
        )
        // 2. Active generation running -> defer
        assertTrue(
            ButlerEventHub.shouldDeferForActiveDialogue(
                triggerKey = "proactive:heartbeat",
                foregroundPackage = "com.tencent.mobileqq",
                ownPackage = "com.jarvis.app",
                hasActiveRun = true,
                lastMainDialogueAtMs = 0L,
                nowMs = now
            )
        )
        // 3. Recent main-plot chat within 10 minutes -> defer
        assertTrue(
            ButlerEventHub.shouldDeferForActiveDialogue(
                triggerKey = "builtin:overuse:tv.danmaku.bili",
                foregroundPackage = "tv.danmaku.bili",
                ownPackage = "com.jarvis.app",
                hasActiveRun = false,
                lastMainDialogueAtMs = now - 3 * 60_000L,
                nowMs = now
            )
        )
        // 4. Past quiet window and in another app -> allow
        assertFalse(
            ButlerEventHub.shouldDeferForActiveDialogue(
                triggerKey = "builtin:latenight",
                foregroundPackage = "com.tencent.mobileqq",
                ownPackage = "com.jarvis.app",
                hasActiveRun = false,
                lastMainDialogueAtMs = now - 25 * 60_000L,
                nowMs = now
            )
        )
        // 5. Urgent/explicit watchers must NOT be suppressed by recent chat
        for (urgentKey in listOf("builtin:battery_low", "cw:2380beff", "builtin:vip_notif:boss")) {
            assertFalse(
                ButlerEventHub.shouldDeferForActiveDialogue(
                    triggerKey = urgentKey,
                    foregroundPackage = "com.jarvis.app",
                    ownPackage = "com.jarvis.app",
                    hasActiveRun = false,
                    lastMainDialogueAtMs = now - 30_000L,
                    nowMs = now
                )
            )
        }
    }

    @Test
    fun extractRecentDialogueMetaSeparatesAmbientSpamAndPreservesLastMainTimestamp() {
        val now = 1_797_300_000_000L
        val arr = JSONArray()
            .put(JSONObject().put("role", "user").put("source", "app").put("content", "继续刚才的剧情").put("createdAt", now - 40 * 60_000L))
            .put(JSONObject().put("role", "assistant").put("source", "app").put("content", "好呀，接着刚才说……").put("createdAt", now - 35 * 60_000L))
            .put(JSONObject().put("role", "assistant").put("source", "popup").put("content", "别偷看B站").put("createdAt", now - 20 * 60_000L))
            .put(JSONObject().put("role", "user").put("source", "popup").put("content", "回来啦").put("createdAt", now - 19 * 60_000L))
            .put(JSONObject().put("role", "assistant").put("source", "bubble").put("content", "刚过零点，早点睡").put("createdAt", now - 2 * 60_000L))
            .put(JSONObject().put("role", "assistant").put("source", "proactive").put("content", "欢迎回来").put("createdAt", now - 60_000L))

        val meta = DaemonClient.extractRecentDialogueMeta(arr, limit = 8, nowMs = now)
        assertEquals(4, meta.mainLines.size)
        assertTrue(meta.mainLines[0].contains("[40分钟前] 用户：继续刚才的剧情"))
        assertTrue(meta.mainLines[2].contains("别偷看B站"))
        assertTrue(meta.mainLines[3].contains("回来啦"))
        assertEquals(2, meta.ambientLines.size)
        assertTrue(meta.ambientLines[0].contains("气泡提醒"))
        assertTrue(meta.ambientLines[1].contains("主动提示"))
        // Latest main-thread turn is the paired popup reply at now - 19m, NOT the later bubble/proactive messages
        assertEquals(now - 19 * 60_000L, meta.lastMainTurnAtMs)
    }
}
