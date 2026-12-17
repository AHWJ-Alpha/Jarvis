package com.jarvis.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SystemHealthManagerTest {

    @Test
    fun parseProcMemInfoHandlesAvailableAndFallback() {
        val raw = """
            MemTotal:        8000000 kB
            MemFree:          400000 kB
            MemAvailable:    2000000 kB
            Buffers:           10240 kB
            Cached:           800000 kB
            SwapTotal:       4096000 kB
            SwapFree:        3072000 kB
        """.trimIndent()
        val snap = SystemHealthManager.parseProcMemInfo(raw)
        assertNotNull(snap)
        snap!!
        assertEquals(8000000L / 1024L, snap.totalMb)
        assertEquals(2000000L / 1024L, snap.availableMb)
        assertEquals(75, snap.usedPercent)
        assertEquals(4096000L / 1024L, snap.swapTotalMb)
        assertEquals(1024000L / 1024L, snap.swapUsedMb)

        val fallbackRaw = """
            MemTotal:        1024000 kB
            MemFree:          102400 kB
            Buffers:          102400 kB
            Cached:           307200 kB
        """.trimIndent()
        val fallback = SystemHealthManager.parseProcMemInfo(fallbackRaw)!!
        assertEquals(500L, fallback.availableMb)
        assertEquals(50, fallback.usedPercent)
    }

    @Test
    fun parseProcStatAndComputeCpuPercent() {
        val prev = SystemHealthManager.parseProcStatCpu("cpu  1000 100 500 8000 400 0 0 0 0 0")
        val curr = SystemHealthManager.parseProcStatCpu("cpu  1600 150 850 8600 500 0 0 0 0 0")
        assertNotNull(prev)
        assertNotNull(curr)
        // delta total = 600+50+350+600+100 = 1700; delta idle = 600+100 = 700; busy = 1000/1700 = 59%
        assertEquals(59, SystemHealthManager.computeCpuPercentFromDelta(prev!!, curr!!))
        assertEquals(-1, SystemHealthManager.computeCpuPercentFromDelta(curr, curr))
        assertTrue(SystemHealthManager.parseProcLoadAvg("0.00 0.00 0.00 1/500 123").isNaN())
        assertEquals(2.45, SystemHealthManager.parseProcLoadAvg("2.45 1.80 1.20 3/800 456"), 0.001)
    }

    @Test
    fun classifyPressuresAndOverallHealthLevel() {
        assertEquals("normal", SystemHealthManager.classifyMemoryPressure(72, lowMemory = false))
        assertEquals("elevated", SystemHealthManager.classifyMemoryPressure(80, lowMemory = false))
        assertEquals("high", SystemHealthManager.classifyMemoryPressure(88, lowMemory = false))
        assertEquals("critical", SystemHealthManager.classifyMemoryPressure(94, lowMemory = false))
        assertEquals("critical", SystemHealthManager.classifyMemoryPressure(60, lowMemory = true))

        assertEquals("normal", SystemHealthManager.classifyCpuPressure(35))
        assertEquals("elevated", SystemHealthManager.classifyCpuPressure(65))
        assertEquals("high", SystemHealthManager.classifyCpuPressure(82))
        assertEquals("critical", SystemHealthManager.classifyCpuPressure(93))

        assertEquals("healthy", SystemHealthManager.computeHealthLevel("normal", "normal", "normal"))
        assertEquals("strained", SystemHealthManager.computeHealthLevel("elevated", "normal", "normal"))
        assertEquals("danger", SystemHealthManager.computeHealthLevel("high", "normal", "normal"))
        assertEquals("danger", SystemHealthManager.computeHealthLevel("normal", "normal", "hot"))
        assertEquals("critical", SystemHealthManager.computeHealthLevel("high", "high", "normal"))
        assertEquals("critical", SystemHealthManager.computeHealthLevel("critical", "normal", "normal"))
    }

    @Test
    fun protectedPackageGuardAndPsParsing() {
        assertTrue(SystemHealthManager.isProtectedPackage("com.jarvis.app"))
        assertTrue(SystemHealthManager.isProtectedPackage("com.jarvis.app:daemon"))
        assertTrue(SystemHealthManager.isProtectedPackage("com.termux"))
        assertTrue(SystemHealthManager.isProtectedPackage("proot"))
        assertTrue(SystemHealthManager.isProtectedPackage("com.tencent.mobileqq"))
        assertTrue(SystemHealthManager.isProtectedPackage("com.sohu.inputmethod.sogou.xiaomi"))
        assertTrue(SystemHealthManager.isProtectedPackage("tv.danmaku.bili", foregroundPackage = "tv.danmaku.bili"))
        assertFalse(SystemHealthManager.isProtectedPackage("com.example.heavyapp", foregroundPackage = "com.jarvis.app"))

        val psRaw = """
              PID %CPU    RSS NAME
                1  0.3   6328 init
               12  0.0      0 [kworker/u16:3-memlat_wq]
             1665 12.5 262144 com.jarvis.app:daemon
            25361 58.0   4096 proot
            29908  9.6 491520 com.example.heavyapp
        """.trimIndent()
        val list = SystemHealthManager.parsePsTopProcesses(psRaw, foregroundPackage = "com.jarvis.app")
        assertEquals(4, list.size)
        val jarvisProc = list.first { it.pid == 1665 }
        assertTrue(jarvisProc.protected)
        assertEquals(256L, jarvisProc.rssMb)
        assertTrue(list.first { it.pid == 25361 }.protected)
        val heavy = list.first { it.pid == 29908 }
        assertFalse(heavy.protected)
        assertEquals(480L, heavy.rssMb)
        assertEquals(9.6, heavy.cpuPercent, 0.01)
    }

    @Test
    fun capabilityBridgeAndWorkspaceSkillSyncExposeSystemHealth() {
        assertTrue(DeviceCapabilityBridge.capabilityNames().contains("system.health"))

        val workspaceDir = Files.createTempDirectory("jarvis-health-sync-").toFile()
        try {
            GatewayConfig.syncWorkspaceDirectivesAndSkills(workspaceDir)
            val skillFile = File(workspaceDir, "skills/system-health-care/SKILL.md")
            assertTrue(skillFile.isFile)
            val txt = skillFile.readText()
            assertTrue(txt.contains("name: system-health-care"))
            assertTrue(txt.contains("jarvis_system_health"))
            assertTrue(txt.contains("kill_pid"))
        } finally {
            workspaceDir.deleteRecursively()
        }
    }

    @Test
    fun uidClassificationAndPsTopMergeAndDecisionHintsWork() {
        assertEquals("u0_a305", SystemHealthManager.ownUidUserName(10305))

        val (selfCat, selfProt) = SystemHealthManager.classifyProcess("linker64", "u0_a305", "", "u0_a305")
        assertEquals("self", selfCat)
        assertTrue(selfProt)

        val (napCat, napProt) = SystemHealthManager.classifyProcess("exe", "root", "", "u0_a305")
        assertEquals("napcat_qq", napCat)
        assertTrue(napProt)

        val (sysCat, sysProt) = SystemHealthManager.classifyProcess("com.xiaomi.type", "u0_a156", "", "u0_a305")
        assertEquals("system", sysCat)
        assertTrue(sysProt)

        val (tpCat, tpProt) = SystemHealthManager.classifyProcess("jp.pxv.android", "u0_a285", "com.jarvis.app", "u0_a305")
        assertEquals("third_party_app", tpCat)
        assertFalse(tpProt)

        assertEquals(749L, SystemHealthManager.parseHumanSizeMb("749M"))
        assertEquals(6L, SystemHealthManager.parseHumanSizeMb("6.4M"))
        assertEquals(1229L, SystemHealthManager.parseHumanSizeMb("1.2G"))
        assertEquals(0L, SystemHealthManager.parseHumanSizeMb("380K"))

        val psRaw = """
            PID %CPU    RSS USER         NAME
            9585  74.5 526468 u0_a305      linker64
            1836   0.0 245760 u0_a285      jp.pxv.android
           25825   3.2 240896 root         exe
        """.trimIndent()
        val topRaw = """
            PID %CPU  RES USER         NAME
            9585  374 749M u0_a305      linker64
            1836 42.5 240M u0_a285      jp.pxv.android
           25825 22.5 202M root         exe
        """.trimIndent()
        val merged = SystemHealthManager.parsePsAndTopProcesses(psRaw, topRaw, "com.jarvis.app", "u0_a305")
        assertEquals(3, merged.size)
        val openclaw = merged.first { it.pid == 9585 }
        assertTrue(openclaw.protected)
        assertEquals("self", openclaw.category)
        assertEquals(374.0, openclaw.cpuPercent, 0.01)

        val killable = SystemHealthManager.selectKillableCandidates(merged)
        assertEquals(1, killable.size)
        assertEquals("jp.pxv.android", killable[0].name)

        val dangerVitals = SystemVitals(ramUsedPercent = 89, cpuUsagePercent = 85, healthLevel = "danger")
        val hintCulprit = SystemHealthManager.buildDecisionHint(dangerVitals, 514L, 10.0, false, killable)
        assertTrue(hintCulprit.contains("jp.pxv.android"))
        assertTrue(hintCulprit.contains("force_stop_app"))

        val healthyVitals = SystemVitals(ramUsedPercent = 65, cpuUsagePercent = 25, healthLevel = "healthy")
        val hintHealthy = SystemHealthManager.buildDecisionHint(healthyVitals, 200L, 5.0, false, emptyList())
        assertTrue(hintHealthy.contains("按兵不动"))
    }
}
