package com.jarvis.app.runtime

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceTaskCoordinatorOverlayTest {

    @Test
    fun silentBackgroundTaskDoesNotPolluteFloatingOverlaySnapshotResult() = runBlocking {
        val visible = DeviceTaskCoordinator.run("显式任务") { "可见任务结果" }
        assertEquals("可见任务结果", visible)
        assertFalse(FloatingAssistantController.snapshot.busy)
        assertEquals("可见任务结果", FloatingAssistantController.snapshot.result)

        val silent = DeviceTaskCoordinator.run(
            label = "主动助理巡检",
            ownerKey = "proactive:heartbeat",
            publishResultToOverlay = false
        ) {
            FloatingAssistantController.operationStarted("accessibility.inspect")
            FloatingAssistantController.operationFinished(true)
            "这次读到的界面，指纹和上次完全一样——内部独白不出声"
        }
        assertEquals("这次读到的界面，指纹和上次完全一样——内部独白不出声", silent)
        assertFalse(FloatingAssistantController.snapshot.busy)
        assertFalse(FloatingAssistantController.snapshot.showReturnChoice)
        assertEquals("", FloatingAssistantController.snapshot.result)
    }

    @Test
    fun silentBackgroundFailureDoesNotPublishInternalErrorBannerToOverlay() = runBlocking {
        DeviceTaskCoordinator.run("先清空") { "" }
        var threw = false
        try {
            DeviceTaskCoordinator.run<String>(
                label = "主动助理巡检",
                ownerKey = "proactive:heartbeat",
                publishResultToOverlay = false
            ) {
                throw IllegalStateException("internal heartbeat failure")
            }
        } catch (expected: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        assertFalse(FloatingAssistantController.snapshot.busy)
        assertEquals("", FloatingAssistantController.snapshot.result)
    }
}
