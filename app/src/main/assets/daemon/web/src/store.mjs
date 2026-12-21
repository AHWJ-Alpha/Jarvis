import { apiFetch, connectEventStream, setStoredToken, setUnauthorizedHandler } from "./api.mjs";
import { DEFAULT_ACCENT_COLOR, applyAccentColor } from "./theme.mjs";

const initialState = {
  ready: false,
  authenticated: false,
  sseConnected: false,
  activeTab: "chat",
  themeMode: "follow",
  sessions: [],
  activeSessionId: "",
  messagesBySession: {},
  rollingSummaryBySession: {},
  runningSessions: {},
  workspaces: [],
  personaCore: null,
  personaVersions: [],
  personaPolicy: null,
  worldBook: "",
  stateSnapshot: null,
  checkpoints: [],
  memories: [],
  includeSuperseded: false,
  schedulerTasks: [],
  settings: null,
  voiceStatus: null,
  voiceRecording: { state: "idle", level: 0, durationMs: 0, message: "" },
  ttsState: { state: "idle", messageId: "", message: "" },
  systemStatus: null,
  driftAlerts: {},
  pairCodeInfo: null,
  toast: ""
};

let state = { ...initialState };
const listeners = new Set();
let disconnectSse = null;
let toastTimer = null;

function notify() {
  for (const fn of listeners) {
    try { fn(state); } catch {}
  }
}

export function subscribeStore(fn) {
  listeners.add(fn);
  fn(state);
  return () => listeners.delete(fn);
}

export function getState() {
  return state;
}

function patchState(partial) {
  state = { ...state, ...partial };
  notify();
}

export function showToast(msg, durationMs = 2600) {
  if (toastTimer) clearTimeout(toastTimer);
  patchState({ toast: String(msg || "") });
  if (msg) {
    toastTimer = setTimeout(() => patchState({ toast: "" }), durationMs);
  }
}

function ensureSessionMessages(sessionId) {
  return Array.isArray(state.messagesBySession[sessionId]) ? state.messagesBySession[sessionId] : [];
}

function upsertMsgInSession(sessionId, msg) {
  if (!sessionId || !msg?.id) return;
  const current = ensureSessionMessages(sessionId);
  const idx = current.findIndex((m) => m.id === msg.id);
  const next = idx >= 0
    ? current.map((m, i) => (i === idx ? { ...m, ...msg } : m))
    : [...current, msg];
  patchState({
    messagesBySession: { ...state.messagesBySession, [sessionId]: next }
  });
}

function applyDeltaInSession(sessionId, messageId, runId, field, delta) {
  if (!sessionId || !messageId) return;
  const current = ensureSessionMessages(sessionId);
  const idx = current.findIndex((m) => m.id === messageId);
  if (idx >= 0) {
    const prev = current[idx];
    const next = current.map((m, i) =>
      i === idx ? { ...m, [field]: `${m[field] || ""}${delta}`, status: "streaming" } : m
    );
    patchState({ messagesBySession: { ...state.messagesBySession, [sessionId]: next } });
  } else {
    upsertMsgInSession(sessionId, {
      id: messageId,
      runId,
      role: "assistant",
      content: field === "content" ? delta : "",
      thinking: field === "thinking" ? delta : "",
      toolCalls: [],
      status: "streaming",
      createdAt: Date.now()
    });
  }
}

