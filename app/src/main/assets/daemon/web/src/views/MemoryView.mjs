import { html, useState } from "../../vendor/preact-htm.mjs";
import { apiFetch } from "../api.mjs";
import { refreshMemories, showToast } from "../store.mjs";

const TYPES = ["fact", "preference", "habit", "promise", "episode", "semantic", "episodic", "procedural"];

export function MemoryView({ state }) {
  const [query, setQuery] = useState("");
  const [wsFilter, setWsFilter] = useState("*");
  const [typeFilter, setTypeFilter] = useState("");
  const [newContent, setNewContent] = useState("");
  const [newType, setNewType] = useState("fact");
  const [newWs, setNewWs] = useState("*");
  const [newImportance, setNewImportance] = useState(3);

  const filtered = state.memories.filter((m) => {
    if (wsFilter !== "*" && m.workspace !== "*" && m.workspace !== wsFilter) return false;
    if (typeFilter && m.type !== typeFilter) return false;
    if (query.trim() && !String(m.content || "").toLowerCase().includes(query.trim().toLowerCase())) return false;
    return true;
  });

  async function onAdd(e) {
    e.preventDefault();
    if (!newContent.trim()) return;
    await apiFetch("/api/memories", {
      method: "POST",
      body: {
        content: newContent.trim(),
        type: newType,
        workspace: newWs,
        importance: Number(newImportance) || 3,
        source: "manual"
      }
    });
    setNewContent("");
    await refreshMemories();
    showToast("记忆已写入（同工作区冲突旧条目将自动标为已替代）");
  }

  async function onRestore(id) {
    await apiFetch(`/api/memories/${encodeURIComponent(id)}`, { method: "PATCH", body: { status: "active" } });
    await refreshMemories();
    showToast("记忆已恢复为生效态");
  }

  async function onDelete(id) {
    await apiFetch(`/api/memories/${encodeURIComponent(id)}`, { method: "DELETE" });
    await refreshMemories();
    showToast("记忆已移除");
  }

  return html`
    <div class="scroll-pane">
      <form class="card" onSubmit=${onAdd}>
        <div class="card-title">L4 分层记忆库（${filtered.length} 条）</div>
        <textarea class="textarea" placeholder="新增一条长期记忆（例：主人周末喜欢晚起，上午 10 点前尽量不主动响铃）" value=${newContent} onInput=${(e) => setNewContent(e.target.value)}></textarea>
        <div class="row">
          <select class="select" style="width:auto;" value=${newType} onChange=${(e) => setNewType(e.target.value)}>
            ${TYPES.map((t) => html`<option key=${t} value=${t}>${t}</option>`)}
          </select>
          <select class="select" style="width:auto;" value=${newWs} onChange=${(e) => setNewWs(e.target.value)}>
            <option value="*">全局共享 (*)</option>
            ${state.workspaces.map((w) => html`<option key=${w.name} value=${w.name}>${w.name}</option>`)}
          </select>
          <select class="select" style="width:auto;" value=${newImportance} onChange=${(e) => setNewImportance(Number(e.target.value))}>
            ${[1, 2, 3, 4, 5].map((n) => html`<option key=${n} value=${n}>重要度 ${n}</option>`)}
          </select>
          <span class="spacer"></span>
          <button class="btn primary" type="submit" disabled=${!newContent.trim()}>写入记忆</button>
        </div>
      </form>

      <div class="card">
        <div class="row">
          <input class="input" style="flex:1;min-width:160px;" placeholder="搜索记忆内容..." value=${query} onInput=${(e) => setQuery(e.target.value)} />
          <select class="select" style="width:auto;" value=${wsFilter} onChange=${(e) => setWsFilter(e.target.value)}>
            <option value="*">全部工作区</option>
            ${state.workspaces.map((w) => html`<option key=${w.name} value=${w.name}>${w.name}</option>`)}
          </select>
          <select class="select" style="width:auto;" value=${typeFilter} onChange=${(e) => setTypeFilter(e.target.value)}>
            <option value="">全部类型</option>
            ${TYPES.map((t) => html`<option key=${t} value=${t}>${t}</option>`)}
          </select>
          <label class="row muted" style="cursor:pointer;">
            <input
              type="checkbox"
              checked=${state.includeSuperseded}
              onChange=${(e) => refreshMemories(e.target.checked)}
            />
            <span>显示已替代冲突记忆</span>
          </label>
        </div>

        <div style="display:flex;flex-direction:column;gap:8px;">
          ${filtered.map((m) => html`
            <div key=${m.id} class="card" style="padding:10px;background:var(--bg-soft);">
              <div class="row">
                <span class="chip accent">${m.type}</span>
                <span class="chip">${m.workspace}</span>
                <span class="chip">★${m.importance}</span>
                <span class="chip ${m.status === "superseded" ? "amber" : "green"}">
                  ${m.status === "superseded" ? `已被替代 → ${m.supersededBy || ""}` : "生效中"}
                </span>
                <span class="muted">${m.source || "unknown"}</span>
                <span class="spacer"></span>
                ${m.status === "superseded" ? html`
                  <button class="btn sm" onClick=${() => onRestore(m.id)}>恢复</button>
                ` : null}
                <button class="btn sm danger" onClick=${() => onDelete(m.id)}>遗忘</button>
              </div>
              <div style="white-space:pre-wrap;">${m.content}</div>
            </div>
          `)}
        </div>
      </div>
    </div>
  `;
}
