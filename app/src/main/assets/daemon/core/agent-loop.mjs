import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { buildCompactionMessages, buildTurnMessages, heuristicSummarize } from "./context-builder.mjs";
import { HARDWARE_TOOL_MAP } from "./bridge-client.mjs";

const MAX_TOOL_ROUNDS = 48;

function resolveModelTargets(settings, secrets, modelOverride = null) {
  const base = String(settings.modelBaseUrl || "").trim().replace(/\/+$/, "");
  const primaryModel = String(modelOverride || "").trim() ||
    (settings.deepThinkingEnabled && settings.deepThinkingModel ? settings.deepThinkingModel : settings.modelName);
  const key = String(secrets.modelApiKey || "").trim();
  const candidates = [];
  if (base && primaryModel) {
    candidates.push({ baseUrl: base, model: primaryModel, apiKey: key });
  }
  const chainRaw = String(settings.modelChain || "").trim();
  if (chainRaw) {
    for (const part of chainRaw.split(/[,\n;]/)) {
      const m = part.trim();
      if (m && base && !candidates.some((c) => c.model === m)) {
        candidates.push({ baseUrl: base, model: m, apiKey: key });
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

  async function executeLocalTool(name, args, session) {
    switch (name) {
      case "jarvis_companion_memory": {
        const action = String(args.action || "recall").toLowerCase();
        if (action === "remember") {
          const card = memoryEngine.remember({
            content: args.content,
            type: args.type || args.category || "fact",
            workspace: args.workspace || session.workspace || "*",
            keywords: args.keywords,
            confidence: args.confidence ?? 0.9,
            importance: args.importance ?? 3,
            source: "tool"
          });
          return { ok: true, card };
        }
        if (action === "list") {
          return { ok: true, cards: memoryEngine.list({ workspace: args.workspace || session.workspace || "*", type: args.type || args.category || null }) };
        }
        if (action === "forget") {
          return { ok: memoryEngine.forget(String(args.id || "")) };
        }
        const rec = memoryEngine.recall({
          query: String(args.query || ""),
          workspace: args.workspace || session.workspace || "*",
          limit: Number(args.limit) || 8
        });
        return { ok: true, cards: rec.cards };
      }
      case "jarvis_workspace": {
        const action = String(args.action || "list").toLowerCase();
        if (action === "list") {
          return { ok: true, workspaces: sessionWorkspace.loadWorkspaces() };
        }
        if (action === "upsert" || action === "create" || action === "update") {
          const ws = sessionWorkspace.upsertWorkspace({ ...args, createdByAi: true });
          return { ok: true, workspace: ws };
        }
        if (action === "delete") {
          return sessionWorkspace.deleteWorkspace(args.name);
        }
        const wsName = args.workspace || args.name || session.workspace;
        if (action === "list_files") {
          return { ok: true, files: sessionWorkspace.listWorkspaceFiles(wsName) };
        }
        if (action === "read_file") {
          return { ok: true, ...sessionWorkspace.readWorkspaceFile(wsName, args.path) };
        }
        if (action === "write_file") {
          return { ok: true, ...sessionWorkspace.writeWorkspaceFile(wsName, args.path, args.content, { append: Boolean(args.append) }) };
        }
        if (action === "delete_file") {
          return sessionWorkspace.deleteWorkspaceFile(wsName, args.path);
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
          return { ok: true, policy: personaEngine.updatePolicy(args.patch || args) };
        }
        if (action === "update_state") {
          return { ok: true, state: stateEngine.updateState(args.patch || args) };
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
      activeRuns.delete(sessionId);
      existing.controller.abort();
    }

    sessionWorkspace.getSession(sessionId);
    const settings = settingsStore.loadRaw();
    const effectiveEngine = engineOverride || settings.engine || "openclaw";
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
      bus.publish("run_start", { runId, messageId: assistantMsgId, engine: effectiveEngine, source }, sessionId);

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
      const messages = buildTurnMessages({
        session,
        workspace,
        userInput: userText,
        source,
        personaEngine,
        stateEngine,
        memoryEngine,
        workspaceSummary: sessionWorkspace.buildWorkspaceSummary(session.workspace),
        integrityMonitor
      });

      const settings = settingsStore.loadRaw();
      const secrets = authStore.getSecrets();

      const runNativeToolLoop = async () => {
        const targets = resolveModelTargets(settings, secrets, modelOverride);
        if (targets.length === 0) {
          throw new Error("未配置模型接口或模型名称，请在设置中完成配置。");
        }
        const tools = bridgeClient ? bridgeClient.getToolDefinitions() : [];

        let endedOnToolCalls = false;
        let roundContent = "";
        const streamHooks = {
          reasoningEffort: settings.reasoningEffort || "off",
          onToken: (delta) => {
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
          messages.push({
            role: "user",
            content: `[用户中途补充/调整指令，请立刻按以下最新要求调整后续执行与回答]\n${combined}`
          });
          return true;
        };

        for (let round = 0; round < MAX_TOOL_ROUNDS; round++) {
          if (controller.signal.aborted) break;
          drainSteers();
          roundContent = "";
          const out = await runWithModelFallback(targets, messages, tools, controller.signal, streamHooks);

          if (!out.toolCalls || out.toolCalls.length === 0) {
            if (drainSteers()) {
              endedOnToolCalls = false;
              continue;
            }
            endedOnToolCalls = false;
            break;
          }

          messages.push({
            role: "assistant",
            content: out.content || "",
            tool_calls: out.toolCalls
          });

          for (const tc of out.toolCalls) {
            if (controller.signal.aborted) break;
            const toolName = tc.function?.name || "";
            let parsedArgs = {};
            try {
              parsedArgs = tc.function?.arguments ? JSON.parse(tc.function.arguments) : {};
            } catch {}

            bus.publish("tool_call", { runId, messageId: assistantMsgId, toolCallId: tc.id, name: toolName, args: parsedArgs }, sessionId);

            let toolResult;
            if (HARDWARE_TOOL_MAP[toolName]) {
              const capInfo = HARDWARE_TOOL_MAP[toolName];
              toolResult = bridgeClient
                ? await bridgeClient.call(capInfo.capability, parsedArgs)
                : { ok: false, message: "bridge_client_unavailable" };
            } else {
              toolResult = await executeLocalTool(toolName, parsedArgs, session);
            }

            toolTrace.push({ id: tc.id, name: toolName, args: parsedArgs, ok: Boolean(toolResult?.ok !== false) });
            bus.publish("tool_result", { runId, messageId: assistantMsgId, toolCallId: tc.id, name: toolName, result: toolResult }, sessionId);
            flushPartial("streaming", true);

            messages.push({
              role: "tool",
              tool_call_id: tc.id,
              content: JSON.stringify(toolResult)
            });
          }

          drainSteers();
          endedOnToolCalls = true;
          if (round === MAX_TOOL_ROUNDS - 6) {
            messages.push({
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
          messages.push({
            role: "user",
            content: "[系统提示] 已达本轮最大操作步数，请不要再调用工具，直接基于上方最新工具执行结果向用户如实汇报当前进展与结果。"
          });
          roundContent = "";
          try {
            await runWithModelFallback(targets, messages, null, controller.signal, streamHooks);
          } catch {}
        }
      };

      if (effectiveEngine === "openclaw") {
        const gwToken = readGatewayToken();
        const target = {
          baseUrl: `${gatewayUrl.replace(/\/+$/, "")}/v1`,
          model: String(modelOverride || "openclaw"),
          apiKey: gwToken
        };
        try {
          const out = await callOpenAiStream(target, messages, null, controller.signal, {
            onToken: (delta) => {
              accumulatedContent += delta;
              bus.publish("token_delta", { runId, messageId: assistantMsgId, delta }, sessionId);
              flushPartial("streaming");
            },
            onThinking: (delta) => {
              accumulatedThinking += delta;
              bus.publish("thinking_delta", { runId, messageId: assistantMsgId, delta }, sessionId);
            }
          });
          accumulatedContent = out.content;
        } catch (gwErr) {
          if (controller.signal.aborted) throw gwErr;
          const fallbackTargets = resolveModelTargets(settings, secrets, modelOverride);
          if (accumulatedContent || fallbackTargets.length === 0) throw gwErr;
          await runNativeToolLoop();
        }
      } else {
        await runNativeToolLoop();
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

      const updatedSess = sessionWorkspace.getSession(sessionId);
      if (updatedSess.totalTurns > 0 && updatedSess.totalTurns % 30 === 0) {
        integrityMonitor.createCheckpoint({
          reason: `turn_${updatedSess.totalTurns}`,
          personaEngine,
          stateEngine,
          lastIntegrity: integrity
        });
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
    let summaryText = "";

    if (targets.length > 0 && settings.engine === "native_loop") {
      try {
        const out = await runWithModelFallback(targets, compactMessages, null, AbortSignal.timeout(15_000), {});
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

  return {
    startRun,
    abortRun,
    compactSession,
    decideTakeover,
    isRunning: (sessionId) => activeRuns.has(sessionId),
    activeRunCount: () => activeRuns.size
  };
}