function handleSseEvent(eventName, payload) {
  const sid = payload?.sessionId || payload?.data?.sessionId || "";
  const data = payload?.data || {};

  switch (eventName) {
    case "active_session_changed":
      if (data.sessionId && data.sessionId !== state.activeSessionId) {
        patchState({ activeSessionId: data.sessionId });
        loadSessionMessages(data.sessionId).catch(() => {});
      }
      break;
    case "user_message":
      if (sid && data.message) {
        upsertMsgInSession(sid, data.message);
        if (!state.sessions.some((s) => s.id === sid)) {
          apiFetch("/api/sessions?includeArchived=true")
            .then((res) => patchState({ sessions: res.sessions || [] }))
            .catch(() => {});
        }
      }
      break;
    case "run_start":
      if (sid) {
        patchState({ runningSessions: { ...state.runningSessions, [sid]: data.runId || true } });
        upsertMsgInSession(sid, {
          id: data.messageId,
          runId: data.runId,
          role: "assistant",
          content: "",
          thinking: "",
          toolCalls: [],
          status: "streaming",
          createdAt: Date.now()
        });
      }
      break;
    case "thinking_delta":
      applyDeltaInSession(sid, data.messageId, data.runId, "thinking", data.delta || "");
      break;
    case "token_delta":
      applyDeltaInSession(sid, data.messageId, data.runId, "content", data.delta || "");
      break;
    case "tool_call":
      if (sid && data.messageId) {
        const list = ensureSessionMessages(sid);
        const target = list.find((m) => m.id === data.messageId);
        const prevCalls = Array.isArray(target?.toolCalls) ? target.toolCalls : [];
        if (!prevCalls.some((c) => c.id === data.toolCallId)) {
          upsertMsgInSession(sid, {
            id: data.messageId,
            runId: data.runId,
            role: "assistant",
            toolCalls: [...prevCalls, { id: data.toolCallId, name: data.name, args: data.args, ok: null }]
          });
        }
      }
      break;
    case "tool_result":
      if (sid && data.messageId) {
        const list = ensureSessionMessages(sid);
        const target = list.find((m) => m.id === data.messageId);
        const prevCalls = Array.isArray(target?.toolCalls) ? target.toolCalls : [];
        upsertMsgInSession(sid, {
          id: data.messageId,
          role: "assistant",
          toolCalls: prevCalls.map((c) =>
            c.id === data.toolCallId ? { ...c, ok: Boolean(data.result?.ok !== false), result: data.result } : c
          )
        });
      }
      break;
    case "run_steered":
      showToast(data.mode === "inject" ? "已插入中途调整指令" : "已按新指令切换继续");
      break;
    case "message_done":
    case "run_aborted":
    case "run_error":
      if (sid) {
        const currentRunId = state.runningSessions[sid];
        const shouldClearRunning = !data.superseded && (!data.runId || !currentRunId || currentRunId === data.runId || currentRunId === true);
        if (shouldClearRunning) {
          const nextRun = { ...state.runningSessions };
          delete nextRun[sid];
          patchState({ runningSessions: nextRun });
        }
        if (data.message) upsertMsgInSession(sid, data.message);
        if (!state.sessions.some((s) => s.id === sid)) {
          apiFetch("/api/sessions?includeArchived=true")
            .then((res) => patchState({ sessions: res.sessions || [] }))
            .catch(() => {});
        }
        if (
          eventName === "message_done" &&
          sid === state.activeSessionId &&
          data.message?.role === "assistant" &&
          data.message?.content &&
          state.settings?.voiceAutoSpeak
        ) {
          speakMessage(data.message.content, data.message.id).catch(() => {});
        }
      }
      break;
    case "voice_model_status":
      if (payload?.data) {
        patchState({
          voiceStatus: {
            ...(state.voiceStatus || {}),
            offlineAsr: payload.data
          }
        });
      }
      break;
    case "drift_alert":
      if (sid && data.integrity) {
        patchState({
          driftAlerts: { ...state.driftAlerts, [sid]: data.integrity }
        });
      }
      break;
    case "state_updated":
      refreshPersonaAndState().catch(() => {});
      break;
    case "memory_updated":
      refreshMemories().catch(() => {});
      break;
    case "workspace_updated":
      refreshWorkspaces().catch(() => {});
      apiFetch("/api/sessions?includeArchived=true")
        .then((res) => patchState({ sessions: res.sessions || [] }))
        .catch(() => {});
      break;
    case "device_event":
      refreshStateOnly().catch(() => {});
      break;
    case "scheduler_triggered":
      refreshScheduler().catch(() => {});
      if (data.task?.title) showToast(`定时提醒已触发：${data.task.title}`);
      break;
    case "session_compacted":
      if (sid) loadSessionMessages(sid).catch(() => {});
      refreshPersonaAndState().catch(() => {});
      showToast("已自动整理较早对话记录");
      break;
    case "skill_drafted":
      if (data.skill?.title) {
        showToast(data.updated ? `已更新技能草稿：${data.skill.title}` : `新学到技能（待确认）：${data.skill.title}`, 4200);
      }
      if (typeof window !== "undefined") {
        window.dispatchEvent(new CustomEvent("jarvis:skills-updated", { detail: data }));
      }
      break;
    case "skill_status_changed":
      if (data.skill?.status === "active") {
        showToast(`技能已晋升为常用：${data.skill.title || data.skill.id}`);
      } else if (data.skill?.status === "disabled" && data.skill?.disabledReason === "consecutive_failures") {
        showToast(`技能连续失败已自动停用：${data.skill.title || data.skill.id}`, 4200);
      }
      if (typeof window !== "undefined") {
        window.dispatchEvent(new CustomEvent("jarvis:skills-updated", { detail: data }));
      }
      break;
    default:
      break;
  }
}

