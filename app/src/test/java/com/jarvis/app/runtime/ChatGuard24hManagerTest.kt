package com.jarvis.app.runtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatGuard24hManagerTest {

    @Test
    fun filtersSelfMessagesDuplicatesCooldownAndMatchesWatchedChats() {
        val cfg = ChatGuard24hConfig(
            enabled = true,
            watchedChats = listOf("暗黑无界", "0721"),
            replyOnlyWhenMentioned = false,
            cooldownSeconds = 15,
            selfAliases = listOf("要似酱")
        )
        val now = 10_000_000L

        // Matches watched group
        assertTrue(
            ChatGuard24hManager.shouldHandleNotification(
                cfg, "com.tencent.mobileqq", "暗黑无界、伸个懒腰先、游星", "暗黑无界: 出来玩呀", now, 0L, emptyList()
            )
        )

        // Ignores non-watched group
        assertFalse(
            ChatGuard24hManager.shouldHandleNotification(
                cfg, "com.tencent.mobileqq", "路人群", "张三: 哈哈", now, 0L, emptyList()
            )
        )

        // Ignores self messages to prevent infinite reply loops
        assertFalse(
            ChatGuard24hManager.shouldHandleNotification(
                cfg, "com.tencent.mobileqq", "暗黑无界、伸个懒腰先", "要似酱: 哈哈刚睡醒", now, 0L, emptyList()
            )
        )

        // Enforces duplicate fingerprint filter
        val seen = listOf("com.tencent.mobileqq|暗黑无界|暗黑无界: 出来玩呀")
        assertFalse(
            ChatGuard24hManager.shouldHandleNotification(
                cfg, "com.tencent.mobileqq", "暗黑无界", "暗黑无界: 出来玩呀", now, 0L, seen
            )
        )

        // Enforces per-chat cooldown
        assertFalse(
            ChatGuard24hManager.shouldHandleNotification(
                cfg, "com.tencent.mobileqq", "暗黑无界", "游星: 在吗", now, now - 5_000L, emptyList()
            )
        )
        assertTrue(
            ChatGuard24hManager.shouldHandleNotification(
                cfg, "com.tencent.mobileqq", "暗黑无界", "游星: 在吗", now, now - 20_000L, emptyList()
            )
        )
    }

    @Test
    fun parsesDualSlotReplyAndDetectsLeakWords() {
        val fenced = """
            ```json
            {"innerThought":"哼，先帮主人顶一句喵~","sendText":"刚睡醒，啥情况哈哈"}
            ```
        """.trimIndent()
        val (thought, send) = ChatGuard24hManager.parseDualSlotReply(fenced)
        org.junit.Assert.assertEquals("哼，先帮主人顶一句喵~", thought)
        org.junit.Assert.assertEquals("刚睡醒，啥情况哈哈", send)

        val forbidden = listOf("主人", "哥哥", "人家", "喵", "作为AI")
        org.junit.Assert.assertNull(ChatGuard24hManager.containsLeakWord(send, forbidden))
        org.junit.Assert.assertEquals("喵", ChatGuard24hManager.containsLeakWord("刚睡醒喵~", forbidden))
        org.junit.Assert.assertEquals("哥哥", ChatGuard24hManager.containsLeakWord("哥哥等一下", forbidden))
    }
}
