let memoryToken = "";
let unauthorizedHandler = null;

export function setUnauthorizedHandler(fn) {
  unauthorizedHandler = fn;
}

export function getStoredToken() {
  try {
    return sessionStorage.getItem("jarvis_token") || memoryToken;
  } catch {
    return memoryToken;
  }
}

export function setStoredToken(token) {
  memoryToken = String(token || "").trim();
  try {
    if (memoryToken) sessionStorage.setItem("jarvis_token", memoryToken);
    else sessionStorage.removeItem("jarvis_token");
  } catch {}
}

export async function apiFetch(url, { method = "GET", body = undefined, headers = {}, retryAuth = true } = {}) {
  const token = getStoredToken();
  const reqHeaders = { ...headers };
  if (token) reqHeaders.Authorization = `Bearer ${token}`;

  let payload;
  if (body !== undefined) {
    reqHeaders["Content-Type"] = "application/json; charset=utf-8";
    payload = typeof body === "string" ? body : JSON.stringify(body);
  }

  const res = await fetch(url, {
    method,
    headers: reqHeaders,
    body: payload,
    credentials: "same-origin"
  });

  if (res.status === 401 && retryAuth) {
    const bridge = typeof window !== "undefined" ? window.JarvisNative : null;
    if (bridge && typeof bridge.rebootstrapAuth === "function") {
      try {
        const refreshed = await Promise.resolve(bridge.rebootstrapAuth());
        if (refreshed) {
          return apiFetch(url, { method, body, headers, retryAuth: false });
        }
      } catch {}
    }
    unauthorizedHandler?.();
  }

  const text = await res.text();
  let json = {};
  try {
    json = text ? JSON.parse(text) : {};
  } catch {
    json = { ok: res.ok, raw: text };
  }

  if (!res.ok) {
    const err = new Error(json?.error || `HTTP_${res.status}`);
    err.status = res.status;
    err.data = json;
    throw err;
  }
  return json;
}

export function connectEventStream({ sessionId = null, onEvent, onStatusChange, onResync } = {}) {
  let stopped = false;
  let lastEventId = 0;
  let backoffMs = 1000;
  let controller = null;

  async function loop() {
    while (!stopped) {
      controller = new AbortController();
      try {
        const token = getStoredToken();
        const headers = {};
        if (token) headers.Authorization = `Bearer ${token}`;
        if (lastEventId > 0) headers["Last-Event-ID"] = String(lastEventId);

        const qs = sessionId ? `?sessionId=${encodeURIComponent(sessionId)}` : "";
        const res = await fetch(`/api/events${qs}`, {
          headers,
          credentials: "same-origin",
          signal: controller.signal
        });

        if (res.status === 401) {
          onStatusChange?.(false);
          unauthorizedHandler?.();
          return;
        }
        if (!res.ok || !res.body) {
          throw new Error(`SSE_HTTP_${res.status}`);
        }

        backoffMs = 1000;
        onStatusChange?.(true);

        const reader = res.body.getReader();
        const decoder = new TextDecoder("utf-8");
        let buf = "";

        while (!stopped) {
          const { value, done } = await reader.read();
          if (done) break;
          buf += decoder.decode(value, { stream: true });
          while (true) {
            const sep = buf.indexOf("\n\n");
            if (sep < 0) break;
            const block = buf.slice(0, sep).trim();
            buf = buf.slice(sep + 2);
            if (!block || block.startsWith(":")) continue;

            let eventName = "message";
            let idVal = null;
            let dataRaw = "";
            for (const line of block.split("\n")) {
              if (line.startsWith("id:")) idVal = Number(line.slice(3).trim());
              else if (line.startsWith("event:")) eventName = line.slice(6).trim();
              else if (line.startsWith("data:")) dataRaw += (dataRaw ? "\n" : "") + line.slice(5).trim();
            }

            if (Number.isFinite(idVal) && idVal > 0) lastEventId = idVal;
            if (!dataRaw) continue;
            try {
              const payload = JSON.parse(dataRaw);
              if (eventName === "resync_required") {
                onResync?.(payload);
              } else {
                onEvent?.(eventName, payload);
              }
            } catch {}
          }
        }
      } catch {
        onStatusChange?.(false);
      }

      if (stopped) break;
      await new Promise((r) => setTimeout(r, backoffMs));
      backoffMs = Math.min(5000, backoffMs * 2);
    }
  }

  loop();

  return () => {
    stopped = true;
    try { controller?.abort(); } catch {}
  };
}
