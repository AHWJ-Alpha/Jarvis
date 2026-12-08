import crypto from "node:crypto";
import path from "node:path";
import { createRequire } from "node:module";

const TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4";
const CHROMIUM_FULL_VERSION = "143.0.3650.75";
const CHROMIUM_MAJOR = CHROMIUM_FULL_VERSION.split(".")[0];
const SEC_MS_GEC_VERSION = `2-${CHROMIUM_FULL_VERSION}`;
const EDGE_WSS_BASE = "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1";
const WIN_EPOCH = 11644473600;

export const CURATED_EDGE_VOICES = [
  { id: "zh-CN-XiaoyiNeural", label: "晓伊 · 俏皮甜美（推荐）", lang: "zh-CN", gender: "Female" },
  { id: "zh-CN-XiaoxiaoNeural", label: "晓晓 · 温柔自然", lang: "zh-CN", gender: "Female" },
  { id: "zh-CN-YunxiNeural", label: "云希 · 清朗男声", lang: "zh-CN", gender: "Male" },
  { id: "zh-CN-YunyangNeural", label: "云扬 · 稳重播音", lang: "zh-CN", gender: "Male" },
  { id: "zh-CN-liaoning-XiaobeiNeural", label: "晓北 · 东北甜妹", lang: "zh-CN", gender: "Female" },
  { id: "zh-CN-shaanxi-XiaoniNeural", label: "晓妮 · 陕西妹子", lang: "zh-CN", gender: "Female" },
  { id: "en-US-AriaNeural", label: "Aria · English Natural", lang: "en-US", gender: "Female" }
];

const SHA256_INITIAL = [
  0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
  0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19
];
const SHA256_STATE = [
  0xfd9fbea2, 0x91243ce7, 0xbe499094, 0xcd2e1e0a,
  0x6c006f49, 0x04bd35ab, 0xfeb0a7e4, 0x03effbd2
];
const SHA256_SCHEDULE = [
  0xeb24bf9e, 0x1558691f, 0xa0c09ee2, 0x0cfa32ba,
  0xa622ee8c, 0xd1dd9491, 0xc0dd25a0, 0xf9e70ab6,
  0xf0c31573, 0x7058ce4e, 0x7188e606, 0x00e5ab33,
  0xd258b060, 0x72766564
];
const SHA256_K = [
  0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
  0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
  0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
  0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
  0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
  0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
  0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
  0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2
];
const SHA256_ADJ = 0xc9dc06a7;
const SHA256_BLOCK_K = [...SHA256_K.slice(0, 14), SHA256_ADJ, ...SHA256_K.slice(15)];
const CS64_COEFFS = [
  [0xe82e91b1, 0xb32700d0], [0x44de24c6, 0x88dff51d], [0x3beb65bc, 0x29514038], [0xc89c5933, 0xb328cbdf],
  [0x8d1ec211, 0xd405b4d5], [0x314ef5d5, 0x26e55f3c], [0xe92491b1, 0x607801c6], [0xf0a5b9d5, 0x82b2c1fb],
  [0x06064cf3, 0xfa51a3da], [0xda79fa60, 0x207cc464], [0xbed20560, 0x3c3c74f3], [0x89f9c9f8, 0xd2d14b61],
  [0x35fa38c6, 0xbb04a2c1], [0xcb49e3c6, 0xc5626167]
];

const rotr = (v, n) => ((v >>> n) | (v << (32 - n))) >>> 0;
const rol16 = (v) => ((v << 16) | (v >>> 16)) >>> 0;
const s0 = (v) => (rotr(v, 7) ^ rotr(v, 18) ^ (v >>> 3)) >>> 0;
const s1 = (v) => (rotr(v, 17) ^ rotr(v, 19) ^ (v >>> 10)) >>> 0;
const S0 = (v) => (rotr(v, 2) ^ rotr(v, 13) ^ rotr(v, 22)) >>> 0;
const S1 = (v) => (rotr(v, 6) ^ rotr(v, 11) ^ rotr(v, 25)) >>> 0;