function startSse() {
  if (disconnectSse) disconnectSse();
  disconnectSse = connectEventStream({
    onStatusChange: (connected) => patchState({ sseConnected: connected }),
    onEvent: handleSseEvent,
    onResync: () => {
      if (state.activeSessionId) loadSessionMessages(state.activeSessionId).catch(() => {});
      refreshAll().catch(() => {});
    }
  });
}

setUnauthorizedHandler(() => {
  if (disconnectSse) { disconnectSse(); disconnectSse = null; }
  patchState({ authenticated: false, ready: true, sseConnected: false });
});

export async function bootstrapApp() {
  try {
    await refreshAll();
    patchState({ authenticated: true, ready: true });
    startSse();
  } catch (err) {
    if (err?.status === 401) {
      patchState({ authenticated: false, ready: true });
    } else {
      patchState({ ready: true });
      showToast(`连接守护进程失败：${err?.message || "请检查服务状态"}`);
    }
  }
}

function resolveEffectiveThemeMode(themeMode) {
  const mode = String(themeMode || "follow").trim().toLowerCase();
  if (mode === "light" || mode === "dark") return mode;
  try {
    if (typeof window !== "undefined" && window.matchMedia?.("(prefers-color-scheme: light)")?.matches) {
      return "light";
    }
  } catch {}
  return "dark";
}

function syncNativeTheme(themeMode) {
  try {
    const effective = resolveEffectiveThemeMode(themeMode);
    if (typeof window !== "undefined" && typeof window.JarvisNative?.setThemeMode === "function") {
      window.JarvisNative.setThemeMode(effective);
    }
  } catch {}
}

export async function refreshAll() {
  const [
    sysRes,
    sessRes,
    wsRes,
    coreRes,
    versRes,
    polRes,
    wbRes,
    stRes,
    cpRes,
    memRes,
    schRes,
    setRes,
    voiceRes
  ] = await Promise.all([
    apiFetch("/api/system/status"),
    apiFetch("/api/sessions?includeArchived=true"),
    apiFetch("/api/workspaces?includeArchived=true"),
    apiFetch("/api/persona/core"),
    apiFetch("/api/persona/core/versions"),
    apiFetch("/api/persona/policy"),
    apiFetch("/api/persona/worldbook"),
    apiFetch("/api/state"),
    apiFetch("/api/persona/checkpoints"),
    apiFetch(`/api/memories?includeSuperseded=${state.includeSuperseded}`),
    apiFetch("/api/scheduler/tasks?includeCompleted=true"),
    apiFetch("/api/settings"),
    apiFetch("/api/voice/status").catch(() => null)
  ]);

  const sessions = sessRes.sessions || [];
  const activeId = sessions.some((s) => s.id === sessRes.activeSessionId)
    ? sessRes.activeSessionId
    : (sessions.some((s) => s.id === state.activeSessionId)
        ? state.activeSessionId
        : (sessions.find((s) => !s.archivedAt)?.id || sessions[0]?.id || ""));

  const themeMode = setRes.settings?.themeMode || "follow";
  const accentColor = setRes.settings?.accentColor || DEFAULT_ACCENT_COLOR;
  if (typeof document !== "undefined") {
    document.documentElement.setAttribute("data-theme", themeMode);
  }
  applyAccentColor(accentColor, themeMode);
  syncNativeTheme(themeMode);

  patchState({
    systemStatus: sysRes,
    sessions,
    activeSessionId: activeId,
    workspaces: wsRes.workspaces || [],
    personaCore: coreRes.core,
    personaVersions: versRes.versions || [],
    personaPolicy: polRes.policy,
    worldBook: wbRes.worldBook || "",
    stateSnapshot: stRes,
    checkpoints: cpRes.checkpoints || [],
    memories: memRes.memories || [],
    schedulerTasks: schRes.tasks || [],
    settings: setRes.settings,
    voiceStatus: voiceRes || state.voiceStatus,
    themeMode
  });

  if (activeId) {
    await loadSessionMessages(activeId);
  }
}

