package com.jarvis.app.runtime

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class WorkspaceAutonomousManagerTest {

    private fun newTempRoot(): File = Files.createTempDirectory("jarvis-ws-test").toFile()

    @Test
    fun createsUpdatesRenamesAndProtectsDefaultWorkspace() {
        val root = newTempRoot()
        var activeId: String? = null
        val exec: (JSONObject) -> CapabilityResult = { args ->
            WorkspaceAutonomousManager.executeCapabilityForTest(
                rootDir = root,
                arguments = args,
                activeIdRef = { activeId },
                setActiveId = { activeId = it }
            )
        }

        // Create AI workspace with description and initial note
        val createRes = exec(
            JSONObject()
                .put("action", "create")
                .put("name", "秘密小黑屋")
                .put("description", "本喵的秘密日记和约会计划")
                .put("initialNoteTitle", "日记.md")
                .put("initialNoteContent", "今天拿到了地盘管理权！")
                .put("switchTo", true)
        )
        assertTrue(createRes.message, createRes.ok)
        assertTrue(createRes.data.getJSONObject("workspace").getBoolean("createdByAi"))
        assertEquals("秘密小黑屋", createRes.data.getJSONObject("workspace").getString("name"))
        assertEquals("日记.md", createRes.data.getString("initialNotePath"))
        assertFalse(activeId.isNullOrBlank())

        // Verify duplicate without upsert is rejected
        val dupRes = exec(JSONObject().put("action", "create").put("name", "秘密小黑屋"))
        assertFalse(dupRes.ok)

        // Read the initial note back
        val readRes = exec(JSONObject().put("action", "read_file").put("workspace", "秘密小黑屋").put("path", "日记.md"))
        assertTrue(readRes.message, readRes.ok)
        assertEquals("今天拿到了地盘管理权！", readRes.data.getString("content"))

        // Rename workspace and confirm turf dir & conversations migrate cleanly
        val renameRes = exec(
            JSONObject()
                .put("action", "update")
                .put("name", "秘密小黑屋")
                .put("newName", "猫猫秘密小屋")
                .put("description", "升级装修完毕喵~")
        )
        assertTrue(renameRes.message, renameRes.ok)

        val readAfterRename = exec(JSONObject().put("action", "read_file").put("workspace", "猫猫秘密小屋").put("path", "日记.md"))
        assertTrue(readAfterRename.message, readAfterRename.ok)
        assertEquals("今天拿到了地盘管理权！", readAfterRename.data.getString("content"))

        val listRes = exec(JSONObject().put("action", "list"))
        assertTrue(listRes.ok)
        assertEquals("猫猫秘密小屋", listRes.data.getString("activeWorkspace"))

        // Protect default workspace from rename, archive, and delete
        assertFalse(exec(JSONObject().put("action", "update").put("name", WorkspaceProfile.DEFAULT_NAME).put("newName", "改名测试")).ok)
        assertFalse(exec(JSONObject().put("action", "archive").put("name", WorkspaceProfile.DEFAULT_NAME)).ok)
        assertFalse(exec(JSONObject().put("action", "delete").put("name", WorkspaceProfile.DEFAULT_NAME)).ok)

        // Delete custom workspace -> conversations safely move back to default
        val delRes = exec(JSONObject().put("action", "delete").put("name", "猫猫秘密小屋").put("deleteFiles", true))
        assertTrue(delRes.message, delRes.ok)
        assertTrue(delRes.data.getBoolean("filesRemoved"))
        assertEquals(WorkspaceProfile.DEFAULT_NAME, delRes.data.getString("movedConversationsTo"))
    }

    @Test
    fun enforcesTurfPathJailAndReadWriteAppendDelete() {
        val root = newTempRoot()
        var activeId: String? = null
        val exec: (JSONObject) -> CapabilityResult = { args ->
            WorkspaceAutonomousManager.executeCapabilityForTest(
                rootDir = root,
                arguments = args,
                activeIdRef = { activeId },
                setActiveId = { activeId = it }
            )
        }

        // Write, append, list, read, delete inside default workspace turf
        val writeRes = exec(
            JSONObject()
                .put("action", "write_file")
                .put("path", "notes/plan.md")
                .put("content", "第一行\n")
        )
        assertTrue(writeRes.message, writeRes.ok)

        val appendRes = exec(
            JSONObject()
                .put("action", "write_file")
                .put("path", "notes/plan.md")
                .put("content", "第二行")
                .put("append", true)
        )
        assertTrue(appendRes.message, appendRes.ok)

        val listFiles = exec(JSONObject().put("action", "list_files"))
        assertTrue(listFiles.ok)
        assertEquals(1, listFiles.data.getInt("turfCount"))

        val readRes = exec(JSONObject().put("action", "read_file").put("path", "notes/plan.md"))
        assertTrue(readRes.ok)
        assertEquals("第一行\n第二行", readRes.data.getString("content"))

        // Reject traversal & absolute paths
        for (badPath in listOf("../escape.txt", "/etc/passwd", "sub/../../x.md", "C:/secret.txt", "..\\windows.ini")) {
            val badWrite = exec(JSONObject().put("action", "write_file").put("path", badPath).put("content", "nope"))
            assertFalse("Expected write rejection for $badPath", badWrite.ok)
            val badRead = exec(JSONObject().put("action", "read_file").put("path", badPath))
            assertFalse("Expected read rejection for $badPath", badRead.ok)
            val badDel = exec(JSONObject().put("action", "delete_file").put("path", badPath))
            assertFalse("Expected delete rejection for $badPath", badDel.ok)
        }

        val delFile = exec(JSONObject().put("action", "delete_file").put("path", "notes/plan.md"))
        assertTrue(delFile.message, delFile.ok)
        assertEquals(0, exec(JSONObject().put("action", "list_files")).data.getInt("turfCount"))
    }

    @Test
    fun managesConversationsAcrossWorkspacesAndSwitch() {
        val root = newTempRoot()
        var activeId: String? = null
        val exec: (JSONObject) -> CapabilityResult = { args ->
            WorkspaceAutonomousManager.executeCapabilityForTest(
                rootDir = root,
                arguments = args,
                activeIdRef = { activeId },
                setActiveId = { activeId = it }
            )
        }

        val initial = exec(JSONObject().put("action", "status"))
        assertTrue(initial.ok)
        val firstConvId = initial.data.getString("activeConversationId")
        activeId = firstConvId

        // Move conversation to a brand-new workspace with createIfMissing=true
        val moveRes = exec(
            JSONObject()
                .put("action", "move_conversation")
                .put("conversationId", firstConvId)
                .put("targetWorkspace", "学习搭子")
                .put("createIfMissing", true)
        )
        assertTrue(moveRes.message, moveRes.ok)

        val renameConv = exec(
            JSONObject()
                .put("action", "rename_conversation")
                .put("conversationId", firstConvId)
                .put("title", "高数刷题记录")
        )
        assertTrue(renameConv.message, renameConv.ok)

        // Archive active conversation -> creates/selects a visible fallback
        val archConv = exec(JSONObject().put("action", "archive_conversation").put("conversationId", firstConvId))
        assertTrue(archConv.message, archConv.ok)
        val fallbackId = archConv.data.getString("activeConversationId")
        assertTrue(fallbackId != firstConvId)

        // Switch back to 学习搭子 -> creates new active session in 学习搭子
        val switchRes = exec(JSONObject().put("action", "switch").put("name", "学习搭子"))
        assertTrue(switchRes.message, switchRes.ok)
        assertEquals("学习搭子", switchRes.data.getString("activeWorkspace"))

        // Delete all conversations one by one -> deleting the last always leaves a fallback
        val statusBeforeDel = exec(JSONObject().put("action", "list"))
        val convs = statusBeforeDel.data.getJSONArray("conversations")
        for (i in 0 until convs.length()) {
            val cid = convs.getJSONObject(i).getString("id")
            val delRes = exec(JSONObject().put("action", "delete_conversation").put("conversationId", cid))
            assertTrue(delRes.message, delRes.ok)
            assertTrue(delRes.data.getInt("remainingCount") >= 1)
        }
    }

    @Test
    fun classifiesWorkspaceCapabilityRiskProperly() {
        assertEquals(ToolRiskTier.READ, PersistentCognitiveRuntime.classifyCapabilityRisk("workspace.manage", JSONObject().put("action", "list")))
        assertEquals(ToolRiskTier.READ, PersistentCognitiveRuntime.classifyCapabilityRisk("workspace.manage", JSONObject().put("action", "list_files")))
        assertEquals(ToolRiskTier.READ, PersistentCognitiveRuntime.classifyCapabilityRisk("workspace.manage", JSONObject().put("action", "read_file")))
        assertEquals(ToolRiskTier.REVERSIBLE, PersistentCognitiveRuntime.classifyCapabilityRisk("workspace.manage", JSONObject().put("action", "create")))
        assertEquals(ToolRiskTier.REVERSIBLE, PersistentCognitiveRuntime.classifyCapabilityRisk("workspace.manage", JSONObject().put("action", "write_file")))
        assertEquals(ToolRiskTier.REVERSIBLE, PersistentCognitiveRuntime.classifyCapabilityRisk("workspace.manage", JSONObject().put("action", "delete")))
        assertEquals(ToolRiskTier.REVERSIBLE, PersistentCognitiveRuntime.classifyCapabilityRisk("workspace.manage", JSONObject().put("action", "delete_conversation")))
    }

    @Test
    fun pluginManifestDeclaresAllRegisteredTools() {
        val rel = "src/main/assets/openclaw/overrides/jarvis-plugin"
        val baseDir = listOf(File(rel), File("app/$rel")).firstOrNull { it.isDirectory }
            ?: error("Could not locate $rel from ${File(".").absolutePath}")
        val indexJs = File(baseDir, "index.js").readText()
        val manifestJson = JSONObject(File(baseDir, "openclaw.plugin.json").readText())

        val registered = Regex("""\{\s*name:\s*"(jarvis_[^"]+)"""")
            .findAll(indexJs)
            .map { it.groupValues[1] }
            .toSet()
        val arr = manifestJson.getJSONObject("contracts").getJSONArray("tools")
        val declared = (0 until arr.length()).map { arr.getString(it) }.toSet()

        assertTrue("Expected jarvis_workspace in manifest", "jarvis_workspace" in declared)
        assertTrue("Expected jarvis_cognitive_runtime in manifest", "jarvis_cognitive_runtime" in declared)
        val missing = registered - declared
        assertTrue("Tools registered in index.js but missing from openclaw.plugin.json contracts.tools: $missing", missing.isEmpty())
    }
}
