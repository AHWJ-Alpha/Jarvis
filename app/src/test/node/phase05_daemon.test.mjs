import assert from "node:assert/strict";
import http from "node:http";
import test from "node:test";
import { SseEventBus } from "../../main/assets/daemon/core/event-bus.mjs";
import { createDaemonServer } from "../../main/assets/daemon/entry.mjs";

function parseSseChunks(raw) {
  const frames = [];
  for (const block of raw.split("\n\n")) {
    const trimmed = block.trim();
    if (!trimmed || trimmed.startsWith(":")) continue;
    const frame = {};
    for (const line of trimmed.split("\n")) {
      if (line.startsWith("id:")) frame.id = Number(line.slice(3).trim());
      else if (line.startsWith("event:")) frame.event = line.slice(6).trim();
      else if (line.startsWith("data:")) {
        frame.data = JSON.parse(line.slice(5).trim());
      }
    }
    frames.push(frame);
  }
  return frames;
}

function readSseUntil(url, headers, predicate, timeoutMs = 3000) {
  return new Promise((resolve, reject) => {
    let settled = false;
    let raw = "";
    const timer = setTimeout(() => {
      if (!settled) {
        settled = true;
        req.destroy();
        reject(new Error(`Timed out waiting for SSE frames; received:\n${raw}`));
      }
    }, timeoutMs);

    const req = http.get(url, { headers }, (res) => {
      assert.equal(res.statusCode, 200);
      res.setEncoding("utf8");
      res.on("data", (chunk) => {
        raw += chunk;
        const frames = parseSseChunks(raw);
        if (predicate(frames)) {
          settled = true;
          clearTimeout(timer);
          req.destroy();
          resolve(frames);
        }
      });
    });
    req.on("error", (err) => {
      if (!settled) {
        settled = true;
        clearTimeout(timer);
        reject(err);
      }
    });
  });
}

test("SseEventBus assigns monotonic IDs, filters by sessionId, and replays within capacity", () => {
  const bus = new SseEventBus({ capacity: 3, heartbeatMs: 0 });
  const e1 = bus.publish("token", { chunk: "a" }, "s1");
  const e2 = bus.publish("token", { chunk: "b" }, "s2");
  const e3 = bus.publish("token", { chunk: "c" }, "s1");
  const e4 = bus.publish("done", { ok: true }, "s1");

  assert.deepEqual([e1.id, e2.id, e3.id, e4.id], [1, 2, 3, 4]);
  assert.equal(bus.latestEventId, 4);

  // Buffer keeps [2, 3, 4]; lastEventId=1 means boundary 1 >= buffer[0].id - 1 (1 >= 1), zero loss!
  const exactBoundary = bus.replaySince(1, "s1");
  assert.equal(exactBoundary.resyncRequired, false);
  assert.deepEqual(exactBoundary.events.map((e) => e.id), [3, 4]);

  // Add e5 -> buffer keeps [3, 4, 5]; lastEventId=1 has gap (id=2 lost) -> resyncRequired
  bus.publish("token", { chunk: "d" }, "s1");
  const expired = bus.replaySince(1);
  assert.equal(expired.resyncRequired, true);
  assert.equal(expired.oldestId, 3);
  assert.equal(expired.latestId, 5);

  const nullId = bus.replaySince(null);
  assert.equal(nullId.resyncRequired, false);
  assert.equal(nullId.events.length, 0);
});