export async function loadSessionMessages(sessionId) {
  const res = await apiFetch(`/api/sessions/${encodeURIComponent(sessionId)}/messages?limit=80`);
  patchState({
    messagesBySession: { ...state.messagesBySession, [sessionId]: res.messages || [] },
    rollingSummaryBySession: { ...state.rollingSummaryBySession, [sessionId]: res.rollingSummary || "" }
  });
}

export async function syncActiveSessionNow() {
  if (!state.authenticated) return;
  const sessRes = await apiFetch("/api/sessions?includeArchived=true");
  const sessions = sessRes.sessions || [];
  const targetId = sessions.some((s) => s.id === sessRes.activeSessionId)
    ? sessRes.activeSessionId
    : (sessions.some((s) => s.id === state.activeSessionId)
        ? state.activeSessionId
        : (sessions.find((s) => !s.archivedAt)?.id || sessions[0]?.id || ""));
  patchState({ sessions, activeSessionId: targetId });
  if (targetId) await loadSessionMessages(targetId);
}

export async function selectSession(sessionId) {
  apiFetch("/api/sessions/active", { method: "PUT", body: { sessionId } }).catch(() => {});
  patchState({ activeSessionId: sessionId });
  await loadSessionMessages(sessionId);
}

export async function createNewSession({ title = "新对话", workspace = "默认工作区" } = {}) {
  const res = await apiFetch("/api/sessions", { method: "POST", body: { title, workspace, activate: true } });
  const list = [res.session, ...state.sessions.filter((s) => s.id !== res.session.id)];
  patchState({ sessions: list, activeSessionId: res.session.id });
  await loadSessionMessages(res.session.id);
  return res.session;
}

export async function updateSessionMeta(id, patch) {
  await apiFetch(`/api/sessions/${encodeURIComponent(id)}`, { method: "PATCH", body: patch });
  const sessRes = await apiFetch("/api/sessions?includeArchived=true");
  patchState({ sessions: sessRes.sessions || [] });
}

export async function deleteSessionById(id) {
  const delRes = await apiFetch(`/api/sessions/${encodeURIComponent(id)}`, { method: "DELETE" });
  const sessRes = await apiFetch("/api/sessions?includeArchived=true");
  const next = sessRes.sessions || [];
  const nextActive = state.activeSessionId === id
    ? (delRes?.activeSessionId || sessRes.activeSessionId || next[0]?.id || "")
    : state.activeSessionId;
  patchState({ sessions: next, activeSessionId: nextActive });
  if (nextActive) await loadSessionMessages(nextActive);
}

export async function sendChatMessage(sessionId, text, { mode = "auto" } = {}) {
  return await apiFetch(`/api/sessions/${encodeURIComponent(sessionId)}/chat`, {
    method: "POST",
    body: { text, mode, source: typeof window !== "undefined" && window.JarvisNative ? "app" : "web" }
  });
}

export async function abortSessionRun(sessionId) {
  await apiFetch(`/api/sessions/${encodeURIComponent(sessionId)}/abort`, { method: "POST" });
}

export async function compactSessionNow(sessionId) {
  await apiFetch(`/api/sessions/${encodeURIComponent(sessionId)}/compact`, { method: "POST", body: {} });
  await loadSessionMessages(sessionId);
  await refreshPersonaAndState();
  showToast("历史对话已折叠归档");
}

