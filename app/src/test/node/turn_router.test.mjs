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

test("Daemon routes chat, action, and mixed turns uniformly through OpenClaw when engine=openclaw", async (t) => {
  const dataDir = mkTempDir("jarvis-openclaw-unified-");
  t.after(() => fs.rmSync(dataDir, { recursive: true, force: true }));

  const fastRequests = [];
  const gwRequests = [];

  const mockFastLlm = http.createServer(async (req, res) => {
    const chunks = [];
    for await (const c of req) chunks.push(c);
    fastRequests.push(JSON.parse(Buffer.concat(chunks).toString("utf8")));
    res.writeHead(200, { "Content-Type": "text/event-stream" });
    res.write(`data: ${JSON.stringify({ choices: [{ delta: { content: "来自直连兜底" } }] })}\n\n`);
    res.write("data: [DONE]\n\n");
    res.end();
  });
  await new Promise((r) => mockFastLlm.listen(0, "127.0.0.1", r));
  t.after(() => mockFastLlm.close());

  let gwFail = false;
  const mockOpenClawGw = http.createServer(async (req, res) => {
    const chunks = [];
    for await (const c of req) chunks.push(c);
    const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
    gwRequests.push(body);
    if (gwFail) {
      res.writeHead(503, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ error: "gateway_unavailable" }));
      return;
    }
    const lastUser = [...body.messages].reverse().find((m) => m.role === "user")?.content || "";
    res.writeHead(200, { "Content-Type": "text/event-stream" });
    res.write(`data: ${JSON.stringify({ choices: [{ delta: { content: `OpenClaw回应:${lastUser}` } }] })}\n\n`);
    res.write("data: [DONE]\n\n");
    res.end();
  });
  await new Promise((r) => mockOpenClawGw.listen(0, "127.0.0.1", r));
  t.after(() => mockOpenClawGw.close());

  const gwTokPath = path.join(dataDir, "gw.token");
  fs.writeFileSync(gwTokPath, "gw-unified-test-token");
  const daemon = createDaemonServer({
    port: 0,
    host: "127.0.0.1",
    daemonToken: "unified-token-1234567890",
    dataDir,
    gatewayUrl: `http://127.0.0.1:${mockOpenClawGw.address().port}`,
    gatewayTokenFile: gwTokPath,
    heartbeatMs: 0
  });
  const { port } = await daemon.start();
  t.after(() => daemon.stop());

  const base = `http://127.0.0.1:${port}`;
  const headers = { Authorization: "Bearer unified-token-1234567890", "Content-Type": "application/json" };

  // Even if legacy settings still have smartSplitEnabled: true, all turns must go straight to OpenClaw
  await fetch(`${base}/api/settings`, {
    method: "PUT",
    headers,
    body: JSON.stringify({
      engine: "openclaw",
      smartSplitEnabled: true,
      modelBaseUrl: `http://127.0.0.1:${mockFastLlm.address().port}/v1`,
      modelName: "fallback-model",
      modelApiKey: "fallback-key"
    })
  });
  await fetch(`${base}/api/sessions`, { method: "POST", headers, body: JSON.stringify({ id: "s_unified" }) });
  const sse = openSessionSse(base, "s_unified", headers.Authorization);
  await sse.ready;
  t.after(() => sse.close());

  const prompts = [
    "抱抱我，今天好想你",
    "帮我查一下手机电量",
    "抱抱我，顺便帮我查一下手机内存和CPU状态"
  ];
  for (let i = 0; i < prompts.length; i++) {
    const postRes = await (await fetch(`${base}/api/sessions/s_unified/chat`, {
      method: "POST",
      headers,
      body: JSON.stringify({ text: prompts[i] })
    })).json();
    assert.equal(postRes.ok, true);
    const frames = await sse.waitForRun(postRes.runId);
    const runStart = frames.find((f) => f.event === "run_start")?.data?.data;
    assert.equal(runStart.route, "openclaw_direct");
    assert.equal(fastRequests.length, 0);
    assert.equal(gwRequests.length, i + 1);
    const finalMsg = frames.find((f) => f.event === "message_done").data.data.message;
    assert.ok(finalMsg.content.includes("OpenClaw回应:"));
  }

  // Fallback to native_loop only when OpenClaw actually fails
  gwFail = true;
  {
    const postRes = await (await fetch(`${base}/api/sessions/s_unified/chat`, {
      method: "POST",
      headers,
      body: JSON.stringify({ text: "测试降级" })
    })).json();
    const frames = await sse.waitForRun(postRes.runId);
    const runStart = frames.find((f) => f.event === "run_start")?.data?.data;
    assert.equal(runStart.route, "openclaw_direct");
    assert.equal(gwRequests.length, 4);
    assert.equal(fastRequests.length, 1);
    const finalMsg = frames.find((f) => f.event === "message_done").data.data.message;
    assert.equal(finalMsg.content, "来自直连兜底");
  }
});
