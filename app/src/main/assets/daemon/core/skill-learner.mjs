import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { writeJsonAtomic } from "./storage.mjs";

export const SKILL_STATUS = Object.freeze({
  PENDING: "pending",
  TRIAL: "trial",
  ACTIVE: "active",
  DISABLED: "disabled"
});

export const MAX_ACTIVE_LEARNED_SUMMARIES = 40;
export const CONSECUTIVE_FAILURE_DISABLE_THRESHOLD = 2;

const PHONE_TOOL_PREFIXES = [
  "openclaw_action",
  "jarvis_phone_",
  "jarvis_app_",
  "jarvis_screen_",
  "jarvis_ocr_",
  "jarvis_virtual_screen",
  "jarvis_napcat_"
];

const APP_HINTS = [
  { regex: /哔哩哔哩|b站|bilibili|tv\.danmaku\.bili/i, pkg: "tv.danmaku.bili", label: "哔哩哔哩" },
  { regex: /\bqq\b|tencent\.mobileqq|群聊|说说/i, pkg: "com.tencent.mobileqq", label: "QQ" },
  { regex: /微信|wechat|tencent\.mm/i, pkg: "com.tencent.mm", label: "微信" },
  { regex: /小红书|xhs|xingin/i, pkg: "com.xingin.xhs", label: "小红书" },
  { regex: /抖音|douyin|aweme/i, pkg: "com.ss.android.ugc.aweme", label: "抖音" },
  { regex: /知乎|zhihu/i, pkg: "com.zhihu.android", label: "知乎" },
  { regex: /淘宝|taobao/i, pkg: "com.taobao.taobao", label: "淘宝" },
  { regex: /网易云|cloudmusic/i, pkg: "com.netease.cloudmusic", label: "网易云音乐" },
  { regex: /pixiv|p站|jp\.pxv\.android/i, pkg: "jp.pxv.android", label: "Pixiv" },
  { regex: /浏览器|browser|搜索/i, pkg: "browser", label: "浏览器" }
];

export function sanitizeSkillText(raw) {
  let text = String(raw || "");
  if (!text) return "";
  // API keys / bearer tokens
  text = text.replace(/\b(sk-[A-Za-z0-9_-]{12,}|gh[pousr]_[A-Za-z0-9]{12,}|Bearer\s+[A-Za-z0-9._-]{12,})\b/gi, "<凭证>");
  // Passwords / secrets key=value
  text = text.replace(/((?:password|passwd|pwd|secret|token|apikey|api_key)\s*[:=]\s*)([^\s,;，；]+)/gi, "$1<密钥>");
  // Email addresses
  text = text.replace(/\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b/g, "<邮箱>");
  // Chinese mobile phone numbers (11 digits starting with 1[3-9])
  text = text.replace(/(?<!\d)1[3-9]\d{9}(?!\d)/g, "<手机号>");
  // 6+ digit numeric IDs / verification codes / QQ numbers (keep BV ids intact)
  text = text.replace(/(?<![A-Za-z0-9])(\d{6,14})(?![A-Za-z0-9])/g, "<目标账号或数字>");
  return text.trim();
}

function slugifySkillId(title, appPkg = "") {
  const base = `${appPkg || "phone"}-${title || "task"}`
    .toLowerCase()
    .replace(/[^a-z0-9\u4e00-\u9fff]+/g, "-")
    .replace(/^-+|-+$/g, "");
  const ascii = base.replace(/[^\x20-\x7e]/g, "").replace(/-+/g, "-").replace(/^-+|-+$/g, "");
  const hash = crypto.createHash("sha1").update(base || "skill").digest("hex").slice(0, 8);
  const prefix = ascii ? ascii.slice(0, 24) : "phone-task";
  return `phone-${prefix.replace(/^phone-/, "")}-${hash}`;
}

function detectAppHint(userText, toolTrace = []) {
  const combined = [
    String(userText || ""),
    ...toolTrace.map((t) => `${t?.name || ""} ${typeof t?.args === "string" ? t.args : JSON.stringify(t?.args || {})} ${t?.summary || ""}`)
  ].join(" ");
  for (const hint of APP_HINTS) {
    if (hint.regex.test(combined)) return hint;
  }
  return { pkg: "android.phone", label: "手机应用" };
}

