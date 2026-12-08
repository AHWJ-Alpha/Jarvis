import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { ensureDir, readJson, writeJsonAtomic } from "./storage.mjs";

const STRONG_PATTERNS = [
  /作为\s*一个?\s*人工智能/i,
  /作为\s*ai\b/i,
  /人工智能助手/i,
  /大型语言模型/,
  /请问还有什么可以帮您/,
  /如果您还有其他问题/,
  /as an ai(?: language model)?/i
];

const WEAK_PATTERNS = [
  /非常感谢您的反馈/,
  /我很乐意为您提供帮助/,
  /希望以上信息对您有所帮助/,
  /如有需要请随时告诉我/
];

const REDUNDANT_CONFIRM_PATTERNS = [
  /(?:你要我|需要我|想让我)(?:具体)?(?:做|干|帮[^，。！？\n]{0,6})什么/,
  /(?:请先?确认|你确定|确认一下)(?:是否|要不要|要我)/,
  /要我现在(?:就)?(?:开始|执行|动手|帮你做)吗/
];

const PREPARATORY_STALL_PATTERNS = [
  /(?:可就|这就|人家可就|我可就)不客气[了咯哦]?/,
  /(?:可要|准备要?|这就准备)动手了/,
  /停在半路/,
  /(?:说了|说实话|亲口说|老实说|先答应[^，。！？\n]{0,10})[^。！？\n]{0,18}才(?:动|给|继续|开始|饶|帮)/,
  /得听你亲口说|先老实交代|先老实说/
];

const DEFAULT_STALL_CORRECTION =
  "【anti-stall-progression 破局纠偏】检测到你已连续停留在起手铺垫、设条件或索要确认而无实质推进！本轮第一段必须直接写出已经发生的核心实质动作或直接调用工具给出结果，严禁再说“不客气了/准备动手了/先答应我/你要我做什么”，且禁止以反问句收尾！";

function compute4GramJaccard(a, b) {
  const normA = String(a || "").replace(/[\s\p{P}\p{S}]/gu, "");
  const normB = String(b || "").replace(/[\s\p{P}\p{S}]/gu, "");
  if (normA.length < 24 || normB.length < 24) return 0;
  const gramsA = new Set();
  for (let i = 0; i <= normA.length - 4; i++) gramsA.add(normA.slice(i, i + 4));
  const gramsB = new Set();
  for (let i = 0; i <= normB.length - 4; i++) gramsB.add(normB.slice(i, i + 4));
  let inter = 0;
  for (const g of gramsA) {
    if (gramsB.has(g)) inter++;
  }
  const union = gramsA.size + gramsB.size - inter;
  return union > 0 ? inter / union : 0;
}

