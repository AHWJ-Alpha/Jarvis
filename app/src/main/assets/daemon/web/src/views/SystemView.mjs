import { html, useEffect, useRef, useState } from "../../vendor/preact-htm.mjs";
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
  const [learnedSkills, setLearnedSkills] = useState([]);
  const [adbPairPort, setAdbPairPort] = useState("");
  const [adbPairCode, setAdbPairCode] = useState("");
  const [adbConnectPort, setAdbConnectPort] = useState("");
  const [adbBusy, setAdbBusy] = useState(false);
  const [profileName, setProfileName] = useState("");
  const [profileProvider, setProfileProvider] = useState("");
  const [profileFallback, setProfileFallback] = useState(false);
  const [editingProfileId, setEditingProfileId] = useState("");
  const [checkingUpdate, setCheckingUpdate] = useState(false);
  const [addFallbackPickId, setAddFallbackPickId] = useState("");
  const [dragFbState, setDragFbState] = useState({ draggingIdx: -1, overIdx: -1 });
  const [floatingAvatarPreview, setFloatingAvatarPreview] = useState({ hasCustom: false, dataUrl: "" });
  const [cropSrcUrl, setCropSrcUrl] = useState("");
  const [cropZoom, setCropZoom] = useState(1);
  const [cropOffset, setCropOffset] = useState({ x: 0, y: 0 });
  const cropImgRef = useRef(null);
  const cropCanvasRef = useRef(null);
  const cropDragRef = useRef({ active: false, startX: 0, startY: 0, origX: 0, origY: 0 });

  function refreshFloatingAvatarPreview() {
    if (nativeBridge && typeof nativeBridge.getFloatingAvatarPreview === "function") {
      try {
        const res = JSON.parse(nativeBridge.getFloatingAvatarPreview());
        setFloatingAvatarPreview({ hasCustom: Boolean(res?.hasCustom), dataUrl: res?.dataUrl || "" });
      } catch {}
    }
  }

  function drawCropCanvas(img, zoomVal, offX, offY) {
    const canvas = cropCanvasRef.current;
    if (!canvas || !img) return;
    const ctx = canvas.getContext("2d");
    const size = canvas.width;
    ctx.clearRect(0, 0, size, size);
    const baseScale = Math.max(size / img.naturalWidth, size / img.naturalHeight);
    const scale = baseScale * zoomVal;
    const drawW = img.naturalWidth * scale;
    const drawH = img.naturalHeight * scale;
    const maxShiftX = Math.max(0, (drawW - size) / 2);
    const maxShiftY = Math.max(0, (drawH - size) / 2);
    const clampedX = Math.max(-maxShiftX, Math.min(maxShiftX, offX));
    const clampedY = Math.max(-maxShiftY, Math.min(maxShiftY, offY));
    const dx = (size - drawW) / 2 + clampedX;
    const dy = (size - drawH) / 2 + clampedY;
    ctx.drawImage(img, dx, dy, drawW, drawH);
  }

  useEffect(() => {
    if (!cropSrcUrl) {
      cropImgRef.current = null;
      return;
    }
    const img = new Image();
    img.onload = () => {
      cropImgRef.current = img;
      setCropZoom(1);
      setCropOffset({ x: 0, y: 0 });
      drawCropCanvas(img, 1, 0, 0);
    };
    img.src = cropSrcUrl;
  }, [cropSrcUrl]);

  useEffect(() => {
    if (cropImgRef.current) {
      drawCropCanvas(cropImgRef.current, cropZoom, cropOffset.x, cropOffset.y);
    }
  }, [cropZoom, cropOffset]);

  function onCropPointerDown(e) {
    if (e.button && e.button !== 0) return;
    try { e.currentTarget.setPointerCapture?.(e.pointerId); } catch {}
    cropDragRef.current = {
      active: true,
      startX: e.clientX,
      startY: e.clientY,
      origX: cropOffset.x,
      origY: cropOffset.y
    };
  }

  function onCropPointerMove(e) {
    const d = cropDragRef.current;
    if (!d.active || !cropImgRef.current) return;
    const size = cropCanvasRef.current?.width || 512;
    const ratio = size / 248;
    const img = cropImgRef.current;
    const baseScale = Math.max(size / img.naturalWidth, size / img.naturalHeight);
    const drawW = img.naturalWidth * baseScale * cropZoom;
    const drawH = img.naturalHeight * baseScale * cropZoom;
    const maxShiftX = Math.max(0, (drawW - size) / 2);
    const maxShiftY = Math.max(0, (drawH - size) / 2);
    const nx = Math.max(-maxShiftX, Math.min(maxShiftX, d.origX + (e.clientX - d.startX) * ratio));
    const ny = Math.max(-maxShiftY, Math.min(maxShiftY, d.origY + (e.clientY - d.startY) * ratio));
    setCropOffset({ x: nx, y: ny });
  }

  function onCropPointerEnd(e) {
    if (!cropDragRef.current.active) return;
    cropDragRef.current.active = false;
    try { e.currentTarget.releasePointerCapture?.(e.pointerId); } catch {}
  }

  function onConfirmCropAvatar() {
    const canvas = cropCanvasRef.current;
    if (!canvas) return;
    const dataUrl = canvas.toDataURL("image/jpeg", 0.92);
    if (nativeBridge && typeof nativeBridge.saveFloatingAvatarCropped === "function") {
      const ok = nativeBridge.saveFloatingAvatarCropped(dataUrl);
      if (ok) {
        setCropSrcUrl("");
        refreshFloatingAvatarPreview();
        showToast("已应用自定义悬浮窗图案");
      } else {
        showToast("保存悬浮窗图案失败");
      }
    }
  }

  const modelProfiles = Array.isArray(settings.modelProfiles) ? settings.modelProfiles : [];
  const profileById = new Map(modelProfiles.map((p) => [p.id, p]));
  const fallbackIds = Array.isArray(settings.fallbackProfileIds)
    ? settings.fallbackProfileIds.filter((id) => profileById.has(id))
    : modelProfiles.filter((p) => p.isFallback).map((p) => p.id);
  const orderedFallbackProfiles = fallbackIds.map((id) => profileById.get(id)).filter(Boolean);
  const availableToAddFallback = modelProfiles.filter((p) => !fallbackIds.includes(p.id));

  async function saveFallbackOrder(nextIds, toastMsg = "") {
    await apiFetch("/api/model-profiles/fallback-order", {
      method: "PUT",
      body: { profileIds: nextIds }
    });
    await refreshSystemAndSettings();
    if (toastMsg) showToast(toastMsg);
  }

  function moveFallbackItem(fromIdx, toIdx) {
    if (fromIdx === toIdx || fromIdx < 0 || toIdx < 0 || fromIdx >= fallbackIds.length || toIdx >= fallbackIds.length) return;
    const next = fallbackIds.slice();
    const [moved] = next.splice(fromIdx, 1);
    next.splice(toIdx, 0, moved);
    saveFallbackOrder(next, "已更新备选模型调用顺序").catch(() => {});
  }

  function onFallbackHandlePointerDown(e, idx) {
    if (e.button && e.button !== 0) return;
    e.stopPropagation();
    try { e.currentTarget.setPointerCapture?.(e.pointerId); } catch {}
    setDragFbState({ draggingIdx: idx, overIdx: idx });
  }

  function onFallbackHandlePointerMove(e) {
    if (dragFbState.draggingIdx < 0) return;
    const el = document.elementFromPoint(e.clientX, e.clientY)?.closest?.(".fallback-order-item");
    if (!el) return;
    const nextOver = Number(el.getAttribute("data-fb-idx"));
    if (Number.isInteger(nextOver) && nextOver >= 0 && nextOver < fallbackIds.length && nextOver !== dragFbState.overIdx) {
      try { window.JarvisNative?.haptic?.("tick"); } catch {}
      setDragFbState((prev) => ({ ...prev, overIdx: nextOver }));
    }
  }

  function onFallbackHandlePointerEnd(e) {
    if (dragFbState.draggingIdx < 0) return;
    try { e.currentTarget.releasePointerCapture?.(e.pointerId); } catch {}
    const { draggingIdx, overIdx } = dragFbState;
    setDragFbState({ draggingIdx: -1, overIdx: -1 });
    if (overIdx >= 0 && overIdx !== draggingIdx) {
      moveFallbackItem(draggingIdx, overIdx);
    }
  }

  const PROVIDER_PRESETS = [
    { label: "DeepSeek", baseUrl: "https://api.deepseek.com/v1" },
    { label: "硅基流动", baseUrl: "https://api.siliconflow.cn/v1" },
    { label: "OpenRouter", baseUrl: "https://openrouter.ai/api/v1" },
    { label: "OpenAI", baseUrl: "https://api.openai.com/v1" },
    { label: "Kimi", baseUrl: "https://api.moonshot.cn/v1" },
    { label: "智谱", baseUrl: "https://open.bigmodel.cn/api/paas/v4" }
  ];

  async function onSaveAsProfile(activateNow = false) {
    const baseUrl = String(form.modelBaseUrl || "").trim();
    const model = String(form.modelName || "").trim();
    if (!baseUrl || !model) {
      showToast("请先填写接口地址和模型名称");
      return;
    }
    const body = {
      id: editingProfileId || "",
      name: profileName.trim(),
      provider: profileProvider.trim(),
      baseUrl,
      model,
      isFallback: Boolean(profileFallback),
      activate: Boolean(activateNow)
    };
    if (form.modelApiKey) body.apiKey = form.modelApiKey;
    await apiFetch("/api/model-profiles", { method: "POST", body });
    setEditingProfileId("");
    setProfileName("");
    setProfileProvider("");
    setProfileFallback(false);
    await refreshSystemAndSettings();
    showToast(activateNow ? `已保存并切换到 ${model}` : `已保存模型档案 ${model}`);
  }

  async function onActivateProfile(p) {
    await apiFetch(`/api/model-profiles/${encodeURIComponent(p.id)}/activate`, { method: "POST" });
    await refreshSystemAndSettings();
    showToast(`已切换主模型：${p.name || p.model}`);
  }

  async function onToggleProfileFallback(p) {
    const next = !p.isFallback;
    await apiFetch(`/api/model-profiles/${encodeURIComponent(p.id)}/fallback`, {
      method: "POST",
      body: { isFallback: next }
    });
    await refreshSystemAndSettings();
    showToast(next ? `已设为备选模型：${p.name || p.model}` : `已取消备选：${p.name || p.model}`);
  }

  async function onDeleteProfile(p) {
    await apiFetch(`/api/model-profiles/${encodeURIComponent(p.id)}`, { method: "DELETE" });
    if (editingProfileId === p.id) setEditingProfileId("");
    await refreshSystemAndSettings();
    showToast("已删除模型档案");
  }

  async function refreshLearnedSkills() {
    try {
      const res = await apiFetch("/api/skills");
      setLearnedSkills(Array.isArray(res?.skills) ? res.skills : []);
    } catch {}
  }

  function refreshPrivilegeStatusLocal() {
    if (nativeBridge && typeof nativeBridge.getPrivilegeStatus === "function") {
      try {
        const next = JSON.parse(nativeBridge.getPrivilegeStatus());
        setPrivStatus(next);
        if (next?.wirelessAdb?.pairingPort > 0 && !adbPairPort) {
          setAdbPairPort(String(next.wirelessAdb.pairingPort));
        }
        if (next?.wirelessAdb?.connectPort > 0 && !adbConnectPort) {
          setAdbConnectPort(String(next.wirelessAdb.connectPort));
        }
      } catch {}
    }
  }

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
      refreshLearnedSkills();
    }
    if (nativeBridge && typeof nativeBridge.getPermissionsStatus === "function") {
      try {
        setPerms(JSON.parse(nativeBridge.getPermissionsStatus()));
      } catch {}
    }
    refreshPrivilegeStatusLocal();
    refreshFloatingAvatarPreview();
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
    function onSkillsUpdate() {
      refreshLearnedSkills();
    }
    function onAvatarPicked(e) {
      const url = String(e?.detail?.dataUrl || "");
      if (url) setCropSrcUrl(url);
    }
    window.addEventListener("jarvis:permissions", onPermUpdate);
    window.addEventListener("jarvis:privilege-changed", onPrivUpdate);
    window.addEventListener("jarvis:skills-updated", onSkillsUpdate);
    window.addEventListener("jarvis:floating-avatar-picked", onAvatarPicked);
    return () => {
      window.removeEventListener("jarvis:permissions", onPermUpdate);
      window.removeEventListener("jarvis:privilege-changed", onPrivUpdate);
      window.removeEventListener("jarvis:skills-updated", onSkillsUpdate);
      window.removeEventListener("jarvis:floating-avatar-picked", onAvatarPicked);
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
                  onClick=${() => saveQuickSetting({ accentColor: DEFAULT_ACCENT_COLOR }, "已恢复默认品红主题")}
                >恢复默认品红</button>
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

          ${nativeBridge && typeof nativeBridge.pickFloatingAvatarImage === "function" ? html`
            <div class="row" style="justify-content:space-between;align-items:center;padding:8px 10px;border-radius:var(--tile-radius);background:var(--bg-soft);border:1px solid var(--border-subtle);">
              <div class="row" style="gap:10px;align-items:center;">
                <img
                  class="avatar-preview-thumb"
                  src=${floatingAvatarPreview.hasCustom && floatingAvatarPreview.dataUrl ? floatingAvatarPreview.dataUrl : "/assets/avatar.webp"}
                  alt="悬浮窗图案"
                />
                <div style="display:flex;flex-direction:column;gap:2px;">
                  <strong style="font-size:13px;">悬浮窗自定义图案</strong>
                  <span class="muted" style="font-size:11.5px;">${floatingAvatarPreview.hasCustom ? "已使用自定义裁剪图片" : "支持从相册选图自由缩放裁剪"}</span>
                </div>
              </div>
              <div class="row" style="gap:6px;">
                <button
                  type="button"
                  class="btn sm primary"
                  onClick=${() => nativeBridge.pickFloatingAvatarImage()}
                >相册裁剪</button>
                ${floatingAvatarPreview.hasCustom ? html`
                  <button
                    type="button"
                    class="btn sm"
                    onClick=${() => {
                      nativeBridge.resetFloatingAvatar?.();
                      refreshFloatingAvatarPreview();
                      showToast("已恢复默认悬浮窗图案");
                    }}
                  >恢复默认</button>
                ` : null}
              </div>
            </div>
          ` : null}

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
          <div class="row" style="justify-content:space-between;align-items:center;">
            <div class="card-title" style="margin:0;">AI 模型连接与多运营商切换</div>
            <span class="chip">${modelProfiles.length} 个档案</span>
          </div>

          ${modelProfiles.length > 0 ? html`
            <div class="profile-list">
              ${modelProfiles.map((p) => html`
                <div
                  key=${p.id}
                  class="profile-card ${p.isActive ? "active" : ""}"
                  onClick=${() => { if (!p.isActive) onActivateProfile(p).catch(() => {}); }}
                >
                  <div class="row" style="justify-content:space-between;align-items:center;">
                    <strong style="font-size:13px;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${p.name || p.model}</strong>
                    <div class="row" style="gap:4px;">
                      ${p.isActive ? html`<span class="chip green">主用</span>` : null}
                      ${p.isFallback ? html`<span class="chip accent">备选 #${p.fallbackOrder || ""}</span>` : null}
                    </div>
                  </div>
                  <div class="muted" style="font-size:11.5px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">
                    ${p.provider || "接口"} · ${p.model} · ${p.baseUrl}
                  </div>
                  <div class="row" style="gap:6px;" onClick=${(e) => e.stopPropagation()}>
                    ${!p.isActive ? html`
                      <button type="button" class="btn sm primary" onClick=${() => onActivateProfile(p).catch(() => {})}>切换主用</button>
                    ` : null}
                    <button type="button" class="btn sm ${p.isFallback ? "primary" : ""}" onClick=${() => onToggleProfileFallback(p).catch(() => {})}>
                      ${p.isFallback ? "移出备选" : "加入备选"}
                    </button>
                    <button type="button" class="btn sm" onClick=${() => {
                      setEditingProfileId(p.id);
                      setProfileName(p.name || "");
                      setProfileProvider(p.provider || "");
                      setProfileFallback(Boolean(p.isFallback));
                      setForm((prev) => ({ ...prev, modelBaseUrl: p.baseUrl || "", modelName: p.model || "", modelApiKey: "" }));
                      showToast(`正在编辑档案：${p.name || p.model}`);
                    }}>编辑</button>
                    <button type="button" class="btn sm danger" onClick=${() => onDeleteProfile(p).catch(() => {})}>删除</button>
                  </div>
                </div>
              `)}
            </div>
          ` : null}

          <div class="fallback-order-box">
            <div class="row" style="justify-content:space-between;align-items:center;">
              <strong style="font-size:13px;">备选模型调用顺序（主模型异常时按序切换）</strong>
              <span class="chip">${orderedFallbackProfiles.length} 个</span>
            </div>
            ${orderedFallbackProfiles.length === 0 ? html`
              <div class="muted" style="font-size:12px;">
                尚未添加备选模型。从下方选择已保存的模型档案加入，按住左侧「⋮⋮」可拖动调整先后顺序。
              </div>
            ` : html`
              <div class="fallback-order-list">
                ${orderedFallbackProfiles.map((fp, idx) => html`
                  <div
                    key=${fp.id}
                    data-fb-idx=${idx}
                    class="fallback-order-item ${dragFbState.draggingIdx === idx ? "dragging" : ""} ${dragFbState.overIdx === idx && dragFbState.draggingIdx >= 0 && dragFbState.draggingIdx !== idx ? "drag-over" : ""}"
                  >
                    <span
                      class="drag-handle"
                      title="按住拖动调整顺序"
                      onPointerDown=${(e) => onFallbackHandlePointerDown(e, idx)}
                      onPointerMove=${onFallbackHandlePointerMove}
                      onPointerUp=${onFallbackHandlePointerEnd}
                      onPointerCancel=${onFallbackHandlePointerEnd}
                    >⋮⋮</span>
                    <span class="chip accent" style="padding:2px 7px;">#${idx + 1}</span>
                    <div style="flex:1;min-width:0;">
                      <div style="font-size:12.5px;font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${fp.name || fp.model}</div>
                      <div class="muted" style="font-size:11px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${fp.provider || "接口"} · ${fp.model}</div>
                    </div>
                    <div class="row" style="gap:4px;flex-shrink:0;">
                      <button type="button" class="btn sm icon-pill" disabled=${idx === 0} title="上移" onClick=${() => moveFallbackItem(idx, idx - 1)}>↑</button>
                      <button type="button" class="btn sm icon-pill" disabled=${idx === orderedFallbackProfiles.length - 1} title="下移" onClick=${() => moveFallbackItem(idx, idx + 1)}>↓</button>
                      <button type="button" class="btn sm icon-pill danger" title="移出备选顺序" onClick=${() => {
                        saveFallbackOrder(fallbackIds.filter((id) => id !== fp.id), `已移出备选：${fp.name || fp.model}`).catch(() => {});
                      }}>✕</button>
                    </div>
                  </div>
                `)}
              </div>
            `}
            ${availableToAddFallback.length > 0 ? html`
              <div class="row" style="gap:6px;flex-wrap:nowrap;">
                <select
                  class="select"
                  style="flex:1;min-width:0;"
                  value=${addFallbackPickId}
                  onChange=${(e) => setAddFallbackPickId(e.target.value)}
                >
                  <option value="">选择已保存的模型档案加入备选顺序…</option>
                  ${availableToAddFallback.map((p) => html`
                    <option key=${p.id} value=${p.id}>${p.name || p.model} (${p.provider || "接口"} · ${p.model})</option>
                  `)}
                </select>
                <button
                  type="button"
                  class="btn sm primary"
                  style="white-space:nowrap;"
                  disabled=${!addFallbackPickId}
                  onClick=${() => {
                    if (!addFallbackPickId) return;
                    const picked = profileById.get(addFallbackPickId);
                    saveFallbackOrder([...fallbackIds, addFallbackPickId], `已加入备选 #${fallbackIds.length + 1}：${picked?.name || picked?.model || ""}`)
                      .then(() => setAddFallbackPickId(""))
                      .catch(() => {});
                  }}
                >+ 添加</button>
              </div>
            ` : null}
          </div>

          <div class="row" style="gap:6px;flex-wrap:wrap;">
            ${PROVIDER_PRESETS.map((pr) => html`
              <button
                key=${pr.label}
                type="button"
                class="btn sm ${form.modelBaseUrl === pr.baseUrl ? "primary" : ""}"
                onClick=${() => {
                  setProfileProvider(pr.label);
                  setForm((prev) => ({ ...prev, modelBaseUrl: pr.baseUrl }));
                }}
              >${pr.label}</button>
            `)}
          </div>

          <div class="row" style="gap:8px;">
            <div class="field-group" style="flex:1 1 130px;">
              <label class="field-label">档案名称（可选）</label>
              <input class="input" placeholder="如：主力 DeepSeek" value=${profileName} onInput=${(e) => setProfileName(e.target.value)} />
            </div>
            <div class="field-group" style="flex:1 1 110px;">
              <label class="field-label">运营商标签</label>
              <input class="input" placeholder="DeepSeek / 硅基…" value=${profileProvider} onInput=${(e) => setProfileProvider(e.target.value)} />
            </div>
          </div>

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

          <div class="row" style="justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap;">
            <label class="row" style="gap:6px;font-size:12.5px;cursor:pointer;">
              <input type="checkbox" checked=${profileFallback} onChange=${(e) => setProfileFallback(Boolean(e.target.checked))} />
              <span>同时作为备选模型</span>
            </label>
            <div class="row" style="gap:6px;">
              <button type="button" class="btn sm" onClick=${() => onSaveAsProfile(false).catch(() => {})}>
                ${editingProfileId ? "更新档案" : "存为新档案"}
              </button>
              <button type="button" class="btn sm primary" onClick=${() => onSaveAsProfile(true).catch(() => {})}>
                保存并切换
              </button>
              <button class="btn sm" type="submit">仅存当前</button>
            </div>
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
              ${nativeBridge && typeof nativeBridge.checkAppUpdate === "function" ? html`
                <button type="button" class="btn sm primary" disabled=${checkingUpdate} onClick=${() => {
                  setCheckingUpdate(true);
                  try {
                    nativeBridge.checkAppUpdate(true);
                    showToast("正在检查新版本…");
                  } catch {
                    showToast("检查更新失败");
                  } finally {
                    setTimeout(() => setCheckingUpdate(false), 1800);
                  }
                }}>${checkingUpdate ? "检查中…" : "检查新版本"}</button>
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
                    ? "已安装 Shizuku 但服务未启动，可打开 Shizuku 激活，或使用下方「无线调试自配对」免装 Shizuku 直接获得同级能力。"
                    : "无 Root 手机可安装 Shizuku，或直接用下方「无线调试自配对（免 Root / 免 Shizuku）」解锁一键授权限、虚拟屏与后台操控。")}
              </div>
            ` : null}

            ${nativeBridge && typeof nativeBridge.pairWirelessAdb === "function" ? html`
              <details class="inline-fold" open=${privStatus?.backend === "none"}>
                <summary>
                  无线调试自配对（免 Root / 免 Shizuku）
                  ${privStatus?.wirelessAdb?.connected ? " · 已连接" : (privStatus?.wirelessAdb?.paired ? " · 已配对" : "")}
                </summary>
                <div class="fold-body" style="margin-top:8px;gap:8px;">
                  <div class="muted" style="font-size:12px;">
                    在系统「开发者选项 → 无线调试 → 使用配对码配对设备」查看端口和 6 位配对码，填写后一次配对即可长期免 Root 复用。
                  </div>
                  <div class="row">
                    <button type="button" class="btn sm" onClick=${() => {
                      nativeBridge.openDeveloperOptions?.();
                    }}>打开开发者选项</button>
                    <button type="button" class="btn sm" onClick=${() => {
                      try {
                        nativeBridge.startWirelessAdbDiscovery?.();
                        setTimeout(() => refreshPrivilegeStatusLocal(), 600);
                        showToast("正在扫描本机无线调试端口…");
                      } catch {}
                    }}>扫描端口</button>
                    ${privStatus?.wirelessAdb?.pairingPort > 0 ? html`
                      <span class="chip accent">配对端口 ${privStatus.wirelessAdb.pairingPort}</span>
                    ` : null}
                    ${privStatus?.wirelessAdb?.connectPort > 0 ? html`
                      <span class="chip green">连接端口 ${privStatus.wirelessAdb.connectPort}</span>
                    ` : null}
                  </div>
                  <div class="row" style="gap:6px;">
                    <input
                      class="input"
                      style="flex:1;min-width:92px;"
                      placeholder="配对端口"
                      value=${adbPairPort}
                      onInput=${(e) => setAdbPairPort(e.target.value)}
                    />
                    <input
                      class="input"
                      style="flex:1;min-width:110px;"
                      placeholder="6位配对码"
                      value=${adbPairCode}
                      onInput=${(e) => setAdbPairCode(e.target.value)}
                    />
                    <button type="button" class="btn sm primary" disabled=${adbBusy} onClick=${() => {
                      setAdbBusy(true);
                      try {
                        const port = parseInt(adbPairPort || String(privStatus?.wirelessAdb?.pairingPort || 0), 10) || 0;
                        const res = JSON.parse(nativeBridge.pairWirelessAdb(port, adbPairCode));
                        showToast(res.message || (res.ok ? "无线调试配对成功" : "配对失败"), 4000);
                        refreshPrivilegeStatusLocal();
                      } catch {
                        showToast("配对调用失败");
                      } finally {
                        setAdbBusy(false);
                      }
                    }}>配对</button>
                  </div>
                  <div class="row" style="gap:6px;">
                    <input
                      class="input"
                      style="flex:1;min-width:120px;"
                      placeholder="连接端口（可留空自动探测）"
                      value=${adbConnectPort}
                      onInput=${(e) => setAdbConnectPort(e.target.value)}
                    />
                    <button type="button" class="btn sm" disabled=${adbBusy} onClick=${() => {
                      setAdbBusy(true);
                      try {
                        const port = parseInt(adbConnectPort || String(privStatus?.wirelessAdb?.connectPort || 0), 10) || -1;
                        const res = JSON.parse(nativeBridge.connectWirelessAdb(port));
                        showToast(res.message || (res.ok ? "无线调试已连接" : "连接失败"), 4000);
                        refreshPrivilegeStatusLocal();
                      } catch {
                        showToast("连接调用失败");
                      } finally {
                        setAdbBusy(false);
                      }
                    }}>连接 ADB</button>
                  </div>
                </div>
              </details>
            ` : null}

            <details class="inline-fold">
              <summary>最近运行日志（${(sys?.recentLogs || []).length} 行）</summary>
              <pre style="margin:6px 0 0;white-space:pre-wrap;font-size:11px;color:var(--muted);">${(sys?.recentLogs || []).join("\n") || "暂无日志"}</pre>
            </details>
          </div>
        </details>

        <details class="card settings-fold" open=${learnedSkills.some((s) => s.status === "pending")}>
          <summary>
            自动技能学习（${learnedSkills.length} 条${learnedSkills.some((s) => s.status === "pending") ? ` · ${learnedSkills.filter((s) => s.status === "pending").length} 待确认` : ""}）
          </summary>
          <div class="fold-body">
            <div class="muted" style="font-size:12px;">
              多步手机任务完成后自动起草五节技能文档（待确认 → 试用 → 常用）；仅经你收下后才注入上下文，连续执行失败自动停用（模型/网络波动不扣分）。
            </div>
            <div class="row">
              <button type="button" class="btn sm" onClick=${() => refreshLearnedSkills()}>刷新技能列表</button>
            </div>
            ${learnedSkills.length === 0 ? html`
              <div class="empty-hint">暂无自动学到的手机技能，完成一次跨应用操作后会自动生成待确认草稿。</div>
            ` : learnedSkills.map((sk) => {
              const statusMap = {
                pending: { text: "待确认", tone: "amber" },
                trial: { text: "试用中", tone: "accent" },
                active: { text: "常用", tone: "green" },
                disabled: { text: "已停用", tone: "rose" }
              };
              const st = statusMap[sk.status] || { text: sk.status, tone: "" };
              return html`
                <div key=${sk.id} class="card" style="padding:10px 12px;gap:6px;">
                  <div class="row" style="justify-content:space-between;align-items:center;">
                    <strong style="font-size:13px;">${sk.title || sk.id}</strong>
                    <span class="chip ${st.tone}">${st.text}</span>
                  </div>
                  <div class="muted" style="font-size:12px;">${sk.description}</div>
                  <div class="row" style="gap:6px;flex-wrap:wrap;">
                    <span class="chip">成功 ${sk.successCount || 0}</span>
                    ${(sk.triggers || []).slice(0, 4).map((kw) => html`<span key=${kw} class="chip">${kw}</span>`)}
                  </div>
                  <div class="row" style="gap:6px;">
                    ${sk.status !== "trial" && sk.status !== "active" ? html`
                      <button type="button" class="btn sm primary" onClick=${async () => {
                        await apiFetch(`/api/skills/${encodeURIComponent(sk.id)}/approve`, { method: "POST" });
                        await refreshLearnedSkills();
                        showToast(`已收下试用：${sk.title || sk.id}`);
                      }}>收下试用</button>
                    ` : null}
                    ${sk.status !== "disabled" ? html`
                      <button type="button" class="btn sm" onClick=${async () => {
                        await apiFetch(`/api/skills/${encodeURIComponent(sk.id)}/disable`, { method: "POST" });
                        await refreshLearnedSkills();
                        showToast(`已停用：${sk.title || sk.id}`);
                      }}>停用</button>
                    ` : null}
                    <button type="button" class="btn sm danger" onClick=${async () => {
                      await apiFetch(`/api/skills/${encodeURIComponent(sk.id)}`, { method: "DELETE" });
                      await refreshLearnedSkills();
                      showToast("已删除技能");
                    }}>删除</button>
                  </div>
                </div>
              `;
            })}
          </div>
        </details>
      </div>

      ${cropSrcUrl ? html`
        <div class="update-modal-scrim" onClick=${() => setCropSrcUrl("")}>
          <div class="update-modal" onClick=${(e) => e.stopPropagation()}>
            <div class="row" style="justify-content:space-between;align-items:center;">
              <strong style="font-size:15px;">裁剪悬浮窗图案</strong>
              <span class="muted" style="font-size:12px;">拖动调整位置 · 滑块缩放</span>
            </div>
            <div
              class="crop-stage"
              onPointerDown=${onCropPointerDown}
              onPointerMove=${onCropPointerMove}
              onPointerUp=${onCropPointerEnd}
              onPointerCancel=${onCropPointerEnd}
            >
              <canvas ref=${cropCanvasRef} width="512" height="512"></canvas>
            </div>
            <div class="row" style="align-items:center;gap:10px;">
              <span class="muted" style="font-size:12px;">缩放</span>
              <input
                type="range"
                min="1"
                max="3.5"
                step="0.05"
                style="flex:1;accent-color:var(--accent);"
                value=${cropZoom}
                onInput=${(e) => setCropZoom(Number(e.target.value) || 1)}
              />
              <span class="muted" style="font-size:12px;min-width:34px;text-align:right;">${cropZoom.toFixed(1)}x</span>
            </div>
            <div class="row" style="justify-content:flex-end;gap:8px;">
              <button type="button" class="btn sm" onClick=${() => { setCropZoom(1); setCropOffset({ x: 0, y: 0 }); }}>重置</button>
              <button type="button" class="btn sm" onClick=${() => setCropSrcUrl("")}>取消</button>
              <button type="button" class="btn sm primary" onClick=${onConfirmCropAvatar}>确认裁剪并应用</button>
            </div>
          </div>
        </div>
      ` : null}
    </div>
  `;
}
