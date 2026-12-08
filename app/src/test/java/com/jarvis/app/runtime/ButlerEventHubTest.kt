package com.jarvis.app.runtime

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
}
