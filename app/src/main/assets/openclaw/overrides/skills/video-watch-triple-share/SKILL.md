---
name: video-watch-triple-share
description: 抗干扰（切应用/横竖屏切换自主纠偏）+ 像素级三连真值校验 + 默认快速抽帧速览（sample_video_frames）+ 跨重启观看与防重复发同一 QQ 台账的 B站视频工作流。
user-invocable: true
triggers: 哔哩哔哩, B站, 历史记录, 一键三连, 三连, 投币, 收藏, 观看完, 视频总结, 抽帧, 发给QQ
---

# Bilibili Resilient Triple-Like, Fast Frame-Sampling Watch & QQ Share Protocol

当用户要求打开哔哩哔哩观看历史最新视频、一键三连、总结并发送给指定 QQ 号/好友时，**直接连续执行全部步骤直至完成，绝不在中途停下反问确认**。

**全局铁律**：所有工具参数直接放顶层，绝不要套 `{"args":{...},"id":"..."}`；`wait` 的 `seconds` 最大为 `25`。

1. **抗干扰自主纠偏律（每步动作前必检 `pkg` 与 `ori`）**
   - 前台 `pkg` 不是目标应用（阶段 1–3 为 `tv.danmaku.bili`，阶段 4 为 `com.tencent.mobileqq`）时，**严禁点击旧坐标**，立刻 `open_app` 切回并重新检查。
   - `ori == "landscape"`（手机晃动旋转或误触进横屏）时，立刻 `jarvis_accessibility_global(action="back")` 退回竖屏详情页后再操作。
   - 误进 UP 主页/评论区/分享弹窗等子页时，立刻 `back` 恢复到视频详情页。

2. **打开 B站 → 历史记录 → 最新视频 → 像素级三连校验 & 台账查重**
   - 调用 `jarvis_phone_action(action="open_app", app="哔哩哔哩")`，进「我的」→「历史记录」→ 第一条最新视频（保持竖屏）。
   - **第一步调 `jarvis_phone_action(action="check_bili_triple")`**：获取 `bvid`、标题、`orientation`、像素级真值 `liked / coined / favorited / tripleComplete` 及三键坐标。
   - **第二步查跨重启台账**：调用 `jarvis_workspace(action="read_file", path="notes/video_watch_log.md")`：
     - 若 `tripleComplete == true`：**三连已完成，严禁再次点击点赞/投币/收藏！**
     - 若 `tripleComplete == false`：对 `likeButton(x, y)` 长按 `jarvis_accessibility_click(x=x, y=y, durationMs=3500)`，`wait(2)` 后再调 `check_bili_triple` 复核；仅对仍为 `false` 的单项补点。
     - 若台账已有该 `bvid` 的总结：**直接复用，跳过重复抽帧/看片**！

3. **分级读视频策略（默认快速抽帧，大幅提速！）**
   - **默认速览（用户未明确说“详读 / 仔细看 / 逐句看完”）**：
     - 直接调用 **1 次** `jarvis_phone_action(action="sample_video_frames", mode="quick")`，约 10–15 秒即可完成前/中/后/尾 4 个进度点的关键帧区域 OCR（只识播放器画面，不含广告/推荐干扰），直接掌握全片主干并总结，**严禁再循环 `wait(20)` 傻等几分钟**！
   - **详读模式（用户明确要求“详读 / 仔细看 / 完整细读”）**：
     - 调用 `jarvis_phone_action(action="sample_video_frames", mode="detailed")`（7 个均匀关键帧），必要时展开竖屏「简介」补充细节。
   - 若返回 `interrupted=true`（抽帧中途被切走应用），立刻 `open_app` 切回并重采。
   - 总结必须 **100% 基于真实读到的标题、UP主、BV号与抽帧字幕/画面**，禁止编造。

4. **防重复刷屏发 QQ + 强制送达核实**
   - 若台账记录显示该 `bvid` 的总结**此前已经发给过同一个 QQ 号**，且用户本句未明确要求“重发 / 再发一遍”，**不要重复发送刷屏**，直接向用户汇报已复用历史总结并提示此前已发送过。
   - 否则立即调用 `jarvis_phone_action(action="send_message", app="QQ", contact="<QQ号或昵称>", text="<精炼总结正文>")`（已内置防误填保护，仅写入底部聊天输入框）；失败则 `open_app(app="QQ")` → 搜号进私聊 → `accessibility.input(preferBottomNonSearch=true)` → 点「发送」→ `ocr.read` 核实气泡。
   - 完成后**立刻追加写入台账**（含已发送目标与时间）：
     `jarvis_workspace(action="write_file", path="notes/video_watch_log.md", append=true, content="## <bvid> | <标题>\n- UP: <UP主>\n- 三连: 点赞=<liked> 投币=<coined> 收藏=<favorited>\n- 已发送: <QQ号>\n- 总结: <完整总结>\n\n")`
     并调用 `jarvis_companion_memory(action="remember", ...)`。

5. **一次性汇报**
   - 汇报视频信息、三连真值、读取模式（快速抽帧 / 详读 / 复用台账）、完整总结、QQ 发送状态（新发送 / 已发过防重复跳过）。
