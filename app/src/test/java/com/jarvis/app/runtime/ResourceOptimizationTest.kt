package com.jarvis.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ResourceOptimizationTest {

    @Test
    fun openClawMemoryGovernorHandlesRssIdleAndActiveWork() {
        val sampleStatus = """
            Name:   node
            State:  S (sleeping)
            VmPeak:  1245600 kB
            VmSize:  1200000 kB
            VmRSS:   540672 kB
        """.trimIndent()
        assertEquals(540_672L, OpenClawProcessManager.parseVmRssKbFromProcStatus(sampleStatus))
        assertEquals(-1L, OpenClawProcessManager.parseVmRssKbFromProcStatus("no rss field"))

        // Active work never restarts or sleeps
        assertEquals(
            OpenClawProcessManager.MemoryAction.KEEP,
            OpenClawProcessManager.decideMemoryAction(
                rssMb = 900L,
                idleMs = 60 * 60_000L,
                screenOn = false,
                hasActiveWork = true
            )
        )

        // Screen-off idle >= 3m -> IDLE_SLEEP
        assertEquals(
            OpenClawProcessManager.MemoryAction.IDLE_SLEEP,
            OpenClawProcessManager.decideMemoryAction(
                rssMb = 250L,
                idleMs = 4 * 60_000L,
                screenOn = false,
                hasActiveWork = false
            )
        )

        // Healthy baseline (750 MB) & screen-on idle < 12m -> KEEP
        assertEquals(
            OpenClawProcessManager.MemoryAction.KEEP,
            OpenClawProcessManager.decideMemoryAction(
                rssMb = 750L,
                idleMs = 6 * 60_000L,
                screenOn = true,
                hasActiveWork = false
            )
        )

        // High RSS immediately after boot (idleMs < 3m) -> KEEP (no thrash loop)
        assertEquals(
            OpenClawProcessManager.MemoryAction.KEEP,
            OpenClawProcessManager.decideMemoryAction(
                rssMb = 1200L,
                idleMs = 45_000L,
                screenOn = true,
                hasActiveWork = false
            )
        )

        // High RSS during 15m recycle cooldown -> KEEP
        assertEquals(
            OpenClawProcessManager.MemoryAction.KEEP,
            OpenClawProcessManager.decideMemoryAction(
                rssMb = 1200L,
                idleMs = 4 * 60_000L,
                screenOn = true,
                hasActiveWork = false,
                sinceLastRecycleMs = 5 * 60_000L
            )
        )

        // Screen-on idle >= 12m -> IDLE_SLEEP
        assertEquals(
            OpenClawProcessManager.MemoryAction.IDLE_SLEEP,
            OpenClawProcessManager.decideMemoryAction(
                rssMb = 750L,
                idleMs = 13 * 60_000L,
                screenOn = true,
                hasActiveWork = false
            )
        )

        // High RSS >= 1150 MB after boot grace and cooldown -> RECYCLE_RESTART
        assertEquals(
            OpenClawProcessManager.MemoryAction.RECYCLE_RESTART,
            OpenClawProcessManager.decideMemoryAction(
                rssMb = 1200L,
                idleMs = 4 * 60_000L,
                screenOn = true,
                hasActiveWork = false,
                sinceLastRecycleMs = 20 * 60_000L
            )
        )
    }

    @Test
    fun daemonEngineReaderAndWebViewIdleTrimWorkCleanly() {
        val dir = Files.createTempDirectory("jarvis-opt-engine-").toFile()
        try {
            assertEquals("openclaw", JarvisDaemonProcessManager.readConfiguredEngine(dir))
            File(dir, "settings.json").writeText("""{"engine":"native_loop"}""")
            assertEquals("native_loop", JarvisDaemonProcessManager.readConfiguredEngine(dir))
        } finally {
            dir.deleteRecursively()
        }

        val now = 1_000_000L
        assertFalse(JarvisWebBrowserManager.shouldTrimWebView(hasWebView = false, hasVisibleActivity = false, lastUsedAtMs = now - 600_000L, nowMs = now, idleTimeoutMs = 300_000L))
        assertFalse(JarvisWebBrowserManager.shouldTrimWebView(hasWebView = true, hasVisibleActivity = true, lastUsedAtMs = now - 600_000L, nowMs = now, idleTimeoutMs = 300_000L))
        assertFalse(JarvisWebBrowserManager.shouldTrimWebView(hasWebView = true, hasVisibleActivity = false, lastUsedAtMs = now - 120_000L, nowMs = now, idleTimeoutMs = 300_000L))
        assertTrue(JarvisWebBrowserManager.shouldTrimWebView(hasWebView = true, hasVisibleActivity = false, lastUsedAtMs = now - 360_000L, nowMs = now, idleTimeoutMs = 300_000L))
    }

    @Test
    fun rootWatchdogScriptAvoidsBusyPollingAndDeduplicatesUserZero() {
        val script = RootSystemController.buildWatchdogServiceScript(
            pkg = "com.jarvis.app",
            a11yComp = "com.jarvis.app/.Accessibility",
            notifComp = "com.jarvis.app/.Notif",
            bridgeComp = "com.jarvis.app/.Bridge",
            userId = 0
        )
        assertTrue(script.contains("sleep 180"))
        assertFalse(script.contains("sleep 45"))
        assertTrue(script.contains("echo 60 > /proc/sys/vm/swappiness"))
        assertTrue(script.contains("pidof \"com.jarvis.app:daemon\""))
        assertEquals(1, Regex("grant_once_for_user 0").findAll(script).count())
        assertEquals(1, Regex("heal_light_for_user 0").findAll(script).count())
    }
}