function sha256Rounds(state, words, first = 0) {
  let [a, b, c, d, e, f, g, h] = state;
  const K = first === 14 ? SHA256_BLOCK_K : SHA256_K;
  for (let i = first; i < 64; i++) {
    const ch = (g ^ (e & (f ^ g))) >>> 0;
    const maj = ((a & b) | (c & (a | b))) >>> 0;
    const t1 = (h + S1(e) + ch + K[i] + words[i]) >>> 0;
    const t2 = (S0(a) + maj) >>> 0;
    h = g; g = f; f = e; e = (d + t1) >>> 0; d = c; c = b; b = a; a = (t1 + t2) >>> 0;
  }
  return [a, b, c, d, e, f, g, h];
}

function expandWords(w, start = 16) {
  for (let i = start; i < 64; i++) {
    w[i] = (s1(w[i - 2]) + w[i - 7] + s0(w[i - 15]) + w[i - 16]) >>> 0;
  }
}

function sha256Init(prefix7) {
  const w = new Array(64).fill(0);
  w[14] = ((prefix7[0] << 16) | (prefix7[1] << 8) | prefix7[2]) >>> 0;
  w[15] = prefix7.readUInt32BE(3);
  for (let i = 16; i < 30; i++) {
    let val = SHA256_SCHEDULE[i - 16];
    if (i - 2 >= 14) val = (val + (i === 16 ? (s1(w[i - 2]) ^ 0x000b92c0) >>> 0 : s1(w[i - 2]))) >>> 0;
    if (i - 7 >= 14) val = (val + w[i - 7]) >>> 0;
    if (i - 15 >= 14) val = (val + (i === 29 ? (s0(w[i - 15]) ^ 0x059c0b80) >>> 0 : s0(w[i - 15]))) >>> 0;
    w[i] = val >>> 0;
  }
  w[30] = (s1(w[28]) + w[23] + s0(w[15]) + w[14] + SHA256_ADJ - SHA256_K[14]) >>> 0;
  expandWords(w, 31);
  const work = sha256Rounds(SHA256_STATE, w, 14);
  return SHA256_INITIAL.map((x, idx) => (x + work[idx]) >>> 0);
}

function sha256Digest(data) {
  const length = 57 + data.length;
  const rem = data.subarray(7);
  const padZero = ((55 - length) % 64 + 64) % 64;
  const padded = Buffer.alloc(rem.length + 1 + padZero + 8);
  rem.copy(padded, 0);
  padded[rem.length] = 0x80;
  padded.writeBigUInt64BE(BigInt(length) * 8n, padded.length - 8);
  let state = sha256Init(data.subarray(0, 7));
  for (let off = 0; off < padded.length; off += 64) {
    const w = new Array(64);
    for (let i = 0; i < 16; i++) w[i] = padded.readUInt32BE(off + i * 4);
    expandWords(w, 16);
    const work = sha256Rounds(state, w, 0);
    state = state.map((x, idx) => (x + work[idx]) >>> 0);
  }
  const out = Buffer.alloc(32);
  for (let i = 0; i < 8; i++) out.writeUInt32BE(state[i], i * 4);
  return out;
}

