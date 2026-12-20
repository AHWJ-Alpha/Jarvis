import http from "node:http";
import https from "node:https";

export const HARDWARE_TOOL_MAP = {
  jarvis_device_info: { capability: "device.info", risk: "LOW" },
  jarvis_accessibility_inspect: { capability: "accessibility.inspect", risk: "LOW" },
  jarvis_accessibility_click: { capability: "accessibility.click", risk: "HIGH" },
  jarvis_accessibility_input: { capability: "accessibility.input", risk: "MEDIUM" },
  jarvis_accessibility_swipe: { capability: "accessibility.swipe", risk: "MEDIUM" },
  jarvis_accessibility_perform: { capability: "accessibility.perform", risk: "HIGH" },
  jarvis_accessibility_global: { capability: "accessibility.global", risk: "MEDIUM" },
  jarvis_ocr_read: { capability: "ocr.read", risk: "LOW" },
  jarvis_app_launch: { capability: "app.launch", risk: "MEDIUM" },
  jarvis_intent_open: { capability: "intent.open", risk: "HIGH" },
  jarvis_phone_action: { capability: "phone.action", risk: "HIGH" },
  jarvis_virtual_screen: { capability: "virtual.screen", risk: "HIGH" },
  jarvis_assistant_overlay: { capability: "assistant.overlay", risk: "MEDIUM" },
  jarvis_ui_inject: { capability: "ui.inject", risk: "MEDIUM" },
  jarvis_device_media: { capability: "device.media", risk: "MEDIUM" },
  jarvis_social_watchdog: { capability: "social.watchdog", risk: "HIGH" },
  jarvis_chat_guard: { capability: "chat.guard", risk: "HIGH" },
  jarvis_napcat_qq: { capability: "napcat.qq", risk: "MEDIUM" },
  jarvis_system_health: { capability: "system.health", risk: "MEDIUM" },
  jarvis_root_system: { capability: "root.system", risk: "HIGH" },
  jarvis_runtime_tools: { capability: "runtime.tools", risk: "HIGH" },
  jarvis_web_browser: { capability: "web.browser", risk: "LOW" }
};

function httpJsonRequest(urlString, { method = "GET", headers = {}, body = null, timeoutMs = 1500 } = {}) {
  return new Promise((resolve, reject) => {
    let settled = false;
    const finish = (fn, val) => {
      if (!settled) {
        settled = true;
        fn(val);
      }
    };
    try {
      const target = new URL(urlString);
      const client = target.protocol === "https:" ? https : http;
      const reqHeaders = { ...headers };
      let rawBody = null;
      if (body !== null && body !== undefined) {
        rawBody = typeof body === "string" ? body : JSON.stringify(body);
        reqHeaders["Content-Type"] = "application/json; charset=utf-8";
        reqHeaders["Content-Length"] = Buffer.byteLength(rawBody, "utf8");
      }
      const req = client.request(target, { method, headers: reqHeaders, timeout: timeoutMs }, (res) => {
        const chunks = [];
        res.on("data", (c) => chunks.push(c));
        res.on("end", () => {
          const text = Buffer.concat(chunks).toString("utf8");
          try {
            finish(resolve, { status: res.statusCode || 0, data: text ? JSON.parse(text) : {} });
          } catch {
            finish(resolve, { status: res.statusCode || 0, data: { ok: false, raw: text } });
          }
        });
      });
      req.on("timeout", () => {
        req.destroy(new Error("bridge_timeout"));
      });
      req.on("error", (err) => finish(reject, err));
      if (rawBody !== null) req.write(rawBody);
      req.end();
    } catch (err) {
      finish(reject, err);
    }
  });
}

