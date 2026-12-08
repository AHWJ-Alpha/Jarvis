package com.jarvis.app.runtime

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PersistentCognitiveRuntimeTest {

    @Before
    fun resetWorld() {
        CognitiveWorldModel.resetForTest()
    }

    @Test
    fun tracksWorldModelFactsStalenessAndSelfStateIsolation() {
        assertEquals("unknown", CognitiveWorldModel.classifyThermalStatus(Double.NaN))
        assertEquals("normal", CognitiveWorldModel.classifyThermalStatus(34.5))
        assertEquals("warm", CognitiveWorldModel.classifyThermalStatus(39.2))
        assertEquals("hot", CognitiveWorldModel.classifyThermalStatus(43.5))

        val now = 1_000_000L
        assertTrue(CognitiveWorldModel.deviceFacts().isStale(now))

        CognitiveWorldModel.recordScreenState(null, screenOn = false, keyguardLocked = true, nowMs = now)
        assertFalse(CognitiveWorldModel.deviceFacts().isStale(now + 10_000L))
        assertTrue(CognitiveWorldModel.deviceFacts().isStale(now + 200_000L))
        assertFalse(CognitiveWorldModel.deviceFacts().screenOn)

        // selfState / mood update must NEVER mutate native device facts
        val self = CognitiveWorldModel.updateSelfState(
            context = null,
            currentFocus = "值守QQ五人群",
            attentionSummary = "群里很安静",
            moodDelta = mapOf("playfulness" to 0.15, "energy" to 5.0),
            nowMs = now + 1000L
        )
        assertEquals("值守QQ五人群", self.currentFocus)
        assertEquals(1.0, CognitiveWorldModel.moodVector().energy, 0.0001)
        assertFalse(CognitiveWorldModel.deviceFacts().screenOn)
    }

    @Test
    fun persistsIntentionsAcrossStoreReloadAndFiltersRecoverableTakeovers() {
        val dir = Files.createTempDirectory("jarvis-intentions-test").toFile()
        val file = File(dir, "cognitive-intentions.json")
        val store1 = IntentionStore(file)
        val now = 2_000_000L

        store1.upsert(
            CognitiveIntention(
                id = "takeover:com.tencent.mobileqq",
                kind = "virtual_takeover",
                goal = "陪群友聊天",
                priority = 5,
                status = IntentionStatus.ACTIVE,
                app = "QQ",
                packageName = "com.tencent.mobileqq",
                target = "暗黑无界、伸个懒腰先",
                deadlineAt = now + 600_000L,
                updatedAt = now,
                autoResume = true
            )
        )
        store1.upsert(
            CognitiveIntention(
                id = "takeover:cancelled",
                kind = "virtual_takeover",
                goal = "已取消的任务",
                status = IntentionStatus.CANCELLED,
                app = "B站",
                packageName = "tv.danmaku.bili",
                deadlineAt = now + 600_000L,
                autoResume = false
            )
        )
        store1.upsert(
            CognitiveIntention(
                id = "takeover:expired",
                kind = "virtual_takeover",
                goal = "已过期任务",
                status = IntentionStatus.ACTIVE,
                app = "酷安",
                packageName = "com.coolapk.market",
                deadlineAt = now - 10_000L,
                autoResume = true
            )
        )

        val store2 = IntentionStore(file)
        assertEquals(3, store2.list().size)
        val recoverable = store2.recoverableTakeovers(now)
        assertEquals(1, recoverable.size)
        assertEquals("takeover:com.tencent.mobileqq", recoverable.first().id)

        store2.updateStatus("takeover:com.tencent.mobileqq", IntentionStatus.PAUSED, checkpointNote = "用户暂停", autoResume = false, nowMs = now + 1000L)
        assertEquals(0, store2.recoverableTakeovers(now + 2000L).size)
        dir.deleteRecursively()
    }

    @Test
    fun attentionGateScoresDedupsThrottlesAndRespectsUrgentOverrides() {
        val now = 5_000_000L
        val cooldown = 20 * 60_000L

        // Normal acceptable event
        val ok = PersistentCognitiveRuntime.evaluateAttention(
            triggerKey = "builtin:vip",
            importance = 0.80,
            urgency = 0.70,
            relevance = 0.85,
            nowMs = now,
            inCall = false,
            batteryPercent = 70,
            charging = false,
            batteryTemperatureC = 33.0,
            lastGlobalActMs = 0L,
            lastKeyActMs = 0L,
            globalCooldownMs = cooldown
        )
        assertTrue(ok.shouldAct)
        assertFalse(ok.shouldRemainSilent)

        // Duplicate recent trigger -> dismissed
        val dup = PersistentCognitiveRuntime.evaluateAttention(
            triggerKey = "builtin:vip",
            importance = 0.80,
            urgency = 0.70,
            relevance = 0.85,
            nowMs = now,
            inCall = false,
            batteryPercent = 70,
            charging = false,
            batteryTemperatureC = 33.0,
            lastGlobalActMs = 0L,
            lastKeyActMs = now - 20_000L,
            globalCooldownMs = cooldown
        )
        assertFalse(dup.shouldAct)
        assertEquals("duplicate_recent", dup.reason)

        // Low battery & not charging -> deferred
        val lowBat = PersistentCognitiveRuntime.evaluateAttention(
            triggerKey = "builtin:overuse",
            importance = 0.70,
            urgency = 0.60,
            relevance = 0.70,
            nowMs = now,
            inCall = false,
            batteryPercent = 10,
            charging = false,
            batteryTemperatureC = 33.0,
            lastGlobalActMs = 0L,
            lastKeyActMs = 0L,
            globalCooldownMs = cooldown
        )
        assertFalse(lowBat.shouldAct)
        assertEquals("low_battery_throttle", lowBat.reason)

        // Thermal throttle at >=43C
        val hot = PersistentCognitiveRuntime.evaluateAttention(
            triggerKey = "builtin:overuse",
            importance = 0.70,
            urgency = 0.60,
            relevance = 0.70,
            nowMs = now,
            inCall = false,
            batteryPercent = 80,
            charging = true,
            batteryTemperatureC = 43.2,
            lastGlobalActMs = 0L,
            lastKeyActMs = 0L,
            globalCooldownMs = cooldown
        )
        assertFalse(hot.shouldAct)
        assertEquals("thermal_throttle", hot.reason)

        // Urgent message overrides low battery & cooldown
        val urgent = PersistentCognitiveRuntime.evaluateAttention(
            triggerKey = "cw:urgent",
            importance = 0.90,
            urgency = 0.96,
            relevance = 0.95,
            nowMs = now,
            inCall = false,
            batteryPercent = 10,
            charging = false,
            batteryTemperatureC = 44.0,
            lastGlobalActMs = now - 10_000L,
            lastKeyActMs = now - 5_000L,
            globalCooldownMs = cooldown
        )
        assertTrue(urgent.shouldAct)

        // In call always defers
        val inCall = PersistentCognitiveRuntime.evaluateAttention(
            triggerKey = "cw:urgent",
            importance = 1.0,
            urgency = 1.0,
            relevance = 1.0,
            nowMs = now,
            inCall = true,
            batteryPercent = 90,
            charging = false,
            batteryTemperatureC = 32.0,
            lastGlobalActMs = 0L,
            lastKeyActMs = 0L,
            globalCooldownMs = cooldown
        )
        assertFalse(inCall.shouldAct)
        assertEquals("in_call_dnd", inCall.reason)
    }

    @Test
    fun enforcesFiveTierToolRiskPolicy() {
        assertEquals(ToolRiskTier.READ, PersistentCognitiveRuntime.classifyCapabilityRisk("device.info"))
        assertEquals(ToolRiskTier.READ, PersistentCognitiveRuntime.classifyCapabilityRisk("virtual.screen", JSONObject().put("action", "inspect")))
        assertEquals(ToolRiskTier.LOW, PersistentCognitiveRuntime.classifyCapabilityRisk("assistant.overlay"))
        assertEquals(ToolRiskTier.REVERSIBLE, PersistentCognitiveRuntime.classifyCapabilityRisk("app.settings"))
        assertEquals(ToolRiskTier.EXTERNAL, PersistentCognitiveRuntime.classifyCapabilityRisk("phone.action", JSONObject().put("action", "send_message")))
        assertEquals(ToolRiskTier.EXTERNAL, PersistentCognitiveRuntime.classifyCapabilityRisk("virtual.screen", JSONObject().put("action", "start_takeover")))
        assertEquals(ToolRiskTier.HIGH, PersistentCognitiveRuntime.classifyCapabilityRisk("root.exec"))

        val strictExternal = ToolPolicyConfig(requireConfirmExternal = true, requireConfirmHigh = false, allowAutonomousTakeover = true)
        val extBlocked = PersistentCognitiveRuntime.evaluateToolPolicy("phone.action", JSONObject().put("action", "send_message"), strictExternal, approved = false)
        assertFalse(extBlocked.allowed)
        assertTrue(extBlocked.requiresConfirmation)
        val extApproved = PersistentCognitiveRuntime.evaluateToolPolicy("phone.action", JSONObject().put("action", "send_message"), strictExternal, approved = true)
        assertTrue(extApproved.allowed)

        val noTakeover = ToolPolicyConfig(allowAutonomousTakeover = false)
        val takeoverBlocked = PersistentCognitiveRuntime.evaluateToolPolicy("virtual.screen", JSONObject().put("action", "start_takeover"), noTakeover, approved = false)
        assertFalse(takeoverBlocked.allowed)
    }

    @Test
    fun enforcesTakeoverRecoveryThermalAndLowBatteryGuards() {
        assertTrue(PersistentCognitiveRuntime.shouldAllowTakeoverRecovery(batteryTempC = 36.0, batteryPercent = 65, charging = false))
        assertTrue(PersistentCognitiveRuntime.shouldAllowTakeoverRecovery(batteryTempC = Double.NaN, batteryPercent = 10, charging = true))
        assertFalse(PersistentCognitiveRuntime.shouldAllowTakeoverRecovery(batteryTempC = 43.0, batteryPercent = 80, charging = true))
        assertFalse(PersistentCognitiveRuntime.shouldAllowTakeoverRecovery(batteryTempC = 47.0, batteryPercent = 50, charging = false))
        assertFalse(PersistentCognitiveRuntime.shouldAllowTakeoverRecovery(batteryTempC = 35.0, batteryPercent = 10, charging = false))

        // Verify global stop pattern cancels active virtual_takeover intentions without leaving orphans
        val dir = Files.createTempDirectory("jarvis-cog-stop-test").toFile()
        val store = IntentionStore(File(dir, "cognitive-intentions.json"))
        store.upsert(
            CognitiveIntention(
                id = "takeover:com.tencent.mobileqq",
                kind = "virtual_takeover",
                goal = "监控群聊",
                status = IntentionStatus.ACTIVE,
                packageName = "com.tencent.mobileqq",
                autoResume = true
            )
        )
        store.list()
            .filter { it.kind == "virtual_takeover" && (it.status == IntentionStatus.ACTIVE || it.status == IntentionStatus.WAITING) }
            .forEach { intent ->
                store.updateStatus(intent.id, IntentionStatus.CANCELLED, checkpointNote = "全局停止", autoResume = false)
            }
        assertTrue(store.recoverableTakeovers().isEmpty())
        assertEquals(IntentionStatus.CANCELLED, store.get("takeover:com.tencent.mobileqq")?.status)
    }
}
