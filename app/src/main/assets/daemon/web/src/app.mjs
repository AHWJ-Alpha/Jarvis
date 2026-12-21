import { html, render, useEffect, useRef, useState } from "../vendor/preact-htm.mjs";
import { bootstrapApp, createNewSession, selectSession, setActiveTab, setTtsState, setVoiceRecordingState, showToast, subscribeStore, syncActiveSessionNow } from "./store.mjs";
import { DOCK_IDLE_HIDE_MS, shouldRevealDockOnSwipe } from "./dock-motion.mjs";
import { DEFAULT_ACCENT_COLOR, applyAccentColor } from "./theme.mjs";
import { AuthGate } from "./views/AuthGate.mjs";
import { ChatView } from "./views/ChatView.mjs";
import { PersonaView } from "./views/PersonaView.mjs";
import { SystemView } from "./views/SystemView.mjs";

const TABS = [
  { id: "chat", label: "对话" },
  { id: "persona", label: "伴侣" },
  { id: "system", label: "设置" }
];

function TabIcon({ id }) {
  switch (id) {
    case "chat":
      return html`<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M21 12a8.5 8.5 0 0 1-8.5 8.5c-1.5 0-2.9-.38-4.15-1.06L3 21l1.56-5.35A8.5 8.5 0 1 1 21 12Z"/></svg>`;
    case "persona":
      return html`<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 3l2.1 5.4L19.5 10l-5.4 1.6L12 17l-2.1-5.4L4.5 10l5.4-1.6L12 3Z"/><path d="M19 16l1 2.4L22.4 19l-2.4.6L19 22l-1-2.4L15.6 19l2.4-.6L19 16Z"/></svg>`;
    default:
      return html`<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="3.2"/><path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9c.26.6.79 1 1.41 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1Z"/></svg>`;
  }
}

