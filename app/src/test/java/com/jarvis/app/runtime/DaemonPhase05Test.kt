package com.jarvis.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class DaemonPhase05Test {

    @Test
    fun generatesDistinctDualTokensIdempotently() {
        val dir = createTempDirectory("jarvis-tokens-").toFile()
        try {
            val bridgeTokenFile = File(dir, "config/bridge.token")
            val daemonTokenFile = File(dir, "config/daemon.token")

            assertTrue(BootstrapController.ensureTokenFileAt(bridgeTokenFile))
            assertTrue(BootstrapController.ensureTokenFileAt(daemonTokenFile))

            val bridgeFirst = bridgeTokenFile.readText().trim()
            val daemonFirst = daemonTokenFile.readText().trim()

            assertTrue(bridgeFirst.length >= 32)
            assertTrue(daemonFirst.length >= 32)
            assertNotEquals(bridgeFirst, daemonFirst)

            // Idempotent across repeated multi-process startup checks
            assertTrue(BootstrapController.ensureTokenFileAt(bridgeTokenFile))
            assertTrue(BootstrapController.ensureTokenFileAt(daemonTokenFile))
            assertEquals(bridgeFirst, bridgeTokenFile.readText().trim())
            assertEquals(daemonFirst, daemonTokenFile.readText().trim())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun buildsDaemonEnvAndPrunesOldLogs() {
        val dir = createTempDirectory("jarvis-daemon-env-").toFile()
        try {
            val runtimeDir = File(dir, "runtime").apply { mkdirs() }
            val daemonDir = File(dir, "daemon").apply { mkdirs() }
            val dataDir = File(dir, "data").apply { mkdirs() }
            val logsDir = File(dir, "logs").apply { mkdirs() }

            val env = JarvisDaemonProcessManager.buildDaemonEnvironment(
                runtimeDir = runtimeDir,
                daemonDir = daemonDir,
                dataDir = dataDir,
                daemonToken = "daemon-tok-12345",
                bridgeToken = "bridge-tok-67890",
                existingPath = "/system/bin",
                hasAndroidCompat = true
            )
            assertEquals("18790", env["JARVIS_DAEMON_PORT"])
            assertEquals("127.0.0.1", env["JARVIS_DAEMON_BIND"])
            assertEquals("1", env["JARVIS_DAEMON_AUTOSTART"])
            assertEquals("daemon-tok-12345", env["JARVIS_DAEMON_TOKEN"])
            assertEquals("bridge-tok-67890", env["JARVIS_BRIDGE_TOKEN"])
            assertEquals("http://127.0.0.1:18791", env["JARVIS_BRIDGE_URL"])
            assertEquals("http://127.0.0.1:18789", env["JARVIS_GATEWAY_URL"])
            assertTrue(env["JARVIS_LEGACY_DIR"].orEmpty().isNotBlank())
            assertTrue(env["JARVIS_LOGS_DIR"].orEmpty().endsWith("logs"))
            assertTrue(env["JARVIS_GATEWAY_TOKEN_FILE"].orEmpty().endsWith("gateway.token"))
            assertTrue(env["NODE_OPTIONS"].orEmpty().contains("--max-old-space-size=192"))
            assertTrue(env["NODE_OPTIONS"].orEmpty().contains("--import="))
            assertEquals("http://127.0.0.1:18790/api/health", JarvisDaemonProcessManager.healthUrl())

            assertEquals(null, DaemonAlarmReceiver.computeScheduleDelayMs(0L, 1000L))
            assertEquals(null, DaemonAlarmReceiver.computeScheduleDelayMs(-5L, 1000L))
            assertEquals(1000L, DaemonAlarmReceiver.computeScheduleDelayMs(1200L, 1000L))
            assertEquals(5000L, DaemonAlarmReceiver.computeScheduleDelayMs(6000L, 1000L))

            assertEquals("{\"ok\":true}", DaemonClient.parseSseDataField("data: {\"ok\":true}"))
            assertEquals(null, DaemonClient.parseSseDataField("event: message_done"))
            assertEquals("jarvis_sid=abc_123", DaemonClient.extractCookiePair("jarvis_sid=abc_123; HttpOnly; SameSite=Strict; Path=/"))
            assertEquals(null, DaemonClient.extractCookiePair("other=123"))
            assertEquals(null, DaemonClient.extractCookiePair(null))

            val withoutCompat = JarvisDaemonProcessManager.buildDaemonEnvironment(
                runtimeDir = runtimeDir,
                daemonDir = daemonDir,
                dataDir = dataDir,
                daemonToken = "a",
                bridgeToken = "b",
                hasAndroidCompat = false
            )
            assertFalse(withoutCompat["NODE_OPTIONS"].orEmpty().contains("--import="))

            for (i in 1..14) {
                val f = File(logsDir, "daemon-${1000 + i}.log")
                f.writeText("log $i")
                f.setLastModified(1000L + i * 100L)
            }
            val deleted = JarvisDaemonProcessManager.pruneLogs(logsDir, keep = 10)
            assertEquals(4, deleted)
            val remaining = logsDir.listFiles()?.map { it.name }.orEmpty()
            assertEquals(10, remaining.size)
            assertTrue(remaining.contains("daemon-1014.log"))
            assertFalse(remaining.contains("daemon-1001.log"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
