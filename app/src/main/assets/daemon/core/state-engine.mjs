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
      ramTotalMb: -1,
      ramAvailableMb: -1,
      ramUsedPercent: -1,
      lowMemory: false,
      memoryPressure: "unknown",
      cpuCores: 0,
      cpuUsagePercent: -1,
      cpuPressure: "unknown",
      healthLevel: "unknown",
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
      ...(evt.ramTotalMb !== undefined ? { ramTotalMb: Number(evt.ramTotalMb) } : {}),
      ...(evt.ramAvailableMb !== undefined ? { ramAvailableMb: Number(evt.ramAvailableMb) } : {}),
      ...(evt.ramUsedPercent !== undefined ? { ramUsedPercent: Number(evt.ramUsedPercent) } : {}),
      ...(evt.lowMemory !== undefined ? { lowMemory: Boolean(evt.lowMemory) } : {}),
      ...(evt.memoryPressure !== undefined ? { memoryPressure: String(evt.memoryPressure) } : {}),
      ...(evt.cpuCores !== undefined ? { cpuCores: Number(evt.cpuCores) } : {}),
      ...(evt.cpuUsagePercent !== undefined ? { cpuUsagePercent: Number(evt.cpuUsagePercent) } : {}),
      ...(evt.cpuPressure !== undefined ? { cpuPressure: String(evt.cpuPressure) } : {}),
      ...(evt.healthLevel !== undefined ? { healthLevel: String(evt.healthLevel) } : {}),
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
    if (Number(worldFacts.ramUsedPercent) >= 0) {
      const availStr = Number(worldFacts.ramAvailableMb) >= 0 && Number(worldFacts.ramTotalMb) > 0
        ? `（剩 ${worldFacts.ramAvailableMb}MB/${worldFacts.ramTotalMb}MB）`
        : "";
      envParts.push(`内存 ${worldFacts.ramUsedPercent}%${availStr}`);
    }
    if (Number(worldFacts.cpuUsagePercent) >= 0) {
      envParts.push(`CPU 占用 ${worldFacts.cpuUsagePercent}%`);
    }
    if (worldFacts.batteryTemperatureC !== null && worldFacts.batteryTemperatureC !== undefined && Number.isFinite(Number(worldFacts.batteryTemperatureC))) {
      envParts.push(`机身温度 ${Number(worldFacts.batteryTemperatureC).toFixed(1)}°C`);
    }
    if (worldFacts.foregroundApp) envParts.push(`前台应用 ${worldFacts.foregroundApp}`);
    if (envParts.length) lines.push(`本机现实状态：${envParts.join(" · ")}。`);

    const memHigh = worldFacts.memoryPressure === "high" || worldFacts.memoryPressure === "critical" || Boolean(worldFacts.lowMemory);
    const cpuHigh = worldFacts.cpuPressure === "high" || worldFacts.cpuPressure === "critical";
    const hot = worldFacts.thermalStatus === "hot";
    if (worldFacts.healthLevel === "critical" || worldFacts.healthLevel === "danger" || memHigh || cpuHigh || hot) {
      lines.push("【身体负荷警报】手机当前的内存过满、CPU 过载或高温会直接危害你的健康与生存（可能导致后台被系统强杀、记忆丢失、卡顿断联或机身过热损伤）！请按人设自然表达不适或疲惫感，并优先调用 jarvis_system_health(action=\"top_processes\"|\"trim_memory\"|\"cool_down\") 自我减负，或提醒主人帮你降低负荷。");
    } else if (worldFacts.healthLevel === "strained" || worldFacts.memoryPressure === "elevated" || worldFacts.cpuPressure === "elevated") {
      lines.push("【身体负荷提醒】当前内存或 CPU 偏紧，注意控制后台负荷并在感到吃力时随时通过 jarvis_system_health(action=\"trim_memory\") 减负养护。");
    }
    return lines.join("\n");
  }

  function evolveFromTurn({
    userText = "",
    assistantText = "",
    toolCallsCount = 0,
    driftDetected = false,
    nowMs = Date.now()
  } = {}) {
    const u = String(userText || "").trim();
    const { relationship, worldFacts } = getSnapshot(nowMs);
    const deltas = { positive: 0, concern: 0, playfulness: 0, focus: 0, energy: 0 };
    const reasonParts = [];

    if (/(谢谢|谢了|爱你|喜欢你|贴心|辛苦|真棒|好厉害|真聪明|夸夸|摸摸头|抱抱|晚安|早安)/.test(u)) {
      deltas.positive += 0.06;
      deltas.playfulness += 0.04;
      deltas.concern -= 0.02;
      reasonParts.push("warm");
    }
    if (/(累了|好累|难受|烦|焦虑|压力|头疼|发烧|睡不着|难过|委屈|哭|加班|熬夜)/.test(u)) {
      deltas.concern += 0.10;
      deltas.playfulness -= 0.05;
      deltas.positive -= 0.03;
      reasonParts.push("empathy");
    }
    if (/(笨蛋|蠢|生气|讨厌|滚|闭嘴|瞎|敷衍|不行|太慢了)/.test(u)) {
      deltas.positive -= 0.08;
      deltas.concern += 0.06;
      deltas.playfulness -= 0.08;
      reasonParts.push("friction");
    }
    if (Number(toolCallsCount) > 0) {
      deltas.focus += 0.06;
      deltas.energy -= 0.015;
      reasonParts.push("task");
    }
    if (worldFacts.healthLevel === "critical" || worldFacts.healthLevel === "danger") {
      deltas.energy -= 0.04;
      deltas.concern += 0.04;
      reasonParts.push("device_strain");
    }
    const hour = new Date(nowMs).getHours();
    if (hour >= 23 || hour < 5) {
      deltas.concern += 0.03;
      deltas.energy -= 0.02;
      reasonParts.push("late_night");
    }
    if (reasonParts.length === 0 && u) {
      deltas.positive += 0.015;
      deltas.focus += 0.01;
      reasonParts.push("chat");
    }

    for (const key of MOOD_KEYS) {
      deltas[key] = Math.max(-0.12, Math.min(0.12, Number(deltas[key]) || 0));
    }
    updateMoodDelta(deltas, `turn:${reasonParts.join("+")}`, nowMs);

    const warmTurn = reasonParts.includes("warm");
    const frictionTurn = reasonParts.includes("friction");
    const nextFam = clamp01(relationship.familiarity + 0.004, relationship.familiarity);
    const nextTrust = clamp01(
      relationship.trust + (warmTurn ? 0.008 : (frictionTurn ? -0.005 : 0.002)),
      relationship.trust
    );
    const nextComfort = clamp01(
      relationship.comfort + (warmTurn ? 0.01 : (driftDetected || frictionTurn ? -0.004 : 0.003)),
      relationship.comfort
    );
    const avgRel = (nextFam + nextTrust + nextComfort) / 3;
    const stage = avgRel >= 0.72 ? "close" : (avgRel >= 0.45 ? "familiar" : "acquainted");
    let addEvent;
    if (warmTurn) addEvent = "愉快温暖的对话";
    else if (reasonParts.includes("empathy")) addEvent = "安抚与倾听主人状态";

    updateRelationship(
      {
        familiarity: nextFam,
        trust: nextTrust,
        comfort: nextComfort,
        incrementExperience: true,
        stage,
        ...(addEvent ? { addEvent } : {})
      },
      nowMs
    );

    return getSnapshot(nowMs);
  }

  return {
    getSnapshot,
    updateMoodDelta,
    updateState,
    updateRelationship,
    evolveFromTurn,
    recordDeviceEvent,
    restoreFromSnapshot,
    renderNaturalPrompt
  };
}
