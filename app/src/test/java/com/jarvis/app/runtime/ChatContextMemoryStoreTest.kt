package com.jarvis.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class ChatContextMemoryStoreTest {

    @Test
    fun deduplicatesOcrNoiseAndMaintainsBoundedThreeTierContext() {
        val dir = Files.createTempDirectory("jarvis-chat-mem-test").toFile()
        try {
            val store = ChatContextMemoryStore.atDir(dir)
            val key = ChatContextMemoryStore.channelKey("com.tencent.mobileqq", "摸鱼小群")

            // 1. First batch includes UI noise + an early anime recommendation topic
            val batch1 = listOf(
                "19:20",
                "发送",
                "群友A: 最近有什么好看的番剧推荐吗？",
                "说点什么"
            )
            val r1 = store.ingestOcrLines(null, key, batch1)
            assertEquals(1, r1.newLines.size)
            assertTrue(r1.newLines[0].contains("好看的番剧"))

            // Duplicate OCR frame should produce 0 new lines (0 wasted LLM tokens)
            val dup = store.ingestOcrLines(null, key, batch1)
            assertTrue(dup.newLines.isEmpty())

            // Record self reply (anime recommendation)
            store.recordSelfReply(key, "强烈推荐《葬送的芙莉莲》，28集节奏超舒服，看完超治愈！")

            // 2. Flood 55 unrelated messages to trigger multiple Tier-2 rolling compressions + Tier-3 archival
            for (i in 1..55) {
                store.ingestOcrLines(null, key, listOf("群友$i: 今晚食堂第${i}道菜味道很一般啊"))
            }

            val loaded = store.load(key)
            // Tier 1 short-term window remains strictly bounded (< 22)
            assertTrue("Short-term window must stay bounded, got ${loaded.recentMessages.size}", loaded.recentMessages.size < 22)
            // Tier 2 rolling summary is non-empty and hard-capped <= 360 chars
            assertTrue("Rolling summary should be populated", loaded.rollingSummary.isNotBlank())
            assertTrue("Rolling summary must be <= 360 chars", loaded.rollingSummary.length <= 360)
            // Tier 3 archived episodes populated
            assertTrue("Long-term episodes should be archived", loaded.episodes.size >= 3)

            // 3. Query referencing the old anime topic from 55 messages ago -> Tier 3 recalls it!
            val followUp = store.ingestOcrLines(null, key, listOf("群友A: 对了，你上次推荐的那部番剧叫啥来着？"))
            val prompt = store.buildPromptContext(followUp.memory, followUp.newLines)

            assertTrue("Prompt should contain rolling summary section", prompt.contains("【长期聊天滚动摘要"))
            assertTrue("Prompt should recall old anime episode via Tier-3 keyword search", prompt.contains("葬送的芙莉莲"))
            // Total prompt size stays strictly O(1) bounded (< 2400 chars even after 57+ messages)
            assertTrue("Total prompt context must stay bounded O(1), got ${prompt.length}", prompt.length < 2400)
            assertFalse("UI noise should never enter prompt", prompt.contains("说点什么"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