function extractTriggerKeywords(userText, appHint) {
  const clean = sanitizeSkillText(userText)
    .replace(/[，。！？、；：""''（）()【】\[\]\s]+/g, " ")
    .trim();
  const kws = new Set();
  if (appHint?.label && appHint.label !== "手机应用") kws.add(appHint.label);
  const actionPatterns = [
    /三连|点赞|投币|收藏/g,
    /播放|观看|历史记录|总结/g,
    /发消息|回复|接管|托管|群聊|私聊/g,
    /搜索|查找|下载|保存|原图/g,
    /打开|启动|切换|设置|清理/g
  ];
  for (const re of actionPatterns) {
    const matches = clean.match(re);
    if (matches) {
      for (const m of matches) kws.add(m);
    }
  }
  if (kws.size < 2) {
    for (const seg of clean.split(/\s+/).filter((s) => s.length >= 2 && s.length <= 10)) {
      if (seg.includes("<")) continue;
      kws.add(seg);
      if (kws.size >= 5) break;
    }
  }
  return Array.from(kws).slice(0, 6);
}

function buildFiveSectionMarkdown({ name, title, description, triggers, status, appLabel, steps, pitfalls, doneCriteria, handoff }) {
  const triggerLine = (triggers || []).join(", ");
  const stepLines = steps.length > 0
    ? steps.map((s, i) => `${i + 1}. ${s}`).join("\n")
    : "1. 先检视当前屏幕，确认目标应用处于预期页面再执行操作。";
  const pitfallLines = pitfalls.length > 0
    ? pitfalls.map((p) => `- ${p}`).join("\n")
    : "- 遇到开屏广告、权限弹窗或横竖屏切换干扰时先恢复目标页面再继续。";

  return [
    "---",
    `name: ${name}`,
    `description: ${description}`,
    `triggers: ${triggerLine}`,
    `status: ${status}`,
    "always-active: false",
    "---",
    "",
    `# ${title}`,
    "",
    "## 入口",
    `- 适用应用：${appLabel}（触发关键词：${triggerLine || "按需匹配"}）`,
    `- 适用意图：${description}`,
    "",
    "## 步骤",
    stepLines,
    "",
    "## 易错点",
    pitfallLines,
    "",
    "## 完成判据",
    `- ${doneCriteria}`,
    "",
    "## 交还时机",
    `- ${handoff}`,
    ""
  ].join("\n");
}

function isPhoneExecutionTool(name) {
  const n = String(name || "").toLowerCase();
  return PHONE_TOOL_PREFIXES.some((p) => n.startsWith(p));
}

function summarizeStep(tc) {
  const name = String(tc?.name || "action");
  const summary = sanitizeSkillText(tc?.summary || "");
  if (summary && summary.length <= 80) return `调用 \`${name}\`：${summary}`;
  return `调用 \`${name}\` 推进页面交互`;
}

function computeOverlapScore(aTriggers = [], bTriggers = []) {
  const setA = new Set(aTriggers.map((s) => String(s).toLowerCase()));
  const setB = new Set(bTriggers.map((s) => String(s).toLowerCase()));
  if (setA.size === 0 || setB.size === 0) return 0;
  let inter = 0;
  for (const item of setA) {
    if (setB.has(item)) inter += 1;
  }
  return inter / Math.max(1, Math.min(setA.size, setB.size));
}