function App() {
  const [state, setState] = useState(null);
  const [awake, setAwake] = useState(true);
  const [composerFocused, setComposerFocused] = useState(false);
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [bottomDockVisible, setBottomDockVisible] = useState(true);
  const [sessionBarVisible, setSessionBarVisible] = useState(true);
  const [chatHeaderBusy, setChatHeaderBusy] = useState(false);
  const [updateModal, setUpdateModal] = useState(null);
  const [updateProgress, setUpdateProgress] = useState(null);
  const [dragUi, setDragUi] = useState({ dragging: false, pos: 0, previewIdx: 0 });
  const dockRef = useRef(null);
  const stageRef = useRef(null);
  const bottomDockTimerRef = useRef(null);
  const sessionBarTimerRef = useRef(null);
  const swipeRef = useRef({ active: false, startX: 0, startY: 0, startTs: 0, triggered: false });
  const wheelRef = useRef({ accY: 0, startTs: 0, lastTs: 0 });
  const composerFocusedRef = useRef(false);
  composerFocusedRef.current = composerFocused;
  const dragMetaRef = useRef({ active: false, startX: 0, dragging: false, pos: 0, previewIdx: 0 });

  function clearBottomDockTimer() {
    if (bottomDockTimerRef.current) {
      clearTimeout(bottomDockTimerRef.current);
      bottomDockTimerRef.current = null;
    }
  }

  function clearSessionBarTimer() {
    if (sessionBarTimerRef.current) {
      clearTimeout(sessionBarTimerRef.current);
      sessionBarTimerRef.current = null;
    }
  }

  function scheduleBottomDockHide() {
    clearBottomDockTimer();
    bottomDockTimerRef.current = setTimeout(() => {
      bottomDockTimerRef.current = null;
      if (dragMetaRef.current.active) return;
      setBottomDockVisible(false);
    }, DOCK_IDLE_HIDE_MS);
  }

  function revealBottomDock() {
    if (composerFocusedRef.current) return;
    setBottomDockVisible(true);
    scheduleBottomDockHide();
  }

  function scheduleSessionBarHide() {
    clearSessionBarTimer();
    if (state?.activeTab !== "chat" || drawerOpen || chatHeaderBusy) return;
    sessionBarTimerRef.current = setTimeout(() => {
      sessionBarTimerRef.current = null;
      setSessionBarVisible(false);
    }, DOCK_IDLE_HIDE_MS);
  }

  function onSessionBarInteract() {
    if (!sessionBarVisible) setSessionBarVisible(true);
    scheduleSessionBarHide();
  }

  useEffect(() => {
    const unsub = subscribeStore(setState);
    if (typeof window !== "undefined" && window.JarvisNative?.getThemeInset) {
      try {
        const inset = JSON.parse(window.JarvisNative.getThemeInset());
        if (inset?.top !== undefined) document.documentElement.style.setProperty("--safe-top", `${inset.top}px`);
        if (inset?.bottom !== undefined) document.documentElement.style.setProperty("--safe-bottom", `${inset.bottom}px`);
        if (inset?.left !== undefined) document.documentElement.style.setProperty("--safe-left", `${inset.left}px`);
        if (inset?.right !== undefined) document.documentElement.style.setProperty("--safe-right", `${inset.right}px`);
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
    const onScrollReset = () => {
      if (window.scrollY || window.scrollX) window.scrollTo(0, 0);
    };
    window.addEventListener("scroll", onScrollReset, { passive: true });
    window.visualViewport?.addEventListener("resize", onScrollReset);
    window.visualViewport?.addEventListener("scroll", onScrollReset);
    const onUpdateInfo = (e) => {
      const info = e?.detail;
      if (!info || typeof info !== "object") return;
      if (info.hasUpdate && info.shouldPrompt) {
        setUpdateProgress(null);
        setUpdateModal(info);
      } else if (info.manualCheck) {
        showToast(info.ok ? `当前已是最新版本 v${info.currentVersion || ""}` : `检查更新失败：${info.error || "网络异常"}`);
      }
    };
    const onUpdateProgress = (e) => {
      const d = e?.detail;
      if (!d || typeof d !== "object") return;
      setUpdateProgress(d);
      if (d.stage === "error" && d.message) {
        showToast(`更新失败：${d.message}`, 4200);
      }
    };
    window.addEventListener("jarvis:update-info", onUpdateInfo);
    window.addEventListener("jarvis:update-progress", onUpdateProgress);
    window.addEventListener("jarvis:file", onFile);
    window.addEventListener("jarvis:composer-focus", onFocus);
    window.addEventListener("jarvis:resume", onResume);
    window.addEventListener("jarvis:voice-state", onVoiceState);
    window.addEventListener("jarvis:voice-level", onVoiceLevel);
    window.addEventListener("jarvis:tts-state", onTtsState);
    document.addEventListener("visibilitychange", onVis);
    bootstrapApp();
    if (typeof window !== "undefined" && typeof window.JarvisNative?.checkAppUpdate === "function") {
      setTimeout(() => {
        try { window.JarvisNative.checkAppUpdate(false); } catch {}
      }, 2200);
    }
    return () => {
      unsub();
      window.removeEventListener("scroll", onScrollReset);
      window.visualViewport?.removeEventListener("resize", onScrollReset);
      window.visualViewport?.removeEventListener("scroll", onScrollReset);
      window.removeEventListener("jarvis:update-info", onUpdateInfo);
      window.removeEventListener("jarvis:update-progress", onUpdateProgress);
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

  useEffect(() => {
    if (composerFocused) {
      clearBottomDockTimer();
      setBottomDockVisible(false);
    }
  }, [composerFocused]);

  useEffect(() => {
    if (!state?.ready || !state?.authenticated) return undefined;
    setBottomDockVisible(true);
    scheduleBottomDockHide();
    if (state.activeTab === "chat") {
      setSessionBarVisible(true);
    }
    return () => {
      clearBottomDockTimer();
    };
  }, [state?.ready, state?.authenticated, state?.activeTab]);

  useEffect(() => {
    if (!state?.ready || !state?.authenticated || state.activeTab !== "chat") {
      clearSessionBarTimer();
      return undefined;
    }
    if (drawerOpen || chatHeaderBusy) {
      clearSessionBarTimer();
      setSessionBarVisible(true);
      return undefined;
    }
    if (sessionBarVisible) {
      scheduleSessionBarHide();
    } else {
      clearSessionBarTimer();
    }
    return () => {
      clearSessionBarTimer();
    };
  }, [state?.ready, state?.authenticated, state?.activeTab, drawerOpen, chatHeaderBusy, sessionBarVisible]);

  useEffect(() => {
    if (!state?.ready || !state?.authenticated) return undefined;
    const stageEl = stageRef.current;
    if (!stageEl) return undefined;

    function shouldIgnoreTarget(target) {
      return Boolean(target?.closest?.(".bottom-nav, input, textarea, select, [contenteditable='true']"));
    }

    function beginGesture(x, y, target) {
      if (shouldIgnoreTarget(target)) {
        swipeRef.current.active = false;
        return;
      }
      swipeRef.current = { active: true, startX: x, startY: y, startTs: Date.now(), triggered: false };
    }

    function checkGesture(x, y) {
      const g = swipeRef.current;
      if (!g.active || g.triggered) return;
      const dx = x - g.startX;
      const dy = y - g.startY;
      const durationMs = Date.now() - g.startTs;
      if (shouldRevealDockOnSwipe({ dx, dy, durationMs })) {
        g.triggered = true;
        revealBottomDock();
      }
    }

    function endGesture(x, y) {
      const g = swipeRef.current;
      if (!g.active) return;
      if (!g.triggered && Number.isFinite(x) && Number.isFinite(y)) {
        checkGesture(x, y);
      }
      g.active = false;
      g.triggered = false;
    }

    const onTouchStart = (e) => {
      const t = e.touches?.[0];
      if (!t) return;
      beginGesture(t.clientX, t.clientY, e.target);
    };
    const onTouchMove = (e) => {
      const t = e.touches?.[0];
      if (!t) return;
      checkGesture(t.clientX, t.clientY);
    };
    const onTouchEnd = (e) => {
      const t = e.changedTouches?.[0];
      endGesture(t?.clientX, t?.clientY);
    };
    const onPointerDown = (e) => {
      if (e.pointerType === "touch") return;
      if (e.button && e.button !== 0) return;
      beginGesture(e.clientX, e.clientY, e.target);
    };
    const onPointerMove = (e) => {
      if (e.pointerType === "touch") return;
      checkGesture(e.clientX, e.clientY);
    };
    const onPointerUp = (e) => {
      if (e.pointerType === "touch") return;
      endGesture(e.clientX, e.clientY);
    };
    const onWheel = (e) => {
      if (shouldIgnoreTarget(e.target)) return;
      const now = Date.now();
      const w = wheelRef.current;
      if (now - w.lastTs > 220) {
        w.accY = 0;
        w.startTs = now;
      }
      w.lastTs = now;
      w.accY += e.deltaY || 0;
      if (shouldRevealDockOnSwipe({ dx: 0, dy: w.accY, durationMs: Math.max(16, now - w.startTs) })) {
        w.accY = 0;
        revealBottomDock();
      }
    };

    stageEl.addEventListener("touchstart", onTouchStart, { passive: true });
    stageEl.addEventListener("touchmove", onTouchMove, { passive: true });
    stageEl.addEventListener("touchend", onTouchEnd, { passive: true });
    stageEl.addEventListener("touchcancel", onTouchEnd, { passive: true });
    stageEl.addEventListener("pointerdown", onPointerDown, { passive: true });
    stageEl.addEventListener("pointermove", onPointerMove, { passive: true });
    stageEl.addEventListener("pointerup", onPointerUp, { passive: true });
    stageEl.addEventListener("pointercancel", onPointerUp, { passive: true });
    stageEl.addEventListener("wheel", onWheel, { passive: true });
    return () => {
      stageEl.removeEventListener("touchstart", onTouchStart);
      stageEl.removeEventListener("touchmove", onTouchMove);
      stageEl.removeEventListener("touchend", onTouchEnd);
      stageEl.removeEventListener("touchcancel", onTouchEnd);
      stageEl.removeEventListener("pointerdown", onPointerDown);
      stageEl.removeEventListener("pointermove", onPointerMove);
      stageEl.removeEventListener("pointerup", onPointerUp);
      stageEl.removeEventListener("pointercancel", onPointerUp);
      stageEl.removeEventListener("wheel", onWheel);
    };
  }, [state?.ready, state?.authenticated]);

  useEffect(() => {
    if (typeof window === "undefined" || !window.matchMedia) return;
    const mq = window.matchMedia("(prefers-color-scheme: light)");
    const onSchemeChange = () => {
      const themeMode = state?.settings?.themeMode || "follow";
      if (themeMode === "follow") {
        applyAccentColor(state?.settings?.accentColor || DEFAULT_ACCENT_COLOR, "follow");
      }
    };
    mq.addEventListener?.("change", onSchemeChange);
    return () => mq.removeEventListener?.("change", onSchemeChange);
  }, [state?.settings?.themeMode, state?.settings?.accentColor]);

  if (!state || !state.ready) {
    return html`
      <div class="app-shell is-awake">
        <div class="ambient-edge-glow"></div>
        <div class="ambient-bottom-aura"></div>
        <div class="auth-center">
          <div class="welcome-hero">
            <div class="hero-orb-ring">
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
        <div class="ambient-edge-glow"></div>
        <div class="ambient-bottom-aura"></div>
        <${AuthGate} />
      </div>
    `;
  }

  const isThinking = Object.keys(state.runningSessions || {}).length > 0;
  const activeIdx = Math.max(0, TABS.findIndex((t) => t.id === state.activeTab));
  const activeSession = state.sessions.find((s) => s.id === state.activeSessionId) || null;
  const visibleSessions = state.sessions.filter((s) => !s.archivedAt);
  const shellClasses = [
    "app-shell",
    awake ? "is-awake" : "",
    composerFocused ? "is-focused" : "",
    isThinking ? "is-thinking" : "",
    drawerOpen ? "drawer-open" : "",
    !bottomDockVisible ? "dock-hidden" : ""
  ].filter(Boolean).join(" ");

  async function onCreateSession() {
    const title = prompt("新对话名称", "新对话");
    if (title === null) return;
    await createNewSession({
      title: title.trim() || "新对话",
      workspace: activeSession?.workspace || "默认工作区"
    });
    setActiveTab("chat");
    setDrawerOpen(false);
  }

  function switchTab(tabId) {
    setDrawerOpen(false);
    setActiveTab(tabId);
  }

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
    clearBottomDockTimer();
    setBottomDockVisible(true);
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
      switchTab(targetTab.id);
    } else {
      scheduleBottomDockHide();
    }
  }

  function onTopbarClick() {
    if (state?.activeTab !== "chat") return;
    try { window.JarvisNative?.haptic?.("tick"); } catch {}
    setSessionBarVisible((v) => !v);
  }

  return html`
    <div class=${shellClasses}>
      <div class="ambient-edge-glow"></div>
      <div class="ambient-bottom-aura"></div>

      <aside class="session-panel ${drawerOpen ? "open" : ""}">
        <div class="row session-panel-head">
          <strong style="font-size:15px;">最近对话</strong>
          <span class="spacer"></span>
          <button class="btn sm primary" onClick=${onCreateSession}>+ 新建</button>
          <button class="btn sm session-close-btn" onClick=${() => setDrawerOpen(false)}>✕</button>
        </div>

        <div class="session-list">
          ${visibleSessions.map((s) => html`
            <div
              key=${s.id}
              class="session-item ${s.id === state.activeSessionId ? "active" : ""}"
              onClick=${() => {
                selectSession(s.id);
                setActiveTab("chat");
                setDrawerOpen(false);
              }}
            >
              <div class="row" style="justify-content:space-between;flex-wrap:nowrap;">
                <span style="font-weight:600;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${s.title}</span>
                <span class="muted" style="font-size:11px;flex-shrink:0;">${s.messageCount || 0} 条</span>
              </div>
            </div>
          `)}
        </div>
      </aside>

      <div ref=${stageRef} class="shell-stage">
        <div class="drawer-scrim ${drawerOpen ? "open" : ""}" onClick=${() => setDrawerOpen(false)}></div>

        <header
          class="topbar ${state.activeTab === "chat" && !sessionBarVisible ? "session-collapsed" : ""}"
          onClick=${onTopbarClick}
          title=${state.activeTab === "chat" ? "点击展开或收起会话栏" : ""}
        >
          <div class="brand">
            <div class="avatar-halo">
              <img class="brand-avatar" src="/assets/avatar.webp" alt="Jarvis" />
            </div>
            <span>${state.personaCore?.name || "Jarvis"}</span>
          </div>
          <div class="row">
            ${isThinking ? html`
              <div class="status-pill" title="正在流式思考">
                <span class="thinking-wave"><span></span><span></span><span></span></span>
                <span style="color:var(--accent);">思考中</span>
              </div>
            ` : !state.sseConnected ? html`
              <div class="status-pill" title="实时连接状态">
                <span class="status-dot warn"></span>
                <span>重连中</span>
              </div>
            ` : state.systemStatus && !state.systemStatus.bridgeReachable ? html`
              <div class="status-pill" title="服务连接状态">
                <span class="status-dot"></span>
                <span>服务离线</span>
              </div>
            ` : html`
              <div class="status-pill" title="服务在线">
                <span class="status-dot ok"></span>
                <span>在线</span>
              </div>
            `}
          </div>
        </header>

        <div class="body-layout">
          <nav class="rail-nav">
            ${TABS.map((t) => html`
              <button
                key=${t.id}
                class="nav-btn ${state.activeTab === t.id ? "active" : ""}"
                onClick=${() => switchTab(t.id)}
              >
                <span class="nav-icon"><${TabIcon} id=${t.id} /></span>
                <span>${t.label}</span>
              </button>
            `)}
          </nav>

          <main class="main-pane">
            <div key=${state.activeTab} class="tab-stage">
              ${state.activeTab === "persona"
                ? html`<${PersonaView} state=${state} />`
                : state.activeTab === "system"
                  ? html`<${SystemView} state=${state} />`
                  : html`<${ChatView}
                      state=${state}
                      drawerOpen=${drawerOpen}
                      onToggleDrawer=${() => setDrawerOpen((v) => !v)}
                      sessionBarVisible=${sessionBarVisible}
                      onSessionBarInteract=${onSessionBarInteract}
                      onSessionBarBusyChange=${setChatHeaderBusy}
                    />`}
            </div>
          </main>
        </div>

        <nav
          ref=${dockRef}
          class="bottom-nav ${dragUi.dragging ? "dragging" : ""} ${!bottomDockVisible ? "collapsed" : ""}"
          onPointerDown=${onDockPointerDown}
          onPointerMove=${onDockPointerMove}
          onPointerUp=${onDockPointerEnd}
          onPointerCancel=${onDockPointerEnd}
        >
          <div
            class="dock-pill"
            style="--tab-count:${TABS.length};--active-idx:${activeIdx};--drag-pos:${dragUi.dragging ? dragUi.pos : activeIdx};"
          ></div>
          ${TABS.map((t, i) => {
            const isActive = dragUi.dragging ? dragUi.previewIdx === i : state.activeTab === t.id;
            const btnClass = dragUi.dragging && isActive ? "nav-btn preview" : `nav-btn ${isActive ? "active" : ""}`;
            return html`
              <button
                key=${t.id}
                type="button"
                class=${btnClass}
                onClick=${() => { if (!dragMetaRef.current.dragging) switchTab(t.id); }}
              >
                <span class="nav-icon"><${TabIcon} id=${t.id} /></span>
                <span>${t.label}</span>
              </button>
            `;
          })}
        </nav>
      </div>

      ${updateModal ? (() => {
        const isDelta = updateModal.mode === "delta";
        const sizeMb = updateModal.downloadSizeBytes > 0
          ? `${(updateModal.downloadSizeBytes / (1024 * 1024)).toFixed(1)} MB`
          : "";
        const fullMb = updateModal.fullApkSizeBytes > 0
          ? `${(updateModal.fullApkSizeBytes / (1024 * 1024)).toFixed(0)} MB`
          : "";
        const busy = Boolean(updateProgress && updateProgress.stage !== "error");
        const pct = Math.max(0, Math.min(100, Number(updateProgress?.progress || 0)));
        return html`
          <div class="update-modal-scrim" onClick=${() => {
            if (!busy) {
              try { window.JarvisNative?.skipUpdateForToday?.(); } catch {}
              setUpdateModal(null);
            }
          }}>
            <div class="update-modal" onClick=${(e) => e.stopPropagation()}>
              <div class="row" style="justify-content:space-between;align-items:center;">
                <div class="row" style="gap:8px;align-items:center;">
                  <div class="avatar-halo" style="width:30px;height:30px;">
                    <img class="brand-avatar" src="/assets/avatar.webp" alt="Jarvis" />
                  </div>
                  <strong style="font-size:15px;">发现新版本 v${updateModal.latestVersion}</strong>
                </div>
                <span class="chip accent">${isDelta ? `增量更新${sizeMb ? ` · ${sizeMb}` : ""}` : `全量包${sizeMb ? ` · ${sizeMb}` : ""}`}</span>
              </div>
              <div class="muted" style="font-size:12px;">
                当前版本 v${updateModal.currentVersion}${isDelta && fullMb ? `（相比全量 ${fullMb} 省流合并）` : ""}
              </div>
              ${updateModal.releaseNotes ? html`
                <div class="update-modal-notes">${updateModal.releaseNotes}</div>
              ` : null}
              ${updateProgress ? html`
                <div class="update-progress-wrap">
                  <div class="row" style="justify-content:space-between;font-size:12px;">
                    <span>${updateProgress.message || "正在更新…"}</span>
                    <span>${pct}%</span>
                  </div>
                  <div class="update-progress-track">
                    <div class="update-progress-fill" style="width:${pct}%;"></div>
                  </div>
                </div>
              ` : null}
              <div class="row" style="justify-content:flex-end;gap:8px;margin-top:4px;">
                <button
                  type="button"
                  class="btn"
                  disabled=${busy}
                  onClick=${() => {
                    try { window.JarvisNative?.skipUpdateForToday?.(); } catch {}
                    setUpdateModal(null);
                    showToast("已暂时跳过，明天再提醒你");
                  }}
                >暂时跳过</button>
                <button
                  type="button"
                  class="btn primary"
                  disabled=${busy}
                  onClick=${() => {
                    try {
                      window.JarvisNative?.startAppUpdate?.(
                        updateModal.downloadUrl || "",
                        updateModal.mode || "full",
                        updateModal.expectedSha256 || "",
                        updateModal.latestVersion || ""
                      );
                    } catch {
                      showToast("无法启动更新");
                    }
                  }}
                >${busy ? "更新中…" : (isDelta ? "增量更新" : "立即更新")}</button>
              </div>
            </div>
          </div>
        `;
      })() : null}

      ${state.toast ? html`<div class="toast">${state.toast}</div>` : null}
    </div>
  `;
}

render(html`<${App} />`, document.getElementById("app"));
