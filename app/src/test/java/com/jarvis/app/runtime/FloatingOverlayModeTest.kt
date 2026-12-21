package com.jarvis.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingOverlayModeTest {

    @Test
    fun capsuleWidthSnapsTo8dpAndClampsWithinScreenBounds() {
        val density = 3f
        val narrow = FloatingOverlayGeometry.computeCapsuleWidthPx(1080, density, "短", "1/2")
        assertTrue(narrow >= (184 * density).toInt())
        assertEquals(0, (narrow / density.toInt()) % 8)

        val wide = FloatingOverlayGeometry.computeCapsuleWidthPx(
            1080,
            density,
            "Jarvis · 正在哔哩哔哩执行播放历史记录视频并一键三连总结",
            "步骤 12/15 · 点此展开卡片或随时插话"
        )
        assertEquals((1080 - 24 * density).toInt(), wide)
    }

    @Test
    fun edgePeekTucksBubbleOffEdgeBy36Percent() {
        val peekX = FloatingOverlayGeometry.computeEdgePeekX(144)
        assertTrue(peekX < 0)
        assertEquals(-51, peekX)
    }

    @Test
    fun imeAvoidanceLiftsOverlayAboveKeyboardAndRespectsStatusBarGuard() {
        // Without keyboard, keeps desired Y
        assertEquals(
            1200,
            FloatingOverlayGeometry.computeImeAvoidedY(
                desiredY = 1200,
                overlayHeightPx = 144,
                contentHeightPx = 2400,
                imeHeightPx = 0,
                statusBarGuardPx = 36,
                keyboardGapPx = 36
            )
        )

        // With keyboard at bottom (900px), lifts overlay from 1600 to 2400 - 900 - 144 - 36 = 1320
        assertEquals(
            1320,
            FloatingOverlayGeometry.computeImeAvoidedY(
                desiredY = 1600,
                overlayHeightPx = 144,
                contentHeightPx = 2400,
                imeHeightPx = 900,
                statusBarGuardPx = 36,
                keyboardGapPx = 36
            )
        )

        // When overlay is already above keyboard (e.g. top capsule at 36), stays at 36
        assertEquals(
            36,
            FloatingOverlayGeometry.computeImeAvoidedY(
                desiredY = 36,
                overlayHeightPx = 144,
                contentHeightPx = 2400,
                imeHeightPx = 900,
                statusBarGuardPx = 36,
                keyboardGapPx = 36
            )
        )
    }

    @Test
    fun accessibilityOperationsTriggerAutoMinimizeEvenWhenCoordinatorNotBusy() {
        assertTrue(FloatingAssistantController.isAccessibilityInterferingOperation("accessibility.perform"))
        assertTrue(FloatingAssistantController.isAccessibilityInterferingOperation("phone.action"))
        assertTrue(FloatingAssistantController.isAccessibilityInterferingOperation("app.launch"))
        assertTrue(FloatingAssistantController.isAccessibilityInterferingOperation("openclaw_action"))
        assertTrue(FloatingAssistantController.isAccessibilityInterferingOperation("jarvis_phone_action"))
        assertEquals(false, FloatingAssistantController.isAccessibilityInterferingOperation("device.info"))
        assertEquals(false, FloatingAssistantController.isAccessibilityInterferingOperation("jarvis_companion_memory"))

        // Simulate OpenClaw/Daemon invoking an accessibility capability without DeviceTaskCoordinator.taskStarted
        FloatingAssistantController.taskFinished("")
        assertEquals(false, FloatingAssistantController.snapshot.busy)
        assertEquals(false, FloatingAssistantController.snapshot.accessibilityActive)

        FloatingAssistantController.operationStarted("accessibility.perform")
        assertTrue(FloatingAssistantController.snapshot.accessibilityActive)
        assertTrue(FloatingAssistantController.snapshot.hadAccessibilityOperation)

        FloatingAssistantController.operationFinished(true)
        assertEquals(false, FloatingAssistantController.snapshot.accessibilityActive)
    }
}
