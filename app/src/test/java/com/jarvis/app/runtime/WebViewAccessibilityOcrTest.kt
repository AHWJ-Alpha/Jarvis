package com.jarvis.app.runtime

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebViewAccessibilityOcrTest {

    @Test
    fun extractNodeLabelAndFiltersEmptyWrappers() {
        assertEquals("C. 443", AccessibilityController.extractNodeLabel("C. 443", "", "ignored", "hint"))
        assertEquals("网站信息", AccessibilityController.extractNodeLabel("", "网站信息", "ignored", "hint"))
        assertEquals("A. MySQL", AccessibilityController.extractNodeLabel("", "", "A. MySQL", "hint"))
        assertEquals("在此输入答案", AccessibilityController.extractNodeLabel("", "", "", "在此输入答案"))
        assertEquals("", AccessibilityController.extractNodeLabel("  ", "", "", ""))

        // Real WebView text / interactive controls included even if notImportant; empty structural wrappers excluded
        assertTrue(AccessibilityController.shouldIncludeInspectNode(visibleOrInBounds = true, label = "C. 443", clickable = false, editable = false, checkable = false))
        assertTrue(AccessibilityController.shouldIncludeInspectNode(visibleOrInBounds = true, label = "", clickable = false, editable = false, checkable = true))
        assertTrue(AccessibilityController.shouldIncludeInspectNode(visibleOrInBounds = true, label = "", clickable = false, editable = true, checkable = false))
        assertFalse(AccessibilityController.shouldIncludeInspectNode(visibleOrInBounds = true, label = "", clickable = false, editable = false, checkable = false))
        assertFalse(AccessibilityController.shouldIncludeInspectNode(visibleOrInBounds = false, label = "C. 443", clickable = true, editable = true, checkable = true))
    }

    @Test
    fun sortsOcrElementsTopToBottomWithCenters() {
        val lines = listOf(
            OcrLineBox("B. 80", left = 260, top = 1150, right = 420, bottom = 1200),
            OcrLineBox("错误", left = 600, top = 1602, right = 720, bottom = 1652),
            OcrLineBox("正确", left = 200, top = 1600, right = 320, bottom = 1650),
            OcrLineBox("   ", left = 0, top = 0, right = 10, bottom = 10),
            OcrLineBox("A. 21", left = 260, top = 970, right = 420, bottom = 1020)
        )
        val arr = AccessibilityController.buildOcrElementsJson(lines)
        assertEquals(4, arr.length())

        assertEquals("A. 21", arr.getJSONObject(0).getString("text"))
        assertEquals(340, arr.getJSONObject(0).getInt("centerX"))
        assertEquals(995, arr.getJSONObject(0).getInt("centerY"))

        assertEquals("B. 80", arr.getJSONObject(1).getString("text"))
        // Row bucket 1600/24 == 66 and 1608/24 == 67 -> wait both inside same page order: check left-to-right only when within 24px bucket (or use exact bucket math):
        // 1600/24=66, 1608/24=67 -> 正确 (top=1600) strictly precedes 错误 (top=1608) anyway!
        assertEquals("正确", arr.getJSONObject(2).getString("text"))
        assertEquals("错误", arr.getJSONObject(3).getString("text"))
    }

    @Test
    fun parsesBothStandardAndAliasSwipeCoords() {
        val std = AccessibilityController.parseSwipeCoords(
            JSONObject().put("x", 540).put("y", 1800).put("endX", 540).put("endY", 600)
        )
        assertArrayEquals(floatArrayOf(540f, 1800f, 540f, 600f), std, 0.001f)

        val alias = AccessibilityController.parseSwipeCoords(
            JSONObject().put("x1", 500).put("y1", 1700).put("x2", 500).put("y2", 500)
        )
        assertArrayEquals(floatArrayOf(500f, 1700f, 500f, 500f), alias, 0.001f)

        assertNull(AccessibilityController.parseSwipeCoords(JSONObject().put("x", 100).put("y", 200)))
    }

    @Test
    fun infersCheckableForWebViewToggleClasses() {
        assertTrue(AccessibilityController.isToggleControlCheckable(false, "android.widget.RadioButton"))
        assertTrue(AccessibilityController.isToggleControlCheckable(false, "android.widget.CheckBox"))
        assertTrue(AccessibilityController.isToggleControlCheckable(false, "android.widget.Switch"))
        assertTrue(AccessibilityController.isToggleControlCheckable(false, "android.widget.ToggleButton"))
        assertTrue(AccessibilityController.isToggleControlCheckable(true, "android.view.View"))
        assertFalse(AccessibilityController.isToggleControlCheckable(false, "android.widget.Button"))
        assertFalse(AccessibilityController.isToggleControlCheckable(false, null))
    }

    @Test
    fun captureStealthAlwaysHidesBeforeAndRestoresAfterEvenOnFailure() {
        val events = mutableListOf<String>()
        FloatingAssistantController.registerStealthHandler(object : FloatingAssistantController.OverlayStealthHandler {
            override fun hideForCapture(): Boolean {
                events += "hide"
                return true
            }

            override fun restoreAfterCapture() {
                events += "restore"
            }
        })
        try {
            val out = FloatingAssistantController.withOverlayHiddenForCapture(settleMs = 0L) {
                events += "capture"
                42
            }
            assertEquals(42, out)
            assertEquals(listOf("hide", "capture", "restore"), events)

            events.clear()
            var caught = false
            try {
                FloatingAssistantController.withOverlayHiddenForCapture<Unit>(settleMs = 0L) {
                    events += "boom"
                    throw IllegalStateException("fail")
                }
            } catch (_: IllegalStateException) {
                caught = true
            }
            assertTrue(caught)
            assertEquals(listOf("hide", "boom", "restore"), events)
        } finally {
            FloatingAssistantController.registerStealthHandler(null)
        }
    }
}
