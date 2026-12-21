import crypto from "node:crypto";
import path from "node:path";
import { ensureDir, readJson, writeJsonAtomic } from "./storage.mjs";
import { maskSecret } from "./auth-store.mjs";

const DEFAULT_SETTINGS = {
  engine: "openclaw",
  smartSplitEnabled: false,
  modelBaseUrl: "",
  modelName: "",
  modelChain: "",
  activeModelProfileId: "",
  modelProfiles: [],
  fallbackProfileIds: [],
  deepThinkingEnabled: false,
  reasoningEffort: "off",
  deepThinkingModel: "",
  visionBaseUrl: "",
  visionModel: "",
  floatingEnabled: false,
  remoteAccessEnabled: false,
  remoteDeviceControl: false,
  themeMode: "follow",
  accentColor: "#b8336a",
  rootMode: 1,
  voiceAutoSpeak: false,
  voiceAutoSend: false,
  sttProvider: "auto",
  sttBaseUrl: "",
  sttModel: "FunAudioLLM/SenseVoiceSmall",
  sttLanguage: "zh",
  ttsProvider: "edge",
  ttsBaseUrl: "",
  ttsModel: "tts-1",
  ttsVoice: "zh-CN-XiaoyiNeural",
  ttsRate: 1.0,
  ttsPitch: 0,
  searchProvider: "auto",
  searchBaseUrl: "",
  searchEngine: "bing"
};

const VALID_STT_PROVIDERS = new Set(["auto", "offline", "openai", "system"]);
const VALID_TTS_PROVIDERS = new Set(["edge", "openai", "system", "auto"]);

