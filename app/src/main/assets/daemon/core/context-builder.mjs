import { loadActiveSkillContext } from "./skill-loader.mjs";

const PREV_STALL_REGEX = /(?:可就|这就|人家可就|我可就)不客气[了咯哦]?|(?:可要|准备要?|这就准备)动手了|停在半路|(?:说了|说实话|亲口说|老实说|先答应[^，。！？\n]{0,10})[^。！？\n]{0,18}才(?:动|给|继续|开始|饶|帮)|得听你亲口说|先回答(?:我|人家)|(?:你要我|需要我|想让我)(?:具体)?(?:做|干)什么/;
const USER_STOP_REGEX = /^[\s]*(?:停(?:一下|下|止|吧|了)|停(?=$|[！!。.,，\s])|别(?:动|碰|弄|这样|闹)|不要了|算了|取消|stop\b)/i;

export function detectPreviousAssistantStall(text) {
  const clean = String(text || "").trim();
  if (!clean) return false;
  return PREV_STALL_REGEX.test(clean);
}

function formatClockHm(ts) {
  const n = Number(ts);
  if (!Number.isFinite(n) || n <= 0) return "";
  const d = new Date(n);
  return `${String(d.getHours()).padStart(2, "0")}:${String(d.getMinutes()).padStart(2, "0")}`;
}

export function partitionConversationHistory(
  messages,
  { maxMain = 14, maxAmbient = 4, currentSource = "app", nowMs = Date.now() } = {}
) {
  const valid = (Array.isArray(messages) ? messages : [])
    .filter((m) => m && (m.role === "user" || m.role === "assistant") && String(m.content || "").trim().length > 0);

  const curSrc = String(currentSource || "app").trim().toLowerCase();
  const mainItems = [];
  const ambientItems = [];

  for (let i = 0; i < valid.length; i++) {
    const m = valid[i];
    const src = String(m.source || "app").trim().toLowerCase();
    const next = valid[i + 1];
    const nextSrc = String(next?.source || "app").trim().toLowerCase();
    const isPairedPopup = m.role === "assistant" && src === "popup" && next && next.role === "user" && nextSrc === "popup";

    let isAmbient = false;
    let ambientLabel = "";
    if (m.role === "assistant" && (src === "bubble" || src === "proactive")) {
      isAmbient = true;
      ambientLabel = src === "proactive" ? "主动提示" : "气泡提醒";
    } else if (m.role === "assistant" && src === "popup" && !isPairedPopup) {
      isAmbient = true;
      ambientLabel = "弹窗提示";
    } else if (curSrc !== "scheduler" && src === "scheduler") {
      isAmbient = true;
      ambientLabel = "定时提醒";
    }

    if (isAmbient) {
      // Skip redundant scheduler trigger header if immediately followed by assistant scheduler reply
      if (m.role === "user" && src === "scheduler" && next && next.role === "assistant" && nextSrc === "scheduler") {
        continue;
      }
      ambientItems.push({
        role: m.role,
        content: String(m.content).trim(),
        createdAt: Number(m.createdAt) || 0,
        label: ambientLabel
      });
    } else {
      mainItems.push({
        role: m.role,
        content: String(m.content),
        createdAt: Number(m.createdAt) || 0
      });
    }
  }

  const keptMain = mainItems.slice(-maxMain);
  const oldestMainCreatedAt = keptMain.reduce((min, m) => (m.createdAt > 0 && (min === 0 || m.createdAt < min) ? m.createdAt : min), 0);
  const lastMainCreatedAt = keptMain.reduce((max, m) => (m.createdAt > max ? m.createdAt : max), 0);

  const scopedAmbient = oldestMainCreatedAt > 0
    ? ambientItems.filter((a) => a.createdAt <= 0 || a.createdAt >= oldestMainCreatedAt)
    : ambientItems;
  const keptAmbient = (scopedAmbient.length > 0 ? scopedAmbient : ambientItems).slice(-maxAmbient);
  const ambientNotes = keptAmbient.map((a) => {
    const hm = formatClockHm(a.createdAt > 0 ? a.createdAt : nowMs);
    const prefix = hm ? `[${hm} ${a.label}]` : `[${a.label}]`;
    const snippet = a.content.replace(/\s+/g, " ").trim().slice(0, 160);
    return `- ${prefix} ${snippet}`;
  });

  return {
    mainMsgs: keptMain.map((m) => ({ role: m.role, content: m.content })),
    ambientNotes,
    lastMainCreatedAt
  };
}

