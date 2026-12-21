import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { createAuthStore } from "../../main/assets/daemon/core/auth-store.mjs";
import { createSettingsStore } from "../../main/assets/daemon/core/settings-store.mjs";
import { ACCENT_PRESETS, DEFAULT_ACCENT_COLOR, buildAccentTokens, normalizeAccentHex } from "../../main/assets/daemon/web/src/theme.mjs";
import { DOCK_IDLE_HIDE_MS, shouldRevealDockOnSwipe } from "../../main/assets/daemon/web/src/dock-motion.mjs";

test("UI polish removes Xiaoai branding and spinning marquee, unifies translucent docks, and uses full-height push-aside drawer", () => {
  const indexHtml = fs.readFileSync(path.resolve("app/src/main/assets/daemon/web/index.html"), "utf8");
  const css = fs.readFileSync(path.resolve("app/src/main/assets/daemon/web/app.css"), "utf8");
  const appMjs = fs.readFileSync(path.resolve("app/src/main/assets/daemon/web/src/app.mjs"), "utf8");
  const chatView = fs.readFileSync(path.resolve("app/src/main/assets/daemon/web/src/views/ChatView.mjs"), "utf8");
  const systemView = fs.readFileSync(path.resolve("app/src/main/assets/daemon/web/src/views/SystemView.mjs"), "utf8");
  const mainActivity = fs.readFileSync(path.resolve("app/src/main/java/com/jarvis/app/MainActivity.kt"), "utf8");
  const overlayTheme = fs.readFileSync(path.resolve("app/src/main/java/com/jarvis/app/runtime/XiaoAiOverlayTheme.kt"), "utf8");

  for (const [name, content] of [
    ["index.html", indexHtml],
    ["app.css", css],
    ["app.mjs", appMjs],
    ["ChatView.mjs", chatView],
    ["MainActivity.kt", mainActivity]
  ]) {
    assert.ok(!content.includes("小爱"), `${name} should not contain 小爱 branding`);
    assert.ok(!content.toLowerCase().includes("xiaoai"), `${name} should not contain xiaoai identifiers`);
  }

  assert.ok(!css.includes("conic-gradient"), "spinning conic-gradient marquee should be removed");
  assert.ok(css.includes("ambientEdgeFadeOut"), "edge glow should fade out softly");

  assert.ok(!css.includes("#a855f7"), "bright purple #a855f7 should not remain in default CSS");
  assert.ok(!css.includes("#7c5cff"), "bright purple #7c5cff should not remain in default CSS");
  assert.ok(!overlayTheme.includes("A855F7"), "bright purple should be removed from native overlay rim");
  assert.ok(css.includes("--accent-strong: #b8336a"), "default theme accent should be restrained magenta");

  assert.ok(css.includes("--btn-radius"), "unified button radius token should exist");
  assert.ok(css.includes("--tile-radius"), "unified tile radius token should exist");
  assert.ok(css.includes("--motion-spring"), "unified spring easing token should exist");
  assert.ok(css.includes("--press-scale"), "unified press scale token should exist");
  const pressScaleUses = (css.match(/var\(--press-scale\)/g) || []).length;
  assert.ok(pressScaleUses >= 8, `expected unified --press-scale across buttons and tiles (found ${pressScaleUses})`);

  assert.ok(css.includes("--dock-bg"), "unified dock background token should exist");
  assert.ok(css.includes("--dock-blur"), "unified dock blur token should exist");
  const dockBgUses = (css.match(/background:\s*var\(--dock-bg\)/g) || []).length;
  assert.ok(dockBgUses >= 5, `expected topbar, bottom-nav, rail-nav, chat-header-wrap, composer-shell to share --dock-bg (found ${dockBgUses})`);

  assert.ok(appMjs.includes('class="shell-stage"'), "app.mjs should wrap stage in .shell-stage for push-aside effect");
  assert.ok(appMjs.includes("drawerOpen ? \"drawer-open\" : \"\""), "app.mjs should toggle .drawer-open on .app-shell");
  assert.ok(css.includes(".app-shell.drawer-open .shell-stage"), "CSS should slide .shell-stage right when drawer opens");
  assert.ok(css.includes("translateX(var(--drawer-w))"), "CSS should push stage right by --drawer-w");
  assert.ok(css.includes(".session-panel") && css.includes("top: 0;") && css.includes("bottom: 0;"), ".session-panel should span edge-to-edge vertically");

  assert.ok(systemView.includes("ACCENT_PRESETS"), "SystemView should render preset accent swatches");
  assert.ok(systemView.includes('type="color"'), "SystemView should expose custom accent color picker");

  const iconPath = path.resolve("app/src/main/res/drawable/jarvis_user_icon.png");
  const iconBytes = fs.readFileSync(iconPath);
  assert.ok(iconBytes.length > 10_000, "redesigned app icon PNG should exist and be non-empty");
  assert.deepEqual([...iconBytes.subarray(0, 8)], [0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a], "jarvis_user_icon.png must have valid PNG signature");
});

