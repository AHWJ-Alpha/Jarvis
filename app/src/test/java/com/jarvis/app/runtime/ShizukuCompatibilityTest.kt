package com.jarvis.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuCompatibilityTest {

    @Test
    fun selectsBestPrivilegedBackendAcrossRootAndShizukuStates() {
        assertEquals(
            PrivilegedBackend.ROOT,
            RootSystemController.selectPrivilegedBackend(
                rootMode = 2,
                rootAvailable = true,
                shizukuGranted = false,
                shizukuUid = -1
            )
        )
        assertEquals(
            PrivilegedBackend.SHIZUKU,
            RootSystemController.selectPrivilegedBackend(
                rootMode = 1,
                rootAvailable = false,
                shizukuGranted = true,
                shizukuUid = 2000
            )
        )
        assertEquals(
            PrivilegedBackend.ROOT,
            RootSystemController.selectPrivilegedBackend(
                rootMode = 0,
                rootAvailable = false,
                shizukuGranted = true,
                shizukuUid = 0
            )
        )
        assertEquals(
            PrivilegedBackend.WIRELESS_ADB,
            RootSystemController.selectPrivilegedBackend(
                rootMode = 1,
                rootAvailable = false,
                shizukuGranted = false,
                shizukuUid = -1,
                wirelessAdbConnected = true
            )
        )
        assertEquals(
            PrivilegedBackend.SHIZUKU,
            RootSystemController.selectPrivilegedBackend(
                rootMode = 1,
                rootAvailable = false,
                shizukuGranted = true,
                shizukuUid = 2000,
                wirelessAdbConnected = true
            )
        )
        assertEquals(
            PrivilegedBackend.NONE,
            RootSystemController.selectPrivilegedBackend(
                rootMode = 1,
                rootAvailable = false,
                shizukuGranted = false,
                shizukuUid = -1,
                wirelessAdbConnected = false
            )
        )
    }

    @Test
    fun validatesWirelessAdbPairingParams() {
        val (ok, code) = WirelessAdbBridge.validatePairingParams(37891, " 123456 ")
        assertTrue(ok)
        assertEquals("123456", code)

        assertFalse(WirelessAdbBridge.validatePairingParams(0, "123456").first)
        assertFalse(WirelessAdbBridge.validatePairingParams(70000, "123456").first)
        assertFalse(WirelessAdbBridge.validatePairingParams(37891, "12345").first)
        assertFalse(WirelessAdbBridge.validatePairingParams(37891, "abcdef").first)
    }

    @Test
    fun marksOnlySystemModuleActionsAsRootExclusive() {
        assertTrue(RootSystemController.isRootOnlyAction("install_module"))
        assertTrue(RootSystemController.isRootOnlyAction("REMOVE_MODULE"))
        assertFalse(RootSystemController.isRootOnlyAction("status"))
        assertFalse(RootSystemController.isRootOnlyAction("grant_all"))
        assertFalse(RootSystemController.isRootOnlyAction("self_heal"))
        assertFalse(RootSystemController.isRootOnlyAction("fast_exec"))
        assertFalse(RootSystemController.isRootOnlyAction("request_shizuku"))
    }

    @Test
    fun parsesShizukuUserServiceCommandResultsCorrectly() {
        val okRaw = ShizukuShellUserService.formatExecResult(0, "uid=2000(shell)\nGRANT_ALL_OK")
        val (ok, okBody) = ShizukuShellUserService.parseExecResult(okRaw)
        assertTrue(ok)
        assertEquals("uid=2000(shell)\nGRANT_ALL_OK", okBody)

        val errRaw = ShizukuShellUserService.formatExecResult(1, "Permission denial")
        val (errOk, errBody) = ShizukuShellUserService.parseExecResult(errRaw)
        assertFalse(errOk)
        assertEquals("Permission denial", errBody)

        val timeoutRaw = ShizukuShellUserService.formatExecResult(-1, "shizuku 命令执行超时（>8s），已强停")
        val (tOk, tBody) = ShizukuShellUserService.parseExecResult(timeoutRaw)
        assertFalse(tOk)
        assertTrue(tBody.contains("超时"))

        val (nullOk, _) = ShizukuShellUserService.parseExecResult(null)
        assertFalse(nullOk)
        val (badOk, badBody) = ShizukuShellUserService.parseExecResult("unexpected")
        assertFalse(badOk)
        assertEquals("unexpected", badBody)
    }

    @Test
    fun parsesDumpsysCpuInfoAndReportsManualRemainingPermissions() {
        assertEquals(
            18,
            SystemHealthManager.parseDumpsysCpuInfoTotal("18% TOTAL: 9.5% user + 7% kernel + 0.1% iowait")
        )
        assertEquals(
            43,
            SystemHealthManager.parseDumpsysCpuInfoTotal("42.6% total: 30% user + 12.6% kernel")
        )
        assertEquals(-1, SystemHealthManager.parseDumpsysCpuInfoTotal("no cpu summary"))

        val manual = RootSystemController.computeManualRequiredPermissions(
            accessibilityEnabled = false,
            overlayGranted = false,
            notificationAccessEnabled = true,
            batteryOptimizationIgnored = true
        )
        assertEquals(listOf("无障碍", "悬浮窗"), manual)
        val partialMsg = RootSystemController.formatGrantAllMessage("Shizuku (uid=2000)", manual, "summary")
        assertTrue(partialMsg.contains("部分权限"))
        assertTrue(partialMsg.contains("无障碍、悬浮窗"))

        val allOkMsg = RootSystemController.formatGrantAllMessage("Shizuku (uid=2000)", emptyList(), "summary")
        assertTrue(allOkMsg.contains("全部权限"))
    }
}
