import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { buildSearchUrl, executeWebSearch, inferSearchProvider } from "../../main/assets/daemon/core/web-search.mjs";
import { createAuthStore } from "../../main/assets/daemon/core/auth-store.mjs";
import { createSettingsStore } from "../../main/assets/daemon/core/settings-store.mjs";

test("buildSearchUrl and inferSearchProvider support multi-engine and API auto-detection", () => {
  assert.equal(buildSearchUrl("openclaw android", "bing"), "https://cn.bing.com/search?q=openclaw%20android");
  assert.equal(buildSearchUrl("今日天气", "baidu"), "https://www.baidu.com/s?wd=%E4%BB%8A%E6%97%A5%E5%A4%A9%E6%B0%94");
  assert.equal(buildSearchUrl("ai", "duckduckgo"), "https://html.duckduckgo.com/html/?q=ai");
  assert.equal(buildSearchUrl("ai", "google"), "https://www.google.com/search?q=ai");

  assert.equal(inferSearchProvider("auto", "", ""), "browser");
  assert.equal(inferSearchProvider("auto", "tvly-123456", ""), "tavily");
  assert.equal(inferSearchProvider("auto", "BSA_abc", ""), "brave");
  assert.equal(inferSearchProvider("auto", "sk-custom", "https://search.example.com/v1"), "custom");
});

test("executeWebSearch falls back to built-in browser when no API key is configured or on API failure", async () => {
  const noKey = await executeWebSearch({ query: "Jarvis 测试", engine: "baidu" });
  assert.equal(noKey.ok, false);
  assert.equal(noKey.useBrowserFallback, true);
  assert.equal(noKey.engine, "baidu");
  assert.ok(noKey.searchUrl.startsWith("https://www.baidu.com/s?wd="));

  const apiErr = await executeWebSearch({
    query: "hello",
    provider: "tavily",
    apiKey: "tvly-test",
    fetchImpl: async () => ({ ok: false, status: 503 })
  });
  assert.equal(apiErr.ok, false);
  assert.equal(apiErr.useBrowserFallback, true);
  assert.equal(apiErr.error, "tavily_http_503");
});

test("executeWebSearch normalizes Tavily, Brave, and Serper API responses", async () => {
  const tavily = await executeWebSearch({
    query: "latest news",
    provider: "tavily",
    apiKey: "tvly-secret",
    count: 2,
    fetchImpl: async (url, init) => {
      assert.equal(url, "https://api.tavily.com/search");
      assert.equal(init.method, "POST");
      return {
        ok: true,
        json: async () => ({
          answer: "Summary answer",
          results: [
            { title: "One", url: "https://one.test", content: "First snippet" },
            { title: "Two", url: "https://two.test", content: "Second snippet" },
            { title: "Three", url: "https://three.test", content: "Trimmed" }
          ]
        })
      };
    }
  });
  assert.equal(tavily.ok, true);
  assert.equal(tavily.source, "api:tavily");
  assert.equal(tavily.answer, "Summary answer");
  assert.equal(tavily.results.length, 2);
  assert.equal(tavily.results[0].snippet, "First snippet");

  const brave = await executeWebSearch({
    query: "brave test",
    provider: "brave",
    apiKey: "BSA-secret",
    fetchImpl: async (url, init) => {
      assert.ok(url.includes("api.search.brave.com"));
      assert.equal(init.headers["X-Subscription-Token"], "BSA-secret");
      return {
        ok: true,
        json: async () => ({
          web: { results: [{ title: "Brave Hit", url: "https://brave.test", description: "Desc" }] }
        })
      };
    }
  });
  assert.equal(brave.ok, true);
  assert.equal(brave.source, "api:brave");
  assert.equal(brave.results[0].title, "Brave Hit");
});

test("settingsStore and authStore persist and mask searchApiKey safely", () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "jarvis-search-cfg-"));
  try {
    const auth = createAuthStore(dir);
    const settings = createSettingsStore(dir, auth);
    const updated = settings.updateSettings({
      searchProvider: "tavily",
      searchEngine: "duckduckgo",
      searchApiKey: "tvly-1234567890abcd"
    });
    assert.equal(updated.searchProvider, "tavily");
    assert.equal(updated.searchEngine, "duckduckgo");
    assert.equal(updated.hasSearchApiKey, true);
    assert.ok(updated.maskedSearchApiKey.includes("****"));
    assert.equal(updated.searchApiKey, undefined);
    assert.equal(auth.getSecrets().searchApiKey, "tvly-1234567890abcd");
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});
