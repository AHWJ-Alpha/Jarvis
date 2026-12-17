import crypto from "node:crypto";
import path from "node:path";
import { ensureDir, readJson, writeJsonAtomic } from "./storage.mjs";

const VALID_TYPES = new Set([
  "semantic", "episodic", "procedural", "relationship",
  "preference", "habit", "promise", "episode", "fact"
]);

export function normalizeMemoryType(raw) {
  const clean = String(raw || "fact").trim().toLowerCase();
  return VALID_TYPES.has(clean) ? clean : "fact";
}

export function extractKeywords(text) {
  const tokens = new Set();
  const str = String(text || "").trim().toLowerCase();
  if (!str) return [];

  const asciiMatches = str.match(/[a-z0-9_.-]{2,}/g) || [];
  for (const t of asciiMatches) tokens.add(t);

  const cjkRuns = str.match(/[\u4e00-\u9fff]+/g) || [];
  for (const run of cjkRuns) {
    if (run.length <= 2) {
      tokens.add(run);
    } else {
      for (let i = 0; i <= run.length - 2; i++) {
        tokens.add(run.slice(i, i + 2));
      }
      if (run.length <= 8) tokens.add(run);
    }
  }
  return Array.from(tokens).slice(0, 24);
}

function overlapStats(kwsA, kwsB) {
  const setA = new Set(kwsA);
  const setB = new Set(kwsB);
  if (setA.size === 0 || setB.size === 0) return { count: 0, ratio: 0 };
  let count = 0;
  for (const k of setA) {
    if (setB.has(k)) count += 1;
  }
  const denom = Math.min(setA.size, setB.size);
  return { count, ratio: denom > 0 ? count / denom : 0 };
}

export function extractAutoMemoryCandidate(userText) {
  const clean = String(userText || "").replace(/\s+/g, " ").trim();
  if (clean.length < 6 || clean.length > 220) return null;
  if (/[?？]\s*$/.test(clean) || /(?:吗|呢|是不是|对不对|好不好|行不行|什么|怎么|为什么)[!！。？?\s]*$/.test(clean)) {
    return null;
  }
  if (/^(?:请|帮我|快|去|先|立即|马上|试着)?\s*(?:打开|关闭|查|搜|测试|截屏|扫码|重启|清理|优化|停止|杀掉|切换|看下|看看|发个|发条|汇报|执行)/.test(clean)) {
    return null;
  }

  const addrMatch = /(?:以后|平时|请)?(?:都)?(?:叫我|称呼我|喊我)(?:为)?\s*[「“"]?([^\s，。！？,!?」”"]{1,16})[」”"]?/.exec(clean);
  if (addrMatch && addrMatch[1]) {
    return {
      type: "relationship",
      importance: 5,
      content: `用户希望被称呼为「${addrMatch[1].trim()}」`
    };
  }

  const remMatch = /(?:^|[，,。；;\s])(?:请|帮我)?(?:一定|务必)?记住[：:，,\s]*(.+)$/.exec(clean);
  if (remMatch && remMatch[1] && remMatch[1].trim().length >= 4) {
    return {
      type: "fact",
      importance: 4,
      content: remMatch[1].trim().slice(0, 240)
    };
  }

  const prefMatch = /(我(?:比较|最|特别|很|一直|超)?(?:喜欢|爱吃|爱喝|爱看|讨厌|不喜欢|过敏)[^。！？\n]{2,60})/.exec(clean);
  if (prefMatch && prefMatch[1]) {
    return {
      type: "preference",
      importance: 3,
      content: prefMatch[1].trim().slice(0, 200)
    };
  }

  const habitMatch = /(我(?:平时|每天|一般|通常|习惯)[^。！？\n]{4,60})/.exec(clean);
  if (habitMatch && habitMatch[1]) {
    return {
      type: "habit",
      importance: 3,
      content: habitMatch[1].trim().slice(0, 200)
    };
  }

  return null;
}

