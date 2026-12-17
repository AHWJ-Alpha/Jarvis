import { html, useEffect, useState } from "../../vendor/preact-htm.mjs";
import { apiFetch } from "../api.mjs";
import { refreshPersonaAndState, showToast } from "../store.mjs";
import { MemoryView } from "./MemoryView.mjs";
import { WorkspaceView } from "./WorkspaceView.mjs";

const MOOD_LABELS = {
  positive: "愉悦",
  concern: "挂心",
  playfulness: "俏皮",
  focus: "专注",
  energy: "精力"
};

const STAGE_LABELS = {
  new: "初识",
  familiar: "熟悉",
  close: "亲近",
  trusted: "默契信赖"
};

function getMoodSummary(mood) {
  const pos = Number(mood?.positive || 0);
  const eng = Number(mood?.energy ?? 0.5);
  const concern = Number(mood?.concern || 0);
  const play = Number(mood?.playfulness || 0);
  if (pos >= 0.7) return "心情愉悦";
  if (eng < 0.35) return "有点累了";
  if (concern >= 0.65) return "有点挂心你";
  if (play >= 0.68) return "兴致俏皮";
  return "状态温和";
}

export function PersonaView({ state }) {
  const core = state.personaCore;
  const policy = state.personaPolicy;
  const snap = state.stateSnapshot;

  const [subTab, setSubTab] = useState("profile");
  const [form, setForm] = useState({ name: "", identity: "", corePrompt: "", addressingRules: "" });
  const [policyForm, setPolicyForm] = useState({ styleGuidelines: "", jealousyTitle: "" });
  const [wbText, setWbText] = useState("");
  const [saving, setSaving] = useState(false);

  useEffect(() => {
    if (core) {
      setForm({
        name: core.name || "Jarvis",
        identity: core.identity || "",
        corePrompt: core.corePrompt || "",
        addressingRules: (core.addressingRules || []).join(", ")
      });
    }
  }, [core?.version]);

  useEffect(() => {
    if (policy) {
      setPolicyForm({
        styleGuidelines: policy.styleGuidelines || "",
        jealousyTitle: policy.jealousyTitle || ""
      });
    }
  }, [policy]);

  useEffect(() => {
    setWbText(state.worldBook || "");
  }, [state.worldBook]);

  async function onSavePersona(e) {
    e.preventDefault();
    setSaving(true);
    try {
      await apiFetch("/api/persona/core/evolve", {
        method: "POST",
        body: {
          name: form.name,
          identity: form.identity,
          corePrompt: form.corePrompt,
          addressingRules: form.addressingRules.split(/[,，]/).map((s) => s.trim()).filter(Boolean),
          reason: "界面更新角色设定",
          source: "web_console"
        }
      });
      await refreshPersonaAndState();
      showToast("角色设定已保存");
    } finally {
      setSaving(false);
    }
  }

  async function onRollback(version) {
    await apiFetch("/api/persona/core/rollback", {
      method: "POST",
      body: { version, reason: `console_rollback_to_v${version}` }
    });
    await refreshPersonaAndState();
    showToast(`已恢复到第 ${version} 版设定`);
  }

  async function onSavePolicy() {
    await apiFetch("/api/persona/policy", {
      method: "PUT",
      body: {
        ...(policy || {}),
        styleGuidelines: policyForm.styleGuidelines,
        jealousyTitle: policyForm.jealousyTitle
      }
    });
    await refreshPersonaAndState();
    showToast("表达偏好已保存");
  }

  async function onSaveWorldBook() {
    await apiFetch("/api/persona/worldbook", { method: "PUT", body: { worldBook: wbText } });
    await refreshPersonaAndState();
    showToast("背景世界书已保存");
  }

  const mood = snap?.characterState?.mood || {};
  const rel = snap?.relationship || {};
  const currentFocus = String(snap?.characterState?.currentFocus || "").trim();
  const activeMemoryCount = (state.memories || []).filter((m) => m.status !== "superseded").length;
  const activeWorkspaceCount = (state.workspaces || []).filter((w) => !w.archived).length;
  const companionName = core?.name || "Jarvis";

  return html`
    <div class="scroll-pane">
      <div class="page-shell">
        <div class="card companion-hero">
          <div class="companion-hero-row">
            <img class="companion-avatar" src="/assets/avatar.webp" alt=${companionName} />
            <div class="companion-meta">
              <div class="row" style="gap:6px;">
                <strong style="font-size:16px;">${companionName}</strong>
                <span class="chip accent">${getMoodSummary(mood)}</span>
                <span class="chip green">${STAGE_LABELS[rel.stage] || "熟悉"}</span>
              </div>
              <div class="muted">${core?.identity || "你的贴身 AI 伙伴"}</div>
              ${currentFocus ? html`<div class="companion-focus">此刻惦记着：${currentFocus}</div>` : null}
            </div>
          </div>
        </div>

        <div class="seg-bar">
          <button
            type="button"
            class="seg-btn ${subTab === "profile" ? "active" : ""}"
            onClick=${() => setSubTab("profile")}
          >角色设定</button>
          <button
            type="button"
            class="seg-btn ${subTab === "status" ? "active" : ""}"
            onClick=${() => setSubTab("status")}
          >心情状态</button>
          <button
            type="button"
            class="seg-btn ${subTab === "memory" ? "active" : ""}"
            onClick=${() => setSubTab("memory")}
          >记忆本 (${activeMemoryCount})</button>
          <button
            type="button"
            class="seg-btn ${subTab === "space" ? "active" : ""}"
            onClick=${() => setSubTab("space")}
          >她的空间 (${activeWorkspaceCount})</button>
        </div>

        ${subTab === "profile" ? html`
          <form class="card" onSubmit=${onSavePersona}>
            <div class="card-title">基础角色设定</div>
            <div class="row">
              <div class="field-group" style="flex:1 1 140px;">
                <label class="field-label">名字</label>
                <input class="input" placeholder="如：Jarvis" value=${form.name} onInput=${(e) => setForm({ ...form, name: e.target.value })} />
              </div>
              <div class="field-group" style="flex:1 1 160px;">
                <label class="field-label">身份定位</label>
                <input class="input" placeholder="如：温柔贴心的桌面小助手" value=${form.identity} onInput=${(e) => setForm({ ...form, identity: e.target.value })} />
              </div>
            </div>
            <div class="field-group">
              <label class="field-label">性格与说话方式</label>
              <textarea
                class="textarea"
                style="min-height:112px;"
                placeholder="描述她的性格、说话语气和相处方式..."
                value=${form.corePrompt}
                onInput=${(e) => setForm({ ...form, corePrompt: e.target.value })}
              ></textarea>
            </div>
            <div class="field-group">
              <label class="field-label">对你的称呼</label>
              <input
                class="input"
                placeholder="可选，逗号分隔，如：主人, 哥哥"
                value=${form.addressingRules}
                onInput=${(e) => setForm({ ...form, addressingRules: e.target.value })}
              />
            </div>
            <div class="row" style="justify-content:flex-end;">
              <button class="btn primary" type="submit" disabled=${saving}>保存设定</button>
            </div>
          </form>

          <details class="card settings-fold">
            <summary>背景世界书</summary>
            <div class="fold-body">
              <div class="muted">支持 [常驻] 或 [关键词] 分段，聊到相关内容时会自动想起。</div>
              <textarea
                class="textarea"
                style="min-height:180px;"
                placeholder="写下背景故事、共同约定或专有名词..."
                value=${wbText}
                onInput=${(e) => setWbText(e.target.value)}
              ></textarea>
              <div class="row" style="justify-content:flex-end;">
                <button class="btn primary" type="button" onClick=${onSaveWorldBook}>保存世界书</button>
              </div>
            </div>
          </details>

          <details class="card settings-fold">
            <summary>进阶表达与历史版本</summary>
            <div class="fold-body">
              <div class="field-group">
                <label class="field-label">表达风格</label>
                <input class="input" value=${policyForm.styleGuidelines} onInput=${(e) => setPolicyForm({ ...policyForm, styleGuidelines: e.target.value })} />
              </div>
              <div class="field-group">
                <label class="field-label">主动弹窗标题</label>
                <input class="input" value=${policyForm.jealousyTitle} onInput=${(e) => setPolicyForm({ ...policyForm, jealousyTitle: e.target.value })} />
              </div>
              <div class="row" style="justify-content:flex-end;">
                <button class="btn primary" type="button" onClick=${onSavePolicy}>保存表达偏好</button>
              </div>

              ${state.personaVersions.length > 0 ? html`
                <div style="display:flex;flex-direction:column;gap:6px;padding-top:6px;border-top:1px solid var(--border-subtle);">
                  <div class="muted">历史版本（共 ${state.personaVersions.length} 版）</div>
                  ${state.personaVersions.slice().reverse().map((v) => html`
                    <div key=${v.version} class="row" style="padding:7px 10px;background:var(--bg-soft);border-radius:10px;flex-wrap:nowrap;">
                      <span class="chip ${v.isActive ? "green" : ""}">v${v.version}</span>
                      <span style="flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${v.corePrompt?.slice(0, 42) || "版本记录"}</span>
                      ${v.isActive ? html`<span class="muted">当前使用</span>` : html`
                        <button class="btn sm" type="button" onClick=${() => onRollback(v.version)}>恢复此版本</button>
                      `}
                    </div>
                  `)}
                </div>
              ` : null}
            </div>
          </details>
        ` : null}

        ${subTab === "status" ? html`
          <div class="readonly-note">
            <strong>AI 自动演化 · 只读查看</strong>
            <span class="muted">情绪与亲密度会随对话和静置时间自然变化与回落，由 AI 自动维护。</span>
          </div>

          <div class="card">
            <div class="card-title">
              <span>当前心情</span>
              <span class="chip accent">${getMoodSummary(mood)}</span>
            </div>

            ${Object.entries(MOOD_LABELS).map(([k, label]) => {
              const val = Math.max(0, Math.min(100, Math.round((Number(mood[k]) || 0) * 100)));
              return html`
                <div key=${k} class="mood-row">
                  <div class="row" style="justify-content:space-between;font-size:12.5px;">
                    <span>${label}</span>
                    <span class="muted">${val}%</span>
                  </div>
                  <div class="mood-bar-track">
                    <div class="mood-bar-fill" style="width:${val}%;"></div>
                  </div>
                </div>
              `;
            })}

            <div class="row" style="margin-top:4px;">
              <span class="chip accent">关系：${STAGE_LABELS[rel.stage] || "熟悉"}</span>
              <span class="chip">熟悉度 ${Math.round((rel.familiarity || 0.5) * 100)}%</span>
              <span class="chip">信任度 ${Math.round((rel.trust || 0.5) * 100)}%</span>
              <span class="chip">共同经历 ${rel.sharedExperienceCount || 0} 次</span>
            </div>

            ${currentFocus ? html`
              <div class="muted">当前关注：${currentFocus}</div>
            ` : null}

            <div class="muted" style="font-size:11.5px;">状态快照由系统后台自动保护</div>
          </div>
        ` : null}

        ${subTab === "memory" ? html`<${MemoryView} state=${state} embedded=${true} />` : null}
        ${subTab === "space" ? html`<${WorkspaceView} state=${state} embedded=${true} />` : null}
      </div>
    </div>
  `;
}
