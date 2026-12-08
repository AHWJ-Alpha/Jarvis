import { html, useEffect, useState } from "../../vendor/preact-htm.mjs";
import { apiFetch } from "../api.mjs";
import { refreshWorkspaces, showToast } from "../store.mjs";

export function WorkspaceView({ state }) {
  const [selectedName, setSelectedName] = useState("默认工作区");
  const [showArchived, setShowArchived] = useState(false);
  const [newName, setNewName] = useState("");
  const [form, setForm] = useState({ description: "", useGlobalPersona: true, mentorPrompt: "", worldBook: "" });
  const [files, setFiles] = useState([]);
  const [filePath, setFilePath] = useState("");
  const [fileContent, setFileContent] = useState("");
  const [saving, setSaving] = useState(false);

  const visibleWs = state.workspaces.filter((w) => showArchived || !w.archived);
  const current = state.workspaces.find((w) => w.name === selectedName) || visibleWs[0] || null;

  useEffect(() => {
    if (current) {
      setForm({
        description: current.description || "",
        useGlobalPersona: current.useGlobalPersona !== false,
        mentorPrompt: current.mentorPrompt || "",
        worldBook: current.worldBook || ""
      });
      loadFiles(current.name);
    }
  }, [current?.name, state.workspaces.length]);

  async function loadFiles(wsName) {
    try {
      const res = await apiFetch(`/api/workspaces/${encodeURIComponent(wsName)}/files`);
      setFiles(res.files || []);
    } catch {
      setFiles([]);
    }
  }

  async function onCreateWorkspace(e) {
    e.preventDefault();
    const clean = newName.trim();
    if (!clean) return;
    await apiFetch("/api/workspaces", { method: "POST", body: { name: clean, useGlobalPersona: true } });
    setNewName("");
    setSelectedName(clean);
    await refreshWorkspaces();
    showToast(`已新建工作区「${clean}」`);
  }

  async function onSaveWorkspace() {
    if (!current) return;
    setSaving(true);
    try {
      await apiFetch(`/api/workspaces/${encodeURIComponent(current.name)}`, {
        method: "PATCH",
        body: form
      });
      await refreshWorkspaces();
      showToast("工作区设定已保存");
    } finally {
      setSaving(false);
    }
  }

  async function onToggleArchive(ws) {
    await apiFetch(`/api/workspaces/${encodeURIComponent(ws.name)}`, {
      method: "PATCH",
      body: { archived: !ws.archived }
    });
    await refreshWorkspaces();
    showToast(ws.archived ? "已取消归档" : "工作区已归档");
  }

  async function onDeleteWorkspace(ws) {
    if (!confirm(`确定删除工作区「${ws.name}」？（其下会话将移回默认工作区）`)) return;
    await apiFetch(`/api/workspaces/${encodeURIComponent(ws.name)}`, { method: "DELETE" });
    setSelectedName("默认工作区");
    await refreshWorkspaces();
    showToast("工作区已删除");
  }

  async function onOpenFile(rel) {
    if (!current) return;
    const res = await apiFetch(`/api/workspaces/${encodeURIComponent(current.name)}/files/${encodeURIComponent(rel)}`);
    setFilePath(res.path);
    setFileContent(res.content || "");
  }

  async function onSaveFile(e) {
    e.preventDefault();
    if (!current || !filePath.trim()) return;
    await apiFetch(`/api/workspaces/${encodeURIComponent(current.name)}/files/${encodeURIComponent(filePath.trim())}`, {
      method: "PUT",
      body: { content: fileContent }
    });
    await loadFiles(current.name);
    showToast(`已保存 ${filePath.trim()}`);
  }

  async function onDeleteFile(rel) {
    if (!current) return;
    await apiFetch(`/api/workspaces/${encodeURIComponent(current.name)}/files/${encodeURIComponent(rel)}`, { method: "DELETE" });
    if (filePath === rel) {
      setFilePath("");
      setFileContent("");
    }
    await loadFiles(current.name);
    showToast("文件已删除");
  }

  return html`
    <div class="scroll-pane">
      <div class="card">
        <div class="card-title">
          <span>工作区房间（她的地盘）</span>
          <label class="row muted" style="font-weight:400;cursor:pointer;">
            <input type="checkbox" checked=${showArchived} onChange=${(e) => setShowArchived(e.target.checked)} />
            <span>显示已归档</span>
          </label>
        </div>

        <form class="row" onSubmit=${onCreateWorkspace}>
          <input class="input" style="flex:1;min-width:160px;" placeholder="新建房间名，如：猫窝 / 书房" value=${newName} onInput=${(e) => setNewName(e.target.value)} />
          <button class="btn primary" type="submit">创建房间</button>
        </form>

        <div class="row">
          ${visibleWs.map((w) => html`
            <button
              key=${w.name}
              type="button"
              class="btn sm ${current?.name === w.name ? "primary" : ""}"
              onClick=${() => setSelectedName(w.name)}
            >
              ${w.name}
              ${w.createdByAi ? html`<span class="chip rose">AI布置</span>` : null}
              ${w.archived ? html`<span class="chip">归档</span>` : null}
            </button>
          `)}
        </div>
      </div>

      ${current ? html`
        <div class="grid-2">
          <div class="card">
            <div class="card-title">
              <span>房间设置：${current.name}</span>
              <div class="row">
                <button class="btn sm" onClick=${() => onToggleArchive(current)}>${current.archived ? "恢复" : "归档"}</button>
                ${current.name !== "默认工作区" ? html`
                  <button class="btn sm danger" onClick=${() => onDeleteWorkspace(current)}>删除</button>
                ` : null}
              </div>
            </div>

            <label class="muted">招牌 / 说明</label>
            <input class="input" value=${form.description} onInput=${(e) => setForm({ ...form, description: e.target.value })} />

            <label class="row" style="cursor:pointer;">
              <input type="checkbox" checked=${form.useGlobalPersona} onChange=${(e) => setForm({ ...form, useGlobalPersona: e.target.checked })} />
              <span>继承全局 L0 人格与世界书（关闭后使用本房间独立覆盖设定）</span>
            </label>

            ${!form.useGlobalPersona ? html`
              <label class="muted">房间独立人格提示词</label>
              <textarea class="textarea" value=${form.mentorPrompt} onInput=${(e) => setForm({ ...form, mentorPrompt: e.target.value })}></textarea>
              <label class="muted">房间独立世界书</label>
              <textarea class="textarea" value=${form.worldBook} onInput=${(e) => setForm({ ...form, worldBook: e.target.value })}></textarea>
            ` : null}

            <button class="btn primary" disabled=${saving} onClick=${onSaveWorkspace}>保存工作区配置</button>
          </div>

          <div class="card">
            <div class="card-title">
              <span>房间小本本 / 笔记目录</span>
              <button class="btn sm" onClick=${() => { setFilePath("notes/note.md"); setFileContent(""); }}>+ 新建笔记</button>
            </div>

            ${files.length === 0 ? html`<div class="muted">当前房间还没有本地笔记文件（支持 AI 自主写入）。</div>` : html`
              <div style="display:flex;flex-direction:column;gap:6px;">
                ${files.map((f) => html`
                  <div key=${f.path} class="row" style="padding:6px 8px;background:var(--bg-soft);border-radius:8px;">
                    <span style="flex:1;cursor:pointer;" onClick=${() => onOpenFile(f.path)}>${f.path}</span>
                    <span class="muted">${f.size} B</span>
                    <button class="btn sm" onClick=${() => onOpenFile(f.path)}>打开</button>
                    <button class="btn sm danger" onClick=${() => onDeleteFile(f.path)}>删</button>
                  </div>
                `)}
              </div>
            `}

            <form style="display:flex;flex-direction:column;gap:8px;margin-top:6px;" onSubmit=${onSaveFile}>
              <input class="input" placeholder="相对路径，如：notes/diary.md" value=${filePath} onInput=${(e) => setFilePath(e.target.value)} />
              <textarea class="textarea" placeholder="笔记内容（目录越权校验已启用，仅可访问本房间安全目录）" value=${fileContent} onInput=${(e) => setFileContent(e.target.value)}></textarea>
              <button class="btn primary" type="submit" disabled=${!filePath.trim()}>保存文件</button>
            </form>
          </div>
        </div>
      ` : null}
    </div>
  `;
}