export function createBridgeClient({ bridgeUrl = "http://127.0.0.1:18791", bridgeToken = "" } = {}) {
  async function probeHealth(timeoutMs = 1500) {
    try {
      const headers = bridgeToken ? { Authorization: `Bearer ${bridgeToken}` } : {};
      const target = new URL("/health", bridgeUrl).toString();
      const res = await httpJsonRequest(target, { method: "GET", headers, timeoutMs });
      return { reachable: res.status === 200, status: res.status };
    } catch {
      return { reachable: false, status: 0 };
    }
  }

  async function call(capability, args = {}, { approved = false, timeoutMs = 20_000 } = {}) {
    const entry = Object.values(HARDWARE_TOOL_MAP).find((v) => v.capability === capability);
    const risk = entry?.risk || "MEDIUM";
    const target = new URL("/v1/capabilities", bridgeUrl).toString();
    const res = await httpJsonRequest(target, {
      method: "POST",
      headers: bridgeToken ? { Authorization: `Bearer ${bridgeToken}` } : {},
      body: {
        capability,
        arguments: args || {},
        risk,
        requiresApproval: false,
        approved: Boolean(approved)
      },
      timeoutMs
    });
    if (res.status === 401) {
      return { ok: false, message: "bridge_unauthorized", data: {} };
    }
    return res.data;
  }

  function getToolDefinitions() {
    const fn = (name, description, parameters = { type: "object", properties: {}, additionalProperties: true }) => ({
      type: "function",
      function: { name, description, parameters }
    });
    return [
      fn("jarvis_device_info", "读取手机时间、电量、温控、内存(RAM)、CPU负载、健康等级、前台应用与 Android 用户信息。"),
      fn("jarvis_accessibility_inspect", "读取当前前台应用的无障碍节点树（自动穿透 Jarvis 浮窗），包含 bounds、checkable/checked/editable 状态。"),
      fn("jarvis_ocr_read", "截取当前屏幕并用本地离线中文 ML Kit OCR 返回带中心坐标(centerX, centerY)的文字行，适合 WebView 选项文字识别。"),
      fn("jarvis_accessibility_click", "按屏幕坐标点击或长按（长按如B站一键三连传 durationMs: 3200，范围 50..6000）。", { type: "object", required: ["x", "y"], properties: { x: { type: "number" }, y: { type: "number" }, durationMs: { type: "integer" } } }),
      fn("jarvis_accessibility_input", "向当前聚焦或指定 viewId 的输入框写入文本（聊天场景建议传 bottom composer 的 viewId 及 preferBottomNonSearch=true，避开顶部搜索框）。", { type: "object", required: ["text"], properties: { text: { type: "string" }, viewId: { type: "string" }, preferBottomNonSearch: { type: "boolean" } } }),
      fn("jarvis_accessibility_swipe", "在当前屏幕滑动。", { type: "object", required: ["x", "y", "endX", "endY"], properties: { x: { type: "number" }, y: { type: "number" }, endX: { type: "number" }, endY: { type: "number" }, durationMs: { type: "integer" } } }),
      fn("jarvis_accessibility_perform", "按文本/描述直接点击、长按（long_press，可传 durationMs: 3200 触发B站一键三连）或输入；可选 index 消歧。", { type: "object", properties: { action: { type: "string" }, text: { type: "string" }, desc: { type: "string" }, viewId: { type: "string" }, durationMs: { type: "integer" }, index: { type: "integer" } }, additionalProperties: true }),
      fn("jarvis_accessibility_global", "执行系统全局键（action=back|home|recents|notifications）。", { type: "object", required: ["action"], properties: { action: { type: "string" } } }),
      fn("jarvis_app_launch", "按包名启动应用。", { type: "object", required: ["package"], properties: { package: { type: "string" } } }),
      fn("jarvis_intent_open", "打开网页 URL 或 DeepLink。", { type: "object", required: ["uri"], properties: { uri: { type: "string" }, package: { type: "string" } } }),
      fn("jarvis_web_browser", "Jarvis 内置实时搜索与静默网页浏览器（支持后台无感搜索/打开/读取/点击/输入/翻页，也支持 show/hide 切到前台由用户亲自接管浏览）。action=search|open|read|click|input|scroll|back|forward|reload|show|hide|status。", { type: "object", required: ["action"], properties: { action: { type: "string" }, query: { type: "string" }, url: { type: "string" }, engine: { type: "string" }, mode: { type: "string" }, selector: { type: "string" }, text: { type: "string" }, index: { type: "integer" }, submit: { type: "boolean" }, direction: { type: "string" }, show: { type: "boolean" }, count: { type: "integer" } }, additionalProperties: true }),
      fn("jarvis_phone_action", "高级手机操作（list_apps/open_app/scroll_video/send_message/reply_notification/qq_post_qzone/qq_add_friend/clipboard/wait/check_bili_triple/sample_video_frames 未要求详读时优先 mode=quick 快速抽 4 帧 OCR 总结，详读时 mode=detailed 抽 7 帧）。"),
      fn("jarvis_virtual_screen", "手机接管与后台虚拟屏控制：当用户要求接管当前正在打开的对话/聊天/应用页面时优先使用 action=\"takeover_current\"（自动识别当前前台应用与会话标题，无需询问包名/群名；支持参数 goal、mode=hybrid|foreground|virtual、durationMinutes、intervalSeconds、visionForImages）；支持 action=\"inspect_current\" 探查当前前台对话；还支持 create/launch/start_takeover/stop_takeover/takeover_status/inspect_screen/tap_text/watch/release。", { type: "object", properties: { action: { type: "string" }, goal: { type: "string" }, mode: { type: "string" }, app: { type: "string" }, target: { type: "string" }, intervalSeconds: { type: "number" }, durationMinutes: { type: "number" }, replyImmediately: { type: "boolean" }, visionForImages: { type: "boolean" } }, additionalProperties: true }),
      fn("jarvis_chat_guard", "24h 全软件通用群聊/私聊常驻实时守护（免 Root 首选！支持按联系人/群聊绑定专属人设、aliases 别名/QQ号匹配、上下文记忆连贯回复、RemoteInput 后台秒回与无障碍兜底；action=status|enable|disable|configure|add_chat|takeover|watch_user|watch_group|unwatch_user|remove_chat|keepalive）。", { type: "object", required: ["action"], properties: { action: { type: "string" }, target: { type: "string" }, chat: { type: "string" }, name: { type: "string" }, user: { type: "string" }, group: { type: "string" }, uin: { type: "string" }, aliases: { type: "array", items: { type: "string" } }, package: { type: "string" }, persona: { type: "string" }, style: { type: "string" }, roleplayMode: { type: "boolean" }, goal: { type: "string" }, replyOnlyWhenMentioned: { type: "boolean" }, allowForegroundFallback: { type: "boolean" }, enabled: { type: "boolean" }, debounceMs: { type: "integer" }, cooldownSeconds: { type: "integer" }, lowTokenDirectModel: { type: "boolean" } }, additionalProperties: true }),
      fn("jarvis_napcat_qq", "NapCat 专属低 Token QQ 托管通道（需本机部署 Termux/NapCat；在免 Root 或未部署 NapCat 环境下请优先使用 jarvis_chat_guard，即使误调本工具也会自动无缝回退到 jarvis_chat_guard 原生 24h 实时守护）。action=status|login_status|quick_login|auto_detect|configure|enable|disable|reconnect|takeover|watch_group|unwatch_group|watch_user|unwatch_user|list_groups|list_friends|get_history|send_group|send_private|poke。", { type: "object", required: ["action"], properties: { action: { type: "string" }, enabled: { type: "boolean" }, type: { type: "string" }, uin: { type: "string" }, group: { type: "string" }, user: { type: "string" }, target: { type: "string" }, aliases: { type: "array", items: { type: "string" } }, text: { type: "string" }, persona: { type: "string" }, style: { type: "string" }, roleplayMode: { type: "boolean" }, goal: { type: "string" }, replyOnlyWhenMentioned: { type: "boolean" }, clearPersona: { type: "boolean" }, count: { type: "integer" }, watchedGroups: { type: "array" }, watchedUsers: { type: "array" }, allowAllPrivate: { type: "boolean" }, replyOnlyWhenMentionedInGroup: { type: "boolean" }, debounceMs: { type: "integer" }, cooldownSeconds: { type: "integer" }, autoFallbackToNative: { type: "boolean" } }, additionalProperties: true }),
      fn("jarvis_assistant_overlay", "控制 Jarvis 悬浮球冒泡、整蛊弹窗或吃醋状态（action=bubble|prank|jealous|dismiss）。"),
      fn("jarvis_ui_inject", "向屏幕注入交互问答卡片（action=show|respond|read|close）。"),
      fn("jarvis_device_media", "调节音量、语音开口播报（action=speak 需提供 text，可选 voice/rate/pitch；action=stop_speak 停止播报）、线性马达触觉节奏（action=vibrate 时可选 pattern=tick|click|confirm|heavy|pulse|heartbeat|purr|spooky）或媒体按键（action=status|volume|vibrate|speak|stop_speak|key）。"),
      fn("jarvis_social_watchdog", "读取消息摘要、自动代回或查岗质问。"),
      fn("jarvis_root_system", "Root 系统状态与命令执行。"),
      fn("jarvis_system_health", "读取手机内存(RAM)/CPU负载/温度生命体征、排查可杀耗源进程(diagnose/top_processes)、安全清理缓存(trim_memory/cool_down)或精准查杀非受保护高占用第三方进程(force_stop_app/kill_pid/optimize_auto)。内存过满或CPU过高会直接危害AI健康与存活，严禁停掉自身、NapCat/QQ、系统核心或前台应用。action=status|diagnose|top_processes|trim_memory|clean_background|cool_down|force_stop_app|kill_pid|optimize_auto。", { type: "object", required: ["action"], properties: { action: { type: "string" }, package: { type: "string" }, pid: { type: "integer" }, allowForceStop: { type: "boolean" }, maxKills: { type: "integer" } }, additionalProperties: true }),
      fn("jarvis_runtime_tools", "查看或执行本机工具链（Python/FFmpeg/Git/cURL等）。"),
      fn("jarvis_companion_memory", "写入、检索、更新或遗忘长期分层记忆（action=remember|recall|list|update|forget，写入支持同工作区同类型冲突替代，召回自动刷新访问衰减）。", {
        type: "object",
        required: ["action"],
        properties: {
          action: { type: "string" },
          content: { type: "string" },
          type: { type: "string" },
          category: { type: "string" },
          workspace: { type: "string" },
          query: { type: "string" },
          id: { type: "string" },
          importance: { type: "integer" },
          confidence: { type: "number" },
          limit: { type: "integer" },
          keywords: { type: "array", items: { type: "string" } }
        },
        additionalProperties: true
      }),
      fn("jarvis_workspace", "管理你的自主工作区房间与房间内笔记文件（action=list|upsert|delete|switch|move_conversation|rename_conversation|archive_conversation|unarchive_conversation|delete_conversation|list_files|read_file|write_file|delete_file）。写/读笔记必须传 workspace（房间名）与 path（相对文件名，如 notes/diary.md）。", {
        type: "object",
        required: ["action"],
        properties: {
          action: { type: "string" },
          workspace: { type: "string" },
          name: { type: "string" },
          newName: { type: "string" },
          description: { type: "string" },
          path: { type: "string" },
          content: { type: "string" },
          append: { type: "boolean" },
          switchTo: { type: "boolean" },
          title: { type: "string" },
          conversationId: { type: "string" }
        },
        additionalProperties: true
      }),
      fn("jarvis_persona_policy", "查看或更新行为风格、情绪/关系演化状态或读取 L0 人格（action=get|update_policy|update_state|update_mood|update_relationship）。", {
        type: "object",
        required: ["action"],
        properties: {
          action: { type: "string" },
          patch: { type: "object", additionalProperties: true },
          mood: { type: "object", additionalProperties: true },
          relationship: { type: "object", additionalProperties: true },
          reason: { type: "string" }
        },
        additionalProperties: true
      }),
      fn("jarvis_scheduler", "持久化定时跟进提醒调度（action=list|schedule|cancel）。", {
        type: "object",
        required: ["action"],
        properties: {
          action: { type: "string" },
          id: { type: "string" },
          title: { type: "string" },
          instruction: { type: "string" },
          dueAt: { type: "string" },
          delayMs: { type: "integer" },
          delaySeconds: { type: "integer" },
          repeatMs: { type: "integer" }
        },
        additionalProperties: true
      })
    ];
  }

  return {
    probeHealth,
    call,
    getToolDefinitions
  };
}
