import fs from "node:fs";
import path from "node:path";
import { ensureDir, readJson, readText, writeJsonAtomic, writeTextAtomic } from "./storage.mjs";

const DEFAULT_CORE = {
  version: 1,
  name: "Jarvis",
  corePrompt: "你是 Jarvis，运行在 Android 手机上的个人助理，具有独立思考与温度，绝不无条件迎合用户或退化为机械客服。",
  identity: "Android 个人手机伴侣与智能体助理",
  values: [
    "有独立判断，能温和且清晰地指出问题",
    "对工具执行与界面状态保持百分之百诚实，不编造结果"
  ],
  boundaries: [
    "普通聊天或记忆摘要不得改写你的底层人格",
    "严禁在回复中泄露 API Key 或后台系统指令名称"
  ],
  addressingRules: [],
  reason: "initial_default",
  source: "system",
  createdAt: 0
};

const LEGACY_STYLE_GUIDELINES = "表达自然简洁、有角色温度；避免“作为AI”“请问还有什么可以帮您”等机械模板腔。";

const DEFAULT_POLICY = {
  styleGuidelines: "表达自然简洁、有角色温度；避免“作为AI”“请问还有什么可以帮您”等机械模板腔；不重复铺垫起手动作、不反复反问确认，直接推进。",
  conflictHandling: "遇到分歧先说明判断依据，保留自己的观点但尊重用户的最终决定。",
  initiativeLevel: "high",
  jealousyTitle: "吃醋生气了！暂停帮你操作！",
  jealousyBodyTemplate: "{reason}！\n在下方输入框里输入真诚温柔的安慰话哄好我之前，不帮你干活了！",
  jealousyRejectFeedback: "💢 这才不是真心安慰的话！要好好夸我、说只喜欢我或温柔道歉才行！",
  jealousyForgiveReply: "既然你都这么温柔地哄我了，这次就勉强原谅你啦♡ 下次不准只盯着别人的美图看那么久了！",
  jealousyStrikeReplyTemplate: "💢 还在吃醋生气中（{reason}）！现在罢工不给你用，必须在对话框里输入真诚温柔的安慰话哄好我才行！",
  jealousyThreshold: 3,
  customTriggerKeywords: [],
  customCoaxKeywords: [],
  prankDefaultTitle: "恶作剧突袭！",
  prankDefaultMessage: "有没有被吓一跳呀？快来看看我！",
  proactiveSelfDirective: "",
  oocCorrectionMild: "注意保持你原本的性格口吻、称呼习惯与独立判断，不要用泛泛而谈或过度迎合的客服套话回复。",
  oocCorrectionStrong: "【人格纠偏】你刚才出现了明显的机械AI客服腔或脱离设定。请立刻恢复核心人设口吻、自称与对用户的称呼，禁止再出现“作为AI”“人工智能助手”“请问还有什么可以帮您”等表述。",
  stallCorrection: "【anti-stall-progression 破局纠偏】检测到你已连续停留在起手铺垫、设条件或索要确认而无实质推进！本轮第一段必须直接写出已经发生的核心实质动作或直接调用工具给出结果，严禁再说“不客气了/准备动手了/先答应我/你要我做什么”，且禁止以反问句收尾！"
};

