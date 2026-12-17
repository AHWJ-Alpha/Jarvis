---
name: qq-hybrid-hosting
description: NapCat QQ专属省Token托管与Jarvis全软件原生托管/原生QQ动作协作技能。QQ聊天托管、分群分人设回答、拉历史优先走NapCat；发QQ空间说说、搜QQ号加好友及全部非QQ软件走Jarvis原生方案。
user-invocable: true
triggers: QQ, 托管, 群聊, 私聊, 代回, 人设, 接管, NapCat, OneBot, 说说, 空间, 加好友, 微信
---

# Dual-Track Hybrid Hosting & QQ Native Workflow Protocol

1. **自然语言一句话开启「指定QQ群/私聊 + 特定人设」托管（优先 `jarvis_napcat_qq`）**：
   - 用户说“帮我用【某人设/口吻】接管 QQ 群/私聊 xxx”或“在 3555623299 私聊里按【某性格】回答问题”时，**直接调用**：
     - 群聊：`jarvis_napcat_qq(action="watch_group", group="群名或群号", persona="详细人设与口吻要求", roleplayMode=true, goal="回复要求")`
     - 私聊：`jarvis_napcat_qq(action="watch_user", user="QQ号或好友名", persona="详细人设与口吻要求", roleplayMode=true, goal="回复要求")`
     - 或统一：`jarvis_napcat_qq(action="takeover", type="group"|"private", target="...", persona="...", roleplayMode=true, goal="...")`
   - 先查状态或需要登录时：用 `action="status"` / `action="login_status"`，必要时调 `action="quick_login"` 发起快捷登录；若仍需手机确认或扫码（`isLogin=false` / `phase=waiting_qrcode`），**严禁调用 `jarvis_intent_open` 弹出浏览器抢占屏幕，也严禁用 `jarvis_root_system` / `jarvis_runtime_tools` 翻找 `webui.json` / `onebot11*.json` 等配置文件或 token**；只需在完成 `watch_group`/`watch_user`/`takeover` 和汇报后立即结束本轮并如实告知用户扫码/确认（返回中若含 `qrCodeUrl` 或 `http://127.0.0.1:6099/webui` 可直接附上），期间系统自动无缝回退 Jarvis 原生 `jarvis_chat_guard` / `jarvis_virtual_screen`。
   - 取消/更换人设时用 `unwatch_group` / `unwatch_user` 或带 `clearPersona=true`。

2. **NapCat 做不到的 QQ 动作直接走 Jarvis 原生 UI 工作流（绝不推脱）**：
   - **发 QQ 空间说说**：`jarvis_phone_action(action="qq_post_qzone", text="说说正文")`
   - **搜索 QQ 号 / 昵称加好友**：`jarvis_phone_action(action="qq_add_friend", account="...", greeting="...", remark="...")`
   - **QQ 空间点赞评论、修改资料、频道等**：`jarvis_accessibility_inspect` / `jarvis_ocr_read` / `jarvis_virtual_screen`。

3. **微信 / TIM / Telegram / 小红书 / B站 / 抖音等全软件通用托管**：
   - `jarvis_chat_guard(action="configure"|"add_chat"|"enable", debounceMs=3000, lowTokenDirectModel=true)` 或 `jarvis_virtual_screen(action="takeover_current"|"start_takeover")`。

4. **QQ 防风控与单通道铁律**：
   - **严禁双通道混跑**：本机已启用 NapCat 时，严禁再用 `jarvis_virtual_screen(action="start_takeover", app="QQ")` 后台虚拟屏同时操作 QQ。
   - **严禁频繁重登/挂代理登录**：严禁短时间重复调用 `quick_login` 或连续拉码扫码；若检测到 `vpnActive=true`，必须先提醒主人关闭 VPN/代理并保持国内直连网络。
   - **风控冷静期保护**：若返回 `riskCooldownActive=true` 或账号频繁掉线离线，立即告知主人停止重登尝试，仅用手机 QQ 正常静置养号 24–48 小时。
