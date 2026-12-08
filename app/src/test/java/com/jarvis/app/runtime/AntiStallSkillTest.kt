package com.jarvis.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AntiStallSkillTest {

    @Test
    fun syncWorkspaceDirectivesReplacesStockTemplatesAndPreservesCustomOnes() {
        val workspaceDir = Files.createTempDirectory("jarvis-ws-sync-").toFile()
        try {
            File(workspaceDir, "SOUL.md").writeText("_You're not a chatbot. You're becoming someone._\nstock")
            File(workspaceDir, "AGENTS.md").writeText("# AGENTS.md - Your Workspace\nKeep workspace conventions here. Personality and tone belong in `SOUL.md`.\nstock")
            File(workspaceDir, "USER.md").writeText("# USER.md - User Model\nNever leave a placeholder directive `active`.\n- Prefer ...\n")

            GatewayConfig.syncWorkspaceDirectivesAndSkills(workspaceDir)

            val skillFile = File(workspaceDir, "skills/anti-stall-progression/SKILL.md")
            assertTrue(skillFile.isFile)
            assertTrue(skillFile.readText().contains("name: anti-stall-progression"))
            assertTrue(File(workspaceDir, "SOUL.md").readText().contains("anti-stall-progression"))
            assertTrue(File(workspaceDir, "AGENTS.md").readText().contains("Execute Directly"))
            assertFalse(File(workspaceDir, "USER.md").readText().contains("- Prefer ..."))

            // Custom user edits must NOT be overwritten on subsequent sync
            File(workspaceDir, "AGENTS.md").writeText("# Custom User Agents Rules\nKeep me intact.")
            File(workspaceDir, "SOUL.md").writeText("# Custom User Soul\nKeep me intact.")
            GatewayConfig.syncWorkspaceDirectivesAndSkills(workspaceDir)
            assertTrue(File(workspaceDir, "AGENTS.md").readText().contains("Custom User Agents Rules"))
            assertTrue(File(workspaceDir, "SOUL.md").readText().contains("Custom User Soul"))
        } finally {
            workspaceDir.deleteRecursively()
        }
    }

    @Test
    fun skillHandbookSeedsAntiStallOnceReadsChapterAndRespectsForget() {
        val dir = Files.createTempDirectory("jarvis-hb-seed-").toFile()
        try {
            SkillHandbookManager.ensureBundledSkillsSeededAt(dir)
            val seeded = SkillHandbookManager.readLearnedArrayAt(dir)
            assertTrue(seeded.length() >= 1)
            assertTrue((0 until seeded.length()).any { seeded.getJSONObject(it).getString("name").contains("anti-stall-progression") })

            // Forget removes it permanently and marker prevents re-seeding
            val forgot = SkillHandbookManager.forgetSkillAt(dir, "builtin-anti-stall")
            assertTrue(forgot.ok)
            val afterForget = SkillHandbookManager.readLearnedArrayAt(dir)
            assertFalse((0 until afterForget.length()).any { afterForget.getJSONObject(it).getString("id") == "builtin-anti-stall" })

            SkillHandbookManager.ensureBundledSkillsSeededAt(dir)
            val afterReseed = SkillHandbookManager.readLearnedArrayAt(dir)
            assertFalse((0 until afterReseed.length()).any { afterReseed.getJSONObject(it).getString("id") == "builtin-anti-stall" })

            // Bundled markdown Chapter 10 lookup
            val handbookFile = File("app/src/main/assets/jarvis_skill_handbook.md")
                .takeIf { it.isFile }
                ?: File("src/main/assets/jarvis_skill_handbook.md")
            assertTrue("handbook asset must exist at ${handbookFile.absolutePath}", handbookFile.isFile)
            val res = SkillHandbookManager.readHandbookSectionFromMarkdown(
                handbookFile.readText(),
                query = "anti-stall-progression"
            )
            assertTrue(res.ok)
            assertTrue(res.data?.optString("content").orEmpty().contains("单轮兑现律"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun tailAnchorIncludesAntiStallRule() {
        val anchor = PersonaResolver.buildTailPersonaAnchor("傲娇毒舌女友")
        assertTrue(anchor.contains("直接推进实质动作与结果"))
    }
}
