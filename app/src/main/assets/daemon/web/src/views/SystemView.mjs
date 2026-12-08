import { html, useEffect, useState } from "../../vendor/preact-htm.mjs";
import { apiFetch } from "../api.mjs";
import {
  installOfflineVoiceModel,
  issuePairCode,
  refreshScheduler,
  refreshSystemAndSettings,
  refreshVoiceStatus,
  removeOfflineVoiceModel,
  showToast,
  speakMessage,
  stopSpeakingNow
} from "../store.mjs";

export function SystemView({ state }) {
  const sys = state.systemStatus;
  const settings = state.settings || {};
  const nativeBridge = typeof window !== "undefined" ? window.JarvisNative : null;

  const [perms, setPerms] = useState(null);
  const [form, setForm] = useState({});
  const [schTitle, setSchTitle] = useState("");
  const [schDelayMin, setSchDelayMin] = useState(10);

  useEffect(() => {
    setForm({
      engine: settings.engine || "openclaw",
      modelBaseUrl: settings.modelBaseUrl || "",
      modelApiKey: "",
      modelName: settings.modelName || "",
      modelChain: settings.modelChain || "",
      deepThinkingEnabled: Boolean(settings.deepThinkingEnabled),
      reasoningEffort: settings.reasoningEffort || "off",
      deepThinkingModel: settings.deepThinkingModel || "",
      visionBaseUrl: settings.visionBaseUrl || "",
      visionApiKey: "",
      visionModel: settings.visionModel || "",
      floatingEnabled: Boolean(settings.floatingEnabled),
      remoteAccessEnabled: Boolean(settings.remoteAccessEnabled),
      remoteDeviceControl: Boolean(settings.remoteDeviceControl),
      themeMode: settings.themeMode || "follow",
      voiceAutoSpeak: Boolean(settings.voiceAutoSpeak),
      voiceAutoSend: Boolean(settings.voiceAutoSend),
      sttProvider: settings.sttProvider || "auto",
      sttBaseUrl: settings.sttBaseUrl || "",
      sttApiKey: "",
      sttModel: settings.sttModel || "FunAudioLLM/SenseVoiceSmall",
      sttLanguage: settings.sttLanguage || "zh",
      ttsProvider: settings.ttsProvider || "edge",
      ttsBaseUrl: settings.ttsBaseUrl || "",
      ttsApiKey: "",
      ttsModel: settings.ttsModel || "tts-1",
      ttsVoice: settings.ttsVoice || "zh-CN-XiaoyiNeural",
      ttsRate: Number(settings.ttsRate ?? 1.0),
      ttsPitch: Number(settings.ttsPitch ?? 0),
      searchProvider: settings.searchProvider || "auto",
      searchBaseUrl: settings.searchBaseUrl || "",
      searchApiKey: "",
      searchEngine: settings.searchEngine || "bing"
    });
  }, [settings]);

  useEffect(() => {
    if (state.activeTab === "system") {
      refreshSystemAndSettings();
    }
    if (nativeBridge && typeof nativeBridge.getPermissionsStatus === "function") {
      try {
        setPerms(JSON.parse(nativeBridge.getPermissionsStatus()));
      } catch {}
    }
  }, [state.activeTab]);

  useEffect(() => {
    function onPermUpdate(e) {
      const detail = e?.detail;
      if (detail && typeof detail === "object") {
        setPerms(detail);
        if (detail.message) showToast(detail.message);
      }
    }
    window.addEventListener("jarvis:permissions", onPermUpdate);
    return () => window.removeEventListener("jarvis:permissions", onPermUpdate);
  }, []);

  async function onSaveSettings(e) {
    e?.preventDefault();
    const payload = { ...form };
    if (!payload.modelApiKey) delete payload.modelApiKey;
    if (!payload.visionApiKey) delete payload.visionApiKey;
    if (!payload.sttApiKey) delete payload.sttApiKey;
    if (!payload.ttsApiKey) delete payload.ttsApiKey;
    if (!payload.searchApiKey) delete payload.searchApiKey;
    await apiFetch("/api/settings", { method: "PUT", body: payload });
    if (nativeBridge && typeof nativeBridge.setFloatingEnabled === "function") {
      try { nativeBridge.setFloatingEnabled(Boolean(form.floatingEnabled)); } catch {}
    }
    if (nativeBridge && typeof nativeBridge.setThemeMode === "function") {
      try {
        const mode = String(form.themeMode || "follow").trim().toLowerCase();
        const effective = mode === "light" || mode === "dark"
          ? mode
          : (window.matchMedia?.("(prefers-color-scheme: light)")?.matches ? "light" : "dark");
        nativeBridge.setThemeMode(effective);
      } catch {}
    }
    await refreshSystemAndSettings();
    showToast("配置已保存（API Key 已加密隔离存放）");
  }

  async function onPreviewVoice() {
    if (state.ttsState?.state && state.ttsState.state !== "idle") {
      stopSpeakingNow();
      return;
    }
    const payload = {
      ttsProvider: form.ttsProvider,
      ttsVoice: form.ttsVoice,
      ttsRate: Number(form.ttsRate ?? 1.0),
      ttsPitch: Number(form.ttsPitch ?? 0),
      ttsBaseUrl: form.ttsBaseUrl,
      ttsModel: form.ttsModel
    };
    if (form.ttsApiKey) payload.ttsApiKey = form.ttsApiKey;
    await apiFetch("/api/settings", { method: "PUT", body: payload });
    await refreshSystemAndSettings();
    await speakMessage("主人你好喵，现在的声音听起来怎么样呀？", "preview-test");
  }

  async function onInstallOfflineAsr() {
    showToast("已启动后台下载离线中文模型 (~95MB)…");
    try {
      await installOfflineVoiceModel();
    } catch (err) {
      showToast(err?.message || "启动模型下载失败");
    }
  }

  async function onRemoveOfflineAsr() {
    try {
      await removeOfflineVoiceModel();
      await refreshVoiceStatus();
      showToast("已清理离线语音识别模型");
    } catch (err) {
      showToast(err?.message || "清理失败");
    }
  }

  async function onAddReminder(e) {
    e.preventDefault();
    if (!schTitle.trim()) return;
    await apiFetch("/api/scheduler/tasks", {
      method: "POST",
      body: {
        title: schTitle.trim(),
        instruction: schTitle.trim(),
        sessionId: state.activeSessionId,
        delayMs: Math.max(1, Number(schDelayMin) || 10) * 60_000
      }
    });
    setSchTitle("");
    await refreshScheduler();
    showToast("已写入持久化调度并同步系统级唤醒闹钟");
  }

  async function onCancelTask(id) {
    await apiFetch(`/api/scheduler/tasks/${encodeURIComponent(id)}`, { method: "DELETE" });
    await refreshScheduler();
    showToast("定时任务已取消");
  }

  const world = state.stateSnapshot?.worldFacts || {};

  return html`
    <div class="scroll-pane">
      <div class="grid-2">
        <div class="card">
          <div class="card-title">
            <span>守护进程与硬件桥状态</span>
            <div class="row">
              <button class="btn sm" onClick=${() => refreshSystemAndSettings()}>刷新</button>
              ${nativeBridge && typeof nativeBridge.restartDaemon === "function" ? html`
                <button class="btn sm danger" onClick=${() => { nativeBridge.restartDaemon(); showToast("已发送重启指令"); }}>重启 Daemon</button>
              ` : null}
            </div>
          </div>

          <div class="row">
            <span class="chip accent">Node PID ${sys?.pid || "-"}</span>
            <span class="chip">${sys?.nodeVersion || "-"}</span>
            <span class="chip">RSS ${sys?.memoryUsage?.rss ? `${Math.round(sys.memoryUsage.rss / 1048576)} MB` : "-"}</span>
            <span class="chip ${sys?.bridgeReachable ? "green" : "rose"}">硬件桥 :18791 ${sys?.bridgeReachable ? "在线" : "离线"}</span>
            <span class="chip">SSE 客户端 ${sys?.sseClients ?? 0}</span>
            ${sys?.takeover?.running ? html`
              <span class="chip accent">接管中 · ${sys.takeover.app || sys.takeover.package} ${sys.takeover.target ? `(${sys.takeover.target})` : ""}</span>
            ` : null}
          </div>

          <div class="muted">
            设备事件事实：电量 ${world.batteryPercent >= 0 ? `${world.batteryPercent}%` : "未知"}
            ${world.charging ? "（充电中）" : ""}
            ${Number.isFinite(Number(world.batteryTemperatureC)) ? ` · ${Number(world.batteryTemperatureC).toFixed(1)}°C` : ""}
            ${world.thermalStatus && world.thermalStatus !== "unknown" ? ` (${world.thermalStatus})` : ""}
            ${world.foregroundApp ? ` · 前台 ${world.foregroundApp}` : ""}
          </div>

          <details class="trace-box">
            <summary>守护进程最近日志（${(sys?.recentLogs || []).length} 行）</summary>
            <pre style="margin-top:6px;white-space:pre-wrap;font-size:11px;">${(sys?.recentLogs || []).join("\n") || "暂无日志"}</pre>
          </details>
        </div>

        <div class="card">
          <div class="card-title">持久化定时跟进（AlarmManager + WorkManager）</div>
          <form class="row" onSubmit=${onAddReminder}>
            <input class="input" style="flex:1;" placeholder="提醒/跟进内容" value=${schTitle} onInput=${(e) => setSchTitle(e.target.value)} />
            <input class="input" style="width:84px;" type="number" min="1" value=${schDelayMin} onInput=${(e) => setSchDelayMin(e.target.value)} />
            <span class="muted">分钟后</span>
            <button class="btn sm primary" type="submit">创建</button>
          </form>
          <div style="display:flex;flex-direction:column;gap:6px;">
            ${state.schedulerTasks.slice(0, 8).map((t) => html`
              <div key=${t.id} class="row" style="padding:6px 8px;background:var(--bg-soft);border-radius:8px;">
                <span class="chip ${t.status === "pending" ? "accent" : ""}">${t.status}</span>
                <span style="flex:1;">${t.title}</span>
                <span class="muted">${new Date(t.dueAt).toLocaleTimeString()}</span>
                ${t.status === "pending" ? html`
                  <button class="btn sm danger" type="button" onClick=${() => onCancelTask(t.id)}>取消</button>
                ` : null}
              </div>
            `)}
          </div>
        </div>
      </div>

      ${nativeBridge ? html`
        <div class="card">
          <div class="card-title">
            <span>Android 宿主权限与原生能力</span>
            <span class="muted" style="font-weight:400;">点图标直达设置</span>
          </div>
          ${perms ? html`
            <div class="perm-grid">
              ${[
                {
                  key: "accessibility",
                  title: "无障碍服务",
                  ok: perms.accessibility,
                  statusText: perms.accessibility ? "已连接" : "点此开启",
                  tone: perms.accessibility ? "ok" : "err",
                  icon: html`<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><circle cx="12" cy="5.5" r="2"/><path d="M5 9.5h14"/><path d="M12 9.5v5.5"/><path d="m9 20 3-5 3 5"/></svg>`
                },
                {
                  key: "overlay",
                  title: "悬浮窗",
                  ok: perms.overlay,
                  statusText: perms.overlay ? "已开启" : "点此授权",
                  tone: perms.overlay ? "ok" : "err",
                  icon: html`<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><rect x="3.5" y="4.5" width="17" height="15" rx="3"/><rect x="11" y="8" width="6.5" height="5" rx="1.5"/></svg>`
                },
                {
                  key: "notifications",
                  title: "通知监听",
                  ok: perms.notifications,
                  statusText: perms.notifications ? "已开启" : "点此设置",
                  tone: perms.notifications ? "ok" : "warn",
                  icon: html`<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><path d="M18 15H6c1.2-1.5 2-3.3 2-5.5a4 4 0 1 1 8 0c0 2.2.8 4 2 5.5Z"/><path d="M10.2 19a2 2 0 0 0 3.6 0"/></svg>`
                },
                {
                  key: "battery",
                  title: "电池白名单",
                  ok: perms.batteryIgnored,
                  statusText: perms.batteryIgnored ? "已豁免" : "点此豁免",
                  tone: perms.batteryIgnored ? "ok" : "warn",
                  icon: html`<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><rect x="3" y="7" width="16" height="10" rx="2"/><path d="M21 10.5v3"/><path d="m11.5 9.5-2 3h3l-1.5 2.5"/></svg>`
                },
                {
                  key: "root",
                  title: "Root 权限",
                  ok: perms.root,
                  statusText: perms.root ? "已接管" : "一键自授",
                  tone: perms.root ? "ok" : "warn",
                  icon: html`<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><path d="M12 3 4.5 6.2v5.3c0 4.6 3.1 8.6 7.5 9.8 4.4-1.2 7.5-5.2 7.5-9.8V6.2L12 3Z"/><path d="m9.5 12 1.8 1.8 3.5-3.6"/></svg>`
                },
                {
                  key: "microphone",
                  title: "麦克风",
                  ok: perms.microphone,
                  statusText: perms.microphone ? "已授权" : "点此授权",
                  tone: perms.microphone ? "ok" : "err",
                  icon: html`<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="9" y="2.5" width="6" height="11" rx="3"/><path d="M5 10.5a7 7 0 0 0 14 0"/><path d="M12 17.5V21"/><path d="M8.5 21h7"/></svg>`
                }
              ].map((item) => html`
                <button
                  key=${item.key}
                  type="button"
                  class="perm-tile ${item.tone}"
                  onClick=${() => nativeBridge.openPermissionPage?.(item.key)}
                >
                  <span class="perm-icon">${item.icon}</span>
                  <span class="perm-meta">
                    <span class="perm-title">${item.title}</span>
                    <span class="perm-status">${item.statusText}</span>
                  </span>
                  <span class="perm-arrow">›</span>
                </button>
              `)}
            </div>
          ` : null}
          <div class="row">
            <button type="button" class="btn sm" onClick=${() => nativeBridge.openFloatingOrb?.()}>唤醒悬浮球</button>
            <button type="button" class="btn sm" onClick=${() => nativeBridge.pickSafDirectory?.()}>绑定只读目录(SAF)</button>
          </div>
        </div>
      ` : null}

      <div class="grid-2">
        <form class="card" onSubmit=${onSaveSettings}>
          <div class="card-title">模型接口与界面偏好</div>
          <div class="row">
            <label class="row" style="flex:1 1 180px;gap:6px;flex-wrap:nowrap;">
              <span class="muted" style="white-space:nowrap;">主推理引擎</span>
              <select class="select" style="flex:1;min-width:0;" value=${form.engine} onChange=${(e) => setForm({ ...form, engine: e.target.value })}>
                <option value="openclaw">OpenClaw Gateway (:18789)</option>
                <option value="native_loop">Daemon 轻量直连 Loop</option>
              </select>
            </label>
            <label class="row" style="flex:1 1 140px;gap:6px;flex-wrap:nowrap;">
              <span class="muted" style="white-space:nowrap;">主题</span>
              <select class="select" style="flex:1;min-width:0;" value=${form.themeMode} onChange=${(e) => setForm({ ...form, themeMode: e.target.value })}>
                <option value="follow">跟随系统</option>
                <option value="dark">深夜 MistNight</option>
                <option value="light">浅色日间</option>
              </select>
            </label>
          </div>
          <input class="input" placeholder="Model Base URL (https://.../v1)" value=${form.modelBaseUrl} onInput=${(e) => setForm({ ...form, modelBaseUrl: e.target.value })} />
          <input class="input" type="password" placeholder="Model API Key（已存: ${settings.maskedModelApiKey || "未设置"}，留空不修改）" value=${form.modelApiKey} onInput=${(e) => setForm({ ...form, modelApiKey: e.target.value })} />
          <div class="row">
            <input class="input" style="flex:1 1 140px;min-width:0;" placeholder="主模型名" value=${form.modelName} onInput=${(e) => setForm({ ...form, modelName: e.target.value })} />
            <input class="input" style="flex:1 1 140px;min-width:0;" placeholder="备用模型链（逗号分隔）" value=${form.modelChain} onInput=${(e) => setForm({ ...form, modelChain: e.target.value })} />
          </div>
          <label class="row" style="cursor:pointer;">
            <input type="checkbox" checked=${form.floatingEnabled} onChange=${(e) => setForm({ ...form, floatingEnabled: e.target.checked })} />
            <span>启用原生悬浮助手球</span>
          </label>
          <button class="btn primary" type="submit">保存设置</button>
        </form>

        <div class="card">
          <div class="card-title">局域网远程访问与 6 位配对</div>
          <div class="banner warn">
            ⚠ 仅限可信局域网开启：远程端口使用明文 HTTP + Bearer Token；开启后重启守护进程即可用电脑浏览器直连本界面。
          </div>
          <label class="row" style="cursor:pointer;">
            <input
              type="checkbox"
              checked=${form.remoteAccessEnabled}
              onChange=${async (e) => {
                const enabled = e.target.checked;
                setForm((f) => ({ ...f, remoteAccessEnabled: enabled }));
                await apiFetch("/api/settings", { method: "PUT", body: { remoteAccessEnabled: enabled } });
                showToast("已更新远程开关；重启 Daemon 后切换 0.0.0.0 绑定");
              }}
            />
            <span>允许可信局域网接入 (:18790)</span>
          </label>
          <div class="row">
            <button class="btn primary" type="button" onClick=${() => issuePairCode()}>生成 6 位一次性配对码</button>
            <button class="btn danger" type="button" onClick=${async () => { await apiFetch("/api/auth/pair-revoke", { method: "POST" }); showToast("已吊销全部远程访问令牌"); }}>吊销全部远程设备</button>
          </div>
          ${state.pairCodeInfo ? html`
            <div class="banner info">
              <span>配对码：<strong style="font-size:18px;letter-spacing:3px;">${state.pairCodeInfo.code}</strong>（5 分钟内有效、单次使用、错 5 次锁定）</span>
            </div>
          ` : null}
        </div>
      </div>

      ${(() => {
        const voiceStatus = state.voiceStatus || {};
        const voices = Array.isArray(voiceStatus.voices) && voiceStatus.voices.length > 0
          ? voiceStatus.voices
          : [{ id: "zh-CN-XiaoyiNeural", label: "晓伊 · 俏皮甜美（推荐）" }];
        const offline = voiceStatus.offlineAsr || {};
        const ttsBusy = state.ttsState?.state && state.ttsState.state !== "idle";
        const modelSizeMb = offline.modelSizeBytes ? `${Math.round(offline.modelSizeBytes / 1048576)} MB` : "";
        return html`
          <form class="card" onSubmit=${onSaveSettings}>
            <div class="card-title">
              <span>语音与播报（STT 识别 / TTS 朗读）</span>
              <span class="chip ${offline.ready ? "green" : (offline.installing ? "accent" : "")}">
                ${offline.ready ? `离线语音已就绪 ${modelSizeMb}` : (offline.installing ? `下载中 ${offline.progress || 0}%` : "TTS 已内置 · 离线 STT 待下载")}
              </span>
            </div>

            <div class="row">
              <label class="row" style="cursor:pointer;margin-right:10px;">
                <input type="checkbox" checked=${Boolean(form.voiceAutoSpeak)} onChange=${(e) => setForm({ ...form, voiceAutoSpeak: e.target.checked })} />
                <span>自动朗读 AI 回复</span>
              </label>
              <label class="row" style="cursor:pointer;">
                <input type="checkbox" checked=${Boolean(form.voiceAutoSend)} onChange=${(e) => setForm({ ...form, voiceAutoSend: e.target.checked })} />
                <span>语音识别后自动发送</span>
              </label>
            </div>

            <div class="grid-2">
              <div style="display:flex;flex-direction:column;gap:8px;min-width:0;">
                <div style="font-weight:600;font-size:13px;">语音合成（TTS 播报）</div>
                <label class="row" style="gap:6px;flex-wrap:nowrap;">
                  <span class="muted" style="white-space:nowrap;">TTS 引擎</span>
                  <select class="select" style="flex:1;min-width:0;" value=${form.ttsProvider} onChange=${(e) => setForm({ ...form, ttsProvider: e.target.value })}>
                    <option value="edge">Edge 免费神经语音（推荐·免 Key）</option>
                    <option value="openai">OpenAI 兼容 /audio/speech</option>
                    <option value="system">Android 系统语音引擎</option>
                  </select>
                </label>
                ${form.ttsProvider === "openai" ? html`
                  <input class="input" placeholder="TTS Base URL (如 https://api.siliconflow.cn/v1)" value=${form.ttsBaseUrl} onInput=${(e) => setForm({ ...form, ttsBaseUrl: e.target.value })} />
                  <input class="input" type="password" placeholder="TTS API Key（已存: ${settings.maskedTtsApiKey || "留空复用主 Key"}）" value=${form.ttsApiKey} onInput=${(e) => setForm({ ...form, ttsApiKey: e.target.value })} />
                  <div class="row">
                    <input class="input" style="flex:1;min-width:0;" placeholder="TTS Model (如 tts-1 / FunAudioLLM/CosyVoice2-0.5B)" value=${form.ttsModel} onInput=${(e) => setForm({ ...form, ttsModel: e.target.value })} />
                    <input class="input" style="flex:1;min-width:0;" placeholder="Voice 名 (如 alloy)" value=${form.ttsVoice} onInput=${(e) => setForm({ ...form, ttsVoice: e.target.value })} />
                  </div>
                ` : html`
                  <label class="row" style="gap:6px;flex-wrap:nowrap;">
                    <span class="muted" style="white-space:nowrap;">音色</span>
                    <select class="select" style="flex:1;min-width:0;" value=${form.ttsVoice} onChange=${(e) => setForm({ ...form, ttsVoice: e.target.value })}>
                      ${voices.map((v) => html`<option key=${v.id} value=${v.id}>${v.label}</option>`)}
                    </select>
                  </label>
                `}
                <div style="display:flex;flex-direction:column;gap:8px;min-width:0;">
                  <label class="row" style="gap:8px;flex-wrap:nowrap;min-width:0;">
                    <span class="muted" style="white-space:nowrap;min-width:74px;">语速 ${Number(form.ttsRate || 1).toFixed(2)}x</span>
                    <input type="range" min="0.7" max="1.5" step="0.05" style="flex:1;min-width:0;max-width:100%;" value=${form.ttsRate} onInput=${(e) => setForm({ ...form, ttsRate: Number(e.target.value) })} />
                  </label>
                  <label class="row" style="gap:8px;flex-wrap:nowrap;min-width:0;">
                    <span class="muted" style="white-space:nowrap;min-width:74px;">音调 ${form.ttsPitch >= 0 ? "+" : ""}${form.ttsPitch}Hz</span>
                    <input type="range" min="-10" max="10" step="1" style="flex:1;min-width:0;max-width:100%;" value=${form.ttsPitch} onInput=${(e) => setForm({ ...form, ttsPitch: Number(e.target.value) })} />
                  </label>
                </div>
                <div class="row">
                  <button type="button" class="btn sm ${ttsBusy ? "danger" : ""}" onClick=${() => onPreviewVoice().catch((err) => showToast(err?.message || "试听失败"))}>
                    ${ttsBusy ? "⏹ 停止试听" : "🔊 试听当前语音"}
                  </button>
                </div>
              </div>

              <div style="display:flex;flex-direction:column;gap:8px;min-width:0;">
                <div style="font-weight:600;font-size:13px;">语音识别（STT 听写）</div>
                <label class="row" style="gap:6px;flex-wrap:nowrap;">
                  <span class="muted" style="white-space:nowrap;">STT 引擎</span>
                  <select class="select" style="flex:1;min-width:0;" value=${form.sttProvider} onChange=${(e) => setForm({ ...form, sttProvider: e.target.value })}>
                    <option value="auto">自动（本地离线优先 → 云端）</option>
                    <option value="offline">仅本地离线识别（Sherpa-ONNX 中英）</option>
                    <option value="openai">OpenAI 兼容 /audio/transcriptions</option>
                    <option value="system">Android 系统语音识别</option>
                  </select>
                </label>

                <div style="padding:10px;border-radius:12px;background:var(--bg-soft);border:1px solid var(--border-subtle);display:flex;flex-direction:column;gap:6px;">
                  <div class="row" style="justify-content:space-between;">
                    <strong style="font-size:12.5px;">本地离线中文识别模型（免 Key）</strong>
                    <span class="chip ${offline.ready ? "green" : (offline.state === "error" ? "rose" : "amber")}">
                      ${offline.ready ? "已安装" : (offline.installing ? `${offline.progress || 0}%` : (offline.state === "error" ? "安装异常" : "未安装"))}
                    </span>
                  </div>
                  ${offline.installing ? html`
                    <div class="voice-progress"><div class="voice-progress-fill" style="width:${Math.max(4, Math.min(100, offline.progress || 0))}%;"></div></div>
                    <div class="muted">${offline.step || "正在准备…"}</div>
                  ` : null}
                  ${offline.state === "error" && offline.error ? html`
                    <div class="muted" style="color:var(--red);">失败原因：${offline.error}</div>
                  ` : null}
                  <div class="row">
                    ${!offline.ready ? html`
                      <button type="button" class="btn sm primary" disabled=${Boolean(offline.installing)} onClick=${onInstallOfflineAsr}>
                        ${offline.installing ? "正在下载安装…" : "一键下载离线模型 (~95MB)"}
                      </button>
                    ` : html`
                      <button type="button" class="btn sm danger" onClick=${onRemoveOfflineAsr}>卸载释放空间</button>
                    `}
                  </div>
                </div>

                <input class="input" placeholder="可选云端 STT Base URL (如 https://api.siliconflow.cn/v1)" value=${form.sttBaseUrl} onInput=${(e) => setForm({ ...form, sttBaseUrl: e.target.value })} />
                <div class="row">
                  <input class="input" type="password" style="flex:1;min-width:0;" placeholder="STT API Key（已存: ${settings.maskedSttApiKey || "留空复用主 Key"}）" value=${form.sttApiKey} onInput=${(e) => setForm({ ...form, sttApiKey: e.target.value })} />
                  <input class="input" style="flex:1;min-width:0;" placeholder="STT Model (如 FunAudioLLM/SenseVoiceSmall)" value=${form.sttModel} onInput=${(e) => setForm({ ...form, sttModel: e.target.value })} />
                </div>
              </div>
            </div>

            <div class="row" style="justify-content:flex-end;">
              <button class="btn primary" type="submit">保存语音与系统配置</button>
            </div>
          </form>
        `;
      })()}

      <form class="card" onSubmit=${onSaveSettings}>
        <div class="card-title">
          <span>联网搜索与 AI 内置浏览器</span>
          <button
            type="button"
            class="btn sm primary"
            onClick=${() => {
              if (nativeBridge && typeof nativeBridge.openAiBrowser === "function") {
                nativeBridge.openAiBrowser();
              } else {
                showToast("请在手机端打开 AI 内置浏览器");
              }
            }}
          >🌐 打开 AI 浏览器</button>
        </div>
        <div class="muted" style="font-size:12px;">
          AI 可随时通过内置浏览器后台静默搜索并读取网页；配置 Search API Key 后优先走极速 API，留空自动使用内置浏览器免 Key 搜索。你也可随时点「打开 AI 浏览器」或让 AI 切到前台接管界面。
        </div>
        <div class="row">
          <label class="row" style="flex:1 1 160px;gap:6px;flex-wrap:nowrap;">
            <span class="muted" style="white-space:nowrap;">搜索方式</span>
            <select class="select" style="flex:1;min-width:0;" value=${form.searchProvider} onChange=${(e) => setForm({ ...form, searchProvider: e.target.value })}>
              <option value="auto">自动（有 Key 走 API，无 Key 走浏览器）</option>
              <option value="tavily">Tavily Search API</option>
              <option value="brave">Brave Search API</option>
              <option value="serper">Serper (Google) API</option>
              <option value="custom">自定义 Search API</option>
              <option value="browser">仅用内置浏览器抓取</option>
            </select>
          </label>
          <label class="row" style="flex:1 1 140px;gap:6px;flex-wrap:nowrap;">
            <span class="muted" style="white-space:nowrap;">浏览器引擎</span>
            <select class="select" style="flex:1;min-width:0;" value=${form.searchEngine} onChange=${(e) => setForm({ ...form, searchEngine: e.target.value })}>
              <option value="bing">Bing 必应</option>
              <option value="baidu">百度</option>
              <option value="duckduckgo">DuckDuckGo</option>
              <option value="google">Google</option>
            </select>
          </label>
        </div>
        <div class="row">
          <input class="input" type="password" style="flex:1 1 160px;min-width:0;" placeholder="Search API Key（已存: ${settings.maskedSearchApiKey || "未设置，免 Key 走内置浏览器"}）" value=${form.searchApiKey} onInput=${(e) => setForm({ ...form, searchApiKey: e.target.value })} />
          <input class="input" style="flex:1 1 160px;min-width:0;" placeholder="可选自定义 Search Endpoint URL" value=${form.searchBaseUrl} onInput=${(e) => setForm({ ...form, searchBaseUrl: e.target.value })} />
        </div>
        <div class="row" style="justify-content:flex-end;">
          <button class="btn primary" type="submit">保存搜索设置</button>
        </div>
      </form>
    </div>
  `;
}
