import { html, useState } from "../../vendor/preact-htm.mjs";

const TYPE_LABELS = {
  preference: "偏好",
  habit: "习惯",
  promise: "约定",
  fact: "事实",
  episode: "经历",
  episodic: "经历",
  semantic: "认知",
  procedural: "方法"
};

const FILTER_OPTIONS = [
  { key: "", label: "全部" },
  { key: "preference", label: "偏好" },
  { key: "habit", label: "习惯" },
  { key: "promise", label: "约定" },
  { key: "fact", label: "事实" },
  { key: "episode", label: "经历" }
];

function formatShortDate(ts) {
  if (!ts) return "";
  const d = new Date(ts);
  if (Number.isNaN(d.getTime())) return "";
  const m = String(d.getMonth() + 1).padStart(2, "0");
  const day = String(d.getDate()).padStart(2, "0");
  return `${m}-${day}`;
}

export function MemoryView({ state, embedded = false }) {
  const [query, setQuery] = useState("");
  const [typeFilter, setTypeFilter] = useState("");

  const activeMemories = (state.memories || []).filter((m) => m.status !== "superseded");
  const filtered = activeMemories.filter((m) => {
    if (typeFilter === "episode") {
      if (m.type !== "episode" && m.type !== "episodic") return false;
    } else if (typeFilter && m.type !== typeFilter) {
      return false;
    }
    if (query.trim() && !String(m.content || "").toLowerCase().includes(query.trim().toLowerCase())) {
      return false;
    }
    return true;
  });

  const body = html`
    <div style="display:flex;flex-direction:column;gap:12px;">
      <div class="readonly-note">
        <strong>AI 自动记忆 · 只读查看</strong>
        <span class="muted">对话中自动记住并整理关于你的信息，无需手动填写。</span>
      </div>

      <div class="card">
        <div class="card-title">
          <span>她记住的事</span>
          <span class="chip accent">${filtered.length} 条</span>
        </div>

        <input
          class="input"
          placeholder="搜索她记住的内容..."
          value=${query}
          onInput=${(e) => setQuery(e.target.value)}
        />

        <div class="row">
          ${FILTER_OPTIONS.map((opt) => html`
            <button
              key=${opt.key || "all"}
              type="button"
              class="btn sm ${typeFilter === opt.key ? "primary" : ""}"
              onClick=${() => setTypeFilter(opt.key)}
            >${opt.label}</button>
          `)}
        </div>

        ${filtered.length === 0 ? html`
          <div class="empty-hint">还没有记下长期记忆，多聊几句她会自动记住你的习惯和偏好。</div>
        ` : html`
          <div style="display:flex;flex-direction:column;gap:8px;">
            ${filtered.map((m) => {
              const dateLabel = formatShortDate(m.updatedAt || m.createdAt);
              return html`
                <div key=${m.id} class="memory-item">
                  <div class="row" style="justify-content:space-between;">
                    <span class="chip accent">${TYPE_LABELS[m.type] || "记忆"}</span>
                    ${dateLabel ? html`<span class="muted">${dateLabel}</span>` : null}
                  </div>
                  <div style="white-space:pre-wrap;">${m.content}</div>
                </div>
              `;
            })}
          </div>
        `}
      </div>
    </div>
  `;

  if (embedded) return body;
  return html`<div class="scroll-pane">${body}</div>`;
}