function cs64Digest(data, digest) {
  const keyA = (digest.readUInt32LE(0) | 1) >>> 0;
  const keyB = (digest.readUInt32LE(4) | 1) >>> 0;
  const factors = [Math.imul(keyA, 0x82893933) >>> 0, Math.imul(keyB, 0x82893933) >>> 0];
  const terms = CS64_COEFFS.map(([c], i) => Math.imul(c, factors[i % 2]) >>> 0);
  const offsets = CS64_COEFFS.map(([, o]) => o >>> 0);
  const withZero = Buffer.concat([Buffer.from([0]), data]);
  const padLen = (4 - (withZero.length % 4)) % 4;
  const buf = padLen ? Buffer.concat([withZero, Buffer.alloc(padLen)]) : withZero;
  const words = [];
  for (let i = 0; i < buf.length; i += 4) words.push(buf.readUInt32LE(i));
  if (words.length % 2 === 1) words.push(0);
  for (let i = 0; i < words.length; i++) {
    const w = words[i];
    let term = Math.imul(w, i % 2 === 0 ? keyA : keyB) >>> 0;
    let offset = Math.imul(rol16(w), i % 2 === 0 ? 0xef0569fb : 0xc31713db) >>> 0;
    if (i === 0) {
      term = (term + (Math.imul(0xf2f90b1a, factors[0]) >>> 0)) >>> 0;
      offset = (offset + 0x0b1a0000) >>> 0;
    }
    terms.push(term);
    offsets.push(offset);
  }
  let swapAcc = 0;
  let swapLast = 0;
  let state = 0;
  let acc = 0;
  for (let i = 0; i < terms.length; i += 2) {
    const x = terms[i];
    const y = terms[i + 1];
    let t = rol16((offsets[i] + x) >>> 0);
    let q = Math.imul(t, 0x76f50f34) >>> 0;
    swapAcc = (swapAcc + ((Math.imul(rol16(q), 0xc3efea97) + q) >>> 0)) >>> 0;
    t = rol16((offsets[i + 1] + y) >>> 0);
    q = Math.imul(t, 0x1881ce3c) >>> 0;
    swapLast = (Math.imul(rol16(q), 0x35bd1ec9) + q) >>> 0;
    swapAcc = (swapAcc + swapLast) >>> 0;

    state = (Math.imul(state, keyA) + x) >>> 0;
    state = Math.imul(rol16(state), 0xcf98b111) >>> 0;
    state = Math.imul(rol16(state), 0x87085b9f) >>> 0;
    state = Math.imul(rol16(state), 0x12ceb96d) >>> 0;
    state = Math.imul(rol16(state), 0x257e1d83) >>> 0;
    acc = (acc + state) >>> 0;
    t = (Math.imul(state, keyB) + y) >>> 0;
    t = Math.imul(rol16(t), 0xa27416f5) >>> 0;
    t = Math.imul(rol16(t), 0xd38396ff) >>> 0;
    state = Math.imul(rol16(Math.imul(rol16(t), 0x7c932b89) >>> 0), 0xbfa49f69) >>> 0;
    acc = (acc + state) >>> 0;
  }
  const out = Buffer.alloc(8);
  out.writeUInt32LE((swapLast ^ state) >>> 0, 0);
  out.writeUInt32LE((swapAcc ^ acc) >>> 0, 4);
  return out.toString("hex").toUpperCase();
}

let sharedClockSkewSec = 0;

export function generateSecMsGecV2(unixTimestampSec = null) {
  const baseSec = unixTimestampSec !== null && unixTimestampSec !== undefined
    ? Number(unixTimestampSec)
    : (Date.now() / 1000 + sharedClockSkewSec);
  let ticks = Math.floor(baseSec) + WIN_EPOCH;
  ticks -= ticks % 300;
  const str = `${BigInt(ticks) * 10000000n}${TRUSTED_CLIENT_TOKEN}`;
  const data = Buffer.from(str, "ascii");
  const digest = sha256Digest(data);
  const cs64 = cs64Digest(data, digest);
  return `${cs64}-${digest.toString("hex").toUpperCase()}`;
}

export function escapeSsml(text) {
  return String(text || "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&apos;");
}

function formatRatePercent(rate) {
  if (typeof rate === "string" && rate.trim().endsWith("%")) return rate.trim();
  const num = Number(rate);
  if (!Number.isFinite(num)) return "+0%";
  const pct = Math.round((Math.max(0.5, Math.min(2.0, num)) - 1) * 100);
  return pct >= 0 ? `+${pct}%` : `${pct}%`;
}