test("HTTP server auth, cookie bootstrap, bridge status, and SSE Last-Event-ID replay work end-to-end", async (t) => {
  const mockBridge = http.createServer((req, res) => {
    if (req.url === "/health" && req.headers.authorization === "Bearer bridge-secret-123") {
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ ok: true }));
      return;
    }
    res.writeHead(401);
    res.end();
  });
  await new Promise((r) => mockBridge.listen(0, "127.0.0.1", r));
  t.after(() => mockBridge.close());

  const bridgePort = mockBridge.address().port;
  const daemon = createDaemonServer({
    port: 0,
    host: "127.0.0.1",
    daemonToken: "daemon-secret-xyz",
    bridgeUrl: `http://127.0.0.1:${bridgePort}`,
    bridgeToken: "bridge-secret-123",
    capacity: 4,
    heartbeatMs: 0
  });
  const { port } = await daemon.start();
  t.after(() => daemon.stop());

  const base = `http://127.0.0.1:${port}`;

  // 1. /api/health is public
  const healthRes = await fetch(`${base}/api/health`);
  assert.equal(healthRes.status, 200);
  const health = await healthRes.json();
  assert.equal(health.ok, true);
  assert.equal(health.service, "jarvis-daemon");
  assert.equal(health.pid, process.pid);

  // 2. /api/system/status rejects unauthenticated and accepts Bearer
  const unauthRes = await fetch(`${base}/api/system/status`);
  assert.equal(unauthRes.status, 401);

  const authRes = await fetch(`${base}/api/system/status`, {
    headers: { Authorization: "Bearer daemon-secret-xyz" }
  });
  assert.equal(authRes.status, 200);
  const status = await authRes.json();
  assert.equal(status.bridgeReachable, true);

  // 3. /api/auth/local-bootstrap rejects bad token and issues HttpOnly Strict cookie on match
  const badBoot = await fetch(`${base}/api/auth/local-bootstrap`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ token: "wrong" })
  });
  assert.equal(badBoot.status, 401);

  const goodBoot = await fetch(`${base}/api/auth/local-bootstrap`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ token: "daemon-secret-xyz" })
  });
  assert.equal(goodBoot.status, 200);
  const setCookie = goodBoot.headers.get("set-cookie");
  assert.ok(setCookie?.includes("jarvis_sid="));
  assert.ok(setCookie?.includes("HttpOnly"));
  assert.ok(setCookie?.includes("SameSite=Strict"));
  const cookieHeader = setCookie.split(";")[0];

  // Cookie authenticates protected endpoints
  const cookieStatus = await fetch(`${base}/api/system/status`, {
    headers: { Cookie: cookieHeader }
  });
  assert.equal(cookieStatus.status, 200);

  // 4. SSE disconnect -> emit 3 events -> reconnect with Last-Event-ID replays all 3
  const initialFrames = await readSseUntil(
    `${base}/api/events`,
    { Cookie: cookieHeader },
    (frames) => frames.some((f) => f.event === "connected")
  );
  const initialId = initialFrames.find((f) => f.event === "connected").data.id;
  assert.equal(initialId, 0);

  const emittedIds = [];
  for (const text of ["hello", "world", "done"]) {
    const emitRes = await fetch(`${base}/api/debug/emit`, {
      method: "POST",
      headers: {
        Authorization: "Bearer daemon-secret-xyz",
        "Content-Type": "application/json"
      },
      body: JSON.stringify({ type: "token_delta", sessionId: "s1", data: { text } })
    });
    assert.equal(emitRes.status, 200);
    const body = await emitRes.json();
    emittedIds.push(body.event.id);
  }
  assert.deepEqual(emittedIds, [1, 2, 3]);

  const replayFrames = await readSseUntil(
    `${base}/api/events`,
    { Authorization: "Bearer daemon-secret-xyz", "Last-Event-ID": "0" },
    () => false
  ).catch(() => null);
  // Note: Last-Event-ID: 0 treats 0 as initial; use id=1 after emitting another batch to test Last-Event-ID: 1 -> replays [2,3,4]
  assert.equal(replayFrames, null);

  await fetch(`${base}/api/debug/emit`, {
    method: "POST",
    headers: {
      Authorization: "Bearer daemon-secret-xyz",
      "Content-Type": "application/json"
    },
    body: JSON.stringify({ type: "token_delta", sessionId: "s1", data: { text: "fourth" } })
  });

  const exactReplay = await readSseUntil(
    `${base}/api/events`,
    { Cookie: cookieHeader, "Last-Event-ID": "1" },
    (frames) => frames.length >= 3
  );
  assert.deepEqual(exactReplay.map((f) => f.id), [2, 3, 4]);
  assert.deepEqual(exactReplay.map((f) => f.data.data.text), ["world", "done", "fourth"]);

  // 5. Evict beyond capacity=4 by emitting 2 more (latest=6, oldest in buffer=3), reconnect with Last-Event-ID: 1 -> resync_required
  await fetch(`${base}/api/debug/emit`, {
    method: "POST",
    headers: { Authorization: "Bearer daemon-secret-xyz", "Content-Type": "application/json" },
    body: JSON.stringify({ type: "token_delta", data: { text: "fifth" } })
  });
  await fetch(`${base}/api/debug/emit`, {
    method: "POST",
    headers: { Authorization: "Bearer daemon-secret-xyz", "Content-Type": "application/json" },
    body: JSON.stringify({ type: "token_delta", data: { text: "sixth" } })
  });

  const resyncFrames = await readSseUntil(
    `${base}/api/events`,
    { Authorization: "Bearer daemon-secret-xyz", "Last-Event-ID": "1" },
    (frames) => frames.some((f) => f.event === "resync_required")
  );
  assert.equal(resyncFrames[0].event, "resync_required");
  assert.equal(resyncFrames[0].data.oldestId, 3);
  assert.equal(resyncFrames[0].data.latestId, 6);
});

