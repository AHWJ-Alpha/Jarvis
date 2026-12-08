import { html, useEffect, useRef, useState } from "../../vendor/preact-htm.mjs";
import { apiFetch } from "../api.mjs";
import { renderMarkdown } from "../markdown.mjs";
import {
  abortSessionRun,
  cancelBrowserVoiceCapture,
  compactSessionNow,
  createNewSession,
  deleteSessionById,
  dismissDriftAlert,
  refreshSystemAndSettings,
  selectSession,
  sendChatMessage,
  showToast,
  speakMessage,
  startBrowserVoiceCapture,
  stopBrowserVoiceCapture,
  stopSpeakingNow,
  updateSessionMeta
} from "../store.mjs";

const HERO_PROMPTS = [
  "现在几点、电量多少，顺便轻轻震动一下喵",
  "看看我现在屏幕上有什么内容",
  "查一下今天的记忆状态与检查点",
  "陪我聊两句，今天有点累了"
];

function PlusIcon() {
  return html`<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round"><path d="M12 5v14M5 12h14"/></svg>`;
}

function MicIcon() {
  return html`<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="9" y="2.5" width="6" height="11" rx="3"/><path d="M5 10.5a7 7 0 0 0 14 0"/><path d="M12 17.5V21.5"/><path d="M8.5 21.5h7"/></svg>`;
}

function SendIcon() {
  return html`<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.3" stroke-linecap="round" stroke-linejoin="round"><path d="M12 19V5"/><path d="m6 11 6-6 6 6"/></svg>`;
}

function StopIcon() {
  return html`<svg width="16" height="16" viewBox="0 0 24 24" fill="currentColor"><rect x="6" y="6" width="12" height="12" rx="3"/></svg>`;
}

function SpeakerIcon() {
  return html`<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round"><polygon points="11 5 6 9 2 9 2 15 6 15 11 19 11 5"/><path d="M15.54 8.46a5 5 0 0 1 0 7.07"/><path d="M19.07 4.93a10 10 0 0 1 0 14.14"/></svg>`;
}

function formatDurationMs(ms) {
  const totalSec = Math.max(0, Math.floor(Number(ms || 0) / 1000));
  const m = String(Math.floor(totalSec / 60)).padStart(2, "0");
  const s = String(totalSec % 60).padStart(2, "0");
  return `${m}:${s}`;
}

const SOURCE_LABELS = {
  app: "应用",
  floating: "悬浮窗",
  popup: "弹窗",
  jealousy: "吃醋弹窗",
  proactive: "主动互动",
  bubble: "气泡",
  web: "网页",
  scheduler: "定时"
};

function formatSourceLabel(src) {
  const key = String(src || "").trim().toLowerCase();
  return SOURCE_LABELS[key] || (src ? String(src) : "应用");
}

