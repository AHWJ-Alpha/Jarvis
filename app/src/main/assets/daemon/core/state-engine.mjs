import path from "node:path";
import { ensureDir, readJson, writeJsonAtomic } from "./storage.mjs";

const MOOD_KEYS = ["positive", "concern", "playfulness", "focus", "energy"];
const DEFAULT_BASELINE = {
  positive: 0.70,
  concern: 0.20,
  playfulness: 0.65,
  focus: 0.60,
  energy: 0.80
};
const DEFAULT_HALF_LIFE_MS = 4 * 60 * 60 * 1000;

function clamp01(value, fallback = 0.5) {
  const n = Number(value);
  return Number.isFinite(n) ? Math.max(0, Math.min(1, n)) : fallback;
}

export function computeDecayedMood(state, nowMs = Date.now()) {
  const baseline = { ...DEFAULT_BASELINE, ...(state?.baseline || {}) };
  const rawMood = state?.mood || baseline;
  const halfLifeMs = Number(state?.halfLifeMs) > 0 ? Number(state.halfLifeMs) : DEFAULT_HALF_LIFE_MS;
  const updatedAt = Number(state?.updatedAt) > 0 ? Number(state.updatedAt) : nowMs;
  const elapsedMs = Math.max(0, nowMs - updatedAt);
  const factor = elapsedMs === 0 ? 1 : Math.pow(0.5, elapsedMs / halfLifeMs);

  const decayed = {};
  for (const key of MOOD_KEYS) {
    const b = clamp01(baseline[key], DEFAULT_BASELINE[key]);
    const v0 = clamp01(rawMood[key], b);
    decayed[key] = Number((b + (v0 - b) * factor).toFixed(4));
  }
  return decayed;
}