function formatPitchHz(pitch) {
  if (typeof pitch === "string" && pitch.trim().toLowerCase().endsWith("hz")) return pitch.trim();
  const num = Math.round(Number(pitch) || 0);
  const clamped = Math.max(-50, Math.min(50, num));
  return clamped >= 0 ? `+${clamped}Hz` : `${clamped}Hz`;
}

export function buildEdgeSsml({ text, voice = "zh-CN-XiaoyiNeural", rate = 1.0, pitch = 0 } = {}) {
  const safeVoice = String(voice || "zh-CN-XiaoyiNeural").trim() || "zh-CN-XiaoyiNeural";
  const langMatch = /^([a-z]{2,3}-[A-Z]{2,4})/i.exec(safeVoice);
  const lang = langMatch ? langMatch[1] : "zh-CN";
  const rateStr = formatRatePercent(rate);
  const pitchStr = formatPitchHz(pitch);
  return `<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='${lang}'><voice name='${escapeSsml(safeVoice)}'><prosody pitch='${pitchStr}' rate='${rateStr}' volume='+0%'>${escapeSsml(text)}</prosody></voice></speak>`;
}

export function splitTextForEdgeTts(text, maxChunkChars = 420) {
  const clean = String(text || "").trim();
  if (!clean) return [];
  if (clean.length <= maxChunkChars) return [clean];
  const segments = clean.split(/(?<=[。！？.!?;；\n])/);
  const chunks = [];
  let buf = "";
  for (const seg of segments) {
    if (!seg) continue;
    if ((buf + seg).length <= maxChunkChars) {
      buf += seg;
      continue;
    }
    if (buf.trim()) {
      chunks.push(buf.trim());
      buf = "";
    }
    if (seg.length <= maxChunkChars) {
      buf = seg;
    } else {
      for (let i = 0; i < seg.length; i += maxChunkChars) {
        const slice = seg.slice(i, i + maxChunkChars).trim();
        if (slice) chunks.push(slice);
      }
    }
  }
  if (buf.trim()) chunks.push(buf.trim());
  return chunks;
}

const require = createRequire(import.meta.url);

function loadWebSocketCtor(explicitImpl) {
  if (explicitImpl) return explicitImpl;
  const runtimeModules = String(process.env.JARVIS_RUNTIME_NODE_MODULES || "").trim();
  const candidates = [];
  if (runtimeModules) candidates.push(path.join(runtimeModules, "ws"));
  if (process.env.JARVIS_RUNTIME_DIR) {
    candidates.push(path.join(process.env.JARVIS_RUNTIME_DIR, "node_modules", "ws"));
  }
  candidates.push("ws");
  for (const id of candidates) {
    try {
      const mod = require(id);
      if (mod) return mod.WebSocket || mod.default || mod;
    } catch {}
  }
  if (typeof globalThis.WebSocket === "function") return globalThis.WebSocket;
  throw new Error("ws_module_unavailable");
}

