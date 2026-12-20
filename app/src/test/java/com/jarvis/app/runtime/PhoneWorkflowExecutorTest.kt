package com.jarvis.app.runtime

import org.junit.Assert.*
import org.junit.Test

class PhoneWorkflowExecutorTest {
    @Test fun resolvesCommonChineseAppAliasesToPackageIds() {
        assertEquals("com.ss.android.ugc.aweme", PhoneWorkflowExecutor.resolveAliasPackage("抖音"))
        assertEquals("tv.danmaku.bili", PhoneWorkflowExecutor.resolveAliasPackage("B站"))
        assertEquals("com.tencent.mm", PhoneWorkflowExecutor.resolveAliasPackage("微信"))
        assertEquals("com.tencent.mobileqq", PhoneWorkflowExecutor.resolveAliasPackage("QQ"))
        assertEquals("com.xingin.xhs", PhoneWorkflowExecutor.resolveAliasPackage("小红书"))
        assertEquals("jp.pxv.android", PhoneWorkflowExecutor.resolveAliasPackage("P站"))
        assertNull(PhoneWorkflowExecutor.resolveAliasPackage("不存在的应用123"))
    }

    @Test fun detectsBilibiliActivePinkVersusInactiveGray() {
        // Active Bilibili pink/coral highlight (#FB7299)
        assertTrue(PhoneWorkflowExecutor.isBiliActivePink(0xFB, 0x72, 0x99))
        // Slightly compressed/anti-aliased active pink
        assertTrue(PhoneWorkflowExecutor.isBiliActivePink(240, 118, 150))
        // Inactive gray icon (#61666D)
        assertFalse(PhoneWorkflowExecutor.isBiliActivePink(0x61, 0x66, 0x6D))
        // Pure white background
        assertFalse(PhoneWorkflowExecutor.isBiliActivePink(255, 255, 255))
        // Pure black background
        assertFalse(PhoneWorkflowExecutor.isBiliActivePink(0, 0, 0))
    }

    @Test fun buildsQuickAndDetailedVideoSampleRatios() {
        val quick = PhoneWorkflowExecutor.buildSampleRatios("quick")
        assertEquals(4, quick.size)
        assertTrue(quick.first() < quick.last())

        val detailed = PhoneWorkflowExecutor.buildSampleRatios("detailed")
        assertEquals(7, detailed.size)
        assertTrue(detailed.zipWithNext().all { (a, b) -> a < b })

        val custom = PhoneWorkflowExecutor.buildSampleRatios("quick", overrideCount = 5)
        assertEquals(5, custom.size)
        assertTrue(custom.first() >= 0.08f && custom.last() <= 0.96f)
    }
}
