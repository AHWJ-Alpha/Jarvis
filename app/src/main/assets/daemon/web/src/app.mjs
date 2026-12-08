import { html, render, useEffect, useRef, useState } from "../vendor/preact-htm.mjs";
import { bootstrapApp, setActiveTab, setTtsState, setVoiceRecordingState, showToast, subscribeStore, syncActiveSessionNow } from "./store.mjs";
import { AuthGate } from "./views/AuthGate.mjs";
import { ChatView } from "./views/ChatView.mjs";
import { WorkspaceView } from "./views/WorkspaceView.mjs";
import { PersonaView } from "./views/PersonaView.mjs";
import { MemoryView } from "./views/MemoryView.mjs";
import { SystemView } from "./views/SystemView.mjs";

const TABS = [
  { id: "chat", label: "对话" },
  { id: "workspaces", label: "工作区" },
  { id: "persona", label: "人格" },
  { id: "memory", label: "记忆" },
  { id: "system", label: "系统" }
];

function TabIcon({ id }) {
  switch (id) {
    case "chat":
      return html`<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M21 12a8.5 8.5 0 0 1-8.5 8.5c-1.5 0-2.9-.38-4.15-1.06L3 21l1.56-5.35A8.5 8.5 0 1 1 21 12Z"/></svg>`;
    case "workspaces":
      return html`<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="4" width="8" height="7" rx="2"/><rect x="13" y="4" width="8" height="7" rx="2"/><rect x="3" y="13" width="8" height="7" rx="2"/><rect x="13" y="13" width="8" height="7" rx="2"/></svg>`;
    case "persona":
      return html`<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 3l2.1 5.4L19.5 10l-5.4 1.6L12 17l-2.1-5.4L4.5 10l5.4-1.6L12 3Z"/><path d="M19 16l1 2.4L22.4 19l-2.4.6L19 22l-1-2.4L15.6 19l2.4-.6L19 16Z"/></svg>`;
    case "memory":
      return html`<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M9.5 4.5a3.5 3.5 0 0 0-3.4 4.3A3.5 3.5 0 0 0 5 15.5a3.5 3.5 0 0 0 4.5 3.8V4.5Z"/><path d="M14.5 4.5a3.5 3.5 0 0 1 3.4 4.3A3.5 3.5 0 0 1 19 15.5a3.5 3.5 0 0 1-4.5 3.8V4.5Z"/><path d="M9.5 10h5"/><path d="M9.5 14h5"/></svg>`;
    default:
      return html`<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="3.2"/><path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9c.26.6.79 1 1.41 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1Z"/></svg>`;
  }
}

