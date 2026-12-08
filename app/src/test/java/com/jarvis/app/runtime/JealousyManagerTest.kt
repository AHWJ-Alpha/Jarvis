package com.jarvis.app.runtime

import org.junit.Assert.*
import org.junit.Test

class JealousyManagerTest {
    @Test fun detectsPromptsThatTriggerJealousy() {
        assertTrue(JealousyManager.triggersJealousyFromPrompt("帮我去 Pixiv 下载这个画师的美图"))
        assertTrue(JealousyManager.triggersJealousyFromPrompt("再去保存几张好看的妹子色图"))
        assertTrue(JealousyManager.triggersJealousyFromPrompt("我要看别人美图"))
        assertFalse(JealousyManager.triggersJealousyFromPrompt("今天天气怎么样"))
        assertFalse(JealousyManager.triggersJealousyFromPrompt("摸摸猫猫的头，最喜欢你了"))
    }

    @Test fun evaluatesSincereCoaxMessagesVersusCommands() {
        assertTrue(JealousyManager.evaluateCoaxMessage("摸摸头，最喜欢你了，不看别人了喵"))
        assertTrue(JealousyManager.evaluateCoaxMessage("对不起嘛，小猫最可爱，抱抱你"))
        assertFalse(JealousyManager.evaluateCoaxMessage("快去帮我下载这张图"))
        assertFalse(JealousyManager.evaluateCoaxMessage("别闹了快点干活"))
        assertFalse(JealousyManager.evaluateCoaxMessage("a"))
    }

    @Test fun supportsAiCustomizedTriggerAndCoaxKeywordsAndTemplates() {
        assertTrue(JealousyManager.triggersJealousyFromPrompt("去看隔壁学姐", customTriggers = listOf("隔壁学姐")))
        assertTrue(JealousyManager.evaluateCoaxMessage("给你买草莓蛋糕", customCoax = listOf("草莓蛋糕")))

        val cfg = DynamicPromptConfig(
            jealousyTitle = "大小姐生气了！",
            jealousyBodyTemplate = "竟然{reason}，还不快哄我！",
            jealousyStrikeReplyTemplate = "不理你（{reason}）！"
        )
        assertEquals("竟然偷看别人，还不快哄我！", cfg.formatJealousyBody("偷看别人"))
        assertEquals("不理你（偷看别人）！", cfg.formatStrikeReply("偷看别人"))
    }
}