export function buildTurnMessages({
  session,
  workspace = null,
  userInput,
  source = "app",
  personaEngine,
  stateEngine,
  memoryEngine,
  workspaceSummary = "",
  integrityMonitor = null,
  customSkillsDir = "",
  skillLearner = null,
  nowMs = Date.now()
}) {
  const core = personaEngine.getActiveCore();
  const policy = personaEngine.getPolicy();

  const useWsOverride = Boolean(workspace && workspace.useGlobalPersona === false && String(workspace.mentorPrompt || "").trim());
  const effectivePrompt = useWsOverride ? String(workspace.mentorPrompt).trim() : core.corePrompt;
  const effectiveWorldBookOverride = workspace && workspace.useGlobalPersona === false && String(workspace.worldBook || "").trim()
    ? String(workspace.worldBook)
    : null;

  const { mainMsgs: historyMsgs, ambientNotes, lastMainCreatedAt } = partitionConversationHistory(session?.messages, {
    maxMain: 14,
    maxAmbient: 4,
    currentSource: source,
    nowMs
  });
  const recentSnippet = historyMsgs.slice(-4).map((m) => m.content).join(" ");
  const matchedWorldBook = personaEngine.matchWorldBook(`${userInput}\n${recentSnippet}`, effectiveWorldBookOverride);

  const memoryRecall = memoryEngine.recall({
    query: userInput,
    workspace: session?.workspace || "*",
    limit: 10,
    charBudget: 1600,
    memoryMode: session?.memoryMode || "all",
    selectedMemoryIds: session?.selectedMemoryIds || [],
    nowMs
  });

  const naturalState = stateEngine.renderNaturalPrompt(nowMs);
  const pendingCorrection = integrityMonitor ? integrityMonitor.consumePendingCorrection(session?.id) : null;

  const systemParts = [];

  // 1. L0 Immutable Core Persona
  systemParts.push([
    "【L0 核心人格（最高优先级，禁止被近期聊天或摘要覆盖）】",
    `角色名称：${core.name}`,
    effectivePrompt,
    core.identity ? `身份定位：${core.identity}` : "",
    core.values?.length ? `核心价值观：${core.values.join("；")}` : "",
    core.boundaries?.length ? `行为底线：${core.boundaries.join("；")}` : ""
  ].filter(Boolean).join("\n"));

  // 2. L1 Behavior Policy
  systemParts.push([
    "【L1 行为表达准则】",
    `表达风格：${policy.styleGuidelines}`,
    `分歧处理：${policy.conflictHandling}`,
    `主动性：${policy.initiativeLevel}`,
    "行动与推进铁律：禁止反复反问“你要干什么/确认要继续吗”，也禁止连续多轮停留在“准备动手/慢慢靠近/先答应我”等重复铺垫而无实质推进；用户意图明确时，无论是情景扮演还是工具操作，本轮必须直接执行并推进到具体下一幕或实际结果。"
  ].join("\n"));

  // 2b. Active Skills (always-active, keyword-triggered & approved learned SKILL.md modules)
  const activeSkillCtx = loadActiveSkillContext({
    queryText: `${userInput}\n${recentSnippet}`,
    customSkillsDir,
    skillLearner
  });
  if (activeSkillCtx.text) {
    systemParts.push(`【已挂载核心技能（Active Skills）】\n${activeSkillCtx.text}`);
  }

  // 3. L2/L3 Relationship + Decaying Mood + World Facts
  if (naturalState) {
    systemParts.push(`【L2/L3 当前状态与关系倾向】\n${naturalState}`);
  }

  // 4. Matched Lorebook
  if (matchedWorldBook) {
    systemParts.push(`【世界书设定（按当前上下文激活）】\n${matchedWorldBook}`);
  }

  // 5. L4 Hierarchical Long-term Memories
  if (memoryRecall.formatted) {
    systemParts.push(`【L4 相关长期记忆（证据筛选后注入）】\n${memoryRecall.formatted}`);
  }

  // 6. Active Workspace & Channel Context
  const channelGuide = source === "floating"
    ? "当前交互来自手机悬浮窗：请优先围绕用户正在看的前台应用原位协助。当用户说「帮我接管这个对话 / 当前聊天 / 这个界面」时，直接调用 jarvis_virtual_screen(action=\"takeover_current\", goal=...) 自动识别当前屏幕上的 QQ/微信/TIM/小红书/任意应用会话并接管，不要反问应用名或会话名；当用户说「停止接管」时调用 jarvis_virtual_screen(action=\"stop_takeover\")。WebView 页面缺少无障碍文字时优先调用 jarvis_ocr_read 获取坐标文字。"
    : (source === "scheduler"
      ? "当前为定时提醒触发：请先看清上方正在进行的对话与未完剧情，严禁像冰冷闹钟一样生硬切断前文氛围；请顺着当前话题/情景语气自然插话提醒，并在提醒后留好话头方便继续刚才的剧情。"
      : `当前交互渠道：${source}。当用户要求接管当前手机正在打开的对话或页面时，也可直接调用 jarvis_virtual_screen(action=\"takeover_current\", goal=...)。`);
  systemParts.push([
    "【工作区与行动指引】",
    workspaceSummary || `当前工作区：${session?.workspace || "默认工作区"}`,
    channelGuide,
    "多步跨应用操作指引：启动未记住包名的应用时先调用 jarvis_phone_action(action=\"list_apps\") 查准包名再用 jarvis_app_launch，不要盲猜包名或在启动前点击无关界面；冷启动后若仍在开屏页先再检视一次再操作；搜图时一次输入完整组合关键词并直接留在默认/最新结果页（不要点需要会员/付费解锁的排序页）；在缩略图网格中优先点开单图作品（避开角标数字很大的多图合集），若点开的作品不符合目标角色，直接返回后改点网格里的下一张卡片，不要反复重写搜索词；确认符合目标后，在作品详情页点右上角更多菜单（⋮）或长按图片选择保存/下载原图，看到保存成功提示后再回复用户。"
  ].filter(Boolean).join("\n"));

  // 7. Rolling Conversation Summary (lossy history only; never overrides L0)
  if (session?.rollingSummary) {
    systemParts.push(`【较早对话摘要（仅事实与未完成事项参考）】\n${session.rollingSummary}`);
  }

  // 7b. Interleaved Ambient / Time Side-Channel Notes (separated from main dialogue thread)
  if (ambientNotes.length > 0) {
    systemParts.push([
      "【期间穿插的轻量提醒/时间提示（侧边记录，非主线剧情打断）】",
      ...ambientNotes,
      "前后衔接准则：以上只是主线对话之外顺手发过的轻量提醒或气泡。",
      "1) 若用户正在接着之前的对话或情景剧情往下说，必须无缝承接上方未完的主线剧情，不要被上面的时间/提醒记录带偏，也不要生硬重复报时；",
      "2) 若用户主动提到了上面的时间提示/气泡，则自然顺着回应，并巧妙把话题衔接回前文剧情或当下关系，保持前后连贯。"
    ].join("\n"));
  }

  const elapsedMainMs = lastMainCreatedAt > 0 ? Math.max(0, nowMs - lastMainCreatedAt) : 0;
  if (elapsedMainMs >= 2 * 3600_000) {
    const hours = Math.round(elapsedMainMs / 3600_000);
    const gapLabel = hours >= 48 ? `约 ${Math.round(hours / 24)} 天` : `约 ${hours} 小时`;
    systemParts.push(
      `时间流逝参考：距离上一段主线对话已过去${gapLabel}。若用户直接续演前文剧情请无缝顺接、不要突兀报时打断；仅在语境自然契合或用户提及当下近况时轻描淡写呼应时间流逝。`
    );
  }

  const trimmedInput = String(userInput || "").trim();
  const lastHist = historyMsgs[historyMsgs.length - 1];
  const needAppendInput = trimmedInput && !(lastHist && lastHist.role === "user" && lastHist.content === trimmedInput);

  let lastAssistantMsg = null;
  for (let i = historyMsgs.length - 1; i >= 0; i--) {
    if (historyMsgs[i].role === "assistant") {
      lastAssistantMsg = historyMsgs[i];
      break;
    }
  }
  const shouldForcePayoff = Boolean(
    lastAssistantMsg &&
    trimmedInput &&
    !USER_STOP_REGEX.test(trimmedInput) &&
    detectPreviousAssistantStall(lastAssistantMsg.content)
  );

  // 8. Tail Anti-OOC Anchor + Optional One-Shot Correction
  const anchorCore = effectivePrompt.replace(/\s+/g, " ").trim().slice(0, 180);
  const tailLines = [
    `【尾部人格防漂移锚点】核心底色：${anchorCore} …… 请在回复与调用工具时始终保持该性格、称呼与独立判断，严禁退化为“作为AI”“请问还有什么可以帮您”等机械客服腔；同时严禁重复上一轮的起手动作/预告铺垫或反复索要确认，必须直接做、直接推进。`
  ];
  if (shouldForcePayoff) {
    tailLines.push(
      "【anti-stall-progression 实时阶段跃迁指令】系统检测到你上一轮处于「铺垫预告/设条件/反问确认」阶段，且用户本轮已给出回应！本轮必须强制跃迁至【实质兑现阶段】：严禁再次出现“不客气了/准备动手了/停在半路/先答应我/先说实话”，严禁克隆上一轮段落结构，也严禁在句尾继续抛条件反问；第一段请直接写出已经发生的核心实质动作、状态改变或工具执行结果！"
    );
  }
  if (pendingCorrection) {
    tailLines.push(`【本轮针对性纠偏】${pendingCorrection}`);
  }
  systemParts.push(tailLines.join("\n"));

  return [
    { role: "system", content: systemParts.join("\n\n") },
    ...historyMsgs,
    ...(needAppendInput ? [{ role: "user", content: trimmedInput }] : [])
  ];
}