export async function refreshPersonaAndState() {
  const [coreRes, versRes, polRes, wbRes, stRes, cpRes] = await Promise.all([
    apiFetch("/api/persona/core"),
    apiFetch("/api/persona/core/versions"),
    apiFetch("/api/persona/policy"),
    apiFetch("/api/persona/worldbook"),
    apiFetch("/api/state"),
    apiFetch("/api/persona/checkpoints")
  ]);
  patchState({
    personaCore: coreRes.core,
    personaVersions: versRes.versions || [],
    personaPolicy: polRes.policy,
    worldBook: wbRes.worldBook || "",
    stateSnapshot: stRes,
    checkpoints: cpRes.checkpoints || []
  });
}

export async function refreshStateOnly() {
  const stRes = await apiFetch("/api/state");
  patchState({ stateSnapshot: stRes });
}

export async function refreshMemories(includeSuperseded = state.includeSuperseded) {
  const res = await apiFetch(`/api/memories?includeSuperseded=${includeSuperseded}`);
  patchState({ memories: res.memories || [], includeSuperseded });
}

export async function refreshScheduler() {
  const res = await apiFetch("/api/scheduler/tasks?includeCompleted=true");
  patchState({ schedulerTasks: res.tasks || [] });
}

export async function refreshWorkspaces() {
  const res = await apiFetch("/api/workspaces?includeArchived=true");
  patchState({ workspaces: res.workspaces || [] });
}

export async function refreshSystemAndSettings() {
  const [sysRes, setRes, stRes, voiceRes] = await Promise.all([
    apiFetch("/api/system/status"),
    apiFetch("/api/settings"),
    apiFetch("/api/state").catch(() => null),
    apiFetch("/api/voice/status").catch(() => null)
  ]);
  const themeMode = setRes.settings?.themeMode || "follow";
  const accentColor = setRes.settings?.accentColor || DEFAULT_ACCENT_COLOR;
  if (typeof document !== "undefined") {
    document.documentElement.setAttribute("data-theme", themeMode);
  }
  applyAccentColor(accentColor, themeMode);
  syncNativeTheme(themeMode);
  patchState({
    systemStatus: sysRes,
    settings: setRes.settings,
    ...(stRes ? { stateSnapshot: stRes } : {}),
    voiceStatus: voiceRes || state.voiceStatus,
    themeMode
  });
}

let webAudioPlayer = null;
let webAudioUrl = "";

export function setVoiceRecordingState(patch) {
  patchState({ voiceRecording: { ...state.voiceRecording, ...patch } });
}

export function setTtsState(patch) {
  patchState({ ttsState: { ...state.ttsState, ...patch } });
}

export async function refreshVoiceStatus() {
  const res = await apiFetch("/api/voice/status");
  patchState({ voiceStatus: res });
  return res;
}

export async function speakMessage(text, messageId = "") {
  const clean = String(text || "").trim();
  if (!clean) return;
  const bridge = typeof window !== "undefined" ? window.JarvisNative : null;
  if (bridge && typeof bridge.speakText === "function") {
    bridge.speakText(clean, String(messageId || ""));
    return;
  }
  stopSpeakingNow();
  patchState({ ttsState: { state: "loading", messageId: String(messageId || ""), message: "正在合成语音…" } });
  try {
    const res = await apiFetch("/api/voice/speak", {
      method: "POST",
      body: { text: clean }
    });
    if (res.useNativeTts) {
      if (typeof speechSynthesis !== "undefined") {
        const u = new SpeechSynthesisUtterance(res.text || clean);
        u.lang = "zh-CN";
        u.onend = () => patchState({ ttsState: { state: "idle", messageId: "", message: "" } });
        patchState({ ttsState: { state: "playing", messageId: String(messageId || ""), message: "browser" } });
        speechSynthesis.speak(u);
      } else {
        patchState({ ttsState: { state: "idle", messageId: "", message: "" } });
      }
      return;
    }
    const raw = atob(res.audioBase64 || "");
    const bytes = new Uint8Array(raw.length);
    for (let i = 0; i < raw.length; i++) bytes[i] = raw.charCodeAt(i);
    const blob = new Blob([bytes], { type: res.mimeType || "audio/mpeg" });
    webAudioUrl = URL.createObjectURL(blob);
    webAudioPlayer = new Audio(webAudioUrl);
    webAudioPlayer.onended = () => stopSpeakingNow();
    webAudioPlayer.onerror = () => {
      stopSpeakingNow();
      showToast("浏览器音频播放失败");
    };
    patchState({ ttsState: { state: "playing", messageId: String(messageId || ""), message: res.provider || "edge" } });
    await webAudioPlayer.play();
  } catch (err) {
    stopSpeakingNow();
    showToast(err?.message || "语音合成失败");
  }
}

