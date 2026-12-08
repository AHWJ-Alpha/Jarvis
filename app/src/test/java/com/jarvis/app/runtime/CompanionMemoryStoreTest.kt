package com.jarvis.app.runtime

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class CompanionMemoryStoreTest {
    @Test fun remembersAndRecallsByRelevanceAndWorkspace() {
        val dir = Files.createTempDirectory("jarvis-companion-memory-test").toFile()
        try {
            val store = CompanionMemoryStore.at(dir)
            store.remember(
                content = "用户最喜欢在深夜喝冰可乐边看科幻电影",
                category = "preference",
                keywords = listOf("可乐", "科幻"),
                importance = 5,
                workspace = "默认工作区"
            )
            store.remember(
                content = "上次因为连续下载 Pixiv 美图吃醋罢工，后来用温柔情话哄好了",
                category = "episode",
                importance = 4,
                workspace = "*"
            )

            val recalled = store.recall("今晚想看部科幻片", workspace = "默认工作区")
            assertTrue(recalled.isNotEmpty())
            assertTrue(recalled.first().content.contains("科幻电影"))

            val block = store.buildRecallBlock("默认工作区", "科幻片")
            assertTrue(block.contains("【长期记忆与共同经历（按相关性与重要度召回）】"))
            assertTrue(block.contains("冰可乐"))
            assertTrue(block.contains("Pixiv"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun autoCapturesExplicitUserPreferenceStatements() {
        val dir = Files.createTempDirectory("jarvis-companion-autocapture").toFile()
        try {
            val store = CompanionMemoryStore.at(dir)
            val captured = store.autoCaptureFromUserPrompt("记住我最喜欢白发红瞳的角色，以后不要搞错", "默认工作区")
            assertNotNull(captured)
            assertEquals("preference", captured?.category)
            assertNull(store.autoCaptureFromUserPrompt("帮我打开一下设置", "默认工作区"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
