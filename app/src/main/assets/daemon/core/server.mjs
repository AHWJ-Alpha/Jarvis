import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { SseEventBus } from "./event-bus.mjs";
import { assertSafeSubpath, tailLogFile, writeJsonAtomic } from "./storage.mjs";
import { createAuthStore } from "./auth-store.mjs";
import { createPersonaEngine } from "./persona-engine.mjs";
import { createStateEngine } from "./state-engine.mjs";
import { createMemoryEngine } from "./memory-engine.mjs";
import { createIntegrityMonitor } from "./integrity-monitor.mjs";
import { createSessionWorkspaceStore } from "./session-workspace.mjs";
import { createSettingsStore } from "./settings-store.mjs";
import { createBridgeClient } from "./bridge-client.mjs";
import { createScheduler } from "./scheduler.mjs";
import { createAgentLoop } from "./agent-loop.mjs";
import { runLegacyMigration, syncLegacyAdditions } from "./legacy-migrator.mjs";
import { createVoiceService } from "./voice-service.mjs";
import { createSkillLearner } from "./skill-learner.mjs";
import { executeWebSearch } from "./web-search.mjs";

const VERSION = "1.0.0-alpha";
const MAX_BODY_BYTES = 1024 * 1024;
const MAX_VOICE_BODY_BYTES = 12 * 1024 * 1024;
const LOOPBACK_ADDRS = new Set(["127.0.0.1", "::1", "::ffff:127.0.0.1"]);

function safeTokenEquals(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || !a || !b) return false;
  const ha = crypto.createHash("sha256").update(a).digest();
  const hb = crypto.createHash("sha256").update(b).digest();
  return crypto.timingSafeEqual(ha, hb);
}

function parseCookies(cookieHeader) {
  const cookies = {};
  if (!cookieHeader) return cookies;
  for (const part of String(cookieHeader).split(";")) {
    const idx = part.indexOf("=");
    if (idx <= 0) continue;
    const key = part.slice(0, idx).trim();
    const value = part.slice(idx + 1).trim();
    if (key) cookies[key] = value;
  }
  return cookies;
}

function sendJson(res, status, payload, extraHeaders = {}) {
  const body = JSON.stringify(payload);
  res.writeHead(status, {
    "Content-Type": "application/json; charset=utf-8",
    "Content-Length": Buffer.byteLength(body, "utf8"),
    "Cache-Control": "no-store",
    ...extraHeaders
  });
  res.end(body);
}

function sendHtml(res, status, html) {
  res.writeHead(status, {
    "Content-Type": "text/html; charset=utf-8",
    "Content-Length": Buffer.byteLength(html, "utf8"),
    "Cache-Control": "no-cache"
  });
  res.end(html);
}

async function readRawBody(req, maxBytes = MAX_BODY_BYTES) {
  const chunks = [];
  let total = 0;
  for await (const chunk of req) {
    total += chunk.length;
    if (total > maxBytes) {
      throw Object.assign(new Error("request_too_large"), { status: 413 });
    }
    chunks.push(chunk);
  }
  return Buffer.concat(chunks);
}

async function readJsonBody(req, maxBytes = MAX_BODY_BYTES) {
  const buf = await readRawBody(req, maxBytes);
  const raw = buf.toString("utf8").trim();
  if (!raw) return {};
  try {
    return JSON.parse(raw);
  } catch {
    throw Object.assign(new Error("invalid_json"), { status: 400 });
  }
}

function writePidFileAtomic(pidFile, pid) {
  if (!pidFile) return;
  try {
    fs.mkdirSync(path.dirname(pidFile), { recursive: true });
    const tmp = `${pidFile}.tmp`;
    fs.writeFileSync(tmp, `${pid}\n`, "utf8");
    fs.renameSync(tmp, pidFile);
  } catch {}
}

function removePidFile(pidFile) {
  if (!pidFile) return;
  try {
    if (fs.existsSync(pidFile)) fs.unlinkSync(pidFile);
  } catch {}
}

function decodeSeg(seg) {
  try { return decodeURIComponent(seg); } catch { return seg; }
}

