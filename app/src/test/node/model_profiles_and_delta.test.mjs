import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { createAuthStore } from "../../main/assets/daemon/core/auth-store.mjs";
import { createSettingsStore } from "../../main/assets/daemon/core/settings-store.mjs";
import { resolveModelTargets } from "../../main/assets/daemon/core/agent-loop.mjs";
import { createDaemonServer } from "../../main/assets/daemon/core/server.mjs";
import { buildDeltaPatch } from "../../../../scripts/build-delta-patch.mjs";

test("multi-provider model profiles store isolated API keys, switch primary, and build cross-provider failover targets", () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "jarvis-model-profiles-"));
  try {
    const authStore = createAuthStore(tmpDir);
    const settingsStore = createSettingsStore(tmpDir, authStore);

    const p1 = settingsStore.upsertModelProfile({
      name: "主力 DeepSeek",
      provider: "DeepSeek",
      baseUrl: "https://api.deepseek.com/v1",
      model: "deepseek-chat",
      apiKey: "sk-deepseek-primary-111111",
      activate: true
    });
    assert.equal(p1.profile.isActive, true);
    assert.equal(p1.settings.modelName, "deepseek-chat");
    assert.equal(p1.settings.modelBaseUrl, "https://api.deepseek.com/v1");

    const p2 = settingsStore.upsertModelProfile({
      name: "备选硅基",
      provider: "硅基流动",
      baseUrl: "https://api.siliconflow.cn/v1",
      model: "Qwen/Qwen2.5-72B-Instruct",
      apiKey: "sk-silicon-fallback-222222",
      isFallback: true,
      activate: false
    });
    assert.equal(p2.profile.isActive, false);
    assert.equal(p2.profile.isFallback, true);
    assert.equal(p2.profile.hasApiKey, true);
    assert.ok(p2.profile.maskedApiKey.includes("****"));

    // Resolve targets should include primary DeepSeek + cross-provider SiliconFlow fallback with its own baseUrl & apiKey
    const targets1 = resolveModelTargets(settingsStore.loadRaw(), authStore.getSecrets());
    assert.equal(targets1.length, 2);
    assert.equal(targets1[0].baseUrl, "https://api.deepseek.com/v1");
    assert.equal(targets1[0].apiKey, "sk-deepseek-primary-111111");
    assert.equal(targets1[1].baseUrl, "https://api.siliconflow.cn/v1");
    assert.equal(targets1[1].model, "Qwen/Qwen2.5-72B-Instruct");
    assert.equal(targets1[1].apiKey, "sk-silicon-fallback-222222");

    // One-tap switch primary to p2
    const switched = settingsStore.activateModelProfile(p2.profile.id);
    assert.equal(switched.profile.isActive, true);
    assert.equal(switched.settings.modelBaseUrl, "https://api.siliconflow.cn/v1");
    assert.equal(switched.settings.modelName, "Qwen/Qwen2.5-72B-Instruct");
    assert.equal(authStore.getSecrets().modelApiKey, "sk-silicon-fallback-222222");

    // Toggle p1 as fallback
    const fb = settingsStore.toggleFallbackModelProfile(p1.profile.id, true);
    assert.equal(fb.profile.isFallback, true);
    const targets2 = resolveModelTargets(settingsStore.loadRaw(), authStore.getSecrets());
    assert.equal(targets2[0].model, "Qwen/Qwen2.5-72B-Instruct");
    assert.equal(targets2[1].model, "deepseek-chat");
    assert.equal(targets2[1].apiKey, "sk-deepseek-primary-111111");

    // Add a 3rd provider profile and explicitly reorder fallbackPriority: [p3, p1]
    const p3 = settingsStore.upsertModelProfile({
      name: "备选 Kimi",
      provider: "Kimi",
      baseUrl: "https://api.moonshot.cn/v1",
      model: "moonshot-v1-8k",
      apiKey: "sk-kimi-fallback-333333",
      isFallback: false
    });
    const reordered = settingsStore.setFallbackOrder([p3.profile.id, p1.profile.id]);
    assert.deepEqual(reordered.fallbackProfileIds, [p3.profile.id, p1.profile.id]);
    const targetsOrdered = resolveModelTargets(settingsStore.loadRaw(), authStore.getSecrets());
    assert.equal(targetsOrdered.length, 3);
    assert.equal(targetsOrdered[0].model, "Qwen/Qwen2.5-72B-Instruct");
    assert.equal(targetsOrdered[1].model, "moonshot-v1-8k");
    assert.equal(targetsOrdered[1].apiKey, "sk-kimi-fallback-333333");
    assert.equal(targetsOrdered[2].model, "deepseek-chat");
    assert.equal(targetsOrdered[2].apiKey, "sk-deepseek-primary-111111");

    // Delete p1 cleans up its secret key and removes it from fallbackProfileIds
    assert.equal(settingsStore.deleteModelProfile(p1.profile.id), true);
    assert.equal(authStore.getProfileApiKey(p1.profile.id), "");
    assert.deepEqual(settingsStore.loadRaw().fallbackProfileIds, [p3.profile.id]);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test("HTTP /api/model-profiles CRUD, activate, and fallback toggle work end-to-end", async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "jarvis-mp-http-"));
  const token = "test-daemon-token-mp";
  const daemon = createDaemonServer({ port: 0, dataDir: tmpDir, daemonToken: token });
  await daemon.start();
  try {
    const base = `http://127.0.0.1:${daemon.port()}`;
    const headers = { Authorization: `Bearer ${token}`, "Content-Type": "application/json" };

    const c1 = await fetch(`${base}/api/model-profiles`, {
      method: "POST",
      headers,
      body: JSON.stringify({
        name: "DeepSeek 主用",
        provider: "DeepSeek",
        baseUrl: "https://api.deepseek.com/v1",
        model: "deepseek-chat",
        apiKey: "sk-ds-1234567890",
        activate: true
      })
    }).then((r) => r.json());
    assert.equal(c1.ok, true);
    assert.equal(c1.profile.isActive, true);

    const c2 = await fetch(`${base}/api/model-profiles`, {
      method: "POST",
      headers,
      body: JSON.stringify({
        name: "OpenRouter 备选",
        provider: "OpenRouter",
        baseUrl: "https://openrouter.ai/api/v1",
        model: "anthropic/claude-3.5-sonnet",
        apiKey: "sk-or-1234567890",
        isFallback: true
      })
    }).then((r) => r.json());
    assert.equal(c2.ok, true);
    assert.equal(c2.profile.isFallback, true);

    const act = await fetch(`${base}/api/model-profiles/${encodeURIComponent(c2.profile.id)}/activate`, {
      method: "POST",
      headers
    }).then((r) => r.json());
    assert.equal(act.ok, true);
    assert.equal(act.settings.modelName, "anthropic/claude-3.5-sonnet");

    const orderRes = await fetch(`${base}/api/model-profiles/fallback-order`, {
      method: "PUT",
      headers,
      body: JSON.stringify({ profileIds: [c2.profile.id, c1.profile.id] })
    }).then((r) => r.json());
    assert.equal(orderRes.ok, true);
    assert.deepEqual(orderRes.fallbackProfileIds, [c2.profile.id, c1.profile.id]);

    const fbOff = await fetch(`${base}/api/model-profiles/${encodeURIComponent(c2.profile.id)}/fallback`, {
      method: "POST",
      headers,
      body: JSON.stringify({ isFallback: false })
    }).then((r) => r.json());
    assert.equal(fbOff.ok, true);
    assert.equal(fbOff.profile.isFallback, false);

    const del = await fetch(`${base}/api/model-profiles/${encodeURIComponent(c1.profile.id)}`, {
      method: "DELETE",
      headers
    }).then((r) => r.json());
    assert.equal(del.ok, true);
  } finally {
    await daemon.stop();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test("buildDeltaPatch generates compact JRVDLT01 patch containing only changed ZIP entries", async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "jarvis-delta-script-"));
  try {
    // Build two minimal valid ZIP files via PowerShell/Node zlib using a small helper
    const makeZip = (outPath, entries) => {
      const local = [];
      const central = [];
      let offset = 0;
      const crc32 = (buf) => {
        let c = 0xffffffff;
        for (let i = 0; i < buf.length; i++) {
          c ^= buf[i];
          for (let j = 0; j < 8; j++) c = (c >>> 1) ^ (0xedb88320 & -(c & 1));
        }
        return (c ^ 0xffffffff) >>> 0;
      };
      for (const [name, content] of entries) {
        const nb = Buffer.from(name, "utf8");
        const db = Buffer.isBuffer(content) ? content : Buffer.from(content, "utf8");
        const crc = crc32(db);
        const lh = Buffer.alloc(30);
        lh.writeUInt32LE(0x04034b50, 0);
        lh.writeUInt16LE(20, 4);
        lh.writeUInt32LE(crc, 14);
        lh.writeUInt32LE(db.length, 18);
        lh.writeUInt32LE(db.length, 22);
        lh.writeUInt16LE(nb.length, 26);
        local.push(lh, nb, db);
        const ch = Buffer.alloc(46);
        ch.writeUInt32LE(0x02014b50, 0);
        ch.writeUInt16LE(20, 4);
        ch.writeUInt16LE(20, 6);
        ch.writeUInt32LE(crc, 16);
        ch.writeUInt32LE(db.length, 20);
        ch.writeUInt32LE(db.length, 24);
        ch.writeUInt16LE(nb.length, 28);
        ch.writeUInt32LE(offset, 42);
        central.push(ch, nb);
        offset += lh.length + nb.length + db.length;
      }
      const cd = Buffer.concat(central);
      const eocd = Buffer.alloc(22);
      eocd.writeUInt32LE(0x06054b50, 0);
      eocd.writeUInt16LE(entries.length, 8);
      eocd.writeUInt16LE(entries.length, 10);
      eocd.writeUInt32LE(cd.length, 12);
      eocd.writeUInt32LE(offset, 16);
      fs.writeFileSync(outPath, Buffer.concat([...local, cd, eocd]));
    };

    const bigUnchanged = Buffer.alloc(64 * 1024, 0x41);
    const oldApk = path.join(tmpDir, "old.apk");
    const newApk = path.join(tmpDir, "new.apk");
    const patchFile = path.join(tmpDir, "delta.jpatch");

    makeZip(oldApk, [
      ["assets/node_runtime.bin", bigUnchanged],
      ["classes.dex", "old-dex-v19"]
    ]);
    makeZip(newApk, [
      ["assets/node_runtime.bin", bigUnchanged],
      ["classes.dex", "new-dex-v20"],
      ["assets/new_feature.txt", "hello-v20"]
    ]);

    const res = buildDeltaPatch(oldApk, newApk, patchFile, { fromVersion: "0.0.19", toVersion: "0.0.20" });
    assert.equal(res.format, "JRVDLT01");
    assert.equal(res.keepCount, 1);
    assert.equal(res.changedCount, 2);
    assert.ok(res.patchSize < 4096, `patch should exclude 64KB unchanged blob (actual ${res.patchSize})`);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});
