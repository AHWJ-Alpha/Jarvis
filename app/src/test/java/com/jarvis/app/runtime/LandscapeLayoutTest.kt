package com.jarvis.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LandscapeLayoutTest {

    @Test
    fun expandedFloatingPanelAdaptsToPortraitAndLandscape() {
        val density = 2.75f
        val portrait = FloatingAssistantService.computeExpandedPanelSpec(
            screenW = 1080,
            screenH = 2400,
            contentH = 2280,
            density = density
        )
        assertFalse(portrait.isLandscape)
        assertTrue(portrait.widthPx <= 1080 - (24 * density).toInt())
        assertTrue(portrait.heightPx > portrait.widthPx || portrait.heightPx >= (300 * density).toInt())
        assertEquals((18 * density).toInt(), portrait.bottomMarginPx)

        val phoneLandscape = FloatingAssistantService.computeExpandedPanelSpec(
            screenW = 2400,
            screenH = 1080,
            contentH = 980,
            density = density
        )
        assertTrue(phoneLandscape.isLandscape)
        assertTrue(phoneLandscape.widthPx > portrait.widthPx)
        assertTrue(phoneLandscape.heightPx <= 980)
        assertTrue(phoneLandscape.heightPx < portrait.heightPx)
        assertEquals((8 * density).toInt(), phoneLandscape.bottomMarginPx)

        val compactLandscape = FloatingAssistantService.computeExpandedPanelSpec(
            screenW = 1920,
            screenH = 900,
            contentH = 820,
            density = 2.5f
        )
        assertTrue(compactLandscape.isLandscape)
        assertTrue(compactLandscape.heightPx <= 820)
        assertTrue(compactLandscape.widthPx >= (320 * 2.5f).toInt())
    }
}