export function stopSpeakingNow() {
  const bridge = typeof window !== "undefined" ? window.JarvisNative : null;
  if (bridge && typeof bridge.stopSpeaking === "function") {
    try { bridge.stopSpeaking(); } catch {}
  }
  try {
    if (webAudioPlayer) {
      webAudioPlayer.pause();
      webAudioPlayer = null;
    }
    if (webAudioUrl) {
      URL.revokeObjectURL(webAudioUrl);
      webAudioUrl = "";
    }
    if (typeof speechSynthesis !== "undefined") {
      speechSynthesis.cancel();
    }
  } catch {}
  patchState({ ttsState: { state: "idle", messageId: "", message: "" } });
}

export async function installOfflineVoiceModel() {
  const res = await apiFetch("/api/voice/offline-model/install", { method: "POST", body: {} });
  if (res?.offlineAsr) {
    patchState({ voiceStatus: { ...(state.voiceStatus || {}), offlineAsr: res.offlineAsr } });
  }
  return res;
}

export async function removeOfflineVoiceModel() {
  const res = await apiFetch("/api/voice/offline-model", { method: "DELETE" });
  if (res?.offlineAsr) {
    patchState({ voiceStatus: { ...(state.voiceStatus || {}), offlineAsr: res.offlineAsr } });
  }
  return res;
}

let browserCapture = null;

function encodeWav16k(floatSamples, inputSampleRate) {
  const targetRate = 16000;
  const ratio = inputSampleRate / targetRate;
  const outLen = Math.max(1, Math.floor(floatSamples.length / ratio));
  const buf = new ArrayBuffer(44 + outLen * 2);
  const view = new DataView(buf);
  const writeStr = (off, s) => { for (let i = 0; i < s.length; i++) view.setUint8(off + i, s.charCodeAt(i)); };
  writeStr(0, "RIFF");
  view.setUint32(4, 36 + outLen * 2, true);
  writeStr(8, "WAVEfmt ");
  view.setUint32(16, 16, true);
  view.setUint16(20, 1, true);
  view.setUint16(22, 1, true);
  view.setUint32(24, targetRate, true);
  view.setUint32(28, targetRate * 2, true);
  view.setUint16(32, 2, true);
  view.setUint16(34, 16, true);
  writeStr(36, "data");
  view.setUint32(40, outLen * 2, true);
  let off = 44;
  for (let i = 0; i < outLen; i++) {
    const sample = Math.max(-1, Math.min(1, floatSamples[Math.floor(i * ratio)] || 0));
    view.setInt16(off, sample < 0 ? sample * 0x8000 : sample * 0x7fff, true);
    off += 2;
  }
  return new Uint8Array(buf);
}