export function createSettingsStore(dataDir, authStore) {
  ensureDir(dataDir);
  const settingsFile = path.join(dataDir, "settings.json");

  function loadRaw() {
    const raw = readJson(settingsFile, {});
    const merged = {
      ...DEFAULT_SETTINGS,
      ...(raw && typeof raw === "object" ? raw : {})
    };
    merged.modelProfiles = Array.isArray(merged.modelProfiles)
      ? merged.modelProfiles.filter((p) => p && typeof p === "object" && p.id)
      : [];
    const validIds = new Set(merged.modelProfiles.map((p) => p.id));
    if (Array.isArray(raw?.fallbackProfileIds)) {
      const seen = new Set();
      merged.fallbackProfileIds = raw.fallbackProfileIds
        .map((id) => String(id || "").trim())
        .filter((id) => id && validIds.has(id) && !seen.has(id) && (seen.add(id), true));
    } else {
      merged.fallbackProfileIds = merged.modelProfiles
        .filter((p) => Boolean(p.isFallback))
        .map((p) => p.id);
    }
    return merged;
  }

  function decorateProfile(p, activeId, fallbackOrderIds = []) {
    const key = typeof authStore.getProfileApiKey === "function" ? authStore.getProfileApiKey(p.id) : "";
    const fbIdx = fallbackOrderIds.indexOf(p.id);
    return {
      ...p,
      isActive: Boolean(activeId && p.id === activeId),
      isFallback: fbIdx >= 0,
      fallbackOrder: fbIdx >= 0 ? fbIdx + 1 : 0,
      hasApiKey: Boolean(key),
      maskedApiKey: maskSecret(key)
    };
  }

  function listModelProfiles() {
    const cfg = loadRaw();
    return cfg.modelProfiles.map((p) => decorateProfile(p, cfg.activeModelProfileId, cfg.fallbackProfileIds));
  }

  function getSettings() {
    const cfg = loadRaw();
    return {
      ...cfg,
      modelProfiles: cfg.modelProfiles.map((p) => decorateProfile(p, cfg.activeModelProfileId, cfg.fallbackProfileIds)),
      ...authStore.getMaskedSecrets()
    };
  }

  function updateSettings(patch = {}) {
    const current = loadRaw();
    const secretPatch = {};
    for (const sk of ["modelApiKey", "visionApiKey", "sttApiKey", "ttsApiKey", "searchApiKey"]) {
      if (Object.prototype.hasOwnProperty.call(patch, sk)) secretPatch[sk] = patch[sk];
    }
    if (Object.keys(secretPatch).length > 0) {
      authStore.setSecrets(secretPatch);
    }

    const next = { ...current };
    for (const [k, v] of Object.entries(patch || {})) {
      if (!Object.prototype.hasOwnProperty.call(DEFAULT_SETTINGS, k)) continue;
      if (k === "engine") {
        next.engine = v === "native_loop" ? "native_loop" : "openclaw";
      } else if (k === "accentColor") {
        const hex = String(v || "").trim().toLowerCase();
        next.accentColor = /^#[0-9a-f]{6}$/.test(hex) ? hex : current.accentColor;
      } else if (k === "sttProvider") {
        const s = String(v || "").trim().toLowerCase();
        next.sttProvider = VALID_STT_PROVIDERS.has(s) ? s : current.sttProvider;
      } else if (k === "ttsProvider") {
        const t = String(v || "").trim().toLowerCase();
        next.ttsProvider = VALID_TTS_PROVIDERS.has(t) ? t : current.ttsProvider;
      } else if (k === "ttsRate") {
        const num = Number(v);
        next.ttsRate = Number.isFinite(num) ? Math.max(0.6, Math.min(1.6, Math.round(num * 100) / 100)) : current.ttsRate;
      } else if (k === "ttsPitch") {
        const num = Math.round(Number(v));
        next.ttsPitch = Number.isFinite(num) ? Math.max(-20, Math.min(20, num)) : current.ttsPitch;
      } else if (k === "modelProfiles" || k === "fallbackProfileIds") {
        // Managed through dedicated profile methods to keep secrets & ordering consistent
        continue;
      } else if (typeof DEFAULT_SETTINGS[k] === "boolean") {
        next[k] = Boolean(v);
      } else if (typeof DEFAULT_SETTINGS[k] === "number") {
        next[k] = Number.isFinite(Number(v)) ? Number(v) : current[k];
      } else if (v !== undefined && v !== null) {
        next[k] = String(v).trim();
      }
    }
    writeJsonAtomic(settingsFile, next);
    return getSettings();
  }

  function upsertModelProfile({
    id = "",
    name = "",
    provider = "",
    baseUrl = "",
    model = "",
    apiKey = undefined,
    isFallback = undefined,
    activate = false
  } = {}) {
    const cleanBase = String(baseUrl || "").trim().replace(/\/+$/, "");
    const cleanModel = String(model || "").trim();
    if (!cleanBase || !cleanModel) {
      throw Object.assign(new Error("base_url_and_model_required"), { status: 400 });
    }
    const cfg = loadRaw();
    const now = Date.now();
    const cleanProvider = String(provider || "").trim() || inferProviderLabel(cleanBase);
    const cleanName = String(name || "").trim() || `${cleanProvider} · ${cleanModel}`;
    const existingIdx = id ? cfg.modelProfiles.findIndex((p) => p.id === id) : -1;

    let targetId = id;
    if (existingIdx >= 0) {
      const prev = cfg.modelProfiles[existingIdx];
      cfg.modelProfiles[existingIdx] = {
        ...prev,
        name: cleanName,
        provider: cleanProvider,
        baseUrl: cleanBase,
        model: cleanModel,
        isFallback: isFallback !== undefined ? Boolean(isFallback) : Boolean(prev.isFallback),
        updatedAt: now
      };
      targetId = prev.id;
    } else {
      targetId = `mp_${crypto.randomUUID().slice(0, 10)}`;
      cfg.modelProfiles.push({
        id: targetId,
        name: cleanName,
        provider: cleanProvider,
        baseUrl: cleanBase,
        model: cleanModel,
        isFallback: Boolean(isFallback),
        createdAt: now,
        updatedAt: now
      });
    }

    if (apiKey !== undefined && String(apiKey).trim()) {
      authStore.setProfileApiKey(targetId, String(apiKey).trim());
    } else if (existingIdx < 0 && cleanBase === String(cfg.modelBaseUrl || "").trim().replace(/\/+$/, "")) {
      // Saving current active provider config as a profile inherits current key if user left key blank
      const curKey = authStore.getSecrets().modelApiKey;
      if (curKey) authStore.setProfileApiKey(targetId, curKey);
    }

    if (activate || !cfg.activeModelProfileId) {
      cfg.activeModelProfileId = targetId;
      cfg.modelBaseUrl = cleanBase;
      cfg.modelName = cleanModel;
      const effectiveKey = authStore.getProfileApiKey(targetId);
      if (effectiveKey) authStore.setSecrets({ modelApiKey: effectiveKey });
    } else if (cfg.activeModelProfileId === targetId) {
      cfg.modelBaseUrl = cleanBase;
      cfg.modelName = cleanModel;
      const effectiveKey = authStore.getProfileApiKey(targetId);
      if (effectiveKey) authStore.setSecrets({ modelApiKey: effectiveKey });
    }

    if (isFallback !== undefined) {
      const idxInFb = cfg.fallbackProfileIds.indexOf(targetId);
      if (isFallback && idxInFb < 0) {
        cfg.fallbackProfileIds.push(targetId);
      } else if (!isFallback && idxInFb >= 0) {
        cfg.fallbackProfileIds.splice(idxInFb, 1);
      }
    }

    writeJsonAtomic(settingsFile, cfg);
    return {
      profile: decorateProfile(cfg.modelProfiles.find((p) => p.id === targetId), cfg.activeModelProfileId, cfg.fallbackProfileIds),
      settings: getSettings()
    };
  }

  function activateModelProfile(profileId) {
    const cfg = loadRaw();
    const target = cfg.modelProfiles.find((p) => p.id === profileId);
    if (!target) return null;
    cfg.activeModelProfileId = target.id;
    cfg.modelBaseUrl = target.baseUrl;
    cfg.modelName = target.model;
    const key = authStore.getProfileApiKey(target.id);
    if (key) authStore.setSecrets({ modelApiKey: key });
    writeJsonAtomic(settingsFile, cfg);
    return {
      profile: decorateProfile(target, cfg.activeModelProfileId, cfg.fallbackProfileIds),
      settings: getSettings()
    };
  }

  function toggleFallbackModelProfile(profileId, isFallback) {
    const cfg = loadRaw();
    const target = cfg.modelProfiles.find((p) => p.id === profileId);
    if (!target) return null;
    const flag = Boolean(isFallback);
    target.isFallback = flag;
    target.updatedAt = Date.now();
    const idx = cfg.fallbackProfileIds.indexOf(profileId);
    if (flag && idx < 0) {
      cfg.fallbackProfileIds.push(profileId);
    } else if (!flag && idx >= 0) {
      cfg.fallbackProfileIds.splice(idx, 1);
    }
    writeJsonAtomic(settingsFile, cfg);
    return {
      profile: decorateProfile(target, cfg.activeModelProfileId, cfg.fallbackProfileIds),
      settings: getSettings()
    };
  }

  function setFallbackOrder(profileIds = []) {
    const cfg = loadRaw();
    const validIds = new Set(cfg.modelProfiles.map((p) => p.id));
    const seen = new Set();
    const ordered = [];
    for (const rawId of Array.isArray(profileIds) ? profileIds : []) {
      const id = String(rawId || "").trim();
      if (id && validIds.has(id) && !seen.has(id)) {
        seen.add(id);
        ordered.push(id);
      }
    }
    cfg.fallbackProfileIds = ordered;
    for (const p of cfg.modelProfiles) {
      p.isFallback = seen.has(p.id);
    }
    writeJsonAtomic(settingsFile, cfg);
    return {
      fallbackProfileIds: ordered,
      settings: getSettings()
    };
  }

  function deleteModelProfile(profileId) {
    const cfg = loadRaw();
    const idx = cfg.modelProfiles.findIndex((p) => p.id === profileId);
    if (idx < 0) return false;
    cfg.modelProfiles.splice(idx, 1);
    cfg.fallbackProfileIds = cfg.fallbackProfileIds.filter((id) => id !== profileId);
    if (cfg.activeModelProfileId === profileId) {
      cfg.activeModelProfileId = cfg.modelProfiles[0]?.id || "";
    }
    authStore.deleteProfileApiKey(profileId);
    writeJsonAtomic(settingsFile, cfg);
    return true;
  }

  return {
    getSettings,
    updateSettings,
    loadRaw,
    listModelProfiles,
    upsertModelProfile,
    activateModelProfile,
    toggleFallbackModelProfile,
    setFallbackOrder,
    deleteModelProfile
  };
}

function inferProviderLabel(baseUrl) {
  const low = String(baseUrl || "").toLowerCase();
  if (low.includes("deepseek")) return "DeepSeek";
  if (low.includes("siliconflow")) return "硅基流动";
  if (low.includes("openrouter")) return "OpenRouter";
  if (low.includes("moonshot")) return "Kimi";
  if (low.includes("bigmodel")) return "智谱";
  if (low.includes("openai.com")) return "OpenAI";
  if (low.includes("anthropic")) return "Anthropic";
  if (low.includes("generativelanguage")) return "Gemini";
  if (low.includes("127.0.0.1") || low.includes("localhost")) return "本地模型";
  return "自定义接口";
}