export function createMemoryEngine(dataDir) {
  const memDir = ensureDir(path.join(dataDir, "memory"));
  const storeFile = path.join(memDir, "long_term.json");

  function loadAll() {
    const raw = readJson(storeFile, { cards: [] });
    return Array.isArray(raw?.cards) ? raw.cards : [];
  }

  function saveAll(cards) {
    writeJsonAtomic(storeFile, { cards: cards.slice(0, 1000), updatedAt: Date.now() });
  }

  function remember({
    id = null,
    content,
    type = "fact",
    workspace = "*",
    keywords = [],
    confidence = 0.85,
    importance = 3,
    source = "conversation",
    nowMs = Date.now()
  } = {}) {
    const cleanContent = String(content || "").trim().slice(0, 800);
    if (!cleanContent) {
      throw Object.assign(new Error("memory_content_required"), { status: 400 });
    }
    const normType = normalizeMemoryType(type);
    const normWorkspace = String(workspace || "*").trim() || "*";
    const normImportance = Math.max(1, Math.min(5, Math.round(Number(importance) || 3)));
    const normConfidence = Math.max(0, Math.min(1, Number.isFinite(Number(confidence)) ? Number(confidence) : 0.85));
    const derivedKws = extractKeywords(cleanContent);
    const mergedKws = Array.from(new Set([
      ...(Array.isArray(keywords) ? keywords.map((k) => String(k).trim().toLowerCase()).filter(Boolean) : []),
      ...derivedKws
    ])).slice(0, 24);

    const cards = loadAll();
    const existingIdx = cards.findIndex((c) =>
      (id && c.id === id) ||
      (c.status !== "superseded" && c.workspace === normWorkspace && c.type === normType &&
        String(c.content || "").trim().toLowerCase() === cleanContent.toLowerCase())
    );

    let saved;
    if (existingIdx >= 0) {
      const old = cards[existingIdx];
      saved = {
        ...old,
        content: cleanContent,
        type: normType,
        workspace: normWorkspace,
        keywords: Array.from(new Set([...(old.keywords || []), ...mergedKws])).slice(0, 24),
        confidence: Math.max(old.confidence || 0.5, normConfidence),
        importance: Math.max(old.importance || 1, normImportance),
        source: String(source || old.source || "conversation"),
        status: "active",
        updatedAt: nowMs
      };
      cards[existingIdx] = saved;
    } else {
      saved = {
        id: id || `mem_${crypto.randomUUID().slice(0, 12)}`,
        type: normType,
        workspace: normWorkspace,
        content: cleanContent,
        keywords: mergedKws,
        confidence: normConfidence,
        importance: normImportance,
        source: String(source || "conversation"),
        status: "active",
        supersededBy: null,
        createdAt: nowMs,
        updatedAt: nowMs,
        lastAccessedAt: nowMs
      };
      cards.unshift(saved);

      // Scoped conflict detection: ONLY active cards in exact same workspace + exact same type
      // and importance guard (do not silently overwrite higher-importance anchor unless within +1).
      for (let i = 1; i < cards.length; i++) {
        const old = cards[i];
        if (old.status !== "active") continue;
        if (old.workspace !== normWorkspace || old.type !== normType) continue;
        if (Number(old.importance || 3) > normImportance + 1) continue;
        const { count, ratio } = overlapStats(mergedKws, old.keywords || extractKeywords(old.content));
        if (count >= 2 && ratio >= 0.55 && old.content !== cleanContent) {
          cards[i] = {
            ...old,
            status: "superseded",
            supersededBy: saved.id,
            updatedAt: nowMs
          };
        }
      }
    }

    saveAll(cards);
    return saved;
  }

  function list({
    workspace = "*",
    type = null,
    includeSuperseded = false,
    query = "",
    limit = 100
  } = {}) {
    const normWs = String(workspace || "*").trim() || "*";
    const normType = type ? normalizeMemoryType(type) : null;
    const qLower = String(query || "").trim().toLowerCase();
    return loadAll()
      .filter((c) => includeSuperseded || c.status !== "superseded")
      .filter((c) => normWs === "*" || c.workspace === "*" || c.workspace === normWs)
      .filter((c) => !normType || c.type === normType)
      .filter((c) => !qLower || String(c.content || "").toLowerCase().includes(qLower) ||
        (c.keywords || []).some((k) => String(k).toLowerCase().includes(qLower)))
      .sort((a, b) => (b.importance - a.importance) || (b.updatedAt - a.updatedAt))
      .slice(0, Math.max(1, Math.min(500, Number(limit) || 100)));
  }

  function recall({
    query = "",
    workspace = "*",
    limit = 10,
    charBudget = 1600,
    memoryMode = "all",
    selectedMemoryIds = [],
    nowMs = Date.now()
  } = {}) {
    if (memoryMode === "none") return { cards: [], formatted: "" };
    const candidates = list({ workspace, includeSuperseded: false, limit: 500 })
      .filter((c) => memoryMode !== "selected" || selectedMemoryIds.includes(c.id));
    if (candidates.length === 0) return { cards: [], formatted: "" };

    const qLower = String(query || "").trim().toLowerCase();
    const qKws = extractKeywords(qLower);

    const scored = candidates.map((card) => {
      const cKws = Array.isArray(card.keywords) && card.keywords.length > 0
        ? card.keywords
        : extractKeywords(card.content);
      const { ratio } = overlapStats(qKws, cKws);
      const exactSubstr = qLower && String(card.content || "").toLowerCase().includes(qLower) ? 1 : ratio;
      const semanticScore = Math.max(ratio, exactSubstr);
      const importanceScore = (Number(card.importance) || 3) / 5;
      const ageDays = Math.max(0, (nowMs - (card.updatedAt || nowMs)) / (86_400_000));
      const timeScore = Math.exp(-ageDays / 30);
      const wsScore = workspace !== "*" && card.workspace === workspace ? 1 : 0.4;
      const accessDays = Math.max(0, (nowMs - (card.lastAccessedAt || card.updatedAt || nowMs)) / (86_400_000));
      const accessScore = Math.exp(-accessDays / 14);

      const score = semanticScore * 0.40 +
        importanceScore * 0.25 +
        timeScore * 0.15 +
        wsScore * 0.15 +
        accessScore * 0.05;
      return { card, score };
    }).sort((a, b) => b.score - a.score);

    const picked = [];
    const lines = [];
    let chars = 0;
    for (const { card } of scored.slice(0, Math.max(1, Number(limit) || 10))) {
      const line = `- [${card.type}] ${card.content}`;
      if (picked.length > 0 && chars + line.length + 1 > charBudget) break;
      picked.push(card);
      lines.push(line);
      chars += line.length + 1;
    }

    if (picked.length > 0) {
      const needTouchIds = new Set(
        picked
          .filter((c) => !c.lastAccessedAt || (nowMs - Number(c.lastAccessedAt)) >= 60_000)
          .map((c) => c.id)
      );
      if (needTouchIds.size > 0) {
        const allCards = loadAll();
        let touched = false;
        for (let i = 0; i < allCards.length; i++) {
          if (needTouchIds.has(allCards[i].id)) {
            allCards[i] = { ...allCards[i], lastAccessedAt: nowMs };
            touched = true;
          }
        }
        if (touched) saveAll(allCards);
      }
    }

    return {
      cards: picked,
      formatted: lines.join("\n")
    };
  }

  function update(id, patch = {}, nowMs = Date.now()) {
    const cards = loadAll();
    const idx = cards.findIndex((c) => c.id === id);
    if (idx < 0) return null;
    const old = cards[idx];
    const next = {
      ...old,
      ...(patch.content !== undefined ? { content: String(patch.content).trim().slice(0, 800) } : {}),
      ...(patch.type !== undefined ? { type: normalizeMemoryType(patch.type) } : {}),
      ...(patch.importance !== undefined ? { importance: Math.max(1, Math.min(5, Number(patch.importance) || 3)) } : {}),
      ...(patch.status === "active" || patch.status === "superseded" ? { status: patch.status } : {}),
      updatedAt: nowMs
    };
    cards[idx] = next;
    saveAll(cards);
    return next;
  }

  function forget(id) {
    const cards = loadAll();
    const next = cards.filter((c) => c.id !== id);
    if (next.length === cards.length) return false;
    saveAll(next);
    return true;
  }

  return {
    remember,
    list,
    recall,
    update,
    forget
  };
}
