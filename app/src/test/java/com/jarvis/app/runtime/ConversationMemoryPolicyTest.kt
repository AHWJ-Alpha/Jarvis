package com.jarvis.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class ConversationMemoryPolicyTest {

    @Test
    fun buildRecallBlockRespectsAllSelectedAndNoneModes() {
        val dir = Files.createTempDirectory("jarvis-mem-policy-test").toFile()
        try {
            val store = CompanionMemoryStore(dir)
            val m1 = store.remember(content = "主人喜欢熬夜看治愈番《葬送的芙莉莲》", category = "preference", importance = 5)
            val m2 = store.remember(content = "模拟剧情：雨夜一起在屋顶看星星并约定下次再见", category = "episode", importance = 4)

            // 1. "all" mode recalls both
            val allBlock = store.buildRecallBlock(workspace = "*", currentPrompt = "晚上干嘛", memoryMode = "all")
            assertTrue(allBlock.contains("葬送的芙莉莲"))
            assertTrue(allBlock.contains("雨夜一起在屋顶看星星"))

            // 2. "selected" mode ONLY injects the explicitly checked card
            val selectedBlock = store.buildRecallBlock(
                workspace = "*",
                currentPrompt = "随便聊聊",
                memoryMode = "selected",
                selectedMemoryIds = listOf(m2.id)
            )
            assertTrue(selectedBlock.contains("雨夜一起在屋顶看星星"))
            assertFalse(selectedBlock.contains("葬送的芙莉莲"))

            // 3. "none" mode injects zero memories
            val noneBlock = store.buildRecallBlock(workspace = "*", currentPrompt = "随便聊聊", memoryMode = "none")
            assertEquals("", noneBlock)

            // 4. Consolidate multiple same-category cards into 1 dense category block
            store.remember(content = "模拟剧情2：一起在海边看日出并许愿", category = "episode", importance = 5)
            val consolidated = store.consolidateByCategory(null)
            val episodeCards = consolidated.filter { it.category == "episode" }
            assertEquals("Same-category memories should condense into 1 block", 1, episodeCards.size)
            assertTrue(episodeCards[0].content.contains("屋顶看星星"))
            assertTrue(episodeCards[0].content.contains("海边看日出"))

            // 5. Delete memory card removes it cleanly
            assertTrue(store.forget(m1.id))
            assertEquals(1, store.list("*").size)
        } finally {
            dir.deleteRecursively()
        }
    }
}