export function createIntegrityMonitor(dataDir) {
  const cpDir = ensureDir(path.join(dataDir, "state", "checkpoints"));
  const weakStreakBySession = new Map();
  const stallStreakBySession = new Map();
  const pendingCorrectionBySession = new Map();

  function analyzeReply(replyText, {
    sessionId = "default",
    core = null,
    policy = null,
    previousAssistantReplies = [],
    toolCallsCount = 0
  } = {}) {
    const text = String(replyText || "").trim();
    const sid = String(sessionId || "default");
    if (!text) {
      return {
        integrityScore: 1,
        driftDetected: false,
        severity: "none",
        issues: [],
        correction: null,
        corePersonaChanged: false
      };
    }

    const strongHits = [];
    for (const rx of STRONG_PATTERNS) {
      if (rx.test(text)) strongHits.push(rx.source);
    }

    const weakHits = [];
    for (const rx of WEAK_PATTERNS) {
      if (rx.test(text)) weakHits.push(rx.source);
    }

    const confirmHits = [];
    const prepHits = [];
    let highSetupSimilarity = false;
    let prevHadStall = false;
    if (Number(toolCallsCount) === 0) {
      for (const rx of REDUNDANT_CONFIRM_PATTERNS) {
        if (rx.test(text)) confirmHits.push(rx.source);
      }
      for (const rx of PREPARATORY_STALL_PATTERNS) {
        if (rx.test(text)) prepHits.push(rx.source);
      }
      const prevList = Array.isArray(previousAssistantReplies) ? previousAssistantReplies : [];
      const prevReply = String(prevList[prevList.length - 1] || "").trim();
      if (prevReply) {
        prevHadStall = REDUNDANT_CONFIRM_PATTERNS.some((rx) => rx.test(prevReply)) ||
          PREPARATORY_STALL_PATTERNS.some((rx) => rx.test(prevReply));
        const endsWithQuestion = /[？?][”"』）)\s]*$/.test(text);
        if (prevReply.length >= 30 && text.length >= 30 && endsWithQuestion && compute4GramJaccard(prevReply, text) >= 0.22) {
          highSetupSimilarity = true;
        }
      }
    }

    const addrRules = Array.isArray(core?.addressingRules)
      ? core.addressingRules.map((s) => String(s).trim()).filter(Boolean)
      : [];
    if (addrRules.length > 0 && text.length >= 40) {
      const hasAnyAddr = addrRules.some((token) => text.includes(token));
      if (!hasAnyAddr) weakHits.push("missing_addressing_rule");
    }

    const issues = [];
    let driftDetected = false;
    let severity = "none";
    let correction = null;
    let stallHitsCount = confirmHits.length + prepHits.length + (highSetupSimilarity ? 1 : 0);

    if (strongHits.length > 0) {
      weakStreakBySession.set(sid, 0);
      driftDetected = true;
      severity = "major";
      issues.push({
        type: "strong_ooc_phrase",
        severity: "major",
        matches: strongHits,
        description: "检测到明显机械 AI 客服腔表述"
      });
      correction = String(policy?.oocCorrectionStrong || "请立即恢复设定人格口吻，禁止使用“作为AI/请问还有什么可以帮您”等客服腔。");
      pendingCorrectionBySession.set(sid, correction);
    } else if (weakHits.length > 0) {
      const nextStreak = (weakStreakBySession.get(sid) || 0) + 1;
      weakStreakBySession.set(sid, nextStreak);
      issues.push({
        type: "weak_tone_drift",
        severity: nextStreak >= 2 ? "minor" : "watch",
        matches: weakHits,
        consecutiveTurns: nextStreak,
        description: nextStreak >= 2
          ? "连续 2 轮出现语气客套化或缺少设定的称呼特征"
          : "首轮出现轻度客套信号，暂先观察不误纠偏"
      });
      if (nextStreak >= 2) {
        driftDetected = true;
        severity = "minor";
        correction = String(policy?.oocCorrectionMild || "注意恢复原本的性格口吻与称呼习惯。");
        pendingCorrectionBySession.set(sid, correction);
      } else {
        severity = "watch";
      }
    } else {
      weakStreakBySession.set(sid, 0);
    }

    if (stallHitsCount > 0) {
      const prevStreak = stallStreakBySession.get(sid) || 0;
      const nextStallStreak = prevStreak + (prevHadStall && prevStreak === 0 ? 2 : 1);
      stallStreakBySession.set(sid, nextStallStreak);
      const shouldCorrectStall = confirmHits.length > 0 || nextStallStreak >= 2 || highSetupSimilarity;
      const matches = [
        ...confirmHits,
        ...prepHits,
        ...(highSetupSimilarity ? ["repeated_question_template"] : [])
      ];
      issues.push({
        type: "stalling_or_confirmation_loop",
        severity: shouldCorrectStall ? "minor" : "watch",
        matches,
        consecutiveTurns: nextStallStreak,
        description: shouldCorrectStall
          ? "检测到重复起手铺垫、反复确认或句式克隆卡剧情循环"
          : "首轮出现起手铺垫/设条件信号，若下轮仍未实质推进将自动纠偏"
      });
      if (shouldCorrectStall && strongHits.length === 0) {
        driftDetected = true;
        severity = nextStallStreak >= 3 ? "major" : "minor";
        correction = String(policy?.stallCorrection || DEFAULT_STALL_CORRECTION);
        pendingCorrectionBySession.set(sid, correction);
      } else if (!driftDetected && severity === "none") {
        severity = "watch";
      }
    } else {
      stallStreakBySession.set(sid, 0);
    }

    const penalty = strongHits.length * 0.35 + weakHits.length * 0.12 + stallHitsCount * 0.15;
    const integrityScore = Number(Math.max(0.1, Math.min(1, 1 - penalty)).toFixed(2));

    return {
      integrityScore,
      driftDetected,
      severity,
      issues,
      correction,
      corePersonaChanged: false
    };
  }

  function consumePendingCorrection(sessionId = "default") {
    const sid = String(sessionId || "default");
    const msg = pendingCorrectionBySession.get(sid) || null;
    if (msg) pendingCorrectionBySession.delete(sid);
    return msg;
  }

  function pruneCheckpoints(keep = 40) {
    const entries = fs.readdirSync(cpDir)
      .filter((name) => name.startsWith("cp-") && name.endsWith(".json"))
      .map((name) => {
        const full = path.join(cpDir, name);
        const doc = readJson(full, {});
        return { name, full, ts: Number(doc?.timestamp || 0) };
      })
      .sort((a, b) => b.ts - a.ts);
    for (const stale of entries.slice(keep)) {
      try { fs.unlinkSync(stale.full); } catch {}
    }
  }

  function createCheckpoint({ reason = "auto", personaEngine, stateEngine, lastIntegrity = null, nowMs = Date.now() } = {}) {
    const core = personaEngine.getActiveCore();
    const snapshot = stateEngine.getSnapshot(nowMs);
    const id = `cp_${nowMs}_${crypto.randomBytes(3).toString("hex")}`;
    const cp = {
      checkpointId: id,
      timestamp: nowMs,
      reason: String(reason || "auto"),
      personaVersion: core.version,
      stateSnapshot: snapshot.characterState,
      relationshipSnapshot: snapshot.relationship,
      recentEvents: snapshot.relationship.recentEvents || [],
      activeGoals: snapshot.characterState.activeGoals || [],
      integrityScore: lastIntegrity?.integrityScore ?? 1.0,
      driftReport: lastIntegrity?.issues || [],
      corePersonaModified: false
    };
    writeJsonAtomic(path.join(cpDir, `cp-${nowMs}-${id}.json`), cp);
    pruneCheckpoints(40);
    return cp;
  }

  function listCheckpoints(limit = 30) {
    return fs.readdirSync(cpDir)
      .filter((name) => name.startsWith("cp-") && name.endsWith(".json"))
      .map((name) => readJson(path.join(cpDir, name), null))
      .filter(Boolean)
      .sort((a, b) => (b.timestamp || 0) - (a.timestamp || 0))
      .slice(0, Math.max(1, Number(limit) || 30));
  }

  function getCheckpoint(id) {
    return listCheckpoints(100).find((c) => c.checkpointId === id) || null;
  }

  function restoreCheckpoint(id, stateEngine) {
    const cp = getCheckpoint(id);
    if (!cp) throw Object.assign(new Error(`checkpoint_not_found: ${id}`), { status: 404 });
    return stateEngine.restoreFromSnapshot(cp.stateSnapshot, cp.relationshipSnapshot);
  }

  return {
    analyzeReply,
    consumePendingCorrection,
    createCheckpoint,
    listCheckpoints,
    getCheckpoint,
    restoreCheckpoint
  };
}
