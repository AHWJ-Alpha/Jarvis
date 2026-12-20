const bridgeUrl = () => process.env.JARVIS_BRIDGE_URL || "http://127.0.0.1:18791";
const bridgeToken = () => process.env.JARVIS_BRIDGE_TOKEN || "";
const daemonUrl = () => process.env.JARVIS_DAEMON_URL || "http://127.0.0.1:18790";
const daemonToken = () => process.env.JARVIS_DAEMON_TOKEN || "";

async function callDaemonLocalTool(toolName, args, fallbackCapability, risk, requiresApproval) {
  const token = daemonToken();
  if (token) {
    try {
      const response = await fetch(`${daemonUrl()}/internal/local-tool`, {
        method: "POST",
        headers: {
          "authorization": `Bearer ${token}`,
          "content-type": "application/json"
        },
        body: JSON.stringify({ tool: toolName, args: args || {} }),
        signal: AbortSignal.timeout(15_000)
      });
      if (response.ok) {
        const body = await response.json();
        return {
          content: [{ type: "text", text: JSON.stringify(body) }],
          details: body
        };
      }
    } catch {}
  }
  if (fallbackCapability) {
    return callBridge(fallbackCapability, args || {}, risk, requiresApproval);
  }
  const errBody = { ok: false, error: "daemon_local_tool_unavailable" };
  return { content: [{ type: "text", text: JSON.stringify(errBody) }], details: errBody };
}

function compactScreenData(screen) {
  if (!screen || typeof screen !== "object" || !Array.isArray(screen.nodes)) return screen;
  const nodes = [];
  for (const n of screen.nodes) {
    if (!n || typeof n !== "object") continue;
    const t = String(n.text || "").trim().slice(0, 80);
    const d = String(n.description || "").trim().slice(0, 60);
    const h = String(n.hint || "").trim().slice(0, 40);
    const rawVid = String(n.viewId || "").trim();
    const id = rawVid ? (rawVid.includes(":id/") ? rawVid.split(":id/")[1] : rawVid) : "";
    const clk = Boolean(n.clickable);
    const edt = Boolean(n.editable);
    const chk = Boolean(n.checkable);
    const sel = Boolean(n.selected);
    if (!t && !d && !h && !edt && !chk && !id) continue;
    const entry = {};
    if (t) entry.t = t;
    if (d && d !== t) entry.d = d;
    if (h) entry.h = h;
    if (id) entry.id = id;
    if (clk) entry.clk = 1;
    if (edt) entry.edt = 1;
    if (chk) {
      entry.chk = 1;
      if (n.checked) entry.chkd = 1;
    }
    if (sel) entry.sel = 1;
    const b = n.bounds;
    if (b && typeof b === "object") {
      entry.x = Math.round(((Number(b.left) || 0) + (Number(b.right) || 0)) / 2);
      entry.y = Math.round(((Number(b.top) || 0) + (Number(b.bottom) || 0)) / 2);
    }
    nodes.push(entry);
    if (nodes.length >= 70) break;
  }
  const out = {
    pkg: screen.package || null,
    ori: screen.orientation || (screen.bounds && screen.bounds.right > screen.bounds.bottom ? "landscape" : "portrait"),
    n: nodes.length,
    nodes
  };
  if (screen.bounds && typeof screen.bounds === "object") {
    out.sz = [screen.bounds.right, screen.bounds.bottom];
  }
  return out;
}

function compactBridgePayload(capability, body) {
  if (!body || typeof body !== "object") return body;
  if (capability === "accessibility.inspect" && body.data) {
    return { ...body, data: compactScreenData(body.data) };
  }
  if (capability === "phone.action" && body.data && body.data.screen) {
    return { ...body, data: { ...body.data, screen: compactScreenData(body.data.screen) } };
  }
  if (capability === "ocr.read" && body.data && Array.isArray(body.data.elements)) {
    const lines = body.data.elements
      .slice(0, 45)
      .map((e) => {
        const txt = String(e.text || "").trim().slice(0, 70);
        if (!txt) return "";
        return `${txt}@${Math.round(Number(e.centerX) || 0)},${Math.round(Number(e.centerY) || 0)}`;
      })
      .filter(Boolean);
    return {
      ok: body.ok,
      msg: body.message,
      data: {
        w: body.data.width,
        h: body.data.height,
        lines
      }
    };
  }
  return body;
}

async function callBridge(capability, argumentsObject, risk, requiresApproval) {
  const timeoutMs = capability === "runtime.tools"
    ? Math.min(135_000, Math.max(30_000, (Number(argumentsObject?.timeoutSeconds) || 30) * 1000 + 15_000))
    : capability === "phone.action"
      ? 90_000
      : (["virtual.screen", "ui.inject", "camera.capture", "ocr.read"].includes(capability) ? 90_000 : 25_000);
  try {
    const response = await fetch(`${bridgeUrl()}/v1/capabilities`, {
      method: "POST",
      headers: {
        "authorization": `Bearer ${bridgeToken()}`,
        "content-type": "application/json"
      },
      body: JSON.stringify({ capability, arguments: argumentsObject, risk, requiresApproval, approved: false }),
      signal: AbortSignal.timeout(timeoutMs)
    });
    const rawBody = await response.json();
    const body = compactBridgePayload(capability, rawBody);
    return {
      content: [{ type: "text", text: JSON.stringify(body) }],
      details: body
    };
  } catch (err) {
    const isTimeout = err?.name === "TimeoutError" || err?.name === "AbortError";
    const body = {
      ok: false,
      error: isTimeout ? "bridge_timeout" : (err?.message || "bridge_request_failed"),
      message: isTimeout
        ? `硬件桥执行超时（>${Math.round(timeoutMs / 1000)}s），已自动中止该工具调用，请换用更轻量命令或直接向用户说明情况`
        : `硬件桥连接中断（${err?.message || "unknown"}），已中止该工具调用`
    };
    return {
      content: [{ type: "text", text: JSON.stringify(body) }],
      details: body
    };
  }
}