export async function startBrowserVoiceCapture() {
  if (browserCapture) {
    await stopBrowserVoiceCapture();
    return;
  }
  if (!navigator?.mediaDevices?.getUserMedia) {
    showToast("当前浏览器不支持麦克风采集");
    return;
  }
  stopSpeakingNow();
  try {
    const stream = await navigator.mediaDevices.getUserMedia({ audio: true });
    const AudioCtx = window.AudioContext || window.webkitAudioContext;
    const ctx = new AudioCtx();
    const src = ctx.createMediaStreamSource(stream);
    const proc = ctx.createScriptProcessor(4096, 1, 1);
    const chunks = [];
    const startAt = Date.now();
    let lastEmit = 0;
    proc.onaudioprocess = (ev) => {
      const ch = ev.inputBuffer.getChannelData(0);
      chunks.push(new Float32Array(ch));
      const now = Date.now();
      if (now - lastEmit >= 80) {
        lastEmit = now;
        let sum = 0;
        for (let i = 0; i < ch.length; i++) sum += ch[i] * ch[i];
        const lv = Math.min(1, Math.sqrt(sum / Math.max(1, ch.length)) * 4.2);
        patchState({ voiceRecording: { state: "recording", level: lv, durationMs: now - startAt, message: "" } });
      }
    };
    src.connect(proc);
    proc.connect(ctx.destination);
    browserCapture = { stream, ctx, src, proc, chunks, startAt };
    patchState({ voiceRecording: { state: "recording", level: 0, durationMs: 0, message: "" } });
  } catch (err) {
    patchState({ voiceRecording: { state: "error", level: 0, durationMs: 0, message: err?.message || "无法打开麦克风" } });
    showToast(err?.message || "无法打开麦克风");
  }
}

export async function stopBrowserVoiceCapture() {
  const cap = browserCapture;
  if (!cap) return;
  browserCapture = null;
  const durationMs = Date.now() - cap.startAt;
  try {
    cap.proc.disconnect();
    cap.src.disconnect();
    cap.stream.getTracks().forEach((t) => t.stop());
  } catch {}
  const sampleRate = cap.ctx.sampleRate || 48000;
  try { await cap.ctx.close(); } catch {}

  const totalLen = cap.chunks.reduce((s, c) => s + c.length, 0);
  const merged = new Float32Array(totalLen);
  let offset = 0;
  for (const c of cap.chunks) {
    merged.set(c, offset);
    offset += c.length;
  }
  const wav = encodeWav16k(merged, sampleRate);
  if (wav.length <= 3200) {
    patchState({ voiceRecording: { state: "idle", level: 0, durationMs: 0, message: "" } });
    showToast("录音时间太短，请再试一次");
    return;
  }
  patchState({ voiceRecording: { state: "transcribing", level: 0, durationMs, message: "" } });
  try {
    let bin = "";
    for (let i = 0; i < wav.length; i++) bin += String.fromCharCode(wav[i]);
    const res = await apiFetch("/api/voice/transcribe", {
      method: "POST",
      body: { audioBase64: btoa(bin), mimeType: "audio/wav", filename: "browser.wav" }
    });
    patchState({ voiceRecording: { state: "idle", level: 0, durationMs: 0, message: "" } });
    if (res.ok && res.text) {
      window.dispatchEvent(new CustomEvent("jarvis:voice", { detail: { text: res.text, provider: res.provider } }));
    } else {
      showToast(res.hint || res.error || "未识别到语音内容", 4000);
    }
  } catch (err) {
    patchState({ voiceRecording: { state: "idle", level: 0, durationMs: 0, message: "" } });
    showToast(err?.message || "语音转写失败", 4000);
  }
}

export function cancelBrowserVoiceCapture() {
  const cap = browserCapture;
  browserCapture = null;
  if (cap) {
    try {
      cap.proc.disconnect();
      cap.src.disconnect();
      cap.stream.getTracks().forEach((t) => t.stop());
      cap.ctx.close();
    } catch {}
  }
  patchState({ voiceRecording: { state: "idle", level: 0, durationMs: 0, message: "" } });
}

export function setActiveTab(tab) {
  patchState({ activeTab: tab });
}

export function dismissDriftAlert(sessionId) {
  const next = { ...state.driftAlerts };
  delete next[sessionId];
  patchState({ driftAlerts: next });
}

export async function pairWithCode(code) {
  const res = await apiFetch("/api/auth/pair", {
    method: "POST",
    body: { code },
    retryAuth: false
  });
  setStoredToken(res.token);
  await bootstrapApp();
}

export async function loginWithToken(token) {
  setStoredToken(token);
  await bootstrapApp();
}

export async function issuePairCode() {
  const res = await apiFetch("/api/auth/pair-code", { method: "POST" });
  patchState({ pairCodeInfo: res });
  return res;
}
