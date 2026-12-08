package com.jarvis.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class OpenClawSelfHealTest {

    @Test
    fun cleansStaleLockFilesOnlyWhenGatewayIsNotAlive() {
        val runtimeDir = Files.createTempDirectory("jarvis-openclaw-lock-test").toFile()
        try {
            val lockDir = File(runtimeDir, "openclaw-home/tmp/openclaw-10305").apply { mkdirs() }
            val lock1 = File(lockDir, "gateway.state.lock").apply { writeText("99999") }
            val lock2 = File(lockDir, "state.abc123.lock").apply { writeText("99999") }
            val normalLog = File(lockDir, "openclaw.log").apply { writeText("keep me") }

            // When gateway IS alive, must NOT touch any lock files
            val skipped = OpenClawProcessManager.cleanupStaleGatewayLocks(runtimeDir, gatewayAlive = true)
            assertEquals(0, skipped)
            assertTrue(lock1.exists())
            assertTrue(lock2.exists())

            // When gateway is NOT alive, cleans both stale locks and keeps normal log intact
            val cleaned = OpenClawProcessManager.cleanupStaleGatewayLocks(runtimeDir, gatewayAlive = false)
            assertEquals(2, cleaned)
            assertFalse(lock1.exists())
            assertFalse(lock2.exists())
            assertTrue(normalLog.exists())
        } finally {
            runtimeDir.deleteRecursively()
        }
    }
}
