package com.jarvis.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ButlerActivityTimelineTest {

    @Test
    fun resolvesLabelsAndSensitivePackageGuard() {
        assertEquals("B站", ButlerActivityTimeline.appLabel("tv.danmaku.bili"))
        assertEquals("QQ", ButlerActivityTimeline.appLabel("com.tencent.mobileqq"))
        assertTrue(ButlerActivityTimeline.isSensitivePackage("com.eg.android.AlipayGphone"))
        assertTrue(ButlerActivityTimeline.isSensitivePackage("com.icbc.bank.app"))
        assertFalse(ButlerActivityTimeline.isSensitivePackage("tv.danmaku.bili"))
    }

    @Test
    fun timelineEntryFormatsRepeatCountCleanly() {
        val single = TimelineEntry(1000L, "19:01", "view", "tv.danmaku.bili", "在B站看「轻薄本」", 1)
        val multi = single.copy(repeatCount = 4)
        assertEquals("[19:01] 在B站看「轻薄本」", single.formatLine())
        assertEquals("[19:01] 在B站看「轻薄本」 (×4)", multi.formatLine())
    }
}
