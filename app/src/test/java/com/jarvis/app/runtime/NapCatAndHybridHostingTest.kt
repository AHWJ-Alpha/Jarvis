package com.jarvis.app.runtime

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class NapCatAndHybridHostingTest {

    @Test
    fun parsesOneBotEventsAndEnforcesZeroTokenFilters() {
        val groupJson = JSONObject()
            .put("post_type", "message")
            .put("message_type", "group")
            .put("self_id", 3800902347L)
            .put("message_id", 9001L)
            .put("group_id", 123456L)
            .put("group_name", "暗黑无界")
            .put("user_id", 888999L)
            .put("sender", JSONObject().put("card", "游星").put("nickname", "star"))
            .put(
                "message",
                JSONArray()
                    .put(JSONObject().put("type", "at").put("data", JSONObject().put("qq", "3800902347")))
                    .put(JSONObject().put("type", "text").put("data", JSONObject().put("text", " 在不在")))
                    .put(JSONObject().put("type", "image").put("data", JSONObject().put("file", "a.jpg")))
            )
            .toString()

        val evt = NapCatOneBotBridge.parseOneBotEvent(groupJson, 3800902347L)
        assertNotNull(evt)
        evt!!
        assertEquals("group", evt.messageType)
        assertEquals(123456L, evt.groupId)
        assertEquals("游星", evt.senderName)
        assertTrue(evt.mentionedSelf)
        assertTrue(evt.hasMedia)
        assertTrue(evt.plainText.contains("@我 在不在[图片]"))

        // Ignores self messages
        val selfJson = JSONObject(groupJson).put("user_id", 3800902347L).toString()
        assertNull(NapCatOneBotBridge.parseOneBotEvent(selfJson, 3800902347L))

        // CQ string fallback
        val cqJson = JSONObject()
            .put("post_type", "message")
            .put("message_type", "private")
            .put("self_id", 3800902347L)
            .put("user_id", 555666L)
            .put("sender", JSONObject().put("nickname", "小明"))
            .put("message", "[CQ:at,qq=3800902347] 你看[CQ:image,file=x.png]")
            .toString()
        val privEvt = NapCatOneBotBridge.parseOneBotEvent(cqJson, 3800902347L)
        assertNotNull(privEvt)
        assertEquals("private", privEvt!!.messageType)
        assertTrue(privEvt.mentionedSelf)
        assertTrue(privEvt.hasMedia)

        // Poke notice targeting self
        val pokeJson = JSONObject()
            .put("post_type", "notice")
            .put("notice_type", "notify")
            .put("sub_type", "poke")
            .put("self_id", 3800902347L)
            .put("group_id", 123456L)
            .put("user_id", 888999L)
            .put("target_id", 3800902347L)
            .toString()
        val pokeEvt = NapCatOneBotBridge.parseOneBotEvent(pokeJson, 3800902347L) { "暗黑无界" }
        assertNotNull(pokeEvt)
        assertTrue(pokeEvt!!.isPoke)
        assertEquals("[戳了戳你]", pokeEvt.plainText)

        // 0-Token shouldHandleEvent filtering
        val napCfg = NapCatConfig(
            enabled = true,
            watchedGroups = listOf(123456L),
            watchedUsers = emptyList(),
            allowAllPrivate = false,
            replyOnlyWhenMentionedInGroup = true,
            cooldownSeconds = 12
        )
        val guardCfg = ChatGuard24hConfig(enabled = true)
        val now = 10_000_000L
        assertTrue(NapCatOneBotBridge.shouldHandleEvent(napCfg, guardCfg, evt, now, 0L))
        assertFalse(NapCatOneBotBridge.shouldHandleEvent(napCfg, guardCfg, evt, now, now - 4_000L))
        assertFalse(NapCatOneBotBridge.shouldHandleEvent(napCfg, guardCfg, evt.copy(mentionedSelf = false), now, 0L))
        assertFalse(NapCatOneBotBridge.shouldHandleEvent(napCfg, guardCfg, privEvt, now, 0L))
        assertTrue(NapCatOneBotBridge.shouldHandleEvent(napCfg.copy(allowAllPrivate = true), guardCfg, privEvt, now, 0L))
    }

    @Test
    fun parsesNapCatConfigAndNeverExposesTokensInRedactedJson() {
        val raw = """
            {
              "network": {
                "httpServers": [
                  { "name": "dsh-http", "enable": true, "port": 3000, "host": "0.0.0.0", "token": "secret-http-tok" }
                ],
                "websocketServers": [
                  { "name": "dsh-ws", "enable": true, "port": 3001, "host": "127.0.0.1", "token": "secret-ws-tok" }
                ]
              }
            }
        """.trimIndent()
        val parsed = NapCatOneBotBridge.parseOneBotConfigJson(raw, "onebot11_3800902347.json")
        assertNotNull(parsed)
        parsed!!
        assertEquals("http://127.0.0.1:3000", parsed.httpUrl)
        assertEquals("ws://127.0.0.1:3001", parsed.wsUrl)
        assertEquals("secret-http-tok", parsed.httpToken)
        assertEquals("secret-ws-tok", parsed.wsToken)
        assertEquals(3800902347L, parsed.detectedSelfId)

        val cfg = NapCatConfig(
            httpUrl = parsed.httpUrl,
            wsUrl = parsed.wsUrl,
            httpToken = parsed.httpToken,
            wsToken = parsed.wsToken,
            selfId = parsed.detectedSelfId
        )
        val redacted = cfg.toRedactedJson().toString()
        assertFalse(redacted.contains("secret-http-tok"))
        assertFalse(redacted.contains("secret-ws-tok"))
        assertTrue(cfg.toRedactedJson().getBoolean("hasHttpToken"))
        assertTrue(cfg.toRedactedJson().getBoolean("hasWsToken"))
    }

    @Test
    fun minimalWebSocketClientCompletesHandshakePongAndClose() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val receivedPong = AtomicReference<String>("")
        val authHeaderSeen = AtomicReference<String>("")
        val doneLatch = CountDownLatch(1)

        val serverThread = Thread {
            server.use { srv ->
                srv.accept().use { sock ->
                    val inp = sock.getInputStream()
                    val out = sock.getOutputStream()
                    val headerBuf = ByteArrayOutputStream()
                    var matched = 0
                    while (true) {
                        val b = inp.read()
                        if (b < 0) break
                        headerBuf.write(b)
                        matched = when {
                            matched == 0 && b == '\r'.code -> 1
                            matched == 1 && b == '\n'.code -> 2
                            matched == 2 && b == '\r'.code -> 3
                            matched == 3 && b == '\n'.code -> 4
                            b == '\r'.code -> 1
                            else -> 0
                        }
                        if (matched == 4) break
                    }
                    val reqLines = String(headerBuf.toByteArray(), Charsets.UTF_8).split("\r\n")
                    val wsKey = reqLines.first { it.startsWith("Sec-WebSocket-Key:", true) }.substringAfter(':').trim()
                    authHeaderSeen.set(reqLines.firstOrNull { it.startsWith("Authorization:", true) }?.substringAfter(':')?.trim().orEmpty())
                    val accept = Base64.getEncoder().encodeToString(
                        MessageDigest.getInstance("SHA-1").digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
                    )
                    out.write(
                        ("HTTP/1.1 101 Switching Protocols\r\n" +
                            "Upgrade: websocket\r\n" +
                            "Connection: Upgrade\r\n" +
                            "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray()
                    )
                    out.flush()

                    // Send Ping "hi" (0x89, len=2)
                    out.write(byteArrayOf(0x89.toByte(), 0x02, 'h'.code.toByte(), 'i'.code.toByte()))
                    out.flush()

                    // Read masked Pong from client
                    val p0 = inp.read()
                    val p1 = inp.read()
                    val opcode = p0 and 0x0F
                    val plen = p1 and 0x7F
                    val mask = ByteArray(4) { inp.read().toByte() }
                    val payload = ByteArray(plen) { idx -> (inp.read() xor mask[idx % 4].toInt()).toByte() }
                    if (opcode == 0xA) receivedPong.set(String(payload, Charsets.UTF_8))

                    // Send text frame + close frame
                    val msg = """{"post_type":"meta_event","self_id":123}""".toByteArray(Charsets.UTF_8)
                    out.write(byteArrayOf(0x81.toByte(), msg.size.toByte()) + msg)
                    out.write(byteArrayOf(0x88.toByte(), 0x00))
                    out.flush()
                    doneLatch.countDown()
                }
            }
        }.apply { isDaemon = true; start() }

        val client = MinimalWebSocketClient(URI("ws://127.0.0.1:${server.localPort}/"), bearerToken = "tok123")
        client.connect()
        val firstFrame = client.readTextFrame()
        val secondFrame = client.readTextFrame()
        client.close()
        assertTrue(doneLatch.await(3, TimeUnit.SECONDS))
        serverThread.join(1000)

        assertEquals("Bearer tok123", authHeaderSeen.get())
        assertEquals("hi", receivedPong.get())
        assertEquals("""{"post_type":"meta_event","self_id":123}""", firstFrame)
        assertNull(secondFrame)
    }

    @Test
    fun nativeGuardYieldsQqWhenNapCatActiveSupportsAllAppsAndMergesBursts() {
        val cfg = ChatGuard24hConfig(
            enabled = true,
            watchedChats = listOf("暗黑无界", "家人群", "测试群"),
            watchedPackages = listOf("com.custom.chat"),
            debounceMs = 3_000L
        )
        val now = 20_000_000L

        // When NapCat is active, native guard skips QQ (zero double reply) while still handling WeChat & custom apps
        assertFalse(
            ChatGuard24hManager.shouldHandleNotification(
                cfg, "com.tencent.mobileqq", "暗黑无界", "游星: hi", now, 0L, emptyList(), napCatActiveForQq = true
            )
        )
        assertTrue(
            ChatGuard24hManager.shouldHandleNotification(
                cfg, "com.tencent.mm", "家人群", "妈妈: 晚上吃饭吗", now, 0L, emptyList(), napCatActiveForQq = true
            )
        )
        assertTrue(
            ChatGuard24hManager.shouldHandleNotification(
                cfg, "com.custom.chat", "测试群", "张三: 在吗", now, 0L, emptyList(), napCatActiveForQq = true
            )
        )

        // When NapCat is offline, native guard seamlessly handles QQ as fallback
        assertTrue(
            ChatGuard24hManager.shouldHandleNotification(
                cfg, "com.tencent.mobileqq", "暗黑无界", "游星: hi", now, 0L, emptyList(), napCatActiveForQq = false
            )
        )

        // Burst message merger deduplicates consecutive identical messages and preserves order
        val merged = ChatGuard24hManager.mergeBurstMessages(
            listOf("第一句", "第一句", "第二句", " ", "第三句", "第四句", "第五句", "第六句", "第七句"),
            maxCount = 6
        )
        assertEquals("第一句\n第二句\n第三句\n第四句\n第五句\n第六句", merged)
    }

    @Test
    fun buildsQqDeepLinkClassifiesRisksAndSyncsHybridSkill() {
        assertEquals(
            "mqqapi://card/show_pslcard?src_type=internal&version=1&uin=123456789&card_type=person&source=qrcode",
            PhoneWorkflowExecutor.buildQqProfileDeepLink("123456789")
        )
        assertNull(PhoneWorkflowExecutor.buildQqProfileDeepLink("张三nickname"))

        assertEquals(ToolRiskTier.READ, PersistentCognitiveRuntime.classifyCapabilityRisk("napcat.qq", JSONObject().put("action", "status")))
        assertEquals(ToolRiskTier.REVERSIBLE, PersistentCognitiveRuntime.classifyCapabilityRisk("napcat.qq", JSONObject().put("action", "watch_group")))
        assertEquals(ToolRiskTier.EXTERNAL, PersistentCognitiveRuntime.classifyCapabilityRisk("napcat.qq", JSONObject().put("action", "send_group")))
        assertEquals(ToolRiskTier.EXTERNAL, PersistentCognitiveRuntime.classifyCapabilityRisk("phone.action", JSONObject().put("action", "qq_post_qzone")))
        assertEquals(ToolRiskTier.EXTERNAL, PersistentCognitiveRuntime.classifyCapabilityRisk("phone.action", JSONObject().put("action", "qq_add_friend")))

        val dir = Files.createTempDirectory("jarvis-qq-skill-").toFile()
        try {
            GatewayConfig.syncWorkspaceDirectivesAndSkills(dir)
            val skill = File(dir, "skills/qq-hybrid-hosting/SKILL.md")
            assertTrue(skill.isFile)
            assertTrue(skill.readText().contains("jarvis_napcat_qq"))
            assertTrue(skill.readText().contains("qq_post_qzone"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun supportsPerTargetPersonaInFlightQueuingAndRoleplayLeakRelaxation() {
        val targetRule = NapCatTargetPersona(
            persona = "傲娇猫娘学妹，嘴硬心软，每句话带一点喵~",
            roleplayMode = true,
            goal = "认真回答3555623299的提问",
            cooldownSeconds = 2
        )
        val napCfg = NapCatConfig.fromJson(
            NapCatConfig(
                enabled = true,
                httpToken = "tok-http",
                wsToken = "tok-ws",
                watchedUsers = listOf(3555623299L),
                targetPersonas = mapOf("private:3555623299" to targetRule)
            ).toStorageJson()
        )
        assertEquals(targetRule.persona, napCfg.targetPersonas["private:3555623299"]?.persona)
        assertFalse(napCfg.toRedactedJson().toString().contains("tok-http"))

        val dmEvt = OneBotMessageEvent(
            selfId = 3800902347L,
            messageType = "private",
            messageId = 1001L,
            groupId = 0L,
            groupName = "",
            userId = 3555623299L,
            senderName = "测试主人",
            plainText = "今天吃什么呀？",
            mentionedSelf = false,
            hasMedia = false,
            isPoke = false,
            timestampMs = 10_000_000L
        )
        val guardCfg = ChatGuard24hConfig(enabled = false)
        // DM follows targetRule 2s cooldown, AND skips cooldown drop when hasPendingOrInFlight=true
        assertFalse(NapCatOneBotBridge.shouldHandleEvent(napCfg, guardCfg, dmEvt, 10_001_000L, 10_000_000L, hasPendingOrInFlight = false))
        assertTrue(NapCatOneBotBridge.shouldHandleEvent(napCfg, guardCfg, dmEvt, 10_001_000L, 10_000_000L, hasPendingOrInFlight = true))
        assertTrue(NapCatOneBotBridge.shouldHandleEvent(napCfg, guardCfg, dmEvt, 10_002_500L, 10_000_000L, hasPendingOrInFlight = false))

        // Roleplay persona allows 喵/主人/哥哥/人家 while blocking AI identity leaks
        val rpLeaks = ChatGuard24hManager.resolveEffectiveLeakWords(targetRule.persona, guardCfg.forbiddenLeakWords)
        assertNull(ChatGuard24hManager.containsLeakWord("哼，才不是特意陪你呢喵~", rpLeaks))
        assertEquals("作为AI", ChatGuard24hManager.containsLeakWord("我作为AI来帮你解答", rpLeaks))

        // Master disguise mode retains full forbiddenLeakWords
        val normalLeaks = ChatGuard24hManager.resolveEffectiveLeakWords("", guardCfg.forbiddenLeakWords)
        assertEquals("喵", ChatGuard24hManager.containsLeakWord("好的喵~", normalLeaks))

        // Partial webui.json (>12KB truncated) still yields WebUI token cleanly
        assertEquals(
            "demo-webui-tok",
            NapCatOneBotBridge.extractWebUiTokenFromRaw("{\n  \"host\": \"::\",\n  \"port\": 6099,\n  \"token\": \"demo-webui-tok\",\n  \"theme\": {")
        )
    }

    @Test
    fun enforcesQqAntiRiskLoginWarmupAndRateLimits() {
        assertTrue(NapCatOneBotBridge.containsRiskControlSignal("账号存在安全风控风险"))
        assertTrue(NapCatOneBotBridge.containsRiskControlSignal("Login failed: captcha verify errcode=237"))
        assertFalse(NapCatOneBotBridge.containsRiskControlSignal("账号登录成功"))

        val now = 100_000_000L
        assertFalse(NapCatOneBotBridge.shouldTriggerRiskCooldown(listOf(now - 60_000L, now - 30_000L, now - 10_000L), now))
        assertTrue(NapCatOneBotBridge.shouldTriggerRiskCooldown(listOf(now - 120_000L, now - 60_000L, now - 30_000L, now - 5_000L), now))
        assertFalse(NapCatOneBotBridge.shouldTriggerRiskCooldown(listOf(now - 2_000_000L, now - 1_500_000L, now - 60_000L, now - 10_000L), now))

        assertTrue(NapCatOneBotBridge.isVpnInterfaceName("tun0"))
        assertTrue(NapCatOneBotBridge.isVpnInterfaceName("wg0"))
        assertTrue(NapCatOneBotBridge.isVpnInterfaceName("tailscale0"))
        assertFalse(NapCatOneBotBridge.isVpnInterfaceName("wlan0"))

        val riskBlock = NapCatOneBotBridge.checkQuickLoginGuard(now, lastAttemptMs = 0L, riskCooldownUntilMs = now + 120_000L, vpnActive = false)
        assertNotNull(riskBlock)
        assertTrue(riskBlock!!.contains("风控冷却"))

        val freqBlock = NapCatOneBotBridge.checkQuickLoginGuard(now, lastAttemptMs = now - 60_000L, riskCooldownUntilMs = 0L, vpnActive = false)
        assertNotNull(freqBlock)
        assertTrue(freqBlock!!.contains("间隔过短"))

        val vpnBlock = NapCatOneBotBridge.checkQuickLoginGuard(now, lastAttemptMs = 0L, riskCooldownUntilMs = 0L, vpnActive = true)
        assertNotNull(vpnBlock)
        assertTrue(vpnBlock!!.contains("VPN"))

        assertNull(NapCatOneBotBridge.checkQuickLoginGuard(now, lastAttemptMs = now - 60_000L, riskCooldownUntilMs = now + 120_000L, vpnActive = true, force = true))
        assertNull(NapCatOneBotBridge.checkQuickLoginGuard(now, lastAttemptMs = now - 15 * 60_000L, riskCooldownUntilMs = 0L, vpnActive = false))

        assertTrue(NapCatOneBotBridge.isInPostLoginWarmup(now, lastOnlineAtMs = now - 30_000L))
        assertFalse(NapCatOneBotBridge.isInPostLoginWarmup(now, lastOnlineAtMs = now - 120_000L))
        assertFalse(NapCatOneBotBridge.isInPostLoginWarmup(now, lastOnlineAtMs = 0L))

        val oneMinBurst = listOf(now - 50_000L, now - 40_000L, now - 20_000L, now - 5_000L)
        assertNotNull(NapCatOneBotBridge.checkOutboundRateLimit(oneMinBurst, now))
        val oneHourBurst = (0 until 30).map { i -> now - 90_000L - i * 100_000L }
        assertNotNull(NapCatOneBotBridge.checkOutboundRateLimit(oneHourBurst, now))
        assertNull(NapCatOneBotBridge.checkOutboundRateLimit(listOf(now - 120_000L, now - 20_000L), now))
    }
}
