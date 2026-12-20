import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { extractInlineToolCalls, stripToolCallMarkup } from "../../main/assets/daemon/core/agent-loop.mjs";
import { createDaemonServer } from "../../main/assets/daemon/core/server.mjs";
import { classifyAndSplitTurn } from "../../main/assets/daemon/core/turn-router.mjs";

test("stripToolCallMarkup removes complete and unclosed tool_call tags", () => {
  const input = '你好喵！\n\n<tool_call>\njarvis_phone_action\n{"action": "list_apps"}\n</tool_call>\n继续说';
  assert.equal(stripToolCallMarkup(input), "你好喵！\n\n继续说");

  const unclosed = '等一下喵<tool_call>jarvis_phone_action';
  assert.equal(stripToolCallMarkup(unclosed), "等一下喵");
});

test("classifyAndSplitTurn routes QQ persona auto-reply delegation as full action_only", () => {
  const prompt = "若之后QQ用户3555623299（暗黑无界）向你发送消息，实时对齐进行回复，使用猫娘人格";
  const plan = classifyAndSplitTurn(prompt, { source: "app" });
  assert.equal(plan.route, "action_only");
  assert.equal(plan.actionPart, prompt);
});

test("classifyAndSplitTurn routes natural TTS voice requests as action_only", () => {
  const prompt = "用语音跟我说一句：你好主人，实机展示一切就绪";
  const plan = classifyAndSplitTurn(prompt, { source: "floating" });
  assert.equal(plan.route, "action_only");
});

test("extractInlineToolCalls parses both name+json lines and JSON body", () => {
  const deepseekStyle = `<tool_call>\njarvis_chat_guard\n{"action":"watch_user","target":"暗黑无界","uin":"3555623299","persona":"猫娘人格"}\n</tool_call>`;
  const calls1 = extractInlineToolCalls(deepseekStyle);
  assert.equal(calls1.length, 1);
  assert.equal(calls1[0].function.name, "jarvis_chat_guard");
  assert.equal(JSON.parse(calls1[0].function.arguments).target, "暗黑无界");

  const jsonStyle = `<tool_call>{"name":"jarvis_device_info","arguments":{}}</tool_call>`;
  const calls2 = extractInlineToolCalls(jsonStyle);
  assert.equal(calls2.length, 1);
  assert.equal(calls2[0].function.name, "jarvis_device_info");
});