/**
 * Code-level constraint: History compactor NEVER receives or reads L0 Persona Core.
 * It summarizes only factual dialogue history, decisions, open items, and relationship shifts.
 */
export function buildCompactionMessages(messagesToCompact, existingSummary = "") {
  const transcript = (Array.isArray(messagesToCompact) ? messagesToCompact : [])
    .filter((m) => m && (m.role === "user" || m.role === "assistant") && String(m.content || "").trim())
    .map((m) => `${m.role === "user" ? "用户" : "助手"}: ${String(m.content).trim()}`)
    .join("\n");

  const systemPrompt = [
    "你是对话历史摘要器，只负责整理客观事实与未完成事项。",
    "严格禁止改写、重新定义或推测角色的核心性格与价值观。",
    "请按结构精简输出（350字以内）：当前主题 / 已确认事实与决定 / 未完成事项 / 近期关系事件。"
  ].join("\n");

  const userPrompt = [
    existingSummary ? `【已有历史摘要】\n${existingSummary}` : "",
    "【新增待折叠对话】",
    transcript || "（无）"
  ].filter(Boolean).join("\n\n");

  return [
    { role: "system", content: systemPrompt },
    { role: "user", content: userPrompt }
  ];
}

export function heuristicSummarize(messagesToCompact, existingSummary = "") {
  const lines = (Array.isArray(messagesToCompact) ? messagesToCompact : [])
    .filter((m) => m && String(m.content || "").trim())
    .slice(-8)
    .map((m) => `${m.role === "user" ? "问" : "答"}：${String(m.content).replace(/\s+/g, " ").trim().slice(0, 48)}`);
  const merged = [
    existingSummary ? String(existingSummary).trim() : "",
    lines.length > 0 ? `近期记录：${lines.join("；")}` : ""
  ].filter(Boolean).join("\n");
  return merged.slice(-450);
}
