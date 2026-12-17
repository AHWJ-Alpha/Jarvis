import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import test from "node:test";

const WEB_DIR = path.resolve("app/src/main/assets/daemon/web");

test("App shell uses clean 3-tab navigation and dynamic --tab-count dock pill", () => {
  const appMjs = fs.readFileSync(path.join(WEB_DIR, "src/app.mjs"), "utf8");
  const css = fs.readFileSync(path.join(WEB_DIR, "app.css"), "utf8");

  assert.ok(appMjs.includes('{ id: "chat", label: "对话" }'));
  assert.ok(appMjs.includes('{ id: "persona", label: "伴侣" }'));
  assert.ok(appMjs.includes('{ id: "system", label: "设置" }'));
  assert.ok(!appMjs.includes('{ id: "workspaces"'));
  assert.ok(!appMjs.includes('{ id: "memory"'));
  assert.ok(appMjs.includes("--tab-count:${TABS.length}"));

  assert.ok(css.includes("var(--tab-count"));
  assert.ok(!css.includes("calc((100% - 10px) / 5)"));
});

test("WorkspaceView and MemoryView are strictly read-only viewers", () => {
  const wsView = fs.readFileSync(path.join(WEB_DIR, "src/views/WorkspaceView.mjs"), "utf8");
  const memView = fs.readFileSync(path.join(WEB_DIR, "src/views/MemoryView.mjs"), "utf8");

  for (const forbidden of ['method: "POST"', 'method: "PUT"', 'method: "PATCH"', 'method: "DELETE"', "onCreateWorkspace", "onSaveFile", "onDeleteWorkspace"]) {
    assert.ok(!wsView.includes(forbidden), `WorkspaceView must not contain ${forbidden}`);
  }
  assert.ok(wsView.includes("只读查看"));

  for (const forbidden of ['method: "POST"', 'method: "PUT"', 'method: "PATCH"', 'method: "DELETE"', "onAdd", "onRestore", "onDelete", "includeSuperseded"]) {
    assert.ok(!memView.includes(forbidden), `MemoryView must not contain ${forbidden}`);
  }
  assert.ok(memView.includes("只读查看"));
});

test("PersonaView embeds read-only viewers and hides manual decay/checkpoint writeback controls", () => {
  const personaView = fs.readFileSync(path.join(WEB_DIR, "src/views/PersonaView.mjs"), "utf8");

  assert.ok(personaView.includes('import { MemoryView } from "./MemoryView.mjs"'));
  assert.ok(personaView.includes('import { WorkspaceView } from "./WorkspaceView.mjs"'));
  assert.ok(personaView.includes("心情状态"));
  assert.ok(personaView.includes("记忆本"));
  assert.ok(personaView.includes("她的空间"));

  for (const forbidden of ["onSaveFocus", "onCreateCheckpoint", "onRestoreCheckpoint", "/api/persona/checkpoints", "/api/state"]) {
    assert.ok(!personaView.includes(forbidden), `PersonaView must not contain ${forbidden}`);
  }
});

test("ChatView hides manual workspace switching and compaction while keeping drawer toggle", () => {
  const chatView = fs.readFileSync(path.join(WEB_DIR, "src/views/ChatView.mjs"), "utf8");

  assert.ok(chatView.includes("session-toggle-btn"));
  for (const forbidden of ["onMoveWorkspace", "wsFilter", "compactSessionNow"]) {
    assert.ok(!chatView.includes(forbidden), `ChatView must not contain ${forbidden}`);
  }
});
