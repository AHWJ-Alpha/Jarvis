package com.jarvis.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class RuntimeToolManagerTest {

    @Test
    fun startSafeReaderHandlesInterruptedCloseWithoutUncaughtException() {
        val readStarted = CountDownLatch(1)
        val allowInterrupt = CountDownLatch(1)
        val blockingStream = object : InputStream() {
            private var delivered = false
            private val firstChunk = "partial-stdout\n".toByteArray(StandardCharsets.UTF_8)

            override fun read(): Int {
                val single = ByteArray(1)
                val n = read(single, 0, 1)
                return if (n <= 0) -1 else single[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (!delivered) {
                    delivered = true
                    val count = minOf(len, firstChunk.size)
                    System.arraycopy(firstChunk, 0, b, off, count)
                    return count
                }
                readStarted.countDown()
                allowInterrupt.await(2, TimeUnit.SECONDS)
                throw InterruptedIOException("read interrupted by close() on another thread")
            }
        }

        val uncaught = AtomicReference<Throwable?>(null)
        val out = StringBuilder()
        val reader = RuntimeToolManager.startSafeReader(blockingStream, 8000, out)
        reader.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, err -> uncaught.set(err) }

        assertTrue(reader.isDaemon)
        assertTrue(readStarted.await(2, TimeUnit.SECONDS))
        allowInterrupt.countDown()
        reader.join(2000)

        assertFalse("Reader thread should terminate promptly after InterruptedIOException", reader.isAlive)
        assertNull("Worker thread must never leak InterruptedIOException", uncaught.get())
        assertEquals("partial-stdout\n", synchronized(out) { out.toString() })
    }

    @Test
    fun readStreamSafelyRespectsMaxCharsAndDaemonUtilityHelperHandlesClose() {
        val payload = "0123456789ABCDEF".repeat(20)
        val out = StringBuilder()
        val thread = RuntimeToolManager.startSafeReader(
            ByteArrayInputStream(payload.toByteArray(StandardCharsets.UTF_8)),
            maxChars = 25,
            out = out
        )
        thread.join(2000)

        assertFalse(thread.isAlive)
        assertEquals(payload.take(25), synchronized(out) { out.toString() })
    }
}
