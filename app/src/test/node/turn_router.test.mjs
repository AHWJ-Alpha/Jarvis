import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import test from "node:test";

import { classifyAndSplitTurn } from "../../main/assets/daemon/core/turn-router.mjs";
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

function openSessionSse(base, sessionId, authHeader) {
  let raw = "";
  const waiters = [];
  let reqRef = null;
  let closed = false;

  const ready = new Promise((resolve, reject) => {
    const req = http.get(
      `${base}/api/events?sessionId=${encodeURIComponent(sessionId)}`,
      { headers: { Authorization: authHeader } },
      (res) => {
        res.setEncoding("utf8");
        resolve();
        res.on("data", (chunk) => {
          raw += chunk;
          const frames = parseSseFrames(raw);
          for (let i = waiters.length - 1; i >= 0; i--) {
            const w = waiters[i];
            if (frames.some((f) => f.event === "message_done" && f.data?.data?.runId === w.runId)) {
              waiters.splice(i, 1);
              w.resolve(frames.filter((f) => f.data?.data?.runId === w.runId));
            }
          }
        });
      }
    );
    req.on("error", (err) => {
      if (!closed) reject(err);
    });
    reqRef = req;
  });

  return {
    ready,
    waitForRun(runId) {
      const existing = parseSseFrames(raw);
      if (existing.some((f) => f.event === "message_done" && f.data?.data?.runId === runId)) {
        return Promise.resolve(existing.filter((f) => f.data?.data?.runId === runId));
      }
      return new Promise((resolve, reject) => {
        const timer = setTimeout(() => reject(new Error(`SSE timeout for run ${runId}`)), 5000);
        waiters.push({
          runId,
          resolve: (frames) => {
            clearTimeout(timer);
            resolve(frames);
          }
        });
      });
    },
    close() {
      closed = true;
      reqRef?.destroy();
    }
  };
}

test("classifyAndSplitTurn routes chat_only, action_only, mixed, and floating turns accurately", () => {
  // Pure chat / roleplay / casual remarks
  for (const prompt of [
    "抱抱我，今天好累呀",
    "今天天气真好啊",
    "你平时几点睡觉呀",
    "最近看到一条搞笑新闻",
    "（蹭蹭）晚安喵，梦里见"
  ]) {
    const res = classifyAndSplitTurn(prompt);
    assert.equal(res.route, "chat_only", `Expected chat_only for: ${prompt}`);
    assert.equal(res.actionPart, "");
  }

  // Pure action requests
  for (const prompt of [
    "帮我查一下手机电量",
    "对了，帮我清理后台",
    "帮我慢慢查",
    "现在几点了？",
    "查一下今天北京天气怎么样"
  ]) {
    const res = classifyAndSplitTurn(prompt);
    assert.equal(res.route, "action_only", `Expected action_only for: ${prompt}`);
    assert.equal(res.chatPart, "");
  }

  // Mixed turns preserve both roleplay/chat and action segments cleanly
  const r1 = classifyAndSplitTurn("（捏捏你的小屁股）妹妹还得练，闲的没事找点文章学学，才能干过哥哥");
  assert.equal(r1.route, "mixed");
  assert.ok(r1.chatPart.includes("妹妹还得练"));
  assert.ok(r1.chatPart.includes("才能干过哥哥"));
  assert.ok(r1.actionPart.includes("找点文章学学"));
  assert.ok(!r1.actionPart.includes("妹妹还得练"));

  const r2 = classifyAndSplitTurn("抱抱，顺便帮我查一下手机内存和CPU状态");
  assert.equal(r2.route, "mixed");
  assert.equal(r2.chatPart, "抱抱");
  assert.ok(r2.actionPart.includes("手机内存和CPU状态"));

  const r3 = classifyAndSplitTurn("今天好累啊，帮我给妈妈发消息，说我今晚加班不回去了");
  assert.equal(r3.route, "mixed");
  assert.equal(r3.chatPart, "今天好累啊");
  assert.ok(r3.actionPart.includes("帮我给妈妈发消息"));
  assert.ok(r3.actionPart.includes("说我今晚加班不回去了"));

  // Floating window contextual screen question
  const rFloat = classifyAndSplitTurn("这里怎么选", { source: "floating" });
  assert.equal(rFloat.route, "action_only");
});