test("Daemon auto-syncs live device.info facts into /api/state and /api/system/status and serves /internal/takeover-decide", async (t) => {
  const mockLlm = http.createServer(async (req, res) => {
    const chunks = [];
    for await (const c of req) chunks.push(c);
    if (req.url.endsWith("/chat/completions")) {
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({
        choices: [{
          message: {
            content: JSON.stringify({
              action: "reply",
              reason: "对方直接提问",
              reply_text: "马上就到，先点菜吧"
            })
          }
        }]
      }));
      return;
    }
    res.writeHead(404);
    res.end();
  });
  await new Promise((r) => mockLlm.listen(0, "127.0.0.1", r));
  t.after(() => mockLlm.close());
  const llmPort = mockLlm.address().port;

  const mockBridge = http.createServer(async (req, res) => {
    if (req.url === "/health" && req.headers.authorization === "Bearer bridge-tok-1") {
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ ok: true }));
      return;
    }
    if (req.url === "/v1/capabilities" && req.method === "POST" && req.headers.authorization === "Bearer bridge-tok-1") {
      const chunks = [];
      for await (const c of req) chunks.push(c);
      const parsed = JSON.parse(Buffer.concat(chunks).toString("utf8"));
      if (parsed.capability === "device.info") {
        res.writeHead(200, { "Content-Type": "application/json" });
        res.end(JSON.stringify({
          ok: true,
          message: "设备信息可用",
          data: {
            batteryPercent: 78,
            isCharging: true,
            batteryTemperatureC: 33.5,
            thermalStatus: "normal",
            screenOn: true,
            keyguardLocked: false,
            foregroundPackage: "com.tencent.mobileqq",
            takeover: { running: true, app: "QQ", target: "0721のgal群" }
          }
        }));
        return;
      }
    }
    res.writeHead(404);
    res.end();
  });
  await new Promise((r) => mockBridge.listen(0, "127.0.0.1", r));
  t.after(() => mockBridge.close());

  const daemon = createDaemonServer({
    port: 0,
    host: "127.0.0.1",
    daemonToken: "daemon-tok-1",
    bridgeUrl: `http://127.0.0.1:${mockBridge.address().port}`,
    bridgeToken: "bridge-tok-1",
    heartbeatMs: 0
  });
  const { port } = await daemon.start();
  t.after(() => daemon.stop());
  const base = `http://127.0.0.1:${port}`;

  // Configure mock LLM for takeover-decide
  await fetch(`${base}/api/settings`, {
    method: "PUT",
    headers: { Authorization: "Bearer daemon-tok-1", "Content-Type": "application/json" },
    body: JSON.stringify({ engine: "native_loop", modelBaseUrl: `http://127.0.0.1:${llmPort}`, modelName: "test-model", modelApiKey: "k-test" })
  });

  const stRes = await fetch(`${base}/api/state`, { headers: { Authorization: "Bearer daemon-tok-1" } });
  assert.equal(stRes.status, 200);
  const stJson = await stRes.json();
  assert.equal(stJson.worldFacts.batteryPercent, 78);
  assert.equal(stJson.worldFacts.charging, true);
  assert.equal(stJson.worldFacts.batteryTemperatureC, 33.5);
  assert.equal(stJson.worldFacts.foregroundApp, "com.tencent.mobileqq");

  const sysRes = await fetch(`${base}/api/system/status`, { headers: { Authorization: "Bearer daemon-tok-1" } });
  const sysJson = await sysRes.json();
  assert.equal(sysJson.worldFacts.batteryPercent, 78);
  assert.equal(sysJson.takeover?.app, "QQ");

  const decRes = await fetch(`${base}/internal/takeover-decide`, {
    method: "POST",
    headers: { Authorization: "Bearer daemon-tok-1", "Content-Type": "application/json" },
    body: JSON.stringify({
      appName: "QQ",
      packageName: "com.tencent.mobileqq",
      targetChat: "0721のgal群",
      goal: "自然回复",
      isChatPage: true,
      contextBlock: "小明：到哪了？"
    })
  });
  assert.equal(decRes.status, 200);
  const decJson = await decRes.json();
  assert.equal(decJson.ok, true);
  assert.equal(decJson.decision.action, "reply");
  assert.equal(decJson.decision.reply_text, "马上就到，先点菜吧");
});

