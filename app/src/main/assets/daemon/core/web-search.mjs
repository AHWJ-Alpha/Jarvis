const VALID_ENGINES = new Set(["bing", "baidu", "duckduckgo", "google"]);

export function normalizeSearchEngine(engine) {
  const clean = String(engine || "").trim().toLowerCase();
  return VALID_ENGINES.has(clean) ? clean : "bing";
}

export function buildSearchUrl(query, engine = "bing") {
  const q = encodeURIComponent(String(query || "").trim());
  switch (normalizeSearchEngine(engine)) {
    case "baidu":
      return `https://www.baidu.com/s?wd=${q}`;
    case "duckduckgo":
      return `https://html.duckduckgo.com/html/?q=${q}`;
    case "google":
      return `https://www.google.com/search?q=${q}`;
    default:
      return `https://cn.bing.com/search?q=${q}`;
  }
}

export function inferSearchProvider(provider, apiKey, baseUrl) {
  const p = String(provider || "auto").trim().toLowerCase();
  if (p && p !== "auto") return p;
  const key = String(apiKey || "").trim();
  const url = String(baseUrl || "").trim().toLowerCase();
  if (url) {
    if (url.includes("tavily")) return "tavily";
    if (url.includes("brave")) return "brave";
    if (url.includes("serper")) return "serper";
    return "custom";
  }
  if (key.startsWith("tvly-")) return "tavily";
  if (key.startsWith("BSA")) return "brave";
  return key ? "tavily" : "browser";
}

function normalizeResults(rawList, maxCount) {
  if (!Array.isArray(rawList)) return [];
  const out = [];
  for (const item of rawList) {
    if (!item || typeof item !== "object") continue;
    const title = String(item.title || item.name || "").trim();
    const url = String(item.url || item.link || item.href || "").trim();
    const snippet = String(item.snippet || item.content || item.description || "").trim();
    if (!url && !title) continue;
    out.push({
      title: title.slice(0, 200),
      url: url.slice(0, 1000),
      snippet: snippet.slice(0, 500)
    });
    if (out.length >= maxCount) break;
  }
  return out;
}

export async function executeWebSearch({
  query,
  provider = "auto",
  baseUrl = "",
  apiKey = "",
  engine = "bing",
  count = 6,
  fetchImpl = fetch
} = {}) {
  const cleanQuery = String(query || "").trim();
  const maxCount = Math.max(1, Math.min(10, Number(count) || 6));
  const cleanEngine = normalizeSearchEngine(engine);
  const searchUrl = buildSearchUrl(cleanQuery, cleanEngine);
  if (!cleanQuery) {
    return { ok: false, error: "query_required", useBrowserFallback: false, searchUrl };
  }

  const cleanKey = String(apiKey || "").trim();
  const cleanBase = String(baseUrl || "").trim().replace(/\/+$/, "");
  const resolved = inferSearchProvider(provider, cleanKey, cleanBase);
  if (resolved === "browser" || !cleanKey) {
    return {
      ok: false,
      useBrowserFallback: true,
      provider: "browser",
      engine: cleanEngine,
      searchUrl,
      reason: "no_api_key"
    };
  }

  try {
    let answer = "";
    let results = [];
    if (resolved === "tavily") {
      const endpoint = cleanBase || "https://api.tavily.com/search";
      const res = await fetchImpl(endpoint, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          api_key: cleanKey,
          query: cleanQuery,
          max_results: maxCount,
          include_answer: true
        }),
        signal: AbortSignal.timeout(12_000)
      });
      if (!res.ok) throw new Error(`tavily_http_${res.status}`);
      const json = await res.json();
      answer = String(json?.answer || "").trim();
      results = normalizeResults(json?.results, maxCount);
    } else if (resolved === "brave") {
      const endpoint = `${cleanBase || "https://api.search.brave.com/res/v1/web/search"}?q=${encodeURIComponent(cleanQuery)}&count=${maxCount}`;
      const res = await fetchImpl(endpoint, {
        method: "GET",
        headers: {
          Accept: "application/json",
          "X-Subscription-Token": cleanKey
        },
        signal: AbortSignal.timeout(12_000)
      });
      if (!res.ok) throw new Error(`brave_http_${res.status}`);
      const json = await res.json();
      results = normalizeResults(json?.web?.results, maxCount);
    } else if (resolved === "serper") {
      const endpoint = cleanBase || "https://google.serper.dev/search";
      const res = await fetchImpl(endpoint, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "X-API-KEY": cleanKey
        },
        body: JSON.stringify({ q: cleanQuery, num: maxCount }),
        signal: AbortSignal.timeout(12_000)
      });
      if (!res.ok) throw new Error(`serper_http_${res.status}`);
      const json = await res.json();
      answer = String(json?.answerBox?.answer || json?.answerBox?.snippet || "").trim();
      results = normalizeResults(json?.organic, maxCount);
    } else if (resolved === "custom" && cleanBase) {
      const res = await fetchImpl(cleanBase, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          Authorization: `Bearer ${cleanKey}`
        },
        body: JSON.stringify({ query: cleanQuery, q: cleanQuery, count: maxCount }),
        signal: AbortSignal.timeout(12_000)
      });
      if (!res.ok) throw new Error(`custom_search_http_${res.status}`);
      const json = await res.json();
      answer = String(json?.answer || "").trim();
      results = normalizeResults(json?.results || json?.items || json?.data, maxCount);
    } else {
      return {
        ok: false,
        useBrowserFallback: true,
        provider: resolved,
        engine: cleanEngine,
        searchUrl,
        reason: "unsupported_or_missing_base_url"
      };
    }

    return {
      ok: true,
      useBrowserFallback: false,
      source: `api:${resolved}`,
      provider: resolved,
      query: cleanQuery,
      answer,
      results
    };
  } catch (err) {
    return {
      ok: false,
      useBrowserFallback: true,
      provider: resolved,
      engine: cleanEngine,
      searchUrl,
      error: err?.message || "search_api_failed"
    };
  }
}
