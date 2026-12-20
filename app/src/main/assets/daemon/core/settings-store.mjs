import path from "node:path";
import { ensureDir, readJson, writeJsonAtomic } from "./storage.mjs";

const DEFAULT_SETTINGS = {
  engine: "openclaw",
  smartSplitEnabled: false,
  modelBaseUrl: "",
  modelName: "",
  modelChain: "",
  deepThinkingEnabled: false,
  reasoningEffort: "off",
  deepThinkingModel: "",
  visionBaseUrl: "",
  visionModel: "",
  floatingEnabled: false,
  remoteAccessEnabled: false,
  remoteDeviceControl: false,
  themeMode: "follow",
  accentColor: "#2563eb",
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
    return {
      ...DEFAULT_SETTINGS,
      ...(raw && typeof raw === "object" ? raw : {})
    };
  }

  function getSettings() {
    const cfg = loadRaw();
    return {
      ...cfg,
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

  return {
    getSettings,
    updateSettings,
    loadRaw
  };
}
