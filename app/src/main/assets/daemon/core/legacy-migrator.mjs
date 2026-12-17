import fs from "node:fs";
import path from "node:path";
import { readJson, writeJsonAtomic } from "./storage.mjs";

const EFFORTS = ["off", "minimal", "low", "medium", "high", "max"];

function normalizeEffort(raw) {
  const s = String(raw || "off").trim().toLowerCase();
  return EFFORTS.includes(s) ? s : "off";
}

function inferAddressingRules(mentorPrompt) {
  const text = String(mentorPrompt || "");
  if (!text) return [];
  const rules = [];
  if (text.includes("主人")) rules.push("主人");
  return rules;
}

export function runLegacyMigration({
  dataDir,
  legacyRootDir,
  authStore,
  settingsStore,
  personaEngine,
  memoryEngine,
  sessionWorkspace
}) {
  if (!legacyRootDir) return { migrated: false, reason: "no_legacy_dir" };
  const metaFile = path.join(dataDir, "migration_meta.json");
  const meta = readJson(metaFile, null);
  if (meta && Number(meta.version) >= 1) {
    return { migrated: false, alreadyMigrated: true, meta };
  }

  const backupDir = `${dataDir}.migbak.${process.pid}`;
  let createdBackup = false;
  try {
    if (fs.existsSync(dataDir)) {
      fs.cpSync(dataDir, backupDir, { recursive: true });
      createdBackup = true;
    }

    const stats = {
      settings: false,
      persona: false,
      workspaces: 0,
      sessions: 0,
      memories: 0
    };

    const configSnap = readJson(path.join(legacyRootDir, "config", "legacy-config-snapshot.json"), null);
    if (configSnap && typeof configSnap === "object") {
      settingsStore.updateSettings({
        modelBaseUrl: configSnap.modelBaseUrl || "",
        modelName: configSnap.modelName || "",
        modelChain: configSnap.modelChain || "",
        deepThinkingEnabled: Boolean(configSnap.deepThinkingEnabled),
        reasoningEffort: normalizeEffort(configSnap.reasoningEffort),
        deepThinkingModel: configSnap.deepThinkingModel || "",
        visionBaseUrl: configSnap.visionBaseUrl || "",
        visionModel: configSnap.visionModel || "",
        floatingEnabled: Boolean(configSnap.floatingAssistantEnabled),
        remoteAccessEnabled: Boolean(configSnap.remoteAccessEnabled),
        remoteDeviceControl: Boolean(configSnap.remoteDeviceControl),
        rootMode: Number.isFinite(Number(configSnap.rootMode)) ? Number(configSnap.rootMode) : 1,
        modelApiKey: configSnap.modelApiKey || "",
        visionApiKey: configSnap.visionApiKey || ""
      });
      stats.settings = true;

      const mentorPrompt = String(configSnap.mentorPrompt || "").trim();
      const worldBook = String(configSnap.worldBook || "").trim();
      if (mentorPrompt) {
        personaEngine.evolveCore({
          corePrompt: mentorPrompt,
          addressingRules: inferAddressingRules(mentorPrompt),
          reason: "legacy_migration",
          source: "migration"
        });
        stats.persona = true;
      }
      if (worldBook) {
        personaEngine.setWorldBook(worldBook);
      }
    }

    const legacyPrompts = readJson(path.join(legacyRootDir, "persona-prompts.json"), null);
    if (legacyPrompts && typeof legacyPrompts === "object") {
      personaEngine.updatePolicy(legacyPrompts);
    }

    const legacyWs = readJson(path.join(legacyRootDir, "workspaces.json"), null);
    const wsArray = Array.isArray(legacyWs?.workspaces) ? legacyWs.workspaces : [];
    for (const w of wsArray) {
      if (!w?.name) continue;
      sessionWorkspace.upsertWorkspace({
        name: w.name,
        useGlobalPersona: w.useGlobalPersona !== false,
        mentorPrompt: w.mentorPrompt || "",
        worldBook: w.worldBook || "",
        description: w.description || "",
        archived: Boolean(w.archived),
        createdByAi: Boolean(w.createdByAi)
      });
      stats.workspaces += 1;
    }

    const legacyConvs = readJson(path.join(legacyRootDir, "conversations.json"), null);
    const convList = Array.isArray(legacyConvs)
      ? legacyConvs
      : (Array.isArray(legacyConvs?.sessions)
        ? legacyConvs.sessions
        : (Array.isArray(legacyConvs?.conversations) ? legacyConvs.conversations : []));
    for (const c of convList) {
      if (!c?.id) continue;
      const msgs = Array.isArray(c.messages)
        ? c.messages.map((m) => ({
            id: m.id,
            role: m.role === "assistant" ? "assistant" : "user",
            content: String(m.content || ""),
            createdAt: Number(m.createdAt) || Date.now(),
            status: "done"
          })).filter((m) => m.content)
        : [];
      sessionWorkspace.createSession({
        id: c.id,
        title: c.title || "新对话",
        workspace: c.workspace || sessionWorkspace.DEFAULT_WORKSPACE,
        memoryMode: c.memoryMode || "all",
        selectedMemoryIds: c.selectedMemoryIds || [],
        messages: msgs,
        createdAt: Number(c.createdAt) || Date.now(),
        updatedAt: Number(c.updatedAt) || Date.now(),
        archivedAt: Number(c.archivedAt) > 0 ? Number(c.archivedAt) : null
      });
      stats.sessions += 1;
    }

    const legacyMem = readJson(path.join(legacyRootDir, "companion-memory.json"), null);
    const cards = Array.isArray(legacyMem?.memories)
      ? legacyMem.memories
      : (Array.isArray(legacyMem?.cards) ? legacyMem.cards : (Array.isArray(legacyMem) ? legacyMem : []));
    for (const card of cards) {
      if (!card?.content) continue;
      memoryEngine.remember({
        id: card.id || null,
        content: card.content,
        type: card.category || "fact",
        workspace: card.workspace || "*",
        keywords: card.keywords || [],
        importance: Number(card.importance) || 3,
        source: "legacy_migration",
        nowMs: Number(card.updatedAt) || Date.now()
      });
      stats.memories += 1;
    }

    const resultMeta = {
      version: 1,
      migratedAt: Date.now(),
      stats
    };
    writeJsonAtomic(metaFile, resultMeta);
    if (createdBackup) fs.rmSync(backupDir, { recursive: true, force: true });
    return { migrated: true, meta: resultMeta };
  } catch (err) {
    // Rollback clean on failure so partial state never prevents clean retry.
    if (createdBackup && fs.existsSync(backupDir)) {
      try {
        fs.rmSync(dataDir, { recursive: true, force: true });
        fs.cpSync(backupDir, dataDir, { recursive: true });
        fs.rmSync(backupDir, { recursive: true, force: true });
      } catch {}
    }
    return { migrated: false, error: err?.message || "migration_failed" };
  }
}