export function createDaemonServer(options = {}) {
  const port = options.port !== undefined ? Number(options.port) : Number(process.env.JARVIS_DAEMON_PORT || 18790);
  const host = options.host || process.env.JARVIS_DAEMON_BIND || "127.0.0.1";
  const daemonToken = options.daemonToken !== undefined ? String(options.daemonToken) : (process.env.JARVIS_DAEMON_TOKEN || "");
  const bridgeUrl = options.bridgeUrl || process.env.JARVIS_BRIDGE_URL || "http://127.0.0.1:18791";
  const bridgeToken = options.bridgeToken !== undefined ? String(options.bridgeToken) : (process.env.JARVIS_BRIDGE_TOKEN || "");
  const pidFile = options.pidFile !== undefined ? options.pidFile : (process.env.JARVIS_PID_FILE || "");
  const legacyRootDir = options.legacyRootDir !== undefined ? options.legacyRootDir : (process.env.JARVIS_LEGACY_DIR || "");
  const logsDir = options.logsDir !== undefined ? options.logsDir : (process.env.JARVIS_LOGS_DIR || "");
  const gatewayUrl = options.gatewayUrl || process.env.JARVIS_GATEWAY_URL || "http://127.0.0.1:18789";
  const gatewayTokenFile = options.gatewayTokenFile || process.env.JARVIS_GATEWAY_TOKEN_FILE || "";
  const defaultWebDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "web");
  const webDir = options.webDir !== undefined ? options.webDir : defaultWebDir;

  let ownsTempDataDir = false;
  let dataDir = options.dataDir || process.env.JARVIS_DATA_DIR || "";
  if (!dataDir) {
    dataDir = path.join(os.tmpdir(), `jarvis-daemon-data-${crypto.randomUUID().slice(0, 8)}`);
    ownsTempDataDir = true;
  }

  const bus = new SseEventBus({
    capacity: options.capacity ?? 200,
    heartbeatMs: options.heartbeatMs ?? 15_000
  });
  const authStore = createAuthStore(dataDir);
  const personaEngine = createPersonaEngine(dataDir);
  const stateEngine = createStateEngine(dataDir);
  const memoryEngine = createMemoryEngine(dataDir);
  const integrityMonitor = createIntegrityMonitor(dataDir);
  const sessionWorkspace = createSessionWorkspaceStore(dataDir);
  const settingsStore = createSettingsStore(dataDir, authStore);
  const voiceService = createVoiceService({
    dataDir,
    settingsStore,
    authStore,
    bus,
    runtimeDir: process.env.JARVIS_RUNTIME_DIR || "",
    ...(options.voiceOptions || {})
  });
  const bridgeClient = createBridgeClient({ bridgeUrl, bridgeToken });
  const scheduler = createScheduler(dataDir, { bridgeClient });
  const openclawSkillsDir = options.openclawSkillsDir ||
    (process.env.JARVIS_RUNTIME_DIR ? path.join(process.env.JARVIS_RUNTIME_DIR, "openclaw", "skills") : "");
  const skillLearner = createSkillLearner(dataDir, { openclawSkillsDir });
  const agentLoop = createAgentLoop({
    bus,
    authStore,
    settingsStore,
    personaEngine,
    stateEngine,
    memoryEngine,
    integrityMonitor,
    sessionWorkspace,
    scheduler,
    bridgeClient,
    skillLearner,
    gatewayUrl,
    gatewayTokenFile
  });

  const migrationResult = legacyRootDir
    ? runLegacyMigration({ dataDir, legacyRootDir, authStore, settingsStore, personaEngine, memoryEngine, sessionWorkspace })
    : { migrated: false, reason: "no_legacy_dir" };
  if (legacyRootDir) {
    try {
      syncLegacyAdditions({ dataDir, legacyRootDir, memoryEngine, sessionWorkspace });
    } catch {}
  }

  const sessionCookies = new Map();
  const startedAt = Date.now();
  let lastBridgeSyncAt = 0;
  let bridgeSyncPromise = null;
  let latestTakeoverSnapshot = null;
  let initialBridgeSyncTimer = null;

  async function syncWorldFactsFromBridge({ maxAgeMs = 10_000, force = false } = {}) {
    if (!bridgeClient || typeof bridgeClient.call !== "function") {
      return stateEngine.getSnapshot().worldFacts;
    }
    const now = Date.now();
    const curFacts = stateEngine.getSnapshot().worldFacts || {};
    const fresh = curFacts.batteryPercent >= 0 && (now - (curFacts.updatedAt || 0) <= maxAgeMs);
    if (!force && fresh && (now - lastBridgeSyncAt <= maxAgeMs)) {
      return curFacts;
    }
    if (!force && now - lastBridgeSyncAt < 3_000) {
      return curFacts;
    }
    if (bridgeSyncPromise) return bridgeSyncPromise;

    bridgeSyncPromise = (async () => {
      try {
        lastBridgeSyncAt = Date.now();
        const res = await bridgeClient.call("device.info", {}, { timeoutMs: 1200 });
        if (res?.ok && res?.data && typeof res.data === "object") {
          const d = res.data;
          if (d.takeover && typeof d.takeover === "object") {
            latestTakeoverSnapshot = d.takeover;
          }
          const fg = d.foregroundPackage || d.lastExternalPackage || "";
          return stateEngine.recordDeviceEvent({
            event: "bridge_sync",
            ...(d.batteryPercent !== undefined ? { batteryPercent: d.batteryPercent } : {}),
            ...(d.isCharging !== undefined ? { charging: Boolean(d.isCharging) } : {}),
            ...(d.batteryTemperatureC !== undefined ? { batteryTemperatureC: d.batteryTemperatureC } : {}),
            ...(d.thermalStatus !== undefined ? { thermalStatus: d.thermalStatus } : {}),
            ...(d.ramTotalMb !== undefined ? { ramTotalMb: d.ramTotalMb } : {}),
            ...(d.ramAvailableMb !== undefined ? { ramAvailableMb: d.ramAvailableMb } : {}),
            ...(d.ramUsedPercent !== undefined ? { ramUsedPercent: d.ramUsedPercent } : {}),
            ...(d.lowMemory !== undefined ? { lowMemory: Boolean(d.lowMemory) } : {}),
            ...(d.memoryPressure !== undefined ? { memoryPressure: d.memoryPressure } : {}),
            ...(d.cpuCores !== undefined ? { cpuCores: d.cpuCores } : {}),
            ...(d.cpuUsagePercent !== undefined ? { cpuUsagePercent: d.cpuUsagePercent } : {}),
            ...(d.cpuPressure !== undefined ? { cpuPressure: d.cpuPressure } : {}),
            ...(d.healthLevel !== undefined ? { healthLevel: d.healthLevel } : {}),
            ...(d.screenOn !== undefined ? { screenOn: Boolean(d.screenOn) } : {}),
            ...(d.keyguardLocked !== undefined ? { keyguardLocked: Boolean(d.keyguardLocked) } : {}),
            ...(fg ? { foregroundApp: fg } : {})
          });
        }
      } catch {}
      return stateEngine.getSnapshot().worldFacts;
    })();
    try {
      return await bridgeSyncPromise;
    } finally {
      bridgeSyncPromise = null;
    }
  }

  function authenticate(req) {
    const auth = String(req.headers.authorization || "");
    if (auth.toLowerCase().startsWith("bearer ")) {
      const bearer = auth.slice(7).trim();
      if (safeTokenEquals(bearer, daemonToken)) {
        return { ok: true, kind: "local_bearer", deviceControlAllowed: true };
      }
      const remote = authStore.verifyRemoteToken(bearer);
      if (remote.valid) {
        return { ok: true, kind: "remote_bearer", deviceControlAllowed: remote.deviceControlAllowed };
      }
    }
    const cookies = parseCookies(req.headers.cookie);
    const sid = cookies.jarvis_sid;
    if (sid && sessionCookies.has(sid)) {
      const exp = sessionCookies.get(sid);
      if (exp > Date.now()) {
        return { ok: true, kind: "local_cookie", deviceControlAllowed: true };
      }
      sessionCookies.delete(sid);
    }
    return { ok: false };
  }

  function dispatchTaskWhenIdle(task, retriesLeft = 4) {
    try {
      if (!agentLoop.isRunning(task.sessionId)) {
        agentLoop.startRun({
          sessionId: task.sessionId,
          text: `[定时提醒触发：${task.title}] ${task.instruction}`,
          source: "scheduler"
        });
        return;
      }
      if (retriesLeft > 0) {
        const retryTimer = setTimeout(() => dispatchTaskWhenIdle(task, retriesLeft - 1), 12_000);
        retryTimer.unref?.();
      }
    } catch {}
  }

  async function triggerDueTasks(dueTasks) {
    for (const task of dueTasks) {
      bus.publish("scheduler_triggered", { task }, task.sessionId || null);
      if (task.instruction && task.sessionId) {
        dispatchTaskWhenIdle(task, 4);
      }
    }
  }

  const server = http.createServer(async (req, res) => {
    try {
      const method = (req.method || "GET").toUpperCase();
      const rawPath = String(req.url || "/").split("?")[0];
      const decodedRawPath = decodeSeg(rawPath);
      const parsedUrl = new URL(req.url || "/", "http://127.0.0.1");
      const pathname = parsedUrl.pathname;

      if (method === "GET" && (pathname === "/" || pathname === "/index.html")) {
        const indexFile = webDir ? path.join(webDir, "index.html") : "";
        if (indexFile && fs.existsSync(indexFile)) {
          sendHtml(res, 200, fs.readFileSync(indexFile, "utf8"));
          return;
        }
        const html = `<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Jarvis Daemon</title></head><body style="font-family:sans-serif;background:#0e121b;color:#eef2ff;padding:24px;"><h2>Jarvis Daemon ${VERSION} Online</h2><p>PID: ${process.pid} · Port: ${port} · Latest Event: ${bus.latestEventId}</p></body></html>`;
        sendHtml(res, 200, html);
        return;
      }

      if (method === "GET" && (
        decodedRawPath === "/app.css" ||
        decodedRawPath.startsWith("/vendor/") ||
        decodedRawPath.startsWith("/src/") ||
        decodedRawPath.startsWith("/assets/")
      )) {
        if (!webDir) {
          sendJson(res, 404, { ok: false, error: "web_disabled" });
          return;
        }
        const rel = decodedRawPath.replace(/^\/+/, "");
        const filePath = assertSafeSubpath(webDir, rel);
        if (!fs.existsSync(filePath) || !fs.statSync(filePath).isFile()) {
          sendJson(res, 404, { ok: false, error: "not_found" });
          return;
        }
        const ext = path.extname(filePath).toLowerCase();
        const isFont = ext === ".ttf" || ext === ".otf" || ext === ".woff2" || ext === ".woff";
        const mime = ext === ".css"
          ? "text/css; charset=utf-8"
          : (ext === ".mjs" || ext === ".js"
              ? "text/javascript; charset=utf-8"
              : (ext === ".json"
                  ? "application/json; charset=utf-8"
                  : (ext === ".svg"
                      ? "image/svg+xml"
                      : (ext === ".webp"
                          ? "image/webp"
                          : ((ext === ".jpg" || ext === ".jpeg")
                              ? "image/jpeg"
                              : (ext === ".png"
                                  ? "image/png"
                                  : (ext === ".ttf"
                                      ? "font/ttf"
                                      : (ext === ".otf"
                                          ? "font/otf"
                                          : (ext === ".woff2"
                                              ? "font/woff2"
                                              : (ext === ".woff" ? "font/woff" : "application/octet-stream"))))))))));
        const data = fs.readFileSync(filePath);
        res.writeHead(200, {
          "Content-Type": mime,
          "Content-Length": data.length,
          "Cache-Control": isFont ? "public, max-age=31536000, immutable" : "no-cache"
        });
        res.end(data);
        return;
      }

      if (method === "GET" && pathname === "/api/health") {
        sendJson(res, 200, {
          ok: true,
          service: "jarvis-daemon",
          version: VERSION,
          pid: process.pid,
          uptimeMs: Date.now() - startedAt,
          startedAt,
          latestEventId: bus.latestEventId,
          activeRunCount: agentLoop.activeRunCount?.() ?? 0
        });
        return;
      }

      if (method === "POST" && pathname === "/api/auth/local-bootstrap") {
        const remoteAddr = req.socket?.remoteAddress || "";
        if (!LOOPBACK_ADDRS.has(remoteAddr)) {
          sendJson(res, 403, { ok: false, error: "loopback_only" });
          return;
        }
        const body = await readJsonBody(req);
        if (!safeTokenEquals(String(body.token || ""), daemonToken)) {
          sendJson(res, 401, { ok: false, error: "unauthorized" });
          return;
        }
        const sid = crypto.randomBytes(24).toString("base64url");
        sessionCookies.set(sid, Date.now() + 24 * 60 * 60 * 1000);
        sendJson(res, 200, { ok: true, authenticated: true }, {
          "Set-Cookie": `jarvis_sid=${sid}; HttpOnly; SameSite=Strict; Path=/`
        });
        return;
      }

      if (method === "POST" && pathname === "/api/auth/pair") {
        const body = await readJsonBody(req);
        const remoteIp = req.socket?.remoteAddress || "";
        const resPair = authStore.redeemPairCode(body.code, {
          clientIp: remoteIp,
          deviceControlAllowed: Boolean(body.deviceControlAllowed)
        });
        sendJson(res, resPair.status, resPair);
        return;
      }

      const authCtx = authenticate(req);
      if (!authCtx.ok) {
        sendJson(res, 401, { ok: false, error: "unauthorized" });
        return;
      }

      // ---- Pairing Admin (Local only) ----
      if (method === "POST" && pathname === "/api/auth/pair-code") {
        if (authCtx.kind === "remote_bearer") {
          sendJson(res, 403, { ok: false, error: "local_auth_required" });
          return;
        }
        sendJson(res, 200, { ok: true, ...authStore.issuePairCode() });
        return;
      }

      if (method === "POST" && pathname === "/api/auth/pair-revoke") {
        if (authCtx.kind === "remote_bearer") {
          sendJson(res, 403, { ok: false, error: "local_auth_required" });
          return;
        }
        sendJson(res, 200, authStore.revokeAllRemoteTokens());
        return;
      }

      // ---- System & Events ----
      if (method === "GET" && pathname === "/api/system/status") {
        const bridgeHealth = await bridgeClient.probeHealth(1500);
        const worldFacts = bridgeHealth.reachable
          ? await syncWorldFactsFromBridge({ maxAgeMs: 10_000 })
          : stateEngine.getSnapshot().worldFacts;
        const settings = settingsStore.loadRaw();
        sendJson(res, 200, {
          ok: true,
          version: VERSION,
          pid: process.pid,
          nodeVersion: process.version,
          uptimeMs: Date.now() - startedAt,
          memoryUsage: process.memoryUsage(),
          sseClients: bus.clientCount,
          latestEventId: bus.latestEventId,
          bridgeUrl,
          bridgeReachable: bridgeHealth.reachable,
          activeEngine: settings.engine,
          schedulerPendingCount: scheduler.listTasks({ includeCompleted: false }).length,
          worldFacts,
          takeover: latestTakeoverSnapshot,
          migration: migrationResult,
          recentLogs: tailLogFile(logsDir, "daemon-", 12)
        });
        return;
      }

      if (method === "GET" && pathname === "/api/events") {
        const lastEventId = req.headers["last-event-id"] ?? parsedUrl.searchParams.get("lastEventId");
        const sessionId = parsedUrl.searchParams.get("sessionId");
        res.writeHead(200, {
          "Content-Type": "text/event-stream; charset=utf-8",
          "Cache-Control": "no-cache, no-transform",
          "Connection": "keep-alive",
          "X-Accel-Buffering": "no"
        });
        res.flushHeaders?.();
        bus.subscribe(res, { sessionId, lastEventId });
        return;
      }

      if (method === "POST" && pathname === "/api/debug/emit") {
        const body = await readJsonBody(req);
        const event = bus.publish(body.type || "debug", body.data ?? {}, body.sessionId ?? null);
        sendJson(res, 200, { ok: true, event });
        return;
      }

      // ---- Sessions & Chat ----
      if (method === "GET" && pathname === "/api/sessions") {
        const ws = parsedUrl.searchParams.get("workspace");
        const includeArchived = parsedUrl.searchParams.get("includeArchived") === "true";
        sendJson(res, 200, {
          ok: true,
          activeSessionId: sessionWorkspace.getActiveSessionId(),
          sessions: sessionWorkspace.listSessions({ workspace: ws, includeArchived })
        });
        return;
      }

      if (method === "POST" && pathname === "/api/sessions") {
        const body = await readJsonBody(req);
        const created = sessionWorkspace.createSession(body);
        const activeId = sessionWorkspace.getActiveSessionId();
        if (body.activate && activeId === created.id) {
          bus.publish("active_session_changed", { sessionId: activeId }, activeId);
        }
        sendJson(res, 201, { ok: true, activeSessionId: activeId, session: created });
        return;
      }

      if (pathname === "/api/sessions/active") {
        if (method === "GET") {
          const activeId = sessionWorkspace.getActiveSessionId();
          sendJson(res, 200, {
            ok: true,
            activeSessionId: activeId,
            running: Boolean(activeId && agentLoop.isRunning?.(activeId)),
            session: activeId ? sessionWorkspace.getSession(activeId) : null
          });
          return;
        }
        if (method === "PUT") {
          const body = await readJsonBody(req);
          const activeId = sessionWorkspace.setActiveSessionId(String(body.sessionId || "").trim());
          bus.publish("active_session_changed", { sessionId: activeId }, activeId);
          sendJson(res, 200, { ok: true, activeSessionId: activeId });
          return;
        }
      }

      const sessMatch = /^\/api\/sessions\/([^/]+)(?:\/(messages|chat|abort|compact))?$/.exec(pathname);
      if (sessMatch) {
        const sid = decodeSeg(sessMatch[1]);
        const sub = sessMatch[2] || "";

        if (!sub && method === "GET") {
          sendJson(res, 200, { ok: true, session: sessionWorkspace.getSession(sid) });
          return;
        }
        if (!sub && method === "PATCH") {
          const body = await readJsonBody(req);
          const updated = sessionWorkspace.updateSession(sid, body);
          sendJson(res, 200, { ok: true, session: updated });
          return;
        }
        if (!sub && method === "DELETE") {
          agentLoop.abortRun(sid);
          const del = sessionWorkspace.deleteSession(sid);
          if (del.activeSessionId) {
            bus.publish("active_session_changed", { sessionId: del.activeSessionId }, del.activeSessionId);
          }
          sendJson(res, 200, del);
          return;
        }
        if (sub === "messages" && method === "GET") {
          const sess = sessionWorkspace.getSession(sid);
          const limit = Math.max(1, Math.min(200, Number(parsedUrl.searchParams.get("limit")) || 50));
          const beforeTs = Number(parsedUrl.searchParams.get("before")) || Infinity;
          const filtered = sess.messages.filter((m) => (m.createdAt || 0) < beforeTs);
          sendJson(res, 200, {
            ok: true,
            sessionId: sid,
            running: Boolean(agentLoop.isRunning?.(sid)),
            rollingSummary: sess.rollingSummary || "",
            messages: filtered.slice(-limit)
          });
          return;
        }
        if (sub === "messages" && method === "POST") {
          const body = await readJsonBody(req);
          const role = String(body.role || "").trim().toLowerCase();
          const content = String(body.content || "").trim();
          if ((role !== "user" && role !== "assistant") || !content) {
            sendJson(res, 400, { ok: false, error: "valid_role_and_content_required" });
            return;
          }
          const entry = sessionWorkspace.appendMessage(sid, {
            role,
            content,
            source: String(body.source || "popup").trim() || "popup",
            status: "done"
          });
          bus.publish(entry.role === "user" ? "user_message" : "message_done", { message: entry }, sid);
          sendJson(res, 201, { ok: true, message: entry });
          return;
        }
        if (sub === "chat" && method === "POST") {
          const body = await readJsonBody(req);
          const started = agentLoop.startRun({
            sessionId: sid,
            text: body.text ?? body.prompt,
            source: body.source || (authCtx.kind === "remote_bearer" ? "web" : "app"),
            modelOverride: body.modelOverride || null,
            engineOverride: body.engineOverride || null,
            mode: body.mode || "auto"
          });
          sendJson(res, 202, started);
          return;
        }
        if (sub === "abort" && method === "POST") {
          sendJson(res, 200, { ok: true, ...agentLoop.abortRun(sid) });
          return;
        }
        if (sub === "compact" && method === "POST") {
          const out = await agentLoop.compactSession(sid);
          sendJson(res, 200, { ok: true, ...out });
          return;
        }
      }

      // ---- Workspaces & Safe File Tree ----
      if (method === "GET" && pathname === "/api/workspaces") {
        const includeArchived = parsedUrl.searchParams.get("includeArchived") === "true";
        const workspaces = sessionWorkspace.loadWorkspaces().filter((w) => includeArchived || !w.archived);
        sendJson(res, 200, { ok: true, workspaces });
        return;
      }

      if (method === "POST" && pathname === "/api/workspaces") {
        const body = await readJsonBody(req);
        const ws = sessionWorkspace.upsertWorkspace(body);
        bus.publish("workspace_updated", { workspace: ws, action: "upsert" }, null);
        sendJson(res, 201, { ok: true, workspace: ws });
        return;
      }

      const wsFilesMatch = /^\/api\/workspaces\/([^/]+)\/files(?:\/(.*))?$/.exec(pathname);
      if (wsFilesMatch) {
        const wsKey = decodeSeg(wsFilesMatch[1]);
        const wsObj = sessionWorkspace.findWorkspace(wsKey) || { name: wsKey };
        const relPath = decodeSeg(wsFilesMatch[2] || "");

        if (!relPath && method === "GET") {
          sendJson(res, 200, { ok: true, workspace: wsObj.name, files: sessionWorkspace.listWorkspaceFiles(wsObj.name) });
          return;
        }
        if (relPath && method === "GET") {
          sendJson(res, 200, { ok: true, ...sessionWorkspace.readWorkspaceFile(wsObj.name, relPath) });
          return;
        }
        if (relPath && method === "PUT") {
          const body = await readJsonBody(req);
          const info = sessionWorkspace.writeWorkspaceFile(wsObj.name, relPath, body.content, { append: Boolean(body.append) });
          sendJson(res, 200, { ok: true, ...info });
          return;
        }
        if (relPath && method === "DELETE") {
          sendJson(res, 200, sessionWorkspace.deleteWorkspaceFile(wsObj.name, relPath));
          return;
        }
      }

      const wsItemMatch = /^\/api\/workspaces\/([^/]+)$/.exec(pathname);
      if (wsItemMatch) {
        const wsKey = decodeSeg(wsItemMatch[1]);
        if (method === "PATCH") {
          const body = await readJsonBody(req);
          const ws = sessionWorkspace.upsertWorkspace({ ...body, name: wsKey });
          bus.publish("workspace_updated", { workspace: ws, action: "update" }, null);
          sendJson(res, 200, { ok: true, workspace: ws });
          return;
        }
        if (method === "DELETE") {
          const wsObj = sessionWorkspace.findWorkspace(wsKey);
          const out = sessionWorkspace.deleteWorkspace(wsObj?.name || wsKey);
          bus.publish("workspace_updated", { name: wsObj?.name || wsKey, action: "delete" }, null);
          sendJson(res, 200, out);
          return;
        }
      }

      // ---- Persona, State, Checkpoints, Memories ----
      if (method === "GET" && pathname === "/api/persona/core") {
        sendJson(res, 200, { ok: true, core: personaEngine.getActiveCore() });
        return;
      }
      if (method === "GET" && pathname === "/api/persona/core/versions") {
        sendJson(res, 200, { ok: true, versions: personaEngine.listVersions() });
        return;
      }
      if (method === "POST" && pathname === "/api/persona/core/evolve") {
        const body = await readJsonBody(req);
        const core = personaEngine.evolveCore(body);
        bus.publish("state_updated", { kind: "persona_core", version: core.version }, null);
        sendJson(res, 200, { ok: true, core });
        return;
      }
      if (method === "POST" && pathname === "/api/persona/core/rollback") {
        const body = await readJsonBody(req);
        const core = personaEngine.rollbackCore(body.version, body.reason);
        bus.publish("state_updated", { kind: "persona_core_rollback", version: core.version }, null);
        sendJson(res, 200, { ok: true, core });
        return;
      }
      if (method === "GET" && pathname === "/api/persona/policy") {
        sendJson(res, 200, { ok: true, policy: personaEngine.getPolicy() });
        return;
      }
      if (method === "PUT" && pathname === "/api/persona/policy") {
        const body = await readJsonBody(req);
        sendJson(res, 200, { ok: true, policy: personaEngine.updatePolicy(body) });
        return;
      }
      if (method === "GET" && pathname === "/api/persona/worldbook") {
        sendJson(res, 200, { ok: true, worldBook: personaEngine.getWorldBook() });
        return;
      }
      if (method === "PUT" && pathname === "/api/persona/worldbook") {
        const body = await readJsonBody(req);
        sendJson(res, 200, { ok: true, worldBook: personaEngine.setWorldBook(body.worldBook ?? body.content ?? "") });
        return;
      }
      if (method === "GET" && pathname === "/api/persona/checkpoints") {
        sendJson(res, 200, { ok: true, checkpoints: integrityMonitor.listCheckpoints() });
        return;
      }
      if (method === "POST" && pathname === "/api/persona/checkpoints") {
        const body = await readJsonBody(req);
        const cp = integrityMonitor.createCheckpoint({ reason: body.reason || "manual", personaEngine, stateEngine });
        sendJson(res, 201, { ok: true, checkpoint: cp });
        return;
      }
      const cpRestoreMatch = /^\/api\/persona\/checkpoints\/([^/]+)\/restore$/.exec(pathname);
      if (cpRestoreMatch && method === "POST") {
        const restored = integrityMonitor.restoreCheckpoint(decodeSeg(cpRestoreMatch[1]), stateEngine);
        sendJson(res, 200, { ok: true, state: restored });
        return;
      }

      if (method === "GET" && pathname === "/api/state") {
        await syncWorldFactsFromBridge({ maxAgeMs: 10_000 });
        sendJson(res, 200, { ok: true, ...stateEngine.getSnapshot() });
        return;
      }
      if (method === "PATCH" && pathname === "/api/state") {
        const body = await readJsonBody(req);
        const snap = stateEngine.updateState(body);
        bus.publish("state_updated", { kind: "character_state", snapshot: snap }, null);
        sendJson(res, 200, { ok: true, ...snap });
        return;
      }

      if (method === "GET" && pathname === "/api/memories") {
        const workspace = parsedUrl.searchParams.get("workspace") || "*";
        const type = parsedUrl.searchParams.get("type") || null;
        const includeSuperseded = parsedUrl.searchParams.get("includeSuperseded") === "true";
        const query = parsedUrl.searchParams.get("query") || "";
        const limit = Number(parsedUrl.searchParams.get("limit")) || 100;
        sendJson(res, 200, { ok: true, memories: memoryEngine.list({ workspace, type, includeSuperseded, query, limit }) });
        return;
      }
      if (method === "POST" && pathname === "/api/memories") {
        const body = await readJsonBody(req);
        const card = memoryEngine.remember(body);
        bus.publish("memory_updated", { memory: card, action: "remember" }, null);
        sendJson(res, 201, { ok: true, memory: card });
        return;
      }
      const memMatch = /^\/api\/memories\/([^/]+)$/.exec(pathname);
      if (memMatch) {
        const mid = decodeSeg(memMatch[1]);
        if (method === "PATCH") {
          const body = await readJsonBody(req);
          const updated = memoryEngine.update(mid, body);
          if (!updated) {
            sendJson(res, 404, { ok: false, error: "memory_not_found" });
            return;
          }
          bus.publish("memory_updated", { memory: updated, action: "update" }, null);
          sendJson(res, 200, { ok: true, memory: updated });
          return;
        }
        if (method === "DELETE") {
          const ok = memoryEngine.forget(mid);
          if (ok) bus.publish("memory_updated", { id: mid, action: "forget" }, null);
          sendJson(res, 200, { ok });
          return;
        }
      }

      // ---- Scheduler ----
      if (method === "GET" && pathname === "/api/scheduler/tasks") {
        const includeCompleted = parsedUrl.searchParams.get("includeCompleted") === "true";
        sendJson(res, 200, { ok: true, tasks: scheduler.listTasks({ includeCompleted }) });
        return;
      }
      if (method === "POST" && pathname === "/api/scheduler/tasks") {
        const body = await readJsonBody(req);
        const task = await scheduler.scheduleTask(body);
        sendJson(res, 201, { ok: true, task });
        return;
      }
      const schMatch = /^\/api\/scheduler\/tasks\/([^/]+)$/.exec(pathname);
      if (schMatch && method === "DELETE") {
        const cancelled = await scheduler.cancelTask(decodeSeg(schMatch[1]));
        if (!cancelled) {
          sendJson(res, 404, { ok: false, error: "task_not_found" });
          return;
        }
        sendJson(res, 200, { ok: true, task: cancelled });
        return;
      }

      // ---- Settings ----
      if (method === "GET" && pathname === "/api/settings") {
        sendJson(res, 200, { ok: true, settings: settingsStore.getSettings() });
        return;
      }
      if (method === "PUT" && pathname === "/api/settings") {
        const body = await readJsonBody(req);
        const updated = settingsStore.updateSettings(body);
        const gatewaySyncKeys = [
          "modelBaseUrl",
          "modelName",
          "modelApiKey",
          "deepThinkingEnabled",
          "deepThinkingModel",
          "visionBaseUrl",
          "visionModel",
          "visionApiKey",
          "engine"
        ];
        const touchedGateway = gatewaySyncKeys.some((k) =>
          Object.prototype.hasOwnProperty.call(body || {}, k)
        );
        if (touchedGateway && bridgeClient && typeof bridgeClient.call === "function") {
          bridgeClient
            .call("gateway.sync", { ensureRunning: updated.engine === "openclaw" }, { timeoutMs: 30_000 })
            .catch(() => {});
        }
        sendJson(res, 200, { ok: true, settings: updated });
        return;
      }

      if (method === "POST" && pathname === "/api/models/discover") {
        const body = await readJsonBody(req);
        const curSettings = settingsStore.loadRaw();
        const secrets = authStore.getSecrets();
        let baseUrl = String(body.baseUrl || curSettings.modelBaseUrl || "").trim()
          .replace(/\/+$/, "")
          .replace(/\/chat\/completions$/i, "")
          .replace(/\/+$/, "");
        const apiKey = String(body.apiKey || secrets.modelApiKey || "").trim();
        if (!baseUrl) {
          sendJson(res, 400, { ok: false, error: "请先填写接口地址 (Base URL)" });
          return;
        }
        const candidateEndpoints = [`${baseUrl}/models`];
        if (!/\/v\d+$/i.test(baseUrl)) {
          candidateEndpoints.push(`${baseUrl}/v1/models`);
        }
        const headers = { Accept: "application/json" };
        if (apiKey) headers.Authorization = `Bearer ${apiKey}`;
        let lastErr = "";
        for (const endpoint of candidateEndpoints) {
          try {
            const resp = await fetch(endpoint, {
              method: "GET",
              headers,
              signal: AbortSignal.timeout(10_000)
            });
            if (resp.status === 404 && candidateEndpoints.length > 1 && endpoint === candidateEndpoints[0]) {
              lastErr = `HTTP 404 (${endpoint})`;
              continue;
            }
            if (!resp.ok) {
              const txt = await resp.text().catch(() => "");
              lastErr = `接口返回 HTTP ${resp.status}${txt ? `：${txt.slice(0, 120)}` : ""}`;
              break;
            }
            const json = await resp.json();
            const rawList = Array.isArray(json)
              ? json
              : Array.isArray(json?.data)
                ? json.data
                : Array.isArray(json?.models)
                  ? json.models
                  : [];
            const seen = new Set();
            const models = [];
            for (const item of rawList) {
              const id = String(typeof item === "string" ? item : (item?.id || item?.name || "")).trim();
              if (!id || seen.has(id)) continue;
              seen.add(id);
              models.push({
                id,
                ownedBy: typeof item === "object" && item ? String(item.owned_by || item.ownedBy || item.provider || "") : ""
              });
            }
            models.sort((a, b) => a.id.localeCompare(b.id));
            sendJson(res, 200, { ok: true, endpoint, models });
            return;
          } catch (err) {
            lastErr = err?.name === "TimeoutError"
              ? "请求超时（10s），请检查接口地址与网络"
              : `连接失败：${err?.message || "unknown_error"}`;
          }
        }
        sendJson(res, 502, { ok: false, error: lastErr || "未能获取到可用模型列表" });
        return;
      }

      // ---- Voice (STT / TTS / Offline Model) ----
      if (method === "GET" && pathname === "/api/voice/status") {
        sendJson(res, 200, { ok: true, ...voiceService.getStatusSummary() });
        return;
      }

      if (method === "POST" && pathname === "/api/voice/transcribe") {
        const ctype = String(req.headers["content-type"] || "").toLowerCase();
        const providerQ = parsedUrl.searchParams.get("provider") || "";
        const langQ = parsedUrl.searchParams.get("language") || "";
        let audioBuffer;
        let mimeType = "audio/wav";
        let filename = "voice.wav";
        let language = langQ;
        let provider = providerQ;

        if (ctype.includes("application/json")) {
          const body = await readJsonBody(req, MAX_VOICE_BODY_BYTES);
          const b64 = String(body.audioBase64 || "").trim();
          audioBuffer = b64 ? Buffer.from(b64, "base64") : Buffer.alloc(0);
          mimeType = String(body.mimeType || mimeType);
          filename = String(body.filename || filename);
          language = String(body.language || language);
          provider = String(body.provider || provider);
        } else {
          audioBuffer = await readRawBody(req, MAX_VOICE_BODY_BYTES);
          if (ctype) mimeType = ctype.split(";")[0].trim();
        }

        const out = await voiceService.transcribeAudio({ audioBuffer, mimeType, filename, language, provider });
        sendJson(res, 200, out);
        return;
      }

      if (method === "POST" && pathname === "/api/voice/speak") {
        const body = await readJsonBody(req);
        const result = await voiceService.synthesizeSpeech({
          text: body.text,
          voice: body.voice,
          rate: body.rate,
          pitch: body.pitch,
          provider: body.provider
        });
        const accept = String(req.headers.accept || "").toLowerCase();
        if (!result.useNativeTts && (body.raw === true || parsedUrl.searchParams.get("raw") === "1" || accept.includes("audio/"))) {
          res.writeHead(200, {
            "Content-Type": result.mimeType || "audio/mpeg",
            "Content-Length": result.audioBuffer.length,
            "Cache-Control": "no-store",
            "X-Voice-Provider": result.provider,
            "X-Voice-Name": result.voice
          });
          res.end(result.audioBuffer);
          return;
        }
        sendJson(res, 200, {
          ok: true,
          provider: result.provider,
          voice: result.voice,
          mimeType: result.mimeType,
          bytes: result.bytes,
          text: result.text,
          useNativeTts: Boolean(result.useNativeTts),
          cached: Boolean(result.cached),
          audioBase64: result.audioBuffer?.length ? result.audioBuffer.toString("base64") : ""
        });
        return;
      }

      if (method === "POST" && pathname === "/api/voice/offline-model/install") {
        const offlineAsr = voiceService.installOfflineAsr();
        sendJson(res, offlineAsr.ready ? 200 : 202, { ok: true, offlineAsr });
        return;
      }

      if (method === "DELETE" && pathname === "/api/voice/offline-model") {
        const offlineAsr = voiceService.removeOfflineAsr();
        sendJson(res, 200, { ok: true, offlineAsr });
        return;
      }

      // ---- Internal Android Callbacks ----
      if (method === "POST" && pathname === "/internal/local-tool") {
        if (authCtx.kind === "remote_bearer") {
          sendJson(res, 403, { ok: false, error: "local_auth_required" });
          return;
        }
        const body = await readJsonBody(req);
        const sid = String(body.sessionId || "").trim() || sessionWorkspace.getActiveSessionId();
        const session = sessionWorkspace.getSession(sid);
        const result = await agentLoop.executeLocalTool(String(body.tool || ""), body.args || {}, session);
        sendJson(res, 200, result);
        return;
      }

      if (method === "POST" && pathname === "/internal/device-event") {
        const body = await readJsonBody(req);
        const worldFacts = stateEngine.recordDeviceEvent(body);
        bus.publish("device_event", body, null);
        sendJson(res, 200, { ok: true, worldFacts });
        return;
      }

      if (method === "POST" && pathname === "/internal/takeover-decide") {
        const body = await readJsonBody(req, 2 * 1024 * 1024);
        const decision = await agentLoop.decideTakeover({
          appName: body.appName || "",
          packageName: body.packageName || "",
          targetChat: body.targetChat || "",
          goal: body.goal || "",
          isChatPage: body.isChatPage !== false,
          contextBlock: body.contextBlock || "",
          imageDataUrl: body.imageDataUrl || "",
          imageOcrText: body.imageOcrText || ""
        });
        sendJson(res, 200, { ok: true, decision });
        return;
      }

      if (method === "POST" && pathname === "/internal/chat-guard-act") {
        if (authCtx.kind === "remote_bearer") {
          sendJson(res, 403, { ok: false, error: "local_auth_required" });
          return;
        }
        const body = await readJsonBody(req, 2 * 1024 * 1024);
        const result = await agentLoop.runChatGuardAgent({
          appName: body.appName || "",
          packageName: body.packageName || "",
          targetChat: body.targetChat || "",
          uin: body.uin || "",
          incomingText: body.incomingText || "",
          persona: body.persona || "",
          goal: body.goal || "",
          historyLines: Array.isArray(body.historyLines) ? body.historyLines : [],
          maxRounds: Number(body.maxRounds) || 10,
          timeoutMs: Number(body.timeoutMs) || 45_000
        });
        sendJson(res, 200, { ok: true, ...result });
        return;
      }

      if (method === "POST" && pathname === "/internal/scheduler-tick") {
        const resTick = await scheduler.tick(Date.now());
        await triggerDueTasks(resTick.dueTasks);
        sendJson(res, 200, { ok: true, triggeredCount: resTick.dueTasks.length, nextDueAtMs: resTick.nextDueAtMs });
        return;
      }

      if (method === "POST" && (pathname === "/internal/web-search" || pathname === "/api/search")) {
        const body = await readJsonBody(req);
        const cfg = settingsStore.loadRaw();
        const secrets = authStore.getSecrets();
        const result = await executeWebSearch({
          query: body.query || body.q || "",
          provider: body.provider || cfg.searchProvider || "auto",
          baseUrl: cfg.searchBaseUrl || "",
          apiKey: secrets.searchApiKey || "",
          engine: body.engine || cfg.searchEngine || "bing",
          count: body.count ?? 6
        });
        sendJson(res, 200, result);
        return;
      }

      if (method === "GET" && pathname === "/api/model-profiles") {
        sendJson(res, 200, { ok: true, profiles: settingsStore.listModelProfiles() });
        return;
      }

      if (method === "PUT" && pathname === "/api/model-profiles/fallback-order") {
        const body = await readJsonBody(req);
        const result = settingsStore.setFallbackOrder(body.profileIds || []);
        sendJson(res, 200, { ok: true, ...result });
        return;
      }

      if (method === "POST" && pathname === "/api/model-profiles") {
        const body = await readJsonBody(req);
        const result = settingsStore.upsertModelProfile(body);
        if (result.profile?.isActive && bridgeClient && typeof bridgeClient.call === "function") {
          bridgeClient
            .call("gateway.sync", { ensureRunning: result.settings.engine === "openclaw" }, { timeoutMs: 30_000 })
            .catch(() => {});
        }
        sendJson(res, 200, { ok: true, ...result });
        return;
      }

      const mpActMatch = /^\/api\/model-profiles\/([^/]+)\/activate$/.exec(pathname);
      if (mpActMatch && method === "POST") {
        const result = settingsStore.activateModelProfile(decodeSeg(mpActMatch[1]));
        if (!result) {
          sendJson(res, 404, { ok: false, error: "profile_not_found" });
          return;
        }
        if (bridgeClient && typeof bridgeClient.call === "function") {
          bridgeClient
            .call("gateway.sync", { ensureRunning: result.settings.engine === "openclaw" }, { timeoutMs: 30_000 })
            .catch(() => {});
        }
        sendJson(res, 200, { ok: true, ...result });
        return;
      }

      const mpFbMatch = /^\/api\/model-profiles\/([^/]+)\/fallback$/.exec(pathname);
      if (mpFbMatch && method === "POST") {
        const body = await readJsonBody(req);
        const result = settingsStore.toggleFallbackModelProfile(decodeSeg(mpFbMatch[1]), Boolean(body.isFallback));
        if (!result) {
          sendJson(res, 404, { ok: false, error: "profile_not_found" });
          return;
        }
        sendJson(res, 200, { ok: true, ...result });
        return;
      }

      const mpDelMatch = /^\/api\/model-profiles\/([^/]+)$/.exec(pathname);
      if (mpDelMatch && method === "DELETE") {
        const ok = settingsStore.deleteModelProfile(decodeSeg(mpDelMatch[1]));
        if (!ok) {
          sendJson(res, 404, { ok: false, error: "profile_not_found" });
          return;
        }
        sendJson(res, 200, { ok: true, settings: settingsStore.getSettings() });
        return;
      }

      if (method === "GET" && pathname === "/api/skills") {
        sendJson(res, 200, { ok: true, skills: skillLearner.listSkills() });
        return;
      }

      const skillActionMatch = /^\/api\/skills\/([^/]+)\/(approve|disable)$/.exec(pathname);
      if (skillActionMatch && method === "POST") {
        const skillId = decodeSeg(skillActionMatch[1]);
        const action = skillActionMatch[2];
        const updated = action === "approve"
          ? skillLearner.approveSkill(skillId)
          : skillLearner.disableSkill(skillId, { reason: "manual" });
        if (!updated) {
          sendJson(res, 404, { ok: false, error: "skill_not_found" });
          return;
        }
        bus.publish("skill_status_changed", { skill: updated, action }, null);
        sendJson(res, 200, { ok: true, skill: updated });
        return;
      }

      const skillItemMatch = /^\/api\/skills\/([^/]+)$/.exec(pathname);
      if (skillItemMatch && method === "GET") {
        const detail = skillLearner.getSkill(decodeSeg(skillItemMatch[1]));
        if (!detail) {
          sendJson(res, 404, { ok: false, error: "skill_not_found" });
          return;
        }
        sendJson(res, 200, { ok: true, skill: detail });
        return;
      }
      if (skillItemMatch && method === "DELETE") {
        const skillId = decodeSeg(skillItemMatch[1]);
        const deleted = skillLearner.deleteSkill(skillId);
        if (!deleted) {
          sendJson(res, 404, { ok: false, error: "skill_not_found" });
          return;
        }
        bus.publish("skill_status_changed", { id: skillId, deleted: true }, null);
        sendJson(res, 200, { ok: true, deleted: true });
        return;
      }

      const capMatch = /^\/api\/capabilities\/([^/]+)$/.exec(pathname);
      if (capMatch && method === "POST") {
        if (authCtx.kind === "remote_bearer" && !authCtx.deviceControlAllowed) {
          sendJson(res, 403, { ok: false, error: "remote_device_control_disabled" });
          return;
        }
        const capName = decodeSeg(capMatch[1]);
        const body = await readJsonBody(req);
        const result = await bridgeClient.call(capName, body.arguments ?? body, { approved: Boolean(body.approved) });
        sendJson(res, 200, result);
        return;
      }

      sendJson(res, 404, { ok: false, error: "not_found" });
    } catch (err) {
      const status = Number(err?.status) || 500;
      sendJson(res, status, { ok: false, error: err?.message || "internal_error" });
    }
  });

  async function start() {
    let boundPort = port;
    await new Promise((resolve, reject) => {
      const onError = (err) => reject(err);
      server.once("error", onError);
      server.listen(port, host, () => {
        server.removeListener("error", onError);
        boundPort = server.address()?.port ?? port;
        writePidFileAtomic(pidFile, process.pid);
        resolve();
      });
    });

    // Recover missed scheduler tasks on cold start and arm native AlarmManager.
    try {
      const recovered = await scheduler.recoverMissed(Date.now());
      await scheduler.syncNativeAlarm();
      if (recovered.dueTasks.length > 0) {
        await triggerDueTasks(recovered.dueTasks);
      }
    } catch {}

    scheduler.startTimer(async (task) => {
      await triggerDueTasks([task]);
    }, options.schedulerPollMs ?? 15_000);

    initialBridgeSyncTimer = setTimeout(() => {
      syncWorldFactsFromBridge({ force: true }).catch(() => {});
    }, 2500);
    initialBridgeSyncTimer.unref?.();

    return { port: boundPort, host };
  }

  function stop() {
    return new Promise((resolve) => {
      if (initialBridgeSyncTimer) {
        clearTimeout(initialBridgeSyncTimer);
        initialBridgeSyncTimer = null;
      }
      scheduler.stopTimer();
      bus.closeAll();
      removePidFile(pidFile);
      const cleanupTemp = () => {
        if (ownsTempDataDir) {
          try { fs.rmSync(dataDir, { recursive: true, force: true }); } catch {}
        }
        resolve();
      };
      if (!server.listening) {
        cleanupTemp();
        return;
      }
      server.close(() => cleanupTemp());
    });
  }

  return {
    server,
    bus,
    dataDir,
    authStore,
    personaEngine,
    stateEngine,
    memoryEngine,
    integrityMonitor,
    sessionWorkspace,
    settingsStore,
    voiceService,
    scheduler,
    agentLoop,
    migrationResult,
    start,
    stop,
    port: () => server.address()?.port ?? port
  };
}