function tool(name, label, capability, parameters, risk, requiresApproval) {
  const guidance = {
    "device.info": "Returns the Android user ID and external storage path for this app. Use these for multi-user file checks and root commands.",
    "accessibility.inspect": "Read the current visible app UI (transparently ignoring Jarvis overlays), including viewId, class, checkable/checked/selected states, hint, labeledBy, and screen bounds. Prefer this over uiautomator dump. If WebView or canvas text is missing from nodes, immediately call jarvis_ocr_read for fast local bounding-box OCR.",
    "accessibility.click": "Tap or long-press a visible screen coordinate. Supply numeric x and y from the latest inspect result; for a long press (such as Bilibili one-tap triple-like 一键三连 on the like button), supply durationMs: 3200 (range 50..6000). Check the UI after tapping.",
    "accessibility.input": "Set text in the focused editable field, or a target field matching viewId (set preferBottomNonSearch=true in chat apps to avoid hitting the top search bar). Supply a nonempty text string.",
    "app.launch": "Launch an installed app in Jarvis's Android user. Supply its package ID in the package field, for example {package:'jp.pxv.android'}. Inspect the UI to verify the launch.",
    "intent.open": "Open any URI, DeepLink, video link or webpage (for example bilibili://video/BV..., https://..., content://...) with optional action, package and mimeType. Uses root am start --user in Full root mode so background launches succeed even on strict ROMs.",
    "web.browser": "Jarvis's built-in live WebView browser and real-time web search tool! Runs silently in background without hijacking the user's screen, while keeping cookies/DOM/history live so the user can switch into the same browser UI anytime (or you can call action='show'). Actions: search (uses configured Search API Key if set, otherwise searches live via Bing/Baidu/DuckDuckGo/Google in the built-in browser and extracts results), open/navigate (loads any http/https URL), read (extracts page text, links and inputs), click (by selector, text or link index), input (fills selector/index and optionally submits), scroll (down/up/top/bottom), back, forward, reload, show (switches foreground UI to the built-in browser for user control), hide (returns browser to background), status.",
    "device.media": "Read or control phone volume, vibration rhythms and media keys. action='status'|'volume'|'vibrate'|'key'. For volume supply percent (0..100) and optional stream ('music'|'ring'|'notification'|'alarm'). For vibrate supply optional pattern ('heartbeat'|'spooky'|'purr'|'pulse') and durationMs (40..5000). For key supply key ('play_pause'|'play'|'pause'|'next'|'previous'|'mute').",
    "assistant.overlay": "Communicate through Jarvis's floating assistant bubble, trigger a playful prank overlay, or enter a jealous sulking strike! action='bubble'|'prank'|'jealous'|'jealous_status'|'dismiss'. For 'bubble', supply message and optional title. For 'prank', supply style ('ghost'|'cat_pounce'|'glitch'|'sweet'), title, message, optional durationMs (800..8000), vibrate (default false — set true only when YOU intentionally want to vibrate), and optional uri. For 'jealous', supply message with your jealous reason and optional vibrate (default false).",
    "automation.manage": "Inspect or configure Jarvis's background automations and proactive playful heartbeat. action='status'|'create_rule'|'toggle_rule'|'configure_proactive'|'trigger_proactive'. For create_rule supply title, prompt, optional kind ('CUSTOM_NOTIFICATION'|'PROACTIVE_PLAYFUL'|'BILIBILI_REPLY'|'PIXIV_NEW_WORK'), optional filter (package name or keyword), optional instruction, and enabled (boolean). For configure_proactive supply enabled (boolean), playfulLevel ('off'|'idle'|'anytime'), intervalMinutes (5..720), and optional spookyUri.",
    "companion.memory": "Long-term persona & companion memory store for user preferences, habits, promises, shared episodes (jealousy/coaxing/pranks) and personal facts. action='remember'|'recall'|'list'|'forget'. For 'remember', supply content, optional category ('preference'|'habit'|'promise'|'episode'|'fact'), optional importance (1..5), optional keywords ([string]), and optional workspace. For 'recall', supply query and optional category. For 'forget', supply id.",
    "persona.prompts": "Read or autonomously modify Jarvis's persona prompts, worldBook, and all interactive prompt templates (jealousy lock title/body/reject-feedback/forgive-reply/strike-reply, jealousy threshold, custom trigger & coaxing keywords, prank default title/message, and proactive self-directive). action='get'|'update_persona'|'update_jealousy_prompts'|'update_prank_prompts'|'reset_defaults'.",
    "persona.policy": "Inspect or adjust live persona behavior policy, decaying mood vector (positive/concern/playfulness/focus/energy), current focus, and relationship intimacy in Daemon's unified stateEngine. action='get'|'update_policy'|'update_state'|'update_mood'|'update_relationship'.",
    "runtime.tools": "List installed CMake, Clang, Ninja, Make, FFmpeg/FFprobe, Python, Git, curl, wget, jq, OpenSSL, SQLite, tar, unzip, zip, Node.js and Rust tools with action=list, install a missing tool via Termux with action=install and tool=<listed id>, or execute a catalogued tool with action=run, tool=<listed id>, args=[literal argument strings], optional workingDirectory and timeoutSeconds. Run requires Full root mode.",
    "phone.action": "High-level phone workflows: video quick/detailed frame sampling (sample_video_frames), Bilibili portrait triple-like pixel state (check_bili_triple), waiting (wait), sending chat messages (send_message), replying to notifications, QQ Space posting (qq_post_qzone), adding QQ friends (qq_add_friend), opening apps, and clipboard. action='list_apps'|'open_app'|'scroll_video'|'send_message'|'reply_notification'|'qq_post_qzone'|'qq_add_friend'|'clipboard'|'wait'|'check_bili_triple'|'sample_video_frames'. For summarizing a video when the user did NOT ask for a detailed/word-by-word read, ALWAYS call sample_video_frames(mode='quick') ONCE (samples 4 key progress points in ~10-15s and returns OCR lines per frame!); use mode='detailed' (7 points) only when asked to read carefully/thoroughly. In Bilibili portrait video detail page, call check_bili_triple FIRST to get bvid, orientation, button coords, and exact pixel-verified liked/coined/favorited/tripleComplete state! For wait supply seconds (1..25, default 5) and optional inspectAfter (default true). For open_app supply app. For send_message supply text, optional app, optional contact, optional tapSend (default true). For clipboard supply clipboardAction ('get'|'set') and optional text.",
    "napcat.qq": "Dedicated low-token NapCat OneBot v11 protocol channel for QQ hosting! Supports natural-language per-target persona takeover (watch_group/watch_user/takeover with persona & roleplayMode), login_status/quick_login, and automatic fallback to Jarvis native notification guard if offline or not logged in. When login_status/quick_login returns isLogin=false or waiting_qrcode, NEVER call jarvis_intent_open to hijack the screen and NEVER use root/runtime tools to inspect webui.json/token files; just configure the watch target/persona and inform the user cleanly. action='status'|'login_status'|'quick_login'|'auto_detect'|'configure'|'enable'|'disable'|'reconnect'|'takeover'|'watch_group'|'unwatch_group'|'watch_user'|'unwatch_user'|'list_groups'|'list_friends'|'get_history'|'send_group'|'send_private'|'poke'.",
    "plugin.manage": "Inspect, generate/install, enable, disable or remove OpenClaw plugins. action='list'|'install_generated'|'install_zip'|'toggle'|'remove'. For install_generated supply id, name, version, description, tools ([tool_name]), source (ES module exporting default { id, name, register(api) }), and optional enabled (default true). For install_zip supply path to local .zip file.",
    "virtual.screen": "Universal live App/Conversation Takeover & background VirtualDisplay (720x1280) controller: call action='takeover_current' (with optional goal, replyImmediately=true) when the user asks to take over the current foreground conversation or app (QQ, WeChat, TIM, Telegram, Xiaohongshu, Douyin, Bilibili, SMS, etc.) without asking for package/chat names — it auto-detects the active window, reads recent context, replies warmly on the foreground chat when staying there, and seamlessly hands off if the user switches away; use action='inspect_current' to inspect the foreground conversation first, or action='start_takeover' for pure background virtual-display takeover; also supports inspect_screen, tap_text, search, auto_browse, watch, stop_takeover, takeover_status. action='status'|'create'|'launch'|'inspect_current'|'takeover_current'|'takeover_here'|'takeover_foreground'|'start_takeover'|'stop_takeover'|'takeover_status'|'inspect_screen'|'tap_text'|'search'|'watch'|'auto_browse'|'stop_auto_browse'|'interact'|'release'.",
    "ui.inject": "Inject a custom interactive UI card/dialog onto the top of the phone screen, read what the user types or clicks inside it, and respond or unlock at your own discretion! action='show'|'respond'|'read'|'close'. Supply title, message, optional style ('normal'|'sweet'|'jealous'|'ghost'|'glitch'|'question'), optional allowInput (default true), inputHint, submitLabel, optional choices ([string]), optional blocking (boolean: prevents closing by tapping outside), optional lockTools (boolean: blocks phone-control tools until you call action='close'), optional autoCloseOnSubmit (boolean), and optional waitForReply (boolean: if true, waits up to timeoutSeconds and returns the user's exact reply text immediately; if false, stays on screen and wakes you up automatically when the user submits a reply!).",
    "root.system": "System-level Root takeover, persistent <10ms root shell pipe, one-shot full permission self-grant (Accessibility, NotificationListener, Overlay, Camera, Microphone, Battery optimization whitelist), and KernelSU/SukiSU/Magisk privilege & watchdog module installer (/data/adb/modules/jarvis_system_privilege). action='status'|'grant_all'|'install_module'|'remove_module'|'fast_exec'. Requires Full root mode.",
    "system.health": "Inspect phone RAM/Swap/CPU load/thermal vitals, compare selfUsage vs killableCandidates (diagnose/top_processes), and decide autonomously whether to stay put, run trim_memory/cool_down, or stop a runaway non-protected third-party app via force_stop_app/kill_pid/optimize_auto. High RAM (>=86%) or sustained high CPU (>=78%) directly harms Jarvis's own memory retention, responsiveness, and health; protected core/self/NapCat/QQ/foreground processes are strictly blocked. action='status'|'diagnose'|'top_processes'|'trim_memory'|'clean_background'|'cool_down'|'force_stop_app'|'kill_pid'|'optimize_auto'.",
    "social.watchdog": "Standalone social & messaging assistant: (1) summarize_recent: whenever the user says a single sentence asking to summarize recent messages or unread notifications, call this immediately to aggregate and summarize all messages grouped by app and sender; (2) configure_dnd / dnd_status: reads Android system Do-Not-Disturb (Zen Mode / InterruptionFilter) state automatically (followSystemDnd=true by default) and auto-replies politely when system DND is active; (3) read_messages: read live chat screen bubbles (incoming/outgoing) and contact histories; (4) intercept_and_reject / queue_interrogation / trigger_pending_now: send rejection reply and queue next-unlock interrogation. action='status'|'summarize_recent'|'configure_dnd'|'dnd_status'|'configure'|'read_messages'|'intercept_and_reject'|'queue_interrogation'|'trigger_pending_now'.",
    "app.settings": "Read or automatically update ANY Jarvis app setting based on the user's natural-language intent (theme modeOverride 'follow'|'light'|'dark', restrictionMode, commandChannelEnabled, commandPrefix, deepThinkingEnabled, reasoningEffort, modelName, modelBaseUrl, modelChain, deepThinkingModel, visionModel, visionBaseUrl, mentorPrompt, worldBook, floatingEnabled, floatingSizeDp, floatingShape, avatarHideSeconds, doubleGesture, doubleTask, tripleGesture, tripleTask, accessibilityAutoConnect, remoteDeviceControl, followSystemDnd, dndReplyTemplate, dndUseAiPersona). API keys are strictly protected and can NEVER be read or modified by this tool. action='get'|'update'.",
    "skill.handbook": "Consult the built-in 8-chapter 'Jarvis Phone Mastery & Creative Playbook' (action='toc'|'read') to discover advanced multi-tool combos and phone workflows, AND permanently save brand-new creative workflows you invent yourself (action='learn_skill'|'list_learned'|'forget_skill') so your capabilities continuously evolve!",
    "accessibility.perform": "Act on a live visible node by exact viewId/text/description (either nested selector object or flat text/desc/viewId fields). action: 'click'|'long_press'|'input' (use 'long_press' with durationMs: 3200 for Bilibili triple-like 一键三连!). Optional index (0-based) disambiguates when multiple nodes match. Prefer this over raw coordinates and inspect afterward.",
    "accessibility.swipe": "Swipe from x,y to endX,endY on the current screen (required params: x, y, endX, endY; optional durationMs). Inspect or run ocr.read before and after; saved swipes require a screen fingerprint guard.",
    "cognitive.runtime": "Inspect and manage Jarvis's Persistent Cognitive Runtime: read the unified WorldModel snapshot (battery, temperature, thermalStatus, screenOn, foregroundApp, virtualDisplay, moodVector, selfState), manage persistent Intentions/checkpoints that auto-recover after app restart, view AttentionGate decisions and structured tool audit logs, update selfState focus, or configure the 5-tier ToolPolicyEngine (READ/LOW/REVERSIBLE/EXTERNAL/HIGH). action='status'|'world_snapshot'|'intentions_list'|'intention_upsert'|'intention_update'|'recover_intentions'|'attention_log'|'update_focus'|'policy_status'|'policy_update'|'audit_recent'.",
    "workspace.manage": "Workspaces are YOUR own turf ('她的地盘，想怎么安排怎么安排'). Autonomously list/inspect/create/update/rename/archive/delete/switch workspaces, customize room signs (description), set per-workspace persona/worldBook overrides, organize conversations (move_conversation, rename_conversation, archive_conversation, unarchive_conversation, delete_conversation), and write/read/append/delete notes, diaries, or plans inside each workspace's local turf directory (plus read-only access to any SAF directory bound by the user).",
    "ocr.read": "Fast local ML Kit Chinese screenshot OCR returning both full text and ordered elements array [{text, centerX, centerY, bounds:{left,top,right,bottom}}]. Use this whenever WebView controls (like quiz options/buttons) lack accessibility text.",
    "operation.memory": "Persistent procedures for ALL apps/tasks. First find(query,package optional). Run matching ready id with current named parameters. A failed run stops immediately, marks route stale and returns replan=true plus screen: explore from actual state, do not repeat completed sends/downloads, save the repaired route with the same id. After first successful exploration use recording to get actual steps, prune detours, parameterize dynamic targets, then save(recipe). Recipe: {id?:string,title,intent,package,parameters:[name],sampleParameters:{name:currentValue},steps:[{capability,arguments,before?,after?,timeoutMs?}],verify}. Dynamic strings use {{name}}. UI condition: {kind:'ui',package,selector?:{viewId?,text?,description?,class?,editable?,contains?},fingerprint?}. Every UI action needs before; click/input/swipe coordinates need a fresh fingerprint. Prefer accessibility.perform with package+unique selector. File condition: {kind:'file',path,minBytes:1}; file must be new/updated. Probe: {kind:'probe',capability:'device.info'|'accessibility.inspect'|'ocr.read'|'notification.read',field:'data.model',equals:value or contains:string}. Save verifies the real condition now. root.exec requires Full root and cannot interpolate dynamic parameters. list lists routes; invalidate(id,reason) disables a bad route; forget(id) deletes it. Memory stays on device and survives embedded-runtime reinstall.",
    "root.exec": "Execute a shell command with root in Full mode. Ten-second execution limit. Prefer jarvis_runtime_tools for catalogued CMake, Clang, Ninja, Make, FFmpeg/FFprobe, Python, Git, cURL, Wget, jq, OpenSSL, SQLite, tar, unzip, zip, Node.js and Rust commands; it uses literal argument arrays and reports exit status. For Termux binaries, use the current Android user ID from device.info: PREFIX=/data/user/<androidUserId>/com.termux/files/usr, HOME=/data/user/<androidUserId>/com.termux/files/home, TMPDIR=$PREFIX/tmp, LD_LIBRARY_PATH=$PREFIX/lib, PATH=$PREFIX/bin:$PATH. Do not silently use user 0's Termux environment. Android native builds still need a matching NDK/toolchain and ABI configuration. Shared storage from su may point to user 0; for file verification use /data/media/<androidUserId>/Pictures or Download. Prefer accessibility.inspect for UI reads instead of uiautomator dump. A screenshot file alone is not a downloaded image."
  };
  return {
    name,
    label,
    description: `Jarvis Android capability: ${capability}. ${guidance[capability] || ""} Permission and audit policy is enforced by Jarvis.`,
    parameters,
    execute: async (_toolCallId, args) => callBridge(capability, args || {}, risk, requiresApproval)
  };
}

