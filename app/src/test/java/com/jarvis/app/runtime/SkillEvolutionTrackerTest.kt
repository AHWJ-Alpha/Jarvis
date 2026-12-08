package com.jarvis.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SkillEvolutionTrackerTest {

    @Test
    fun extractsCandidateChainOnlyWhenThreeDistinctCapabilitiesWithinWindow() {
        val now = 200_000L

        // Only 2 distinct capabilities -> null
        val twoCaps = listOf(
            RecordedToolStep(now - 5_000L, "device.media", "vibrate"),
            RecordedToolStep(now - 2_000L, "ui.inject", "show"),
            RecordedToolStep(now - 1_000L, "device.media", "vibrate")
        )
        assertNull(SkillEvolutionTracker.extractCandidateChain(twoCaps, now, emptySet()))

        // 3 distinct capabilities within 90s -> returns chain
        val threeCaps = twoCaps + RecordedToolStep(now, "accessibility.global", "home")
        val extracted = SkillEvolutionTracker.extractCandidateChain(threeCaps, now, emptySet())
        assertNotNull(extracted)
        val (sig, chain) = extracted!!
        assertEquals("device.media:vibrate->ui.inject:show->accessibility.global:home", sig)
        assertEquals(4, chain.size)

        // Already learned signature -> deduplicated (null)
        assertNull(SkillEvolutionTracker.extractCandidateChain(threeCaps, now, setOf(sig)))

        // Expired steps (> 90s old) -> ignored
        val expired = listOf(
            RecordedToolStep(now - 120_000L, "device.media", "vibrate"),
            RecordedToolStep(now - 2_000L, "ui.inject", "show"),
            RecordedToolStep(now, "accessibility.global", "home")
        )
        assertNull(SkillEvolutionTracker.extractCandidateChain(expired, now, emptySet()))
    }
}
