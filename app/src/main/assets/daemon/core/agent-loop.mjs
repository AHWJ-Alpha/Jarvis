import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { buildCompactionMessages, buildTurnMessages, heuristicSummarize } from "./context-builder.mjs";
import { loadActiveSkillContext } from "./skill-loader.mjs";
import { extractAutoMemoryCandidate } from "./memory-engine.mjs";
import { HARDWARE_TOOL_MAP } from "./bridge-client.mjs";

const MAX_TOOL_ROUNDS = 48;

export function resolveModelTargets(settings, secrets, modelOverride = null) {
  const base = String(settings.modelBaseUrl || "").trim().replace(/\/+$/, "");
  const primaryModel = String(modelOverride || "").trim() ||
    (settings.deepThinkingEnabled && settings.deepThinkingModel ? settings.deepThinkingModel : settings.modelName);
  const key = String(secrets.modelApiKey || "").trim();
  const candidates = [];
  const seen = new Set();
  const pushCandidate = (baseUrl, model, apiKey, profileId = "") => {
    const cleanBase = String(baseUrl || "").trim().replace(/\/+$/, "");
    const cleanModel = String(model || "").trim();
    if (!cleanBase || !cleanModel) return;
    const sig = `${cleanBase}::${cleanModel}`;
    if (seen.has(sig)) return;
    seen.add(sig);
    candidates.push({
      baseUrl: cleanBase,
      model: cleanModel,
      apiKey: String(apiKey || "").trim(),
      ...(profileId ? { profileId } : {})
    });
  };

  if (base && primaryModel) {
    pushCandidate(base, primaryModel, key, settings.activeModelProfileId || "");
  }

  // Cross-provider fallback model profiles in exact user-configured fallbackProfileIds order
  const profiles = Array.isArray(settings.modelProfiles) ? settings.modelProfiles : [];
  const profileById = new Map(profiles.map((p) => [p.id, p]));
  const profileKeys = secrets?.profileApiKeys && typeof secrets.profileApiKeys === "object"
    ? secrets.profileApiKeys
    : {};
  const orderedFallbackIds = Array.isArray(settings.fallbackProfileIds) && settings.fallbackProfileIds.length > 0
    ? settings.fallbackProfileIds
    : profiles.filter((p) => p && p.isFallback).map((p) => p.id);

  for (const pid of orderedFallbackIds) {
    const p = profileById.get(pid);
    if (!p || !p.baseUrl || !p.model) continue;
    const pKey = String(profileKeys[p.id] || "").trim() || (p.baseUrl === base ? key : "");
    pushCandidate(p.baseUrl, p.model, pKey, p.id);
  }

  const chainRaw = String(settings.modelChain || "").trim();
  if (chainRaw) {
    for (const part of chainRaw.split(/[,\n;]/)) {
      const m = part.trim();
      if (m && base) {
        pushCandidate(base, m, key);
      }
    }
  }
  return candidates;
}

function resolveVisionTargets(settings, secrets) {
  const candidates = [];
  const seen = new Set();
  const pushTarget = (baseUrl, model, apiKey) => {
    const cleanBase = String(baseUrl || "").trim().replace(/\/+$/, "");
    const cleanModel = String(model || "").trim();
    if (!cleanBase || !cleanModel) return;
    const keyId = `${cleanBase}::${cleanModel}`;
    if (seen.has(keyId)) return;
    seen.add(keyId);
    candidates.push({
      baseUrl: cleanBase,
      model: cleanModel,
      apiKey: String(apiKey || "").trim()
    });
  };
  if (settings.visionModel) {
    pushTarget(
      settings.visionBaseUrl || settings.modelBaseUrl,
      settings.visionModel,
      secrets.visionApiKey || secrets.modelApiKey
    );
  }
  for (const t of resolveModelTargets(settings, secrets)) {
    pushTarget(t.baseUrl, t.model, t.apiKey);
  }
  return candidates;
}

async function* readSseJsonLines(response) {
  const decoder = new TextDecoder("utf-8");
  let buf = "";
  for await (const chunk of response.body) {
    buf += decoder.decode(chunk, { stream: true });
    while (true) {
      const nl = buf.indexOf("\n");
      if (nl < 0) break;
      const line = buf.slice(0, nl).trim();
      buf = buf.slice(nl + 1);
      if (!line.startsWith("data:")) continue;
      const payload = line.slice(5).trim();
      if (payload === "[DONE]") return;
      try {
        yield JSON.parse(payload);
      } catch {}
    }
  }
}

export function stripToolCallMarkup(text) {
  return String(text || "")
    .replace(/<tool_call>[\s\S]*?<\/tool_call>/gi, "")
    .replace(/<tool_call>[\s\S]*$/gi, "")
    .replace(/\n{3,}/g, "\n\n")
    .trim();
}