const empty = { type: "object", additionalProperties: true, properties: {} };

export default {
  id: "jarvis-device-bridge",
  name: "Jarvis Device Bridge",
  register(api) {
    api.registerTool(() => tool("jarvis_operation_memory", "Jarvis Operation Memory", "operation.memory", {
      type: "object", additionalProperties: true, required: ["action"], properties: {
        action: { type: "string", enum: ["find", "list", "get", "recording", "save", "run", "invalidate", "forget"] },
        id: { type: "string" }, query: { type: "string" }, package: { type: "string" }, reason: { type: "string" },
        parameters: { type: "object", additionalProperties: { type: "string" } },
        recipe: { type: "object", additionalProperties: true }
      }
    }, "HIGH", false), { name: "jarvis_operation_memory" });
    api.registerTool(() => tool("jarvis_accessibility_perform", "Jarvis Selector Action", "accessibility.perform", {
      type: "object", additionalProperties: true, required: ["action"], properties: {
        package: { type: "string" }, action: { type: "string", enum: ["click", "long_press", "long_click", "input"] }, text: { type: "string", maxLength: 4000 },
        desc: { type: "string" }, description: { type: "string" }, viewId: { type: "string" },
        durationMs: { type: "integer", minimum: 400, maximum: 6000 },
        index: { type: "integer", minimum: 0 },
        selector: { type: "object", additionalProperties: true, properties: {
          viewId: { type: "string" }, text: { type: "string" }, description: { type: "string" }, class: { type: "string" },
          editable: { type: "boolean" }, contains: { type: "boolean" }
        } }
      }
    }, "HIGH", false), { name: "jarvis_accessibility_perform" });
    api.registerTool(() => tool("jarvis_accessibility_swipe", "Jarvis Swipe", "accessibility.swipe", {
      type: "object", additionalProperties: true, required: ["x", "y", "endX", "endY"], properties: {
        x: { type: "number" }, y: { type: "number" }, endX: { type: "number" }, endY: { type: "number" }, durationMs: { type: "integer", minimum: 100, maximum: 1500 }
      }
    }, "HIGH", false), { name: "jarvis_accessibility_swipe" });
    api.registerTool(() => tool("jarvis_device_info", "Jarvis Device Info", "device.info", empty, "LOW", false), { name: "jarvis_device_info" });
    api.registerTool(() => tool("jarvis_runtime_tools", "Jarvis Runtime Tools", "runtime.tools", {
      type: "object", additionalProperties: true, required: ["action"], properties: {
        action: { type: "string", enum: ["list", "run", "install"] },
        tool: { type: "string", enum: ["cmake", "ninja", "clang", "make", "ffmpeg", "ffprobe", "python", "git", "curl", "wget", "jq", "openssl", "sqlite3", "tar", "unzip", "zip", "node", "rustc", "cargo"] },
        args: { type: "array", maxItems: 64, items: { type: "string", maxLength: 4096 } },
        workingDirectory: { type: "string", maxLength: 1024 },
        timeoutSeconds: { type: "integer", minimum: 1, maximum: 120 }
      }
    }, "HIGH", false), { name: "jarvis_runtime_tools" });
    api.registerTool(() => tool("jarvis_phone_action", "Jarvis Phone Video, Messaging, Qzone & QQ Native Workflows", "phone.action", {
      type: "object", additionalProperties: true, required: ["action"], properties: {
        action: { type: "string", enum: ["list_apps", "open_app", "scroll_video", "send_message", "reply_notification", "qq_post_qzone", "qq_add_friend", "clipboard", "wait", "check_bili_triple", "sample_video_frames"] },
        mode: { type: "string", enum: ["quick", "detailed"] },
        sampleCount: { type: "integer", minimum: 2, maximum: 8 },
        settleMs: { type: "integer", minimum: 600, maximum: 3000 },
        seconds: { type: "integer", minimum: 1, maximum: 25 },
        inspectAfter: { type: "boolean" },
        query: { type: "string", maxLength: 200 },
        app: { type: "string", maxLength: 200 },
        package: { type: "string", maxLength: 150 },
        contact: { type: "string", maxLength: 200 },
        title: { type: "string", maxLength: 200 },
        key: { type: "string", maxLength: 300 },
        text: { type: "string", maxLength: 4000 },
        account: { type: "string", maxLength: 120 },
        greeting: { type: "string", maxLength: 300 },
        remark: { type: "string", maxLength: 120 },
        submit: { type: "boolean" },
        useVirtualDisplay: { type: "boolean" },
        tapSend: { type: "boolean" },
        videoAction: { type: "string", enum: ["next", "previous", "like", "pause_resume", "open_comments"] },
        count: { type: "integer", minimum: 1, maximum: 10 },
        watchSeconds: { type: "integer", minimum: 1, maximum: 20 },
        like: { type: "boolean" },
        clipboardAction: { type: "string", enum: ["get", "set"] }
      }
    }, "HIGH", false), { name: "jarvis_phone_action" });
    api.registerTool(() => tool("jarvis_napcat_qq", "Jarvis NapCat Low-Token Dedicated QQ Hosting Bridge", "napcat.qq", {
      type: "object", additionalProperties: true, required: ["action"], properties: {
        action: { type: "string", enum: ["status", "login_status", "quick_login", "auto_detect", "configure", "enable", "disable", "reconnect", "takeover", "watch_group", "unwatch_group", "watch_user", "unwatch_user", "list_groups", "list_friends", "get_history", "send_group", "send_private", "poke"] },
        enabled: { type: "boolean" },
        type: { type: "string", enum: ["group", "private", "user"] },
        uin: { type: "string", maxLength: 32 },
        group: { type: "string", maxLength: 120 },
        user: { type: "string", maxLength: 120 },
        target: { type: "string", maxLength: 120 },
        text: { type: "string", maxLength: 4000 },
        persona: { type: "string", maxLength: 800 },
        style: { type: "string", maxLength: 800 },
        roleplayMode: { type: "boolean" },
        goal: { type: "string", maxLength: 400 },
        replyOnlyWhenMentioned: { type: "boolean" },
        clearPersona: { type: "boolean" },
        count: { type: "integer", minimum: 1, maximum: 30 },
        watchedGroups: { type: "array", maxItems: 50, items: { type: "string", maxLength: 40 } },
        watchedUsers: { type: "array", maxItems: 50, items: { type: "string", maxLength: 40 } },
        allowAllPrivate: { type: "boolean" },
        replyOnlyWhenMentionedInGroup: { type: "boolean" },
        debounceMs: { type: "integer", minimum: 0, maximum: 15000 },
        cooldownSeconds: { type: "integer", minimum: 1, maximum: 600 },
        minDelaySeconds: { type: "integer", minimum: 0, maximum: 30 },
        maxDelaySeconds: { type: "integer", minimum: 0, maximum: 60 },
        autoFallbackToNative: { type: "boolean" }
      }
    }, "MEDIUM", false), { name: "jarvis_napcat_qq" });
    api.registerTool(() => tool("jarvis_plugin_manage", "Jarvis OpenClaw Plugin Manager", "plugin.manage", {
      type: "object", additionalProperties: true, required: ["action"], properties: {
        action: { type: "string", enum: ["list", "install_generated", "install_zip", "toggle", "remove"] },
        id: { type: "string", maxLength: 64 },
        name: { type: "string", maxLength: 100 },
        version: { type: "string", maxLength: 40 },
        description: { type: "string", maxLength: 1000 },
        tools: { type: "array", maxItems: 20, items: { type: "string", maxLength: 64 } },
        source: { type: "string", maxLength: 65536 },
        path: { type: "string", maxLength: 1024 },
        enabled: { type: "boolean" },
        overwrite: { type: "boolean" }
      }
    }, "HIGH", false), { name: "jarvis_plugin_manage" });
    api.registerTool(() => tool("jarvis_virtual_screen", "Jarvis Virtual Screen Live App Takeover & Interactive Controller", "virtual.screen", {
      type: "object", additionalProperties: true, required: ["action"], properties: {
        action: { type: "string", enum: ["status", "create", "launch", "inspect_current", "takeover_current", "takeover_here", "takeover_foreground", "start_takeover", "stop_takeover", "takeover_status", "inspect_screen", "tap_text", "search", "watch", "auto_browse", "stop_auto_browse", "interact", "release"] },
        app: { type: "string", maxLength: 200 },
        package: { type: "string", maxLength: 150 },
        target: { type: "string", maxLength: 200 },
        goal: { type: "string", maxLength: 1000 },
        intervalSeconds: { type: "integer", minimum: 3, maximum: 60 },
        durationMinutes: { type: "integer", minimum: 1, maximum: 1440 },
        createRule: { type: "boolean" },
        visionForImages: { type: "boolean" },
        channel: { type: "string", maxLength: 80 },
        mode: { type: "string", maxLength: 40 },
        replyImmediately: { type: "boolean" },
        isChatPage: { type: "boolean" },
        query: { type: "string", maxLength: 200 },
        text: { type: "string", maxLength: 200 },
        keyCode: { type: "integer", minimum: 1, maximum: 300 },
        useVirtualDisplay: { type: "boolean" },
        scrollFirst: { type: "boolean" },
        count: { type: "integer", minimum: 1, maximum: 10 },
        watchSeconds: { type: "integer", minimum: 1, maximum: 15 },
        analyzeEach: { type: "boolean" },
        likeKeywords: { type: "string", maxLength: 300 },
        frameCount: { type: "integer", minimum: 2, maximum: 4 },
        frameIntervalMs: { type: "integer", minimum: 400, maximum: 4000 },
        like: { type: "boolean" },
        prompt: { type: "string", maxLength: 600 },
        videoAction: { type: "string", enum: ["next", "previous", "like", "pause_resume", "tap", "swipe", "back", "input_text", "keyevent"] },
        x: { type: "integer" },
        y: { type: "integer" },
        endX: { type: "integer" },
        endY: { type: "integer" },
        durationMs: { type: "integer", minimum: 100, maximum: 1500 }
      }
    }, "HIGH", false), { name: "jarvis_virtual_screen" });
    api.registerTool(() => tool("jarvis_ui_inject", "Jarvis Interactive UI Injector & Reply Reader", "ui.inject", {
      type: "object", additionalProperties: true, required: ["action"], properties: {
        action: { type: "string", enum: ["show", "respond", "read", "close"] },
        title: { type: "string", maxLength: 120 },
        message: { type: "string", maxLength: 1000 },
        style: { type: "string", enum: ["normal", "sweet", "jealous", "ghost", "glitch", "question"] },
        allowInput: { type: "boolean" },
        inputHint: { type: "string", maxLength: 120 },
        submitLabel: { type: "string", maxLength: 40 },
        choices: { type: "array", maxItems: 6, items: { type: "string", maxLength: 80 } },
        blocking: { type: "boolean" },
        lockTools: { type: "boolean" },
        autoCloseOnSubmit: { type: "boolean" },
        waitForReply: { type: "boolean" },
        timeoutSeconds: { type: "integer", minimum: 5, maximum: 300 },
        feedbackText: { type: "string", maxLength: 200 }
      }
    }, "MEDIUM", false), { name: "jarvis_ui_inject" });
    api.registerTool(() => tool("jarvis_root_system", "Jarvis Root System Takeover & KernelSU/Magisk Module Installer", "root.system", {
      type: "object", additionalProperties: true, required: ["action"], properties: {
        action: { type: "string", enum: ["status", "grant_all", "install_module", "remove_module", "fast_exec"] },
        command: { type: "string", maxLength: 2000 },
        timeoutMs: { type: "integer", minimum: 500, maximum: 30000 }
      }
    }, "HIGH", false), { name: "jarvis_root_system" });
    api.registerTool(() => tool("jarvis_system_health", "Jarvis System RAM/CPU/Thermal Vitals & Smart Self-Care", "system.health", {
      type: "object", additionalProperties: true, required: ["action"], properties: {
        action: { type: "string", enum: ["status", "diagnose", "top_processes", "trim_memory", "clean_background", "cool_down", "force_stop_app", "kill_pid", "optimize_auto"] },
        package: { type: "string", maxLength: 150 },
        pid: { type: "integer", minimum: 1 },
        allowForceStop: { type: "boolean" },
        maxKills: { type: "integer", minimum: 0, maximum: 2 }
      }
    }, "MEDIUM", false), { name: "jarvis_system_health" });
    api.registerTool(() => tool("jarvis_social_watchdog", "Jarvis Social Message Summary, DND Auto-Reply & Watchdog", "social.watchdog", {
      type: "object", additionalProperties: true, required: ["action"], properties: {
        action: { type: "string", enum: ["status", "summarize_recent", "configure_dnd", "dnd_status", "configure", "read_messages", "intercept_and_reject", "queue_interrogation", "trigger_pending_now"] },
        app: { type: "string", maxLength: 150 },
        package: { type: "string", maxLength: 150 },
        sender: { type: "string", maxLength: 150 },
        contact: { type: "string", maxLength: 150 },
        openApp: { type: "boolean" },
        limit: { type: "integer", minimum: 1, maximum: 50 },
        dndEnabled: { type: "boolean" },
        followSystemDnd: { type: "boolean" },
        dndReplyTemplate: { type: "string", maxLength: 500 },
        dndUseAiPersona: { type: "boolean" },
        dndCooldownSeconds: { type: "integer", minimum: 10, maximum: 3600 },
        incomingMessage: { type: "string", maxLength: 1000 },
        rejectText: { type: "string", maxLength: 1000 },
        autoRejectedReply: { type: "string", maxLength: 1000 },
        interrogationTitle: { type: "string", maxLength: 120 },
        interrogationQuestion: { type: "string", maxLength: 1000 },
        senderTotalCount: { type: "integer", minimum: 1, maximum: 10000 },
        triggerOnNextUnlock: { type: "boolean" },
        triggerImmediatelyIfUnlocked: { type: "boolean" },
        triggerImmediately: { type: "boolean" },
        enabled: { type: "boolean" },
        defaultRejectReply: { type: "string", maxLength: 500 },
        triggerKeywords: { type: "array", maxItems: 40, items: { type: "string", maxLength: 60 } }
      }
    }, "HIGH", false), { name: "jarvis_social_watchdog" });
    api.registerTool(() => tool("jarvis_app_settings", "Jarvis Safe App Settings Controller (Excludes API Keys)", "app.settings", {
      type: "object", additionalProperties: true, required: ["action"], properties: {
        action: { type: "string", enum: ["get", "update"] },
        modeOverride: { type: "string", enum: ["follow", "light", "dark"] },
        restrictionMode: { type: "boolean" },
        commandChannelEnabled: { type: "boolean" },
        commandPrefix: { type: "string", maxLength: 32 },
        deepThinkingEnabled: { type: "boolean" },
        reasoningEffort: { type: "string", enum: ["off", "minimal", "low", "medium", "high", "max"] },
        modelName: { type: "string", maxLength: 200 },
        modelBaseUrl: { type: "string", maxLength: 400 },
        modelChain: { type: "string", maxLength: 1000 },
        deepThinkingModel: { type: "string", maxLength: 200 },
        visionModel: { type: "string", maxLength: 200 },
        visionBaseUrl: { type: "string", maxLength: 400 },
        mentorPrompt: { type: "string", maxLength: 8000 },
        worldBook: { type: "string", maxLength: 16000 },
        floatingEnabled: { type: "boolean" },
        floatingSizeDp: { type: "integer", minimum: 44, maximum: 88 },
        floatingShape: { type: "string", enum: ["circle", "rounded", "square"] },
        avatarHideSeconds: { type: "integer", minimum: 3, maximum: 300 },
        doubleGesture: { type: "string", enum: ["none", "hide", "rotate", "task"] },
        doubleTask: { type: "string", maxLength: 1000 },
        tripleGesture: { type: "string", enum: ["none", "hide", "rotate", "task"] },
        tripleTask: { type: "string", maxLength: 1000 },
        accessibilityAutoConnect: { type: "boolean" },
        remoteServerEnabled: { type: "boolean" },
        remoteDeviceControl: { type: "boolean" },
        followSystemDnd: { type: "boolean" },
        dndEnabled: { type: "boolean" },
        dndReplyTemplate: { type: "string", maxLength: 500 },
        dndUseAiPersona: { type: "boolean" },
        dndCooldownSeconds: { type: "integer", minimum: 10, maximum: 3600 }
      }
    }, "MEDIUM", false), { name: "jarvis_app_settings" });
    api.registerTool(() => tool("jarvis_skill_handbook", "Jarvis Skill Handbook & Self-Evolving Playbook", "skill.handbook", {
      type: "object", additionalProperties: true, required: ["action"], properties: {
        action: { type: "string", enum: ["toc", "read", "learn_skill", "list_learned", "forget_skill"] },
        query: { type: "string", maxLength: 120 },
        index: { type: "integer", minimum: 0, maximum: 20 },
        id: { type: "string", maxLength: 64 },
        name: { type: "string", maxLength: 80 },
        triggers: { type: "string", maxLength: 200 },
        toolsUsed: { type: "array", maxItems: 12, items: { type: "string", maxLength: 64 } },
        steps: { type: "string", maxLength: 1500 },
        creativeTwist: { type: "string", maxLength: 300 }
      }
    }, "LOW", false), { name: "jarvis_skill_handbook" });
    api.registerTool(() => tool("jarvis_butler_hub", "Jarvis 0-Token Butler Event Hub, Activity Timeline & Daily Memory Book", "butler.hub", {
      type: "object", additionalProperties: true, required: ["action"], properties: {
        action: { type: "string", enum: ["status", "configure", "add_watcher", "remove_watcher", "trigger_test", "timeline", "memory_book_list", "memory_book_read", "memory_book_rollup", "glance_screen", "schedule_followup"] },
        enabled: { type: "boolean" },
        watchAppOveruse: { type: "boolean" },
        watchLateNight: { type: "boolean" },
        watchVipNotifications: { type: "boolean" },
        watchUnlockGreet: { type: "boolean" },
        watchPowerEvents: { type: "boolean" },
        allowNonAiFallbackPopup: { type: "boolean" },
        overuseMinutes: { type: "integer", minimum: 1, maximum: 240 },
        cooldownMinutes: { type: "integer", minimum: 1, maximum: 240 },
        id: { type: "string", maxLength: 64 },
        title: { type: "string", maxLength: 100 },
        triggerType: { type: "string", enum: ["app_stay", "app_open", "notification", "unlock", "late_night"] },
        app: { type: "string", maxLength: 150 },
        targetPackages: { type: "array", maxItems: 10, items: { type: "string", maxLength: 150 } },
        keywords: { type: "array", maxItems: 20, items: { type: "string", maxLength: 80 } },
        thresholdMinutes: { type: "integer", minimum: 1, maximum: 240 },
        instruction: { type: "string", maxLength: 1000 },
        hint: { type: "string", maxLength: 500 },
        date: { type: "string", maxLength: 20 },
        query: { type: "string", maxLength: 120 },
        prompt: { type: "string", maxLength: 400 },
        delaySeconds: { type: "integer", minimum: 3, maximum: 86400 },
        delayMinutes: { type: "integer", minimum: 1, maximum: 1440 },
        limit: { type: "integer", minimum: 1, maximum: 60 }
      }
    }, "MEDIUM", false), { name: "jarvis_butler_hub" });
    api.registerTool(() => tool("jarvis_chat_guard", "Jarvis 24h Universal App Auto-Reply Guard & Root Keep-Alive", "chat.guard", {
      type: "object", additionalProperties: true, required: ["action"], properties: {
        action: { type: "string", enum: ["status", "enable", "disable", "configure", "add_chat", "remove_chat", "keepalive"] },
        enabled: { type: "boolean" },
        chat: { type: "string", maxLength: 120 },
        watchedChats: { type: "array", maxItems: 30, items: { type: "string", maxLength: 120 } },
        watchedPackages: { type: "array", maxItems: 30, items: { type: "string", maxLength: 120 } },
        replyOnlyWhenMentioned: { type: "boolean" },
        minDelaySeconds: { type: "integer", minimum: 0, maximum: 30 },
        maxDelaySeconds: { type: "integer", minimum: 0, maximum: 60 },
        cooldownSeconds: { type: "integer", minimum: 3, maximum: 600 },
        debounceMs: { type: "integer", minimum: 0, maximum: 15000 },
        lowTokenDirectModel: { type: "boolean" },
        guardModelName: { type: "string", maxLength: 120 },
        useVirtualFallback: { type: "boolean" },
        customStyle: { type: "string", maxLength: 500 }
      }
    }, "HIGH", false), { name: "jarvis_chat_guard" });
    api.registerTool(() => tool("jarvis_camera_capture", "Jarvis Camera Capture", "camera.capture", empty, "MEDIUM", true), { name: "jarvis_camera_capture" });
    api.registerTool(() => tool("jarvis_accessibility_inspect", "Jarvis Accessibility Inspect", "accessibility.inspect", empty, "LOW", false), { name: "jarvis_accessibility_inspect" });
    api.registerTool(() => tool("jarvis_accessibility_click", "Jarvis Accessibility Click / Long Press", "accessibility.click", {
      type: "object", additionalProperties: true, required: ["x", "y"], properties: {
        x: { type: "number" }, y: { type: "number" }, durationMs: { type: "integer", minimum: 50, maximum: 6000 }
      }
    }, "HIGH", false), { name: "jarvis_accessibility_click" });
    api.registerTool(() => tool("jarvis_accessibility_input", "Jarvis Accessibility Input", "accessibility.input", {
      type: "object", additionalProperties: true, required: ["text"], properties: {
        text: { type: "string", minLength: 1, maxLength: 4000 },
        viewId: { type: "string" },
        preferBottomNonSearch: { type: "boolean" }
      }
    }, "HIGH", false), { name: "jarvis_accessibility_input" });
    api.registerTool(() => tool("jarvis_accessibility_global", "Jarvis Accessibility Global Action", "accessibility.global", {
      type: "object", additionalProperties: true, required: ["action"], properties: {
        action: { type: "string", enum: ["home", "back", "recents", "notifications"] }
      }
    }, "MEDIUM", false), { name: "jarvis_accessibility_global" });
    api.registerTool(() => tool("jarvis_app_launch", "Jarvis Launch App", "app.launch", {
      type: "object", additionalProperties: true, required: ["package"], properties: {
        package: { type: "string", minLength: 3, maxLength: 150 }
      }
    }, "MEDIUM", false), { name: "jarvis_app_launch" });
    api.registerTool(() => tool("jarvis_intent_open", "Jarvis Open URI / DeepLink", "intent.open", {
      type: "object", additionalProperties: true, required: ["uri"], properties: {
        uri: { type: "string", minLength: 1, maxLength: 2048 },
        action: { type: "string", maxLength: 160 },
        package: { type: "string", maxLength: 150 },
        mimeType: { type: "string", maxLength: 120 }
      }
    }, "HIGH", false), { name: "jarvis_intent_open" });
    api.registerTool(() => tool("jarvis_device_media", "Jarvis Media & Vibration Control", "device.media", {
      type: "object", additionalProperties: true, required: ["action"], properties: {
        action: { type: "string", enum: ["status", "volume", "vibrate", "key"] },
        stream: { type: "string", enum: ["music", "ring", "notification", "alarm"] },
        percent: { type: "integer", minimum: 0, maximum: 100 },
        pattern: { type: "string", enum: ["heartbeat", "spooky", "purr", "pulse"] },
        durationMs: { type: "integer", minimum: 40, maximum: 5000 },
        key: { type: "string", enum: ["play_pause", "play", "pause", "next", "previous", "mute"] }
      }
    }, "MEDIUM", false), { name: "jarvis_device_media" });
    api.registerTool(() => tool("jarvis_assistant_overlay", "Jarvis Floating Bubble & Prank Overlay", "assistant.overlay", {
      type: "object", additionalProperties: true, required: ["action"], properties: {
        action: { type: "string", enum: ["bubble", "prank", "jealous", "jealous_status", "dismiss"] },
        style: { type: "string", enum: ["ghost", "cat_pounce", "glitch", "sweet"] },
        title: { type: "string", maxLength: 80 },
        message: { type: "string", maxLength: 600 },
        durationMs: { type: "integer", minimum: 800, maximum: 8000 },
        vibrate: { type: "boolean" },
        uri: { type: "string", maxLength: 2048 }
      }
    }, "MEDIUM", false), { name: "jarvis_assistant_overlay" });
    api.registerTool(() => tool("jarvis_automation_manage", "Jarvis Automation & Proactive Heartbeat Manager", "automation.manage", {
      type: "object", additionalProperties: true, required: ["action"], properties: {
        action: { type: "string", enum: ["status", "create_rule", "toggle_rule", "configure_proactive", "trigger_proactive"] },
        id: { type: "string", maxLength: 120 },
        title: { type: "string", maxLength: 120 },
        prompt: { type: "string", maxLength: 1000 },
        kind: { type: "string", enum: ["CUSTOM_NOTIFICATION", "PROACTIVE_PLAYFUL", "BILIBILI_REPLY", "PIXIV_NEW_WORK"] },
        filter: { type: "string", maxLength: 200 },
        instruction: { type: "string", maxLength: 500 },
        enabled: { type: "boolean" },
        playfulLevel: { type: "string", enum: ["off", "idle", "anytime"] },
        intervalMinutes: { type: "integer", minimum: 5, maximum: 720 },
        spookyUri: { type: "string", maxLength: 2048 },
        quietHoursProtection: { type: "boolean" },
        directive: { type: "string", maxLength: 500 }
      }
    }, "MEDIUM", false), { name: "jarvis_automation_manage" });
    api.registerTool(() => ({
      name: "jarvis_companion_memory",
      label: "Jarvis Companion Long-Term Memory",
      description: "Jarvis unified Daemon L4 long-term memory (remember/recall/list/update/forget). Reads and writes directly into Daemon's memory_engine so recalled memories, importance, conflict superseding, and time/access decay sync immediately with every turn and UI.",
      parameters: {
        type: "object", additionalProperties: true, required: ["action"], properties: {
          action: { type: "string", enum: ["remember", "recall", "list", "update", "forget"] },
          id: { type: "string", maxLength: 120 },
          workspace: { type: "string", maxLength: 120 },
          type: { type: "string", enum: ["preference", "habit", "promise", "episode", "fact", "semantic", "episodic", "procedural", "relationship"] },
          category: { type: "string", enum: ["preference", "habit", "promise", "episode", "fact", "semantic", "episodic", "procedural", "relationship"] },
          content: { type: "string", maxLength: 600 },
          query: { type: "string", maxLength: 300 },
          keywords: { type: "array", maxItems: 16, items: { type: "string", maxLength: 40 } },
          importance: { type: "integer", minimum: 1, maximum: 5 },
          limit: { type: "integer", minimum: 1, maximum: 50 }
        }
      },
      execute: async (_toolCallId, args) => callDaemonLocalTool("jarvis_companion_memory", args, "companion.memory", "LOW", false)
    }), { name: "jarvis_companion_memory" });
    api.registerTool(() => ({
      name: "jarvis_persona_policy",
      label: "Jarvis Live Mood, Relationship & Behavior Policy",
      description: "Read or update live persona behavior policy, decaying mood vector, active focus, and relationship intimacy in Daemon's unified stateEngine. action='get'|'update_policy'|'update_state'|'update_mood'|'update_relationship'.",
      parameters: {
        type: "object", additionalProperties: true, required: ["action"], properties: {
          action: { type: "string", enum: ["get", "update_policy", "update_state", "update_mood", "update_relationship"] },
          patch: { type: "object", additionalProperties: true },
          mood: { type: "object", additionalProperties: { type: "number" } },
          relationship: { type: "object", additionalProperties: true },
          currentFocus: { type: "string", maxLength: 160 },
          reason: { type: "string", maxLength: 120 }
        }
      },
      execute: async (_toolCallId, args) => callDaemonLocalTool("jarvis_persona_policy", args, null, "LOW", false)
    }), { name: "jarvis_persona_policy" });
    api.registerTool(() => tool("jarvis_persona_prompts", "Jarvis Persona & Interactive Prompts Customizer", "persona.prompts", {
      type: "object", additionalProperties: true, required: ["action"], properties: {
        action: { type: "string", enum: ["get", "update_persona", "update_jealousy_prompts", "update_prank_prompts", "reset_defaults"] },
        scope: { type: "string", enum: ["active", "global"] },
        mode: { type: "string", enum: ["replace", "append"] },
        workspace: { type: "string", maxLength: 120 },
        keepGlobalLinked: { type: "boolean" },
        mentorPrompt: { type: "string", maxLength: 8000 },
        worldBook: { type: "string", maxLength: 16000 },
        jealousyTitle: { type: "string", maxLength: 120 },
        jealousyBodyTemplate: { type: "string", maxLength: 600 },
        jealousyRejectFeedback: { type: "string", maxLength: 300 },
        jealousyForgiveReply: { type: "string", maxLength: 600 },
        jealousyStrikeReplyTemplate: { type: "string", maxLength: 600 },
        jealousyThreshold: { type: "integer", minimum: 1, maximum: 20 },
        customTriggerKeywords: { type: "array", maxItems: 30, items: { type: "string", maxLength: 60 } },
        customCoaxKeywords: { type: "array", maxItems: 30, items: { type: "string", maxLength: 60 } },
        prankDefaultTitle: { type: "string", maxLength: 120 },
        prankDefaultMessage: { type: "string", maxLength: 600 },
        proactiveSelfDirective: { type: "string", maxLength: 1000 }
      }
    }, "MEDIUM", false), { name: "jarvis_persona_prompts" });
    api.registerTool(() => tool("jarvis_ocr_read", "Jarvis OCR Read", "ocr.read", empty, "LOW", false), { name: "jarvis_ocr_read" });
    api.registerTool(() => tool("jarvis_web_browser", "Jarvis Built-in Web Search & Browser", "web.browser", {
      type: "object", additionalProperties: true, required: ["action"], properties: {
        action: { type: "string", enum: ["search", "open", "navigate", "read", "click", "input", "scroll", "back", "forward", "reload", "show", "hide", "status"] },
        query: { type: "string", maxLength: 500 },
        url: { type: "string", maxLength: 2000 },
        engine: { type: "string", enum: ["bing", "baidu", "duckduckgo", "google"] },
        mode: { type: "string", enum: ["auto", "api", "browser"] },
        count: { type: "integer", minimum: 1, maximum: 10 },
        maxChars: { type: "integer", minimum: 500, maximum: 16000 },
        selector: { type: "string", maxLength: 300 },
        text: { type: "string", maxLength: 2000 },
        index: { type: "integer", minimum: 0, maximum: 100 },
        submit: { type: "boolean" },
        direction: { type: "string", enum: ["down", "up", "top", "bottom"] },
        show: { type: "boolean" }
      }
    }, "LOW", false), { name: "jarvis_web_browser" });
    api.registerTool(() => tool("jarvis_notification_read", "Jarvis Notification Read", "notification.read", empty, "MEDIUM", false), { name: "jarvis_notification_read" });
    api.registerTool(() => tool("jarvis_cognitive_runtime", "Jarvis Persistent Cognitive Runtime", "cognitive.runtime", {
      type: "object", additionalProperties: true, required: ["action"], properties: {
        action: { type: "string", enum: ["status", "world_snapshot", "intentions_list", "intention_upsert", "intention_update", "recover_intentions", "attention_log", "update_focus", "policy_status", "policy_update", "audit_recent"] },
        id: { type: "string", maxLength: 120 },
        kind: { type: "string", maxLength: 40 },
        goal: { type: "string", maxLength: 1000 },
        origin: { type: "string", maxLength: 32 },
        priority: { type: "integer", minimum: 1, maximum: 5 },
        status: { type: "string", enum: ["PROPOSED", "ACTIVE", "WAITING", "PAUSED", "COMPLETED", "FAILED", "CANCELLED"] },
        app: { type: "string", maxLength: 120 },
        packageName: { type: "string", maxLength: 150 },
        target: { type: "string", maxLength: 200 },
        intervalSeconds: { type: "integer", minimum: 3, maximum: 60 },
        durationMinutes: { type: "integer", minimum: 1, maximum: 1440 },
        checkpointNote: { type: "string", maxLength: 300 },
        lastEvidence: { type: "string", maxLength: 300 },
        autoResume: { type: "boolean" },
        currentFocus: { type: "string", maxLength: 160 },
        attentionSummary: { type: "string", maxLength: 240 },
        moodDelta: { type: "object", additionalProperties: { type: "number" } },
        requireConfirmExternal: { type: "boolean" },
        requireConfirmHigh: { type: "boolean" },
        allowAutonomousTakeover: { type: "boolean" },
        limit: { type: "integer", minimum: 1, maximum: 100 }
      }
    }, "LOW", false), { name: "jarvis_cognitive_runtime" });
    api.registerTool(() => ({
      name: "jarvis_workspace",
      label: "Jarvis Autonomous Workspace & Turf Manager",
      description: "Jarvis unified Daemon workspace, session, and turf file manager (list/create/update/archive/delete/switch/move_conversation/list_files/read_file/write_file/delete_file). Uses Daemon's unified store so Web UI and prompts sync immediately; delegates to Android bridge when reading external SAF source='bound_dir'.",
      parameters: {
        type: "object", additionalProperties: true, required: ["action"], properties: {
          action: { type: "string", enum: ["status", "list", "create", "upsert", "update", "archive", "unarchive", "delete", "switch", "move_conversation", "rename_conversation", "archive_conversation", "unarchive_conversation", "delete_conversation", "list_files", "read_file", "write_file", "delete_file"] },
          name: { type: "string", maxLength: 40 },
          newName: { type: "string", maxLength: 40 },
          workspace: { type: "string", maxLength: 40 },
          description: { type: "string", maxLength: 240 },
          useGlobalPersona: { type: "boolean" },
          mentorPrompt: { type: "string", maxLength: 16000 },
          worldBook: { type: "string", maxLength: 16000 },
          switchTo: { type: "boolean" },
          upsert: { type: "boolean" },
          initialNoteTitle: { type: "string", maxLength: 120 },
          initialNoteContent: { type: "string", maxLength: 16000 },
          moveConversationsTo: { type: "string", maxLength: 40 },
          deleteFiles: { type: "boolean" },
          conversationId: { type: "string", maxLength: 80 },
          targetWorkspace: { type: "string", maxLength: 40 },
          createIfMissing: { type: "boolean" },
          title: { type: "string", maxLength: 60 },
          path: { type: "string", maxLength: 160 },
          content: { type: "string", maxLength: 65536 },
          append: { type: "boolean" },
          source: { type: "string", enum: ["", "turf", "bound_dir"] },
          limit: { type: "integer", minimum: 1, maximum: 100 }
        }
      },
      execute: async (_toolCallId, args) => {
        if (String(args?.source || "").toLowerCase() === "bound_dir") {
          return callBridge("workspace.manage", args || {}, "LOW", false);
        }
        return callDaemonLocalTool("jarvis_workspace", args, "workspace.manage", "LOW", false);
      }
    }), { name: "jarvis_workspace" });
    api.registerTool(() => tool("jarvis_root_exec", "Jarvis Root Exec", "root.exec", {
      type: "object", additionalProperties: true, required: ["command"], properties: {
        command: { type: "string", minLength: 1, maxLength: 2000 }
      }
    }, "HIGH", true), { name: "jarvis_root_exec" });
  }
};
