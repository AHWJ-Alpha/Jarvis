import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import test from "node:test";

import { buildTurnMessages, partitionConversationHistory } from "../../main/assets/daemon/core/context-builder.mjs";
import { createIntegrityMonitor } from "../../main/assets/daemon/core/integrity-monitor.mjs";
import { createMemoryEngine } from "../../main/assets/daemon/core/memory-engine.mjs";
import { createPersonaEngine } from "../../main/assets/daemon/core/persona-engine.mjs";
import { createSessionWorkspaceStore } from "../../main/assets/daemon/core/session-workspace.mjs";
import { createStateEngine } from "../../main/assets/daemon/core/state-engine.mjs";

function mkTempDir(prefix) {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

test("partitionConversationHistory separates unilateral ambient/scheduler reminders from main plot while keeping paired popups", () => {
  const baseMs = Date.UTC(2026, 11, 14, 15, 50, 0);
  const messages = [
    { role: "user", source: "app", content: "刚刚讲到那个约定怎么算？", createdAt: baseMs },
    { role: "assistant", source: "app", content: "账还是要算的，先听人家说完嘛……", createdAt: baseMs + 10_000 },
    { role: "assistant", source: "popup", content: "别偷偷刷B站啦", createdAt: baseMs + 20_000 },
    { role: "user", source: "popup", content: "马上回来陪你", createdAt: baseMs + 25_000 },
    { role: "assistant", source: "bubble", content: "刚过零点，哥哥又抱着QQ不撒手，把手机扣下去。", createdAt: baseMs + 600_000 },
    { role: "assistant", source: "proactive", content: "【Jarvis 管家】欢迎回来！", createdAt: baseMs + 900_000 },
    { role: "user", source: "scheduler", content: "[定时提醒触发：喝水] 提醒主人喝水", createdAt: baseMs + 1_000_000 },
    { role: "assistant", source: "scheduler", content: "顺便喝口温水再继续聊哦。", createdAt: baseMs + 1_005_000 }
  ];

  // Normal app turn lifts bubble, proactive, and scheduler exchanges into ambientNotes
  const normal = partitionConversationHistory(messages, {
    maxMain: 14,
    maxAmbient: 4,
    currentSource: "app",
    nowMs: baseMs + 1_100_000
  });

  assert.equal(normal.mainMsgs.length, 4);
  assert.equal(normal.mainMsgs[0].content, "刚刚讲到那个约定怎么算？");
  assert.equal(normal.mainMsgs[1].content, "账还是要算的，先听人家说完嘛……");
  assert.equal(normal.mainMsgs[2].content, "别偷偷刷B站啦");
  assert.equal(normal.mainMsgs[3].content, "马上回来陪你");
  assert.equal(normal.lastMainCreatedAt, baseMs + 25_000);

  assert.equal(normal.ambientNotes.length, 3);
  assert.ok(normal.ambientNotes[0].includes("气泡提醒"));
  assert.ok(normal.ambientNotes[0].includes("刚过零点"));
  assert.ok(normal.ambientNotes[1].includes("主动提示"));
  assert.ok(normal.ambientNotes[2].includes("定时提醒"));
  assert.ok(normal.ambientNotes[2].includes("顺便喝口温水"));
});

test("buildTurnMessages preserves unfinished main plot across interleaved bubbles, stall checks, scheduler triggers, and time gaps", (t) => {
  const dir = mkTempDir("jarvis-continuity-");
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const persona = createPersonaEngine(dir);
  const stateEngine = createStateEngine(dir);
  const memoryEngine = createMemoryEngine(dir);
  const monitor = createIntegrityMonitor(dir);
  const sw = createSessionWorkspaceStore(dir);

  const plotMs = Date.UTC(2026, 11, 14, 15, 0, 0);
  const sess = sw.createSession({ id: "s_cont", title: "剧情连贯测试", workspace: "默认工作区" });
  sw.appendMessage("s_cont", { role: "user", source: "app", content: "继续刚才那个约定吧", createdAt: plotMs });
  sw.appendMessage("s_cont", { role: "assistant", source: "app", content: "先答应我今晚不跑掉，才继续跟你说下一句。", createdAt: plotMs + 5_000 });
  sw.appendMessage("s_cont", { role: "assistant", source: "bubble", content: "零点啦，早点睡觉哦。", createdAt: plotMs + 1_000_000 });

  const reloaded = sw.getSession("s_cont");

  // 1. Follow-up user turn 3 hours later: bubble must not hide the main-plot stall or derail history
  const turnLater = buildTurnMessages({
    session: reloaded,
    workspace: sw.findWorkspace("默认工作区"),
    userInput: "我答应你了，快说下一句",
    source: "app",
    personaEngine: persona,
    stateEngine,
    memoryEngine,
    workspaceSummary: "默认工作区",
    integrityMonitor: monitor,
    nowMs: plotMs + 3 * 3600_000
  });

  const sysText = turnLater[0].content;
  assert.ok(sysText.includes("期间穿插的轻量提醒/时间提示"));
  assert.ok(sysText.includes("零点啦，早点睡觉哦"));
  assert.ok(sysText.includes("必须无缝承接上方未完的主线剧情"));
  assert.ok(sysText.includes("anti-stall-progression 实时阶段跃迁指令"));
  assert.ok(sysText.includes("时间流逝参考：距离上一段主线对话已过去约 3 小时"));

  // History ends with main-plot assistant turn (bubble is in ambient system block, not inline assistant turn)
  assert.equal(turnLater[1].role, "user");
  assert.equal(turnLater[2].role, "assistant");
  assert.equal(turnLater[2].content, "先答应我今晚不跑掉，才继续跟你说下一句。");
  assert.equal(turnLater[3].role, "user");
  assert.equal(turnLater[3].content, "我答应你了，快说下一句");

  // 2. Scheduler turn sees current trigger + unfinished plot + scheduler continuity instruction
  sw.appendMessage("s_cont", { role: "user", source: "scheduler", content: "[定时提醒触发：喝水] 提醒主人喝杯温水", createdAt: plotMs + 1_800_000 });
  const schedTurn = buildTurnMessages({
    session: sw.getSession("s_cont"),
    workspace: sw.findWorkspace("默认工作区"),
    userInput: "[定时提醒触发：喝水] 提醒主人喝杯温水",
    source: "scheduler",
    personaEngine: persona,
    stateEngine,
    memoryEngine,
    workspaceSummary: "默认工作区",
    integrityMonitor: monitor,
    nowMs: plotMs + 1_800_000
  });
  assert.ok(schedTurn[0].content.includes("当前为定时提醒触发"));
  assert.ok(schedTurn[0].content.includes("严禁像冰冷闹钟一样生硬切断前文氛围"));
  assert.equal(schedTurn[schedTurn.length - 1].role, "user");
  assert.ok(schedTurn[schedTurn.length - 1].content.includes("[定时提醒触发：喝水]"));
});
