# Jarvis changelog

## 0.0.18

### Companion Routing, Continuity, QQ Hybrid Hosting & Bundled Skills
- **OpenClaw Smart Chat/Action Split (`turn-router.mjs`)**: Keeps OpenClaw enabled while automatically splitting each turn into `chat_only` (fast direct LLM), `action_only` (OpenClaw), or `mixed` (fast Phase 1 reply + Phase 2 `openclaw_action` execution), with a `smartSplitEnabled` toggle in Web Console Settings.
- **Plot & Time-Reminder Continuity**: Separates unilateral ambient bubbles/proactive/scheduler reminders from main-plot history in `context-builder.mjs` and `ChatView.mjs` (`.msg.ambient-note`), defers idle/late-night reminders during active dialogue (`ButlerEventHub.shouldDeferForActiveDialogue` / `ProactiveAssistantManager`), clears stale foreground app state when returning to Jarvis, and delays due scheduled runs while streaming.
- **QQ Hybrid Hosting & Anti-Risk-Control (`NapCatOneBotBridge`)**: Dedicated NapCat OneBot QQ channel with real online tracking, 30-min offline-flap circuit breaker, 10-min login rate limit, VPN guard, 90s warmup quiet window, global outbound rate limits, and mutual exclusion against QQ virtual-display takeover.
- **System Health & Memory Stability**: Added `SystemHealthManager` + `system-health-care` skill for RAM/CPU load awareness and safe memory trimming, raised OpenClaw `NODE_OPTIONS` heap limit (`512 MB`) to eliminate OOM crash loops, and hardened workspace file tool schemas/alias normalization (`invalid_path` fix).
- **Simplified 3-Tab Web UI & Landscape Polish**: Streamlined Web Console to `对话 / 伴侣 / 设置` with read-only Memory & Workspace viewers inside Companion and responsive phone-landscape layout.
- **Complete Bundled Skills & Runtime Sync**: Updated `BootstrapController.installAndroidCompatibility()` to recursively sync all bundled `openclaw/overrides` (including `anti-stall-progression`, `credit-claiming-praise`, `qq-hybrid-hosting`, `system-health-care`, `jarvis-plugin`, and `fs-safe` Android compatibility patches) alongside the embedded Node 24.18 + OpenClaw 2026.9.7 runtime.

## 0.0.17

### Runtime, Companion & Automation Upgrades
- **Jarvis Daemon v2 (`127.0.0.1:18790`) + Web Console**: Persistent SSE event bus, L0–L4 persona/state/memory/integrity engines, session workspaces, mid-run steering, and LAN/Tailscale remote web console.
- **Floating Assistant Self-Healing & Real-Time Sync**: Fixed `:daemon` unguarded stream crashes, added automatic `FloatingAssistantService` & accessibility recovery, streaming bubble sync, and overlay isolation for background proactive tasks.
- **Built-in AI Browser & Real-Time Search**: Added `AiBrowserActivity` + `JarvisWebBrowserManager` (silent background WebView search/read/click shared with interactive foreground browser UI) and `web-search.mjs` (Tavily / Brave / Serper / custom API + browser fallback).
- **Screen-Off Auto-Browse & Account Takeover**: Added `PARTIAL_WAKE_LOCK` leases and screen-off display recovery in `VirtualDisplayController` and `ChatGuard24hManager` so background video auto-browsing, virtual-screen account takeover, and `RemoteInput` message replies continue seamlessly while the physical screen is off.
- **Unsaved File Auto-Save + AI-Dynamic Praise Popup (`UnsavedFileGuard`)**: Detects unsaved-close confirmation dialogs via accessibility, auto-clicks Save, and wakes the AI with `credit-claiming-praise` Skill (plus AI-editable `jarvis_persona_prompts` `update_unsaved_save_prompts` fallback templates) to claim credit in-character.
- **Anti-Stall & Direct Progression Skill (`anti-stall-progression`)**: Bundled `SKILL.md` for both OpenClaw and Daemon, runtime 0-token stall/confirmation-loop detector in `integrity-monitor.mjs` & `context-builder.mjs`, and cleaned stock `AGENTS.md` / `USER.md` / `SOUL.md` workspace directives.

### Theme lineup: `mist_night` (雾夜缠影)

- Fine-tune `deep_night` (深海夜航) and `ink_moon` (水墨山月); reduce the sweetness of `sakura_night` (樱夜校园); move `paper_minimal` (纸感极简) onto the cold-mist light palette.
- Remove `morning_bento` and add `mist_night` (雾夜缠影) with a glass/frost/breathing global look.

### mist_night illustration pipeline v3

- Generate with NoobAI-XL plus the add-detail-xl LoRA at 0.5, hires 1.25x, 32 steps / CFG 6 / DPM++ 2M Karras, clip_skip 2; raise tint from 0.08 to 0.16 for tone blending; unlock the mist boundary prompts (personal use only).
- Keep sources in `artwork/themes-v2/mist_night`, pack webp output to `app/src/main/res/drawable-nodpi`, and gate assets with `artwork/themes-v2/verify_assets.ps1` (`BUDGET_ALL_OK`).

### Two-crop dual illustration mechanism

- Ship each task illustration twice: `task_wide` (1536x640 two-person composition) for landscape and `task_tall` (pure crop of the right third, 480x640) for portrait — one artwork per task, zero stretching.

### mist_night screens rebuilt from the three design mockups

- Chat screen: hero card plus glass input card plus glass capsule bottom bar; the 5 tabs are unchanged.
- Task screen: responsive landscape/portrait layout, illustration only in the empty state, and a read-only Preflight check panel whose 5 rows deep-link to system settings.
- Settings screen: avatar card plus floating-bubble feature card.

## 0.0.15

- Add the DSH-style chat layout with message-level edit, undo, and branch actions.
- Add workspace-grouped conversation navigation with collapsible groups and a landscape side rail toggle.
- Add an in-composer reasoning depth menu (`off` through `max`).
- Fix floating assistant chat focus and accessibility progress presentation.
- Add an in-chat quick toolbox for voice transcription and optional development/media commands.
- Add CMake, Clang, Ninja, Make, FFmpeg/FFprobe, Python, Git, curl, Wget, jq, OpenSSL, SQLite, tar, unzip, zip, Node.js and Rust command detection with Termux installation requests.
- Add Chinese voice-to-text input through the Android speech recognition service; recognized text stays in the composer for review before sending.
- Include installed tool availability and Termux launch guidance in the assistant's per-turn context.
- Expose catalogued command execution to OpenClaw through `jarvis_runtime_tools`, with quoted arguments, current-user Termux paths, exit codes and timeouts.

## 0.0.14

- Add an OpenClaw plugin manager that imports self-contained JavaScript plugin ZIPs, lists installed plugins, and supports enable, disable, and uninstall with Gateway reloads.
- Add AI-generated plugin drafts that can be reviewed and edited before installation; generated plugins remain disabled until explicitly enabled.
- Persist conversations across navigation and app restarts; add real conversation selection, new conversations, branches, edit-and-resend, and undo of the latest chat turn.
- Add an optional LAN/Tailscale remote console with pairing, revocable browser access, and a separate device-control permission.
- Serialize local chat, automation, and remote task execution so only one task drives the accessibility service at a time.
- Add notification-triggered automation rules, operation memory, accessibility startup controls, and refreshed anime themes.
- Update the embedded OpenClaw Android compatibility layer and device bridge.

Plugin ZIPs must be reviewed before enabling. OpenClaw plugins execute in the Gateway process and are not isolated by a process sandbox.

## 0.0.1–0.0.2

See the existing GitHub Releases for the initial Android builds.
