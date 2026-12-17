import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

import { createPersonaEngine } from "../../main/assets/daemon/core/persona-engine.mjs";
import { createStateEngine } from "../../main/assets/daemon/core/state-engine.mjs";
import { createMemoryEngine } from "../../main/assets/daemon/core/memory-engine.mjs";
import { createIntegrityMonitor } from "../../main/assets/daemon/core/integrity-monitor.mjs";
import { createSessionWorkspaceStore } from "../../main/assets/daemon/core/session-workspace.mjs";
import { loadActiveSkillBlocks } from "../../main/assets/daemon/core/skill-loader.mjs";
import { buildTurnMessages, detectPreviousAssistantStall } from "../../main/assets/daemon/core/context-builder.mjs";
import { HARDWARE_TOOL_MAP, createBridgeClient } from "../../main/assets/daemon/core/bridge-client.mjs";

function mkTempDir(prefix) {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

test("anti-stall-progression skill loads dynamically and injects into turn prompt", (t) => {
  const dir = mkTempDir("jarvis-skill-load-");
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const loaded = loadActiveSkillBlocks({ queryText: "陪我聊会儿" });
  assert.ok(loaded.includes("### Skill: anti-stall-progression"));
  assert.ok(loaded.includes("单轮兑现律"));
  assert.ok(loaded.includes("零冗余确认律"));

  const persona = createPersonaEngine(dir);
  const stateEngine = createStateEngine(dir);
  const memoryEngine = createMemoryEngine(dir);
  const monitor = createIntegrityMonitor(dir);
  const sw = createSessionWorkspaceStore(dir);
  const sess = sw.createSession({ id: "s_skill", title: "测试", workspace: "默认工作区" });

  const msgs = buildTurnMessages({
    session: sess,
    workspace: sw.findWorkspace("默认工作区"),
    userInput: "开始吧",
    source: "app",
    personaEngine: persona,
    stateEngine,
    memoryEngine,
    integrityMonitor: monitor
  });
  const sys = msgs[0].content;
  assert.ok(sys.includes("【已挂载核心技能（Active Skills）】"));
  assert.ok(sys.includes("anti-stall-progression"));

  const praiseLoaded = loadActiveSkillBlocks({ queryText: "我差点关闭没保存的文件，你帮我保存了快邀功吧" });
  assert.ok(praiseLoaded.includes("### Skill: credit-claiming-praise"));
  assert.ok(praiseLoaded.includes("现场自由创作"));
});

test("buildTurnMessages injects payoff escalation when previous assistant turn stalled and user responds", (t) => {
  const dir = mkTempDir("jarvis-payoff-");
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const persona = createPersonaEngine(dir);
  const stateEngine = createStateEngine(dir);
  const memoryEngine = createMemoryEngine(dir);
  const monitor = createIntegrityMonitor(dir);
  const sw = createSessionWorkspaceStore(dir);
  const sess = sw.createSession({ id: "s_payoff", title: "扮演", workspace: "默认工作区" });

  const stallReply = "……手慢慢往你腰下探，又停在半路……不过哥哥别急。人家说过啦，得听你亲口说——这几天，是不是天天想着人家？说实话哦，人家才动。";
  assert.equal(detectPreviousAssistantStall(stallReply), true);

  sw.appendMessage("s_payoff", { role: "user", content: "陪我~" });
  sw.appendMessage("s_payoff", { role: "assistant", content: stallReply });
  const latestSess = sw.getSession("s_payoff");

  const goMsgs = buildTurnMessages({
    session: latestSess,
    workspace: sw.findWorkspace("默认工作区"),
    userInput: "对哦~",
    source: "app",
    personaEngine: persona,
    stateEngine,
    memoryEngine,
    integrityMonitor: monitor
  });
  assert.ok(goMsgs[0].content.includes("【anti-stall-progression 实时阶段跃迁指令】"));

  const stopMsgs = buildTurnMessages({
    session: latestSess,
    workspace: sw.findWorkspace("默认工作区"),
    userInput: "停，不要了",
    source: "app",
    personaEngine: persona,
    stateEngine,
    memoryEngine,
    integrityMonitor: monitor
  });
  assert.equal(stopMsgs[0].content.includes("【anti-stall-progression 实时阶段跃迁指令】"), false);
});

test("integrityMonitor catches redundant confirmations and multi-turn preparatory stalling loops", (t) => {
  const dir = mkTempDir("jarvis-stall-mon-");
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const persona = createPersonaEngine(dir);
  const core = persona.getActiveCore();
  const policy = persona.getPolicy();
  const monitor = createIntegrityMonitor(dir);

  // Immediate trigger on redundant confirmation
  const c1 = monitor.analyzeReply("你要我具体做什么呢？请先确认是否要我现在开始执行。", {
    sessionId: "s_conf",
    core,
    policy
  });
  assert.equal(c1.driftDetected, true);
  assert.ok(c1.issues.some((i) => i.type === "stalling_or_confirmation_loop"));
  const corr1 = monitor.consumePendingCorrection("s_conf");
  assert.ok(corr1 && corr1.includes("破局纠偏"));
  assert.equal(monitor.consumePendingCorrection("s_conf"), null);

  // Multi-turn preparatory stall in roleplay
  const t1 = "那……人家今天可不客气了……先老实说——是不是一直想着人家，说实话才给你开恩哦？";
  const r1 = monitor.analyzeReply(t1, { sessionId: "s_rp", core, policy });
  assert.equal(r1.severity, "watch");

  const t2 = "那……人家可就不客气咯……不过哥哥得先答应人家一件事：说了人家才动。这几天想的到底是谁呀？";
  const r2 = monitor.analyzeReply(t2, {
    sessionId: "s_rp",
    core,
    policy,
    previousAssistantReplies: [t1]
  });
  assert.equal(r2.driftDetected, true);
  assert.ok(r2.issues.some((i) => i.type === "stalling_or_confirmation_loop"));
  assert.ok(monitor.consumePendingCorrection("s_rp").includes("破局纠偏"));
});

test("createPersonaEngine migrates untouched legacy behavior_policy.json while preserving custom edits", (t) => {
  const legacyDir = mkTempDir("jarvis-pol-leg-");
  const customDir = mkTempDir("jarvis-pol-cust-");
  t.after(() => {
    fs.rmSync(legacyDir, { recursive: true, force: true });
    fs.rmSync(customDir, { recursive: true, force: true });
  });

  fs.mkdirSync(path.join(legacyDir, "persona"), { recursive: true });
  fs.writeFileSync(
    path.join(legacyDir, "persona", "behavior_policy.json"),
    JSON.stringify({
      styleGuidelines: "表达自然简洁、有角色温度；避免“作为AI”“请问还有什么可以帮您”等机械模板腔。",
      initiativeLevel: "medium"
    })
  );
  const pLegacy = createPersonaEngine(legacyDir).getPolicy();
  assert.equal(pLegacy.initiativeLevel, "high");
  assert.ok(pLegacy.styleGuidelines.includes("不重复铺垫起手动作"));

  fs.mkdirSync(path.join(customDir, "persona"), { recursive: true });
  fs.writeFileSync(
    path.join(customDir, "persona", "behavior_policy.json"),
    JSON.stringify({
      styleGuidelines: "用户自定义口吻规则",
      initiativeLevel: "low"
    })
  );
  const pCustom = createPersonaEngine(customDir).getPolicy();
  assert.equal(pCustom.initiativeLevel, "low");
  assert.equal(pCustom.styleGuidelines, "用户自定义口吻规则");
});

test("qq-hybrid-hosting skill loads and bridge-client exposes napcat.qq and QQ native actions", () => {
  const qqSkill = loadActiveSkillBlocks({ queryText: "帮我开启QQ托管，顺便发条QQ空间说说和加好友" });
  assert.ok(qqSkill.includes("### Skill: qq-hybrid-hosting"));
  assert.ok(qqSkill.includes("jarvis_napcat_qq"));
  assert.ok(qqSkill.includes("qq_post_qzone"));
  assert.ok(qqSkill.includes("qq_add_friend"));

  assert.equal(HARDWARE_TOOL_MAP.jarvis_napcat_qq?.capability, "napcat.qq");
  const defs = createBridgeClient().getToolDefinitions();
  assert.ok(defs.some((t) => t.function.name === "jarvis_napcat_qq"));
  const phoneTool = defs.find((t) => t.function.name === "jarvis_phone_action");
  assert.ok(phoneTool?.function.description.includes("qq_post_qzone"));
  assert.ok(phoneTool?.function.description.includes("qq_add_friend"));
});