export function ChatView({ state }) {
  const [input, setInput] = useState("");
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [actionsOpen, setActionsOpen] = useState(false);
  const [wsFilter, setWsFilter] = useState("*");
  const [showArchived, setShowArchived] = useState(false);
  const msgEndRef = useRef(null);
  const voiceCtxRef = useRef({ sessionId: "", isRunning: false, autoSend: false });
  const holdVoiceRef = useRef({ pressed: false, timer: null, held: false, suppressClickUntil: 0 });
  const [holdMode, setHoldMode] = useState(false);

  const activeSession = state.sessions.find((s) => s.id === state.activeSessionId) || null;
  const messages = state.messagesBySession[state.activeSessionId] || [];
  const rollingSummary = state.rollingSummaryBySession[state.activeSessionId] || "";
  const isRunning = Boolean(state.runningSessions[state.activeSessionId]);
  const drift = state.driftAlerts[state.activeSessionId] || null;
  const autoSpeak = Boolean(state.settings?.voiceAutoSpeak);
  const voiceRec = state.voiceRecording || { state: "idle", level: 0, durationMs: 0 };
  const ttsState = state.ttsState || { state: "idle", messageId: "" };

  voiceCtxRef.current = {
    sessionId: state.activeSessionId,
    isRunning,
    autoSend: Boolean(state.settings?.voiceAutoSend)
  };

  const visibleSessions = state.sessions.filter((s) => {
    if (!showArchived && s.archivedAt) return false;
    if (wsFilter !== "*" && s.workspace !== wsFilter) return false;
    return true;
  });

  useEffect(() => {
    msgEndRef.current?.scrollIntoView({ behavior: "smooth" });
  }, [messages.length, messages[messages.length - 1]?.content?.length]);

  useEffect(() => {
    function onVoice(e) {
      const txt = String(e?.detail?.text || "").trim();
      if (!txt) return;
      const ctx = voiceCtxRef.current;
      if (ctx.autoSend && ctx.sessionId) {
        sendChatMessage(ctx.sessionId, txt).catch((err) => {
          showToast(err?.message || "自动发送失败");
          setInput((prev) => (prev ? `${prev} ${txt}` : txt));
        });
      } else {
        setInput((prev) => (prev ? `${prev} ${txt}` : txt));
      }
    }
    window.addEventListener("jarvis:voice", onVoice);
    return () => window.removeEventListener("jarvis:voice", onVoice);
  }, []);

  async function submitPrompt(rawText) {
    const text = String(rawText || "").trim();
    if (!text || !state.activeSessionId) return;
    try {
      const res = await sendChatMessage(state.activeSessionId, text);
      if (res?.steered) {
        showToast(res.mode === "inject" ? "已插入调整指令" : "已按新指令切换继续执行");
      }
    } catch (err) {
      showToast(err?.message || "发送失败");
      throw err;
    }
  }

  async function onSend(e) {
    e?.preventDefault();
    const text = input.trim();
    if (!text || !state.activeSessionId) return;
    setInput("");
    try {
      await submitPrompt(text);
    } catch {
      setInput(text);
    }
  }

  async function onCreateSession() {
    const title = prompt("新会话名称", "新对话");
    if (title === null) return;
    await createNewSession({
      title: title.trim() || "新对话",
      workspace: wsFilter === "*" ? (activeSession?.workspace || "默认工作区") : wsFilter
    });
    setDrawerOpen(false);
  }

  async function onRenameActive() {
    if (!activeSession) return;
    const title = prompt("重命名当前会话", activeSession.title);
    if (title && title.trim()) {
      await updateSessionMeta(activeSession.id, { title: title.trim() });
    }
  }

  async function onMoveWorkspace(wsName) {
    if (!activeSession || !wsName) return;
    await updateSessionMeta(activeSession.id, { workspace: wsName });
    showToast(`已搬家到「${wsName}」`);
  }

  function emitFocus(focused) {
    if (typeof window !== "undefined") {
      window.dispatchEvent(new CustomEvent("jarvis:composer-focus", { detail: { focused } }));
    }
  }

  const nativeBridge = typeof window !== "undefined" ? window.JarvisNative : null;
  const hasNativeVoice = Boolean(nativeBridge && typeof nativeBridge.startVoiceInput === "function");
  const hasVoice = hasNativeVoice || Boolean(typeof navigator !== "undefined" && navigator?.mediaDevices?.getUserMedia);
  const hasText = Boolean(input.trim());
  const isRecording = voiceRec.state === "recording";
  const isTranscribing = voiceRec.state === "transcribing";

  function onStartVoice(autoVadStop = true) {
    if (hasNativeVoice) {
      if (typeof nativeBridge.startVoiceInputMode === "function") {
        nativeBridge.startVoiceInputMode(Boolean(autoVadStop));
      } else {
        nativeBridge.startVoiceInput();
      }
    } else {
      startBrowserVoiceCapture();
    }
  }

  function onStopVoice(ignoreGuard = false) {
    if (!ignoreGuard && Date.now() < holdVoiceRef.current.suppressClickUntil) return;
    if (hasNativeVoice && typeof nativeBridge.stopVoiceInput === "function") nativeBridge.stopVoiceInput();
    else stopBrowserVoiceCapture();
  }

  function onCancelVoice() {
    if (holdVoiceRef.current.timer) {
      clearTimeout(holdVoiceRef.current.timer);
      holdVoiceRef.current.timer = null;
    }
    holdVoiceRef.current.pressed = false;
    holdVoiceRef.current.held = false;
    setHoldMode(false);
    if (hasNativeVoice && typeof nativeBridge.cancelVoiceInput === "function") nativeBridge.cancelVoiceInput();
    else cancelBrowserVoiceCapture();
  }

  function clearHoldTimer() {
    if (holdVoiceRef.current.timer) {
      clearTimeout(holdVoiceRef.current.timer);
      holdVoiceRef.current.timer = null;
    }
  }

  function finishHoldGesture(cancelled = false) {
    if (!holdVoiceRef.current.pressed) return;
    holdVoiceRef.current.pressed = false;
    clearHoldTimer();
    if (holdVoiceRef.current.held) {
      holdVoiceRef.current.held = false;
      holdVoiceRef.current.suppressClickUntil = Date.now() + 360;
      setHoldMode(false);
      if (cancelled) onCancelVoice();
      else onStopVoice(true);
    } else if (!cancelled && !isRecording && !isTranscribing) {
      holdVoiceRef.current.suppressClickUntil = Date.now() + 360;
      onStartVoice(true);
    }
  }

  useEffect(() => {
    const onGlobalUp = () => finishHoldGesture(false);
    const onGlobalCancel = () => finishHoldGesture(true);
    window.addEventListener("pointerup", onGlobalUp);
    window.addEventListener("pointercancel", onGlobalCancel);
    return () => {
      window.removeEventListener("pointerup", onGlobalUp);
      window.removeEventListener("pointercancel", onGlobalCancel);
      clearHoldTimer();
    };
  }, [hasNativeVoice, isRecording, isTranscribing]);

  function onMicPointerDown(e) {
    if (e?.button && e.button !== 0) return;
    if (isRecording || isTranscribing) return;
    clearHoldTimer();
    holdVoiceRef.current.pressed = true;
    holdVoiceRef.current.held = false;
    holdVoiceRef.current.timer = setTimeout(() => {
      holdVoiceRef.current.timer = null;
      if (!holdVoiceRef.current.pressed) return;
      holdVoiceRef.current.held = true;
      setHoldMode(true);
      try { nativeBridge?.haptic?.("click"); } catch {}
      onStartVoice(false);
    }, 280);
  }

  function onMicPointerEnd(cancelled = false) {
    finishHoldGesture(cancelled);
  }

  async function onToggleAutoSpeak() {
    const next = !autoSpeak;
    if (!next && ttsState.state !== "idle") stopSpeakingNow();
    await apiFetch("/api/settings", { method: "PUT", body: { voiceAutoSpeak: next } });
    await refreshSystemAndSettings();
    showToast(next ? "已开启自动语音播报喵" : "已关闭自动语音播报");
  }

  return html`
    <div class="chat-wrap">
      <div class="drawer-scrim ${drawerOpen ? "open" : ""}" onClick=${() => setDrawerOpen(false)}></div>

      <aside class="session-panel ${drawerOpen ? "open" : ""}">
        <div class="row">
          <strong style="font-size:14px;">会话列表</strong>
          <span class="spacer"></span>
          <button class="btn sm primary" onClick=${onCreateSession}>+ 新建</button>
          <button class="btn sm" onClick=${() => setDrawerOpen(false)} style="display:${drawerOpen ? "inline-flex" : "none"};">✕</button>
        </div>

        <select class="select" value=${wsFilter} onChange=${(e) => setWsFilter(e.target.value)}>
          <option value="*">全部工作区</option>
          ${state.workspaces.filter((w) => !w.archived).map((w) => html`
            <option key=${w.name} value=${w.name}>${w.name}</option>
          `)}
        </select>

        <label class="row muted" style="cursor:pointer;">
          <input type="checkbox" checked=${showArchived} onChange=${(e) => setShowArchived(e.target.checked)} />
          <span>显示已归档</span>
        </label>

        <div style="display:flex;flex-direction:column;gap:4px;">
          ${visibleSessions.map((s) => html`
            <div
              key=${s.id}
              class="session-item ${s.id === state.activeSessionId ? "active" : ""}"
              onClick=${() => { selectSession(s.id); setDrawerOpen(false); }}
            >
              <div class="row" style="justify-content:space-between;flex-wrap:nowrap;">
                <span style="font-weight:600;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${s.title}</span>
                ${s.archivedAt ? html`<span class="chip">归档</span>` : null}
              </div>
              <div class="row muted" style="justify-content:space-between;font-size:11px;">
                <span>${s.workspace}</span>
                <span>${s.messageCount || 0} 条</span>
              </div>
            </div>
          `)}
        </div>
      </aside>

      <section class="chat-main">
        <div class="chat-header-wrap">
          <div class="chat-header">
            <button class="btn sm" onClick=${() => setDrawerOpen((v) => !v)}>会话</button>
            <div style="min-width:0;flex:1;display:flex;align-items:center;gap:6px;">
              <span style="font-weight:700;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">
                ${activeSession ? activeSession.title : "暂无会话"}
              </span>
              <span class="chip accent">${activeSession?.workspace || "默认工作区"}</span>
            </div>
            <button
              type="button"
              class="btn sm icon-pill"
              onClick=${() => {
                if (window.JarvisNative && typeof window.JarvisNative.openAiBrowser === "function") {
                  window.JarvisNative.openAiBrowser();
                } else {
                  showToast("请在手机端主界面切换到 AI 内置浏览器");
                }
              }}
              title="切换查看/接管 AI 内置浏览器"
            >🌐</button>
            <button
              type="button"
              class="btn sm icon-pill ${autoSpeak ? "primary" : ""}"
              onClick=${() => onToggleAutoSpeak().catch(() => {})}
              title=${autoSpeak ? "自动语音播报已开启（点此关闭）" : "点此开启收到回复后自动朗读"}
            >
              <${SpeakerIcon} />
            </button>
            ${activeSession ? html`
              <button
                type="button"
                class="btn sm icon-pill ${actionsOpen ? "primary" : ""}"
                onClick=${() => setActionsOpen((v) => !v)}
                title="会话操作"
              >⋯</button>
            ` : null}
          </div>

          ${actionsOpen && activeSession ? html`
            <div class="chat-header-actions">
              <select
                class="select"
                style="flex:1 1 120px;width:auto;padding:5px 8px;font-size:12px;"
                value=${activeSession.workspace}
                onChange=${(e) => onMoveWorkspace(e.target.value)}
                title="切换所属工作区"
              >
                ${state.workspaces.filter((w) => !w.archived).map((w) => html`
                  <option key=${w.name} value=${w.name}>${w.name}</option>
                `)}
              </select>
              <button class="btn sm" onClick=${onRenameActive}>改名</button>
              <button class="btn sm" onClick=${() => compactSessionNow(activeSession.id)} title="先存检查点再折叠历史">压缩</button>
              <button class="btn sm danger" onClick=${() => { if (confirm("确定删除该会话？")) deleteSessionById(activeSession.id); }}>删除</button>
            </div>
          ` : null}
        </div>

        <div class="chat-messages">
          ${rollingSummary ? html`
            <details class="trace-box">
              <summary>较早对话滚动摘要（不含 L0 人格）</summary>
              <div class="muted" style="margin-top:6px;white-space:pre-wrap;">${rollingSummary}</div>
            </details>
          ` : null}

          ${drift ? html`
            <div class="banner warn">
              <span>⚠ 人格漂移监测 (${drift.severity})：${drift.issues?.[0]?.description || "检测到客服腔波动"}，已挂载下轮纠偏（L0 核心未变）。</span>
              <button class="btn sm" onClick=${() => dismissDriftAlert(state.activeSessionId)}>知道了</button>
            </div>
          ` : null}

          ${messages.length === 0 ? html`
            <div class="xiaoai-hero">
              <div class="xiaoai-orb-ring">
                <img src="/assets/avatar.webp" alt="Jarvis" />
              </div>
              <div style="font-size:18px;font-weight:700;">Hi，我在听喵</div>
              <div class="muted">由 :18790 守护进程流式托管，切后台或杀掉界面也能通过 SSE 实时续接</div>
              <div class="hero-suggestions">
                ${HERO_PROMPTS.map((p) => html`
                  <button
                    key=${p}
                    type="button"
                    class="suggest-pill"
                    onClick=${() => { submitPrompt(p).catch(() => {}); }}
                  >${p}</button>
                `)}
              </div>
            </div>
          ` : null}

          ${messages.map((m) => html`
            <div key=${m.id} class="msg ${m.role}">
              ${m.role === "assistant" ? html`
                <div class="msg-assistant-row">
                  <img class="msg-avatar" src="/assets/avatar.webp" alt="Jarvis" />
                  <div class="msg-stack">
                    ${m.thinking ? html`
                      <details class="trace-box">
                        <summary>思考轨迹</summary>
                        <div class="muted" style="margin-top:6px;white-space:pre-wrap;">${m.thinking}</div>
                      </details>
                    ` : null}
                    ${Array.isArray(m.toolCalls) && m.toolCalls.length > 0 ? html`
                      <details class="trace-box">
                        <summary>技能执行步骤（${m.toolCalls.length}）</summary>
                        <div style="margin-top:6px;display:flex;flex-direction:column;gap:4px;">
                          ${m.toolCalls.map((tc) => html`
                            <div key=${tc.id} style="font-size:11.5px;">
                              <span class="chip ${tc.ok === false ? "rose" : (tc.ok === true ? "green" : "amber")}">
                                ${tc.ok === null ? "执行中" : (tc.ok ? "完成" : "异常")}
                              </span>
                              <strong style="margin-left:6px;">${tc.name}</strong>
                              <span class="muted" style="margin-left:6px;">${JSON.stringify(tc.args || {}).slice(0, 120)}</span>
                            </div>
                          `)}
                        </div>
                      </details>
                    ` : null}
                    <div class="bubble">
                      ${m.status === "streaming" && !m.content ? html`
                        <div class="row" style="gap:8px;">
                          <span class="xiaoai-wave"><span></span><span></span><span></span></span>
                          <span class="muted">正在组织语言喵...</span>
                        </div>
                      ` : html`
                        <div dangerouslySetInnerHTML=${{ __html: renderMarkdown(m.content || "") }}></div>
                      `}
                    </div>
                    <div class="row muted" style="font-size:11px;justify-content:flex-start;">
                      <span>${formatSourceLabel(m.source)}</span>
                      ${m.status === "streaming" ? html`<span class="chip accent">流式生成</span>` : null}
                      ${m.status === "aborted" ? html`<span class="chip amber">已中止</span>` : null}
                      ${m.status === "error" ? html`<span class="chip rose">异常</span>` : null}
                      ${m.content && m.status !== "streaming" ? (() => {
                        const isThisTts = ttsState.state !== "idle" && ttsState.messageId === m.id;
                        const label = isThisTts ? (ttsState.state === "loading" ? "合成中" : "停止") : "朗读";
                        return html`
                          <button
                            type="button"
                            class="msg-speak-btn ${isThisTts ? "active" : ""}"
                            onClick=${() => (isThisTts ? stopSpeakingNow() : speakMessage(m.content, m.id))}
                            title=${isThisTts ? "停止语音播报" : "朗读这条回复"}
                          >
                            ${isThisTts ? html`<${StopIcon} />` : html`<${SpeakerIcon} />`}
                            <span>${label}</span>
                          </button>
                        `;
                      })() : null}
                    </div>
                  </div>
                </div>
              ` : html`
                <div class="bubble">
                  <div style="white-space:pre-wrap;">${m.content}</div>
                </div>
                <div class="row muted" style="font-size:11px;justify-content:flex-end;">
                  <span>${formatSourceLabel(m.source)}</span>
                </div>
              `}
            </div>
          `)}
          <div ref=${msgEndRef}></div>
        </div>

        ${isRecording || isTranscribing ? html`
          <div class="voice-bar">
            <div class="voice-meter">
              ${[0.52, 0.84, 1.0, 0.84, 0.52].map((w, idx) => {
                const lv = isTranscribing ? 0.35 : Math.max(0.18, Math.min(1, Number(voiceRec.level || 0) * w + 0.14));
                const h = Math.round(6 + lv * 16);
                return html`<span key=${idx} class="voice-meter-bar" style="height:${h}px;"></span>`;
              })}
            </div>
            <span class="voice-bar-label">
              ${isTranscribing
                ? "正在识别语音…"
                : `${holdMode ? "松开立即识别" : "正在聆听"} ${formatDurationMs(voiceRec.durationMs)}`}
            </span>
            <button type="button" class="btn sm" onClick=${onCancelVoice}>取消</button>
            ${isRecording ? html`
              <button type="button" class="btn sm primary" onClick=${onStopVoice}>完成</button>
            ` : null}
          </div>
        ` : null}

        <form class="composer-dock" onSubmit=${onSend}>
          <div class="composer-shell ${isRunning || isRecording ? "running" : ""}">
            ${nativeBridge && typeof nativeBridge.pickFile === "function" ? html`
              <button type="button" class="composer-tool-btn" onClick=${() => nativeBridge.pickFile("*/*")} title="附加文件">
                <${PlusIcon} />
              </button>
            ` : null}
            ${hasVoice && hasText && !isRecording ? html`
              <button type="button" class="composer-tool-btn" onClick=${() => onStartVoice(true)} title="语音输入">
                <${MicIcon} />
              </button>
            ` : null}
            <textarea
              class="textarea"
              rows="1"
              placeholder=${isRunning ? "执行中：可继续发消息补充或调整，或点右侧停止…" : "说点什么，或交给 Jarvis..."}
              value=${input}
              onFocus=${() => emitFocus(true)}
              onBlur=${() => emitFocus(false)}
              onInput=${(e) => setInput(e.target.value)}
              onKeyDown=${(e) => {
                if (e.key === "Enter" && !e.shiftKey) {
                  e.preventDefault();
                  onSend();
                }
              }}
            ></textarea>
            ${isRecording ? html`
              <button
                type="button"
                class="xiaoai-orb-btn danger"
                onClick=${onStopVoice}
                title="停止录音并识别"
              >
                <${StopIcon} />
              </button>
            ` : html`
              ${isRunning ? html`
                <button
                  type="button"
                  class="xiaoai-orb-btn danger"
                  onClick=${() => abortSessionRun(state.activeSessionId)}
                  title="停止当前执行"
                >
                  <${StopIcon} />
                </button>
              ` : null}
              ${!hasText && hasVoice ? html`
                <button
                  type="button"
                  class="xiaoai-orb-btn mic-btn"
                  disabled=${isTranscribing}
                  onPointerDown=${onMicPointerDown}
                  onPointerUp=${() => onMicPointerEnd(false)}
                  onPointerCancel=${() => onMicPointerEnd(true)}
                  onContextMenu=${(e) => e.preventDefault()}
                  title=${isRunning ? "按住说话发送调整指令" : "轻点说话，长按松手立即识别"}
                >
                  <${MicIcon} />
                </button>
              ` : html`
                <button
                  type="submit"
                  class="xiaoai-orb-btn"
                  disabled=${!hasText || !state.activeSessionId}
                  title=${isRunning ? "发送调整指令" : "发送"}
                >
                  <${SendIcon} />
                </button>
              `}
            `}
          </div>
        </form>
      </section>
    </div>
  `;
}
