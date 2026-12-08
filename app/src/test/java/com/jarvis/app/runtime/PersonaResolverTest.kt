package com.jarvis.app.runtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonaResolverTest {

    @Test
    fun triggersOnlyMatchingWorldBookEntriesWhileKeepingAlwaysBlocks() {
        val lorebook = """
            [常驻] 主人网名叫要似酱，喜欢傲娇猫娘管家。

            [0721, 暗黑无界] 0721是主人的galgame好友群，暗黑无界和游星经常在群里玩梗。

            [B站, 摸鱼] 主人刷B站经常一看就是半小时，需要撒娇抗议拉回注意力。
        """.trimIndent()

        val aboutGroup = PersonaResolver.resolveWorldBookEntries(lorebook, "暗黑无界在群里发消息了")
        assertTrue(aboutGroup.contains("要似酱"))
        assertTrue(aboutGroup.contains("galgame好友群"))
        assertFalse(aboutGroup.contains("刷B站经常一看就是半小时"))

        val plainWorldBook = "这是一段普通纯文本世界书，没有任何方括号标签。"
        assertTrue(PersonaResolver.resolveWorldBookEntries(plainWorldBook, "随便聊聊").contains("普通纯文本世界书"))
    }

    @Test
    fun buildsCompactTailPersonaAnchor() {
        val anchor = PersonaResolver.buildTailPersonaAnchor("你是住在主人手机里的专属傲娇粘人猫娘管家，称呼对方主人。")
        assertTrue(anchor.contains("尾部人格防漂移锚点"))
        assertTrue(anchor.contains("傲娇粘人猫娘管家"))
        assertTrue(anchor.contains("机械客服腔"))
    }
}
