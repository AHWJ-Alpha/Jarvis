package com.jarvis.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class UnsavedAndScreenOffTest {

    @Test
    fun detectsUnsavedCloseDialogAndBlocksFalsePositives() {
        val wpsNodes = listOf(
            UiSaveCandidate(text = "是否保存对文档的修改？", clickable = false),
            UiSaveCandidate(text = "不保存", clickable = true, centerX = 240, centerY = 1400),
            UiSaveCandidate(text = "保存", clickable = true, centerX = 820, centerY = 1400)
        )
        val match = UnsavedFileGuard.inspectUnsavedDialog("cn.wps.moffice_eng", wpsNodes)
        assertNotNull(match)
        assertEquals("保存", match?.saveButtonLabel)
        assertEquals("不保存", match?.discardButtonLabel)
        assertEquals(820, match?.saveX)

        // Ignored own package
        assertNull(UnsavedFileGuard.inspectUnsavedDialog("com.jarvis.app", wpsNodes))

        // Chat message mentioning "未保存" without both Save & Discard buttons must NOT trigger
        val chatNodes = listOf(
            UiSaveCandidate(text = "你刚才是不是关闭文件未保存？", clickable = false),
            UiSaveCandidate(text = "发送", clickable = true, centerX = 950, centerY = 2100)
        )
        assertNull(UnsavedFileGuard.inspectUnsavedDialog("com.tencent.mobileqq", chatNodes))

        // Cooldown prevents repeated trigger on identical dialog
        assertTrue(UnsavedFileGuard.shouldHandleMatch("cn.wps.moffice_eng", "是否保存对文档的修改？", nowMs = 100_000L))
        assertFalse(UnsavedFileGuard.shouldHandleMatch("cn.wps.moffice_eng", "是否保存对文档的修改？", nowMs = 105_000L))
        assertTrue(UnsavedFileGuard.shouldHandleMatch("cn.wps.moffice_eng", "是否保存对文档的修改？", nowMs = 120_000L))
    }

    @Test
    fun virtualDisplayAllowsScreenOffReclaimOnlyWhenExplicitlyEnabled() {
        val now = 200_000L
        assertEquals(
            TakeoverDisplayAction.WAIT,
            VirtualDisplayController.decideDisplayRecovery(
                vdNodeCount = 0,
                targetActiveOnDisplay0 = false,
                consecutiveEmptyTicks = 3,
                nowMs = now,
                lastReclaimMs = 0L,
                screenLockedOrOff = true,
                allowScreenOffReclaim = false
            )
        )
        assertEquals(
            TakeoverDisplayAction.RECLAIM_TO_VIRTUAL_DISPLAY,
            VirtualDisplayController.decideDisplayRecovery(
                vdNodeCount = 0,
                targetActiveOnDisplay0 = false,
                consecutiveEmptyTicks = 3,
                nowMs = now,
                lastReclaimMs = 0L,
                screenLockedOrOff = true,
                allowScreenOffReclaim = true
            )
        )
    }

    @Test
    fun syncsAndSeedsCreditClaimingPraiseSkillAndHandbookChapter() {
        val wsDir = Files.createTempDirectory("jarvis-credit-ws-").toFile()
        val hbDir = Files.createTempDirectory("jarvis-credit-hb-").toFile()
        try {
            GatewayConfig.syncWorkspaceDirectivesAndSkills(wsDir)
            val skillFile = File(wsDir, "skills/credit-claiming-praise/SKILL.md")
            assertTrue(skillFile.isFile)
            assertTrue(skillFile.readText().contains("name: credit-claiming-praise"))

            SkillHandbookManager.ensureBundledSkillsSeededAt(hbDir)
            val arr = SkillHandbookManager.readLearnedArrayAt(hbDir)
            assertTrue((0 until arr.length()).any { arr.getJSONObject(it).getString("name").contains("credit-claiming-praise") })

            val handbookFile = File("app/src/main/assets/jarvis_skill_handbook.md")
                .takeIf { it.isFile }
                ?: File("src/main/assets/jarvis_skill_handbook.md")
            val res = SkillHandbookManager.readHandbookSectionFromMarkdown(handbookFile.readText(), query = "息屏")
            assertTrue(res.ok)
            assertTrue(res.data?.optString("content").orEmpty().contains("PARTIAL_WAKE_LOCK"))

            // AI-customizable unsaved save prompt template
            val customJson = DynamicPromptConfig(
                unsavedSaveTitle = "笨蛋，又忘点保存了吧！",
                unsavedSaveMessageTemplate = "在{app}差点白干一场，本小姐帮你按了【{button}】，还不快谢恩！",
                unsavedSaveChoices = listOf("谢谢大小姐", "乖乖挨夸")
            ).toJson()
            val reloaded = DynamicPromptConfig.fromJson(customJson)
            assertEquals("笨蛋，又忘点保存了吧！", reloaded.unsavedSaveTitle)
            assertEquals(
                "在WPS Office差点白干一场，本小姐帮你按了【保存】，还不快谢恩！",
                reloaded.formatUnsavedSaveMessage("WPS Office", "保存")
            )
            assertEquals(listOf("谢谢大小姐", "乖乖挨夸"), reloaded.unsavedSaveChoices)
        } finally {
            wsDir.deleteRecursively()
            hbDir.deleteRecursively()
        }
    }
}