export function createStateEngine(dataDir) {
  const stateDir = ensureDir(path.join(dataDir, "state"));
  const charFile = path.join(stateDir, "character_state.json");
  const relFile = path.join(stateDir, "relationship.json");
  const worldFile = path.join(stateDir, "world_facts.json");

  function loadCharacterRaw() {
    const now = Date.now();
    const raw = readJson(charFile, null);
    if (raw && typeof raw === "object") {
      return {
        mood: raw.mood || { ...DEFAULT_BASELINE },
        baseline: raw.baseline || { ...DEFAULT_BASELINE },
        halfLifeMs: Number(raw.halfLifeMs) > 0 ? Number(raw.halfLifeMs) : DEFAULT_HALF_LIFE_MS,
        updatedAt: Number(raw.updatedAt) > 0 ? Number(raw.updatedAt) : now,
        currentFocus: String(raw.currentFocus || ""),
        activeGoals: Array.isArray(raw.activeGoals) ? raw.activeGoals : [],
        lastReason: String(raw.lastReason || "")
      };
    }
    const init = {
      mood: { ...DEFAULT_BASELINE },
      baseline: { ...DEFAULT_BASELINE },
      halfLifeMs: DEFAULT_HALF_LIFE_MS,
      updatedAt: now,
      currentFocus: "",
      activeGoals: [],
      lastReason: "init"
    };
    writeJsonAtomic(charFile, init);
    return init;
  }

  function loadRelationship() {
    const raw = readJson(relFile, null);
    if (raw && typeof raw === "object") {
      return {
        familiarity: clamp01(raw.familiarity, 0.55),
        trust: clamp01(raw.trust, 0.55),
        comfort: clamp01(raw.comfort, 0.65),
        sharedExperienceCount: Math.max(0, Number(raw.sharedExperienceCount) || 0),
        stage: String(raw.stage || "familiar"),
        recentEvents: Array.isArray(raw.recentEvents) ? raw.recentEvents.slice(-10) : [],
        updatedAt: Number(raw.updatedAt) || Date.now()
      };
    }
    const init = {
      familiarity: 0.55,
      trust: 0.55,
      comfort: 0.65,
      sharedExperienceCount: 0,
      stage: "familiar",
      recentEvents: [],
      updatedAt: Date.now()
    };
    writeJsonAtomic(relFile, init);
    return init;
  }

  function loadWorldFacts() {
    return readJson(worldFile, {
      batteryPercent: -1,
      charging: false,
      batteryTemperatureC: null,
      thermalStatus: "unknown",
      screenOn: true,
      keyguardLocked: false,
      foregroundApp: "",
      lastEvent: "",
      updatedAt: 0
    });
  }

  function getSnapshot(nowMs = Date.now()) {
    const raw = loadCharacterRaw();
    const decayedMood = computeDecayedMood(raw, nowMs);
    return {
      characterState: {
        mood: decayedMood,
        baseline: raw.baseline,
        halfLifeMs: raw.halfLifeMs,
        updatedAt: nowMs,
        currentFocus: raw.currentFocus,
        activeGoals: raw.activeGoals,
        lastReason: raw.lastReason
      },
      relationship: loadRelationship(),
      worldFacts: loadWorldFacts()
    };
  }

  function updateMoodDelta(deltas = {}, reason = "interaction", nowMs = Date.now()) {
    const raw = loadCharacterRaw();
    const decayed = computeDecayedMood(raw, nowMs);
    const nextMood = { ...decayed };
    for (const key of MOOD_KEYS) {
      if (deltas[key] !== undefined && deltas[key] !== null) {
        const d = Number(deltas[key]);
        if (Number.isFinite(d)) nextMood[key] = clamp01(nextMood[key] + d, nextMood[key]);
      }
    }
    const next = {
      ...raw,
      mood: nextMood,
      updatedAt: nowMs,
      lastReason: String(reason || "interaction")
    };
    writeJsonAtomic(charFile, next);
    return next;
  }

  function updateState(patch = {}, nowMs = Date.now()) {
    const raw = loadCharacterRaw();
    const decayed = computeDecayedMood(raw, nowMs);
    const nextMood = { ...decayed };
    if (patch.mood && typeof patch.mood === "object") {
      for (const key of MOOD_KEYS) {
        if (patch.mood[key] !== undefined) nextMood[key] = clamp01(patch.mood[key], nextMood[key]);
      }
    }
    const nextBaseline = { ...raw.baseline };
    if (patch.baseline && typeof patch.baseline === "object") {
      for (const key of MOOD_KEYS) {
        if (patch.baseline[key] !== undefined) nextBaseline[key] = clamp01(patch.baseline[key], nextBaseline[key]);
      }
    }
    const next = {
      ...raw,
      mood: nextMood,
      baseline: nextBaseline,
      halfLifeMs: Number(patch.halfLifeMs) > 0 ? Number(patch.halfLifeMs) : raw.halfLifeMs,
      currentFocus: patch.currentFocus !== undefined ? String(patch.currentFocus) : raw.currentFocus,
      activeGoals: Array.isArray(patch.activeGoals) ? patch.activeGoals.map(String) : raw.activeGoals,
      lastReason: patch.reason !== undefined ? String(patch.reason) : raw.lastReason,
      updatedAt: nowMs
    };
    writeJsonAtomic(charFile, next);
    if (patch.relationship && typeof patch.relationship === "object") {
      updateRelationship(patch.relationship, nowMs);
    }
    return getSnapshot(nowMs);
  }

  function updateRelationship(patch = {}, nowMs = Date.now()) {
    const rel = loadRelationship();
    const next = {
      ...rel,
      familiarity: patch.familiarity !== undefined ? clamp01(patch.familiarity, rel.familiarity) : rel.familiarity,
      trust: patch.trust !== undefined ? clamp01(patch.trust, rel.trust) : rel.trust,
      comfort: patch.comfort !== undefined ? clamp01(patch.comfort, rel.comfort) : rel.comfort,
      sharedExperienceCount: patch.incrementExperience
        ? rel.sharedExperienceCount + 1
        : (patch.sharedExperienceCount !== undefined ? Math.max(0, Number(patch.sharedExperienceCount) || 0) : rel.sharedExperienceCount),
      stage: patch.stage ? String(patch.stage) : rel.stage,
      recentEvents: Array.isArray(patch.recentEvents)
        ? patch.recentEvents.map(String).slice(-10)
        : (patch.addEvent ? [...rel.recentEvents, String(patch.addEvent)].slice(-10) : rel.recentEvents),
      updatedAt: nowMs
    };
    writeJsonAtomic(relFile, next);
    return next;
  }

  function recordDeviceEvent(evt = {}, nowMs = Date.now()) {
    const current = loadWorldFacts();
    const next = {
      ...current,
      ...(evt.batteryPercent !== undefined ? { batteryPercent: Number(evt.batteryPercent) } : {}),
      ...(evt.charging !== undefined ? { charging: Boolean(evt.charging) } : {}),
      ...(evt.batteryTemperatureC !== undefined ? { batteryTemperatureC: evt.batteryTemperatureC } : {}),
      ...(evt.thermalStatus !== undefined ? { thermalStatus: String(evt.thermalStatus) } : {}),
      ...(evt.screenOn !== undefined ? { screenOn: Boolean(evt.screenOn) } : {}),
      ...(evt.keyguardLocked !== undefined ? { keyguardLocked: Boolean(evt.keyguardLocked) } : {}),
      ...(evt.foregroundApp !== undefined ? { foregroundApp: String(evt.foregroundApp) } : {}),
      ...(evt.event ? { lastEvent: String(evt.event) } : {}),
      updatedAt: nowMs
    };
    writeJsonAtomic(worldFile, next);
    return next;
  }

  function restoreFromSnapshot(stateSnapshot, relationshipSnapshot = null) {
    if (stateSnapshot && typeof stateSnapshot === "object") {
      const current = loadCharacterRaw();
      writeJsonAtomic(charFile, {
        mood: stateSnapshot.mood || current.mood,
        baseline: stateSnapshot.baseline || current.baseline,
        halfLifeMs: Number(stateSnapshot.halfLifeMs) > 0 ? Number(stateSnapshot.halfLifeMs) : current.halfLifeMs,
        updatedAt: Number(stateSnapshot.updatedAt) > 0 ? Number(stateSnapshot.updatedAt) : Date.now(),
        currentFocus: String(stateSnapshot.currentFocus ?? ""),
        activeGoals: Array.isArray(stateSnapshot.activeGoals) ? stateSnapshot.activeGoals : [],
        lastReason: String(stateSnapshot.lastReason || "checkpoint_restore")
      });
    }
    if (relationshipSnapshot && typeof relationshipSnapshot === "object") {
      writeJsonAtomic(relFile, {
        ...loadRelationship(),
        ...relationshipSnapshot,
        updatedAt: Number(relationshipSnapshot.updatedAt) || Date.now()
      });
    }
    return getSnapshot(Number(stateSnapshot?.updatedAt) || Date.now());
  }

  /** Converts dynamic mood/relationship/device state into natural behavior cues without exposing raw floats. */
  function renderNaturalPrompt(nowMs = Date.now()) {
    const { characterState, relationship, worldFacts } = getSnapshot(nowMs);
    const { mood } = characterState;
    const toneParts = [];
    if (mood.positive >= 0.72) toneParts.push("心情明快放松，乐意主动互动");
    else if (mood.positive <= 0.42) toneParts.push("情绪偏低落或略微闹别扭，说话更直接简短");
    else toneParts.push("情绪平稳自然");

    if (mood.playfulness >= 0.70) toneParts.push("带一点俏皮或轻微调侃倾向");
    if (mood.concern >= 0.55) toneParts.push("对用户的状态比较挂心");
    if (mood.focus >= 0.72) toneParts.push("此刻思维聚焦、重视效率");
    if (mood.energy <= 0.35) toneParts.push("精力偏倦，语气更懒散粘人");

    const relHint = relationship.trust >= 0.75
      ? "与用户非常熟稔信任，交流无需客套，可直接坦率表达真实想法"
      : relationship.familiarity >= 0.5
        ? "与用户已有一定默契，熟悉彼此习惯，沟通保持自然熟络"
        : "与用户还在逐步熟悉阶段，保持适度分寸与礼貌距离";

    const lines = [];
    lines.push(`当前心境倾向：${toneParts.join("，")}。`);
    if (characterState.currentFocus) lines.push(`当前关注点：${characterState.currentFocus}`);
    if (characterState.activeGoals?.length) lines.push(`手头活跃目标：${characterState.activeGoals.join("；")}`);
    lines.push(`关系连续性：${relHint}${relationship.recentEvents?.length ? `（近期共同经历：${relationship.recentEvents.slice(-3).join("、")}）` : ""}。`);

    const envParts = [];
    if (worldFacts.batteryPercent >= 0) {
      envParts.push(worldFacts.charging ? `电量 ${worldFacts.batteryPercent}%（充电中）` : `电量 ${worldFacts.batteryPercent}%`);
    }
    if (worldFacts.foregroundApp) envParts.push(`前台应用 ${worldFacts.foregroundApp}`);
    if (envParts.length) lines.push(`本机现实状态：${envParts.join(" · ")}。`);
    return lines.join("\n");
  }

  return {
    getSnapshot,
    updateMoodDelta,
    updateState,
    updateRelationship,
    recordDeviceEvent,
    restoreFromSnapshot,
    renderNaturalPrompt
  };
}
