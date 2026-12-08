import crypto from "node:crypto";
import { execFile } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { ensureDir } from "./storage.mjs";
import { CURATED_EDGE_VOICES, synthesizeEdgeTts } from "./edge-tts.mjs";

const SHERPA_RELEASE_TAR_URL =
  "https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/sherpa-onnx-v2.0.3-android-aarch64-termux-shared.tar.bz2";
const PARAFORMER_MIRROR_BASE =
  "https://hf-mirror.com/csukuangfj/sherpa-onnx-paraformer-zh-small-2024-03-09/resolve/main";
const PARAFORMER_ORIGIN_BASE =
  "https://huggingface.co/csukuangfj/sherpa-onnx-paraformer-zh-small-2024-03-09/resolve/main";

const MAX_AUDIO_BYTES = 12 * 1024 * 1024;
const TTS_CACHE_MAX_ENTRIES = 12;
const TTS_CACHE_MAX_BYTES = 5 * 1024 * 1024;

export function sanitizeTextForSpeech(raw, maxChars = 1200) {
  const input = String(raw || "");
  if (!input.trim()) return "";
  let out = input
    .replace(/```[\s\S]*?```/g, " ")
    .replace(/`([^`]*)`/g, "$1")
    .replace(/!\[([^\]]*)\]\([^)]+\)/g, " ")
    .replace(/\[([^\]]+)\]\([^)]+\)/g, "$1")
    .replace(/https?:\/\/[^\s)>\]]+/gi, " ")
    .replace(/<[^>]+>/g, " ")
    .replace(/^\s{0,3}#{1,6}\s*/gm, "")
    .replace(/^\s{0,3}>\s*/gm, "")
    .replace(/^\s*[-*+]\s+/gm, "")
    .replace(/[*_~]+/g, "")
    .replace(/[ \t]+/g, " ")
    .replace(/\n{3,}/g, "\n\n")
    .trim();
  if (out.length > maxChars) {
    out = out.slice(0, maxChars).trim();
  }
  return out;
}

export function parseSherpaOutput(rawOutput) {
  const lines = String(rawOutput || "")
    .split(/\r?\n/)
    .map((l) => l.trim())
    .filter(Boolean);
  for (let i = lines.length - 1; i >= 0; i--) {
    const line = lines[i];
    if (line.startsWith("{") && line.endsWith("}")) {
      try {
        const parsed = JSON.parse(line);
        if (typeof parsed?.text === "string") {
          return parsed.text.trim();
        }
      } catch {}
    }
    const jsonMatch = /\{.*"text"\s*:.*\}/.exec(line);
    if (jsonMatch) {
      try {
        const parsed = JSON.parse(jsonMatch[0]);
        if (typeof parsed?.text === "string") {
          return parsed.text.trim();
        }
      } catch {}
    }
  }
  let sawSeparator = false;
  for (let i = lines.length - 1; i >= 0; i--) {
    const line = lines[i];
    if (/^-{3,}$/.test(line)) {
      sawSeparator = true;
      continue;
    }
    if (!sawSeparator && !line.startsWith("/") && !line.startsWith("[") && !line.includes("Elapsed")) {
      return line;
    }
  }
  return "";
}

function execFileAsync(execFileImpl, file, args, options = {}) {
  return new Promise((resolve, reject) => {
    execFileImpl(file, args, options, (err, stdout, stderr) => {
      if (err) {
        err.stdout = stdout;
        err.stderr = stderr;
        reject(err);
        return;
      }
      resolve({ stdout: String(stdout || ""), stderr: String(stderr || "") });
    });
  });
}

function findOfflineBinaryAndLibs(rootDir) {
  if (!fs.existsSync(rootDir)) return { binaryPath: "", libDirs: [] };
  let binaryPath = "";
  const libDirSet = new Set();

  function walk(dir, depth = 0) {
    if (depth > 5) return;
    let entries = [];
    try { entries = fs.readdirSync(dir, { withFileTypes: true }); } catch { return; }
    for (const entry of entries) {
      const full = path.join(dir, entry.name);
      if (entry.isDirectory()) {
        walk(full, depth + 1);
      } else if (entry.isFile()) {
        if (!binaryPath && (entry.name === "sherpa-onnx-offline" || entry.name === "sherpa-onnx-offline.exe")) {
          binaryPath = full;
        }
        if (entry.name.endsWith(".so") || entry.name.includes(".so.")) {
          libDirSet.add(dir);
        }
      }
    }
  }

  walk(rootDir, 0);
  return { binaryPath, libDirs: Array.from(libDirSet) };
}

export function createVoiceService({
  dataDir,
  settingsStore,
  authStore,
  bus = null,
  runtimeDir = "",
  fetchImpl = globalThis.fetch,
  execFileImpl = execFile,
  edgeTtsImpl = synthesizeEdgeTts
} = {}) {
  const voiceDir = ensureDir(path.join(dataDir, "voice"));
  const binDir = path.join(voiceDir, "sherpa-bin");
  const modelDir = path.join(voiceDir, "models", "paraformer-zh-small");
  const tmpDir = ensureDir(path.join(voiceDir, "tmp"));

  const ttsCache = new Map();
  let ttsCacheBytes = 0;

  let installState = {
    installing: false,
    state: "idle",
    step: "",
    progress: 0,
    bytesDownloaded: 0,
    bytesTotal: 0,
    error: ""
  };

  function getOfflineAsrStatus() {
    const { binaryPath, libDirs } = findOfflineBinaryAndLibs(binDir);
    const modelPath = path.join(modelDir, "model.int8.onnx");
    const tokensPath = path.join(modelDir, "tokens.txt");
    const modelStat = fs.existsSync(modelPath) ? fs.statSync(modelPath) : null;
    const tokensStat = fs.existsSync(tokensPath) ? fs.statSync(tokensPath) : null;
    const modelOk = Boolean(modelStat && modelStat.isFile() && modelStat.size > 10 * 1024 * 1024);
    const tokensOk = Boolean(tokensStat && tokensStat.isFile() && tokensStat.size > 1024);
    const ready = Boolean(binaryPath) && modelOk && tokensOk;

    let state = installState.state;
    if (ready) state = "ready";
    else if (!installState.installing && installState.state !== "error") state = "missing";

    return {
      ready,
      installing: installState.installing,
      state,
      step: installState.step,
      progress: ready ? 100 : installState.progress,
      bytesDownloaded: installState.bytesDownloaded,
      bytesTotal: installState.bytesTotal,
      error: installState.error,
      binaryPath: ready ? binaryPath : "",
      libDirs: ready ? libDirs : [],
      modelPath: modelOk ? modelPath : "",
      tokensPath: tokensOk ? tokensPath : "",
      modelSizeBytes: modelStat?.size || 0
    };
  }

  function emitModelStatus() {
    const snapshot = getOfflineAsrStatus();
    bus?.publish?.("voice_model_status", snapshot, null);
    return snapshot;
  }

  async function downloadToFile(urls, destPath, label, progressRange = [0, 100]) {
    ensureDir(path.dirname(destPath));
    const tmpPath = `${destPath}.tmp-${Date.now()}`;
    let lastErr = null;
    for (const url of urls) {
      try {
        const res = await fetchImpl(url, { redirect: "follow" });
        if (!res.ok) throw new Error(`HTTP_${res.status}`);
        const total = Number(res.headers?.get?.("content-length") || 0) || 0;
        let received = 0;
        installState = {
          ...installState,
          step: label,
          bytesDownloaded: 0,
          bytesTotal: total
        };
        emitModelStatus();

        if (res.body && typeof res.body.getReader === "function") {
          const out = fs.createWriteStream(tmpPath);
          const reader = res.body.getReader();
          try {
            let lastEmit = 0;
            while (true) {
              const { value, done } = await reader.read();
              if (done) break;
              if (value && value.byteLength > 0) {
                received += value.byteLength;
                await new Promise((resolve, reject) => {
                  out.write(Buffer.from(value), (e) => (e ? reject(e) : resolve()));
                });
                const now = Date.now();
                if (now - lastEmit > 350) {
                  lastEmit = now;
                  const ratio = total > 0 ? Math.min(1, received / total) : 0.4;
                  const pct = Math.round(progressRange[0] + (progressRange[1] - progressRange[0]) * ratio);
                  installState = {
                    ...installState,
                    step: label,
                    progress: pct,
                    bytesDownloaded: received,
                    bytesTotal: total
                  };
                  emitModelStatus();
                }
              }
            }
          } finally {
            await new Promise((r) => out.end(r));
          }
        } else {
          const buf = Buffer.from(await res.arrayBuffer());
          received = buf.length;
          fs.writeFileSync(tmpPath, buf);
        }

        if (fs.existsSync(destPath)) fs.unlinkSync(destPath);
        fs.renameSync(tmpPath, destPath);
        return received;
      } catch (err) {
        lastErr = err;
        try { if (fs.existsSync(tmpPath)) fs.unlinkSync(tmpPath); } catch {}
      }
    }
    throw lastErr || new Error(`download_failed_${label}`);
  }

  function installOfflineAsr() {
    const current = getOfflineAsrStatus();
    if (current.ready || installState.installing) return current;

    installState = {
      installing: true,
      state: "downloading",
      step: "准备下载 Sherpa-ONNX 推理引擎…",
      progress: 2,
      bytesDownloaded: 0,
      bytesTotal: 0,
      error: ""
    };
    emitModelStatus();

    (async () => {
      const archivePath = path.join(tmpDir, `sherpa-bin-${Date.now()}.tar.bz2`);
      try {
        ensureDir(binDir);
        ensureDir(modelDir);

        await downloadToFile(
          [SHERPA_RELEASE_TAR_URL],
          archivePath,
          "下载离线识别引擎 (17 MB)…",
          [3, 25]
        );

        installState = { ...installState, state: "extracting", step: "正在解压推理引擎…", progress: 27 };
        emitModelStatus();

        const tarCmd = fs.existsSync("/system/bin/tar") ? "/system/bin/tar" : "tar";
        await execFileAsync(execFileImpl, tarCmd, ["-xjf", archivePath, "-C", binDir], { timeout: 60_000 });
        try { fs.unlinkSync(archivePath); } catch {}

        const { binaryPath } = findOfflineBinaryAndLibs(binDir);
        if (!binaryPath) throw new Error("sherpa_binary_missing_after_extract");
        try { fs.chmodSync(binaryPath, 0o700); } catch {}

        await downloadToFile(
          [`${PARAFORMER_MIRROR_BASE}/tokens.txt`, `${PARAFORMER_ORIGIN_BASE}/tokens.txt`],
          path.join(modelDir, "tokens.txt"),
          "下载中文词表 tokens.txt…",
          [28, 32]
        );

        await downloadToFile(
          [`${PARAFORMER_MIRROR_BASE}/model.int8.onnx`, `${PARAFORMER_ORIGIN_BASE}/model.int8.onnx`],
          path.join(modelDir, "model.int8.onnx"),
          "下载中文语音模型 model.int8.onnx (78 MB)…",
          [33, 98]
        );

        installState = {
          installing: false,
          state: "ready",
          step: "离线中文识别模型已就绪",
          progress: 100,
          bytesDownloaded: 0,
          bytesTotal: 0,
          error: ""
        };
        emitModelStatus();
      } catch (err) {
        try { if (fs.existsSync(archivePath)) fs.unlinkSync(archivePath); } catch {}
        installState = {
          installing: false,
          state: "error",
          step: "安装失败",
          progress: 0,
          bytesDownloaded: 0,
          bytesTotal: 0,
          error: String(err?.message || err || "install_failed")
        };
        emitModelStatus();
      }
    })();

    return getOfflineAsrStatus();
  }

  function removeOfflineAsr() {
    if (installState.installing) {
      throw Object.assign(new Error("model_install_in_progress"), { status: 409 });
    }
    try { fs.rmSync(binDir, { recursive: true, force: true }); } catch {}
    try { fs.rmSync(modelDir, { recursive: true, force: true }); } catch {}
    installState = { installing: false, state: "missing", step: "", progress: 0, bytesDownloaded: 0, bytesTotal: 0, error: "" };
    return emitModelStatus();
  }

  function cacheGet(key) {
    const hit = ttsCache.get(key);
    if (!hit) return null;
    ttsCache.delete(key);
    ttsCache.set(key, hit);
    return hit;
  }

  function cachePut(key, entry) {
    const size = entry.audioBuffer?.length || 0;
    if (size === 0 || size > TTS_CACHE_MAX_BYTES) return;
    if (ttsCache.has(key)) {
      const old = ttsCache.get(key);
      ttsCacheBytes -= old.audioBuffer.length;
      ttsCache.delete(key);
    }
    while (ttsCache.size >= TTS_CACHE_MAX_ENTRIES || ttsCacheBytes + size > TTS_CACHE_MAX_BYTES) {
      const oldestKey = ttsCache.keys().next().value;
      if (!oldestKey) break;
      const old = ttsCache.get(oldestKey);
      ttsCacheBytes -= old.audioBuffer.length;
      ttsCache.delete(oldestKey);
    }
    ttsCache.set(key, entry);
    ttsCacheBytes += size;
  }

  async function callOpenAiSpeech({ text, baseUrl, apiKey, model, voice, speed }) {
    const base = String(baseUrl || "").trim().replace(/\/+$/, "");
    if (!base) throw Object.assign(new Error("tts_base_url_missing"), { status: 400 });
    const endpoint = base.endsWith("/audio/speech") ? base : `${base}/audio/speech`;
    const headers = { "Content-Type": "application/json; charset=utf-8" };
    if (apiKey) headers.Authorization = `Bearer ${apiKey}`;
    const res = await fetchImpl(endpoint, {
      method: "POST",
      headers,
      body: JSON.stringify({
        model: model || "tts-1",
        input: text,
        voice: voice || "alloy",
        speed: Number.isFinite(Number(speed)) ? Number(speed) : 1.0,
        response_format: "mp3"
      })
    });
    if (!res.ok) {
      const errTxt = await res.text().catch(() => "");
      throw Object.assign(new Error(`openai_tts_http_${res.status}: ${errTxt.slice(0, 160)}`), { status: 502 });
    }
    const audioBuffer = Buffer.from(await res.arrayBuffer());
    return {
      ok: true,
      audioBuffer,
      mimeType: res.headers?.get?.("content-type") || "audio/mpeg",
      provider: "openai",
      voice: voice || "alloy",
      bytes: audioBuffer.length,
      text,
      useNativeTts: false
    };
  }

  async function synthesizeSpeech({ text, voice, rate, pitch, provider } = {}) {
    const cleanText = sanitizeTextForSpeech(text);
    if (!cleanText) {
      throw Object.assign(new Error("empty_speech_text"), { status: 400 });
    }
    const cfg = settingsStore.loadRaw();
    const secrets = authStore.getSecrets();
    const chosenProvider = String(provider || cfg.ttsProvider || "edge").trim().toLowerCase();
    const chosenVoice = String(voice || cfg.ttsVoice || "zh-CN-XiaoyiNeural").trim() || "zh-CN-XiaoyiNeural";
    const chosenRate = rate !== undefined && rate !== null ? Number(rate) : Number(cfg.ttsRate ?? 1.0);
    const chosenPitch = pitch !== undefined && pitch !== null ? Number(pitch) : Number(cfg.ttsPitch ?? 0);

    if (chosenProvider === "system") {
      return {
        ok: true,
        audioBuffer: Buffer.alloc(0),
        mimeType: "text/plain",
        provider: "system",
        voice: chosenVoice,
        bytes: 0,
        text: cleanText,
        useNativeTts: true
      };
    }

    const cacheKey = `${chosenProvider}|${chosenVoice}|${chosenRate}|${chosenPitch}|${cleanText}`;
    const cached = cacheGet(cacheKey);
    if (cached) return { ...cached, cached: true };

    let result;
    if (chosenProvider === "openai") {
      result = await callOpenAiSpeech({
        text: cleanText,
        baseUrl: cfg.ttsBaseUrl,
        apiKey: secrets.ttsApiKey || secrets.modelApiKey,
        model: cfg.ttsModel,
        voice: chosenVoice,
        speed: chosenRate
      });
    } else {
      try {
        const edgeRes = await edgeTtsImpl({
          text: cleanText,
          voice: chosenVoice,
          rate: chosenRate,
          pitch: chosenPitch
        });
        result = {
          ok: true,
          audioBuffer: edgeRes.buffer,
          mimeType: edgeRes.mimeType || "audio/mpeg",
          provider: "edge",
          voice: edgeRes.voice || chosenVoice,
          bytes: edgeRes.buffer.length,
          text: cleanText,
          useNativeTts: false
        };
      } catch (err) {
        if (chosenProvider === "auto" && cfg.ttsBaseUrl) {
          result = await callOpenAiSpeech({
            text: cleanText,
            baseUrl: cfg.ttsBaseUrl,
            apiKey: secrets.ttsApiKey || secrets.modelApiKey,
            model: cfg.ttsModel,
            voice: chosenVoice,
            speed: chosenRate
          });
        } else {
          throw Object.assign(new Error(`语音合成失败：${err?.message || "edge_tts_error"}`), { status: 502 });
        }
      }
    }

    cachePut(cacheKey, result);
    return result;
  }

  async function runOfflineSherpa(audioBuffer, status) {
    const tmpWav = path.join(tmpDir, `stt-${crypto.randomUUID()}.wav`);
    fs.writeFileSync(tmpWav, audioBuffer);
    try {
      const sherpaArgs = [
        `--paraformer=${status.modelPath}`,
        `--tokens=${status.tokensPath}`,
        "--num-threads=2",
        tmpWav
      ];
      const useLinker = fs.existsSync("/system/bin/linker64");
      const cmd = useLinker ? "/system/bin/linker64" : status.binaryPath;
      const args = useLinker ? [status.binaryPath, ...sherpaArgs] : sherpaArgs;
      const ldParts = [
        ...status.libDirs,
        runtimeDir ? path.join(runtimeDir, "lib") : "",
        process.env.LD_LIBRARY_PATH || ""
      ].filter(Boolean);

      const { stdout, stderr } = await execFileAsync(execFileImpl, cmd, args, {
        timeout: 30_000,
        maxBuffer: 2 * 1024 * 1024,
        env: {
          ...process.env,
          LD_LIBRARY_PATH: ldParts.join(":")
        }
      });
      const text = parseSherpaOutput(`${stdout}\n${stderr}`);
      return { ok: true, text, provider: "offline" };
    } finally {
      try { if (fs.existsSync(tmpWav)) fs.unlinkSync(tmpWav); } catch {}
    }
  }

  async function runOpenAiTranscription({ audioBuffer, mimeType, filename, language, cfg, secrets }) {
    const base = String(cfg.sttBaseUrl || "").trim().replace(/\/+$/, "");
    if (!base) {
      return { ok: false, error: "stt_base_url_missing", hint: "请配置 OpenAI 兼容 STT Base URL 或下载离线中文识别模型。" };
    }
    const endpoint = base.endsWith("/audio/transcriptions") ? base : `${base}/audio/transcriptions`;
    const form = new FormData();
    const blob = new Blob([audioBuffer], { type: mimeType || "audio/wav" });
    form.append("file", blob, filename || "voice.wav");
    form.append("model", cfg.sttModel || "FunAudioLLM/SenseVoiceSmall");
    if (language || cfg.sttLanguage) {
      form.append("language", String(language || cfg.sttLanguage || "zh").trim());
    }
    const headers = {};
    const apiKey = secrets.sttApiKey || secrets.modelApiKey;
    if (apiKey) headers.Authorization = `Bearer ${apiKey}`;

    const res = await fetchImpl(endpoint, { method: "POST", headers, body: form });
    const raw = await res.text();
    if (!res.ok) {
      throw Object.assign(new Error(`openai_stt_http_${res.status}: ${raw.slice(0, 160)}`), { status: 502 });
    }
    let text = "";
    try {
      const parsed = JSON.parse(raw);
      text = String(parsed?.text || parsed?.transcript || "").trim();
    } catch {
      text = raw.trim();
    }
    return { ok: true, text, provider: "openai" };
  }

  async function transcribeAudio({
    audioBuffer,
    mimeType = "audio/wav",
    filename = "voice.wav",
    language = "",
    provider = ""
  } = {}) {
    if (!Buffer.isBuffer(audioBuffer) || audioBuffer.length <= 44) {
      throw Object.assign(new Error("audio_too_short"), { status: 400 });
    }
    if (audioBuffer.length > MAX_AUDIO_BYTES) {
      throw Object.assign(new Error("audio_too_large"), { status: 413 });
    }

    const cfg = settingsStore.loadRaw();
    const secrets = authStore.getSecrets();
    const chosenProvider = String(provider || cfg.sttProvider || "auto").trim().toLowerCase();

    if (chosenProvider === "system") {
      return { ok: false, error: "use_system_stt", useSystemStt: true, hint: "当前设置为使用 Android 系统语音识别。" };
    }

    const offlineStatus = getOfflineAsrStatus();
    if (chosenProvider === "offline") {
      if (!offlineStatus.ready) {
        return {
          ok: false,
          error: "offline_model_missing",
          hint: "请先在「系统 → 语音与播报」点击一键下载离线中文识别模型。"
        };
      }
      return runOfflineSherpa(audioBuffer, offlineStatus);
    }

    if (chosenProvider === "openai") {
      return runOpenAiTranscription({ audioBuffer, mimeType, filename, language, cfg, secrets });
    }

    // auto: 优先本地离线 Sherpa-ONNX，其次用户显式配置的 OpenAI 兼容 STT
    if (offlineStatus.ready) {
      return runOfflineSherpa(audioBuffer, offlineStatus);
    }
    if (String(cfg.sttBaseUrl || "").trim()) {
      return runOpenAiTranscription({ audioBuffer, mimeType, filename, language, cfg, secrets });
    }
    return {
      ok: false,
      error: "stt_not_configured",
      hint: "尚未下载离线中文识别模型，也未配置云端 STT 接口；请前往「系统 → 语音与播报」一键下载离线模型或配置接口。"
    };
  }

  function getStatusSummary() {
    const cfg = settingsStore.getSettings();
    return {
      voices: CURATED_EDGE_VOICES,
      offlineAsr: getOfflineAsrStatus(),
      settings: {
        voiceAutoSpeak: Boolean(cfg.voiceAutoSpeak),
        voiceAutoSend: Boolean(cfg.voiceAutoSend),
        sttProvider: cfg.sttProvider,
        sttBaseUrl: cfg.sttBaseUrl,
        sttModel: cfg.sttModel,
        sttLanguage: cfg.sttLanguage,
        ttsProvider: cfg.ttsProvider,
        ttsBaseUrl: cfg.ttsBaseUrl,
        ttsModel: cfg.ttsModel,
        ttsVoice: cfg.ttsVoice,
        ttsRate: cfg.ttsRate,
        ttsPitch: cfg.ttsPitch,
        hasSttApiKey: Boolean(cfg.hasSttApiKey),
        maskedSttApiKey: cfg.maskedSttApiKey || "",
        hasTtsApiKey: Boolean(cfg.hasTtsApiKey),
        maskedTtsApiKey: cfg.maskedTtsApiKey || ""
      }
    };
  }

  return {
    getOfflineAsrStatus,
    installOfflineAsr,
    removeOfflineAsr,
    synthesizeSpeech,
    transcribeAudio,
    getStatusSummary
  };
}