test("POST /api/models/discover fetches and normalizes OpenAI-compatible models list", async () => {
  const mockModelServer = http.createServer((req, res) => {
    if (req.url === "/v1/models") {
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({
        data: [
          { id: "DeepSeek-V4-Flash", owned_by: "deepseek" },
          { id: "claude-sonnet-4", owned_by: "anthropic" },
          { id: "DeepSeek-V4-Flash", owned_by: "dup" }
        ]
      }));
      return;
    }
    res.writeHead(404);
    res.end("not found");
  });
  await new Promise((resolve) => mockModelServer.listen(0, "127.0.0.1", resolve));
  const mockPort = mockModelServer.address().port;

  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "jarvis-discover-test-"));
  const daemonToken = "test-discover-token";
  const srv = createDaemonServer({
    port: 0,
    host: "127.0.0.1",
    dataDir: tmpDir,
    daemonToken
  });
  await srv.start();

  try {
    const resp = await fetch(`http://127.0.0.1:${srv.port()}/api/models/discover`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${daemonToken}`
      },
      body: JSON.stringify({
        baseUrl: `http://127.0.0.1:${mockPort}/v1`,
        apiKey: "sk-test"
      })
    });
    assert.equal(resp.status, 200);
    const body = await resp.json();
    assert.equal(body.ok, true);
    assert.equal(body.models.length, 2);
    assert.deepEqual(body.models.map((m) => m.id), ["claude-sonnet-4", "DeepSeek-V4-Flash"]);
  } finally {
    await srv.stop();
    await new Promise((resolve) => mockModelServer.close(resolve));
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test("agent-loop recovers when reasoning model returns reasoning_content with empty content", async () => {
  let calls = 0;
  const mockLlm = http.createServer((req, res) => {
    if (req.url === "/v1/chat/completions") {
      calls += 1;
      res.writeHead(200, { "Content-Type": "application/json" });
      if (calls === 1) {
        res.end(JSON.stringify({
          choices: [{ message: { role: "assistant", content: "", reasoning_content: "thinking...end已经帮你挂好猫娘托管了喵！" } }]
        }));
      } else {
        res.end(JSON.stringify({
          choices: [{ message: { role: "assistant", content: "已为你开启暗黑无界的猫娘实时守护喵！" } }]
        }));
      }
      return;
    }
    res.writeHead(404);
    res.end();
  });
  await new Promise((resolve) => mockLlm.listen(0, "127.0.0.1", resolve));
  const llmPort = mockLlm.address().port;

  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "jarvis-reasoning-test-"));
  const srv = createDaemonServer({
    port: 0,
    host: "127.0.0.1",
    dataDir: tmpDir,
    daemonToken: "tok"
  });
  await srv.start();

  try {
    srv.settingsStore.updateSettings({
      engine: "native_loop",
      modelBaseUrl: `http://127.0.0.1:${llmPort}/v1`,
      modelName: "mock-reasoning",
      modelApiKey: "sk-test"
    });
    const sess = srv.sessionWorkspace.createSession({ title: "test" });
    srv.agentLoop.startRun({ sessionId: sess.id, text: "帮我确认", engineOverride: "native_loop" });

    let finalMsgs = [];
    for (let i = 0; i < 40; i += 1) {
      await new Promise((r) => setTimeout(r, 100));
      if (!srv.agentLoop.isRunning(sess.id)) {
        finalMsgs = srv.sessionWorkspace.getSession(sess.id).messages;
        break;
      }
    }
    const assistant = finalMsgs.filter((m) => m.role === "assistant").at(-1);
    assert.ok(assistant, "assistant message should exist");
    assert.equal(assistant.status, "done");
    assert.equal(assistant.content, "已为你开启暗黑无界的猫娘实时守护喵！");
    assert.equal(calls, 2);
  } finally {
    await srv.stop();
    await new Promise((resolve) => mockLlm.close(resolve));
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test("POST /internal/chat-guard-act lets model inspect screen, input to bottom composer, and click send", async () => {
  const bridgeCalls = [];
  const mockBridge = http.createServer((req, res) => {
    let body = "";
    req.on("data", (chunk) => { body += chunk; });
    req.on("end", () => {
      const parsed = JSON.parse(body || "{}");
      bridgeCalls.push(parsed);
      res.writeHead(200, { "Content-Type": "application/json" });
      if (parsed.capability === "accessibility.inspect") {
        res.end(JSON.stringify({
          ok: true,
          message: "ok",
          data: {
            package: "com.tencent.mobileqq",
            bounds: { left: 0, top: 0, right: 1172, bottom: 2748 },
            nodes: [
              { text: "暗黑无界", bounds: { left: 320, top: 140, right: 620, bottom: 220 } },
              { text: "晚饭吃什么", bounds: { left: 150, top: 2150, right: 500, bottom: 2260 } },
              { text: "", viewId: "com.tencent.mobileqq:id/input", editable: true, bounds: { left: 47, top: 2479, right: 879, bottom: 2602 } },
              { text: "发送", viewId: "com.tencent.mobileqq:id/send_btn", bounds: { left: 914, top: 2479, right: 1125, bottom: 2602 } }
            ]
          }
        }));
        return;
      }
      res.end(JSON.stringify({ ok: true, message: "executed" }));
    });
  });
  await new Promise((resolve) => mockBridge.listen(0, "127.0.0.1", resolve));
  const bridgePort = mockBridge.address().port;

  let round = 0;
  const mockLlm = http.createServer((req, res) => {
    let reqBody = "";
    req.on("data", (c) => { reqBody += c; });
    req.on("end", () => {
      round += 1;
      res.writeHead(200, { "Content-Type": "application/json" });
      if (round === 1) {
        res.end(JSON.stringify({
          choices: [{ message: { role: "assistant", content: "", tool_calls: [{ id: "c1", type: "function", function: { name: "jarvis_accessibility_inspect", arguments: "{}" } }] } }]
        }));
      } else if (round === 2) {
        res.end(JSON.stringify({
          choices: [{ message: { role: "assistant", content: "", tool_calls: [{ id: "c2", type: "function", function: { name: "jarvis_accessibility_input", arguments: JSON.stringify({ text: "主人喵~想吃小鱼干呀！", viewId: "com.tencent.mobileqq:id/input", preferBottomNonSearch: true }) } }] } }]
        }));
      } else if (round === 3) {
        res.end(JSON.stringify({
          choices: [{ message: { role: "assistant", content: "", tool_calls: [{ id: "c3", type: "function", function: { name: "jarvis_accessibility_perform", arguments: JSON.stringify({ action: "click", text: "发送" }) } }] } }]
        }));
      } else {
        res.end(JSON.stringify({
          choices: [{ message: { role: "assistant", content: JSON.stringify({ sent: true, replyText: "主人喵~想吃小鱼干呀！", note: "已由模型识屏发送" }) } }]
        }));
      }
    });
  });
  await new Promise((resolve) => mockLlm.listen(0, "127.0.0.1", resolve));
  const llmPort = mockLlm.address().port;

  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "jarvis-cg-agent-test-"));
  const srv = createDaemonServer({
    port: 0,
    host: "127.0.0.1",
    dataDir: tmpDir,
    daemonToken: "tok",
    bridgeUrl: `http://127.0.0.1:${bridgePort}`,
    bridgeToken: "btok"
  });
  await srv.start();

  try {
    srv.settingsStore.updateSettings({
      modelBaseUrl: `http://127.0.0.1:${llmPort}/v1`,
      modelName: "mock-ui-agent",
      modelApiKey: "sk-test"
    });
    const resp = await fetch(`http://127.0.0.1:${srv.port()}/internal/chat-guard-act`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: "Bearer tok"
      },
      body: JSON.stringify({
        appName: "QQ",
        packageName: "com.tencent.mobileqq",
        targetChat: "暗黑无界",
        uin: "3555623299",
        incomingText: "晚饭吃什么",
        persona: "猫娘人格"
      })
    });
    assert.equal(resp.status, 200);
    const body = await resp.json();
    assert.equal(body.ok, true);
    assert.equal(body.sent, true);
    assert.equal(body.replyText, "主人喵~想吃小鱼干呀！");
    const uiCalls = bridgeCalls.filter((c) => c.capability !== "scheduler.sync" && c.capability !== "device.info");
    assert.deepEqual(
      uiCalls.map((c) => c.capability),
      ["accessibility.inspect", "accessibility.input", "accessibility.perform"]
    );
    assert.equal(uiCalls[1].arguments.viewId, "com.tencent.mobileqq:id/input");
    assert.equal(uiCalls[1].arguments.preferBottomNonSearch, true);
  } finally {
    await srv.stop();
    await new Promise((resolve) => mockLlm.close(resolve));
    await new Promise((resolve) => mockBridge.close(resolve));
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test("video-watch-triple-share SKILL.md exists and matches in OpenClaw and Daemon mirrors", () => {
  const ocSkill = path.resolve("app/src/main/assets/openclaw/overrides/skills/video-watch-triple-share/SKILL.md");
  const daemonSkill = path.resolve("app/src/main/assets/daemon/skills/video-watch-triple-share/SKILL.md");
  assert.ok(fs.existsSync(ocSkill));
  assert.ok(fs.existsSync(daemonSkill));
  const ocText = fs.readFileSync(ocSkill, "utf8");
  const daemonText = fs.readFileSync(daemonSkill, "utf8");
  assert.equal(ocText, daemonText);
  assert.ok(ocText.includes("video-watch-triple-share"));
  assert.ok(ocText.includes("check_bili_triple"));
  assert.ok(ocText.includes("sample_video_frames"));
  assert.ok(ocText.includes("video_watch_log.md"));
});
