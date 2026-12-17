package com.jarvis.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualDisplayIsolationTest {

    @Test
    fun blocksRootKeyeventFallbackForVirtualDisplays() {
        assertFalse(VirtualDisplayController.shouldAllowRootKeyeventFallback(35))
        assertFalse(VirtualDisplayController.shouldAllowRootKeyeventFallback(1))
        assertTrue(VirtualDisplayController.shouldAllowRootKeyeventFallback(0))
    }

    @Test
    fun decidesDisplayYieldAndReclaimAcrossMainScreenInterruptions() {
        val now = 100_000L

        // 1. 虚拟屏能读到节点 -> 正常运行
        assertEquals(
            TakeoverDisplayAction.NORMAL,
            VirtualDisplayController.decideDisplayRecovery(
                vdNodeCount = 12,
                targetActiveOnDisplay0 = false,
                consecutiveEmptyTicks = 0,
                nowMs = now,
                lastReclaimMs = 0L
            )
        )

        // 2. 主人在主屏用 QQ 导致虚拟屏空了 -> 必须礼让，绝不抢、绝不往主屏打字
        assertEquals(
            TakeoverDisplayAction.YIELD_TO_MAIN_SCREEN,
            VirtualDisplayController.decideDisplayRecovery(
                vdNodeCount = 0,
                targetActiveOnDisplay0 = true,
                consecutiveEmptyTicks = 5,
                nowMs = now,
                lastReclaimMs = 0L
            )
        )

        // 3. 主人离开主屏 QQ 且连续空轮未满 2 次 & 未冷却 -> 先等待一轮防抖
        assertEquals(
            TakeoverDisplayAction.WAIT,
            VirtualDisplayController.decideDisplayRecovery(
                vdNodeCount = 0,
                targetActiveOnDisplay0 = false,
                consecutiveEmptyTicks = 1,
                nowMs = now,
                lastReclaimMs = 0L
            )
        )

        // 4. 主人已离开主屏 QQ 且连续空轮 >= 2 且冷却已过 -> 自动无缝收回虚拟屏
        assertEquals(
            TakeoverDisplayAction.RECLAIM_TO_VIRTUAL_DISPLAY,
            VirtualDisplayController.decideDisplayRecovery(
                vdNodeCount = 0,
                targetActiveOnDisplay0 = false,
                consecutiveEmptyTicks = 2,
                nowMs = now,
                lastReclaimMs = now - 25_000L
            )
        )

        // 5. 刚收回过仍在冷却期内 -> 等待，防止死循环重启 QQ
        assertEquals(
            TakeoverDisplayAction.WAIT,
            VirtualDisplayController.decideDisplayRecovery(
                vdNodeCount = 0,
                targetActiveOnDisplay0 = false,
                consecutiveEmptyTicks = 4,
                nowMs = now,
                lastReclaimMs = now - 5_000L
            )
        )

        // 6. 息屏/锁屏状态 -> 静默等待，不反复 force-stop / 收回
        assertEquals(
            TakeoverDisplayAction.WAIT,
            VirtualDisplayController.decideDisplayRecovery(
                vdNodeCount = 0,
                targetActiveOnDisplay0 = false,
                consecutiveEmptyTicks = 5,
                nowMs = now,
                lastReclaimMs = 0L,
                screenLockedOrOff = true
            )
        )

        // 7. 虚拟屏窗口确在运行（vdWindowAlive=true）但暂无可读节点（如小米计算器） -> WAIT 不反复重启
        assertEquals(
            TakeoverDisplayAction.WAIT,
            VirtualDisplayController.decideDisplayRecovery(
                vdNodeCount = 0,
                targetActiveOnDisplay0 = false,
                consecutiveEmptyTicks = 10,
                nowMs = now,
                lastReclaimMs = 0L,
                vdWindowAlive = true
            )
        )
    }

    @Test
    fun enforcesCleanVirtualLaunchAndBlocksForegroundHijack() {
        assertFalse(VirtualDisplayController.shouldForceStopBeforeVirtualLaunch(alreadyOnVirtualDisplay = true, activeOnDisplay0 = false))
        assertFalse(VirtualDisplayController.shouldForceStopBeforeVirtualLaunch(alreadyOnVirtualDisplay = false, activeOnDisplay0 = true))
        assertTrue(VirtualDisplayController.shouldForceStopBeforeVirtualLaunch(alreadyOnVirtualDisplay = false, activeOnDisplay0 = false))

        assertTrue(VirtualDisplayController.shouldBlockForegroundLaunch(isTakingOverTarget = true, forceForeground = false))
        assertFalse(VirtualDisplayController.shouldBlockForegroundLaunch(isTakingOverTarget = true, forceForeground = true))
        assertFalse(VirtualDisplayController.shouldBlockForegroundLaunch(isTakingOverTarget = false, forceForeground = false))
    }

    @Test
    fun parsesMultiDisplayStacksAndContainsDisplay0Escapes() {
        val sample = """
            RootTask id=1100731 bounds=[0,0][720,1280] displayId=37 userId=0
              taskId=1100731: com.tencent.mobileqq/com.tencent.mobileqq.activity.SplashActivity bounds=[0,0][720,1280] userId=0 visible=true topActivity=ComponentInfo{com.tencent.mobileqq/com.tencent.mobileqq.activity.SplashActivity}
            RootTask id=1100710 bounds=[0,0][1080,2400] displayId=0 userId=0
              taskId=1100710: com.kugou.android.lite/com.kugou.android.app.splash.adcontainer.AdContainerActivity bounds=[0,0][1080,2400] userId=0 visible=true topActivity=ComponentInfo{com.kugou.android.lite/com.kugou.android.app.splash.adcontainer.AdContainerActivity}
            RootTask id=1100697 bounds=[0,0][1080,2400] displayId=0 userId=0
              taskId=1100697: com.jarvis.app/com.jarvis.app.MainActivity bounds=[0,0][1080,2400] userId=0 visible=true topActivity=ComponentInfo{com.jarvis.app/com.jarvis.app.MainActivity}
            RootTask id=1100509 bounds=[0,0][1080,2400] displayId=0 userId=0
              taskId=0: unknown bounds=[0,0][1080,2400] userId=0 visible=false
        """.trimIndent()

        val tasks = VirtualDisplayController.parseStackTasks(sample)
        assertEquals(3, tasks.size)
        assertEquals(1100710, VirtualDisplayController.topVisibleTaskOnDisplay(tasks, 0)?.rootTaskId)
        assertTrue(VirtualDisplayController.isPackageTopVisibleOnDisplay(tasks, 0, "com.kugou.android.lite"))
        assertFalse(VirtualDisplayController.isPackageTopVisibleOnDisplay(tasks, 0, "com.jarvis.app"))
        assertTrue(VirtualDisplayController.isPackageVisibleOnDisplayInStacks(tasks, 37, "com.tencent.mobileqq"))

        assertTrue(VirtualDisplayController.isKnownEscapeActivity("com.kugou.android.lite/com.kugou.android.app.splash.adcontainer.AdContainerActivity"))
        assertTrue(VirtualDisplayController.isKnownEscapeActivity("com.kugou.android.lite/com.kugou.framework.musicfees.ui.feeintercept.FeeInterceptWebActivity"))
        assertTrue(VirtualDisplayController.isKnownEscapeActivity("com.tencent.mobileqq/.activity.QPublicFragmentActivity"))
        assertFalse(VirtualDisplayController.isKnownEscapeActivity("com.tencent.mobileqq/.activity.SplashActivity"))
        assertFalse(VirtualDisplayController.isKnownEscapeActivity("com.kugou.android.lite/com.kugou.android.app.splash.SplashActivity"))
        assertFalse(VirtualDisplayController.isKnownEscapeActivity("tv.danmaku.bili/.MainActivityV2"))

        val staleSample = """
            RootTask id=1100733 bounds=[0,0][1080,2400] displayId=0 userId=0
              taskId=1100733: com.kugou.android.lite/com.kugou.android.app.splash.SplashActivity bounds=[0,0][1080,2400] userId=0 visible=false topActivity=ComponentInfo{com.kugou.android.lite/com.kugou.framework.musicfees.ui.feeintercept.FeeInterceptWebActivity}
            RootTask id=1100734 bounds=[0,0][1080,2400] displayId=0 userId=0
              taskId=1100734: com.kugou.android.lite/com.kugou.android.app.splash.SplashActivity bounds=[0,0][1080,2400] userId=0 visible=true
            RootTask id=1100738 bounds=[0,0][720,1280] displayId=38 userId=0
              taskId=1100738: com.kugou.android.lite/com.kugou.android.app.splash.SplashActivity bounds=[0,0][720,1280] userId=0 visible=false
        """.trimIndent()
        assertEquals(listOf(1100733), VirtualDisplayController.staleDisplay0TaskIds(VirtualDisplayController.parseStackTasks(staleSample), "com.kugou.android.lite"))

        // 启动窗口期内主屏出现任意目标任务 -> 拉回；用户主动在主屏使用正常页 -> 礼让不拉回；非礼让状态下子广告/Fragment -> 拉回
        assertTrue(VirtualDisplayController.shouldContainDisplay0Task(inPostLaunchWindow = true, topComponent = "tv.danmaku.bili/.MainActivityV2", wasAlreadyYieldedToUser = false))
        assertFalse(VirtualDisplayController.shouldContainDisplay0Task(inPostLaunchWindow = false, topComponent = "com.kugou.android.lite/.SplashActivity", wasAlreadyYieldedToUser = true))
        assertFalse(VirtualDisplayController.shouldContainDisplay0Task(inPostLaunchWindow = false, topComponent = "tv.danmaku.bili/.MainActivityV2", wasAlreadyYieldedToUser = false))
        assertTrue(VirtualDisplayController.shouldContainDisplay0Task(inPostLaunchWindow = false, topComponent = "com.tencent.mobileqq/.activity.QPublicFragmentActivity", wasAlreadyYieldedToUser = false))
        assertFalse(VirtualDisplayController.shouldContainDisplay0Task(inPostLaunchWindow = false, topComponent = "com.tencent.mobileqq/.activity.QPublicFragmentActivity", wasAlreadyYieldedToUser = true))

        // 代次锁确保旧线程即使看到 running=true 也会立即退出
        assertTrue(VirtualDisplayController.isTakeoverSessionActive(running = true, currentGeneration = 5L, myGeneration = 5L))
        assertFalse(VirtualDisplayController.isTakeoverSessionActive(running = true, currentGeneration = 6L, myGeneration = 5L))
        assertFalse(VirtualDisplayController.isTakeoverSessionActive(running = false, currentGeneration = 5L, myGeneration = 5L))

        // watchAndAnalyzeVideo 虚拟屏不静默回退主屏
        assertFalse(VirtualDisplayController.shouldFallbackWatchToDisplay0(useVirtualDisplay = true, allowDisplay0Fallback = false))
        assertTrue(VirtualDisplayController.shouldFallbackWatchToDisplay0(useVirtualDisplay = true, allowDisplay0Fallback = true))
        assertTrue(VirtualDisplayController.shouldFallbackWatchToDisplay0(useVirtualDisplay = false, allowDisplay0Fallback = false))
    }

    @Test
    fun detectsTargetChatVersusSettingsSubpage() {
        fun el(text: String, x: Int, y: Int, editable: Boolean = false) =
            org.json.JSONObject()
                .put("text", text)
                .put("centerX", x)
                .put("centerY", y)
                .put("editable", editable)

        // 1. 正常处于「暗黑无界、伸个懒腰先」群聊界面
        val chatGroup1 = org.json.JSONArray()
            .put(el("返回消息未读13", 43, 138))
            .put(el("暗黑无界、伸个懒腰先、游星、。。。、要似酱", 338, 138))
            .put(el("聊天设置", 665, 138))
            .put(el("发送", 618, 1141))
        assertTrue(VirtualDisplayController.isInsideChatConversation(chatGroup1))
        assertTrue(VirtualDisplayController.isInsideTargetChat(chatGroup1, "暗黑无界、伸个懒腰先"))
        assertFalse(VirtualDisplayController.isInsideTargetChat(chatGroup1, "0721のgal群！"))
        assertTrue(VirtualDisplayController.hasTopBackButton(chatGroup1))

        // 2. 全员禁言中的「0721のgal群！」（输入框变成禁言条，且标题标点为半角感叹号）
        val mutedGroup = org.json.JSONArray()
            .put(el("返回消息", 43, 138))
            .put(el("0721のgal群!", 338, 138))
            .put(el("聊天设置", 665, 138))
            .put(el("全员禁言中", 360, 1140))
        assertTrue(VirtualDisplayController.isInsideChatConversation(mutedGroup))
        assertTrue(VirtualDisplayController.isInsideTargetChat(mutedGroup, "0721のgal群！"))

        // 3. 卡在「聊天信息」子页面（哪怕正文中出现群名，也不能误判为聊天页！）
        val settingsPage = org.json.JSONArray()
            .put(el("返回", 59, 158))
            .put(el("聊天信息", 360, 158))
            .put(el("群聊名称：暗黑无界、伸个懒腰先、游星、。。。、要似酱", 360, 371))
            .put(el("群成员", 153, 591))
        assertFalse(VirtualDisplayController.isInsideChatConversation(settingsPage))
        assertFalse(VirtualDisplayController.isInsideTargetChat(settingsPage, "暗黑无界、伸个懒腰先"))
        assertTrue(VirtualDisplayController.hasTopBackButton(settingsPage))
    }

    @Test
    fun throttlesVirtualFrameDecodeBasedOnWindowScreenAndThermalState() {
        val now = 1_000_000L
        // During active capture window: allows 250ms cadence, blocks sub-250ms 60Hz bursts
        assertTrue(VirtualDisplayController.shouldDecodeVirtualFrame(now, lastCacheMs = 0L, activeCaptureUntilMs = now + 5_000L, screenOn = true, batteryTempC = 35.0))
        assertFalse(VirtualDisplayController.shouldDecodeVirtualFrame(now, lastCacheMs = now - 16L, activeCaptureUntilMs = now + 5_000L, screenOn = true, batteryTempC = 35.0))
        assertTrue(VirtualDisplayController.shouldDecodeVirtualFrame(now, lastCacheMs = now - 300L, activeCaptureUntilMs = now + 5_000L, screenOn = true, batteryTempC = 35.0))

        // Outside active capture window: throttles to 10s, skips completely when screen off or >=43C
        assertFalse(VirtualDisplayController.shouldDecodeVirtualFrame(now, lastCacheMs = now - 2_000L, activeCaptureUntilMs = now - 1L, screenOn = true, batteryTempC = 35.0))
        assertTrue(VirtualDisplayController.shouldDecodeVirtualFrame(now, lastCacheMs = now - 10_500L, activeCaptureUntilMs = now - 1L, screenOn = true, batteryTempC = 35.0))
        assertFalse(VirtualDisplayController.shouldDecodeVirtualFrame(now, lastCacheMs = 0L, activeCaptureUntilMs = now - 1L, screenOn = false, batteryTempC = 35.0))
        assertFalse(VirtualDisplayController.shouldDecodeVirtualFrame(now, lastCacheMs = 0L, activeCaptureUntilMs = now - 1L, screenOn = true, batteryTempC = 43.0))
    }

    @Test
    fun enforcesThermalGuardAndCooldownBeforeLaunchingVirtualDisplay() {
        val now = 2_000_000L
        val blockedUntil = now + 900_000L
        assertTrue(VirtualDisplayController.isThermalLaunchBlocked(45.5, now, blockedUntilMs = 0L))
        assertTrue(VirtualDisplayController.isThermalLaunchBlocked(43.0, now, blockedUntil))
        assertFalse(VirtualDisplayController.isThermalLaunchBlocked(40.0, now, blockedUntil))
        assertFalse(VirtualDisplayController.isThermalLaunchBlocked(43.0, blockedUntil + 1_000L, blockedUntil))
    }

    @Test
    fun blocksQqVirtualTakeoverDuringNapCatOrRiskCooldownAndAbortsStuckNavigation() {
        assertNotNull(
            VirtualDisplayController.shouldBlockVirtualQqTakeover(
                packageName = "com.tencent.mobileqq",
                napCatEnabled = true,
                napCatPresentOrActive = true,
                napCatRiskCooldown = false
            )
        )
        assertNotNull(
            VirtualDisplayController.shouldBlockVirtualQqTakeover(
                packageName = "com.tencent.mobileqq",
                napCatEnabled = true,
                napCatPresentOrActive = false,
                napCatRiskCooldown = true
            )
        )
        assertNull(
            VirtualDisplayController.shouldBlockVirtualQqTakeover(
                packageName = "com.tencent.mobileqq",
                napCatEnabled = true,
                napCatPresentOrActive = true,
                napCatRiskCooldown = true,
                forceVirtualDisplay = true
            )
        )
        assertNull(
            VirtualDisplayController.shouldBlockVirtualQqTakeover(
                packageName = "com.tencent.mm",
                napCatEnabled = true,
                napCatPresentOrActive = true,
                napCatRiskCooldown = true
            )
        )

        assertEquals(15_000L, VirtualDisplayController.computeNavRetryDelayMs(1))
        assertEquals(30_000L, VirtualDisplayController.computeNavRetryDelayMs(2))
        assertEquals(60_000L, VirtualDisplayController.computeNavRetryDelayMs(3))
        assertEquals(180_000L, VirtualDisplayController.computeNavRetryDelayMs(8))

        assertFalse(VirtualDisplayController.shouldAbortStuckNavigation(5))
        assertTrue(VirtualDisplayController.shouldAbortStuckNavigation(6))
    }
}
