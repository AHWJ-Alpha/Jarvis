package com.jarvis.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class OptimizationGuardsTest {
    @Test
    fun ensureTokenFileAtDoesNotDependOnBootstrapFileLockAndIsNonBlocking() {
        val dir = Files.createTempDirectory("jarvis-lock-test").toFile()
        try {
            val lockFile = File(dir, ".bootstrap.lock")
            val tokenFile = File(dir, "config/bridge.token")
            RandomAccessFile(lockFile, "rw").use { raf ->
                val locked = raf.channel.lock()
                try {
                    val latch = CountDownLatch(1)
                    var ok = false
                    Thread {
                        ok = BootstrapController.ensureTokenFileAt(tokenFile)
                        latch.countDown()
                    }.apply { isDaemon = true; start() }
                    assertTrue("Token creation timed out on unrelated lock", latch.await(2, TimeUnit.SECONDS))
                    assertTrue(ok)
                    assertTrue(tokenFile.readText().trim().length >= 32)
                } finally {
                    locked.release()
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun computeRestartBackoffMsScalesExponentiallyWith900sCap() {
        assertEquals(60_000L, JarvisBridgeService.computeRestartBackoffMs(1))
        assertEquals(120_000L, JarvisBridgeService.computeRestartBackoffMs(2))
        assertEquals(240_000L, JarvisBridgeService.computeRestartBackoffMs(3))
        assertEquals(480_000L, JarvisBridgeService.computeRestartBackoffMs(4))
        assertEquals(900_000L, JarvisBridgeService.computeRestartBackoffMs(5))
        assertEquals(900_000L, JarvisBridgeService.computeRestartBackoffMs(99))
    }

    @Test
    fun conversationStoreLoadOrCreateDoesNotRewriteExistingFile() {
        val dir = Files.createTempDirectory("jarvis-conv-store").toFile()
        try {
            val store = ConversationStore(dir)
            val first = store.loadOrCreate()
            assertEquals(1, first.size)
            val convFile = File(dir, "jarvis/conversations.json")
            assertTrue(convFile.isFile)
            val fixedStamp = convFile.lastModified() - 10_000L
            assertTrue(convFile.setLastModified(fixedStamp))

            val second = store.loadOrCreate()
            assertEquals(first.first().id, second.first().id)
            assertEquals("loadOrCreate should not rewrite non-empty file", fixedStamp, convFile.lastModified())
            assertFalse(convFile.lastModified() > fixedStamp)
        } finally {
            dir.deleteRecursively()
        }
    }
}