function synthesizeSingleChunk({ chunkText, voice, rate, pitch, timeoutMs, WebSocketCtor }) {
  return new Promise((resolve, reject) => {
    const connId = crypto.randomUUID().replace(/-/g, "");
    const muid = crypto.randomBytes(16).toString("hex").toUpperCase();
    const gec = generateSecMsGecV2();
    const url = `${EDGE_WSS_BASE}?TrustedClientToken=${TRUSTED_CLIENT_TOKEN}&Sec-MS-GEC=${gec}&Sec-MS-GEC-Version=${SEC_MS_GEC_VERSION}&ConnectionId=${connId}`;

    let ws;
    let settled = false;
    const chunks = [];
    const timer = setTimeout(() => {
      if (settled) return;
      settled = true;
      try { ws?.close?.(); } catch {}
      reject(new Error("edge_tts_timeout"));
    }, timeoutMs);

    const done = (fn, val) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      fn(val);
    };

    try {
      ws = new WebSocketCtor(url, {
        headers: {
          Pragma: "no-cache",
          "Cache-Control": "no-cache",
          Origin: "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold",
          "User-Agent": `Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/${CHROMIUM_MAJOR}.0.0.0 Safari/537.36 Edg/${CHROMIUM_MAJOR}.0.0.0`,
          "Accept-Encoding": "gzip, deflate, br, zstd",
          "Accept-Language": "en-US,en;q=0.9",
          Cookie: `muid=${muid};`
        }
      });
    } catch (err) {
      done(reject, err);
      return;
    }

    const sendConfigAndSsml = () => {
      const ts = new Date(Date.now() + sharedClockSkewSec * 1000).toUTCString();
      ws.send(
        `X-Timestamp:${ts}\r\nContent-Type:application/json; charset=utf-8\r\nPath:speech.config\r\n\r\n` +
        `{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":"false","wordBoundaryEnabled":"false"},"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}`
      );
      const reqId = crypto.randomUUID().replace(/-/g, "");
      const ssml = buildEdgeSsml({ text: chunkText, voice, rate, pitch });
      ws.send(`X-RequestId:${reqId}\r\nContent-Type:application/ssml+xml\r\nX-Timestamp:${ts}Z\r\nPath:ssml\r\n\r\n${ssml}`);
    };

    ws.on("open", sendConfigAndSsml);
    ws.on("message", (data, isBinary) => {
      if (isBinary) {
        const buf = Buffer.isBuffer(data) ? data : Buffer.from(data);
        if (buf.length >= 2) {
          const hdrLen = buf.readUInt16BE(0);
          if (2 + hdrLen < buf.length) {
            chunks.push(buf.subarray(2 + hdrLen));
          }
        }
      } else if (String(data).includes("Path:turn.end")) {
        try { ws.close(); } catch {}
        done(resolve, Buffer.concat(chunks));
      }
    });
    ws.on("unexpected-response", (_req, res) => {
      const status = res?.statusCode || 403;
      const err = new Error(`edge_tts_http_${status}`);
      err.statusCode = status;
      err.serverDate = res?.headers?.date || "";
      done(reject, err);
    });
    ws.on("error", (err) => done(reject, err));
    ws.on("close", () => {
      if (!settled) {
        if (chunks.length > 0) done(resolve, Buffer.concat(chunks));
        else done(reject, new Error("edge_tts_closed_empty"));
      }
    });
  });
}

export async function synthesizeEdgeTts({
  text,
  voice = "zh-CN-XiaoyiNeural",
  rate = 1.0,
  pitch = 0,
  timeoutMs = 15_000,
  WebSocketImpl = null
} = {}) {
  const safeVoice = String(voice || "zh-CN-XiaoyiNeural").trim() || "zh-CN-XiaoyiNeural";
  const parts = splitTextForEdgeTts(text, 420);
  if (parts.length === 0) {
    throw new Error("empty_speech_text");
  }
  const WebSocketCtor = loadWebSocketCtor(WebSocketImpl);
  const buffers = [];

  for (const part of parts) {
    try {
      const buf = await synthesizeSingleChunk({ chunkText: part, voice: safeVoice, rate, pitch, timeoutMs, WebSocketCtor });
      buffers.push(buf);
    } catch (err) {
      if (err?.statusCode === 403 && err?.serverDate) {
        const serverMs = Date.parse(err.serverDate);
        if (Number.isFinite(serverMs)) {
          sharedClockSkewSec = Math.round((serverMs - Date.now()) / 1000);
          const retryBuf = await synthesizeSingleChunk({ chunkText: part, voice: safeVoice, rate, pitch, timeoutMs, WebSocketCtor });
          buffers.push(retryBuf);
          continue;
        }
      }
      throw err;
    }
  }

  const audio = Buffer.concat(buffers);
  if (audio.length < 32) {
    throw new Error("edge_tts_empty_audio");
  }
  return {
    buffer: audio,
    mimeType: "audio/mpeg",
    voice: safeVoice
  };
}
