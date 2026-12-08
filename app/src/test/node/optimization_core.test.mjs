import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { createScheduler, MIN_REPEAT_MS } from "../../main/assets/daemon/core/scheduler.mjs";
import { mergeNodeOptions } from "../../main/assets/openclaw/overrides/android-compat.mjs";

test("Scheduler sleeps to dueAt without polling idle timer and enforces 60s repeatMs floor", async (t) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "jarvis-opt-sch-"));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const fired = [];
  const sch = createScheduler(dir);
  sch.startTimer((task) => fired.push(task.id));
  t.after(() => sch.stopTimer());

  // No pending tasks -> zero active timers (zero wakeups!)
  assert.equal(sch.hasActiveTimer(), false);

  // repeatMs < 60s gets clamped up to 60s
  const repeated = await sch.scheduleTask({
    id: "rep1",
    title: "高频测试任务",
    instruction: "noop",
    dueAt: Date.now() + 300_000,
    repeatMs: 5_000
  });
  assert.equal(repeated.repeatMs, MIN_REPEAT_MS);
  assert.equal(sch.hasActiveTimer(), true);
  await sch.cancelTask("rep1");
  assert.equal(sch.hasActiveTimer(), false);

  // One-shot near-future task wakes directly at dueAt
  await sch.scheduleTask({
    id: "due_now",
    title: "精准定时测试",
    instruction: "ping",
    dueAt: Date.now() + 90
  });
  assert.equal(sch.hasActiveTimer(), true);
  await new Promise((r) => setTimeout(r, 250));
  assert.deepEqual(fired, ["due_now"]);
  assert.equal(sch.hasActiveTimer(), false);
});

test("mergeNodeOptions preserves heap limits while ensuring --import compat script", () => {
  const merged = mergeNodeOptions(
    "--max-old-space-size=192 --max-semi-space-size=8 --import=/old/android-compat.mjs",
    "/data/user/0/com.jarvis.app/files/jarvis/runtime/android-compat.mjs"
  );
  assert.ok(merged.includes("--max-old-space-size=192"));
  assert.ok(merged.includes("--max-semi-space-size=8"));
  assert.ok(merged.includes("--import=/data/user/0/com.jarvis.app/files/jarvis/runtime/android-compat.mjs"));
  assert.equal(merged.match(/--import=/g)?.length, 1);

  const emptyMerged = mergeNodeOptions("", "/tmp/compat.mjs");
  assert.equal(emptyMerged, "--import=/tmp/compat.mjs");
});
