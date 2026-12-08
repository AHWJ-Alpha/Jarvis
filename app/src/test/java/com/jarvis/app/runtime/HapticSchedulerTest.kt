package com.jarvis.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HapticSchedulerTest {
    @Test
    fun allNamedLinearMotorSpecsStayCrispWithoutRotorLongBuzzes() {
        val names = listOf("tick", "click", "confirm", "heavy", "pulse", "heartbeat", "purr", "spooky")
        for (name in names) {
            val spec = HapticScheduler.buildSpec(name)
            assertEquals("$name length mismatch", spec.timingsMs.size, spec.amplitudes.size)
            assertTrue("$name needs at least one active step", spec.amplitudes.any { it > 0 })
            for (i in spec.timingsMs.indices) {
                if (spec.amplitudes[i] > 0) {
                    assertTrue(
                        "$name active step $i (${spec.timingsMs[i]}ms) exceeds linear crisp cap",
                        spec.timingsMs[i] in 1L..30L
                    )
                }
            }
        }
        assertNotNull(HapticScheduler.buildSpec("tick").prebakedEffectId)
        assertNotNull(HapticScheduler.buildSpec("click").prebakedEffectId)
        assertNotNull(HapticScheduler.buildSpec("confirm").prebakedEffectId)
        assertNotNull(HapticScheduler.buildSpec("heavy").prebakedEffectId)
    }

    @Test
    fun rhythmicEnvelopesVaryAmplitudesAndKeepPurrGentle() {
        for (name in listOf("heartbeat", "purr", "spooky")) {
            val distinct = HapticScheduler.buildSpec(name).amplitudes.filter { it > 0 }.distinct()
            assertTrue("$name should vary non-zero amplitudes (>=3), got $distinct", distinct.size >= 3)
        }
        val purrMax = HapticScheduler.buildSpec("purr").amplitudes.maxOrNull() ?: 0
        assertTrue("purr amplitude should stay gentle (<=120), got $purrMax", purrMax <= 120)
    }

    @Test
    fun oversizedCustomDurationIsShapedIntoCrispEnvelope() {
        val shaped = HapticScheduler.buildSpec("", durationMs = 5000L)
        assertEquals(shaped.timingsMs.size, shaped.amplitudes.size)
        for (i in shaped.timingsMs.indices) {
            if (shaped.amplitudes[i] > 0) {
                assertTrue("shaped step exceeds 30ms: ${shaped.timingsMs[i]}", shaped.timingsMs[i] <= 30L)
            }
        }
    }

    @Test
    fun coalescesRapidUiTicksAndBackToBackAiPatterns() {
        assertTrue(HapticScheduler.shouldThrottle(nowMs = 1020L, lastMs = 1000L, isUiTick = true))
        assertFalse(HapticScheduler.shouldThrottle(nowMs = 1035L, lastMs = 1000L, isUiTick = true))

        assertTrue(HapticScheduler.shouldThrottle(nowMs = 2300L, lastMs = 2000L, isUiTick = false))
        assertFalse(HapticScheduler.shouldThrottle(nowMs = 2500L, lastMs = 2000L, isUiTick = false))
    }
}