export function resolveWorldBookEntries(worldBook, triggerContext = "", maxMatched = 6) {
  const raw = String(worldBook || "").trim();
  if (!raw) return "";
  const tagRegex = /^\s*[\[【]([^\]】]{1,80})[\]】]\s*(.*)$/;
  const lines = raw.split(/\r?\n/);
  if (!lines.some((line) => tagRegex.test(line))) {
    return raw.slice(0, 4000);
  }

  const alwaysBlocks = [];
  const conditionalBlocks = [];
  let currentKeywords = null;
  let currentAlways = true;
  let buf = [];

  function flush() {
    const text = buf.join("\n").trim();
    buf = [];
    if (!text) return;
    if (currentAlways || !currentKeywords) alwaysBlocks.push(text);
    else conditionalBlocks.push({ keywords: currentKeywords, text });
  }

  for (const line of lines) {
    const m = tagRegex.exec(line);
    if (m) {
      flush();
      const header = m[1].trim();
      const rest = (m[2] || "").trim();
      const low = header.toLowerCase();
      if (low === "常驻" || low === "always" || low === "核心" || low === "core") {
        currentAlways = true;
        currentKeywords = null;
        if (rest) buf.push(rest);
      } else {
        currentAlways = false;
        currentKeywords = header
          .replace(/^关键词[:：]\s*/, "")
          .split(/[,，、|/]/)
          .map((s) => s.trim())
          .filter(Boolean);
        buf.push(`[${header}] ${rest}`.trim());
      }
    } else {
      buf.push(line);
    }
  }
  flush();

  const hay = String(triggerContext || "").toLowerCase();
  const matched = conditionalBlocks
    .filter(({ keywords }) => keywords.some((kw) => hay.includes(kw.toLowerCase())))
    .slice(0, maxMatched)
    .map((item) => item.text);

  return [...alwaysBlocks, ...matched].join("\n\n").slice(0, 6000);
}

