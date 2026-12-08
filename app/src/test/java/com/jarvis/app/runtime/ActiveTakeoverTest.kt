package com.jarvis.app.runtime

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActiveTakeoverTest {

    @After
    fun cleanup() {
        ChatGuard24hManager.clearTemporaryTakeoverTarget()
    }

    private fun node(
        text: String,
        cx: Int,
        cy: Int,
        left: Int = (cx - 100).coerceAtLeast(0),
        editable: Boolean = false,
        clickable: Boolean = false
    ): JSONObject = JSONObject()
        .put("text", text)
        .put("centerX", cx)
        .put("centerY", cy)
        .put("left", left)
        .put("top", cy - 24)
        .put("right", cx + 100)
        .put("bottom", cy + 24)
        .put("editable", editable)
        .put("clickable", clickable)

    @Test
    fun extractsQqGroupTitleDraftAndMessagesCleanly() {
        val els = JSONArray().apply {
            put(node("返回消息", 90, 140, clickable = true))
            put(node("0721のgal群 (59)", 360, 145, left = 180))
            put(node("群聊设置", 980, 140, clickable = true))
            put(node("12:34", 540, 420))
            put(node("游星：晚上打游戏吗", 320, 620))
            put(node("阿宅：可以啊九点上线", 340, 760))
            put(node("我：等会就来", 740, 920))
            put(node("发消息...", 420, 2140, editable = true))
            put(node("发送", 960, 2140, clickable = true))
        }

        val ctx = ActiveConversationDetector.extractContextFromElements(
            packageName = "com.tencent.mobileqq",
            appLabel = "QQ",
            elements = els,
            screenHeight = 2400,
            screenWidth = 1080
        )

        assertEquals("0721のgal群", ctx.pageTitle)
        assertTrue(ctx.isChatPage)
        assertTrue(ctx.hasEditableInput)
        assertTrue(ctx.hasSendAction)
        assertEquals("", ctx.inputDraft)
        assertEquals(3, ctx.recentLines.size)
        assertEquals("游星：晚上打游戏吗", ctx.recentLines[0])
        assertTrue(VirtualDisplayController.isInsideTargetChatFlexible(els, "0721のgal群", 2400))
    }

    @Test
    fun detectsActiveUserDraftAndSupportsNonQqChatAndFeedApps() {
        val wechatEls = JSONArray().apply {
            put(node("返回", 80, 140, clickable = true))
            put(node("小明", 300, 142, left = 180))
            put(node("等会儿吃啥", 310, 820))
            put(node("正准备出门", 420, 2140, editable = true))
            put(node("发送", 960, 2140, clickable = true))
        }
        val wechat = ActiveConversationDetector.extractContextFromElements(
            packageName = "com.tencent.mm",
            appLabel = "微信",
            elements = wechatEls,
            screenHeight = 2400,
            screenWidth = 1080
        )
        assertEquals("小明", wechat.pageTitle)
        assertTrue(wechat.isChatPage)
        assertEquals("正准备出门", wechat.inputDraft)
        assertTrue(VirtualDisplayController.isInsideTargetChatFlexible(wechatEls, "小明", 2400))
        assertFalse(VirtualDisplayController.isInsideTargetChatFlexible(wechatEls, "小红", 2400))

        val xhsEls = JSONArray().apply {
            put(node("桃子同学", 320, 140, left = 190))
            put(node("这张漫展返图好好看！", 360, 900))
            put(node("写评论", 400, 2160, editable = true))
            put(node("发送", 950, 2160, clickable = true))
        }
        val xhs = ActiveConversationDetector.extractContextFromElements(
            packageName = "com.xingin.xhs",
            appLabel = "小红书",
            elements = xhsEls,
            screenHeight = 2400,
            screenWidth = 1080
        )
        assertEquals("桃子同学", xhs.pageTitle)
        assertTrue(xhs.isChatPage)
    }

    @Test
    fun temporaryTakeoverTargetMatchesNotificationTitlesRegardlessOfGlobalGuardFlag() {
        val now = 1_000_000L
        ChatGuard24hManager.setTemporaryTakeoverTarget(
            packageName = "com.tencent.mobileqq",
            target = "0721のgal群",
            goal = "自然聊天",
            deadlineMs = now + 60_000L
        )
        assertTrue(ChatGuard24hManager.matchesTemporaryTakeover("com.tencent.mobileqq", "0721のgal群 (12)", now + 1000L))
        assertFalse(ChatGuard24hManager.matchesTemporaryTakeover("com.tencent.mobileqq", "工作通知群", now + 1000L))
        assertFalse(ChatGuard24hManager.matchesTemporaryTakeover("com.tencent.mm", "0721のgal群", now + 1000L))
        assertFalse(ChatGuard24hManager.matchesTemporaryTakeover("com.tencent.mobileqq", "0721のgal群", now + 120_000L))

        ChatGuard24hManager.clearTemporaryTakeoverTarget()
        assertFalse(ChatGuard24hManager.matchesTemporaryTakeover("com.tencent.mobileqq", "0721のgal群", now + 1000L))
    }

    @Test
    fun ignoresQqRoleBadgesAndDetectsEmptyEditableInputInGroupChat() {
        val els = JSONArray().apply {
            put(node("返回消息未读2", 60, 157, left = 27, clickable = true))
            put(node("暗黑无界、伸个懒腰先、游星、。。。、要似酱", 508, 157, left = 175, clickable = true))
            put(node("(5)", 869, 157, left = 842))
            put(node("群主", 196, 231, left = 161, clickable = false))
            put(node("暗黑无界", 306, 232, left = 242, clickable = true))
            put(node("晚上打一把吗", 534, 443, left = 140))
            put(node("", 427, 2154, left = 43, editable = true, clickable = true))
            put(node("发送", 940, 2154, left = 843, clickable = true))
        }

        val ctx = ActiveConversationDetector.extractContextFromElements(
            packageName = "com.tencent.mobileqq",
            appLabel = "QQ",
            elements = els,
            screenHeight = 2400,
            screenWidth = 1080
        )

        assertEquals("暗黑无界、伸个懒腰先、游星、。。。、要似酱", ctx.pageTitle)
        assertTrue(ctx.isChatPage)
        assertTrue(ctx.hasEditableInput)
        assertTrue(ctx.hasSendAction)
        assertEquals("", ctx.inputDraft)
    }

    @Test
    fun findsIncomingQqImageBubbleWhileIgnoringToolbarAvatarsAndOutgoingImages() {
        val els = JSONArray().apply {
            put(node("暗黑无界", 265, 157, left = 175))
            put(node("Q宠-1000006", 448, 420, left = 283).put("top", 200).put("bottom", 640).put("right", 613))
            put(node("暗黑无界的资料卡", 86, 743, left = 32).put("top", 689).put("bottom", 797).put("right", 140))
            put(node("图片", 475, 925, left = 162).put("top", 690).put("bottom", 1160).put("right", 788))
            // Outgoing right-aligned image above should not beat or be picked as incoming if left-aligned exists, and isolated right-aligned image must be ignored
            put(node("发送", 940, 1277, left = 843).put("top", 1221).put("bottom", 1334).put("right", 1037))
            put(node("相册", 270, 1398, left = 180).put("top", 1350).put("bottom", 1446).put("right", 360))
        }
        val bubble = VirtualDisplayController.findLatestIncomingMediaBubble(els, screenWidth = 1080, screenHeight = 2400)
        assertEquals(162, bubble?.left)
        assertEquals(690, bubble?.top)
        assertEquals(788, bubble?.right)
        assertEquals(1160, bubble?.bottom)
        assertEquals("图片", bubble?.label)

        val outgoingOnly = JSONArray().apply {
            put(node("暗黑无界", 265, 157, left = 175))
            put(node("图片", 720, 820, left = 460).put("top", 620).put("bottom", 1020).put("right", 960))
            put(node("发送", 940, 1277, left = 843).put("top", 1221).put("bottom", 1334).put("right", 1037))
        }
        assertEquals(null, VirtualDisplayController.findLatestIncomingMediaBubble(outgoingOnly, screenWidth = 1080, screenHeight = 2400))
        assertEquals(0, VirtualDisplayController.hammingDistance64(0x1234L, 0x1234L))
    }

    @Test
    fun ignoresScrolledOrAlreadyRepliedIncomingImageBubble() {
        val alreadyReplied = JSONArray().apply {
            put(node("暗黑无界", 265, 157, left = 175))
            put(node("图片", 475, 420, left = 162).put("top", 220).put("bottom", 620).put("right", 788))
            put(node("这桥拍得挺有感觉的", 540, 740, left = 240))
            put(node("我的资料卡", 994, 740, left = 940))
            put(node("发送", 940, 1277, left = 843).put("top", 1221).put("bottom", 1334).put("right", 1037))
        }
        assertEquals(
            null,
            VirtualDisplayController.findLatestIncomingMediaBubble(
                alreadyReplied,
                screenWidth = 1080,
                screenHeight = 2400,
                recentSentReplies = listOf("这桥拍得挺有感觉的")
            )
        )

        val newPhotoBelow = JSONArray().apply {
            put(node("暗黑无界", 265, 157, left = 175))
            put(node("图片", 475, 360, left = 162).put("top", 220).put("bottom", 500).put("right", 788))
            put(node("我的资料卡", 994, 580, left = 940))
            put(node("图片", 475, 920, left = 162).put("top", 700).put("bottom", 1140).put("right", 788))
            put(node("发送", 940, 1277, left = 843).put("top", 1221).put("bottom", 1334).put("right", 1037))
        }
        val latest = VirtualDisplayController.findLatestIncomingMediaBubble(
            newPhotoBelow,
            screenWidth = 1080,
            screenHeight = 2400,
            recentSentReplies = emptyList()
        )
        assertEquals(700, latest?.top)
        assertEquals(1140, latest?.bottom)
    }
}
