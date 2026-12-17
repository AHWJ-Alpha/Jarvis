import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import test from "node:test";

test("Web console provides responsive phone-landscape CSS, safe insets, and drawer toggle", () => {
  const css = fs.readFileSync(path.resolve("app/src/main/assets/daemon/web/app.css"), "utf8");
  const appMjs = fs.readFileSync(path.resolve("app/src/main/assets/daemon/web/src/app.mjs"), "utf8");
  const chatView = fs.readFileSync(path.resolve("app/src/main/assets/daemon/web/src/views/ChatView.mjs"), "utf8");

  assert.ok(css.includes("--safe-left"));
  assert.ok(css.includes("--safe-right"));
  assert.ok(css.includes("var(--safe-top) var(--safe-right) var(--safe-bottom) var(--safe-left)"));
  assert.ok(css.includes("@media (min-width: 640px) and (orientation: landscape)"));
  assert.ok(css.includes("@media (orientation: landscape) and (max-height: 540px)"));
  assert.ok(css.includes(".session-toggle-btn"));
  assert.ok(css.includes("width: 72px"));

  assert.ok(appMjs.includes("--safe-left"));
  assert.ok(appMjs.includes("--safe-right"));
  assert.ok(chatView.includes("session-toggle-btn"));
});
