package com.jarvis.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatGuardPersonaTest {
    @Test
    fun normalizeNotificationTitle_stripsUnreadSuffixes() {
        assertEquals("暗黑无界", ChatGuard24hManager.normalizeNotificationTitle("暗黑无界 (2条新消息)"))
        assertEquals("暗黑无界", ChatGuard24hManager.normalizeNotificationTitle("暗黑无界（3条）"))
        assertEquals("测试群", ChatGuard24hManager.normalizeNotificationTitle("测试群 [12条未读]"))
        assertEquals("测试群", ChatGuard24hManager.normalizeNotificationTitle("测试群 (5)"))
    }

    @Test
    fun findMatchingRule_matchesTargetAliasAndUnreadTitle() {
        val rule = ChatGuardTargetRule(
            target = "暗黑无界",
            aliases = listOf("3555623299"),
            packageName = "com.tencent.mobileqq",
            persona = "猫娘人格",
            roleplayMode = true,
            replyOnlyWhenMentioned = false,
            allowForegroundFallback = true
        )
        val cfg = ChatGuard24hConfig(enabled = true, targetRules = listOf(rule))

        assertNotNull(ChatGuard24hManager.findMatchingRule(cfg, "com.tencent.mobileqq", "暗黑无界"))
        assertNotNull(ChatGuard24hManager.findMatchingRule(cfg, "com.tencent.mobileqq", "暗黑无界 (4条新消息)"))
        assertNotNull(ChatGuard24hManager.findMatchingRule(cfg, "com.tencent.mobileqq", "3555623299"))
        assertNull(ChatGuard24hManager.findMatchingRule(cfg, "com.tencent.mm", "暗黑无界"))
        assertNull(ChatGuard24hManager.findMatchingRule(cfg, "com.tencent.mobileqq", "其他群友"))
    }

    @Test
    fun targetRule_jsonRoundTripPreservesFields() {
        val original = ChatGuardTargetRule(
            target = "暗黑无界",
            aliases = listOf("3555623299"),
            packageName = "com.tencent.mobileqq",
            persona = "猫娘人格",
            roleplayMode = true,
            goal = "结合上下文实时回复",
            replyOnlyWhenMentioned = false,
            allowForegroundFallback = true
        )
        val cfg = ChatGuard24hConfig(enabled = true, targetRules = listOf(original))
        val parsed = ChatGuard24hConfig.fromJson(cfg.toJson())
        assertEquals(1, parsed.targetRules.size)
        assertEquals("暗黑无界", parsed.targetRules[0].target)
        assertEquals(listOf("3555623299"), parsed.targetRules[0].aliases)
        assertEquals("猫娘人格", parsed.targetRules[0].persona)
        assertTrue(parsed.targetRules[0].roleplayMode)
        assertTrue(parsed.targetRules[0].allowForegroundFallback)
    }

    @Test
    fun roleplayLeakWords_allowsCatgirlWords() {
        val defaults = ChatGuard24hConfig().forbiddenLeakWords
        val effective = ChatGuard24hManager.resolveEffectiveLeakWords("猫娘人格", defaults)
        assertNull(ChatGuard24hManager.containsLeakWord("主人晚上好喵～人家一直都在等你呢", effective))
        assertNotNull(ChatGuard24hManager.containsLeakWord("作为AI我不能回答", effective))
    }

    @Test
    fun shouldHandleNotification_supportsTargetRuleAndShortCooldownBucket() {
        val rule = ChatGuardTargetRule(
            target = "暗黑无界",
            aliases = listOf("3555623299"),
            packageName = "com.tencent.mobileqq",
            persona = "猫娘人格",
            roleplayMode = true,
            replyOnlyWhenMentioned = false
        )
        val cfg = ChatGuard24hConfig(enabled = true, cooldownSeconds = 15, targetRules = listOf(rule))
        val t0 = 100_000L
        assertTrue(
            ChatGuard24hManager.shouldHandleNotification(
                cfg, "com.tencent.mobileqq", "暗黑无界 (2条新消息)", "你好", t0, 0L, emptyList()
            )
        )
        // Within 3s rule cooldown -> blocked in pure check (queued in onNotificationArrived)
        assertFalse(
            ChatGuard24hManager.shouldHandleNotification(
                cfg, "com.tencent.mobileqq", "暗黑无界", "再问一句", t0 + 1_500L, t0, emptyList()
            )
        )
        // After 3s rule cooldown & next 10s bucket -> same short phrase is allowed again
        assertTrue(
            ChatGuard24hManager.shouldHandleNotification(
                cfg, "com.tencent.mobileqq", "暗黑无界", "你好", t0 + 12_000L, t0,
                listOf("com.tencent.mobileqq|暗黑无界|你好|${t0 / 10_000L}")
            )
        )
    }

    @Test
    fun isChatComposerNode_rejectsQqTopSearchBarAndAcceptsBottomComposer() {
        val searchBar = org.json.JSONObject()
            .put("editable", true)
            .put("hint", "搜索")
            .put("description", "搜索")
            .put("viewId", "com.tencent.mobileqq:id/zu2")
            .put("bounds", org.json.JSONObject().put("left", 35).put("top", 295).put("right", 1112).put("bottom", 400))
        val topHeaderUnknown = org.json.JSONObject()
            .put("editable", true)
            .put("hint", "")
            .put("description", "")
            .put("viewId", "com.tencent.mobileqq:id/header_edit")
            .put("bounds", org.json.JSONObject().put("left", 35).put("top", 320).put("right", 1100).put("bottom", 420))
        val bottomComposer = org.json.JSONObject()
            .put("editable", true)
            .put("hint", "")
            .put("description", "")
            .put("viewId", "com.tencent.mobileqq:id/input")
            .put("bounds", org.json.JSONObject().put("left", 120).put("top", 2420).put("right", 960).put("bottom", 2540))

        assertFalse(PhoneWorkflowExecutor.isChatComposerNode(searchBar, 2748))
        assertFalse(PhoneWorkflowExecutor.isChatComposerNode(topHeaderUnknown, 2748))
        assertTrue(PhoneWorkflowExecutor.isChatComposerNode(bottomComposer, 2748))
    }

    private fun makeNode(
        text: String,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        editable: Boolean = false,
        cls: String = "android.widget.TextView",
        desc: String = ""
    ): org.json.JSONObject = org.json.JSONObject()
        .put("text", text)
        .put("description", desc)
        .put("class", cls)
        .put("editable", editable)
        .put("bounds", org.json.JSONObject().put("left", left).put("top", top).put("right", right).put("bottom", bottom))

    @Test
    fun extractForegroundChatIncoming_detectsNewIncomingAndIncludesVisibleFileContext() {
        val rule = ChatGuardTargetRule(
            target = "暗黑无界",
            aliases = listOf("3555623299"),
            packageName = "com.tencent.mobileqq",
            persona = "猫娘人格",
            roleplayMode = true
        )
        val snap = org.json.JSONObject()
            .put("package", "com.tencent.mobileqq")
            .put("bounds", org.json.JSONObject().put("left", 0).put("top", 0).put("right", 1172).put("bottom", 2748))
            .put("nodes", org.json.JSONArray()
                .put(makeNode("暗黑无界", 320, 140, 620, 220))
                .put(makeNode("《箱庭疗法》结课报告封面及要求.docx", 200, 720, 860, 860))
                .put(makeNode("00:11", 500, 1600, 670, 1650))
                .put(makeNode("怎么回事", 150, 1700, 450, 1820))
                .put(makeNode("喵呜~本喵都解释两遍啦", 280, 1900, 990, 2080))
                .put(makeNode("我之前的文件，你感觉如何呢", 150, 2150, 820, 2280))
                .put(makeNode("", 47, 2479, 879, 2602, editable = true, cls = "android.widget.EditText"))
            )

        val res = ChatGuard24hManager.extractForegroundChatIncoming(snap, rule)
        assertNotNull(res)
        assertEquals("我之前的文件，你感觉如何呢", res!!.first)
        assertTrue(res.second.any { it.contains("《箱庭疗法》结课报告封面及要求.docx") })
    }

    @Test
    fun extractForegroundChatIncoming_returnsNullWhenLatestBubbleIsSelfReply() {
        val rule = ChatGuardTargetRule(
            target = "暗黑无界",
            aliases = listOf("3555623299"),
            packageName = "com.tencent.mobileqq",
            persona = "猫娘人格",
            roleplayMode = true
        )
        val snap = org.json.JSONObject()
            .put("package", "com.tencent.mobileqq")
            .put("bounds", org.json.JSONObject().put("left", 0).put("top", 0).put("right", 1172).put("bottom", 2748))
            .put("nodes", org.json.JSONArray()
                .put(makeNode("暗黑无界", 320, 140, 620, 220))
                .put(makeNode("我之前的文件，你感觉如何呢", 150, 1900, 820, 2050))
                .put(makeNode("喵呜~看起来很认真呢！", 300, 2150, 990, 2280))
                .put(makeNode("", 47, 2479, 879, 2602, editable = true, cls = "android.widget.EditText"))
            )

        assertNull(ChatGuard24hManager.extractForegroundChatIncoming(snap, rule))
    }

    @Test
    fun extractForegroundChatIncoming_ignoresHiddenQqMessageListBeforeTabBar() {
        val rule = ChatGuardTargetRule(
            target = "暗黑无界",
            aliases = listOf("3555623299"),
            packageName = "com.tencent.mobileqq",
            persona = "猫娘人格",
            roleplayMode = true
        )
        val snap = org.json.JSONObject()
            .put("package", "com.tencent.mobileqq")
            .put("bounds", org.json.JSONObject().put("left", 0).put("top", 0).put("right", 1172).put("bottom", 2748))
            .put("nodes", org.json.JSONArray()
                // Hidden Message List fragment (before tab bar id/kbi)
                .put(makeNode("账号登录通知", 222, 2351, 468, 2399))
                .put(makeNode("动态", 993, 2687, 1057, 2730).put("viewId", "com.tencent.mobileqq:id/kbi"))
                // Active Chat Room fragment (after tab bar)
                .put(makeNode("暗黑无界", 320, 140, 620, 220))
                .put(makeNode("我之前的文件，你感觉如何呢", 150, 2150, 820, 2280))
                .put(makeNode("", 47, 2479, 879, 2602, editable = true, cls = "android.widget.EditText").put("viewId", "com.tencent.mobileqq:id/input"))
            )

        val res = ChatGuard24hManager.extractForegroundChatIncoming(snap, rule)
        assertNotNull(res)
        assertEquals("我之前的文件，你感觉如何呢", res!!.first)
    }
}
