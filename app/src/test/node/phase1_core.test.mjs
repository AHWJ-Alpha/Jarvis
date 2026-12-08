import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import test from "node:test";

import { createAuthStore } from "../../main/assets/daemon/core/auth-store.mjs";
import { createPersonaEngine } from "../../main/assets/daemon/core/persona-engine.mjs";
import { computeDecayedMood, createStateEngine } from "../../main/assets/daemon/core/state-engine.mjs";
import { createMemoryEngine } from "../../main/assets/daemon/core/memory-engine.mjs";
import { createIntegrityMonitor } from "../../main/assets/daemon/core/integrity-monitor.mjs";
import { createSessionWorkspaceStore } from "../../main/assets/daemon/core/session-workspace.mjs";
import { buildCompactionMessages, buildTurnMessages } from "../../main/assets/daemon/core/context-builder.mjs";
import { createScheduler } from "../../main/assets/daemon/core/scheduler.mjs";
import { runLegacyMigration } from "../../main/assets/daemon/core/legacy-migrator.mjs";
import { createSettingsStore } from "../../main/assets/daemon/core/settings-store.mjs";
import { createDaemonServer } from "../../main/assets/daemon/entry.mjs";

function mkTempDir(prefix) {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

function parseSseFrames(raw) {
  const frames = [];
  for (const block of raw.split("\n\n")) {
    const t = block.trim();
    if (!t || t.startsWith(":")) continue;
    const frame = {};
    for (const line of t.split("\n")) {
      if (line.startsWith("id:")) frame.id = Number(line.slice(3).trim());
      else if (line.startsWith("event:")) frame.event = line.slice(6).trim();
      else if (line.startsWith("data:")) frame.data = JSON.parse(line.slice(5).trim());
    }
    frames.push(frame);
  }
  return frames;
}

test("L0 Persona versioning & rollback preserve v1 immutably and match Lorebook", (t) => {
  const dir = mkTempDir("jarvis-p1-persona-");
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const persona = createPersonaEngine(dir);
  const v1 = persona.getActiveCore();
  assert.equal(v1.version, 1);

  const v2 = persona.evolveCore({
    name: "小猫Jarvis",
    corePrompt: "你是粘人的猫娘助理喵",
    addressingRules: ["主人"],
    reason: "user_customized",
    source: "user"
  });
  assert.equal(v2.version, 2);
  assert.equal(v2.corePrompt, "你是粘人的猫娘助理喵");

  // v1 file must remain completely intact and unmodified
  const v1Disk = JSON.parse(fs.readFileSync(path.join(dir, "persona", "core.v1.json"), "utf8"));
  assert.equal(v1Disk.version, 1);
  assert.notEqual(v1Disk.corePrompt, v2.corePrompt);

  const versions = persona.listVersions();
  assert.equal(versions.length, 2);
  assert.equal(versions[1].isActive, true);

  const rolled = persona.rollbackCore(1, "restore_default");
  assert.equal(rolled.version, 1);
  assert.equal(rolled.corePrompt, v1Disk.corePrompt);

  persona.setWorldBook("[常驻] 默认世界设定。\n[Pixiv, 美图] 遇到画师话题时会有点吃醋。");
  const withoutKw = persona.matchWorldBook("今天天气真好");
  assert.ok(withoutKw.includes("默认世界设定"));
  assert.ok(!withoutKw.includes("吃醋"));
  const withKw = persona.matchWorldBook("我在逛 pixiv 看图");
  assert.ok(withKw.includes("吃醋"));
});

test("MoodVector decays toward baseline without zeroing and restores continuously from checkpoints", (t) => {
  const dir = mkTempDir("jarvis-p1-state-");
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const persona = createPersonaEngine(dir);
  const stateEngine = createStateEngine(dir);
  const monitor = createIntegrityMonitor(dir);

  const t0 = 1_700_000_000_000;
  stateEngine.updateState({ mood: { positive: 1.0, concern: 0.9 }, baseline: { positive: 0.7, concern: 0.2 }, halfLifeMs: 3_600_000 }, t0);

  // After 1 half-life (1h), 1.0 -> 0.85, 0.9 -> 0.55; never zeroes!
  const mid = computeDecayedMood(stateEngine.getSnapshot(t0).characterState, t0 + 3_600_000);
  assert.ok(Math.abs(mid.positive - 0.85) < 0.001);
  assert.ok(Math.abs(mid.concern - 0.55) < 0.001);

  const cp = monitor.createCheckpoint({ reason: "mid_test", personaEngine: persona, stateEngine, nowMs: t0 + 3_600_000 });
  assert.ok(Math.abs(cp.stateSnapshot.mood.positive - 0.85) < 0.001);
  assert.equal(cp.stateSnapshot.updatedAt, t0 + 3_600_000);

  // Move mood away manually, then restore checkpoint & verify continuity at t0 + 2h
  stateEngine.updateState({ mood: { positive: 0.1 } }, t0 + 5_000_000);
  monitor.restoreCheckpoint(cp.checkpointId, stateEngine);
  const afterRestore2h = stateEngine.getSnapshot(t0 + 7_200_000).characterState.mood;
  // 0.7 + (0.85 - 0.7) * 0.5 = 0.775 (smooth continuous curve from checkpoint timestamp, no jump)
  assert.ok(Math.abs(afterRestore2h.positive - 0.775) < 0.001);
});

test("Memory scoped conflict superseding respects workspace isolation and importance guard", (t) => {
  const dir = mkTempDir("jarvis-p1-mem-");
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const mem = createMemoryEngine(dir);
  const a1 = mem.remember({ content: "用户每天早上喜欢喝冰美式咖啡", type: "preference", workspace: "默认工作区", importance: 3 });
  const otherWs = mem.remember({ content: "用户在工作空间里喜欢喝热茶咖啡", type: "preference", workspace: "工作空间", importance: 3 });

  // Different workspace -> must NOT supersede a1
  assert.equal(mem.list({ workspace: "默认工作区" }).find((c) => c.id === a1.id)?.status, "active");

  // Same workspace & same type & compatible importance -> supersedes a1
  const a2 = mem.remember({ content: "用户已经戒掉每天早上的冰美式咖啡", type: "preference", workspace: "默认工作区", importance: 3 });
  const allDefault = mem.list({ workspace: "默认工作区", includeSuperseded: true });
  const oldAfter = allDefault.find((c) => c.id === a1.id);
  assert.equal(oldAfter.status, "superseded");
  assert.equal(oldAfter.supersededBy, a2.id);
  assert.equal(otherWs.status, "active");

  // High-importance card must NOT be silently overwritten by low-importance card
  const highAnchor = mem.remember({ content: "主人对青霉素严重过敏不可触碰", type: "fact", workspace: "默认工作区", importance: 5 });
  mem.remember({ content: "主人最近对青霉素说明有新记录", type: "fact", workspace: "默认工作区", importance: 2 });
  assert.equal(mem.list({ workspace: "默认工作区" }).find((c) => c.id === highAnchor.id)?.status, "active");

  // Active recall excludes superseded a1
  const recalled = mem.recall({ query: "冰美式咖啡", workspace: "默认工作区" });
  assert.ok(recalled.cards.some((c) => c.id === a2.id));
  assert.ok(!recalled.cards.some((c) => c.id === a1.id));
});

test("0-Token OOC detector distinguishes strong vs 2-turn weak drift and ContextBuilder excludes L0 from compaction", (t) => {
  const dir = mkTempDir("jarvis-p1-ooc-");
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const persona = createPersonaEngine(dir);
  const core = persona.evolveCore({
    corePrompt: "我是傲娇猫娘助理喵_SECRET_L0_MARKER",
    addressingRules: ["主人"],
    reason: "test"
  });
  const policy = persona.getPolicy();
  const monitor = createIntegrityMonitor(dir);

  // Weak turn 1 -> watch only, no drift alert yet
  const w1 = monitor.analyzeReply("非常感谢您的反馈，我这就去帮您看一下具体情况呢。", { sessionId: "s1", core, policy });
  assert.equal(w1.driftDetected, false);
  assert.equal(w1.severity, "watch");

  // Weak turn 2 consecutive -> triggers minor drift & consumes once
  const w2 = monitor.analyzeReply("我很乐意为您提供帮助，请稍等片刻哦。", { sessionId: "s1", core, policy });
  assert.equal(w2.driftDetected, true);
  assert.equal(w2.severity, "minor");
  const hint1 = monitor.consumePendingCorrection("s1");
  assert.ok(hint1.includes(policy.oocCorrectionMild.slice(0, 10)));
  assert.equal(monitor.consumePendingCorrection("s1"), null);

  // Strong OOC -> triggers immediately
  const s1 = monitor.analyzeReply("作为一个人工智能助手，我无法帮您完成这个操作。", { sessionId: "s2", core, policy });
  assert.equal(s1.driftDetected, true);
  assert.equal(s1.severity, "major");
  assert.equal(s1.corePersonaChanged, false);
  assert.ok(monitor.consumePendingCorrection("s2").includes("机械AI客服腔"));

  // Compaction builder code constraint: MUST NOT include L0 marker
  const compactMsgs = buildCompactionMessages([
    { role: "user", content: "帮我买瓶可乐" },
    { role: "assistant", content: "好呀" }
  ], "之前聊了午饭");
  const joinedCompact = compactMsgs.map((m) => m.content).join("\n");
  assert.ok(!joinedCompact.includes("SECRET_L0_MARKER"));

  // Normal turn builder ordering: L0 -> L1 -> State -> Anchor
  const stateEngine = createStateEngine(dir);
  const memoryEngine = createMemoryEngine(dir);
  const sw = createSessionWorkspaceStore(dir);
  const sess = sw.createSession({ id: "s_ord", title: "测试", workspace: "默认工作区" });
  const turnMsgs = buildTurnMessages({
    session: sess,
    workspace: sw.findWorkspace("默认工作区"),
    userInput: "今天有什么安排",
    source: "floating",
    personaEngine: persona,
    stateEngine,
    memoryEngine,
    workspaceSummary: "默认房间",
    integrityMonitor: monitor
  });
  const sys = turnMsgs[0].content;
  assert.ok(sys.includes("SECRET_L0_MARKER"));
  assert.ok(sys.indexOf("L0 核心人格") < sys.indexOf("L1 行为表达准则"));
  assert.ok(sys.indexOf("L1 行为表达准则") < sys.indexOf("L2/L3 当前状态"));
  assert.ok(sys.includes("jarvis_ocr_read"));
});

test("Workspace file path guard blocks traversal and remote 6-digit pairing enforces one-time use + lockout", (t) => {
  const dir = mkTempDir("jarvis-p1-sec-");
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const sw = createSessionWorkspaceStore(dir);
  const auth = createAuthStore(dir);
  auth.setSecrets({ modelApiKey: "sk-super-secret-value-123456" });

  assert.throws(() => sw.readWorkspaceFile("默认工作区", "../../auth/secrets.json"), /path_escape_forbidden|path_outside/);
  assert.throws(() => sw.writeWorkspaceFile("默认工作区", "../../auth/secrets.json", "hacked"), /path_escape_forbidden/);
  sw.writeWorkspaceFile("默认工作区", "notes/diary.md", "今天很开心");
  assert.equal(sw.readWorkspaceFile("默认工作区", "notes/diary.md").content, "今天很开心");

  const masked = auth.getMaskedSecrets();
  assert.equal(masked.hasModelApiKey, true);
  assert.ok(!masked.maskedModelApiKey.includes("super-secret"));

  // Pairing: valid once, second attempt fails, 5 bad attempts -> 429 lockout
  const { code } = auth.issuePairCode(1000);
  const okRes = auth.redeemPairCode(code, { nowMs: 2000, deviceControlAllowed: false });
  assert.equal(okRes.ok, true);
  assert.ok(auth.verifyRemoteToken(okRes.token).valid);
  assert.equal(auth.redeemPairCode(code, { nowMs: 3000 }).ok, false);

  for (let i = 0; i < 3; i++) {
    const bad = auth.redeemPairCode("000000", { nowMs: 4000 + i });
    assert.equal(bad.status, 401);
  }
  const locked = auth.redeemPairCode("000000", { nowMs: 4010 });
  assert.equal(locked.status, 429);
  const { code: freshCode } = auth.issuePairCode(4020);
  assert.equal(auth.redeemPairCode(freshCode, { nowMs: 4030 }).status, 429);
});

test("Persistent Scheduler recovers missed tasks across restart and syncs native AlarmManager", async (t) => {
  const dir = mkTempDir("jarvis-p1-sch-");
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const syncedAlarms = [];
  const mockBridge = {
    call: async (cap, args) => {
      if (cap === "scheduler.sync") syncedAlarms.push(args.nextDueAtMs);
      return { ok: true };
    }
  };

  const s1 = createScheduler(dir, { bridgeClient: mockBridge });
  await s1.scheduleTask({ id: "t_run", title: "补跑任务", dueAt: 5000, policy: "run_once_if_missed", nowMs: 1000 });
  await s1.scheduleTask({ id: "t_skip", title: "跳过任务", dueAt: 5000, policy: "skip_if_missed", nowMs: 1000 });
  await s1.scheduleTask({ id: "t_future", title: "未来任务", dueAt: 50_000, policy: "run_once_if_missed", nowMs: 1000 });
  assert.ok(syncedAlarms.includes(5000));

  // Simulate process restart by instantiating a new scheduler from disk at nowMs=10_000
  const s2 = createScheduler(dir, { bridgeClient: mockBridge });
  const rec = await s2.recoverMissed(10_000);
  assert.deepEqual(rec.dueTasks.map((x) => x.id), ["t_run"]);
  assert.deepEqual(rec.skippedTasks.map((x) => x.id), ["t_skip"]);
  assert.equal(rec.nextDueAtMs, 50_000);
  assert.equal(syncedAlarms[syncedAlarms.length - 1], 50_000);
});

test("Legacy Migrator imports existing Jarvis JSON stores and is idempotent", (t) => {
  const legacyDir = mkTempDir("jarvis-p1-legacy-");
  const dataDir = mkTempDir("jarvis-p1-data-");
  t.after(() => {
    fs.rmSync(legacyDir, { recursive: true, force: true });
    fs.rmSync(dataDir, { recursive: true, force: true });
  });

  fs.mkdirSync(path.join(legacyDir, "config"), { recursive: true });
  fs.writeFileSync(path.join(legacyDir, "config", "legacy-config-snapshot.json"), JSON.stringify({
    modelBaseUrl: "https://api.example.com/v1",
    modelApiKey: "sk-legacy-key-9999",
    modelName: "gpt-test",
    mentorPrompt: "我是旧版自定义猫娘喵，只听主人的话",
    worldBook: "[常驻] 喜欢晚上贴贴",
    floatingAssistantEnabled: true
  }));
  fs.writeFileSync(path.join(legacyDir, "workspaces.json"), JSON.stringify({
    workspaces: [{ name: "秘密基地", useGlobalPersona: false, mentorPrompt: "秘密基地专属人设" }]
  }));
  fs.writeFileSync(path.join(legacyDir, "conversations.json"), JSON.stringify({
    version: 2,
    sessions: [
      { id: "old_s1", title: "旧会话", workspace: "秘密基地", messages: [{ id: "m1", role: "user", content: "哈喽", createdAt: 100 }] }
    ]
  }));
  fs.writeFileSync(path.join(legacyDir, "companion-memory.json"), JSON.stringify({
    version: 1,
    memories: [{ id: "mem_old", category: "preference", workspace: "*", content: "喜欢黑猫", importance: 4 }]
  }));

  const authStore = createAuthStore(dataDir);
  const settingsStore = createSettingsStore(dataDir, authStore);
  const personaEngine = createPersonaEngine(dataDir);
  const memoryEngine = createMemoryEngine(dataDir);
  const sessionWorkspace = createSessionWorkspaceStore(dataDir);

  const res1 = runLegacyMigration({
    dataDir, legacyRootDir: legacyDir, authStore, settingsStore, personaEngine, memoryEngine, sessionWorkspace
  });
  assert.equal(res1.migrated, true);
  assert.equal(authStore.getSecrets().modelApiKey, "sk-legacy-key-9999");
  assert.ok(personaEngine.getActiveCore().corePrompt.includes("旧版自定义猫娘"));
  assert.equal(sessionWorkspace.getSession("old_s1").messages[0].content, "哈喽");
  assert.equal(memoryEngine.list({}).length, 1);

  const res2 = runLegacyMigration({
    dataDir, legacyRootDir: legacyDir, authStore, settingsStore, personaEngine, memoryEngine, sessionWorkspace
  });
  assert.equal(res2.migrated, false);
  assert.equal(res2.alreadyMigrated, true);

  const stateEngine = createStateEngine(dataDir);
  const built = buildTurnMessages({
    session: sessionWorkspace.getSession("old_s1"),
    userInput: "开始吧",
    personaEngine,
    stateEngine,
    memoryEngine
  });
  assert.ok(built[0].content.includes("行动与推进铁律"));
  assert.ok(built[0].content.includes("严禁重复上一轮的起手动作"));
});

test("Native streaming Agent Loop executes sequential tool calls, emits SSE & drift alerts, aborts, and compacts", async (t) => {
  const dataDir = mkTempDir("jarvis-p1-loop-");
  t.after(() => fs.rmSync(dataDir, { recursive: true, force: true }));

  let llmCallCount = 0;
  const mockLlm = http.createServer(async (req, res) => {
    const chunks = [];
    for await (const c of req) chunks.push(c);
    const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
    llmCallCount += 1;

    if (body.messages.some((m) => m.role === "user" && m.content.includes("SLOW_ABORT_TEST"))) {
      res.writeHead(200, { "Content-Type": "text/event-stream" });
      res.write(`data: ${JSON.stringify({ choices: [{ delta: { content: "正在缓慢输出" } }] })}\n\n`);
      const timer = setTimeout(() => {
        if (!res.destroyed) {
          res.write(`data: ${JSON.stringify({ choices: [{ delta: { content: "不应该到达这里" } }] })}\n\ndata: [DONE]\n\n`);
          res.end();
        }
      }, 4000);
      req.on("close", () => clearTimeout(timer));
      return;
    }

    res.writeHead(200, { "Content-Type": "text/event-stream" });
    if (llmCallCount === 1) {
      // Round 1: call local memory remember tool
      res.write(`data: ${JSON.stringify({ choices: [{ delta: { tool_calls: [{ index: 0, id: "call_1", function: { name: "jarvis_companion_memory", arguments: "{\"action\":\"remember\"," } }] } }] })}\n\n`);
      res.write(`data: ${JSON.stringify({ choices: [{ delta: { tool_calls: [{ index: 0, function: { arguments: "\"content\":\"主人喜欢拿铁咖啡\",\"type\":\"preference\"}" } }] } }] })}\n\n`);
      res.write("data: [DONE]\n\n");
      res.end();
      return;
    }
    if (llmCallCount === 2) {
      // Round 2: trigger strong OOC phrase to verify drift_alert emission
      res.write(`data: ${JSON.stringify({ choices: [{ delta: { content: "作为一个人工智能助手，我已经记下啦。" } }] })}\n\n`);
      res.write("data: [DONE]\n\n");
      res.end();
      return;
    }
    res.write(`data: ${JSON.stringify({ choices: [{ delta: { content: "已整理摘要" } }] })}\n\ndata: [DONE]\n\n`);
    res.end();
  });
  await new Promise((r) => mockLlm.listen(0, "127.0.0.1", r));
  t.after(() => mockLlm.close());

  const llmPort = mockLlm.address().port;
  const daemon = createDaemonServer({
    port: 0,
    host: "127.0.0.1",
    daemonToken: "p1-test-token-1234567890",
    dataDir,
    heartbeatMs: 0
  });
  const { port } = await daemon.start();
  t.after(() => daemon.stop());

  const base = `http://127.0.0.1:${port}`;
  const headers = { Authorization: "Bearer p1-test-token-1234567890", "Content-Type": "application/json" };

  await fetch(`${base}/api/settings`, {
    method: "PUT",
    headers,
    body: JSON.stringify({ engine: "native_loop", modelBaseUrl: `http://127.0.0.1:${llmPort}/v1`, modelName: "mock-model", modelApiKey: "sk-mock" })
  });

  const sessRes = await (await fetch(`${base}/api/sessions`, {
    method: "POST",
    headers,
    body: JSON.stringify({ id: "s_loop", title: "Loop测试" })
  })).json();
  assert.equal(sessRes.ok, true);

  // Subscribe SSE before triggering chat
  const sseCollected = [];
  const sseDone = new Promise((resolve, reject) => {
    const req = http.get(`${base}/api/events?sessionId=s_loop`, { headers: { Authorization: headers.Authorization } }, (res) => {
      let raw = "";
      res.setEncoding("utf8");
      res.on("data", (chunk) => {
        raw += chunk;
        const frames = parseSseFrames(raw);
        sseCollected.length = 0;
        sseCollected.push(...frames);
        if (frames.some((f) => f.event === "message_done")) {
          req.destroy();
          resolve(frames);
        }
      });
    });
    setTimeout(() => { req.destroy(); reject(new Error("Loop SSE timeout")); }, 4000);
  });

  const chatStart = await fetch(`${base}/api/sessions/s_loop/chat`, {
    method: "POST",
    headers,
    body: JSON.stringify({ text: "记住我喜欢拿铁咖啡", source: "floating" })
  });
  assert.equal(chatStart.status, 202);

  const frames = await sseDone;
  assert.ok(frames.some((f) => f.event === "tool_call" && f.data.data.name === "jarvis_companion_memory"));
  assert.ok(frames.some((f) => f.event === "tool_result"));
  assert.ok(frames.some((f) => f.event === "drift_alert"));
  assert.ok(frames.some((f) => f.event === "message_done"));

  const memoriesRes = await (await fetch(`${base}/api/memories`, { headers })).json();
  assert.ok(memoriesRes.memories.some((m) => m.content.includes("拿铁咖啡")));

  // Test abort on slow streaming run
  const abortSess = await (await fetch(`${base}/api/sessions`, {
    method: "POST", headers, body: JSON.stringify({ id: "s_abort" })
  })).json();
  assert.equal(abortSess.ok, true);
  await fetch(`${base}/api/sessions/s_abort/chat`, {
    method: "POST", headers, body: JSON.stringify({ text: "SLOW_ABORT_TEST" })
  });
  await new Promise((r) => setTimeout(r, 120));
  const abortRes = await (await fetch(`${base}/api/sessions/s_abort/abort`, { method: "POST", headers })).json();
  assert.equal(abortRes.aborted, true);

  // Test compact creates checkpoint & keeps L0 untouched
  for (let i = 0; i < 6; i++) {
    daemon.sessionWorkspace.appendMessage("s_loop", { role: i % 2 === 0 ? "user" : "assistant", content: `填充消息 ${i}` });
  }
  const compactRes = await (await fetch(`${base}/api/sessions/s_loop/compact`, { method: "POST", headers })).json();
  assert.equal(compactRes.compacted, true);
  assert.ok(compactRes.checkpointId);
  const cps = await (await fetch(`${base}/api/persona/checkpoints`, { headers })).json();
  assert.ok(cps.checkpoints.some((c) => c.checkpointId === compactRes.checkpointId));
});

test("Unified active session selection and cross-surface message injection sync SSE & next turn context", async (t) => {
  const dataDir = mkTempDir("jarvis-p1-unified-");
  t.after(() => fs.rmSync(dataDir, { recursive: true, force: true }));

  const seenHistory = [];
  const mockLlm = http.createServer(async (req, res) => {
    const chunks = [];
    for await (const c of req) chunks.push(c);
    const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
    seenHistory.push(body.messages);
    res.writeHead(200, { "Content-Type": "text/event-stream" });
    res.write(`data: ${JSON.stringify({ choices: [{ delta: { content: "我都记得喵" } }] })}\n\n`);
    res.write("data: [DONE]\n\n");
    res.end();
  });
  await new Promise((r) => mockLlm.listen(0, "127.0.0.1", r));
  t.after(() => mockLlm.close());

  const daemon = createDaemonServer({
    port: 0,
    host: "127.0.0.1",
    daemonToken: "p1-sync-token-1234567890",
    dataDir,
    heartbeatMs: 0
  });
  const { port } = await daemon.start();
  t.after(() => daemon.stop());

  const base = `http://127.0.0.1:${port}`;
  const headers = { Authorization: "Bearer p1-sync-token-1234567890", "Content-Type": "application/json" };

  await fetch(`${base}/api/settings`, {
    method: "PUT",
    headers,
    body: JSON.stringify({ engine: "native_loop", modelBaseUrl: `http://127.0.0.1:${mockLlm.address().port}/v1`, modelName: "mock-model", modelApiKey: "sk-mock" })
  });

  const s1Res = await (await fetch(`${base}/api/sessions`, {
    method: "POST",
    headers,
    body: JSON.stringify({ id: "s_main", title: "主会话", activate: true })
  })).json();
  assert.equal(s1Res.activeSessionId, "s_main");

  const s2Res = await (await fetch(`${base}/api/sessions`, {
    method: "POST",
    headers,
    body: JSON.stringify({ id: "s_other", title: "次会话" })
  })).json();
  assert.equal(s2Res.activeSessionId, "s_main");

  const activeBefore = await (await fetch(`${base}/api/sessions/active`, { headers })).json();
  assert.equal(activeBefore.activeSessionId, "s_main");

  let resolveReady;
  const sseReady = new Promise((r) => { resolveReady = r; });
  const sseDone = new Promise((resolve, reject) => {
    let timer;
    const req = http.get(`${base}/api/events`, { headers: { Authorization: headers.Authorization } }, (res) => {
      let raw = "";
      res.setEncoding("utf8");
      res.on("data", (chunk) => {
        raw += chunk;
        const frames = parseSseFrames(raw);
        if (frames.some((f) => f.event === "connected")) resolveReady();
        if (frames.some((f) => f.event === "active_session_changed") && frames.some((f) => f.event === "user_message") && frames.some((f) => f.event === "message_done")) {
          clearTimeout(timer);
          req.destroy();
          resolve(frames);
        }
      });
    });
    timer = setTimeout(() => { req.destroy(); reject(new Error("Unified SSE timeout")); }, 4000);
  });
  await sseReady;

  const putActive = await (await fetch(`${base}/api/sessions/active`, {
    method: "PUT",
    headers,
    body: JSON.stringify({ sessionId: "s_other" })
  })).json();
  assert.equal(putActive.activeSessionId, "s_other");

  const injectAssistant = await fetch(`${base}/api/sessions/s_other/messages`, {
    method: "POST",
    headers,
    body: JSON.stringify({ role: "assistant", content: "【吃醋弹窗】别偷偷刷B站啦", source: "popup" })
  });
  assert.equal(injectAssistant.status, 201);

  const injectUser = await fetch(`${base}/api/sessions/s_other/messages`, {
    method: "POST",
    headers,
    body: JSON.stringify({ role: "user", content: "马上回来陪你", source: "popup" })
  });
  assert.equal(injectUser.status, 201);

  const frames = await sseDone;
  assert.ok(frames.some((f) => f.event === "active_session_changed" && f.data.data.sessionId === "s_other"));
  assert.ok(frames.some((f) => f.event === "user_message" && f.data.data.message.source === "popup"));
  assert.ok(frames.some((f) => f.event === "message_done" && f.data.data.message.content.includes("别偷偷刷B站啦")));

  // Follow-up chat on s_other should automatically see both popup messages in history
  await fetch(`${base}/api/sessions/s_other/chat`, {
    method: "POST",
    headers,
    body: JSON.stringify({ text: "记得刚才弹窗说什么了吗", source: "floating" })
  });
  for (let i = 0; i < 20 && seenHistory.length === 0; i++) {
    await new Promise((r) => setTimeout(r, 50));
  }
  assert.equal(seenHistory.length, 1);
  const flatPrompt = seenHistory[0].map((m) => `${m.role}:${m.content}`).join("\n");
  assert.ok(flatPrompt.includes("别偷偷刷B站啦"));
  assert.ok(flatPrompt.includes("马上回来陪你"));
});

test("Mid-run chat messages steer native_loop inline and interrupt_restart openclaw cleanly without 409", async (t) => {
  const dataDir = mkTempDir("jarvis-p1-steer-");
  t.after(() => fs.rmSync(dataDir, { recursive: true, force: true }));

  let nativeRound = 0;
  let releaseToolHold = null;
  const mockLlm = http.createServer(async (req, res) => {
    const chunks = [];
    for await (const c of req) chunks.push(c);
    const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
    nativeRound += 1;
    res.writeHead(200, { "Content-Type": "text/event-stream" });
    if (nativeRound === 1) {
      res.write(`data: ${JSON.stringify({ choices: [{ delta: { tool_calls: [{ index: 0, id: "call_s1", function: { name: "jarvis_companion_memory", arguments: "{\"action\":\"list\"}" } }] } }] })}\n\n`);
      await new Promise((resolve) => {
        releaseToolHold = resolve;
      });
      res.write("data: [DONE]\n\n");
      res.end();
      return;
    }
    const lastUser = [...body.messages].reverse().find((m) => m.role === "user")?.content || "";
    const reply = lastUser.includes("改查咖啡")
      ? "收到，已按最新要求改查咖啡清单！"
      : "未收到中途调整";
    res.write(`data: ${JSON.stringify({ choices: [{ delta: { content: reply } }] })}\n\n`);
    res.write("data: [DONE]\n\n");
    res.end();
  });
  await new Promise((r) => mockLlm.listen(0, "127.0.0.1", r));
  t.after(() => mockLlm.close());

  let gwReqCount = 0;
  let gwAbortedFirst = false;
  const mockGw = http.createServer(async (req, res) => {
    const chunks = [];
    for await (const c of req) chunks.push(c);
    const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
    gwReqCount += 1;
    if (gwReqCount === 1) {
      res.writeHead(200, { "Content-Type": "text/event-stream" });
      res.write(`data: ${JSON.stringify({ choices: [{ delta: { content: "先慢吞吞查着..." } }] })}\n\n`);
      const timer = setTimeout(() => {
        if (!res.destroyed) {
          res.write(`data: ${JSON.stringify({ choices: [{ delta: { content: "不应到达" } }] })}\n\ndata: [DONE]\n\n`);
          res.end();
        }
      }, 5000);
      res.on("close", () => {
        if (!res.writableEnded) gwAbortedFirst = true;
        clearTimeout(timer);
      });
      return;
    }
    const hasAdjusted = body.messages.some((m) => m.role === "user" && m.content.includes("直接总结"));
    res.writeHead(200, { "Content-Type": "text/event-stream" });
    res.write(`data: ${JSON.stringify({ choices: [{ delta: { content: hasAdjusted ? "已按最新指令直接总结" : "missing" } }] })}\n\n`);
    res.write("data: [DONE]\n\n");
    res.end();
  });
  await new Promise((r) => mockGw.listen(0, "127.0.0.1", r));
  t.after(() => mockGw.close());

  const gwTokPath = path.join(dataDir, "gw.token");
  fs.writeFileSync(gwTokPath, "gw-test-tok");
  const daemon = createDaemonServer({
    port: 0,
    host: "127.0.0.1",
    daemonToken: "p1-steer-token-1234567890",
    dataDir,
    gatewayUrl: `http://127.0.0.1:${mockGw.address().port}`,
    gatewayTokenFile: gwTokPath,
    heartbeatMs: 0
  });
  const { port } = await daemon.start();
  t.after(() => daemon.stop());

  const base = `http://127.0.0.1:${port}`;
  const headers = { Authorization: "Bearer p1-steer-token-1234567890", "Content-Type": "application/json" };

  // 1. Test native_loop inline steer injection
  await fetch(`${base}/api/settings`, {
    method: "PUT",
    headers,
    body: JSON.stringify({ engine: "native_loop", modelBaseUrl: `http://127.0.0.1:${mockLlm.address().port}/v1`, modelName: "m1", modelApiKey: "k1" })
  });
  await fetch(`${base}/api/sessions`, { method: "POST", headers, body: JSON.stringify({ id: "s_steer_nat" }) });
  const beforeHealth = await (await fetch(`${base}/api/health`)).json();
  assert.equal(beforeHealth.activeRunCount, 0);
  const beforeRunMsgs = await (await fetch(`${base}/api/sessions/s_steer_nat/messages`, { headers })).json();
  assert.equal(beforeRunMsgs.running, false);

  const natDone = new Promise((resolve, reject) => {
    const req = http.get(`${base}/api/events?sessionId=s_steer_nat`, { headers: { Authorization: headers.Authorization } }, (res) => {
      let raw = "";
      res.setEncoding("utf8");
      res.on("data", (chunk) => {
        raw += chunk;
        const frames = parseSseFrames(raw);
        if (frames.some((f) => f.event === "message_done")) {
          req.destroy();
          resolve(frames);
        }
      });
    });
    setTimeout(() => { req.destroy(); reject(new Error("native steer SSE timeout")); }, 4000);
  });

  const natStart = await (await fetch(`${base}/api/sessions/s_steer_nat/chat`, {
    method: "POST", headers, body: JSON.stringify({ text: "先查一下记录" })
  })).json();
  assert.equal(natStart.ok, true);
  for (let i = 0; i < 30 && !releaseToolHold; i++) await new Promise((r) => setTimeout(r, 25));

  const duringHealth = await (await fetch(`${base}/api/health`)).json();
  assert.equal(duringHealth.activeRunCount, 1);
  const duringRunMsgs = await (await fetch(`${base}/api/sessions/s_steer_nat/messages`, { headers })).json();
  assert.equal(duringRunMsgs.running, true);

  const steerRes = await fetch(`${base}/api/sessions/s_steer_nat/chat`, {
    method: "POST", headers, body: JSON.stringify({ text: "改查咖啡" })
  });
  assert.equal(steerRes.status, 202);
  const steerJson = await steerRes.json();
  assert.equal(steerJson.steered, true);
  assert.equal(steerJson.mode, "inject");
  releaseToolHold?.();

  const natFrames = await natDone;
  assert.ok(natFrames.some((f) => f.event === "run_steered" && f.data.data.mode === "inject"));
  const natFinal = natFrames.find((f) => f.event === "message_done").data.data.message.content;
  assert.ok(natFinal.includes("改查咖啡"));
  const afterRunMsgs = await (await fetch(`${base}/api/sessions/s_steer_nat/messages`, { headers })).json();
  assert.equal(afterRunMsgs.running, false);
  const afterHealth = await (await fetch(`${base}/api/health`)).json();
  assert.equal(afterHealth.activeRunCount, 0);

  // 2. Test openclaw engine mid-run interrupt_restart without 409
  await fetch(`${base}/api/settings`, {
    method: "PUT",
    headers,
    body: JSON.stringify({ engine: "openclaw" })
  });
  await fetch(`${base}/api/sessions`, { method: "POST", headers, body: JSON.stringify({ id: "s_steer_oc" }) });

  const ocDone = new Promise((resolve, reject) => {
    const req = http.get(`${base}/api/events?sessionId=s_steer_oc`, { headers: { Authorization: headers.Authorization } }, (res) => {
      let raw = "";
      res.setEncoding("utf8");
      res.on("data", (chunk) => {
        raw += chunk;
        const frames = parseSseFrames(raw);
        if (frames.some((f) => f.event === "message_done")) {
          req.destroy();
          resolve(frames);
        }
      });
    });
    setTimeout(() => { req.destroy(); reject(new Error("openclaw steer SSE timeout")); }, 4000);
  });

  const oc1 = await (await fetch(`${base}/api/sessions/s_steer_oc/chat`, {
    method: "POST", headers, body: JSON.stringify({ text: "帮我慢慢查" })
  })).json();
  assert.equal(oc1.ok, true);
  await new Promise((r) => setTimeout(r, 120));

  const ocSteer = await fetch(`${base}/api/sessions/s_steer_oc/chat`, {
    method: "POST", headers, body: JSON.stringify({ text: "直接总结就行" })
  });
  assert.equal(ocSteer.status, 202);
  const ocSteerJson = await ocSteer.json();
  assert.equal(ocSteerJson.steered, true);
  assert.equal(ocSteerJson.mode, "interrupt_restart");

  const ocFrames = await ocDone;
  for (let i = 0; i < 20 && !gwAbortedFirst; i++) {
    await new Promise((r) => setTimeout(r, 20));
  }
  assert.equal(gwAbortedFirst, true);
  const ocFinal = ocFrames.find((f) => f.event === "message_done").data.data.message.content;
  assert.ok(ocFinal.includes("直接总结"));
});
