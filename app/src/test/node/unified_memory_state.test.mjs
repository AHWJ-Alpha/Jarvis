import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import test from "node:test";

import { createMemoryEngine, extractAutoMemoryCandidate } from "../../main/assets/daemon/core/memory-engine.mjs";
import { computeDecayedMood, createStateEngine } from "../../main/assets/daemon/core/state-engine.mjs";
import { createSessionWorkspaceStore } from "../../main/assets/daemon/core/session-workspace.mjs";
import { runLegacyMigration, syncLegacyAdditions } from "../../main/assets/daemon/core/legacy-migrator.mjs";
import { createBridgeClient } from "../../main/assets/daemon/core/bridge-client.mjs";
import { createDaemonServer } from "../../main/assets/daemon/entry.mjs";

function mkTempDir(prefix) {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

test("/internal/local-tool unifies OpenClaw memory, workspace, and persona_policy into Daemon stores and blocks remote bearer", async (t) => {
  const dataDir = mkTempDir("jarvis-uni-data-");
  const daemonToken = "uni-daemon-tok-1234567890";
  const daemon = createDaemonServer({
    port: 0,
    host: "127.0.0.1",
    daemonToken,
    dataDir,
    heartbeatMs: 0
  });
  const { port } = await daemon.start();
  t.after(async () => {
    await daemon.stop();
    fs.rmSync(dataDir, { recursive: true, force: true });
  });
  const base = `http://127.0.0.1:${port}`;

  // 1. Memory remember/recall/list/forget via /internal/local-tool
  const memAdd = await fetch(`${base}/internal/local-tool`, {
    method: "POST",
    headers: { Authorization: `Bearer ${daemonToken}`, "Content-Type": "application/json" },
    body: JSON.stringify({
      tool: "jarvis_companion_memory",
      args: { action: "remember", category: "preference", content: "OpenClaw测试：喜欢半糖冰美式", importance: 4 }
    })
  });
  assert.equal(memAdd.status, 200);
  const memAddJson = await memAdd.json();
  assert.equal(memAddJson.ok, true);
  assert.ok(memAddJson.card?.id);

  // Immediately visible to Web UI / Daemon /api/memories
  const memListRes = await fetch(`${base}/api/memories`, { headers: { Authorization: `Bearer ${daemonToken}` } });
  const memListJson = await memListRes.json();
  assert.ok(memListJson.memories.some((c) => c.content === "OpenClaw测试：喜欢半糖冰美式"));

  // 2. Workspace create/note/switch via /internal/local-tool
  const wsCreate = await fetch(`${base}/internal/local-tool`, {
    method: "POST",
    headers: { Authorization: `Bearer ${daemonToken}`, "Content-Type": "application/json" },
    body: JSON.stringify({
      tool: "jarvis_workspace",
      args: {
        action: "create",
        name: "星空屋",
        description: "看星星的秘密基地",
        initialNoteTitle: "清单",
        initialNoteContent: "带热可可"
      }
    })
  });
  assert.equal(wsCreate.status, 200);
  const wsListRes = await fetch(`${base}/api/workspaces`, { headers: { Authorization: `Bearer ${daemonToken}` } });
  const wsListJson = await wsListRes.json();
  assert.ok(wsListJson.workspaces.some((w) => w.name === "星空屋" && w.description === "看星星的秘密基地"));

  // 3. Mood & relationship via /internal/local-tool jarvis_persona_policy
  const moodRes = await fetch(`${base}/internal/local-tool`, {
    method: "POST",
    headers: { Authorization: `Bearer ${daemonToken}`, "Content-Type": "application/json" },
    body: JSON.stringify({
      tool: "jarvis_persona_policy",
      args: { action: "update_mood", mood: { concern: 0.35, playfulness: 0.1 }, reason: "openclaw_test" }
    })
  });
  assert.equal(moodRes.status, 200);
  const stateRes = await fetch(`${base}/api/state`, { headers: { Authorization: `Bearer ${daemonToken}` } });
  const stateJson = await stateRes.json();
  assert.ok(stateJson.characterState.mood.concern >= 0.5);

  // 4. Remote bearer must be rejected with 403
  const { code } = daemon.authStore.issuePairCode();
  const remote = daemon.authStore.redeemPairCode(code, { deviceControlAllowed: true });
  const blocked = await fetch(`${base}/internal/local-tool`, {
    method: "POST",
    headers: { Authorization: `Bearer ${remote.token}`, "Content-Type": "application/json" },
    body: JSON.stringify({ tool: "jarvis_persona_policy", args: { action: "get" } })
  });
  assert.equal(blocked.status, 403);
});

test("syncLegacyAdditions imports post-migration legacy entries idempotently without duplicates", (t) => {
  const dataDir = mkTempDir("jarvis-sync-data-");
  const legacyDir = mkTempDir("jarvis-sync-legacy-");
  t.after(() => {
    fs.rmSync(dataDir, { recursive: true, force: true });
    fs.rmSync(legacyDir, { recursive: true, force: true });
  });

  const authStore = { setSecrets: () => {} };
  const settingsStore = { updateSettings: () => {} };
  const personaEngine = { evolveCore: () => {}, setWorldBook: () => {}, updatePolicy: () => {} };
  const memoryEngine = createMemoryEngine(dataDir);
  const sessionWorkspace = createSessionWorkspaceStore(dataDir);

  fs.writeFileSync(path.join(legacyDir, "companion-memory.json"), JSON.stringify({
    memories: [{ id: "m1", category: "fact", workspace: "*", content: "初版记忆", importance: 3, updatedAt: 1000 }]
  }));
  runLegacyMigration({ dataDir, legacyRootDir: legacyDir, authStore, settingsStore, personaEngine, memoryEngine, sessionWorkspace });

  // Simulate post-migration legacy write
  fs.writeFileSync(path.join(legacyDir, "companion-memory.json"), JSON.stringify({
    memories: [
      { id: "m1", category: "fact", workspace: "*", content: "初版记忆", importance: 3, updatedAt: 1000 },
      { id: "m2", category: "preference", workspace: "*", content: "新增旧库记忆：晚上十点喝热牛奶", importance: 4, updatedAt: 2000 }
    ]
  }));
  fs.writeFileSync(path.join(legacyDir, "workspaces.json"), JSON.stringify({
    workspaces: [{ name: "遗留补充房", description: "来自旧库" }]
  }));

  const s1 = syncLegacyAdditions({ dataDir, legacyRootDir: legacyDir, memoryEngine, sessionWorkspace });
  assert.equal(s1.addedMemories, 1);
  assert.equal(s1.addedWorkspaces, 1);

  const s2 = syncLegacyAdditions({ dataDir, legacyRootDir: legacyDir, memoryEngine, sessionWorkspace });
  assert.equal(s2.addedMemories, 0);
  assert.equal(s2.addedWorkspaces, 0);
  assert.equal(memoryEngine.list({ workspace: "*" }).length, 2);
});

test("memoryEngine.recall refreshes lastAccessedAt and extractAutoMemoryCandidate filters safely", (t) => {
  const dir = mkTempDir("jarvis-mem-access-");
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const engine = createMemoryEngine(dir);
  const t0 = 1_700_000_000_000;
  const saved = engine.remember({
    content: "用户最喜欢抹茶拿铁不加糖",
    type: "preference",
    workspace: "*",
    nowMs: t0
  });
  assert.equal(saved.lastAccessedAt, t0);

  const t1 = t0 + 120_000;
  const rec = engine.recall({ query: "抹茶拿铁", workspace: "*", nowMs: t1 });
  assert.equal(rec.cards.length, 1);
  const reloaded = engine.list({ workspace: "*" }).find((c) => c.id === saved.id);
  assert.equal(reloaded.lastAccessedAt, t1);
  assert.equal(reloaded.updatedAt, t0);

  assert.equal(extractAutoMemoryCandidate("帮我查一下今天的内存占用？"), null);
  assert.equal(extractAutoMemoryCandidate("打开QQ发一条消息"), null);
  assert.equal(extractAutoMemoryCandidate("你今天心情好不好呢"), null);
  const c1 = extractAutoMemoryCandidate("记住我下周三上午十点有高数考试");
  assert.equal(c1?.type, "fact");
  assert.ok(c1?.content.includes("高数考试"));
  const c2 = extractAutoMemoryCandidate("以后叫我小舟就好啦");
  assert.equal(c2?.type, "relationship");
  assert.ok(c2?.content.includes("小舟"));
  const c3 = extractAutoMemoryCandidate("我特别讨厌香菜和折耳根");
  assert.equal(c3?.type, "preference");
});

test("evolveFromTurn evolves mood + relationship and openclaw runs evolve + summarize with LLM", async (t) => {
  const dataDir = mkTempDir("jarvis-openclaw-evolve-");
  const gwTokenFile = path.join(dataDir, "gateway.token");
  fs.writeFileSync(gwTokenFile, "mock-gw-token-123");

  const mockGateway = http.createServer(async (req, res) => {
    const chunks = [];
    for await (const c of req) chunks.push(c);
    const payload = JSON.parse(Buffer.concat(chunks).toString("utf8"));
    const isCompaction = String(payload?.messages?.[0]?.content || "").includes("对话历史摘要器");
    const replyText = isCompaction
      ? "主题：饮品偏好与日常问候；结论：已确认用户喜欢冰拿铁。"
      : "好呀，本小姐记住啦！";

    res.writeHead(200, { "Content-Type": "text/event-stream; charset=utf-8" });
    res.write(`data: ${JSON.stringify({ choices: [{ delta: { content: replyText } }] })}\n\n`);
    res.write("data: [DONE]\n\n");
    res.end();
  });
  await new Promise((r) => mockGateway.listen(0, "127.0.0.1", r));

  const daemon = createDaemonServer({
    port: 0,
    host: "127.0.0.1",
    daemonToken: "evolve-daemon-tok",
    dataDir,
    gatewayUrl: `http://127.0.0.1:${mockGateway.address().port}`,
    gatewayTokenFile: gwTokenFile,
    heartbeatMs: 0
  });
  const { port } = await daemon.start();
  t.after(async () => {
    await daemon.stop();
    mockGateway.close();
    fs.rmSync(dataDir, { recursive: true, force: true });
  });
  const base = `http://127.0.0.1:${port}`;
  const hdrs = { Authorization: "Bearer evolve-daemon-tok", "Content-Type": "application/json" };

  // State engine unit check: evolveFromTurn + computeDecayedMood
  const tmpStateDir = mkTempDir("jarvis-st-unit-");
  t.after(() => fs.rmSync(tmpStateDir, { recursive: true, force: true }));
  const se = createStateEngine(tmpStateDir);
  const beforeExp = se.getSnapshot().relationship.sharedExperienceCount;
  const afterEvo = se.evolveFromTurn({ userText: "谢谢你啦辛苦了，抱抱，我好累啊", nowMs: 1_700_000_000_000 });
  assert.equal(afterEvo.relationship.sharedExperienceCount, beforeExp + 1);
  assert.ok(afterEvo.characterState.mood.concern > 0.20);
  const later = computeDecayedMood(afterEvo.characterState, 1_700_000_000_000 + 4 * 3600 * 1000);
  assert.ok(Math.abs(later.concern - 0.20) < Math.abs(afterEvo.characterState.mood.concern - 0.20));

  // OpenClaw session chat turn -> triggers post-turn mood/rel evolution & auto memory extraction
  await fetch(`${base}/api/sessions`, {
    method: "POST",
    headers: hdrs,
    body: JSON.stringify({ id: "oc_test", title: "OC测试" })
  });
  const chatRes = await fetch(`${base}/api/sessions/oc_test/chat`, {
    method: "POST",
    headers: hdrs,
    body: JSON.stringify({ text: "谢谢你陪我，记住我每周五都会喝冰拿铁" })
  });
  assert.equal(chatRes.status, 202);

  for (let i = 0; i < 30; i++) {
    await new Promise((r) => setTimeout(r, 100));
    const mr = await (await fetch(`${base}/api/sessions/oc_test/messages`, { headers: hdrs })).json();
    const ast = (mr.messages || []).find((m) => m.role === "assistant");
    if (!mr.running && ast?.status === "done") break;
  }

  const stJson = await (await fetch(`${base}/api/state`, { headers: hdrs })).json();
  assert.ok(stJson.relationship.sharedExperienceCount >= 1);
  const memJson = await (await fetch(`${base}/api/memories`, { headers: hdrs })).json();
  assert.ok(memJson.memories.some((c) => c.content.includes("每周五都会喝冰拿铁")));

  // Add enough messages then compact while engine=openclaw -> uses LLM mock, not just heuristic!
  for (let i = 0; i < 6; i++) {
    await fetch(`${base}/api/sessions/oc_test/messages`, {
      method: "POST",
      headers: hdrs,
      body: JSON.stringify({ role: i % 2 === 0 ? "user" : "assistant", content: `填充消息 ${i}` })
    });
  }
  const compRes = await (await fetch(`${base}/api/sessions/oc_test/compact`, { method: "POST", headers: hdrs })).json();
  assert.equal(compRes.compacted, true);
  assert.ok(compRes.rollingSummary.includes("已确认用户喜欢冰拿铁"));
});

test("OpenClaw plugin manifest and index.js unify memory, workspace, and persona_policy via /internal/local-tool", () => {
  const idx = fs.readFileSync(path.resolve("app/src/main/assets/openclaw/overrides/jarvis-plugin/index.js"), "utf8");
  const manifest = JSON.parse(fs.readFileSync(path.resolve("app/src/main/assets/openclaw/overrides/jarvis-plugin/openclaw.plugin.json"), "utf8"));
  assert.ok(idx.includes("/internal/local-tool"));
  assert.ok(idx.includes("callDaemonLocalTool(\"jarvis_companion_memory\""));
  assert.ok(idx.includes("callDaemonLocalTool(\"jarvis_workspace\""));
  assert.ok(idx.includes("callDaemonLocalTool(\"jarvis_persona_policy\""));
  assert.ok(manifest.contracts.tools.includes("jarvis_persona_policy"));
});

test("Workspace write_file alias normalization, path error isolation, and schema definitions prevent invalid_path turn crash", async (t) => {
  const bc = createBridgeClient();
  const wsToolDef = bc.getToolDefinitions().find((d) => d.function?.name === "jarvis_workspace");
  assert.ok(wsToolDef?.function?.parameters?.properties?.path);
  assert.ok(wsToolDef?.function?.parameters?.properties?.workspace);
  assert.ok(wsToolDef?.function?.parameters?.properties?.content);

  const dataDir = mkTempDir("jarvis-ws-alias-");
  const daemonToken = "ws-alias-daemon-tok";
  let llmCallCount = 0;
  let capturedToolMsgs = [];

  const mockLlm = http.createServer(async (req, res) => {
    const chunks = [];
    for await (const c of req) chunks.push(c);
    const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
    llmCallCount++;
    if (llmCallCount === 1) {
      // Simulate malformed tool call missing path/workspace
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({
        choices: [{
          message: {
            content: "",
            tool_calls: [{
              id: "call_bad_ws",
              type: "function",
              function: { name: "jarvis_workspace", arguments: JSON.stringify({ action: "write_file", content: "测试内容" }) }
            }]
          }
        }]
      }));
      return;
    }
    capturedToolMsgs = (body.messages || []).filter((m) => m.role === "tool");
    res.writeHead(200, { "Content-Type": "application/json" });
    res.end(JSON.stringify({
      choices: [{
        message: { content: "刚才路径参数缺了一点，不过现在已平稳继续对话啦。" }
      }]
    }));
  });
  await new Promise((r) => mockLlm.listen(0, "127.0.0.1", r));

  const daemon = createDaemonServer({
    port: 0,
    host: "127.0.0.1",
    daemonToken,
    dataDir,
    heartbeatMs: 0
  });
  const { port } = await daemon.start();
  t.after(async () => {
    await daemon.stop();
    mockLlm.close();
    fs.rmSync(dataDir, { recursive: true, force: true });
  });

  const base = `http://127.0.0.1:${port}`;
  const hdrs = { Authorization: `Bearer ${daemonToken}`, "Content-Type": "application/json" };

  // 1. Alias normalization: room + name -> workspace + path
  const aliasRes = await fetch(`${base}/internal/local-tool`, {
    method: "POST",
    headers: hdrs,
    body: JSON.stringify({
      tool: "jarvis_workspace",
      args: { action: "write_file", room: "草莓阁", name: "练技术清单.md", content: "第一条记录" }
    })
  });
  assert.equal(aliasRes.status, 200);
  const aliasJson = await aliasRes.json();
  assert.equal(aliasJson.ok, true);
  assert.equal(aliasJson.path, "练技术清单.md");

  const readBack = await fetch(`${base}/api/workspaces/${encodeURIComponent("草莓阁")}/files/${encodeURIComponent("练技术清单.md")}`, {
    headers: { Authorization: `Bearer ${daemonToken}` }
  });
  assert.equal(readBack.status, 200);
  const readJson = await readBack.json();
  assert.equal(readJson.content, "第一条记录");

  // 2. Missing path or traversal returns { ok: false, error } without throwing 500
  const missingRes = await fetch(`${base}/internal/local-tool`, {
    method: "POST",
    headers: hdrs,
    body: JSON.stringify({ tool: "jarvis_workspace", args: { action: "write_file", content: "orphan" } })
  });
  assert.equal(missingRes.status, 200);
  const missingJson = await missingRes.json();
  assert.equal(missingJson.ok, false);
  assert.equal(missingJson.error, "path_required");

  const travRes = await fetch(`${base}/internal/local-tool`, {
    method: "POST",
    headers: hdrs,
    body: JSON.stringify({ tool: "jarvis_workspace", args: { action: "write_file", workspace: "草莓阁", path: "../escape.md", content: "x" } })
  });
  assert.equal(travRes.status, 200);
  const travJson = await travRes.json();
  assert.equal(travJson.ok, false);
  assert.ok(travJson.error);

  // 3. native_loop recovers cleanly on malformed tool args instead of aborting with invalid_path
  await fetch(`${base}/api/settings`, {
    method: "PUT",
    headers: hdrs,
    body: JSON.stringify({
      engine: "native_loop",
      modelBaseUrl: `http://127.0.0.1:${mockLlm.address().port}/v1`,
      modelApiKey: "test-key",
      modelName: "mock-model"
    })
  });
  await fetch(`${base}/api/sessions`, {
    method: "POST",
    headers: hdrs,
    body: JSON.stringify({ id: "nl_recover", title: "恢复测试" })
  });
  const chatRes = await fetch(`${base}/api/sessions/nl_recover/chat`, {
    method: "POST",
    headers: hdrs,
    body: JSON.stringify({ text: "帮我记一笔" })
  });
  assert.equal(chatRes.status, 202);

  let doneMsg = null;
  for (let i = 0; i < 40; i++) {
    await new Promise((r) => setTimeout(r, 80));
    const mr = await (await fetch(`${base}/api/sessions/nl_recover/messages`, { headers: { Authorization: `Bearer ${daemonToken}` } })).json();
    const ast = (mr.messages || []).find((m) => m.role === "assistant");
    if (!mr.running && ast?.status === "done") {
      doneMsg = ast;
      break;
    }
  }
  assert.ok(doneMsg, "native_loop must complete with done instead of erroring out");
  assert.equal(doneMsg.status, "done");
  assert.ok(doneMsg.content.includes("平稳继续对话"));
  assert.ok(capturedToolMsgs.some((m) => String(m.content || "").includes("path_required")));
});
