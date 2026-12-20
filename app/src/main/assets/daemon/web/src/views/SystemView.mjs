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
import { ACCENT_PRESETS, DEFAULT_ACCENT_COLOR, applyAccentColor, normalizeAccentHex } from "../theme.mjs";

export function SystemView({ state }) {
  const sys = state.systemStatus;
  const settings = state.settings || {};
  const nativeBridge = typeof window !== "undefined" ? window.JarvisNative : null;

  const [perms, setPerms] = useState(null);
  const [privStatus, setPrivStatus] = useState(null);
  const [form, setForm] = useState({});
  const [schTitle, setSchTitle] = useState("");
  const [schDelayMin, setSchDelayMin] = useState(10);
  const [discoveredModels, setDiscoveredModels] = useState([]);
  const [discoveringModels, setDiscoveringModels] = useState(false);
  const [modelFilter, setModelFilter] = useState("");

  useEffect(() => {
    setForm({
      engine: settings.engine || "openclaw",
      modelBaseUrl: settings.modelBaseUrl || "",
      modelApiKey: "",
      modelName: settings.modelName || "",
      modelChain: settings.modelChain || "",
      floatingEnabled: Boolean(settings.floatingEnabled),
      remoteAccessEnabled: Boolean(settings.remoteAccessEnabled),
      themeMode: settings.themeMode || "follow",
      accentColor: normalizeAccentHex(settings.accentColor, DEFAULT_ACCENT_COLOR),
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
    if (nativeBridge && typeof nativeBridge.getPrivilegeStatus === "function") {
      try {
        setPrivStatus(JSON.parse(nativeBridge.getPrivilegeStatus()));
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
    function onPrivUpdate(e) {
      const detail = e?.detail;
      if (detail && typeof detail === "object") {
        setPrivStatus(detail);
        showToast(detail.shizukuGranted ? "Shizuku 已授权就绪" : "Shizuku 权限状态已更新");
      }
    }
    window.addEventListener("jarvis:permissions", onPermUpdate);
    window.addEventListener("jarvis:privilege-changed", onPrivUpdate);
    return () => {
      window.removeEventListener("jarvis:permissions", onPermUpdate);
      window.removeEventListener("jarvis:privilege-changed", onPrivUpdate);
    };
  }, []);

  async function saveQuickSetting(patch, toastMsg) {
    setForm((prev) => ({ ...prev, ...patch }));
    if (patch.themeMode !== undefined && typeof document !== "undefined") {
      document.documentElement.setAttribute("data-theme", patch.themeMode);
    }
    if (patch.accentColor !== undefined || patch.themeMode !== undefined) {
      applyAccentColor(
        patch.accentColor ?? form.accentColor ?? DEFAULT_ACCENT_COLOR,
        patch.themeMode ?? form.themeMode ?? "follow"
      );
    }
    await apiFetch("/api/settings", { method: "PUT", body: patch });
    if (patch.floatingEnabled !== undefined && nativeBridge && typeof nativeBridge.setFloatingEnabled === "function") {
      try { nativeBridge.setFloatingEnabled(Boolean(patch.floatingEnabled)); } catch {}
    }
    if (patch.themeMode !== undefined && nativeBridge && typeof nativeBridge.setThemeMode === "function") {
      try {
        const mode = String(patch.themeMode || "follow").trim().toLowerCase();
        const effective = mode === "light" || mode === "dark"
          ? mode
          : (window.matchMedia?.("(prefers-color-scheme: light)")?.matches ? "light" : "dark");
        nativeBridge.setThemeMode(effective);
      } catch {}
    }
    await refreshSystemAndSettings();
    if (toastMsg) showToast(toastMsg);
  }

  async function onDiscoverModels() {
    if (discoveringModels) return;
    setDiscoveringModels(true);
    try {
      const payload = {
        baseUrl: (form.modelBaseUrl || "").trim()
      };
      if (form.modelApiKey) payload.apiKey = form.modelApiKey;
      const res = await apiFetch("/api/models/discover", { method: "POST", body: payload });
      const list = Array.isArray(res?.models) ? res.models : [];
      setDiscoveredModels(list);
      setModelFilter("");
      if (list.length === 0) {
        showToast("接口连接成功，但未返回任何模型");
      } else {
        const cur = (form.modelName || "").trim();
        if (!cur || !list.some((m) => m.id === cur)) {
          setForm((prev) => ({ ...prev, modelName: list[0].id }));
        }
        showToast(`已获取 ${list.length} 个可用模型`);
      }
    } catch (err) {
      showToast(err?.message || "获取可用模型失败");
    } finally {
      setDiscoveringModels(false);
    }
  }

  function onAddFallbackModel() {
    const pick = String(form.modelName || "").trim();
    if (!pick) return;
    const existing = String(form.modelChain || "")
      .split(/[,\n;]/)
      .map((s) => s.trim())
      .filter(Boolean);
    if (existing.includes(pick)) {
      showToast("该模型已在备用链中");
      return;
    }
    setForm((prev) => ({ ...prev, modelChain: [...existing, pick].join(", ") }));
    showToast(`已将 ${pick} 加入备用链`);
  }

  async function onSaveModel(e) {
    e?.preventDefault();
    const payload = {
      engine: form.engine,
      smartSplitEnabled: false,
      modelBaseUrl: form.modelBaseUrl,
      modelName: form.modelName,
      modelChain: form.modelChain
    };
    if (form.modelApiKey) payload.modelApiKey = form.modelApiKey;
    await apiFetch("/api/settings", { method: "PUT", body: payload });
    await refreshSystemAndSettings();
    showToast("模型配置已保存");
  }

  async function onSaveVoice(e) {
    e?.preventDefault();
    const payload = {
      ttsProvider: form.ttsProvider,
      ttsVoice: form.ttsVoice,
      ttsRate: Number(form.ttsRate ?? 1.0),
      ttsPitch: Number(form.ttsPitch ?? 0),
      ttsBaseUrl: form.ttsBaseUrl,
      ttsModel: form.ttsModel,
      sttProvider: form.sttProvider,
      sttBaseUrl: form.sttBaseUrl,
      sttModel: form.sttModel,
      sttLanguage: form.sttLanguage
    };
    if (form.ttsApiKey) payload.ttsApiKey = form.ttsApiKey;
    if (form.sttApiKey) payload.sttApiKey = form.sttApiKey;
    await apiFetch("/api/settings", { method: "PUT", body: payload });
    await refreshSystemAndSettings();
    showToast("语音设置已保存");
  }

  async function onSaveSearch(e) {
    e?.preventDefault();
    const payload = {
      searchProvider: form.searchProvider,
      searchEngine: form.searchEngine,
      searchBaseUrl: form.searchBaseUrl
    };
    if (form.searchApiKey) payload.searchApiKey = form.searchApiKey;
    await apiFetch("/api/settings", { method: "PUT", body: payload });
    await refreshSystemAndSettings();
    showToast("联网搜索设置已保存");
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
    showToast("已添加定时提醒");
  }

  async function onCancelTask(id) {
    await apiFetch(`/api/scheduler/tasks/${encodeURIComponent(id)}`, { method: "DELETE" });
    await refreshScheduler();
    showToast("提醒已取消");
  }

  const world = state.stateSnapshot?.worldFacts || {};
  const voiceStatus = state.voiceStatus || {};
  const voices = Array.isArray(voiceStatus.voices) && voiceStatus.voices.length > 0
    ? voiceStatus.voices
    : [{ id: "zh-CN-XiaoyiNeural", label: "晓伊 · 俏皮甜美（推荐）" }];
  const offline = voiceStatus.offlineAsr || {};
  const ttsBusy = state.ttsState?.state && state.ttsState.state !== "idle";
  const modelSizeMb = offline.modelSizeBytes ? `${Math.round(offline.modelSizeBytes / 1048576)} MB` : "";
  const pendingCount = (state.schedulerTasks || []).filter((t) => t.status === "pending").length;

  return html`
    <div class="scroll-pane">
      <div class="page-shell">
        <div class="card">
          <div class="card-title">外观与快捷开关</div>

          <div class="field-group">
            <span class="field-label">界面主题</span>
            <div class="seg-bar">
              ${[
                { id: "follow", label: "跟随系统" },
                { id: "dark", label: "深色" },
                { id: "light", label: "浅色" }
              ].map((item) => html`
                <button
                  key=${item.id}
                  type="button"
                  class="seg-btn ${form.themeMode === item.id ? "active" : ""}"
                  onClick=${() => saveQuickSetting({ themeMode: item.id }, `已切换为${item.label}`)}
                >${item.label}</button>
              `)}
            </div>
          </div>

          <div class="field-group">
            <div class="row" style="justify-content:space-between;">
              <span class="field-label">主题强调色</span>
              <span class="muted" style="font-size:11px;">${String(form.accentColor || DEFAULT_ACCENT_COLOR).toUpperCase()}</span>
            </div>
            <div class="accent-swatch-row">
              ${ACCENT_PRESETS.map((preset) => {
                const isActive = normalizeAccentHex(form.accentColor) === preset.hex;
                return html`
                  <button
                    key=${preset.id}
                    type="button"
                    class="accent-swatch ${isActive ? "active" : ""}"
                    style="background:${preset.hex};"
                    title=${preset.label}
                    aria-label=${preset.label}
                    onClick=${() => saveQuickSetting({ accentColor: preset.hex }, `已切换为${preset.label}`)}
                  ></button>
                `;
              })}
              <label class="btn sm accent-custom-btn" title="自定义强调色">
                <span class="accent-custom-dot" style="background:${form.accentColor || DEFAULT_ACCENT_COLOR};"></span>
                <input
                  type="color"
                  value=${form.accentColor || DEFAULT_ACCENT_COLOR}
                  onInput=${(e) => {
                    const hex = normalizeAccentHex(e.target.value, DEFAULT_ACCENT_COLOR);
                    setForm((prev) => ({ ...prev, accentColor: hex }));
                    applyAccentColor(hex, form.themeMode || "follow");
                  }}
                  onChange=${(e) => saveQuickSetting({ accentColor: normalizeAccentHex(e.target.value, DEFAULT_ACCENT_COLOR) }, "已更新自定义主题色")}
                />
                <span>自定义</span>
              </label>
              ${normalizeAccentHex(form.accentColor) !== DEFAULT_ACCENT_COLOR ? html`
                <button
                  type="button"
                  class="btn sm"
                  onClick=${() => saveQuickSetting({ accentColor: DEFAULT_ACCENT_COLOR }, "已恢复默认蓝色主题")}
                >恢复默认蓝</button>
              ` : null}
            </div>
          </div>

          <label class="toggle-row">
            <span>悬浮助手球</span>
            <span class="switch-pill">
              <input
                type="checkbox"
                checked=${Boolean(form.floatingEnabled)}
                onChange=${(e) => saveQuickSetting({ floatingEnabled: e.target.checked }, e.target.checked ? "已开启悬浮助手球" : "已关闭悬浮助手球")}
              />
              <span class="switch-thumb"></span>
            </span>
          </label>

          <label class="toggle-row">
            <span>收到回复自动朗读</span>
            <span class="switch-pill">
              <input
                type="checkbox"
                checked=${Boolean(form.voiceAutoSpeak)}
                onChange=${(e) => saveQuickSetting({ voiceAutoSpeak: e.target.checked }, e.target.checked ? "已开启自动朗读" : "已关闭自动朗读")}
              />
              <span class="switch-thumb"></span>
            </span>
          </label>

          <label class="toggle-row">
            <span>语音识别后自动发送</span>
            <span class="switch-pill">
              <input
                type="checkbox"
                checked=${Boolean(form.voiceAutoSend)}
                onChange=${(e) => saveQuickSetting({ voiceAutoSend: e.target.checked }, e.target.checked ? "已开启识别后自动发送" : "已关闭识别后自动发送")}
              />
              <span class="switch-thumb"></span>
            </span>
          </label>

          ${nativeBridge ? html`
            <div class="row" style="padding-top:4px;">
              <button type="button" class="btn sm" onClick=${() => nativeBridge.openFloatingOrb?.()}>唤醒悬浮球</button>
              <button
                type="button"
                class="btn sm"
                onClick=${() => {
                  if (typeof nativeBridge.openAiBrowser === "function") nativeBridge.openAiBrowser();
                  else showToast("请在手机端打开 AI 内置浏览器");
                }}
              >🌐 打开 AI 浏览器</button>
            </div>
          ` : null}
        </div>

        ${nativeBridge ? html`
          <div class="card">
            <div class="card-title">
              <span>手机权限</span>
              <span class="muted" style="font-weight:400;">点图标直达系统授权</span>
            </div>
            ${perms ? html`
              <div class="perm-grid">
                ${[
                  {
                    key: "accessibility",
                    title: "无障碍服务",
                    statusText: perms.accessibility ? "已连接" : "点此开启",
                    tone: perms.accessibility ? "ok" : "err",
                    icon: html`<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><circle cx="12" cy="5.5" r="2"/><path d="M5 9.5h14"/><path d="M12 9.5v5.5"/><path d="m9 20 3-5 3 5"/></svg>`
                  },
                  {
                    key: "overlay",
                    title: "悬浮窗",
                    statusText: perms.overlay ? "已开启" : "点此授权",
                    tone: perms.overlay ? "ok" : "err",
                    icon: html`<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><rect x="3.5" y="4.5" width="17" height="15" rx="3"/><rect x="11" y="8" width="6.5" height="5" rx="1.5"/></svg>`
                  },
                  {
                    key: "notifications",
                    title: "通知监听",
                    statusText: perms.notifications ? "已开启" : "点此设置",
                    tone: perms.notifications ? "ok" : "warn",
                    icon: html`<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><path d="M18 15H6c1.2-1.5 2-3.3 2-5.5a4 4 0 1 1 8 0c0 2.2.8 4 2 5.5Z"/><path d="M10.2 19a2 2 0 0 0 3.6 0"/></svg>`
                  },
                  {
                    key: "battery",
                    title: "电池白名单",
                    statusText: perms.batteryIgnored ? "已豁免" : "点此豁免",
                    tone: perms.batteryIgnored ? "ok" : "warn",
                    icon: html`<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><rect x="3" y="7" width="16" height="10" rx="2"/><path d="M21 10.5v3"/><path d="m11.5 9.5-2 3h3l-1.5 2.5"/></svg>`
                  },
                  {
                    key: "root",
                    title: "Root 权限",
                    statusText: perms.root ? "已接管" : "一键自授",
                    tone: perms.root ? "ok" : "warn",
                    icon: html`<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><path d="M12 3 4.5 6.2v5.3c0 4.6 3.1 8.6 7.5 9.8 4.4-1.2 7.5-5.2 7.5-9.8V6.2L12 3Z"/><path d="m9.5 12 1.8 1.8 3.5-3.6"/></svg>`
                  },
                  {
                    key: "microphone",
                    title: "麦克风",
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
          </div>
        ` : null}

        <form class="card" onSubmit=${onSaveModel}>
          <div class="card-title">AI 模型连接</div>
          <div class="field-group">
            <label class="field-label">接口地址 (Base URL)</label>
            <input class="input" placeholder="https://.../v1" value=${form.modelBaseUrl} onInput=${(e) => setForm({ ...form, modelBaseUrl: e.target.value })} />
          </div>
          <div class="field-group">
            <label class="field-label">API Key</label>
            <input class="input" type="password" placeholder="已存: ${settings.maskedModelApiKey || "未设置"}，留空不修改" value=${form.modelApiKey} onInput=${(e) => setForm({ ...form, modelApiKey: e.target.value })} />
          </div>
          <div class="field-group">
            <div class="row" style="justify-content:space-between;align-items:center;">
              <label class="field-label" style="margin:0;">模型名称</label>
              <button
                type="button"
                class="btn sm"
                disabled=${discoveringModels}
                onClick=${onDiscoverModels}
              >${discoveringModels ? "获取中…" : "获取可用模型"}</button>
            </div>
            <input class="input" placeholder="例如：gpt-4o / deepseek-chat" value=${form.modelName} onInput=${(e) => setForm({ ...form, modelName: e.target.value })} />
            ${discoveredModels.length > 0 ? (() => {
              const kw = modelFilter.trim().toLowerCase();
              const filtered = kw
                ? discoveredModels.filter((m) => String(m.id || "").toLowerCase().includes(kw))
                : discoveredModels;
              return html`
                <div style="display:flex;flex-direction:column;gap:6px;margin-top:6px;">
                  ${discoveredModels.length > 12 ? html`
                    <input
                      class="input"
                      placeholder="筛选模型（共 ${discoveredModels.length} 个）"
                      value=${modelFilter}
                      onInput=${(e) => setModelFilter(e.target.value)}
                    />
                  ` : null}
                  <div class="row" style="gap:6px;flex-wrap:nowrap;">
                    <select
                      class="select"
                      style="flex:1;min-width:0;"
                      value=${filtered.some((m) => m.id === form.modelName) ? form.modelName : ""}
                      onChange=${(e) => {
                        const val = e.target.value;
                        if (val) setForm((prev) => ({ ...prev, modelName: val }));
                      }}
                    >
                      <option value="">选择模型（${filtered.length} 个可选）</option>
                      ${filtered.map((m) => html`
                        <option key=${m.id} value=${m.id}>${m.ownedBy ? `${m.id} (${m.ownedBy})` : m.id}</option>
                      `)}
                    </select>
                    <button type="button" class="btn sm" style="white-space:nowrap;" onClick=${onAddFallbackModel}>加入备用链</button>
                  </div>
                </div>
              `;
            })() : null}
          </div>

          <details class="inline-fold">
            <summary>进阶模型设置</summary>
            <div class="fold-body">
              <div class="field-group">
                <label class="field-label">推理引擎</label>
                <select class="select" value=${form.engine} onChange=${(e) => setForm({ ...form, engine: e.target.value })}>
                  <option value="openclaw">OpenClaw 智能体（全链路统一稳定模式）</option>
                  <option value="native_loop">轻量直连模式</option>
                </select>
              </div>
              <div class="field-group">
                <label class="field-label">备用模型链（逗号分隔）</label>
                <input class="input" placeholder="可选，主模型不可用时自动切换" value=${form.modelChain} onInput=${(e) => setForm({ ...form, modelChain: e.target.value })} />
              </div>
            </div>
          </details>

          <div class="row" style="justify-content:flex-end;">
            <button class="btn primary" type="submit">保存模型配置</button>
          </div>
        </form>

        <form class="card" onSubmit=${onSaveVoice}>
          <div class="card-title">语音与音色</div>

          <div class="row" style="align-items:flex-end;">
            <div class="field-group" style="flex:1 1 180px;">
              <label class="field-label">朗读音色</label>
              <select class="select" value=${form.ttsVoice} onChange=${(e) => setForm({ ...form, ttsVoice: e.target.value })}>
                ${voices.map((v) => html`<option key=${v.id} value=${v.id}>${v.label}</option>`)}
              </select>
            </div>
            <button
              type="button"
              class="btn ${ttsBusy ? "danger" : ""}"
              onClick=${() => onPreviewVoice().catch((err) => showToast(err?.message || "试听失败"))}
            >${ttsBusy ? "⏹ 停止" : "🔊 试听"}</button>
          </div>

          <div style="padding:10px 12px;border-radius:14px;background:var(--bg-soft);border:1px solid var(--border-subtle);display:flex;flex-direction:column;gap:7px;">
            <div class="row" style="justify-content:space-between;">
              <strong style="font-size:12.5px;">本地离线中文识别（免 Key）</strong>
              <span class="chip ${offline.ready ? "green" : (offline.state === "error" ? "rose" : "amber")}">
                ${offline.ready ? `已就绪 ${modelSizeMb}` : (offline.installing ? `下载中 ${offline.progress || 0}%` : (offline.state === "error" ? "安装异常" : "未下载"))}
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
                  ${offline.installing ? "正在下载…" : "下载 (~95MB)"}
                </button>
              ` : html`
                <button type="button" class="btn sm danger" onClick=${onRemoveOfflineAsr}>卸载</button>
              `}
            </div>
          </div>

          <details class="inline-fold">
            <summary>更多语音引擎与语速微调</summary>
            <div class="fold-body">
              <div class="field-group">
                <label class="field-label">TTS 引擎</label>
                <select class="select" value=${form.ttsProvider} onChange=${(e) => setForm({ ...form, ttsProvider: e.target.value })}>
                  <option value="edge">Edge 免费神经语音（推荐）</option>
                  <option value="openai">OpenAI 兼容接口</option>
                  <option value="system">Android 系统语音</option>
                </select>
              </div>
              ${form.ttsProvider === "openai" ? html`
                <input class="input" placeholder="TTS Base URL" value=${form.ttsBaseUrl} onInput=${(e) => setForm({ ...form, ttsBaseUrl: e.target.value })} />
                <input class="input" type="password" placeholder="TTS API Key（已存: ${settings.maskedTtsApiKey || "留空复用主 Key"}）" value=${form.ttsApiKey} onInput=${(e) => setForm({ ...form, ttsApiKey: e.target.value })} />
                <div class="row">
                  <input class="input" style="flex:1;min-width:0;" placeholder="TTS Model" value=${form.ttsModel} onInput=${(e) => setForm({ ...form, ttsModel: e.target.value })} />
                  <input class="input" style="flex:1;min-width:0;" placeholder="Voice 名" value=${form.ttsVoice} onInput=${(e) => setForm({ ...form, ttsVoice: e.target.value })} />
                </div>
              ` : null}
              <label class="row" style="gap:8px;flex-wrap:nowrap;">
                <span class="muted" style="white-space:nowrap;min-width:74px;">语速 ${Number(form.ttsRate || 1).toFixed(2)}x</span>
                <input type="range" min="0.7" max="1.5" step="0.05" style="flex:1;min-width:0;" value=${form.ttsRate} onInput=${(e) => setForm({ ...form, ttsRate: Number(e.target.value) })} />
              </label>
              <label class="row" style="gap:8px;flex-wrap:nowrap;">
                <span class="muted" style="white-space:nowrap;min-width:74px;">音调 ${form.ttsPitch >= 0 ? "+" : ""}${form.ttsPitch}Hz</span>
                <input type="range" min="-10" max="10" step="1" style="flex:1;min-width:0;" value=${form.ttsPitch} onInput=${(e) => setForm({ ...form, ttsPitch: Number(e.target.value) })} />
              </label>
              <div class="field-group">
                <label class="field-label">STT 识别引擎</label>
                <select class="select" value=${form.sttProvider} onChange=${(e) => setForm({ ...form, sttProvider: e.target.value })}>
                  <option value="auto">自动（本地离线优先 → 云端）</option>
                  <option value="offline">仅本地离线识别</option>
                  <option value="openai">OpenAI 兼容接口</option>
                  <option value="system">Android 系统识别</option>
                </select>
              </div>
              <input class="input" placeholder="可选云端 STT Base URL" value=${form.sttBaseUrl} onInput=${(e) => setForm({ ...form, sttBaseUrl: e.target.value })} />
              <div class="row">
                <input class="input" type="password" style="flex:1;min-width:0;" placeholder="STT API Key（已存: ${settings.maskedSttApiKey || "留空复用主 Key"}）" value=${form.sttApiKey} onInput=${(e) => setForm({ ...form, sttApiKey: e.target.value })} />
                <input class="input" style="flex:1;min-width:0;" placeholder="STT Model" value=${form.sttModel} onInput=${(e) => setForm({ ...form, sttModel: e.target.value })} />
              </div>
            </div>
          </details>

          <div class="row" style="justify-content:flex-end;">
            <button class="btn primary" type="submit">保存语音设置</button>
          </div>
        </form>

        <details class="card settings-fold">
          <summary>
            <span>定时提醒</span>
            <span class="chip">${pendingCount} 条待触发</span>
          </summary>
          <div class="fold-body">
            <form class="row" onSubmit=${onAddReminder}>
              <input class="input" style="flex:1;min-width:140px;" placeholder="提醒事项内容" value=${schTitle} onInput=${(e) => setSchTitle(e.target.value)} />
              <input class="input" style="width:76px;" type="number" min="1" value=${schDelayMin} onInput=${(e) => setSchDelayMin(e.target.value)} />
              <span class="muted">分钟后</span>
              <button class="btn sm primary" type="submit">添加</button>
            </form>
            <div style="display:flex;flex-direction:column;gap:6px;">
              ${state.schedulerTasks.slice(0, 8).map((t) => html`
                <div key=${t.id} class="row" style="padding:7px 10px;background:var(--bg-soft);border-radius:10px;">
                  <span class="chip ${t.status === "pending" ? "accent" : ""}">${t.status === "pending" ? "待触发" : t.status}</span>
                  <span style="flex:1;min-width:0;">${t.title}</span>
                  <span class="muted">${new Date(t.dueAt).toLocaleTimeString()}</span>
                  ${t.status === "pending" ? html`
                    <button class="btn sm danger" type="button" onClick=${() => onCancelTask(t.id)}>取消</button>
                  ` : null}
                </div>
              `)}
            </div>
          </div>
        </details>

        <details class="card settings-fold">
          <summary>联网搜索设置</summary>
          <form class="fold-body" onSubmit=${onSaveSearch}>
            <div class="row">
              <div class="field-group" style="flex:1 1 160px;">
                <label class="field-label">搜索方式</label>
                <select class="select" value=${form.searchProvider} onChange=${(e) => setForm({ ...form, searchProvider: e.target.value })}>
                  <option value="auto">自动（有 Key 走 API，无 Key 走内置浏览器）</option>
                  <option value="tavily">Tavily Search API</option>
                  <option value="brave">Brave Search API</option>
                  <option value="serper">Serper API</option>
                  <option value="custom">自定义 Search API</option>
                  <option value="browser">仅用内置浏览器抓取</option>
                </select>
              </div>
              <div class="field-group" style="flex:1 1 140px;">
                <label class="field-label">默认搜索引擎</label>
                <select class="select" value=${form.searchEngine} onChange=${(e) => setForm({ ...form, searchEngine: e.target.value })}>
                  <option value="bing">Bing 必应</option>
                  <option value="baidu">百度</option>
                  <option value="duckduckgo">DuckDuckGo</option>
                  <option value="google">Google</option>
                </select>
              </div>
            </div>
            <div class="row">
              <input class="input" type="password" style="flex:1 1 160px;min-width:0;" placeholder="Search API Key（已存: ${settings.maskedSearchApiKey || "免 Key 走内置浏览器"}）" value=${form.searchApiKey} onInput=${(e) => setForm({ ...form, searchApiKey: e.target.value })} />
              <input class="input" style="flex:1 1 160px;min-width:0;" placeholder="可选自定义 Endpoint URL" value=${form.searchBaseUrl} onInput=${(e) => setForm({ ...form, searchBaseUrl: e.target.value })} />
            </div>
            <div class="row" style="justify-content:flex-end;">
              <button class="btn primary" type="submit">保存搜索设置</button>
            </div>
          </form>
        </details>

        <details class="card settings-fold">
          <summary>局域网电脑连接</summary>
          <div class="fold-body">
            <div class="banner warn">
              ⚠ 仅限可信局域网开启；开启后重启服务即可在电脑浏览器访问本页面。
            </div>
            <label class="toggle-row">
              <span>允许可信局域网接入</span>
              <span class="switch-pill">
                <input
                  type="checkbox"
                  checked=${Boolean(form.remoteAccessEnabled)}
                  onChange=${async (e) => {
                    const enabled = e.target.checked;
                    setForm((f) => ({ ...f, remoteAccessEnabled: enabled }));
                    await apiFetch("/api/settings", { method: "PUT", body: { remoteAccessEnabled: enabled } });
                    showToast("已更新局域网访问开关，重启服务后生效");
                  }}
                />
                <span class="switch-thumb"></span>
              </span>
            </label>
            <div class="row">
              <button class="btn primary" type="button" onClick=${() => issuePairCode()}>生成 6 位配对码</button>
              <button class="btn danger" type="button" onClick=${async () => { await apiFetch("/api/auth/pair-revoke", { method: "POST" }); showToast("已吊销全部设备访问权限"); }}>吊销全部设备</button>
            </div>
            ${state.pairCodeInfo ? html`
              <div class="banner info">
                <span>配对码：<strong style="font-size:18px;letter-spacing:3px;">${state.pairCodeInfo.code}</strong>（5 分钟内单次有效）</span>
              </div>
            ` : null}
          </div>
        </details>

        <details class="card settings-fold">
          <summary>运行状态与手机健康（只读）</summary>
          <div class="fold-body">
            <div class="row">
              <span class="chip ${sys?.bridgeReachable ? "green" : "rose"}">${sys?.bridgeReachable ? "服务在线" : "服务离线"}</span>
              ${privStatus ? html`
                <span class="chip ${privStatus.backend === "none" ? "amber" : "green"}">
                  特权：${privStatus.backendLabel || "无特权"}
                </span>
              ` : null}
              ${world.batteryPercent >= 0 ? html`
                <span class="chip">电量 ${world.batteryPercent}%${world.charging ? "（充电中）" : ""}${Number.isFinite(Number(world.batteryTemperatureC)) ? ` · ${Number(world.batteryTemperatureC).toFixed(1)}°C` : ""}</span>
              ` : null}
              ${Number(world.ramUsedPercent) >= 0 ? html`
                <span class="chip">内存 ${world.ramUsedPercent}%</span>
              ` : null}
              ${Number(world.cpuUsagePercent) >= 0 ? html`
                <span class="chip">CPU ${world.cpuUsagePercent}%</span>
              ` : null}
              ${world.healthLevel && world.healthLevel !== "unknown" ? html`
                <span class="chip ${world.healthLevel === "healthy" ? "green" : (world.healthLevel === "critical" || world.healthLevel === "danger" ? "rose" : "amber")}">健康 ${world.healthLevel}</span>
              ` : null}
              ${sys?.takeover?.running ? html`
                <span class="chip accent">接管中 · ${sys.takeover.app || sys.takeover.package}</span>
              ` : null}
            </div>

            <div class="row">
              <button type="button" class="btn sm" onClick=${() => {
                refreshSystemAndSettings();
                if (nativeBridge && typeof nativeBridge.getPrivilegeStatus === "function") {
                  try { setPrivStatus(JSON.parse(nativeBridge.getPrivilegeStatus())); } catch {}
                }
              }}>刷新</button>
              ${privStatus?.shizukuAlive && !privStatus?.shizukuGranted && nativeBridge && typeof nativeBridge.requestShizukuPermission === "function" ? html`
                <button type="button" class="btn sm primary" onClick=${() => {
                  const ok = nativeBridge.requestShizukuPermission();
                  showToast(ok ? "已发起 Shizuku 授权请求" : "请先在 Shizuku 中启动服务");
                }}>授权 Shizuku</button>
              ` : null}
              ${privStatus?.shizukuInstalled && !privStatus?.shizukuAlive && nativeBridge && typeof nativeBridge.openShizukuApp === "function" ? html`
                <button type="button" class="btn sm primary" onClick=${() => {
                  const ok = nativeBridge.openShizukuApp();
                  if (!ok) showToast("无法打开 Shizuku 应用");
                }}>打开 Shizuku</button>
              ` : null}
              ${privStatus?.backend && privStatus.backend !== "none" && nativeBridge && typeof nativeBridge.grantAllPrivilegedPermissions === "function" ? html`
                <button type="button" class="btn sm" onClick=${() => {
                  try {
                    const res = JSON.parse(nativeBridge.grantAllPrivilegedPermissions());
                    showToast(res.message || (res.ok ? "权限自授完成" : "权限自授失败"));
                    if (typeof nativeBridge.getPermissionsStatus === "function") {
                      setPerms(JSON.parse(nativeBridge.getPermissionsStatus()));
                    }
                    if (typeof nativeBridge.getPrivilegeStatus === "function") {
                      setPrivStatus(JSON.parse(nativeBridge.getPrivilegeStatus()));
                    }
                  } catch {
                    showToast("执行失败");
                  }
                }}>一键自授权限</button>
              ` : null}
              ${perms && !perms.accessibility && nativeBridge && typeof nativeBridge.openPermissionPage === "function" ? html`
                <button type="button" class="btn sm" onClick=${() => nativeBridge.openPermissionPage("accessibility")}>开启无障碍</button>
              ` : null}
              ${perms && !perms.overlay && nativeBridge && typeof nativeBridge.openPermissionPage === "function" ? html`
                <button type="button" class="btn sm" onClick=${() => nativeBridge.openPermissionPage("overlay")}>开启悬浮窗</button>
              ` : null}
              ${nativeBridge && typeof nativeBridge.pickSafDirectory === "function" ? html`
                <button type="button" class="btn sm" onClick=${() => nativeBridge.pickSafDirectory()}>绑定只读目录(SAF)</button>
              ` : null}
              ${nativeBridge && typeof nativeBridge.restartDaemon === "function" ? html`
                <button type="button" class="btn sm danger" onClick=${() => { nativeBridge.restartDaemon(); showToast("已发送重启指令"); }}>重启服务</button>
              ` : null}
            </div>
            ${privStatus?.backend === "none" ? html`
              <div class="muted" style="font-size:12px;">
                ${privStatus.shizukuAlive
                  ? "检测到 Shizuku 已运行，点击「授权 Shizuku」即可自动开启无障碍、虚拟屏与后台保活权。"
                  : (privStatus.shizukuInstalled
                    ? "已安装 Shizuku 但服务未启动，点击「打开 Shizuku」通过无线调试激活后即可免 Root 使用。"
                    : "无 Root 手机安装并激活 Shizuku 后，即可免 Root 自动授予无障碍、悬浮窗与虚拟屏能力。")}
              </div>
            ` : null}

            <details class="inline-fold">
              <summary>最近运行日志（${(sys?.recentLogs || []).length} 行）</summary>
              <pre style="margin:6px 0 0;white-space:pre-wrap;font-size:11px;color:var(--muted);">${(sys?.recentLogs || []).join("\n") || "暂无日志"}</pre>
            </details>
          </div>
        </details>
      </div>
    </div>
  `;
}
