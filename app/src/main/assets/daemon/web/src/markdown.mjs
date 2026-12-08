function escapeHtml(str) {
  return String(str || "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;");
}

function renderInline(escaped) {
  let out = escaped;
  out = out.replace(/`([^`]+)`/g, "<code>$1</code>");
  out = out.replace(/\*\*([^*]+)\*\*/g, "<strong>$1</strong>");
  out = out.replace(/\*([^*]+)\*/g, "<em>$1</em>");
  out = out.replace(/\[([^\]]+)\]\((https?:\/\/[^\s)]+)\)/g, '<a href="$2" target="_blank" rel="noopener noreferrer" style="color:var(--accent);">$1</a>');
  return out;
}

export function renderMarkdown(rawText) {
  const src = String(rawText || "");
  if (!src) return "";

  const codeBlocks = [];
  const placeholdered = src.replace(/```([a-zA-Z0-9_-]*)\n?([\s\S]*?)```/g, (_, lang, code) => {
    const idx = codeBlocks.length;
    const safeCode = escapeHtml(code.replace(/\n$/, ""));
    codeBlocks.push(`<pre><code>${safeCode}</code></pre>`);
    return `\u0000CODEBLOCK_${idx}\u0000`;
  });

  const escaped = escapeHtml(placeholdered);
  const lines = escaped.split(/\r?\n/);
  const parts = [];
  let inList = false;

  const closeList = () => {
    if (inList) {
      parts.push("</ul>");
      inList = false;
    }
  };

  for (const line of lines) {
    const codeMatch = /^\u0000CODEBLOCK_(\d+)\u0000$/.exec(line.trim());
    if (codeMatch) {
      closeList();
      parts.push(codeBlocks[Number(codeMatch[1])] || "");
      continue;
    }

    const heading = /^(#{1,3})\s+(.+)$/.exec(line);
    if (heading) {
      closeList();
      const level = heading[1].length + 2;
      parts.push(`<h${level} style="margin:6px 0 4px;">${renderInline(heading[2])}</h${level}>`);
      continue;
    }

    const listItem = /^[-*]\s+(.+)$/.exec(line.trim());
    if (listItem) {
      if (!inList) {
        parts.push('<ul style="margin:4px 0 4px 18px;padding:0;">');
        inList = true;
      }
      parts.push(`<li>${renderInline(listItem[1])}</li>`);
      continue;
    }

    closeList();
    if (!line.trim()) continue;
    const restored = renderInline(line).replace(/\u0000CODEBLOCK_(\d+)\u0000/g, (_, idx) => codeBlocks[Number(idx)] || "");
    parts.push(`<p>${restored}</p>`);
  }

  closeList();
  return parts.join("");
}
