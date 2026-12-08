package com.jarvis.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue

class RootSystemControllerTest {

    @Test
    fun pollUntilTokenReturnsResultImmediatelyAndTimesOutCleanlyWithoutDeadlock() {
        val q = LinkedBlockingQueue<String>()
        q.offer("line1")
        q.offer("line2")
        q.offer("__JARVIS_DONE_123__:0")

        val ok = RootSystemController.pollUntilToken(q, "__JARVIS_DONE_123__", timeoutMs = 1_000L)
        assertTrue(ok.first)
        assertEquals(0, ok.second)
        assertEquals("line1\nline2", ok.third)

        // Hung command never writes done token: must return within timeout instead of blocking forever
        val hungQueue = LinkedBlockingQueue<String>()
        hungQueue.offer("partial output before hang")
        val startMs = System.currentTimeMillis()
        val hung = RootSystemController.pollUntilToken(hungQueue, "__JARVIS_DONE_HUNG__", timeoutMs = 180L)
        val elapsedMs = System.currentTimeMillis() - startMs

        assertFalse(hung.first)
        assertEquals(-1, hung.second)
        assertEquals("partial output before hang", hung.third)
        assertTrue("Expected timeout <= 1000ms, got ${elapsedMs}ms", elapsedMs < 1_000L)
    }
}
