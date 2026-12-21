import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const BUNDLED_SKILLS_DIR = fileURLToPath(new URL("../skills", import.meta.url));
const skillCache = new Map(); // filePath -> { mtimeMs, parsed }

function parseSkillMarkdown(rawText) {
  const raw = String(rawText || "");
  const fmMatch = /^---\r?\n([\s\S]*?)\r?\n---\r?\n?([\s\S]*)$/.exec(raw);
  const meta = {};
  let body = raw.trim();
  if (fmMatch) {
    body = String(fmMatch[2] || "").trim();
    for (const line of fmMatch[1].split(/\r?\n/)) {
      const colonIdx = line.indexOf(":");
      if (colonIdx <= 0) continue;
      const key = line.slice(0, colonIdx).trim();
      const val = line.slice(colonIdx + 1).trim();
      if (key) meta[key] = val;
    }
  }
  const triggers = String(meta.triggers || "")
    .split(/[,，、|/]/)
    .map((s) => s.trim())
    .filter(Boolean);
  return {
    name: String(meta.name || "").trim(),
    description: String(meta.description || "").trim(),
    alwaysActive: String(meta["always-active"] || "").toLowerCase() === "true",
    triggers,
    body
  };
}

function readSkillCached(skillFile) {
  try {
    const stat = fs.statSync(skillFile);
    if (!stat.isFile()) return null;
    const prev = skillCache.get(skillFile);
    if (prev && prev.mtimeMs === stat.mtimeMs) {
      return prev.parsed;
    }
    const raw = fs.readFileSync(skillFile, "utf8");
    const parsed = parseSkillMarkdown(raw);
    skillCache.set(skillFile, { mtimeMs: stat.mtimeMs, parsed });
    return parsed;
  } catch {
    return null;
  }
}

function collectSkillsFromDir(dirPath, targetMap) {
  if (!dirPath) return;
  try {
    if (!fs.existsSync(dirPath)) return;
    const entries = fs.readdirSync(dirPath, { withFileTypes: true });
    for (const entry of entries) {
      if (!entry.isDirectory()) continue;
      const skillFile = path.join(dirPath, entry.name, "SKILL.md");
      const parsed = readSkillCached(skillFile);
      if (!parsed || !parsed.body) continue;
      const key = parsed.name || entry.name;
      targetMap.set(key, { ...parsed, name: key, path: skillFile });
    }
  } catch {}
}

export function loadActiveSkillContext({
  queryText = "",
  customSkillsDir = "",
  bundledSkillsDir = BUNDLED_SKILLS_DIR,
  skillLearner = null
} = {}) {
  const byName = new Map();
  collectSkillsFromDir(bundledSkillsDir, byName);
  if (customSkillsDir && customSkillsDir !== bundledSkillsDir) {
    collectSkillsFromDir(customSkillsDir, byName);
  }

  const hay = String(queryText || "").toLowerCase();
  const active = [];
  for (const skill of byName.values()) {
    const matched = skill.alwaysActive ||
      (skill.triggers.length > 0 && skill.triggers.some((kw) => hay.includes(kw.toLowerCase())));
    if (matched) {
      active.push(`### Skill: ${skill.name}\n${skill.body}`);
    }
  }

  const matchedLearnedIds = [];
  if (skillLearner && typeof skillLearner.getRunnableSkills === "function") {
    const learned = skillLearner.getRunnableSkills();
    for (const item of learned) {
      const triggers = Array.isArray(item.triggers) ? item.triggers : [];
      const matched = triggers.length > 0 && triggers.some((kw) => hay.includes(String(kw).toLowerCase()));
      if (!matched) continue;
      const parsed = parseSkillMarkdown(item.markdown || "");
      if (!parsed.body) continue;
      matchedLearnedIds.push(item.id);
      const badge = item.status === "trial" ? "试用" : "常用";
      active.push(`### Learned Skill (${badge}): ${item.title || item.name}\n${parsed.body}`);
    }
  }

  return {
    text: active.join("\n\n"),
    matchedLearnedIds
  };
}

export function loadActiveSkillBlocks(options = {}) {
  return loadActiveSkillContext(options).text;
}
