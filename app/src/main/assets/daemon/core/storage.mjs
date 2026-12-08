import fs from "node:fs";
import path from "node:path";

export function ensureDir(dir) {
  fs.mkdirSync(dir, { recursive: true });
  return dir;
}

export function readJson(filePath, fallback = null) {
  try {
    if (!fs.existsSync(filePath)) return fallback;
    const raw = fs.readFileSync(filePath, "utf8");
    if (!raw.trim()) return fallback;
    return JSON.parse(raw);
  } catch {
    return fallback;
  }
}

export function writeJsonAtomic(filePath, data) {
  ensureDir(path.dirname(filePath));
  const tmp = `${filePath}.tmp.${process.pid}.${Math.random().toString(36).slice(2, 8)}`;
  const text = JSON.stringify(data, null, 2);
  fs.writeFileSync(tmp, text, "utf8");
  fs.renameSync(tmp, filePath);
  return data;
}

export function readText(filePath, fallback = "") {
  try {
    if (!fs.existsSync(filePath)) return fallback;
    return fs.readFileSync(filePath, "utf8");
  } catch {
    return fallback;
  }
}

export function writeTextAtomic(filePath, text) {
  ensureDir(path.dirname(filePath));
  const tmp = `${filePath}.tmp.${process.pid}.${Math.random().toString(36).slice(2, 8)}`;
  fs.writeFileSync(tmp, String(text ?? ""), "utf8");
  fs.renameSync(tmp, filePath);
}

export function tailLogFile(logsDir, prefix = "daemon-", maxLines = 10) {
  try {
    if (!logsDir || !fs.existsSync(logsDir)) return [];
    const files = fs.readdirSync(logsDir)
      .filter((name) => name.startsWith(prefix) && name.endsWith(".log"))
      .map((name) => {
        const full = path.join(logsDir, name);
        const st = fs.statSync(full);
        return { name, full, mtimeMs: st.mtimeMs || 0 };
      })
      .sort((a, b) => b.mtimeMs - a.mtimeMs);
    if (files.length === 0) return [];
    const lines = fs.readFileSync(files[0].full, "utf8")
      .split(/\r?\n/)
      .map((l) => l.trim())
      .filter(Boolean);
    return lines.slice(-Math.max(1, Math.min(50, maxLines)));
  } catch {
    return [];
  }
}

/**
 * Ensures `relPath` resolves strictly inside `baseDir`, blocking traversal (`..`),
 * null bytes, absolute paths, and symlink escapes.
 */
export function assertSafeSubpath(baseDir, relPath, { allowRoot = false } = {}) {
  if (typeof relPath !== "string" || relPath.includes("\u0000")) {
    throw Object.assign(new Error("invalid_path"), { status: 400 });
  }
  const normalizedInput = relPath.replace(/\\/g, "/").trim();
  if (!normalizedInput) {
    if (allowRoot) {
      ensureDir(baseDir);
      return fs.realpathSync(path.resolve(baseDir));
    }
    throw Object.assign(new Error("empty_path"), { status: 400 });
  }
  if (normalizedInput.startsWith("/") || /^[A-Za-z]:/.test(normalizedInput)) {
    throw Object.assign(new Error("absolute_path_forbidden"), { status: 403 });
  }

  const rootResolved = path.resolve(baseDir);
  ensureDir(rootResolved);
  const realBase = fs.realpathSync(rootResolved);
  const target = path.resolve(realBase, normalizedInput);

  if (target === realBase) {
    if (!allowRoot) throw Object.assign(new Error("path_must_name_child"), { status: 400 });
    return realBase;
  }
  if (!target.startsWith(realBase + path.sep)) {
    throw Object.assign(new Error("path_escape_forbidden"), { status: 403 });
  }

  let probe = target;
  while (!fs.existsSync(probe)) {
    const parent = path.dirname(probe);
    if (parent === probe) break;
    probe = parent;
  }
  if (fs.existsSync(probe)) {
    const realAncestor = fs.realpathSync(probe);
    if (realAncestor !== realBase && !realAncestor.startsWith(realBase + path.sep)) {
      throw Object.assign(new Error("symlink_escape_forbidden"), { status: 403 });
    }
  }
  return target;
}