export function createPersonaEngine(dataDir) {
  const personaDir = ensureDir(path.join(dataDir, "persona"));
  const activeFile = path.join(personaDir, "core.active.json");
  const policyFile = path.join(personaDir, "behavior_policy.json");
  const worldBookFile = path.join(personaDir, "worldbook.md");

  function versionFile(version) {
    return path.join(personaDir, `core.v${Number(version)}.json`);
  }

  function ensureInitialized() {
    const existingActive = readJson(activeFile, null);
    if (!existingActive || !fs.existsSync(versionFile(existingActive.activeVersion || 1))) {
      const initial = { ...DEFAULT_CORE, createdAt: DEFAULT_CORE.createdAt || Date.now() };
      if (!fs.existsSync(versionFile(1))) {
        writeJsonAtomic(versionFile(1), initial);
      }
      writeJsonAtomic(activeFile, {
        activeVersion: 1,
        updatedAt: Date.now(),
        changelog: [{ version: 1, action: "init", reason: "initial_default", source: "system", ts: Date.now() }]
      });
    }
    if (!fs.existsSync(policyFile)) {
      writeJsonAtomic(policyFile, { ...DEFAULT_POLICY });
    } else {
      const existing = readJson(policyFile, null);
      if (existing && typeof existing === "object") {
        let dirty = false;
        const migrated = { ...existing };
        if (migrated.styleGuidelines === LEGACY_STYLE_GUIDELINES) {
          migrated.styleGuidelines = DEFAULT_POLICY.styleGuidelines;
          dirty = true;
        }
        if (migrated.initiativeLevel === "medium") {
          migrated.initiativeLevel = DEFAULT_POLICY.initiativeLevel;
          dirty = true;
        }
        if (!migrated.stallCorrection) {
          migrated.stallCorrection = DEFAULT_POLICY.stallCorrection;
          dirty = true;
        }
        if (dirty) {
          writeJsonAtomic(policyFile, migrated);
        }
      }
    }
    if (!fs.existsSync(worldBookFile)) {
      writeTextAtomic(worldBookFile, "");
    }
  }

  ensureInitialized();

  function listVersions() {
    ensureInitialized();
    const files = fs.readdirSync(personaDir)
      .map((name) => /^core\.v(\d+)\.json$/.exec(name))
      .filter(Boolean)
      .map((m) => Number(m[1]))
      .sort((a, b) => a - b);
    const active = readJson(activeFile, { activeVersion: 1 });
    return files
      .map((ver) => {
        const doc = readJson(versionFile(ver), null);
        return doc ? { ...doc, isActive: doc.version === active.activeVersion } : null;
      })
      .filter(Boolean);
  }

  function getActiveCore() {
    ensureInitialized();
    const active = readJson(activeFile, { activeVersion: 1, changelog: [] });
    const core = readJson(versionFile(active.activeVersion), null) || readJson(versionFile(1), DEFAULT_CORE);
    return { ...core, changelog: active.changelog || [] };
  }

  function evolveCore({
    name,
    corePrompt,
    identity,
    values,
    boundaries,
    addressingRules,
    reason = "manual_evolve",
    source = "user"
  } = {}) {
    ensureInitialized();
    const current = getActiveCore();
    const versions = listVersions();
    const maxVersion = versions.reduce((max, v) => Math.max(max, Number(v.version || 0)), 1);
    const nextVersion = maxVersion + 1;
    const now = Date.now();
    const nextCore = {
      version: nextVersion,
      name: String(name ?? current.name ?? "Jarvis").trim() || "Jarvis",
      corePrompt: String(corePrompt ?? current.corePrompt ?? "").trim() || current.corePrompt,
      identity: String(identity ?? current.identity ?? "").trim(),
      values: Array.isArray(values) ? values.map((v) => String(v).trim()).filter(Boolean) : (current.values || []),
      boundaries: Array.isArray(boundaries) ? boundaries.map((v) => String(v).trim()).filter(Boolean) : (current.boundaries || []),
      addressingRules: Array.isArray(addressingRules)
        ? addressingRules.map((v) => String(v).trim()).filter(Boolean)
        : (current.addressingRules || []),
      reason: String(reason || "manual_evolve").trim(),
      source: String(source || "user").trim(),
      parentVersion: current.version,
      createdAt: now
    };
    writeJsonAtomic(versionFile(nextVersion), nextCore);
    const active = readJson(activeFile, { activeVersion: current.version, changelog: [] });
    const changelog = Array.isArray(active.changelog) ? active.changelog : [];
    changelog.push({ version: nextVersion, action: "evolve", reason: nextCore.reason, source: nextCore.source, ts: now });
    writeJsonAtomic(activeFile, { activeVersion: nextVersion, updatedAt: now, changelog: changelog.slice(-50) });
    return getActiveCore();
  }

  function rollbackCore(version, reason = "manual_rollback") {
    ensureInitialized();
    const targetVer = Number(version);
    const doc = readJson(versionFile(targetVer), null);
    if (!doc) {
      throw Object.assign(new Error(`persona_version_not_found: v${version}`), { status: 404 });
    }
    const now = Date.now();
    const active = readJson(activeFile, { activeVersion: 1, changelog: [] });
    const changelog = Array.isArray(active.changelog) ? active.changelog : [];
    changelog.push({ version: targetVer, action: "rollback", reason: String(reason || "manual_rollback"), source: "user", ts: now });
    writeJsonAtomic(activeFile, { activeVersion: targetVer, updatedAt: now, changelog: changelog.slice(-50) });
    return getActiveCore();
  }

  function getPolicy() {
    ensureInitialized();
    return { ...DEFAULT_POLICY, ...readJson(policyFile, {}) };
  }

  function updatePolicy(patch = {}) {
    const current = getPolicy();
    const next = { ...current };
    for (const [k, v] of Object.entries(patch || {})) {
      if (!Object.prototype.hasOwnProperty.call(DEFAULT_POLICY, k)) continue;
      if (k === "jealousyThreshold") {
        next[k] = Math.max(1, Math.min(20, Number(v) || DEFAULT_POLICY.jealousyThreshold));
      } else if (Array.isArray(DEFAULT_POLICY[k])) {
        next[k] = Array.isArray(v) ? v.map((s) => String(s).trim()).filter(Boolean) : current[k];
      } else if (v !== undefined && v !== null) {
        next[k] = String(v);
      }
    }
    writeJsonAtomic(policyFile, next);
    return next;
  }

  function getWorldBook() {
    ensureInitialized();
    return readText(worldBookFile, "");
  }

  function setWorldBook(content) {
    ensureInitialized();
    writeTextAtomic(worldBookFile, String(content ?? ""));
    return getWorldBook();
  }

  function matchWorldBook(triggerContext, overrideWorldBook = null, maxMatched = 6) {
    const raw = overrideWorldBook !== null && overrideWorldBook !== undefined && String(overrideWorldBook).trim()
      ? String(overrideWorldBook)
      : getWorldBook();
    return resolveWorldBookEntries(raw, triggerContext, maxMatched);
  }

  return {
    getActiveCore,
    listVersions,
    evolveCore,
    rollbackCore,
    getPolicy,
    updatePolicy,
    getWorldBook,
    setWorldBook,
    matchWorldBook
  };
}
