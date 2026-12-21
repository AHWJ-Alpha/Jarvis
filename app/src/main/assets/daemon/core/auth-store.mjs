import crypto from "node:crypto";
import path from "node:path";
import { ensureDir, readJson, writeJsonAtomic } from "./storage.mjs";

const PAIR_TTL_MS = 5 * 60 * 1000;
const LOCKOUT_MS = 10 * 60 * 1000;
const MAX_PAIR_FAILURES = 5;

export function maskSecret(value) {
  const s = String(value || "").trim();
  if (!s) return "";
  if (s.length <= 8) return "*".repeat(Math.max(4, s.length));
  return `${s.slice(0, 4)}****${s.slice(-4)}`;
}

export function isMaskedSecret(value) {
  const s = String(value || "").trim();
  return s.includes("****") || /^\*{4,}$/.test(s);
}

function sha256Hex(value) {
  return crypto.createHash("sha256").update(String(value || "")).digest("hex");
}

export function createAuthStore(dataDir) {
  const authDir = ensureDir(path.join(dataDir, "auth"));
  const secretsFile = path.join(authDir, "secrets.json");
  const remotePairsFile = path.join(authDir, "remote-pairs.json");

  let activePair = null;
  let failureState = { count: 0, lockedUntil: 0 };

  function loadSecretsRaw() {
    const raw = readJson(secretsFile, {});
    const profileApiKeys = {};
    if (raw?.profileApiKeys && typeof raw.profileApiKeys === "object") {
      for (const [pid, val] of Object.entries(raw.profileApiKeys)) {
        if (pid && typeof val === "string" && val.trim()) {
          profileApiKeys[pid] = val.trim();
        }
      }
    }
    return {
      modelApiKey: typeof raw?.modelApiKey === "string" ? raw.modelApiKey.trim() : "",
      visionApiKey: typeof raw?.visionApiKey === "string" ? raw.visionApiKey.trim() : "",
      sttApiKey: typeof raw?.sttApiKey === "string" ? raw.sttApiKey.trim() : "",
      ttsApiKey: typeof raw?.ttsApiKey === "string" ? raw.ttsApiKey.trim() : "",
      searchApiKey: typeof raw?.searchApiKey === "string" ? raw.searchApiKey.trim() : "",
      profileApiKeys
    };
  }

  function getSecrets() {
    return loadSecretsRaw();
  }

  function setSecrets(patch = {}) {
    const current = loadSecretsRaw();
    for (const key of ["modelApiKey", "visionApiKey", "sttApiKey", "ttsApiKey", "searchApiKey"]) {
      if (Object.prototype.hasOwnProperty.call(patch, key)) {
        const next = String(patch[key] ?? "").trim();
        if (!isMaskedSecret(next)) current[key] = next;
      }
    }
    if (patch?.profileApiKeys && typeof patch.profileApiKeys === "object") {
      for (const [pid, rawVal] of Object.entries(patch.profileApiKeys)) {
        if (!pid) continue;
        const next = String(rawVal ?? "").trim();
        if (!next) {
          delete current.profileApiKeys[pid];
        } else if (!isMaskedSecret(next)) {
          current.profileApiKeys[pid] = next;
        }
      }
    }
    writeJsonAtomic(secretsFile, current);
    return getMaskedSecrets();
  }

  function getProfileApiKey(profileId) {
    const sec = loadSecretsRaw();
    return String(sec.profileApiKeys?.[profileId] || "").trim();
  }

  function setProfileApiKey(profileId, apiKey) {
    if (!profileId) return;
    setSecrets({ profileApiKeys: { [profileId]: apiKey } });
  }

  function deleteProfileApiKey(profileId) {
    if (!profileId) return;
    setSecrets({ profileApiKeys: { [profileId]: "" } });
  }

  function getMaskedSecrets() {
    const sec = loadSecretsRaw();
    return {
      hasModelApiKey: Boolean(sec.modelApiKey),
      maskedModelApiKey: maskSecret(sec.modelApiKey),
      hasVisionApiKey: Boolean(sec.visionApiKey),
      maskedVisionApiKey: maskSecret(sec.visionApiKey),
      hasSttApiKey: Boolean(sec.sttApiKey),
      maskedSttApiKey: maskSecret(sec.sttApiKey),
      hasTtsApiKey: Boolean(sec.ttsApiKey),
      maskedTtsApiKey: maskSecret(sec.ttsApiKey),
      hasSearchApiKey: Boolean(sec.searchApiKey),
      maskedSearchApiKey: maskSecret(sec.searchApiKey)
    };
  }

  function loadRemoteTokens() {
    const data = readJson(remotePairsFile, { tokens: [] });
    return Array.isArray(data?.tokens) ? data.tokens : [];
  }

  function issuePairCode(nowMs = Date.now()) {
    const code = String(crypto.randomInt(0, 1_000_000)).padStart(6, "0");
    activePair = { code, expiresAt: nowMs + PAIR_TTL_MS };
    return { code, expiresAt: activePair.expiresAt, ttlMs: PAIR_TTL_MS };
  }

  function redeemPairCode(code, { clientIp = "", deviceControlAllowed = false, nowMs = Date.now() } = {}) {
    if (failureState.lockedUntil > nowMs) {
      return {
        ok: false,
        status: 429,
        error: "too_many_attempts",
        retryAfterMs: failureState.lockedUntil - nowMs
      };
    }
    const candidate = String(code || "").trim();
    const expiredOrMissing = !activePair || activePair.expiresAt <= nowMs;
    let matched = false;
    if (!expiredOrMissing && candidate.length === 6) {
      const a = Buffer.from(candidate, "utf8");
      const b = Buffer.from(activePair.code, "utf8");
      matched = a.length === b.length && crypto.timingSafeEqual(a, b);
    }

    if (!matched) {
      failureState.count += 1;
      if (failureState.count >= MAX_PAIR_FAILURES) {
        failureState.lockedUntil = nowMs + LOCKOUT_MS;
        failureState.count = 0;
        activePair = null;
        return {
          ok: false,
          status: 429,
          error: "too_many_attempts",
          retryAfterMs: LOCKOUT_MS
        };
      }
      return {
        ok: false,
        status: 401,
        error: expiredOrMissing ? "pair_code_expired_or_missing" : "invalid_pair_code",
        remainingAttempts: MAX_PAIR_FAILURES - failureState.count
      };
    }

    // One-time code consumed immediately on success.
    activePair = null;
    failureState = { count: 0, lockedUntil: 0 };

    const token = crypto.randomBytes(32).toString("base64url");
    const tokens = loadRemoteTokens();
    tokens.push({
      id: crypto.randomUUID(),
      tokenHash: sha256Hex(token),
      deviceControlAllowed: Boolean(deviceControlAllowed),
      clientIp: String(clientIp || ""),
      createdAt: nowMs
    });
    writeJsonAtomic(remotePairsFile, { tokens: tokens.slice(-20) });
    return {
      ok: true,
      status: 200,
      token,
      deviceControlAllowed: Boolean(deviceControlAllowed)
    };
  }

  function verifyRemoteToken(token) {
    const raw = String(token || "").trim();
    if (!raw) return { valid: false, deviceControlAllowed: false };
    const candidateHash = Buffer.from(sha256Hex(raw), "utf8");
    const tokens = loadRemoteTokens();
    for (const entry of tokens) {
      if (!entry?.tokenHash) continue;
      const stored = Buffer.from(String(entry.tokenHash), "utf8");
      if (stored.length === candidateHash.length && crypto.timingSafeEqual(stored, candidateHash)) {
        return { valid: true, deviceControlAllowed: Boolean(entry.deviceControlAllowed) };
      }
    }
    return { valid: false, deviceControlAllowed: false };
  }

  function revokeAllRemoteTokens() {
    activePair = null;
    writeJsonAtomic(remotePairsFile, { tokens: [] });
    return { ok: true };
  }

  return {
    secretsFile,
    getSecrets,
    setSecrets,
    getMaskedSecrets,
    getProfileApiKey,
    setProfileApiKey,
    deleteProfileApiKey,
    issuePairCode,
    redeemPairCode,
    verifyRemoteToken,
    revokeAllRemoteTokens
  };
}
