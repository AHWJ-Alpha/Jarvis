import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { createSkillLearner, sanitizeSkillText, SKILL_STATUS } from "../../main/assets/daemon/core/skill-learner.mjs";
import { loadActiveSkillContext } from "../../main/assets/daemon/core/skill-loader.mjs";
import { createDaemonServer } from "../../main/assets/daemon/core/server.mjs";

test("sanitizeSkillText redacts phone numbers, QQ/numeric IDs, emails, and API keys", () => {
  const raw = "给QQ 3555623299 发消息，手机号 13812345678，邮箱 test@example.com，key sk-1234567890abcdef1234";
  const cleaned = sanitizeSkillText(raw);
  assert.ok(!cleaned.includes("3555623299"));
  assert.ok(!cleaned.includes("13812345678"));
  assert.ok(!cleaned.includes("test@example.com"));
  assert.ok(!cleaned.includes("sk-1234567890abcdef1234"));
  assert.ok(cleaned.includes("<目标账号或数字>"));
  assert.ok(cleaned.includes("<手机号>"));
  assert.ok(cleaned.includes("<邮箱>"));
  assert.ok(cleaned.includes("<凭证>"));
});

test("skillLearner drafts 5-section skill as pending, deduplicates, enforces lifecycle and infra attribution boundary", () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "jarvis-skill-learner-"));
  const ocDir = path.join(tmpDir, "openclaw_skills");
  try {
    const learner = createSkillLearner(tmpDir, { openclawSkillsDir: ocDir });
    const trace = [
      { name: "jarvis_app_launch", ok: true, summary: "打开哔哩哔哩" },
      { name: "jarvis_phone_action", ok: true, summary: "点击历史记录最新视频并三连" }
    ];

    const res1 = learner.draftSkillFromTurn({
      userText: "帮我在哔哩哔哩播放历史记录最新视频并一键三连发给3555623299",
      assistantText: "已在哔哩哔哩完成三连并发送总结",
      toolTrace: trace,
      sessionId: "sess_1"
    });
    assert.ok(res1 && res1.skill);
    assert.equal(res1.updated, false);
    assert.equal(res1.skill.status, SKILL_STATUS.PENDING);

    const detail = learner.getSkill(res1.skill.id);
    assert.ok(detail.markdown.includes("## 入口"));
    assert.ok(detail.markdown.includes("## 步骤"));
    assert.ok(detail.markdown.includes("## 易错点"));
    assert.ok(detail.markdown.includes("## 完成判据"));
    assert.ok(detail.markdown.includes("## 交还时机"));
    assert.ok(!detail.markdown.includes("3555623299"), "learned skill doc must redact numeric IDs");

    // Pending skill must NOT be injected into active prompt or mirrored to OpenClaw
    const beforeApprove = loadActiveSkillContext({ queryText: "哔哩哔哩一键三连", skillLearner: learner });
    assert.equal(beforeApprove.matchedLearnedIds.length, 0);
    assert.equal(fs.existsSync(path.join(ocDir, res1.skill.id, "SKILL.md")), false);

    // Deduplicate similar task on same app
    const res2 = learner.draftSkillFromTurn({
      userText: "在哔哩哔哩播放历史记录视频并三连",
      assistantText: "已完成三连",
      toolTrace: trace,
      sessionId: "sess_2"
    });
    assert.equal(res2.updated, true);
    assert.equal(res2.skill.id, res1.skill.id);
    assert.equal(learner.listSkills().length, 1);

    // Approve -> trial -> mirrored to OpenClaw & injected in skill-loader
    const approved = learner.approveSkill(res1.skill.id);
    assert.equal(approved.status, SKILL_STATUS.TRIAL);
    assert.equal(fs.existsSync(path.join(ocDir, res1.skill.id, "SKILL.md")), true);
    const afterApprove = loadActiveSkillContext({ queryText: "哔哩哔哩一键三连", skillLearner: learner });
    assert.deepEqual(afterApprove.matchedLearnedIds, [res1.skill.id]);

    // Attribution boundary: infra failure must NOT penalize skill
    const infraRes = learner.recordSkillOutcome(res1.skill.id, { ok: false, attribution: "infra" });
    assert.equal(infraRes.ignored, true);
    assert.equal(learner.getSkill(res1.skill.id).consecutiveFailures, 0);

    // Execution success in trial -> promotes to active
    const promoted = learner.recordSkillOutcome(res1.skill.id, { ok: true, attribution: "execution" });
    assert.equal(promoted.changed, true);
    assert.equal(promoted.skill.status, SKILL_STATUS.ACTIVE);
    assert.equal(promoted.skill.successCount, 1);

    // 2 consecutive execution failures -> auto-disabled & removed from OpenClaw mirror
    learner.recordSkillOutcome(res1.skill.id, { ok: false, attribution: "execution" });
    assert.equal(learner.getSkill(res1.skill.id).status, SKILL_STATUS.ACTIVE);
    const autoDisabled = learner.recordSkillOutcome(res1.skill.id, { ok: false, attribution: "execution" });
    assert.equal(autoDisabled.changed, true);
    assert.equal(autoDisabled.skill.status, SKILL_STATUS.DISABLED);
    assert.equal(fs.existsSync(path.join(ocDir, res1.skill.id, "SKILL.md")), false);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test("HTTP /api/skills endpoints list, approve, disable, and delete learned skills", async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "jarvis-skills-http-"));
  const token = "test-daemon-token-skills";
  const daemon = createDaemonServer({ port: 0, dataDir: tmpDir, daemonToken: token });
  await daemon.start();
  try {
    const base = `http://127.0.0.1:${daemon.port()}`;
    const headers = { Authorization: `Bearer ${token}`, "Content-Type": "application/json" };

    // Seed one draft directly in dataDir
    const learner = createSkillLearner(tmpDir);
    const drafted = learner.draftSkillFromTurn({
      userText: "打开QQ给群聊发消息提醒开会",
      assistantText: "已发送开会提醒",
      toolTrace: [
        { name: "jarvis_app_launch", ok: true, summary: "打开QQ" },
        { name: "jarvis_phone_action", ok: true, summary: "发送提醒消息" }
      ]
    });

    const listRes = await fetch(`${base}/api/skills`, { headers }).then((r) => r.json());
    assert.equal(listRes.ok, true);
    assert.equal(listRes.skills.length, 1);
    assert.equal(listRes.skills[0].status, "pending");

    const appRes = await fetch(`${base}/api/skills/${encodeURIComponent(drafted.skill.id)}/approve`, { method: "POST", headers }).then((r) => r.json());
    assert.equal(appRes.ok, true);
    assert.equal(appRes.skill.status, "trial");

    const disRes = await fetch(`${base}/api/skills/${encodeURIComponent(drafted.skill.id)}/disable`, { method: "POST", headers }).then((r) => r.json());
    assert.equal(disRes.ok, true);
    assert.equal(disRes.skill.status, "disabled");

    const delRes = await fetch(`${base}/api/skills/${encodeURIComponent(drafted.skill.id)}`, { method: "DELETE", headers }).then((r) => r.json());
    assert.equal(delRes.ok, true);
    const listAfter = await fetch(`${base}/api/skills`, { headers }).then((r) => r.json());
    assert.equal(listAfter.skills.length, 0);
  } finally {
    await daemon.stop();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});
