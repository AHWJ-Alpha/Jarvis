const ACTION_PATTERNS = [
  // 1. 系统体征、硬件控制、定时提醒、截屏与进程管理
  /(?:现在|目前|此时|此刻)几点(?:了)?|^几点(?:了)?[？?]?$|(?:今天|现在)(?:是)?(?:星期几|周几|几号)|电量(?:多少|还剩)?|剩多少电|充没充电|在充电吗|机身温度|手机温度|手机状态|内存(?:占用|情况|多少|状态)|CPU(?:占用|负载|多少|状态)|运行内存|手机健康/,
  /震动|振动|调(?:大|小|低|高)?音量|调(?:亮|暗|低|高)?亮度|设(?:个|定)?闹钟|定时|提醒我|\d+\s*(?:分钟|小时|秒)(?:后|之后)/,
  /截屏|截图|清理后台|杀进程|杀掉.{0,12}进程|强停|关闭应用|优化(?:内存|CPU|手机|后台)|查(?:耗电|占用|进程)|诊断(?:手机|系统|内存|CPU)|语音播报|朗读出来|用语音.{0,10}(?:说|念|读|回复|告诉)|(?:念|读|播报)(?:出来|给我听)|说给我听|开口说/,
  // 2. 屏幕、无障碍交互、应用启动、后台虚拟屏与悬浮球
  /屏幕上|当前界面|当前页面|看看屏幕|打开(?!心扉|心结|话匣).{1,16}|启动.{1,14}|切到.{1,14}|返回桌面|点一下|点击.{1,14}|滑动|上滑|下滑|刷视频|刷抖音|刷B站|刷小红书|虚拟屏|接管|停止接管|悬浮球|悬浮窗|自动保存/,
  // 3. QQ / NapCat / 社交托管与动作
  /QQ|NapCat|OneBot|微信|发消息|发给|代回|回一下.{0,12}(?:群|消息|私聊)|查岗|发空间|发说说|加好友|戳一戳|拍一拍|(?:实时|自动|一直|持续|随时|每次).{0,10}(?:回复|回应|接管|监听|守候)|(?:使用|用|按|切换成?).{1,14}(?:人格|人设|口吻|语气)|(?:人格|人设).{0,6}(?:回复|回答|聊天)/,
  // 4. 联网搜索、内置浏览器、实时资讯查询与找文章
  /(?:上网|联网|帮我|给我|去|顺便|顺手|去网上)?(?:查一下|查查|搜一下|搜一搜|搜索|检索|百度|必应|谷歌|google|打开网页|看网页|浏览器|查资料|找(?:点|些|一下)?文章|查.{0,10}天气|天气怎么样|(?:今天|明天|现在|外面)多少度|会不会下雨|会下雨吗|下不下雨)|(?:查看|看一下|看看|搜|找|刷|问|查).{0,4}(?:热搜|新闻|股价|汇率|价格|apikey|文档|教程|攻略)|(?:最新|今日|今天|实时)(?:的)?(?:热搜|新闻|股价|汇率)|(?:股价|汇率|热搜|天气)(?:多少|怎么样|如何|榜|冷不冷|热不热)/i,
  // 5. 工作区文件、命令工具与测试显式请求
  /工作区|小本本|写日记|写笔记|记到.{0,12}(?:本|房间|工作区)|读文件|删文件|执行命令|跑脚本|\bshell\b|\broot\b|\bpython\b|\bffmpeg\b|\bgit\b|\bcurl\b|帮我(?:慢慢)?查/i
];

const FLOATING_ACTION_REGEX = /帮我点|帮我选|帮我填|这个界面|这里怎么|选哪个/;

const PURE_FILLER_REGEX = /^(?:对了|那个|嗯+|额+|啊+|哦+|喂+|唉+|哎+|你好?|请问|麻烦|辛苦了?|可以吗|帮我|给我|请|然后|再)+$/i;

const ACTION_CONTINUATION_REGEX = /^(?:实时|自动|使用|用|按|以|结合|带着|保持|一直|随时|每次|无论何时|并且|同时|并|再|说|告诉[他她它]|问[他她它]|回[复他她]|内容(?:是|写|为)|标题(?:是|为)|写(?:上|入|个|一下)|记(?:录|下|一下)|备注|名为|叫作|叫做|再把|然后把|接着把)/;

const SENTENCE_SPLIT_REGEX = /(?<=[。！？!?；;\n])/;
const BRIDGE_BEFORE_REGEX = /(?=(?:顺便|顺手|另外|还有|并且|同时|再帮我|然后帮我|然后去|接着帮我|接着去))/;

export function isActionClause(clause, { source = "app" } = {}) {
  const clean = String(clause || "").trim();
  if (!clean) return false;
  if (ACTION_PATTERNS.some((re) => re.test(clean))) return true;
  if (source === "floating" && FLOATING_ACTION_REGEX.test(clean)) return true;
  return false;
}