function App() {
  const [state, setState] = useState(null);
  const [awake, setAwake] = useState(true);
  const [composerFocused, setComposerFocused] = useState(false);
  const [dragUi, setDragUi] = useState({ dragging: false, pos: 0, previewIdx: 0 });
  const dockRef = useRef(null);
  const dragMetaRef = useRef({ active: false, startX: 0, dragging: false, pos: 0, previewIdx: 0 });

  useEffect(() => {
    const unsub = subscribeStore(setState);
    if (typeof window !== "undefined" && window.JarvisNative?.getThemeInset) {
      try {
        const inset = JSON.parse(window.JarvisNative.getThemeInset());
        if (inset?.top) document.documentElement.style.setProperty("--safe-top", `${inset.top}px`);
        if (inset?.bottom) document.documentElement.style.setProperty("--safe-bottom", `${inset.bottom}px`);
      } catch {}
    }
    const onFile = (e) => {
      if (e?.detail?.name) showToast(`已选择文件：${e.detail.name}`);
    };
    const onFocus = (e) => {
      setComposerFocused(Boolean(e?.detail?.focused));
    };
    const onResume = () => {
      syncActiveSessionNow().catch(() => {});
    };
    const onVis = () => {
      if (typeof document !== "undefined" && !document.hidden) {
        syncActiveSessionNow().catch(() => {});
      }
    };
    const onVoiceState = (e) => {
      const d = e?.detail || {};
      const st = d.state || "idle";
      setVoiceRecordingState({
        state: st,
        level: Number(d.level || 0),
        durationMs: Number(d.durationMs || 0),
        message: d.message || ""
      });
      if (st === "error" && d.message) {
        showToast(d.message, 4200);
        setVoiceRecordingState({ state: "idle", level: 0, durationMs: 0 });
      }
    };
    const onVoiceLevel = (e) => {
      const d = e?.detail || {};
      setVoiceRecordingState({
        level: Number(d.level || 0),
        durationMs: Number(d.durationMs || 0)
      });
    };
    const onTtsState = (e) => {
      const d = e?.detail || {};
      const st = d.state || "idle";
      setTtsState({
        state: st,
        messageId: d.messageId || "",
        message: d.message || ""
      });
      if (st === "error" && d.message) {
        showToast(`语音播报失败：${d.message}`, 4000);
        setTtsState({ state: "idle", messageId: "", message: "" });
      }
    };
    window.addEventListener("jarvis:file", onFile);
    window.addEventListener("jarvis:composer-focus", onFocus);
    window.addEventListener("jarvis:resume", onResume);
    window.addEventListener("jarvis:voice-state", onVoiceState);
    window.addEventListener("jarvis:voice-level", onVoiceLevel);
    window.addEventListener("jarvis:tts-state", onTtsState);
    document.addEventListener("visibilitychange", onVis);
    bootstrapApp();
    return () => {
      unsub();
      window.removeEventListener("jarvis:file", onFile);
      window.removeEventListener("jarvis:composer-focus", onFocus);
      window.removeEventListener("jarvis:resume", onResume);
      window.removeEventListener("jarvis:voice-state", onVoiceState);
      window.removeEventListener("jarvis:voice-level", onVoiceLevel);
      window.removeEventListener("jarvis:tts-state", onTtsState);
      document.removeEventListener("visibilitychange", onVis);
    };
  }, []);

  useEffect(() => {
    setAwake(true);
    const timer = setTimeout(() => setAwake(false), 1600);
    return () => clearTimeout(timer);
  }, [state?.activeTab]);

  if (!state || !state.ready) {
    return html`
      <div class="app-shell is-awake">
        <div class="xiaoai-edge-glow"></div>
        <div class="xiaoai-bottom-aura"></div>
        <div class="auth-center">
          <div class="xiaoai-hero">
            <div class="xiaoai-orb-ring">
              <img src="/assets/avatar.webp" alt="Jarvis" />
            </div>
            <div class="muted">正在连接 Jarvis 核心守护进程...</div>
          </div>
        </div>
      </div>
    `;
  }

  if (!state.authenticated) {
    return html`
      <div class="app-shell is-awake">
        <div class="xiaoai-edge-glow"></div>
        <div class="xiaoai-bottom-aura"></div>
        <${AuthGate} />
      </div>
    `;
  }

  const isThinking = Object.keys(state.runningSessions || {}).length > 0;
  const activeIdx = Math.max(0, TABS.findIndex((t) => t.id === state.activeTab));
  const shellClasses = [
    "app-shell",
    awake ? "is-awake" : "",
    composerFocused ? "is-focused" : "",
    isThinking ? "is-thinking" : ""
  ].filter(Boolean).join(" ");

  function calcDockPos(clientX) {
    const el = dockRef.current;
    if (!el) return { pos: activeIdx, idx: activeIdx };
    const rect = el.getBoundingClientRect();
    const usableW = Math.max(1, rect.width - 10);
    const raw = ((clientX - rect.left - 5) / usableW) * TABS.length - 0.5;
    const pos = Math.max(0, Math.min(TABS.length - 1, raw));
    const idx = Math.max(0, Math.min(TABS.length - 1, Math.round(pos)));
    return { pos, idx };
  }

  function onDockPointerDown(e) {
    if (e.button && e.button !== 0) return;
    try { e.currentTarget.setPointerCapture?.(e.pointerId); } catch {}
    const { pos, idx } = calcDockPos(e.clientX);
    dragMetaRef.current = { active: true, startX: e.clientX, dragging: false, pos, previewIdx: idx };
  }

  function onDockPointerMove(e) {
    const meta = dragMetaRef.current;
    if (!meta.active) return;
    const { pos, idx } = calcDockPos(e.clientX);
    if (!meta.dragging && Math.abs(e.clientX - meta.startX) > 6) {
      meta.dragging = true;
    }
    if (meta.dragging) {
      if (idx !== meta.previewIdx) {
        try {
          if (window.JarvisNative?.haptic) window.JarvisNative.haptic("tick");
          else navigator.vibrate?.(8);
        } catch {}
      }
      meta.pos = pos;
      meta.previewIdx = idx;
      setDragUi({ dragging: true, pos, previewIdx: idx });
    }
  }

  function onDockPointerEnd(e) {
    const meta = dragMetaRef.current;
    if (!meta.active) return;
    try { e.currentTarget.releasePointerCapture?.(e.pointerId); } catch {}
    const { idx } = calcDockPos(e.clientX);
    const targetIdx = meta.dragging ? meta.previewIdx : idx;
    meta.active = false;
    meta.dragging = false;
    setDragUi({ dragging: false, pos: targetIdx, previewIdx: targetIdx });
    const targetTab = TABS[targetIdx];
    if (targetTab && targetTab.id !== state.activeTab) {
      try { window.JarvisNative?.haptic?.("click"); } catch {}
      setActiveTab(targetTab.id);
    }
  }

  return html`
    <div class=${shellClasses}>
      <div class="xiaoai-edge-glow"></div>
      <div class="xiaoai-bottom-aura"></div>

      <header class="topbar">
        <div class="brand">
          <div class="avatar-halo">
            <img class="brand-avatar" src="/assets/avatar.webp" alt="Jarvis" />
          </div>
          <span>Jarvis</span>
          <span class="chip accent">${state.personaCore?.name || "Jarvis"} v${state.personaCore?.version || 1}</span>
        </div>
        <div class="row">
          ${isThinking ? html`
            <div class="status-pill" title="正在流式思考">
              <span class="xiaoai-wave"><span></span><span></span><span></span></span>
              <span style="color:var(--accent);">思考中</span>
            </div>
          ` : html`
            <div class="status-pill" title="SSE 实时事件流状态">
              <span class="status-dot ${state.sseConnected ? "ok" : "warn"}"></span>
              <span>${state.sseConnected ? "实时已连" : "重连中"}</span>
            </div>
          `}
          ${state.systemStatus ? html`
            <span class="chip ${state.systemStatus.bridgeReachable ? "green" : "rose"}">${state.systemStatus.bridgeReachable ? "桥接正常" : "桥接离线"}</span>
          ` : null}
        </div>
      </header>

      <div class="body-layout">
        <nav class="rail-nav">
          ${TABS.map((t) => html`
            <button
              key=${t.id}
              class="nav-btn ${state.activeTab === t.id ? "active" : ""}"
              onClick=${() => setActiveTab(t.id)}
            >
              <span class="nav-icon"><${TabIcon} id=${t.id} /></span>
              <span>${t.label}</span>
            </button>
          `)}
        </nav>

        <main class="main-pane">
          <div key=${state.activeTab} class="tab-stage">
            ${state.activeTab === "chat" ? html`<${ChatView} state=${state} />` : null}
            ${state.activeTab === "workspaces" ? html`<${WorkspaceView} state=${state} />` : null}
            ${state.activeTab === "persona" ? html`<${PersonaView} state=${state} />` : null}
            ${state.activeTab === "memory" ? html`<${MemoryView} state=${state} />` : null}
            ${state.activeTab === "system" ? html`<${SystemView} state=${state} />` : null}
          </div>
        </main>
      </div>

      <nav
        ref=${dockRef}
        class="bottom-nav ${dragUi.dragging ? "dragging" : ""}"
        onPointerDown=${onDockPointerDown}
        onPointerMove=${onDockPointerMove}
        onPointerUp=${onDockPointerEnd}
        onPointerCancel=${onDockPointerEnd}
      >
        <div
          class="dock-pill"
          style="--active-idx:${activeIdx};--drag-pos:${dragUi.dragging ? dragUi.pos : activeIdx};"
        ></div>
        ${TABS.map((t, i) => {
          const isActive = dragUi.dragging ? dragUi.previewIdx === i : state.activeTab === t.id;
          const btnClass = dragUi.dragging && isActive ? "nav-btn preview" : `nav-btn ${isActive ? "active" : ""}`;
          return html`
            <button
              key=${t.id}
              type="button"
              class=${btnClass}
              onClick=${() => { if (!dragMetaRef.current.dragging) setActiveTab(t.id); }}
            >
              <span class="nav-icon"><${TabIcon} id=${t.id} /></span>
              <span>${t.label}</span>
            </button>
          `;
        })}
      </nav>

      ${state.toast ? html`<div class="toast">${state.toast}</div>` : null}
    </div>
  `;
}

render(html`<${App} />`, document.getElementById("app"));