test("accentColor persists in settingsStore and builds dynamic CSS tokens", () => {
  assert.equal(DEFAULT_ACCENT_COLOR, "#b8336a");
  assert.ok(ACCENT_PRESETS.some((p) => p.hex === "#b8336a"));
  assert.equal(normalizeAccentHex(" #059669 "), "#059669");
  assert.equal(normalizeAccentHex("not-a-hex"), "#b8336a");

  const lightTokens = buildAccentTokens("#059669", true);
  assert.equal(lightTokens["--accent-strong"], "#059669");
  assert.equal(lightTokens["--accent"], "#059669");
  assert.equal(lightTokens["--accent-rgb"], "5, 150, 105");
  assert.ok(lightTokens["--user-bubble-bg"].startsWith("linear-gradient("));

  const darkTokens = buildAccentTokens("#059669", false);
  assert.equal(darkTokens["--accent-strong"], "#059669");
  assert.notEqual(darkTokens["--accent"], "#059669");

  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "jarvis-accent-"));
  try {
    const authStore = createAuthStore(tmpDir);
    const settingsStore = createSettingsStore(tmpDir, authStore);
    assert.equal(settingsStore.getSettings().accentColor, "#b8336a");

    const updated = settingsStore.updateSettings({ accentColor: "#0891B2" });
    assert.equal(updated.accentColor, "#0891b2");

    const rejected = settingsStore.updateSettings({ accentColor: "invalid-color" });
    assert.equal(rejected.accentColor, "#0891b2");
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test("dock auto-hide timers and swipe reveal thresholds work as expected", () => {
  assert.equal(DOCK_IDLE_HIDE_MS, 3000);
  assert.equal(shouldRevealDockOnSwipe({ dx: 0, dy: -40, durationMs: 60 }), false, "short swipe should not reveal dock");
  assert.equal(shouldRevealDockOnSwipe({ dx: 0, dy: -100, durationMs: 450 }), false, "slow swipe should not reveal dock");
  assert.equal(shouldRevealDockOnSwipe({ dx: 0, dy: -120, durationMs: 140 }), true, "fast long swipe should reveal dock");
  assert.equal(shouldRevealDockOnSwipe({ dx: 110, dy: 20, durationMs: 150 }), true, "fast horizontal swipe should reveal dock");

  const css = fs.readFileSync(path.resolve("app/src/main/assets/daemon/web/app.css"), "utf8");
  const appMjs = fs.readFileSync(path.resolve("app/src/main/assets/daemon/web/src/App.mjs"), "utf8");
  const chatView = fs.readFileSync(path.resolve("app/src/main/assets/daemon/web/src/views/ChatView.mjs"), "utf8");

  assert.ok(css.includes(".bottom-nav.collapsed"), "CSS should collapse bottom-nav smoothly");
  assert.ok(css.includes(".chat-header-wrap.collapsed"), "CSS should tuck chat-header-wrap under topbar");
  assert.ok(css.includes(".app-shell.dock-hidden .composer-dock"), "composer-dock should drop down when bottom dock hides");
  assert.ok(css.includes(".topbar.session-collapsed::after"), "collapsed session bar should show subtle cue on topbar");
  assert.ok(appMjs.includes("onClick=${onTopbarClick}"), "topbar should toggle session bar visibility on click");
  assert.ok(appMjs.includes("shouldRevealDockOnSwipe"), "App.mjs should reveal bottom dock using swipe velocity/distance threshold");
  assert.ok(chatView.includes("sessionBarVisible"), "ChatView should bind session bar visibility class");
});

test("root viewport scroll lock and IME inset handling prevent composer/topbar drift", () => {
  const css = fs.readFileSync(path.resolve("app/src/main/assets/daemon/web/app.css"), "utf8");
  const chatView = fs.readFileSync(path.resolve("app/src/main/assets/daemon/web/src/views/ChatView.mjs"), "utf8");
  const appMjs = fs.readFileSync(path.resolve("app/src/main/assets/daemon/web/src/App.mjs"), "utf8");
  const mainActivity = fs.readFileSync(path.resolve("app/src/main/java/com/jarvis/app/MainActivity.kt"), "utf8");

  assert.ok(css.includes("html, body, #app") && css.includes("overflow: hidden;") && css.includes("overscroll-behavior: none;"), "root viewport must lock overflow");
  assert.ok(css.includes("position: fixed;") && css.includes("inset: 0;"), "html, body should be fixed to viewport");
  assert.ok(!css.includes("height: 100dvh;"), ".app-shell should use height: 100% instead of 100dvh to avoid Android WebView drift");
  assert.ok(!chatView.includes("scrollIntoView"), "ChatView must scroll .chat-messages container directly instead of scrollIntoView");
  assert.ok(chatView.includes("messagesRef"), "ChatView should scroll via messagesRef");
  assert.ok(appMjs.includes("composerFocusedRef") && appMjs.includes("window.scrollTo(0, 0)"), "App.mjs should hide dock on focus and guard window scroll offset");
  assert.ok(mainActivity.includes("WindowInsetsCompat.Type.ime()"), "MainActivity should handle IME insets");
  assert.ok(mainActivity.includes("root.setPadding(0, 0, 0, ime.bottom)"), "MainActivity should resize root container above keyboard");
});

test("bundled STZhongsong font and floating avatar cropper are wired", () => {
  const css = fs.readFileSync(path.resolve("app/src/main/assets/daemon/web/app.css"), "utf8");
  const serverMjs = fs.readFileSync(path.resolve("app/src/main/assets/daemon/core/server.mjs"), "utf8");
  const systemView = fs.readFileSync(path.resolve("app/src/main/assets/daemon/web/src/views/SystemView.mjs"), "utf8");
  const mainActivity = fs.readFileSync(path.resolve("app/src/main/java/com/jarvis/app/MainActivity.kt"), "utf8");
  const fontFile = path.resolve("app/src/main/assets/daemon/web/assets/fonts/STZHONGS.ttf");

  assert.ok(fs.existsSync(fontFile) && fs.statSync(fontFile).size > 5_000_000, "bundled STZHONGS.ttf must exist");
  assert.ok(css.includes('font-family: "STZhongsong"'), "app.css must declare @font-face for STZhongsong");
  assert.ok(css.includes('"STZhongsong", "华文中宋"'), "default typography must prioritize STZhongsong");
  assert.ok(serverMjs.includes('"font/ttf"'), "static server must serve .ttf with font/ttf MIME type");
  assert.ok(systemView.includes("crop-stage") && systemView.includes("saveFloatingAvatarCropped"), "SystemView must expose circular avatar cropper");
  assert.ok(mainActivity.includes("pickFloatingAvatarImage") && mainActivity.includes("saveFloatingAvatarCropped"), "MainActivity must bridge album picker and cropped avatar save");
});