export function extractInlineToolCalls(text) {
  const raw = String(text || "");
  const calls = [];
  const regex = /<tool_call>\s*([\s\S]*?)\s*<\/tool_call>/gi;
  let match;
  let idx = 0;
  while ((match = regex.exec(raw)) !== null) {
    const body = String(match[1] || "").trim();
    if (!body) continue;
    let name = "";
    let argsObj = {};
    try {
      const parsed = JSON.parse(body);
      if (parsed && typeof parsed === "object" && typeof parsed.name === "string") {
        name = parsed.name.trim();
        const argRaw = parsed.arguments ?? parsed.args ?? parsed.parameters ?? {};
        argsObj = typeof argRaw === "string" ? JSON.parse(argRaw) : (argRaw || {});
      }
    } catch {
      const nlIdx = body.indexOf("\n");
      if (nlIdx > 0) {
        const firstLine = body.slice(0, nlIdx).trim().replace(/^[`"'*]+|[`"'*:]+$/g, "");
        const rest = body.slice(nlIdx + 1).trim();
        const s = rest.indexOf("{");
        const e = rest.lastIndexOf("}");
        if (/^[a-zA-Z0-9_.-]+$/.test(firstLine) && s >= 0 && e > s) {
          try {
            name = firstLine;
            argsObj = JSON.parse(rest.slice(s, e + 1));
          } catch {}
        }
      }
    }
    if (name) {
      calls.push({
        id: `inline_call_${idx++}_${crypto.randomBytes(3).toString("hex")}`,
        type: "function",
        function: { name, arguments: JSON.stringify(argsObj || {}) }
      });
    }
  }
  return calls;
}

export function createAgentLoop({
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
  skillLearner = null,
  gatewayUrl = "http://127.0.0.1:18789",
  gatewayTokenFile = ""
}) {
  const activeRuns = new Map(); // sessionId -> { runId, controller }

  function readGatewayToken() {
    try {
      if (gatewayTokenFile && fs.existsSync(gatewayTokenFile)) {
        return fs.readFileSync(gatewayTokenFile, "utf8").trim();
      }
    } catch {}
    return "";
  }

  async function executeLocalTool(name, args = {}, session = null) {
    const activeSess = session || sessionWorkspace.getSession(sessionWorkspace.getActiveSessionId());
    try {
      switch (name) {
      case "jarvis_companion_memory": {
        const action = String(args.action || "recall").toLowerCase();
        if (action === "remember") {
          const card = memoryEngine.remember({
            content: args.content,
            type: args.type || args.category || "fact",
            workspace: args.workspace || activeSess.workspace || "*",
            keywords: args.keywords,
            confidence: args.confidence ?? 0.9,
            importance: args.importance ?? 3,
            source: "tool"
          });
          bus.publish("memory_updated", { memory: card, action: "remember" }, activeSess.id);
          return { ok: true, card };
        }
        if (action === "list") {
          return { ok: true, cards: memoryEngine.list({ workspace: args.workspace || activeSess.workspace || "*", type: args.type || args.category || null, limit: Number(args.limit) || 100 }) };
        }
        if (action === "update") {
          const updated = memoryEngine.update(String(args.id || ""), args);
          if (updated) bus.publish("memory_updated", { memory: updated, action: "update" }, activeSess.id);
          return updated ? { ok: true, card: updated } : { ok: false, error: "memory_not_found" };
        }
        if (action === "forget") {
          const ok = memoryEngine.forget(String(args.id || ""));
          if (ok) bus.publish("memory_updated", { id: String(args.id || ""), action: "forget" }, activeSess.id);
          return { ok };
        }
        const rec = memoryEngine.recall({
          query: String(args.query || ""),
          workspace: args.workspace || activeSess.workspace || "*",
          limit: Number(args.limit) || 8
        });
        return { ok: true, cards: rec.cards };
      }
      case "jarvis_workspace": {
        const action = String(args.action || "list").toLowerCase();
        if (action === "list" || action === "status") {
          return {
            ok: true,
            activeSessionId: activeSess.id,
            activeWorkspace: activeSess.workspace,
            workspaces: sessionWorkspace.loadWorkspaces()
          };
        }
        if (action === "upsert" || action === "create" || action === "update") {
          const baseName = String(args.name || activeSess.workspace || sessionWorkspace.DEFAULT_WORKSPACE).trim();
          const newName = String(args.newName || "").trim();
          const targetName = newName && newName !== baseName ? newName : baseName;
          const ws = sessionWorkspace.upsertWorkspace({ ...args, name: targetName, createdByAi: true });
          if (newName && newName !== baseName && baseName !== sessionWorkspace.DEFAULT_WORKSPACE) {
            for (const s of sessionWorkspace.listSessions({ includeArchived: true })) {
              if (s.workspace === baseName) {
                sessionWorkspace.updateSession(s.id, { workspace: newName });
              }
            }
            try { sessionWorkspace.deleteWorkspace(baseName); } catch {}
          }
          if (args.initialNoteTitle && args.initialNoteContent !== undefined) {
            const safeNoteName = String(args.initialNoteTitle).replace(/[^A-Za-z0-9._\-\u4e00-\u9fff]/g, "_") + ".md";
            sessionWorkspace.writeWorkspaceFile(ws.name, safeNoteName, String(args.initialNoteContent));
          }
          if (args.switchTo) {
            sessionWorkspace.updateSession(activeSess.id, { workspace: ws.name });
          }
          bus.publish("workspace_updated", { workspace: ws, action }, activeSess.id);
          return { ok: true, workspace: ws };
        }
        if (action === "archive" || action === "unarchive") {
          const ws = sessionWorkspace.upsertWorkspace({
            name: args.name || args.workspace || activeSess.workspace,
            archived: action === "archive"
          });
          bus.publish("workspace_updated", { workspace: ws, action }, activeSess.id);
          return { ok: true, workspace: ws };
        }
        if (action === "delete") {
          const delRes = sessionWorkspace.deleteWorkspace(args.name || args.workspace);
          bus.publish("workspace_updated", { name: args.name || args.workspace, action }, activeSess.id);
          return delRes;
        }
        if (action === "switch" || action === "move_conversation") {
          const targetWs = String(args.targetWorkspace || args.workspace || args.name || "").trim();
          if (!targetWs) return { ok: false, error: "target_workspace_required" };
          if (args.createIfMissing !== false) sessionWorkspace.getOrCreateWorkspace(targetWs);
          const convId = String(args.conversationId || activeSess.id);
          const updatedSess = sessionWorkspace.updateSession(convId, { workspace: targetWs });
          if (action === "switch") {
            sessionWorkspace.setActiveSessionId(updatedSess.id);
            bus.publish("active_session_changed", { activeSessionId: updatedSess.id, workspace: targetWs }, updatedSess.id);
          }
          bus.publish("workspace_updated", { workspace: targetWs, action, sessionId: updatedSess.id }, updatedSess.id);
          return { ok: true, session: { id: updatedSess.id, title: updatedSess.title, workspace: updatedSess.workspace } };
        }
        if (action === "rename_conversation") {
          const convId = String(args.conversationId || activeSess.id);
          const title = String(args.title || args.newName || "").trim();
          if (!title) return { ok: false, error: "title_required" };
          const updatedSess = sessionWorkspace.updateSession(convId, { title });
          bus.publish("workspace_updated", { action, sessionId: updatedSess.id, title: updatedSess.title }, updatedSess.id);
          return { ok: true, session: { id: updatedSess.id, title: updatedSess.title, workspace: updatedSess.workspace } };
        }
        if (action === "archive_conversation" || action === "unarchive_conversation") {
          const convId = String(args.conversationId || activeSess.id);
          const updatedSess = sessionWorkspace.updateSession(convId, { archived: action === "archive_conversation" });
          bus.publish("workspace_updated", { action, sessionId: updatedSess.id }, updatedSess.id);
          return { ok: true, session: { id: updatedSess.id, archivedAt: updatedSess.archivedAt } };
        }
        if (action === "delete_conversation") {
          const convId = String(args.conversationId || activeSess.id);
          const del = sessionWorkspace.deleteSession(convId);
          bus.publish("workspace_updated", { action, sessionId: convId }, null);
          return del;
        }
        const resolveFilePath = () => {
          const direct = args.path ?? args.filePath ?? args.filename ?? args.fileName ?? args.file ?? "";
          if (String(direct || "").trim()) return String(direct).trim();
          if (args.workspace || args.room) return String(args.name || args.title || "").trim();
          return String(args.title || "").trim();
        };
        const resolveFileWorkspace = (relPath) => {
          const explicit = String(args.workspace || args.room || "").trim();
          if (explicit) return explicit;
          const candName = String(args.name || "").trim();
          if (candName && candName !== relPath) return candName;
          return activeSess.workspace;
        };
        if (action === "list_files") {
          const wsName = String(args.workspace || args.room || args.name || activeSess.workspace || "").trim() || activeSess.workspace;
          return { ok: true, files: sessionWorkspace.listWorkspaceFiles(wsName) };
        }
        if (action === "read_file" || action === "write_file" || action === "delete_file") {
          const relPath = resolveFilePath();
          const wsName = resolveFileWorkspace(relPath);
          if (!relPath) {
            return { ok: false, error: "path_required", hint: "请提供 path 参数（相对文件名，如 notes/diary.md）及可选的 workspace（房间名）" };
          }
          try {
            if (action === "read_file") {
              return { ok: true, ...sessionWorkspace.readWorkspaceFile(wsName, relPath) };
            }
            if (action === "write_file") {
              const out = { ok: true, ...sessionWorkspace.writeWorkspaceFile(wsName, relPath, args.content, { append: Boolean(args.append) }) };
              bus.publish("workspace_updated", { action, workspace: wsName, path: relPath }, activeSess.id);
              return out;
            }
            const out = sessionWorkspace.deleteWorkspaceFile(wsName, relPath);
            if (out?.ok) bus.publish("workspace_updated", { action, workspace: wsName, path: relPath }, activeSess.id);
            return out;
          } catch (err) {
            return { ok: false, error: err?.message || "workspace_file_error" };
          }
        }
        return { ok: false, error: `unknown_workspace_action: ${action}` };
      }
      case "jarvis_persona_policy": {
        const action = String(args.action || "get").toLowerCase();
        if (action === "get") {
          return {
            ok: true,
            core: personaEngine.getActiveCore(),
            policy: personaEngine.getPolicy(),
            state: stateEngine.getSnapshot()
          };
        }
        if (action === "update_policy") {
          const policy = personaEngine.updatePolicy(args.patch || args);
          bus.publish("state_updated", { kind: "persona_policy", policy }, null);
          return { ok: true, policy };
        }
        if (action === "update_state") {
          const snapshot = stateEngine.updateState(args.patch || args);
          bus.publish("state_updated", { kind: "character_state", snapshot }, null);
          return { ok: true, state: snapshot };
        }
        if (action === "update_mood") {
          stateEngine.updateMoodDelta(args.mood || args.patch || args, args.reason || "tool");
          const snapshot = stateEngine.getSnapshot();
          bus.publish("state_updated", { kind: "character_state", snapshot }, null);
          return { ok: true, state: snapshot };
        }
        if (action === "update_relationship") {
          const rel = stateEngine.updateRelationship(args.relationship || args.patch || args);
          const snapshot = stateEngine.getSnapshot();
          bus.publish("state_updated", { kind: "character_state", snapshot }, null);
          return { ok: true, relationship: rel, state: snapshot };
        }
        return { ok: false, error: "L0核心人格受只读保护，普通工具不可改写核心人格" };
      }
      case "jarvis_scheduler": {
        const action = String(args.action || "list").toLowerCase();
        if (action === "schedule") {
          const task = await scheduler.scheduleTask({
            title: args.title,
            instruction: args.instruction,
            sessionId: args.sessionId || session.id,
            dueAt: args.dueAt,
            delayMs: args.delayMs ?? (args.delaySeconds ? Number(args.delaySeconds) * 1000 : 60_000),
            repeatMs: args.repeatMs || 0,
            policy: args.policy || "run_once_if_missed"
          });
          return { ok: true, task };
        }
        if (action === "cancel") {
          return { ok: true, task: await scheduler.cancelTask(String(args.id || "")) };
        }
        return { ok: true, tasks: scheduler.listTasks() };
      }
      default:
        return { ok: false, error: `unknown_local_tool: ${name}` };
      }
    } catch (err) {
      return { ok: false, error: err?.message || "local_tool_error" };
    }
  }

  async function callOpenAiStream(target, messages, tools, signal, { onToken, onThinking, reasoningEffort = "off" }) {
    const body = {
      model: target.model,
      messages,
      stream: true
    };
    if (tools && tools.length > 0) body.tools = tools;
    if (reasoningEffort && reasoningEffort !== "off") body.reasoning_effort = reasoningEffort;

    const headers = { "Content-Type": "application/json" };
    if (target.apiKey) headers.Authorization = `Bearer ${target.apiKey}`;

    const endpoint = `${target.baseUrl.replace(/\/+$/, "")}/chat/completions`;
    const res = await fetch(endpoint, {
      method: "POST",
      headers,
      body: JSON.stringify(body),
      signal
    });
    if (!res.ok) {
      const errText = await res.text().catch(() => "");
      throw Object.assign(new Error(`model_http_${res.status}: ${errText.slice(0, 200)}`), { status: res.status });
    }

    const contentType = String(res.headers.get("content-type") || "");
    if (!contentType.includes("text/event-stream")) {
      const json = await res.json();
      const msg = json?.choices?.[0]?.message || {};
      const text = String(msg.content || "");
      const reasoning = String(msg.reasoning_content || "");
      if (reasoning) onThinking?.(reasoning);
      if (text) onToken?.(text);
      return {
        content: text,
        thinking: reasoning,
        toolCalls: Array.isArray(msg.tool_calls) ? msg.tool_calls : []
      };
    }

    let content = "";
    let thinking = "";
    const toolMap = new Map();

    for await (const evt of readSseJsonLines(res)) {
      const delta = evt?.choices?.[0]?.delta;
      if (!delta) continue;
      if (delta.reasoning_content) {
        thinking += delta.reasoning_content;
        onThinking?.(delta.reasoning_content);
      }
      if (delta.content) {
        content += delta.content;
        onToken?.(delta.content);
      }
      if (Array.isArray(delta.tool_calls)) {
        for (const tc of delta.tool_calls) {
          const idx = tc.index ?? 0;
          const prev = toolMap.get(idx) || {
            id: tc.id || `call_${idx}_${crypto.randomBytes(3).toString("hex")}`,
            type: "function",
            function: { name: "", arguments: "" }
          };
          if (tc.id) prev.id = tc.id;
          if (tc.function?.name) prev.function.name += tc.function.name;
          if (tc.function?.arguments) prev.function.arguments += tc.function.arguments;
          toolMap.set(idx, prev);
        }
      }
    }

    const toolCalls = Array.from(toolMap.entries())
      .sort((a, b) => a[0] - b[0])
      .map(([, v]) => v);
    return { content, thinking, toolCalls };
  }

  async function runWithModelFallback(targets, messages, tools, signal, hooks) {
    let lastError = null;
    for (const target of targets) {
      try {
        return await callOpenAiStream(target, messages, tools, signal, hooks);
      } catch (err) {
        if (signal.aborted) throw err;
        lastError = err;
        // Do not retry non-server client auth/bad-request errors unless next target has distinct config
        if (err?.status === 401 || err?.status === 403) break;
      }
    }
    throw lastError || new Error("no_model_configured");
  }

  function startRun({
    sessionId,
    text,
    source = "app",
    modelOverride = null,
    engineOverride = null,
    nowMs = Date.now(),
    mode = "auto"
  } = {}) {
    const cleanText = String(text || "").trim();
    if (!cleanText) {
      throw Object.assign(new Error("prompt_required"), { status: 400 });
    }

    let supersededRunId = "";
    let supersededEngine = "";
    const existing = activeRuns.get(sessionId);
    if (existing) {
      if (existing.engine === "native_loop" && mode !== "interrupt") {
        const userMsg = sessionWorkspace.appendMessage(sessionId, {
          runId: existing.runId,
          role: "user",
          content: cleanText,
          source,
          status: "done",
          createdAt: nowMs
        });
        bus.publish("user_message", { message: userMsg }, sessionId);
        existing.pendingSteers.push({ text: cleanText, createdAt: nowMs });
        bus.publish("run_steered", { runId: existing.runId, mode: "inject", message: userMsg }, sessionId);
        return {
          ok: true,
          steered: true,
          mode: "inject",
          runId: existing.runId,
          sessionId,
          messageId: userMsg.id,
          engine: existing.engine
        };
      }
      existing.superseded = true;
      supersededRunId = existing.runId;
      supersededEngine = existing.engine || "";
      activeRuns.delete(sessionId);
      existing.controller.abort();
    }

    sessionWorkspace.getSession(sessionId);
    const settings = settingsStore.loadRaw();
    const effectiveEngine = engineOverride || settings.engine || "openclaw";
    const wasOpenClawSteer = Boolean(supersededRunId && supersededEngine === "openclaw");
    const runId = `run_${crypto.randomUUID().slice(0, 12)}`;
    const assistantMsgId = `msg_${crypto.randomUUID().slice(0, 12)}`;
    const controller = new AbortController();
    const runRecord = {
      runId,
      controller,
      engine: effectiveEngine,
      pendingSteers: [],
      superseded: false
    };
    activeRuns.set(sessionId, runRecord);

    const userMsg = sessionWorkspace.appendMessage(sessionId, {
      runId,
      role: "user",
      content: cleanText,
      source,
      status: "done",
      createdAt: nowMs
    });
    bus.publish("user_message", { message: userMsg }, sessionId);

    queueMicrotask(() => {
      executeRun({
        runId,
        sessionId,
        assistantMsgId,
        userText: cleanText,
        source,
        modelOverride,
        effectiveEngine,
        wasOpenClawSteer,
        controller,
        runRecord
      }).catch(() => {});
    });

    return {
      ok: true,
      ...(supersededRunId ? { steered: true, mode: "interrupt_restart", previousRunId: supersededRunId } : {}),
      runId,
      sessionId,
      messageId: assistantMsgId,
      engine: effectiveEngine
    };
  }

  async function executeRun({
    runId,
    sessionId,
    assistantMsgId,
    userText,
    source,
    modelOverride,
    effectiveEngine,
    wasOpenClawSteer = false,
    controller,
    runRecord = null
  }) {
    let accumulatedContent = "";
    let accumulatedThinking = "";
    const toolTrace = [];
    let lastFlushAt = 0;

    const flushPartial = (status = "streaming", force = false) => {
      const now = Date.now();
      if (!force && now - lastFlushAt < 800) return;
      lastFlushAt = now;
      sessionWorkspace.upsertStreamingMessage(sessionId, {
        id: assistantMsgId,
        runId,
        role: "assistant",
        content: accumulatedContent,
        thinking: accumulatedThinking,
        toolCalls: toolTrace,
        source,
        status
      });
    };

    try {
      const settings = settingsStore.loadRaw();
      const secrets = authStore.getSecrets();
      const fastTargets = resolveModelTargets(settings, secrets, modelOverride);
      const route = effectiveEngine === "openclaw" ? "openclaw_direct" : "native_loop";

      bus.publish(
        "run_start",
        { runId, messageId: assistantMsgId, engine: effectiveEngine, route, source },
        sessionId
      );

      // Keep worldFacts fresh before building turn prompt (best-effort 800ms timeout)
      if (bridgeClient && typeof bridgeClient.call === "function") {
        const curFacts = stateEngine.getSnapshot().worldFacts || {};
        if (curFacts.batteryPercent < 0 || Date.now() - (curFacts.updatedAt || 0) > 25_000) {
          try {
            const devRes = await bridgeClient.call("device.info", {}, { timeoutMs: 800 });
            if (devRes?.ok && devRes?.data) {
              const d = devRes.data;
              stateEngine.recordDeviceEvent({
                event: "turn_sync",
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
                ...((d.foregroundPackage || d.lastExternalPackage) ? { foregroundApp: d.foregroundPackage || d.lastExternalPackage } : {})
              });
            }
          } catch {}
        }
      }

      const session = sessionWorkspace.getSession(sessionId);
      const workspace = sessionWorkspace.findWorkspace(session.workspace);
      const matchedLearnedSkillIds = skillLearner
        ? loadActiveSkillContext({ queryText: userText, skillLearner }).matchedLearnedIds
        : [];
      const messages = buildTurnMessages({
        session,
        workspace,
        userInput: userText,
        source,
        personaEngine,
        stateEngine,
        memoryEngine,
        workspaceSummary: sessionWorkspace.buildWorkspaceSummary(session.workspace),
        integrityMonitor,
        skillLearner
      });

      const runNativeToolLoop = async (overrideMessages = null, { separatorBeforeFirstToken = false } = {}) => {
        if (fastTargets.length === 0) {
          throw new Error("未配置模型接口或模型名称，请在设置中完成配置。");
        }
        const loopMessages = Array.isArray(overrideMessages)
          ? overrideMessages.map((m) => ({ ...m }))
          : messages;
        const tools = bridgeClient ? bridgeClient.getToolDefinitions() : [];

        let endedOnToolCalls = false;
        let roundContent = "";
        let sepPending = Boolean(separatorBeforeFirstToken && accumulatedContent);
        const streamHooks = {
          reasoningEffort: settings.reasoningEffort || "off",
          onToken: (delta) => {
            if (!delta) return;
            if (sepPending) {
              sepPending = false;
              if (!accumulatedContent.endsWith("\n\n")) {
                const sep = accumulatedContent.endsWith("\n") ? "\n" : "\n\n";
                accumulatedContent += sep;
                bus.publish("token_delta", { runId, messageId: assistantMsgId, delta: sep }, sessionId);
              }
            }
            roundContent += delta;
            accumulatedContent += delta;
            bus.publish("token_delta", { runId, messageId: assistantMsgId, delta }, sessionId);
            flushPartial("streaming");
          },
          onThinking: (delta) => {
            accumulatedThinking += delta;
            bus.publish("thinking_delta", { runId, messageId: assistantMsgId, delta }, sessionId);
          }
        };

        const drainSteers = () => {
          const active = runRecord || activeRuns.get(sessionId);
          if (!active?.pendingSteers?.length) return false;
          const items = active.pendingSteers.splice(0, active.pendingSteers.length);
          const combined = items.map((s) => s.text).filter(Boolean).join("\n");
          if (!combined) return false;
          loopMessages.push({
            role: "user",
            content: `[用户中途补充/调整指令，请立刻按以下最新要求调整后续执行与回答]\n${combined}`
          });
          return true;
        };

        for (let round = 0; round < MAX_TOOL_ROUNDS; round++) {
          if (controller.signal.aborted) break;
          drainSteers();
          roundContent = "";
          const out = await runWithModelFallback(fastTargets, loopMessages, tools, controller.signal, streamHooks);
          let effectiveToolCalls = Array.isArray(out.toolCalls) ? out.toolCalls : [];
          let cleanedRoundContent = out.content || "";
          if (effectiveToolCalls.length === 0 && /<tool_call>/i.test(cleanedRoundContent)) {
            const inlineCalls = extractInlineToolCalls(cleanedRoundContent);
            if (inlineCalls.length > 0) {
              effectiveToolCalls = inlineCalls;
              cleanedRoundContent = stripToolCallMarkup(cleanedRoundContent);
              accumulatedContent = stripToolCallMarkup(accumulatedContent);
              bus.publish(
                "message_replace",
                { runId, messageId: assistantMsgId, content: accumulatedContent },
                sessionId
              );
              flushPartial("streaming", true);
            }
          }

          if (effectiveToolCalls.length === 0) {
            if (drainSteers()) {
              endedOnToolCalls = false;
              continue;
            }
            endedOnToolCalls = false;
            break;
          }

          loopMessages.push({
            role: "assistant",
            content: cleanedRoundContent,
            tool_calls: effectiveToolCalls
          });

          for (const tc of effectiveToolCalls) {
            if (controller.signal.aborted) break;
            const toolName = tc.function?.name || "";
            let parsedArgs = {};
            try {
              parsedArgs = tc.function?.arguments ? JSON.parse(tc.function.arguments) : {};
            } catch {}

            bus.publish("tool_call", { runId, messageId: assistantMsgId, toolCallId: tc.id, name: toolName, args: parsedArgs }, sessionId);

            let toolResult;
            try {
              if (HARDWARE_TOOL_MAP[toolName]) {
                const capInfo = HARDWARE_TOOL_MAP[toolName];
                toolResult = bridgeClient
                  ? await bridgeClient.call(capInfo.capability, parsedArgs)
                  : { ok: false, message: "bridge_client_unavailable" };
              } else {
                toolResult = await executeLocalTool(toolName, parsedArgs, session);
              }
            } catch (err) {
              toolResult = { ok: false, error: err?.message || "tool_execution_failed" };
            }

            toolTrace.push({ id: tc.id, name: toolName, args: parsedArgs, ok: Boolean(toolResult?.ok !== false) });
            bus.publish("tool_result", { runId, messageId: assistantMsgId, toolCallId: tc.id, name: toolName, result: toolResult }, sessionId);
            flushPartial("streaming", true);

            loopMessages.push({
              role: "tool",
              tool_call_id: tc.id,
              content: JSON.stringify(toolResult)
            });
          }

          drainSteers();
          endedOnToolCalls = true;
          if (round === MAX_TOOL_ROUNDS - 6) {
            loopMessages.push({
              role: "user",
              content: "[系统提示] 剩余操作步数有限，请跳过非必要检查，直接聚焦最终目标（如进入详情并完成保存/操作）并在确认结果后收尾。"
            });
          }

          if (roundContent && round < MAX_TOOL_ROUNDS - 1) {
            accumulatedContent += "\n";
          }
        }

        if (endedOnToolCalls && !controller.signal.aborted) {
          if (accumulatedContent && !accumulatedContent.endsWith("\n")) {
            accumulatedContent += "\n";
          }
          loopMessages.push({
            role: "user",
            content: "[系统提示] 已达本轮最大操作步数，请不要再调用工具，直接基于上方最新工具执行结果向用户如实汇报当前进展与结果。"
          });
          roundContent = "";
          try {
            await runWithModelFallback(fastTargets, loopMessages, null, controller.signal, streamHooks);
          } catch {}
        }

        // Guard against reasoning models putting the entire final answer into reasoning_content with empty content
        if (!controller.signal.aborted && !accumulatedContent.trim() && (accumulatedThinking.trim() || toolTrace.length > 0)) {
          loopMessages.push({
            role: "user",
            content: "[系统提示] 请直接把最终结果用自然简洁的中文输出到正文 content，不要只写在思考过程里，不要调用工具。"
          });
          roundContent = "";
          try {
            await runWithModelFallback(fastTargets, loopMessages, null, controller.signal, streamHooks);
          } catch {}
          if (!accumulatedContent.trim()) {
            const endMatch = /(?:^|[\n\s])end([^\n][\s\S]*)$/i.exec(accumulatedThinking.trim());
            const lastTool = toolTrace[toolTrace.length - 1];
            const fallback = endMatch && endMatch[1].trim()
              ? endMatch[1].trim()
              : lastTool && lastTool.ok
                ? `已完成操作（${lastTool.name}），相关规则已生效。`
                : "本轮已完成处理，但模型未返回正文内容，请重试一次。";
            accumulatedContent = fallback;
            bus.publish("token_delta", { runId, messageId: assistantMsgId, delta: fallback }, sessionId);
            flushPartial("streaming", true);
          }
        }
      };

      const runOpenClawWithFallback = async (ocMessages, { separatorBeforeFirstToken = false } = {}) => {
        const gwToken = readGatewayToken();
        const target = {
          baseUrl: `${gatewayUrl.replace(/\/+$/, "")}/v1`,
          model: String(modelOverride || "openclaw"),
          apiKey: gwToken
        };
        let phaseStreamed = false;
        let sepPending = Boolean(separatorBeforeFirstToken && accumulatedContent);
        const invokeGateway = async () => callOpenAiStream(target, ocMessages, null, controller.signal, {
          onToken: (delta) => {
            if (!delta) return;
            if (sepPending) {
              sepPending = false;
              if (!accumulatedContent.endsWith("\n\n")) {
                const sep = accumulatedContent.endsWith("\n") ? "\n" : "\n\n";
                accumulatedContent += sep;
                bus.publish("token_delta", { runId, messageId: assistantMsgId, delta: sep }, sessionId);
              }
            }
            phaseStreamed = true;
            accumulatedContent += delta;
            bus.publish("token_delta", { runId, messageId: assistantMsgId, delta }, sessionId);
            flushPartial("streaming");
          },
          onThinking: (delta) => {
            accumulatedThinking += delta;
            bus.publish("thinking_delta", { runId, messageId: assistantMsgId, delta }, sessionId);
          }
        });
        const recoverEmptyContent = () => {
          if (/<tool_call>/i.test(accumulatedContent)) {
            accumulatedContent = stripToolCallMarkup(accumulatedContent);
            bus.publish(
              "message_replace",
              { runId, messageId: assistantMsgId, content: accumulatedContent },
              sessionId
            );
            flushPartial("streaming", true);
          }
          if (!accumulatedContent.trim() && accumulatedThinking.trim()) {
            const endMatch = /(?:^|[\n\s])end([^\n][\s\S]*)$/i.exec(accumulatedThinking.trim());
            const fallback = endMatch && endMatch[1].trim()
              ? endMatch[1].trim()
              : "本轮已完成思考，但网关未返回正文内容，请重试一次。";
            accumulatedContent = fallback;
            bus.publish("token_delta", { runId, messageId: assistantMsgId, delta: fallback }, sessionId);
            flushPartial("streaming", true);
          }
        };
        try {
          let gwOut;
          try {
            gwOut = await invokeGateway();
          } catch (firstErr) {
            if (controller.signal.aborted || phaseStreamed) throw firstErr;
            const errMsg = String(firstErr?.message || firstErr?.cause?.code || "");
            const isConnErr = /ECONNREFUSED|fetch failed|ENOTFOUND|ECONNRESET/i.test(errMsg) ||
              firstErr?.cause?.code === "ECONNREFUSED";
            if (isConnErr && bridgeClient && typeof bridgeClient.call === "function") {
              try {
                const syncRes = await bridgeClient.call("gateway.sync", { ensureRunning: true }, { timeoutMs: 25_000 });
                if (syncRes?.ok && !controller.signal.aborted) {
                  gwOut = await invokeGateway();
                } else {
                  throw firstErr;
                }
              } catch {
                throw firstErr;
              }
            } else {
              throw firstErr;
            }
          }
          if (/<tool_call>/i.test(accumulatedContent)) {
            recoverEmptyContent();
          }
          if (!phaseStreamed && !String(gwOut?.content || "").trim() && !accumulatedContent.trim()) {
            if (fastTargets.length > 0) {
              await runNativeToolLoop(ocMessages, { separatorBeforeFirstToken });
              return { engine: "native_loop_fallback" };
            }
            recoverEmptyContent();
          }
          return { engine: "openclaw" };
        } catch (gwErr) {
          if (controller.signal.aborted) throw gwErr;
          if (phaseStreamed || fastTargets.length === 0) throw gwErr;
          await runNativeToolLoop(ocMessages, { separatorBeforeFirstToken });
          return { engine: "native_loop_fallback" };
        }
      };

      if (effectiveEngine !== "openclaw") {
        await runNativeToolLoop();
      } else {
        await runOpenClawWithFallback(messages);
      }

      if (controller.signal.aborted) {
        const superseded = Boolean(runRecord?.superseded);
        const abortedMsg = sessionWorkspace.upsertStreamingMessage(sessionId, {
          id: assistantMsgId,
          runId,
          role: "assistant",
          content: accumulatedContent || (superseded ? "（已按新消息调整重跑）" : "（已中止生成）"),
          thinking: accumulatedThinking,
          toolCalls: toolTrace,
          source,
          status: "aborted"
        });
        bus.publish("run_aborted", { runId, messageId: assistantMsgId, superseded, message: abortedMsg }, sessionId);
        return;
      }

      const finalMsg = sessionWorkspace.upsertStreamingMessage(sessionId, {
        id: assistantMsgId,
        runId,
        role: "assistant",
        content: accumulatedContent,
        thinking: accumulatedThinking,
        toolCalls: toolTrace,
        source,
        status: "done"
      });

      const preAnalyzeSess = sessionWorkspace.getSession(sessionId);
      const previousAssistantReplies = (Array.isArray(preAnalyzeSess?.messages) ? preAnalyzeSess.messages : [])
        .filter((m) => m && m.role === "assistant" && m.id !== assistantMsgId && String(m.content || "").trim())
        .slice(-2)
        .map((m) => String(m.content));

      const integrity = integrityMonitor.analyzeReply(accumulatedContent, {
        sessionId,
        core: personaEngine.getActiveCore(),
        policy: personaEngine.getPolicy(),
        previousAssistantReplies,
        toolCallsCount: toolTrace.length
      });

      if (integrity.driftDetected) {
        bus.publish("drift_alert", { runId, sessionId, integrity }, sessionId);
      }

      const evolvedSnapshot = stateEngine.evolveFromTurn({
        userText,
        assistantText: accumulatedContent,
        toolCallsCount: toolTrace.length,
        driftDetected: Boolean(integrity.driftDetected)
      });
      bus.publish("state_updated", { kind: "character_state", snapshot: evolvedSnapshot }, null);

      const autoMem = extractAutoMemoryCandidate(userText);
      if (autoMem) {
        try {
          const savedCard = memoryEngine.remember({
            ...autoMem,
            workspace: session.workspace || "*",
            source: "auto_turn"
          });
          bus.publish("memory_updated", { memory: savedCard, source: "auto_turn" }, sessionId);
        } catch {}
      }

      const updatedSess = sessionWorkspace.getSession(sessionId);
      if (updatedSess.totalTurns > 0 && updatedSess.totalTurns % 30 === 0) {
        integrityMonitor.createCheckpoint({
          reason: `turn_${updatedSess.totalTurns}`,
          personaEngine,
          stateEngine,
          lastIntegrity: integrity
        });
      }

      if (skillLearner) {
        try {
          const executedTools = toolTrace.filter((t) => t && t.name);
          if (matchedLearnedSkillIds.length > 0 && executedTools.length > 0) {
            const turnSucceeded = executedTools.some((t) => t.ok !== false);
            for (const sidSkill of matchedLearnedSkillIds) {
              const out = skillLearner.recordSkillOutcome(sidSkill, {
                ok: turnSucceeded,
                attribution: "execution"
              });
              if (out?.changed && out.skill) {
                bus.publish("skill_status_changed", { skill: out.skill, prevStatus: out.prevStatus }, sessionId);
              }
            }
          }
          const drafted = skillLearner.draftSkillFromTurn({
            userText,
            assistantText: accumulatedContent,
            toolTrace,
            sessionId
          });
          if (drafted?.skill) {
            bus.publish("skill_drafted", { skill: drafted.skill, updated: Boolean(drafted.updated) }, sessionId);
          }
        } catch {}
      }

      bus.publish("message_done", { runId, messageId: assistantMsgId, message: finalMsg, integrity }, sessionId);
    } catch (err) {
      if (controller.signal.aborted || err?.name === "AbortError") {
        const superseded = Boolean(runRecord?.superseded);
        const abortedMsg = sessionWorkspace.upsertStreamingMessage(sessionId, {
          id: assistantMsgId,
          runId,
          role: "assistant",
          content: accumulatedContent || (superseded ? "（已按新消息调整重跑）" : "（已中止）"),
          thinking: accumulatedThinking,
          toolCalls: toolTrace,
          source,
          status: "aborted"
        });
        bus.publish("run_aborted", { runId, messageId: assistantMsgId, superseded, message: abortedMsg }, sessionId);
      } else {
        const errMsg = sessionWorkspace.upsertStreamingMessage(sessionId, {
          id: assistantMsgId,
          runId,
          role: "assistant",
          content: accumulatedContent || `执行出错：${err?.message || "unknown_error"}`,
          thinking: accumulatedThinking,
          toolCalls: toolTrace,
          source,
          status: "error"
        });
        bus.publish("run_error", { runId, messageId: assistantMsgId, error: err?.message || "unknown_error", message: errMsg }, sessionId);
      }
    } finally {
      const active = activeRuns.get(sessionId);
      if (active && active.runId === runId) {
        activeRuns.delete(sessionId);
      }
    }
  }

  function abortRun(sessionId) {
    const active = activeRuns.get(sessionId);
    if (!active) return { aborted: false };
    active.controller.abort();
    return { aborted: true, runId: active.runId };
  }

  async function compactSession(sessionId, { nowMs = Date.now() } = {}) {
    const session = sessionWorkspace.getSession(sessionId);
    const checkpoint = integrityMonitor.createCheckpoint({
      reason: `pre_compaction_${sessionId}`,
      personaEngine,
      stateEngine,
      nowMs
    });

    const keepTail = session.messages.length > 14 ? 14 : Math.min(4, session.messages.length);
    const splitIdx = Math.max(0, session.messages.length - keepTail);
    const toCompact = session.messages.slice(0, splitIdx);
    if (toCompact.length === 0) {
      return { compacted: false, checkpointId: checkpoint.checkpointId, rollingSummary: session.rollingSummary || "" };
    }

    const compactMessages = buildCompactionMessages(toCompact, session.rollingSummary || "");
    const settings = settingsStore.loadRaw();
    const secrets = authStore.getSecrets();
    const targets = resolveModelTargets(settings, secrets);
    const gwToken = readGatewayToken();
    const gwTargets = gwToken
      ? [{ baseUrl: `${gatewayUrl.replace(/\/+$/, "")}/v1`, model: "openclaw", apiKey: gwToken }]
      : [];
    const llmTargets = targets.length > 0 ? targets : gwTargets;
    let summaryText = "";

    if (llmTargets.length > 0) {
      try {
        const out = await runWithModelFallback(llmTargets, compactMessages, null, AbortSignal.timeout(15_000), {});
        summaryText = out.content.trim();
      } catch {}
    }
    if (!summaryText) {
      summaryText = heuristicSummarize(toCompact, session.rollingSummary || "");
    }

    const updated = sessionWorkspace.appendCompactionSummary(sessionId, summaryText, toCompact.length);
    bus.publish("session_compacted", { sessionId, checkpointId: checkpoint.checkpointId, compactedCount: toCompact.length }, sessionId);
    return {
      compacted: true,
      compactedCount: toCompact.length,
      checkpointId: checkpoint.checkpointId,
      rollingSummary: updated.rollingSummary
    };
  }

  async function decideTakeover({
    appName = "",
    packageName = "",
    targetChat = "",
    goal = "",
    isChatPage = true,
    contextBlock = "",
    imageDataUrl = "",
    imageOcrText = ""
  } = {}) {
    const settings = settingsStore.loadRaw();
    const secrets = authStore.getSecrets();
    let targets = resolveModelTargets(settings, secrets);
    let visionTargets = resolveVisionTargets(settings, secrets);
    const gwToken = readGatewayToken();
    const gwTarget = gwToken ? [{ baseUrl: `${gatewayUrl.replace(/\/+$/, "")}/v1`, model: "openclaw", apiKey: gwToken }] : [];
    if (targets.length === 0) targets = gwTarget;
    if (visionTargets.length === 0) visionTargets = gwTarget;
    if (targets.length === 0 && visionTargets.length === 0) {
      return { action: "ignore", reason: "未配置主模型接口" };
    }

    const core = personaEngine.getActiveCore();
    const policy = personaEngine.getPolicy();
    const memories = memoryEngine.recall({
      query: `${targetChat} ${appName} ${String(contextBlock || "").slice(-160)}`,
      workspace: "*",
      limit: 4,
      charBudget: 600
    });

    const schemaLine = isChatPage
      ? '{"action":"ignore|reply|poke_back","reason":"简短判断理由","reply_text":"简短自然回复(1~2句)","poke_target":"仅action=poke_back时填要反戳的对方昵称"}'
      : '{"action":"ignore|reply|tap_text|swipe_up|swipe_down","reason":"简短判断理由","reply_text":"回复或评论内容","tap_text":"需点击的屏幕文字"}';

    const systemPrompt = [
      `你正在手机端协助用户接管「${appName || packageName}」${targetChat ? `（当前会话/页面：${targetChat}）` : ""}。`,
      `接管目标：${goal || "自然衔接对话上下文，需要回复时简短自然接话，无关闲聊或广告静默忽略"}。`,
      `当前人设参考（${core.name}，仅在用户目标要求以你的人格互动时采用，外部普通群聊/好友对话默认模仿日常真人简短口吻、不泄露 AI 身份）：${policy.styleGuidelines}`,
      memories?.formatted ? `相关长期记忆参考：\n${memories.formatted}` : "",
      `严格只输出一个纯 JSON 对象（不要 markdown 代码块或额外解释）：${schemaLine}`,
      isChatPage
        ? [
            "判断准则：",
            "1. 若接管目标明确要求「接管成功后先主动发一条打招呼/开场消息」，且上下文标注尚未发出过开场回复（repliesSent=0），请立刻返回 action=reply 完成首次打招呼（1~2句自然口语）；一旦已发过回复（repliesSent>=1），后续仅在对方发出新的消息或提问时回复，绝不自言自语刷屏。",
            "2. 结合完整上下文语义判断是否需要回应（即使对方未 @ 你，只要明显在对当前对话提问、接话、追问、戳一戳/拍一拍，就返回 action=reply）。",
            "3. 对方连续重复戳一戳/拍一拍或复读挑衅时，可在第3次及以上返回 action=poke_back 并填写 poke_target。",
            "4. 回复务必简短口语化（1~2句话），严禁出现“作为AI”“请问有什么可以帮您”等客服腔；若只是他人互聊、系统提示、自己发出的回声或暂不需要插话，返回 action=ignore。",
            "5. 如果本轮附带了对方刚发来的图片，请直接结合你看到的画面内容（景物、建筑、人物、表情包、文字等）像真人一样自然简短地夸奖、吐槽或接话（1~2句），绝不要无视图片或装作没看见。"
          ].join("\n")
        : "若当前非聊天页，仅当画面明确符合用户任务目标时执行 reply / tap_text / swipe_up / swipe_down，否则返回 action=ignore。"
    ].filter(Boolean).join("\n\n");

    const extractJsonDecision = (out) => {
      for (const candidate of [out?.content, out?.thinking]) {
        const raw = String(candidate || "").trim();
        const s = raw.indexOf("{");
        const e = raw.lastIndexOf("}");
        if (s >= 0 && e > s) {
          try {
            const parsed = JSON.parse(raw.slice(s, e + 1));
            if (parsed && typeof parsed.action === "string") return parsed;
          } catch {}
        }
      }
      return null;
    };

    const userText = String(contextBlock || "（当前屏幕暂无可读取文本）");
    let visionErr = "";

    if (String(imageDataUrl || "").trim().startsWith("data:image/")) {
      const visionPrompt = `${userText}\n\n${imageOcrText ? `【图内OCR文字】${imageOcrText}\n` : ""}【视觉指令】对方刚刚发来上面这张图片，请仔细观看图中的画面与文字内容，用上面指定的 JSON 格式自然简短地回应对方。`;
      const multimodalMessages = [
        { role: "system", content: systemPrompt },
        {
          role: "user",
          content: [
            { type: "text", text: visionPrompt },
            { type: "image_url", image_url: { url: String(imageDataUrl).trim() } }
          ]
        }
      ];
      try {
        const out = await runWithModelFallback(visionTargets, multimodalMessages, null, AbortSignal.timeout(35_000), {});
        const parsed = extractJsonDecision(out);
        if (parsed) return parsed;
        visionErr = `模型未返回有效图片 JSON（content=${String(out?.content || "").slice(0, 40)}）`;
      } catch (err) {
        visionErr = err?.message || "vision_call_failed";
      }
    }

    const finalUserText = visionErr
      ? `${userText}\n\n【图片识图回退】对方刚发了一张图片（图内OCR文字：${imageOcrText || "无明显文字"}），但当前模型接口未能直接解析图片画面（原因：${visionErr.slice(0, 120)}）。请自然简短地回应对方并顺口提一句自己这边图片暂时看不太清/没加载出来（若有OCR文字可先接话；也可顺便提醒主人在设置里填一个支持视觉的识图模型），绝不要静默忽略！`
      : userText;

    const messages = [
      { role: "system", content: systemPrompt },
      { role: "user", content: finalUserText }
    ];

    try {
      const out = await runWithModelFallback(targets, messages, null, AbortSignal.timeout(22_000), {});
      const parsed = extractJsonDecision(out);
      if (parsed) return parsed;
      return { action: "ignore", reason: `模型未返回 JSON：${String(out?.content || "").trim().slice(0, 60)}` };
    } catch (err) {
      return { action: "ignore", reason: `模型调用异常：${err?.message || "unknown"}` };
    }
  }

  async function runChatGuardAgent({
    appName = "",
    packageName = "",
    targetChat = "",
    uin = "",
    incomingText = "",
    persona = "",
    goal = "",
    historyLines = [],
    maxRounds = 10,
    timeoutMs = 45_000
  } = {}) {
    const settings = settingsStore.loadRaw();
    const secrets = authStore.getSecrets();
    const targets = resolveModelTargets(settings, secrets);
    if (targets.length === 0) {
      return { sent: false, replyText: "", note: "未配置主模型接口" };
    }
    if (!bridgeClient || typeof bridgeClient.call !== "function") {
      return { sent: false, replyText: "", note: "bridge_client_unavailable" };
    }

    const allowedTools = new Set([
      "jarvis_accessibility_inspect",
      "jarvis_ocr_read",
      "jarvis_accessibility_click",
      "jarvis_accessibility_input",
      "jarvis_accessibility_perform",
      "jarvis_accessibility_swipe",
      "jarvis_accessibility_global",
      "jarvis_app_launch"
    ]);
    const tools = bridgeClient.getToolDefinitions().filter((t) => allowedTools.has(t?.function?.name));
    const roleplayPersona = String(persona || "").trim();
    const historyBlock = Array.isArray(historyLines) && historyLines.length > 0
      ? historyLines.slice(-10).join("\n")
      : "（暂无更多历史记录）";

    const systemPrompt = [
      `你是手机端的自主界面操作 AI，需要亲自通过工具查看屏幕、找到并进入聊天会话、生成符合人设的回复、输入到底部聊天输入框并点击「发送」按钮。`,
      `目标应用：${appName || packageName}（包名：${packageName || "未知"}）`,
      `目标联系人/群聊：${targetChat || "未知"}${uin ? `（QQ/ID：${uin}）` : ""}`,
      roleplayPersona
        ? `【必须100%贴合的扮演人设】：${roleplayPersona}（已放行「喵/主人/人家」等人设用语；严禁出现“作为AI/人工智能/语言模型”等穿帮词）`
        : "【回复风格】：自然简短、像真人好友随手打字（1~2句），严禁暴露 AI 身份。",
      goal ? `【附加目标】：${goal}` : "",
      "严格操作步骤：",
      "1) 第一步立刻调用 `jarvis_accessibility_inspect` 查看当前屏幕节点树；",
      `2) 如果当前前台包名不是 \`${packageName}\`，调用 \`jarvis_app_launch\` 打开它并重新 \`jarvis_accessibility_inspect\`；`,
      `3) 如果当前停留在消息列表页（顶部有“搜索”框、没有底部聊天输入框），请点击包含「${targetChat}」的会话行进入聊天页，再调用 \`jarvis_accessibility_inspect\` 确认；`,
      "4) 结合屏幕中可见的聊天内容与历史上下文，自然、连贯地回应对方最新消息（1~3句口语）；",
      "5) 定位屏幕最底部的聊天输入框（EditText，绝对不要点或写入顶部的“搜索”框，如 QQ 的 `id/zu2`！）：调用 `jarvis_accessibility_input` 时务必传入该底部输入框真实的 `viewId`（如 `com.tencent.mobileqq:id/input`）以及 `preferBottomNonSearch: true`；若未写入成功可先 `jarvis_accessibility_click` 点击该输入框中心再输入；",
      "6) 输入完成后，调用 `jarvis_accessibility_perform`（`action=\"click\", text=\"发送\"` 或 `viewId`）或 `jarvis_accessibility_click` 点击真正的「发送」按钮完成发送；",
      "7) 发送成功后，立刻停止调工具，严格只输出纯 JSON：{\"sent\":true,\"replyText\":\"你实际发出去的回复内容\",\"note\":\"简短说明\"}；若实在无法完成则输出 {\"sent\":false,\"replyText\":\"\",\"note\":\"原因\"}。"
    ].filter(Boolean).join("\n");

    const userPrompt = [
      `历史上下文参考：\n${historyBlock}`,
      `对方最新发来消息：\n${String(incomingText || "").trim()}`,
      "请现在亲自识别屏幕并完成回复发送。"
    ].join("\n\n");

    const loopMessages = [
      { role: "system", content: systemPrompt },
      { role: "user", content: userPrompt }
    ];

    const signal = AbortSignal.timeout(Math.max(10_000, Number(timeoutMs) || 45_000));
    const trace = [];
    let lastContent = "";
    let lastThinking = "";
    let lastInputText = "";
    let clickedSend = false;

    const parseResultJson = (text) => {
      const raw = String(text || "").trim();
      const s = raw.indexOf("{");
      const e = raw.lastIndexOf("}");
      if (s >= 0 && e > s) {
        try {
          const obj = JSON.parse(raw.slice(s, e + 1));
          if (obj && typeof obj.sent === "boolean") {
            return {
              sent: obj.sent,
              replyText: String(obj.replyText || "").trim(),
              note: String(obj.note || "").trim()
            };
          }
        } catch {}
      }
      return null;
    };

    try {
      for (let round = 0; round < maxRounds; round++) {
        if (signal.aborted) break;
        const out = await runWithModelFallback(targets, loopMessages, tools, signal, {});
        lastContent = String(out?.content || "");
        lastThinking = String(out?.thinking || lastThinking || "");
        let calls = Array.isArray(out?.toolCalls) ? out.toolCalls : [];
        if (calls.length === 0 && /<tool_call>/i.test(lastContent)) {
          calls = extractInlineToolCalls(lastContent);
        }
        if (calls.length === 0) {
          const parsed = parseResultJson(lastContent) || parseResultJson(lastThinking);
          if (parsed) {
            return {
              ...parsed,
              replyText: parsed.replyText || lastInputText,
              trace
            };
          }
          break;
        }

        loopMessages.push({
          role: "assistant",
          content: stripToolCallMarkup(lastContent),
          tool_calls: calls
        });

        for (const tc of calls) {
          if (signal.aborted) break;
          const toolName = tc.function?.name || "";
          let parsedArgs = {};
          try {
            parsedArgs = tc.function?.arguments ? JSON.parse(tc.function.arguments) : {};
          } catch {}
          let result;
          if (!allowedTools.has(toolName) || !HARDWARE_TOOL_MAP[toolName]) {
            result = { ok: false, error: `tool_not_allowed_in_chat_guard_agent: ${toolName}` };
          } else {
            const cap = HARDWARE_TOOL_MAP[toolName].capability;
            try {
              result = await bridgeClient.call(cap, parsedArgs, { timeoutMs: 12_000 });
            } catch (err) {
              result = { ok: false, error: err?.message || "bridge_call_failed" };
            }
          }
          if (toolName === "jarvis_accessibility_input" && result?.ok !== false && parsedArgs?.text) {
            lastInputText = String(parsedArgs.text).trim();
          }
          if (
            (toolName === "jarvis_accessibility_perform" && /发送|send/i.test(`${parsedArgs?.text || ""} ${parsedArgs?.desc || ""} ${parsedArgs?.viewId || ""}`) && result?.ok !== false) ||
            (toolName === "jarvis_accessibility_click" && lastInputText && result?.ok !== false)
          ) {
            clickedSend = true;
          }
          trace.push({ name: toolName, args: parsedArgs, ok: result?.ok !== false });
          loopMessages.push({
            role: "tool",
            tool_call_id: tc.id,
            content: JSON.stringify(result)
          });
        }
      }
      const fallbackParsed = parseResultJson(lastContent) || parseResultJson(lastThinking);
      if (fallbackParsed) {
        return { ...fallbackParsed, replyText: fallbackParsed.replyText || lastInputText, trace };
      }
      return {
        sent: Boolean(lastInputText && clickedSend),
        replyText: lastInputText,
        note: lastInputText && clickedSend ? "模型已完成输入并点击发送" : "模型未完成发送确认",
        trace
      };
    } catch (err) {
      return {
        sent: Boolean(lastInputText && clickedSend),
        replyText: lastInputText,
        note: err?.message || "chat_guard_agent_error",
        trace
      };
    }
  }

  return {
    startRun,
    abortRun,
    compactSession,
    decideTakeover,
    runChatGuardAgent,
    executeLocalTool,
    isRunning: (sessionId) => activeRuns.has(sessionId),
    activeRunCount: () => activeRuns.size
  };
}
