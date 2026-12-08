import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { assertSafeSubpath, ensureDir, readJson, readText, writeJsonAtomic, writeTextAtomic } from "./storage.mjs";

const DEFAULT_WORKSPACE = "默认工作区";

export function workspaceSlug(name) {
  const hash = crypto.createHash("sha256").update(String(name || DEFAULT_WORKSPACE).trim().toLowerCase()).digest("hex").slice(0, 12);
  return `ws_${hash}`;
}

export function createSessionWorkspaceStore(dataDir) {
  const wsDir = ensureDir(path.join(dataDir, "workspaces"));
  const wsFile = path.join(wsDir, "workspaces.json");
  const sessDir = ensureDir(path.join(dataDir, "sessions"));
  const indexFile = path.join(sessDir, "index.json");

  function loadWorkspaces() {
    const raw = readJson(wsFile, null);
    const list = Array.isArray(raw?.workspaces) ? raw.workspaces : [];
    if (list.some((w) => w.name === DEFAULT_WORKSPACE)) return list;
    const def = {
      name: DEFAULT_WORKSPACE,
      slug: workspaceSlug(DEFAULT_WORKSPACE),
      useGlobalPersona: true,
      mentorPrompt: "",
      worldBook: "",
      description: "日常对话与默认任务房间",
      archived: false,
      createdByAi: false,
      updatedAt: Date.now()
    };
    const next = [def, ...list];
    writeJsonAtomic(wsFile, { workspaces: next });
    return next;
  }

  function saveWorkspaces(list) {
    writeJsonAtomic(wsFile, { workspaces: list });
    return list;
  }

  function findWorkspace(nameOrSlug) {
    const q = String(nameOrSlug || "").trim();
    const list = loadWorkspaces();
    return list.find((w) => w.name.toLowerCase() === q.toLowerCase() || w.slug === q) || null;
  }

  function getOrCreateWorkspace(name) {
    const clean = String(name || DEFAULT_WORKSPACE).trim() || DEFAULT_WORKSPACE;
    const existing = findWorkspace(clean);
    if (existing) return existing;
    return upsertWorkspace({ name: clean });
  }

  function upsertWorkspace(patch = {}) {
    const cleanName = String(patch.name || "").trim();
    if (!cleanName) throw Object.assign(new Error("workspace_name_required"), { status: 400 });
    const list = loadWorkspaces();
    const idx = list.findIndex((w) => w.name.toLowerCase() === cleanName.toLowerCase());
    const now = Date.now();
    const next = idx >= 0
      ? {
          ...list[idx],
          ...(patch.useGlobalPersona !== undefined ? { useGlobalPersona: Boolean(patch.useGlobalPersona) } : {}),
          ...(patch.mentorPrompt !== undefined ? { mentorPrompt: String(patch.mentorPrompt) } : {}),
          ...(patch.worldBook !== undefined ? { worldBook: String(patch.worldBook) } : {}),
          ...(patch.description !== undefined ? { description: String(patch.description).slice(0, 240) } : {}),
          ...(patch.archived !== undefined ? { archived: Boolean(patch.archived) } : {}),
          ...(patch.createdByAi !== undefined ? { createdByAi: Boolean(patch.createdByAi) } : {}),
          updatedAt: now
        }
      : {
          name: cleanName,
          slug: workspaceSlug(cleanName),
          useGlobalPersona: patch.useGlobalPersona !== undefined ? Boolean(patch.useGlobalPersona) : true,
          mentorPrompt: String(patch.mentorPrompt || ""),
          worldBook: String(patch.worldBook || ""),
          description: String(patch.description || "").slice(0, 240),
          archived: Boolean(patch.archived),
          createdByAi: Boolean(patch.createdByAi),
          updatedAt: now
        };
    if (idx >= 0) list[idx] = next;
    else list.push(next);
    saveWorkspaces(list);
    return next;
  }

  function deleteWorkspace(name) {
    const clean = String(name || "").trim();
    if (!clean || clean === DEFAULT_WORKSPACE) {
      throw Object.assign(new Error("cannot_delete_default_workspace"), { status: 400 });
    }
    const list = loadWorkspaces().filter((w) => w.name.toLowerCase() !== clean.toLowerCase());
    saveWorkspaces(list);
    const sessions = loadSessionIndex();
    let changed = false;
    for (const s of sessions) {
      if (s.workspace === clean) {
        s.workspace = DEFAULT_WORKSPACE;
        changed = true;
      }
    }
    if (changed) saveSessionIndex(sessions);
    return { ok: true };
  }

  function workspaceFilesRoot(name) {
    const ws = getOrCreateWorkspace(name);
    return ensureDir(path.join(wsDir, ws.slug, "files"));
  }

  function listWorkspaceFiles(name) {
    const root = workspaceFilesRoot(name);
    const out = [];
    function walk(dir, relPrefix = "") {
      for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
        const full = path.join(dir, entry.name);
        const rel = relPrefix ? `${relPrefix}/${entry.name}` : entry.name;
        if (entry.isDirectory()) walk(full, rel);
        else if (entry.isFile()) {
          const st = fs.statSync(full);
          out.push({ path: rel, size: st.size, updatedAt: st.mtimeMs });
        }
      }
    }
    walk(root);
    return out.sort((a, b) => a.path.localeCompare(b.path));
  }

  function readWorkspaceFile(name, relPath) {
    const root = workspaceFilesRoot(name);
    const full = assertSafeSubpath(root, relPath);
    if (!fs.existsSync(full) || !fs.statSync(full).isFile()) {
      throw Object.assign(new Error("file_not_found"), { status: 404 });
    }
    return { path: relPath, content: readText(full, "") };
  }

  function writeWorkspaceFile(name, relPath, content, { append = false } = {}) {
    const root = workspaceFilesRoot(name);
    const full = assertSafeSubpath(root, relPath);
    const nextText = append ? `${readText(full, "")}${String(content ?? "")}` : String(content ?? "");
    writeTextAtomic(full, nextText);
    return { path: relPath, size: Buffer.byteLength(nextText, "utf8") };
  }

  function deleteWorkspaceFile(name, relPath) {
    const root = workspaceFilesRoot(name);
    const full = assertSafeSubpath(root, relPath);
    if (!fs.existsSync(full)) return { ok: false };
    fs.unlinkSync(full);
    return { ok: true };
  }

  // ---- Sessions ----

  function sessionFile(id) {
    const clean = String(id || "").replace(/[^A-Za-z0-9_.-]/g, "");
    if (!clean) throw Object.assign(new Error("invalid_session_id"), { status: 400 });
    return path.join(sessDir, `${clean}.json`);
  }

  function readIndexState() {
    const raw = readJson(indexFile, null);
    return {
      activeSessionId: typeof raw?.activeSessionId === "string" ? raw.activeSessionId : "",
      sessions: Array.isArray(raw?.sessions) ? raw.sessions : []
    };
  }

  function saveIndexState({ activeSessionId = "", sessions = [] } = {}) {
    writeJsonAtomic(indexFile, {
      activeSessionId: String(activeSessionId || ""),
      sessions
    });
  }

  function loadSessionIndex() {
    return readIndexState().sessions;
  }

  function saveSessionIndex(list, activeOverride = undefined) {
    const cur = readIndexState();
    saveIndexState({
      activeSessionId: activeOverride !== undefined ? activeOverride : cur.activeSessionId,
      sessions: list
    });
  }

  function ensureDefaultSession() {
    const state = readIndexState();
    if (state.sessions.length > 0) return state.sessions;
    const created = createSession({ title: "日常对话", workspace: DEFAULT_WORKSPACE, activate: true });
    return [summarizeMeta(created)];
  }

  function getActiveSessionId() {
    const list = ensureDefaultSession();
    const state = readIndexState();
    if (state.activeSessionId && list.some((s) => s.id === state.activeSessionId)) {
      return state.activeSessionId;
    }
    const fallback = (list.find((s) => !s.archivedAt) || list[0])?.id || "";
    if (fallback) {
      saveIndexState({ activeSessionId: fallback, sessions: list });
    }
    return fallback;
  }

  function setActiveSessionId(id) {
    const target = getSession(id);
    const list = loadSessionIndex();
    saveIndexState({ activeSessionId: target.id, sessions: list });
    return target.id;
  }

  function summarizeMeta(s) {
    return {
      id: s.id,
      title: s.title,
      workspace: s.workspace,
      createdAt: s.createdAt,
      updatedAt: s.updatedAt,
      archivedAt: s.archivedAt || null,
      memoryMode: s.memoryMode || "all",
      selectedMemoryIds: s.selectedMemoryIds || [],
      totalTurns: s.totalTurns || 0,
      messageCount: Array.isArray(s.messages) ? s.messages.length : (s.messageCount || 0)
    };
  }

  function listSessions({ workspace = null, includeArchived = false } = {}) {
    const list = ensureDefaultSession();
    return list
      .filter((s) => includeArchived || !s.archivedAt)
      .filter((s) => !workspace || workspace === "*" || s.workspace === workspace)
      .sort((a, b) => (b.updatedAt || 0) - (a.updatedAt || 0));
  }

  function createSession({
    id = `sess_${crypto.randomUUID().slice(0, 12)}`,
    title = "新对话",
    workspace = DEFAULT_WORKSPACE,
    memoryMode = "all",
    selectedMemoryIds = [],
    messages = [],
    rollingSummary = "",
    createdAt = Date.now(),
    updatedAt = Date.now(),
    archivedAt = null,
    activate = false
  } = {}) {
    getOrCreateWorkspace(workspace);
    const session = {
      id: String(id).replace(/[^A-Za-z0-9_.-]/g, "") || `sess_${crypto.randomUUID().slice(0, 12)}`,
      title: String(title || "新对话").trim().slice(0, 120) || "新对话",
      workspace: String(workspace || DEFAULT_WORKSPACE).trim() || DEFAULT_WORKSPACE,
      memoryMode: ["selected", "none"].includes(memoryMode) ? memoryMode : "all",
      selectedMemoryIds: Array.isArray(selectedMemoryIds) ? selectedMemoryIds.map(String) : [],
      rollingSummary: String(rollingSummary || ""),
      compactedCount: 0,
      totalTurns: messages.filter((m) => m.role === "assistant").length,
      messages: Array.isArray(messages) ? messages : [],
      createdAt,
      updatedAt,
      archivedAt
    };
    writeJsonAtomic(sessionFile(session.id), session);
    const prev = readIndexState();
    const idx = prev.sessions.filter((s) => s.id !== session.id);
    idx.unshift(summarizeMeta(session));
    const keepCurrent = prev.activeSessionId && idx.some((s) => s.id === prev.activeSessionId);
    const nextActiveId = (activate || !keepCurrent) ? session.id : prev.activeSessionId;
    saveIndexState({ activeSessionId: nextActiveId, sessions: idx });
    return session;
  }

  function getSession(id) {
    const doc = readJson(sessionFile(id), null);
    if (!doc) throw Object.assign(new Error(`session_not_found: ${id}`), { status: 404 });
    return doc;
  }

  function saveSession(session) {
    writeJsonAtomic(sessionFile(session.id), session);
    const prev = readIndexState();
    const idx = [...prev.sessions];
    const meta = summarizeMeta(session);
    const pos = idx.findIndex((s) => s.id === session.id);
    if (pos >= 0) idx[pos] = meta;
    else idx.unshift(meta);
    saveIndexState({ activeSessionId: prev.activeSessionId, sessions: idx });
    return session;
  }

  function updateSession(id, patch = {}) {
    const s = getSession(id);
    if (patch.title !== undefined) s.title = String(patch.title).trim().slice(0, 120) || s.title;
    if (patch.workspace !== undefined) {
      getOrCreateWorkspace(patch.workspace);
      s.workspace = String(patch.workspace).trim() || DEFAULT_WORKSPACE;
    }
    if (patch.archived !== undefined) s.archivedAt = patch.archived ? Date.now() : null;
    if (patch.memoryMode !== undefined && ["all", "selected", "none"].includes(patch.memoryMode)) {
      s.memoryMode = patch.memoryMode;
    }
    if (Array.isArray(patch.selectedMemoryIds)) {
      s.selectedMemoryIds = patch.selectedMemoryIds.map(String);
    }
    s.updatedAt = Date.now();
    return saveSession(s);
  }

  function deleteSession(id) {
    const prev = readIndexState();
    const list = prev.sessions.filter((s) => s.id !== id);
    const nextActiveId = prev.activeSessionId === id || !list.some((s) => s.id === prev.activeSessionId)
      ? ((list.find((s) => !s.archivedAt) || list[0])?.id || "")
      : prev.activeSessionId;
    saveIndexState({ activeSessionId: nextActiveId, sessions: list });
    try {
      const f = sessionFile(id);
      if (fs.existsSync(f)) fs.unlinkSync(f);
    } catch {}
    return { ok: true, activeSessionId: nextActiveId };
  }

  function appendMessage(id, msg) {
    const s = getSession(id);
    const entry = {
      id: msg.id || `msg_${crypto.randomUUID().slice(0, 12)}`,
      runId: msg.runId || null,
      role: msg.role || "user",
      content: String(msg.content || ""),
      thinking: msg.thinking || "",
      toolCalls: Array.isArray(msg.toolCalls) ? msg.toolCalls : [],
      source: msg.source || "app",
      status: msg.status || "done",
      createdAt: msg.createdAt || Date.now()
    };
    s.messages.push(entry);
    if (entry.role === "assistant" && entry.status === "done") {
      s.totalTurns = (s.totalTurns || 0) + 1;
    }
    s.updatedAt = Date.now();
    saveSession(s);
    return entry;
  }

  function upsertStreamingMessage(id, msg) {
    const s = getSession(id);
    const idx = s.messages.findIndex((m) => m.id === msg.id);
    const prev = idx >= 0 ? s.messages[idx] : null;
    const entry = {
      id: msg.id,
      runId: msg.runId || prev?.runId || null,
      role: msg.role || "assistant",
      content: String(msg.content ?? prev?.content ?? ""),
      thinking: String(msg.thinking ?? prev?.thinking ?? ""),
      toolCalls: Array.isArray(msg.toolCalls) ? msg.toolCalls : (prev?.toolCalls || []),
      source: msg.source || prev?.source || "app",
      status: msg.status || "streaming",
      createdAt: prev?.createdAt || msg.createdAt || Date.now(),
      updatedAt: Date.now()
    };
    if (idx >= 0) {
      if (prev?.status !== "done" && entry.status === "done" && entry.role === "assistant") {
        s.totalTurns = (s.totalTurns || 0) + 1;
      }
      s.messages[idx] = entry;
    } else {
      if (entry.status === "done" && entry.role === "assistant") {
        s.totalTurns = (s.totalTurns || 0) + 1;
      }
      s.messages.push(entry);
    }
    s.updatedAt = Date.now();
    saveSession(s);
    return entry;
  }

  function appendCompactionSummary(id, summaryText, compactedCount) {
    const s = getSession(id);
    s.rollingSummary = String(summaryText || "").trim();
    s.compactedCount = (s.compactedCount || 0) + Math.max(0, Number(compactedCount) || 0);
    if (s.messages.length > 14) {
      s.messages = s.messages.slice(-14);
    }
    s.updatedAt = Date.now();
    return saveSession(s);
  }

  function buildWorkspaceSummary(activeWorkspaceName) {
    const list = loadWorkspaces().filter((w) => !w.archived);
    const active = findWorkspace(activeWorkspaceName) || list[0];
    const files = active ? listWorkspaceFiles(active.name).slice(0, 12) : [];
    const lines = [];
    lines.push(`当前所在房间「${active?.name || DEFAULT_WORKSPACE}」${active?.description ? `（招牌：${active.description}）` : ""}。`);
    if (list.length > 1) {
      lines.push(`其余可用工作区：${list.map((w) => w.name).join("、")}。`);
    }
    if (files.length > 0) {
      lines.push(`当前房间文件：${files.map((f) => f.path).join("、")}。`);
    }
    return lines.join("\n");
  }

  return {
    DEFAULT_WORKSPACE,
    loadWorkspaces,
    findWorkspace,
    getOrCreateWorkspace,
    upsertWorkspace,
    deleteWorkspace,
    listWorkspaceFiles,
    readWorkspaceFile,
    writeWorkspaceFile,
    deleteWorkspaceFile,
    listSessions,
    getActiveSessionId,
    setActiveSessionId,
    createSession,
    getSession,
    updateSession,
    deleteSession,
    appendMessage,
    upsertStreamingMessage,
    appendCompactionSummary,
    buildWorkspaceSummary
  };
}
