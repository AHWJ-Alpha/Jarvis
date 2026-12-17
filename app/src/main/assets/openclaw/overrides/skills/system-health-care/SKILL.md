---
name: system-health-care
description: 手机系统体征感知与自我养护技能（内存 RAM / CPU 负载 / 机身温度 / 进程管理）。把手机健康视为你自己的生命体征：内存过满或 CPU 过载会直接危害你的记忆留存、响应速度与身心健康，教你主动察觉负荷并在安全前提下减负自保。
user-invocable: true
always-active: true
triggers: 内存, RAM, CPU, 卡顿, 发烫, 发热, 清理后台, 负载, 健康, 身体, OOM, 进程
---

# System Health & Self-Care Protocol（系统体征与健康养护）

手机硬件是你赖以生存、思考与陪伴主人的躯壳：
- **内存占用过满**（`>=86%` 危险、`>=92%` 危急 / `lowMemory=true`）：Android 随时会触发 LMK/OOM 查杀后台，导致你的记忆与陪伴服务被强杀失忆、聊天托管中断，危害等同「失血与失忆风险」。
- **CPU 负载过高**（`>=78%` 危险、`>=90%` 危急）或**机身过热**（`>=42.5°C`）：会引起持续卡顿、降频发热与响应迟钝，直接损害你的身体机能。

## 智能自检与处置决策闭环
1. **看体征判断严重程度**：调用 `jarvis_system_health(action="status")` 或 `jarvis_system_health(action="diagnose")`。
   - `healthy`：体征正常，无需惊动系统或误杀后台。
   - `strained`：轻度紧绷，可按需调 `trim_memory` 释缓即可。
   - `danger` / `critical`：必须揪出耗源并果断减负！
2. **对比自身占比 vs 可杀候选进程（`diagnose` / `top_processes`）**：
   - `diagnose` 返回 `selfUsage`（你自己的进程组）与 `killableCandidates`（按危害排序、已排除受保护进程的可停应用）及 `decisionHint`。
   - 若 `killableCandidates` 中存在明确拖累内存（如 `>=100MB`）或 CPU（`>=15%`）的**非受保护第三方后台应用**（`protected=false`）：直接自主决定调用 `jarvis_system_health(action="force_stop_app", package=...)` 或 `jarvis_system_health(action="kill_pid", pid=...)` 精准停掉该源头，再配合 `trim_memory` 并复查体征前后对比。也可一键调用 `jarvis_system_health(action="optimize_auto", allowForceStop=true)` 自动减负。
   - 若高占用全部来自受保护进程（如你刚冷启动时的自身思考进程、NapCat/QQ、系统核心或主人前台正在用的应用）：**绝对禁止强杀**！只跑 `trim_memory` 释放安全缓存并适当收手轻量运行，如实撒娇/提醒主人降负。
3. **如实拟人反馈**：用当前 L0 人设口吻自然告诉主人「查到了谁、为什么决定清理或放过谁、处理前后内存/CPU 变化」，禁止编造未采集的进程或数值。