/**
 * Incrementally imports any newer entries from legacy Kotlin JSON files into Daemon's
 * unified stores without overwriting existing Daemon edits or creating duplicates.
 */
export function syncLegacyAdditions({ dataDir, legacyRootDir, memoryEngine, sessionWorkspace }) {
  if (!legacyRootDir) return { synced: false, reason: "no_legacy_dir" };
  const syncMetaFile = path.join(dataDir, "legacy_sync_meta.json");
  const prevSync = readJson(syncMetaFile, {});
  const memFile = path.join(legacyRootDir, "companion-memory.json");
  const wsFile = path.join(legacyRootDir, "workspaces.json");

  let memMtime = 0;
  let wsMtime = 0;
  try {
    if (fs.existsSync(memFile)) memMtime = fs.statSync(memFile).mtimeMs;
  } catch {}
  try {
    if (fs.existsSync(wsFile)) wsMtime = fs.statSync(wsFile).mtimeMs;
  } catch {}

  let addedMemories = 0;
  let addedWorkspaces = 0;

  if (wsMtime > Number(prevSync.wsMtime || 0)) {
    const legacyWs = readJson(wsFile, null);
    const wsArray = Array.isArray(legacyWs?.workspaces) ? legacyWs.workspaces : [];
    for (const w of wsArray) {
      if (!w?.name || sessionWorkspace.findWorkspace(w.name)) continue;
      sessionWorkspace.upsertWorkspace({
        name: w.name,
        useGlobalPersona: w.useGlobalPersona !== false,
        mentorPrompt: w.mentorPrompt || "",
        worldBook: w.worldBook || "",
        description: w.description || "",
        archived: Boolean(w.archived),
        createdByAi: Boolean(w.createdByAi)
      });
      addedWorkspaces += 1;
    }
  }

  if (memMtime > Number(prevSync.memMtime || 0)) {
    const legacyMem = readJson(memFile, null);
    const cards = Array.isArray(legacyMem?.memories)
      ? legacyMem.memories
      : (Array.isArray(legacyMem?.cards) ? legacyMem.cards : (Array.isArray(legacyMem) ? legacyMem : []));
    const existing = memoryEngine.list({ workspace: "*", includeSuperseded: true, limit: 500 });
    const existingIds = new Set(existing.map((c) => c.id));
    const existingKeys = new Set(
      existing.map((c) => `${c.workspace}::${c.type}::${String(c.content || "").trim().toLowerCase()}`)
    );
    for (const card of cards) {
      const content = String(card?.content || "").trim();
      if (!content) continue;
      const ws = String(card.workspace || "*").trim() || "*";
      const type = String(card.category || card.type || "fact").trim().toLowerCase();
      const dedupKey = `${ws}::${type}::${content.toLowerCase()}`;
      if ((card.id && existingIds.has(card.id)) || existingKeys.has(dedupKey)) continue;
      const saved = memoryEngine.remember({
        id: card.id || null,
        content,
        type,
        workspace: ws,
        keywords: card.keywords || [],
        importance: Number(card.importance) || 3,
        source: "legacy_sync",
        nowMs: Number(card.updatedAt) || Date.now()
      });
      existingIds.add(saved.id);
      existingKeys.add(dedupKey);
      addedMemories += 1;
    }
  }

  if (memMtime > Number(prevSync.memMtime || 0) || wsMtime > Number(prevSync.wsMtime || 0)) {
    writeJsonAtomic(syncMetaFile, { memMtime, wsMtime, syncedAt: Date.now() });
  }
  return { synced: true, addedMemories, addedWorkspaces };
}