function splitIntoClauses(rawText) {
  const text = String(rawText || "").replace(/\r\n/g, "\n").trim();
  if (!text) return [];

  const out = [];
  const pushSegment = (seg) => {
    let s = String(seg || "").trim();
    if (!s) return;
    // Extract leading stage-direction / roleplay action in parentheses as a conversational clause
    const leadParen = s.match(/^([（(][^）)]{1,48}[）)])\s*(.*)$/);
    if (leadParen && leadParen[2].trim()) {
      out.push(leadParen[1].trim());
      s = leadParen[2].trim();
    }
    const bridgeParts = s.split(BRIDGE_BEFORE_REGEX);
    for (const bp of bridgeParts) {
      const sub = bp.trim();
      if (!sub) continue;
      const colonIdx = sub.search(/[：:]/);
      const head = colonIdx >= 0 ? sub.slice(0, colonIdx) : sub;
      const tail = colonIdx >= 0 ? sub.slice(colonIdx) : "";
      const commaParts = head.split(/[，,、]+/).map((x) => x.trim()).filter(Boolean);
      if (commaParts.length > 1) {
        for (let i = 0; i < commaParts.length; i += 1) {
          out.push(i === commaParts.length - 1 ? commaParts[i] + tail : commaParts[i]);
        }
      } else {
        out.push(sub);
      }
    }
  };

  for (const sent of text.split(SENTENCE_SPLIT_REGEX)) {
    pushSegment(sent);
  }
  return out;
}

function normalizeClauseForJoin(s) {
  return String(s || "").replace(/[。！？!?；;，,、\s]+$/g, "").trim();
}

export function classifyAndSplitTurn(rawText, { source = "app" } = {}) {
  const cleanText = String(rawText || "").trim();
  if (!cleanText) {
    return { route: "chat_only", chatPart: "", actionPart: "", clauses: [] };
  }

  const clauses = splitIntoClauses(cleanText);
  const chatClauses = [];
  const actionClauses = [];
  let prevWasAction = false;

  for (const clause of clauses) {
    const trimmed = normalizeClauseForJoin(clause);
    if (!trimmed) continue;
    if (isActionClause(trimmed, { source }) || (prevWasAction && ACTION_CONTINUATION_REGEX.test(trimmed))) {
      actionClauses.push(trimmed);
      prevWasAction = true;
    } else {
      chatClauses.push(trimmed);
      prevWasAction = false;
    }
  }

  if (actionClauses.length === 0) {
    return {
      route: "chat_only",
      chatPart: cleanText,
      actionPart: "",
      clauses
    };
  }

  const rawChatJoined = chatClauses.join("，");
  const strippedChat = rawChatJoined.replace(/[（()）\[\]【】"“”'‘’。！？!?；;，,、\s]/g, "");
  const isOnlyFiller = !strippedChat || PURE_FILLER_REGEX.test(strippedChat) || strippedChat.length < 2;

  if (chatClauses.length === 0 || isOnlyFiller) {
    return {
      route: "action_only",
      chatPart: "",
      actionPart: cleanText,
      clauses
    };
  }

  return {
    route: "mixed",
    chatPart: rawChatJoined,
    actionPart: actionClauses.join("，"),
    clauses
  };
}

export function buildMixedChatMessages(baseMessages, { chatPart, actionPart }) {
  const list = Array.isArray(baseMessages) ? baseMessages.map((m) => ({ ...m })) : [];
  const sysExtra = [
    "【对话与操作自动拆分 · 第一阶段：先秒回对话部分】",
    `用户本轮消息同时包含聊天内容（「${chatPart}」）与待执行任务（「${actionPart}」）。`,
    "本阶段仅开启了纯对话快速通道（无工具可用）。请立刻用你的设定性格自然、有温度地接住聊天/情景部分，并在最后简短顺带一句“马上去查/这就去办/这就弄好告诉你”；严禁编造或提前伪造任务结果，待执行任务已同步转交后台 OpenClaw 处理并紧接着补充在后方。"
  ].join("\n");

  if (list.length > 0 && list[0].role === "system") {
    list[0] = { ...list[0], content: `${list[0].content}\n\n${sysExtra}` };
  } else {
    list.unshift({ role: "system", content: sysExtra });
  }
  return list;
}

export function buildMixedActionMessages(baseMessages, { actionPart, phase1Reply, fullUserText = "" }) {
  const list = Array.isArray(baseMessages) ? baseMessages.map((m) => ({ ...m })) : [];
  const summaryReply = String(phase1Reply || "").trim().slice(-240);
  const fullClean = String(fullUserText || "").trim();
  const fullNote = fullClean && fullClean !== String(actionPart || "").trim()
    ? `用户完整原话（仅供补充目标/参数/人设细节，勿漏掉约束）：「${fullClean}」`
    : "";
  const sysExtra = [
    "【对话与操作自动拆分 · 第二阶段：仅执行操作与任务部分】",
    `聊天互动部分你刚才已经第一时间回复过了（前段已回复：「${summaryReply || "已先安抚回应"}」），用户端会直接紧接在你这段回复后面追加展示本阶段结果。`,
    `请在本阶段专注于通过工具完成或查证以下操作部分：「${actionPart}」。`,
    ...(fullNote ? [fullNote] : []),
    "要求：1) 不要重复前段的寒暄、开场或情景长段落；2) 需要调工具就立刻调用并等待真实结果；3) 只用简短、符合你口吻的一两句话给出真实执行/查询结果与必要细节。"
  ].join("\n");

  if (list.length > 0 && list[0].role === "system") {
    list[0] = { ...list[0], content: `${list[0].content}\n\n${sysExtra}` };
  } else {
    list.unshift({ role: "system", content: sysExtra });
  }
  for (let i = list.length - 1; i >= 0; i--) {
    if (list[i].role === "user") {
      list[i] = {
        ...list[i],
        content: `[仅需处理本轮中的操作/查询请求] ${actionPart}`
      };
      break;
    }
  }
  return list;
}