export function createSkillLearner(dataDir, { openclawSkillsDir = "" } = {}) {
  const rootDir = path.join(dataDir, "skills_learned");
  const registryPath = path.join(rootDir, "registry.json");
  fs.mkdirSync(rootDir, { recursive: true });

  function loadRegistry() {
    try {
      if (!fs.existsSync(registryPath)) return { version: 1, skills: [] };
      const parsed = JSON.parse(fs.readFileSync(registryPath, "utf8"));
      if (parsed && Array.isArray(parsed.skills)) return parsed;
    } catch {}
    return { version: 1, skills: [] };
  }

  function saveRegistry(reg) {
    writeJsonAtomic(registryPath, reg);
  }

  function skillFilePath(id) {
    return path.join(rootDir, id, "SKILL.md");
  }

  function mirrorToOpenClaw(entry, markdown) {
    if (!openclawSkillsDir) return;
    try {
      const targetDir = path.join(openclawSkillsDir, entry.id);
      if (entry.status === SKILL_STATUS.TRIAL || entry.status === SKILL_STATUS.ACTIVE) {
        fs.mkdirSync(targetDir, { recursive: true });
        fs.writeFileSync(path.join(targetDir, "SKILL.md"), markdown, "utf8");
      } else if (fs.existsSync(targetDir)) {
        fs.rmSync(targetDir, { recursive: true, force: true });
      }
    } catch {}
  }

  function writeSkillDoc(entry, markdown) {
    const dir = path.join(rootDir, entry.id);
    fs.mkdirSync(dir, { recursive: true });
    fs.writeFileSync(skillFilePath(entry.id), markdown, "utf8");
    mirrorToOpenClaw(entry, markdown);
  }

  function listSkills({ status = "" } = {}) {
    const reg = loadRegistry();
    const filtered = status
      ? reg.skills.filter((s) => s.status === status)
      : reg.skills.slice();
    return filtered.sort((a, b) => (b.updatedAt || 0) - (a.updatedAt || 0));
  }

  function getSkill(id) {
    const reg = loadRegistry();
    const entry = reg.skills.find((s) => s.id === id) || null;
    if (!entry) return null;
    let body = "";
    try {
      body = fs.readFileSync(skillFilePath(entry.id), "utf8");
    } catch {}
    return { ...entry, markdown: body };
  }

  function getRunnableSkills() {
    const reg = loadRegistry();
    return reg.skills
      .filter((s) => s.status === SKILL_STATUS.TRIAL || s.status === SKILL_STATUS.ACTIVE)
      .slice(0, MAX_ACTIVE_LEARNED_SUMMARIES)
      .map((entry) => {
        let markdown = "";
        try {
          markdown = fs.readFileSync(skillFilePath(entry.id), "utf8");
        } catch {}
        return { ...entry, markdown, path: skillFilePath(entry.id) };
      });
  }

  function draftSkillFromTurn({ userText = "", assistantText = "", toolTrace = [], sessionId = "", nowMs = Date.now() } = {}) {
    const cleanUser = sanitizeSkillText(userText);
    const cleanReply = sanitizeSkillText(assistantText);
    if (!cleanUser || cleanUser.length < 4) return null;

    const validTools = (Array.isArray(toolTrace) ? toolTrace : []).filter((t) => t && t.name);
    const phoneTools = validTools.filter((t) => isPhoneExecutionTool(t.name));
    // Require meaningful multi-step or phone execution trace
    if (phoneTools.length === 0 && validTools.length < 2) return null;
    // Skip turns that ended entirely in failure
    const succeededTools = validTools.filter((t) => t.ok !== false);
    if (succeededTools.length === 0) return null;

    const appHint = detectAppHint(userText, validTools);
    const triggers = extractTriggerKeywords(userText, appHint);
    const shortGoal = cleanUser.replace(/\s+/g, " ").slice(0, 36);
    const title = `${appHint.label}：${shortGoal}`;
    const description = `在${appHint.label}中完成「${shortGoal}」的标准手机操作流程`;

    const uniqueSteps = [];
    const seenStep = new Set();
    for (const tc of succeededTools.slice(0, 8)) {
      const step = summarizeStep(tc);
      if (!seenStep.has(step)) {
        seenStep.add(step);
        uniqueSteps.push(step);
      }
    }

    const failedTools = validTools.filter((t) => t.ok === false);
    const pitfalls = [
      "页面未加载完成或被开屏/广告/横竖屏打断时，先重新检视当前屏幕并恢复目标界面再继续。"
    ];
    for (const ft of failedTools.slice(0, 2)) {
      pitfalls.push(`调用 \`${ft.name}\` 时曾出现失败，执行前需确认控件位置与前置状态。`);
    }

    const doneCriteria = cleanReply
      ? `界面出现预期完成状态并向用户反馈结果（参考：${cleanReply.replace(/\s+/g, " ").slice(0, 60)}）。`
      : "界面出现明确操作成功反馈后再结束任务。";
    const handoff = "遇到登录验证、支付确认、敏感授权或目标内容与用户意图明显不符时，立即暂停并交还用户确认。";

    const reg = loadRegistry();
    // Deduplicate: match same app + high trigger overlap
    const existing = reg.skills.find((s) =>
      s.appPackage === appHint.pkg && computeOverlapScore(s.triggers, triggers) >= 0.65
    );

    if (existing) {
      const mergedTriggers = Array.from(new Set([...(existing.triggers || []), ...triggers])).slice(0, 8);
      existing.description = description;
      existing.triggers = mergedTriggers;
      existing.updatedAt = nowMs;
      existing.sourceSessionId = sessionId || existing.sourceSessionId;
      const md = buildFiveSectionMarkdown({
        name: existing.id,
        title: existing.title,
        description: existing.description,
        triggers: mergedTriggers,
        status: existing.status,
        appLabel: appHint.label,
        steps: uniqueSteps,
        pitfalls,
        doneCriteria,
        handoff
      });
      writeSkillDoc(existing, md);
      saveRegistry(reg);
      return { skill: existing, updated: true };
    }

    const id = slugifySkillId(shortGoal, appHint.pkg);
    const entry = {
      id,
      name: id,
      title,
      description,
      triggers,
      status: SKILL_STATUS.PENDING,
      appPackage: appHint.pkg,
      appLabel: appHint.label,
      successCount: 0,
      consecutiveFailures: 0,
      createdAt: nowMs,
      updatedAt: nowMs,
      lastUsedAt: 0,
      sourceSessionId: sessionId || ""
    };

    const md = buildFiveSectionMarkdown({
      name: entry.id,
      title: entry.title,
      description: entry.description,
      triggers: entry.triggers,
      status: entry.status,
      appLabel: entry.appLabel,
      steps: uniqueSteps,
      pitfalls,
      doneCriteria,
      handoff
    });

    reg.skills.push(entry);
    writeSkillDoc(entry, md);
    saveRegistry(reg);
    return { skill: entry, updated: false };
  }

  function updateStatusInMarkdown(id, nextStatus) {
    try {
      const fp = skillFilePath(id);
      if (!fs.existsSync(fp)) return "";
      const raw = fs.readFileSync(fp, "utf8");
      const updated = raw.replace(/^status:\s*.*$/m, `status: ${nextStatus}`);
      fs.writeFileSync(fp, updated, "utf8");
      return updated;
    } catch {
      return "";
    }
  }

  function approveSkill(id, { nowMs = Date.now() } = {}) {
    const reg = loadRegistry();
    const entry = reg.skills.find((s) => s.id === id);
    if (!entry) return null;
    entry.status = SKILL_STATUS.TRIAL;
    entry.consecutiveFailures = 0;
    entry.updatedAt = nowMs;
    const md = updateStatusInMarkdown(entry.id, entry.status);
    if (md) mirrorToOpenClaw(entry, md);
    saveRegistry(reg);
    return entry;
  }

  function disableSkill(id, { nowMs = Date.now(), reason = "manual" } = {}) {
    const reg = loadRegistry();
    const entry = reg.skills.find((s) => s.id === id);
    if (!entry) return null;
    entry.status = SKILL_STATUS.DISABLED;
    entry.disabledReason = reason;
    entry.updatedAt = nowMs;
    const md = updateStatusInMarkdown(entry.id, entry.status);
    mirrorToOpenClaw(entry, md);
    saveRegistry(reg);
    return entry;
  }

  function deleteSkill(id) {
    const reg = loadRegistry();
    const idx = reg.skills.findIndex((s) => s.id === id);
    if (idx < 0) return false;
    const [removed] = reg.skills.splice(idx, 1);
    saveRegistry(reg);
    try {
      const dir = path.join(rootDir, removed.id);
      if (fs.existsSync(dir)) fs.rmSync(dir, { recursive: true, force: true });
    } catch {}
    if (openclawSkillsDir) {
      try {
        const ocDir = path.join(openclawSkillsDir, removed.id);
        if (fs.existsSync(ocDir)) fs.rmSync(ocDir, { recursive: true, force: true });
      } catch {}
    }
    return true;
  }

  /**
   * 归责边界：仅 attribution === "execution"（读过技能且在目标 App 实际执行）计入技能成败；
   * attribution === "infra"（模型/网络/额度/超时故障）绝不扣技能分。
   */
  function recordSkillOutcome(id, { ok = true, attribution = "execution", nowMs = Date.now() } = {}) {
    if (attribution !== "execution") return { changed: false, ignored: true };
    const reg = loadRegistry();
    const entry = reg.skills.find((s) => s.id === id);
    if (!entry) return { changed: false, ignored: false };
    if (entry.status !== SKILL_STATUS.TRIAL && entry.status !== SKILL_STATUS.ACTIVE) {
      return { changed: false, ignored: true, skill: entry };
    }

    const prevStatus = entry.status;
    entry.lastUsedAt = nowMs;
    entry.updatedAt = nowMs;
    if (ok) {
      entry.successCount = Number(entry.successCount || 0) + 1;
      entry.consecutiveFailures = 0;
      if (entry.status === SKILL_STATUS.TRIAL) {
        entry.status = SKILL_STATUS.ACTIVE;
      }
    } else {
      entry.consecutiveFailures = Number(entry.consecutiveFailures || 0) + 1;
      if (entry.consecutiveFailures >= CONSECUTIVE_FAILURE_DISABLE_THRESHOLD) {
        entry.status = SKILL_STATUS.DISABLED;
        entry.disabledReason = "consecutive_failures";
      }
    }

    const statusChanged = entry.status !== prevStatus;
    if (statusChanged) {
      const md = updateStatusInMarkdown(entry.id, entry.status);
      mirrorToOpenClaw(entry, md);
    }
    saveRegistry(reg);
    return { changed: statusChanged, prevStatus, skill: entry };
  }

  return {
    rootDir,
    listSkills,
    getSkill,
    getRunnableSkills,
    draftSkillFromTurn,
    approveSkill,
    disableSkill,
    deleteSkill,
    recordSkillOutcome
  };
}
