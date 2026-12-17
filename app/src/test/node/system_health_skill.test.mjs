import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

import { loadActiveSkillBlocks } from "../../main/assets/daemon/core/skill-loader.mjs";
import { createStateEngine } from "../../main/assets/daemon/core/state-engine.mjs";
import { HARDWARE_TOOL_MAP, createBridgeClient } from "../../main/assets/daemon/core/bridge-client.mjs";

function mkTempDir(prefix) {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

test("system-health-care skill is always active and openclaw mirror matches", () => {
  const loaded = loadActiveSkillBlocks({ queryText: "今天晚饭吃啥呀" });
  assert.ok(loaded.includes("### Skill: system-health-care"));
  assert.ok(loaded.includes("jarvis_system_health"));
  assert.ok(loaded.includes("diagnose"));
  assert.ok(loaded.includes("kill_pid"));
  assert.ok(loaded.includes("optimize_auto"));
  assert.ok(loaded.includes("OOM"));

  const openclawSkill = fs.readFileSync(
    path.resolve("app/src/main/assets/openclaw/overrides/skills/system-health-care/SKILL.md"),
    "utf8"
  );
  assert.ok(openclawSkill.includes("name: system-health-care"));
  assert.ok(openclawSkill.includes("always-active: true"));
  assert.ok(openclawSkill.includes("kill_pid"));
});

test("bridge-client exposes jarvis_system_health mapped to system.health", () => {
  assert.equal(HARDWARE_TOOL_MAP.jarvis_system_health?.capability, "system.health");
  const client = createBridgeClient({ bridgeUrl: "http://127.0.0.1:18791", bridgeToken: "test" });
  const defs = client.getToolDefinitions();
  const healthDef = defs.find((d) => d.function?.name === "jarvis_system_health");
  assert.ok(healthDef);
  assert.ok(healthDef.function.description.includes("diagnose"));
  assert.ok(healthDef.function.description.includes("kill_pid"));
  assert.ok(healthDef.function.description.includes("optimize_auto"));
  const names = new Set(defs.map((d) => d.function?.name));
  assert.ok(names.has("jarvis_device_info"));
});

test("stateEngine tracks RAM/CPU health vitals and injects overload warning only when strained/danger", (t) => {
  const dir = mkTempDir("jarvis-health-state-");
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const engine = createStateEngine(dir);
  engine.recordDeviceEvent({
    event: "test_healthy",
    batteryPercent: 85,
    charging: false,
    batteryTemperatureC: 33.2,
    thermalStatus: "normal",
    ramTotalMb: 7594,
    ramAvailableMb: 2800,
    ramUsedPercent: 63,
    lowMemory: false,
    memoryPressure: "normal",
    cpuCores: 8,
    cpuUsagePercent: 22,
    cpuPressure: "normal",
    healthLevel: "healthy"
  });

  const healthyPrompt = engine.renderNaturalPrompt();
  assert.ok(healthyPrompt.includes("内存 63%"));
  assert.ok(healthyPrompt.includes("CPU 占用 22%"));
  assert.ok(!healthyPrompt.includes("【身体负荷警报】"));

  engine.recordDeviceEvent({
    event: "test_overload",
    batteryPercent: 52,
    batteryTemperatureC: 43.1,
    thermalStatus: "hot",
    ramTotalMb: 7594,
    ramAvailableMb: 450,
    ramUsedPercent: 94,
    lowMemory: true,
    memoryPressure: "critical",
    cpuCores: 8,
    cpuUsagePercent: 91,
    cpuPressure: "critical",
    healthLevel: "critical"
  });

  const snap = engine.getSnapshot();
  assert.equal(snap.worldFacts.ramUsedPercent, 94);
  assert.equal(snap.worldFacts.cpuUsagePercent, 91);
  assert.equal(snap.worldFacts.healthLevel, "critical");

  const dangerPrompt = engine.renderNaturalPrompt();
  assert.ok(dangerPrompt.includes("【身体负荷警报】"));
  assert.ok(dangerPrompt.includes("jarvis_system_health"));
});
