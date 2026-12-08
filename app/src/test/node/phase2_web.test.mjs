import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { createDaemonServer } from "../../main/assets/daemon/entry.mjs";

function sendRawPath(port, rawPath) {
  return new Promise((resolve, reject) => {
    const req = http.request({ host: "127.0.0.1", port, path: rawPath, method: "GET" }, (res) => {
      const chunks = [];
      res.on("data", (c) => chunks.push(c));
      res.on("end", () => resolve({ status: res.statusCode, body: Buffer.concat(chunks).toString("utf8") }));
    });
    req.on("error", reject);
    req.end();
  });
}

test("All web console ESM modules pass syntax checks", () => {
  const webSrcDir = path.resolve("app/src/main/assets/daemon/web");
  const mjsFiles = [];
  function walk(dir) {
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
      const full = path.join(dir, entry.name);
      if (entry.isDirectory()) walk(full);
      else if (entry.name.endsWith(".mjs")) mjsFiles.push(full);
    }
  }
  walk(webSrcDir);
  assert.ok(mjsFiles.length >= 10);
  for (const file of mjsFiles) {
    execFileSync(process.execPath, ["--check", file]);
  }
});

test("Static web console hosting, path traversal guard, and remote device control permission work", async (t) => {
  const dataDir = fs.mkdtempSync(path.join(os.tmpdir(), "jarvis-p2-web-"));
  const bridgeCalls = [];
  const mockBridge = http.createServer(async (req, res) => {
    const chunks = [];
    for await (const c of req) chunks.push(c);
    if (req.url === "/v1/capabilities") {
      const payload = JSON.parse(Buffer.concat(chunks).toString("utf8"));
      bridgeCalls.push(payload);
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ ok: true, message: "ok", data: { mocked: true, cap: payload.capability } }));
      return;
    }
    res.writeHead(200, { "Content-Type": "application/json" });
    res.end(JSON.stringify({ ok: true }));
  });
  await new Promise((r) => mockBridge.listen(0, "127.0.0.1", r));
  t.after(() => {
    mockBridge.close();
    fs.rmSync(dataDir, { recursive: true, force: true });
  });

  const bridgePort = mockBridge.address().port;
  const daemon = createDaemonServer({
    port: 0,
    host: "127.0.0.1",
    daemonToken: "p2-daemon-token-1234567890",
    bridgeUrl: `http://127.0.0.1:${bridgePort}`,
    bridgeToken: "p2-bridge-tok",
    dataDir,
    heartbeatMs: 0
  });
  const { port } = await daemon.start();
  t.after(() => daemon.stop());

  const base = `http://127.0.0.1:${port}`;

  // 1. Static web console files served cleanly with expected MIME types
  const checks = [
    ["/", "text/html", "<div id=\"app\">"],
    ["/app.css", "text/css", ".app-shell"],
    ["/vendor/preact-htm.mjs", "text/javascript", "useState"],
    ["/src/app.mjs", "text/javascript", "bootstrapApp"]
  ];
  for (const [urlPath, expectedMime, marker] of checks) {
    const res = await fetch(`${base}${urlPath}`);
    assert.equal(res.status, 200, urlPath);
    assert.ok(String(res.headers.get("content-type")).includes(expectedMime), urlPath);
    const body = await res.text();
    assert.ok(body.includes(marker), urlPath);
  }
  const avatarRes = await fetch(`${base}/assets/avatar.webp`);
  assert.equal(avatarRes.status, 200);
  assert.ok(String(avatarRes.headers.get("content-type")).includes("image/webp"));
  const avatarBuf = Buffer.from(await avatarRes.arrayBuffer());
  assert.ok(avatarBuf.length > 1000);

  // 2. Traversal blocked cleanly
  const trav1 = await sendRawPath(port, "/src/../../core/server.mjs");
  assert.ok(trav1.status === 403 || trav1.status === 404);
  assert.ok(!trav1.body.includes("createDaemonServer"));

  const trav2 = await sendRawPath(port, "/vendor/..%2F..%2Fentry.mjs");
  assert.ok(trav2.status === 403 || trav2.status === 404);
  assert.ok(!trav2.body.includes("JARVIS_DAEMON_AUTOSTART"));

  // 3. Capabilities proxy respects local vs remote deviceControlAllowed
  const localCap = await fetch(`${base}/api/capabilities/device.info`, {
    method: "POST",
    headers: { Authorization: "Bearer p2-daemon-token-1234567890", "Content-Type": "application/json" },
    body: JSON.stringify({})
  });
  assert.equal(localCap.status, 200);
  const localJson = await localCap.json();
  assert.equal(localJson.data.cap, "device.info");

  const { code: c1 } = daemon.authStore.issuePairCode();
  const pairNoDev = daemon.authStore.redeemPairCode(c1, { deviceControlAllowed: false });
  const remoteBlocked = await fetch(`${base}/api/capabilities/device.info`, {
    method: "POST",
    headers: { Authorization: `Bearer ${pairNoDev.token}`, "Content-Type": "application/json" },
    body: JSON.stringify({})
  });
  assert.equal(remoteBlocked.status, 403);

  const { code: c2 } = daemon.authStore.issuePairCode();
  const pairWithDev = daemon.authStore.redeemPairCode(c2, { deviceControlAllowed: true });
  const remoteAllowed = await fetch(`${base}/api/capabilities/device.info`, {
    method: "POST",
    headers: { Authorization: `Bearer ${pairWithDev.token}`, "Content-Type": "application/json" },
    body: JSON.stringify({})
  });
  assert.equal(remoteAllowed.status, 200);
  const deviceInfoCalls = bridgeCalls.filter((c) => c.capability === "device.info");
  assert.equal(deviceInfoCalls.length, 2);
});
