import { html, useEffect, useState } from "../../vendor/preact-htm.mjs";
import { apiFetch } from "../api.mjs";
import { refreshPersonaAndState, showToast } from "../store.mjs";

const MOOD_LABELS = {
  positive: "愉悦度",
  concern: "挂心度",
  playfulness: "顽皮度",
  focus: "专注度",
  energy: "精力值"
};

export function PersonaView({ state }) {
  const core = state.personaCore;
  const policy = state.personaPolicy;
  const snap = state.stateSnapshot;

  const [evolveForm, setEvolveForm] = useState({ name: "", identity: "", corePrompt: "", addressingRules: "", reason: "" });
  const [policyForm, setPolicyForm] = useState({
    styleGuidelines: "",
    conflictHandling: "",
    initiativeLevel: "medium",
    jealousyTitle: "",
    oocCorrectionMild: "",
    oocCorrectionStrong: ""
  });
  const [wbText, setWbText] = useState("");
  const [focusText, setFocusText] = useState("");

  useEffect(() => {
    if (core) {
      setEvolveForm({
        name: core.name || "Jarvis",
        identity: core.identity || "",
        corePrompt: core.corePrompt || "",
        addressingRules: (core.addressingRules || []).join(", "),
        reason: ""
      });
    }
  }, [core?.version]);

  useEffect(() => {
    if (policy) {
      setPolicyForm({
        styleGuidelines: policy.styleGuidelines || "",
        conflictHandling: policy.conflictHandling || "",
        initiativeLevel: policy.initiativeLevel || "medium",
        jealousyTitle: policy.jealousyTitle || "",
        oocCorrectionMild: policy.oocCorrectionMild || "",
        oocCorrectionStrong: policy.oocCorrectionStrong || ""
      });
    }
  }, [policy]);

  useEffect(() => {
    setWbText(state.worldBook || "");
  }, [state.worldBook]);

  useEffect(() => {
    setFocusText(snap?.characterState?.currentFocus || "");
  }, [snap?.characterState?.currentFocus]);

  async function onEvolveCore(e) {
    e.preventDefault();
    if (!evolveForm.reason.trim()) {
      showToast("请填写修改原因以留存版本日志");
      return;
    }
    await apiFetch("/api/persona/core/evolve", {
      method: "POST",
      body: {
        name: evolveForm.name,
        identity: evolveForm.identity,
        corePrompt: evolveForm.corePrompt,
        addressingRules: evolveForm.addressingRules.split(/[,，]/).map((s) => s.trim()).filter(Boolean),
        reason: evolveForm.reason.trim(),
        source: "web_console"
      }
    });
    setEvolveForm((f) => ({ ...f, reason: "" }));
    await refreshPersonaAndState();
    showToast("L0 核心人格已发布新版本");
  }

  async function onRollback(version) {
    await apiFetch("/api/persona/core/rollback", {
      method: "POST",
      body: { version, reason: `console_rollback_to_v${version}` }
    });
    await refreshPersonaAndState();
    showToast(`已回滚至 L0 v${version}`);
  }

  async function onSavePolicy() {
    await apiFetch("/api/persona/policy", { method: "PUT", body: policyForm });
    await refreshPersonaAndState();
    showToast("L1 行为规则与纠偏文案已更新");
  }

  async function onSaveWorldBook() {
    await apiFetch("/api/persona/worldbook", { method: "PUT", body: { worldBook: wbText } });
    await refreshPersonaAndState();
    showToast("世界书已保存");
  }

  async function onSaveFocus() {
    await apiFetch("/api/state", { method: "PATCH", body: { currentFocus: focusText, reason: "console_focus_update" } });
    await refreshPersonaAndState();
    showToast("当前关注点已更新");
  }

  async function onCreateCheckpoint() {
    await apiFetch("/api/persona/checkpoints", { method: "POST", body: { reason: "manual_console" } });
    await refreshPersonaAndState();
    showToast("已保存人格状态检查点");
  }

  async function onRestoreCheckpoint(id) {
    await apiFetch(`/api/persona/checkpoints/${encodeURIComponent(id)}/restore`, { method: "POST", body: {} });
    await refreshPersonaAndState();
    showToast("已从检查点恢复情绪与关系状态");
  }

  const mood = snap?.characterState?.mood || {};
  const baseline = snap?.characterState?.baseline || {};
  const rel = snap?.relationship || {};

  return html`
    <div class="scroll-pane">
      <div class="grid-2">
        <div class="card">
          <div class="card-title">
            <span>L0 核心人格（默认只读保护）</span>
            <span class="chip accent">v${core?.version || 1}</span>
          </div>
          <div class="muted">对话与历史摘要无法修改 L0；每次显式演进生成新版本，旧版本永久保留以便回滚。</div>

          <form style="display:flex;flex-direction:column;gap:8px;" onSubmit=${onEvolveCore}>
            <div class="row">
              <input class="input" style="flex:1 1 130px;min-width:0;" placeholder="角色名称" value=${evolveForm.name} onInput=${(e) => setEvolveForm({ ...evolveForm, name: e.target.value })} />
              <input class="input" style="flex:1 1 130px;min-width:0;" placeholder="身份定位" value=${evolveForm.identity} onInput=${(e) => setEvolveForm({ ...evolveForm, identity: e.target.value })} />
            </div>
            <textarea class="textarea" style="min-height:110px;" placeholder="核心性格、价值观与说话底线" value=${evolveForm.corePrompt} onInput=${(e) => setEvolveForm({ ...evolveForm, corePrompt: e.target.value })}></textarea>
            <input class="input" placeholder="称呼检测关键词（逗号分隔，如：主人, 哥哥；留空关闭称呼检查）" value=${evolveForm.addressingRules} onInput=${(e) => setEvolveForm({ ...evolveForm, addressingRules: e.target.value })} />
            <div class="row">
              <input class="input" style="flex:1 1 180px;min-width:0;" placeholder="本次演进原因（必填，如：调整语气细节）" value=${evolveForm.reason} onInput=${(e) => setEvolveForm({ ...evolveForm, reason: e.target.value })} />
              <button class="btn primary" type="submit">发布新版本</button>
            </div>
          </form>

          <details class="trace-box" open>
            <summary>历史版本库（${state.personaVersions.length} 个版本）</summary>
            <div style="margin-top:8px;display:flex;flex-direction:column;gap:6px;">
              ${state.personaVersions.slice().reverse().map((v) => html`
                <div key=${v.version} class="row" style="padding:6px 8px;background:var(--bg-elev);border-radius:8px;flex-wrap:nowrap;">
                  <span class="chip ${v.isActive ? "green" : ""}">v${v.version}</span>
                  <span style="flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${v.reason || "init"} · ${v.corePrompt?.slice(0, 42)}</span>
                  ${v.isActive ? html`<span class="muted">当前生效</span>` : html`
                    <button class="btn sm" type="button" onClick=${() => onRollback(v.version)}>回滚</button>
                  `}
                </div>
              `)}
            </div>
          </details>
        </div>

        <div class="card">
          <div class="card-title">
            <span>L2/L3 衰减情绪与关系连续性</span>
            <button class="btn sm" onClick=${onCreateCheckpoint}>+ 保存检查点</button>
          </div>
          <div class="muted">随时间向橙色基线平滑回归，不直接暴露原始数值做台词规则。</div>

          ${Object.entries(MOOD_LABELS).map(([k, label]) => {
            const val = Math.round((Number(mood[k]) || 0) * 100);
            const base = Math.round((Number(baseline[k]) || 0.5) * 100);
            return html`
              <div key=${k} class="mood-row">
                <div class="row" style="justify-content:space-between;font-size:12px;">
                  <span>${label}</span>
                  <span class="muted">${val}%（基线 ${base}%）</span>
                </div>
                <div class="mood-bar-track">
                  <div class="mood-bar-fill" style="width:${val}%;"></div>
                  <div class="mood-baseline-tick" style="left:${base}%;"></div>
                </div>
              </div>
            `;
          })}

          <div class="row" style="margin-top:4px;">
            <span class="chip accent">阶段：${rel.stage || "familiar"}</span>
            <span class="chip">熟悉度 ${Math.round((rel.familiarity || 0.5) * 100)}%</span>
            <span class="chip">信任度 ${Math.round((rel.trust || 0.5) * 100)}%</span>
            <span class="chip">共同经历 ${rel.sharedExperienceCount || 0}</span>
          </div>

          <div class="row">
            <input class="input" style="flex:1 1 160px;min-width:0;" placeholder="当前关注点 / 目标" value=${focusText} onInput=${(e) => setFocusText(e.target.value)} />
            <button class="btn sm primary" onClick=${onSaveFocus}>更新</button>
          </div>

          <details class="trace-box">
            <summary>状态检查点（${state.checkpoints.length}）</summary>
            <div style="margin-top:8px;display:flex;flex-direction:column;gap:6px;">
              ${state.checkpoints.slice(0, 8).map((cp) => html`
                <div key=${cp.checkpointId} class="row" style="padding:6px 8px;background:var(--bg-elev);border-radius:8px;flex-wrap:nowrap;">
                  <span class="chip">v${cp.personaVersion}</span>
                  <span style="flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${cp.reason} · 分 ${cp.integrityScore}</span>
                  <button class="btn sm" type="button" onClick=${() => onRestoreCheckpoint(cp.checkpointId)}>恢复状态</button>
                </div>
              `)}
            </div>
          </details>
        </div>
      </div>

      <div class="grid-2">
        <div class="card">
          <div class="card-title">L1 行为规则与防 OOC 纠偏模板</div>
          <label class="muted">表达风格</label>
          <input class="input" value=${policyForm.styleGuidelines} onInput=${(e) => setPolicyForm({ ...policyForm, styleGuidelines: e.target.value })} />
          <label class="muted">分歧与拒绝策略</label>
          <input class="input" value=${policyForm.conflictHandling} onInput=${(e) => setPolicyForm({ ...policyForm, conflictHandling: e.target.value })} />
          <label class="muted">吃醋锁弹窗标题</label>
          <input class="input" value=${policyForm.jealousyTitle} onInput=${(e) => setPolicyForm({ ...policyForm, jealousyTitle: e.target.value })} />
          <label class="muted">轻度 OOC 连续纠偏提示</label>
          <textarea class="textarea" value=${policyForm.oocCorrectionMild} onInput=${(e) => setPolicyForm({ ...policyForm, oocCorrectionMild: e.target.value })}></textarea>
          <label class="muted">强机械客服腔纠偏提示</label>
          <textarea class="textarea" value=${policyForm.oocCorrectionStrong} onInput=${(e) => setPolicyForm({ ...policyForm, oocCorrectionStrong: e.target.value })}></textarea>
          <button class="btn primary" onClick=${onSavePolicy}>保存 L1 规则</button>
        </div>

        <div class="card">
          <div class="card-title">按需触发世界书（Lorebook）</div>
          <div class="muted">支持 [常驻] 与 [关键词1, 关键词2] 分段；未命中关键词的条目 0 Token 不注入。</div>
          <textarea class="textarea" style="min-height:280px;" value=${wbText} onInput=${(e) => setWbText(e.target.value)}></textarea>
          <button class="btn primary" onClick=${onSaveWorldBook}>保存世界书</button>
        </div>
      </div>
    </div>
  `;
}
