import { html, useEffect, useState } from "../../vendor/preact-htm.mjs";
import { apiFetch } from "../api.mjs";

function formatFileSize(bytes) {
  const num = Number(bytes || 0);
  if (num < 1024) return "< 1 KB";
  return `${(num / 1024).toFixed(1)} KB`;
}

export function WorkspaceView({ state, embedded = false }) {
  const activeWorkspaces = (state.workspaces || []).filter((w) => !w.archived);
  const [selectedName, setSelectedName] = useState(activeWorkspaces[0]?.name || "默认工作区");
  const [files, setFiles] = useState([]);
  const [previewPath, setPreviewPath] = useState("");
  const [previewContent, setPreviewContent] = useState("");

  const current = activeWorkspaces.find((w) => w.name === selectedName) || activeWorkspaces[0] || null;

  useEffect(() => {
    setPreviewPath("");
    setPreviewContent("");
    if (current) {
      loadFiles(current.name);
    } else {
      setFiles([]);
    }
  }, [current?.name, activeWorkspaces.length]);

  async function loadFiles(wsName) {
    try {
      const res = await apiFetch(`/api/workspaces/${encodeURIComponent(wsName)}/files`);
      setFiles(res.files || []);
    } catch {
      setFiles([]);
    }
  }

  async function onOpenFile(rel) {
    if (!current || !rel) return;
    try {
      const res = await apiFetch(`/api/workspaces/${encodeURIComponent(current.name)}/files/${encodeURIComponent(rel)}`);
      setPreviewPath(res.path || rel);
      setPreviewContent(res.content || "");
    } catch {
      setPreviewPath(rel);
      setPreviewContent("");
    }
  }

  const body = html`
    <div style="display:flex;flex-direction:column;gap:12px;">
      <div class="readonly-note">
        <strong>AI 自主空间 · 只读查看</strong>
        <span class="muted">房间与小本本由 AI 自主整理维护，此处仅供随时翻看。</span>
      </div>

      ${activeWorkspaces.length === 0 ? html`
        <div class="card">
          <div class="empty-hint">目前还没有可查看的独立空间，AI 会在需要整理资料或日记时自动创建。</div>
        </div>
      ` : html`
        <div class="room-pill-row">
          ${activeWorkspaces.map((w) => html`
            <button
              key=${w.name}
              type="button"
              class="btn sm ${current?.name === w.name ? "primary" : ""}"
              onClick=${() => setSelectedName(w.name)}
            >
              <span>${w.name}</span>
              ${w.createdByAi ? html`<span class="chip rose">AI</span>` : null}
            </button>
          `)}
        </div>
      `}

      ${current ? html`
        <div class="card">
          <div class="card-title">
            <span>${current.name}</span>
            ${current.createdByAi ? html`<span class="chip rose">AI 自主整理</span>` : html`<span class="chip">只读</span>`}
          </div>
          <div class="muted">${current.description || "AI 尚未写下房间简介"}</div>

          ${files.length === 0 ? html`
            <div class="empty-hint">这个空间里还没有记下小本本。</div>
          ` : html`
            <div style="display:flex;flex-direction:column;gap:6px;">
              ${files.map((f) => html`
                <div
                  key=${f.path}
                  class="note-row ${previewPath === f.path ? "active" : ""}"
                  onClick=${() => onOpenFile(f.path)}
                >
                  <span style="min-width:0;flex:1;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${f.path}</span>
                  <span class="muted">${formatFileSize(f.size)}</span>
                </div>
              `)}
            </div>
          `}

          ${previewPath ? html`
            <div class="note-preview">
              <div class="row" style="justify-content:space-between;">
                <strong style="font-size:13px;">${previewPath}</strong>
                <button type="button" class="btn sm" onClick=${() => { setPreviewPath(""); setPreviewContent(""); }}>收起</button>
              </div>
              <pre class="note-preview-body">${previewContent || "（空白笔记）"}</pre>
            </div>
          ` : null}
        </div>
      ` : null}
    </div>
  `;

  if (embedded) return body;
  return html`<div class="scroll-pane">${body}</div>`;
}