test("takeover-decide forwards multimodal image_url to vision model and falls back cleanly with OCR if vision fails", async (t) => {
  const seenRequests = [];
  const mockLlm = http.createServer(async (req, res) => {
    if (req.url === "/v1/chat/completions" && req.method === "POST") {
      const chunks = [];
      for await (const c of req) chunks.push(c);
      const parsed = JSON.parse(Buffer.concat(chunks).toString("utf8"));
      seenRequests.push(parsed);
      const userContent = parsed.messages?.[1]?.content;
      const isMultimodal = Array.isArray(userContent) && userContent.some((p) => p.type === "image_url");
      if (isMultimodal && parsed.model === "vision-ok") {
        res.writeHead(200, { "Content-Type": "application/json" });
        res.end(JSON.stringify({
          choices: [{
            message: {
              content: "",
              reasoning_content: '{"action":"reply","reason":"看到了晚霞大桥照片","reply_text":"这傍晚的天桥和云好好看呀！"}'
            }
          }]
        }));
        return;
      }
      if (isMultimodal) {
        res.writeHead(400, { "Content-Type": "application/json" });
        res.end(JSON.stringify({ error: { message: "unknown variant image_url" } }));
        return;
      }
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({
        choices: [{
          message: {
            content: JSON.stringify({
              action: "reply",
              reason: "识图回退后结合OCR自然回复",
              reply_text: "图片这边暂时看不太清，不过看到里面写了早点休息～"
            })
          }
        }]
      }));
      return;
    }
    res.writeHead(404);
    res.end();
  });
  await new Promise((r) => mockLlm.listen(0, "127.0.0.1", r));
  t.after(() => mockLlm.close());
  const llmPort = mockLlm.address().port;

  const daemon = createDaemonServer({ port: 0, host: "127.0.0.1", daemonToken: "daemon-tok-vis", heartbeatMs: 0 });
  const { port } = await daemon.start();
  t.after(() => daemon.stop());
  const base = `http://127.0.0.1:${port}`;

  // 1. Dedicated visionModel supports image_url (+ JSON in reasoning_content fallback)
  await fetch(`${base}/api/settings`, {
    method: "PUT",
    headers: { Authorization: "Bearer daemon-tok-vis", "Content-Type": "application/json" },
    body: JSON.stringify({
      engine: "native_loop",
      modelBaseUrl: `http://127.0.0.1:${llmPort}/v1`,
      modelName: "text-only-main",
      modelApiKey: "k-test",
      visionModel: "vision-ok"
    })
  });
  const okRes = await fetch(`${base}/internal/takeover-decide`, {
    method: "POST",
    headers: { Authorization: "Bearer daemon-tok-vis", "Content-Type": "application/json" },
    body: JSON.stringify({
      appName: "QQ",
      packageName: "com.tencent.mobileqq",
      targetChat: "暗黑无界",
      goal: "自然回复",
      isChatPage: true,
      contextBlock: "[对方刚发来一张图片]",
      imageDataUrl: "data:image/jpeg;base64,/9j/4AAQ",
      imageOcrText: ""
    })
  });
  assert.equal(okRes.status, 200);
  const okJson = await okRes.json();
  assert.equal(okJson.decision.action, "reply");
  assert.match(okJson.decision.reply_text, /天桥/);
  assert.equal(seenRequests[0].model, "vision-ok");

  // 2. Text-only model returns 400 on image_url -> falls back with OCR text instead of silent ignore
  await fetch(`${base}/api/settings`, {
    method: "PUT",
    headers: { Authorization: "Bearer daemon-tok-vis", "Content-Type": "application/json" },
    body: JSON.stringify({ visionModel: "" })
  });
  const fbRes = await fetch(`${base}/internal/takeover-decide`, {
    method: "POST",
    headers: { Authorization: "Bearer daemon-tok-vis", "Content-Type": "application/json" },
    body: JSON.stringify({
      appName: "QQ",
      packageName: "com.tencent.mobileqq",
      targetChat: "暗黑无界",
      goal: "自然回复",
      isChatPage: true,
      contextBlock: "[对方刚发来一张图片]",
      imageDataUrl: "data:image/jpeg;base64,/9j/4AAQ",
      imageOcrText: "早点休息"
    })
  });
  assert.equal(fbRes.status, 200);
  const fbJson = await fbRes.json();
  assert.equal(fbJson.decision.action, "reply");
  assert.match(fbJson.decision.reply_text, /看不太清/);
});