test("Daemon smartSplit routes chat_only to fast LLM, action_only to OpenClaw, and splits mixed turns in two phases", async (t) => {
  const dataDir = mkTempDir("jarvis-smart-split-");
  t.after(() => fs.rmSync(dataDir, { recursive: true, force: true }));

  const callOrder = [];
  const fastRequests = [];
  const gwRequests = [];

  const mockFastLlm = http.createServer(async (req, res) => {
    const chunks = [];
    for await (const c of req) chunks.push(c);
    const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
    fastRequests.push(body);
    callOrder.push("fast");

    const sysText = body.messages.find((m) => m.role === "system")?.content || "";
    const reply = sysText.includes("第一阶段")
      ? "先抱紧主人~ 这就让后台帮你看一眼。"
      : "抱抱主人，想你一整天啦！";

    res.writeHead(200, { "Content-Type": "text/event-stream" });
    res.write(`data: ${JSON.stringify({ choices: [{ delta: { content: reply } }] })}\n\n`);
    res.write("data: [DONE]\n\n");
    res.end();
  });
  await new Promise((r) => mockFastLlm.listen(0, "127.0.0.1", r));
  t.after(() => mockFastLlm.close());

  const mockOpenClawGw = http.createServer(async (req, res) => {
    const chunks = [];
    for await (const c of req) chunks.push(c);
    const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
    gwRequests.push(body);
    callOrder.push("openclaw");

    const sysText = body.messages.find((m) => m.role === "system")?.content || "";
    const reply = sysText.includes("第二阶段")
      ? "刚查完：内存占用 52%，CPU 负载 18%。"
      : "电池当前电量 88%，未在充电。";

    res.writeHead(200, { "Content-Type": "text/event-stream" });
    res.write(`data: ${JSON.stringify({ choices: [{ delta: { content: reply } }] })}\n\n`);
    res.write("data: [DONE]\n\n");
    res.end();
  });
  await new Promise((r) => mockOpenClawGw.listen(0, "127.0.0.1", r));
  t.after(() => mockOpenClawGw.close());

  const gwTokPath = path.join(dataDir, "gw.token");
  fs.writeFileSync(gwTokPath, "gw-split-test-token");
  const daemon = createDaemonServer({
    port: 0,
    host: "127.0.0.1",
    daemonToken: "smart-split-token-1234567890",
    dataDir,
    gatewayUrl: `http://127.0.0.1:${mockOpenClawGw.address().port}`,
    gatewayTokenFile: gwTokPath,
    heartbeatMs: 0
  });
  const { port } = await daemon.start();
  t.after(() => daemon.stop());

  const base = `http://127.0.0.1:${port}`;
  const headers = { Authorization: "Bearer smart-split-token-1234567890", "Content-Type": "application/json" };

  await fetch(`${base}/api/settings`, {
    method: "PUT",
    headers,
    body: JSON.stringify({
      engine: "openclaw",
      smartSplitEnabled: true,
      modelBaseUrl: `http://127.0.0.1:${mockFastLlm.address().port}/v1`,
      modelName: "fast-chat-model",
      modelApiKey: "fast-key"
    })
  });
  await fetch(`${base}/api/sessions`, { method: "POST", headers, body: JSON.stringify({ id: "s_split" }) });
  const sse = openSessionSse(base, "s_split", headers.Authorization);
  await sse.ready;
  t.after(() => sse.close());

  // 1. chat_only -> fast LLM only (0 OpenClaw calls)
  {
    const postRes = await (await fetch(`${base}/api/sessions/s_split/chat`, {
      method: "POST",
      headers,
      body: JSON.stringify({ text: "抱抱我，今天好想你" })
    })).json();
    assert.equal(postRes.ok, true);
    const frames = await sse.waitForRun(postRes.runId);
    const runStart = frames.find((f) => f.event === "run_start")?.data?.data;
    assert.equal(runStart.route, "chat_only");
    assert.equal(fastRequests.length, 1);
    assert.equal(gwRequests.length, 0);
    const finalMsg = frames.find((f) => f.event === "message_done").data.data.message;
    assert.equal(finalMsg.content, "抱抱主人，想你一整天啦！");
  }

  // 2. action_only -> OpenClaw only (no extra fast LLM call)
  {
    const postRes = await (await fetch(`${base}/api/sessions/s_split/chat`, {
      method: "POST",
      headers,
      body: JSON.stringify({ text: "帮我查一下手机电量" })
    })).json();
    const frames = await sse.waitForRun(postRes.runId);
    const runStart = frames.find((f) => f.event === "run_start")?.data?.data;
    assert.equal(runStart.route, "action_only");
    assert.equal(fastRequests.length, 1);
    assert.equal(gwRequests.length, 1);
    const finalMsg = frames.find((f) => f.event === "message_done").data.data.message;
    assert.equal(finalMsg.content, "电池当前电量 88%，未在充电。");
  }

  // 3. mixed -> Phase 1 fast LLM (0 tools), then openclaw_action tool_call + Phase 2 OpenClaw
  {
    callOrder.length = 0;
    const postRes = await (await fetch(`${base}/api/sessions/s_split/chat`, {
      method: "POST",
      headers,
      body: JSON.stringify({ text: "抱抱我，顺便帮我查一下手机内存和CPU状态" })
    })).json();
    const frames = await sse.waitForRun(postRes.runId);
    const runStart = frames.find((f) => f.event === "run_start")?.data?.data;
    assert.equal(runStart.route, "mixed");
    assert.deepEqual(callOrder, ["fast", "openclaw"]);
    assert.equal(fastRequests.length, 2);
    assert.equal(gwRequests.length, 2);

    const fastMixedReq = fastRequests[1];
    assert.equal(fastMixedReq.tools, undefined);
    assert.ok(fastMixedReq.messages[0].content.includes("第一阶段"));

    const gwMixedReq = gwRequests[1];
    assert.ok(gwMixedReq.messages[0].content.includes("第二阶段"));
    assert.ok(gwMixedReq.messages[0].content.includes("先抱紧主人~ 这就让后台帮你看一眼。"));
    const lastUserMsg = [...gwMixedReq.messages].reverse().find((m) => m.role === "user")?.content || "";
    assert.ok(lastUserMsg.includes("手机内存和CPU状态"));
    assert.ok(!lastUserMsg.includes("抱抱我"));

    const toolCallEvt = frames.find((f) => f.event === "tool_call")?.data?.data;
    const toolResultEvt = frames.find((f) => f.event === "tool_result")?.data?.data;
    assert.equal(toolCallEvt?.name, "openclaw_action");
    assert.equal(toolResultEvt?.name, "openclaw_action");
    assert.equal(toolResultEvt?.result?.ok, true);

    const finalMsg = frames.find((f) => f.event === "message_done").data.data.message;
    assert.equal(
      finalMsg.content,
      "先抱紧主人~ 这就让后台帮你看一眼。\n\n刚查完：内存占用 52%，CPU 负载 18%。"
    );
  }

  // 4. Toggle smartSplitEnabled: false -> pure chat routes straight to OpenClaw (openclaw_direct)
  {
    await fetch(`${base}/api/settings`, {
      method: "PUT",
      headers,
      body: JSON.stringify({ smartSplitEnabled: false })
    });
    const postRes = await (await fetch(`${base}/api/sessions/s_split/chat`, {
      method: "POST",
      headers,
      body: JSON.stringify({ text: "抱抱我" })
    })).json();
    const frames = await sse.waitForRun(postRes.runId);
    const runStart = frames.find((f) => f.event === "run_start")?.data?.data;
    assert.equal(runStart.route, "openclaw_direct");
    assert.equal(fastRequests.length, 2);
    assert.equal(gwRequests.length, 3);
  }
});
