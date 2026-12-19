# Jarvis

Jarvis 是一个运行在 **Android（arm64-v8a）** 手机本地的**主动式智能个人助手与 AI 伴侣**。它不只是被动一问一答的聊天窗口，而是真正长在手机里的贴身管家：能自主收集和整理信息、记住你的习惯与偏好、在合适时机主动提醒，并在你授权后直接替你动手操作手机。

## 它能为你做什么

- **自主收集信息与沉淀记忆**：结合通知监听、屏幕上下文、内置 AI 浏览器与实时联网搜索，主动为你搜集资料、追踪关键动态，并将重要事项和个人偏好自动沉淀为长期记忆与会话工作区。
- **有分寸的主动提醒与陪伴**：支持定时日程、状态跟进与环境感知提醒，能够识别当前是否处于活跃对话中并自动错峰推送，既不漏掉重要事项，也不会生硬打断正在进行的聊天。
- **真正能动手的手机代理**：不仅能聊，还能做——支持跨应用自动化操作、未保存文件关闭时自动抢救保存、息屏状态下持续运行虚拟屏任务与 QQ/应用消息托管回复。
- **贴身感知与系统自维护**：常驻悬浮球随叫随到（支持语音输入与朗读），并能实时监测手机内存与 CPU 负载，在手机卡顿或高负载时自主排查与优化。
- **免 Root 也能用**：采用 **Android 原生能力桥（Kotlin） + 本地 Daemon v2（Node.js + Web Console） + 内嵌 OpenClaw Runtime** 三层架构，**同时兼容 Root 与 Shizuku 两种提权模式**，无需依赖外部电脑即可本地完整运行。

---

## 核心特性

### 1. 统一蓝调三栏界面与悬浮体验
- **精简三栏 Web 控制台**：主界面收拢为 **对话 / 伴侣 / 设置** 三个核心入口，顶部与底部采用 iOS 风格悬浮半透明 Dock，页面内容可自然穿透滚动至 Dock 下方。
- **推挤式全高二级抽屉**：会话列表侧栏全高贴合状态栏与底部手势条，展开时将主舞台向右平推，支持手势与按钮顺滑收放。
- **自定义主题与强调色**：默认采用蓝调配色（`#2563EB`），支持跟随系统 / 深色 / 浅色切换、7 套预设强调色以及自由取色器，按钮与磁贴统一采用胶囊/圆角规范与弹性按压动效。
- **横竖屏响应式适配**：自动适配手机横屏侧栏布局与安全区边距。
- **悬浮助手球与语音交互**：`FloatingAssistantService` 提供常驻悬浮球、快捷小窗对话、实时流式同步、语音识别转文字与 Edge TTS 自动朗读，并支持异常自愈。

### 2. Root + Shizuku 双模式兼容
- **自动分级提权**：通过 `RootSystemController` 与 `ShizukuBridge` / `ShizukuShellUserService` 实现双通道执行，优先检测 Root（`uid=0`），无 Root 设备可无缝切换至 **Shizuku** 完成绝大部分系统级操作。
- **统一设备能力桥（`DeviceCapabilityBridge`）**：将设备信息、相机拍摄、无障碍节点读取与手势点击、离线 OCR（内置 ML Kit 中英文识别）、通知监听读取、虚拟屏操作以及受控 Shell 命令封装为本地安全接口供 OpenClaw 与 Daemon 调用。

### 3. OpenClaw 智能拆流与连贯对话
- **智能路由（`turn-router.mjs`）**：保留完整 OpenClaw 能力的同时，按轮次自动拆分为：
  - `chat_only`：纯聊天直连模型快速回复；
  - `action_only`：设备操作直交 OpenClaw 执行；
  - `mixed`：先即时给出自然回复，再异步派发 `openclaw_action` 执行操作（可在设置页开关 `smartSplitEnabled`）。
- **剧情与提醒连贯性**：将定时提醒、环境感知与主线对话上下文分离渲染（`context-builder.mjs`），并在活跃对话或流式输出期间自动延后非紧急打扰。
- **伴侣引擎**：内置人格引擎（`persona-engine.mjs`）、状态机（`state-engine.mjs`）、长期记忆（`memory-engine.mjs`）、会话工作区（`session-workspace.mjs`）与 0-Token 防复读/防卡顿检测（`integrity-monitor.mjs`），在「伴侣」页提供简洁的只读查看入口。

### 4. 内置 AI 浏览器与实时搜索
- **人机共享浏览器（`AiBrowserActivity` + `JarvisWebBrowserManager`）**：AI 可在后台静默打开网页、检索、阅读正文并点击交互；用户亦可随时切入前台浏览器直接接管页面。
- **多源实时搜索（`web-search.mjs`）**：支持 Tavily、Brave、Serper、自定义搜索 API，未配置 API 时自动回退到内置浏览器检索。

### 5. 息屏后台托管与 QQ 混合方案
- **息屏持续运行**：通过 `VirtualDisplayController`、`ChatGuard24hManager` 与 `PARTIAL_WAKE_LOCK` 租约，在物理屏幕关闭时仍可维持虚拟屏自动刷视频、账号托管与通知栏 `RemoteInput` 自动回复。
- **QQ 混合托管（`NapCatOneBotBridge`）**：
  - 优先使用 NapCat OneBot 协议作为低 Token 消耗的 QQ 专属托管通道，内置掉线熔断、登录限频、VPN 守卫、90 秒静默预热与全局发信限流等防风控机制；
  - 对于 NapCat 无法覆盖的场景（如发说说、加好友或第三方 App），自动回退至虚拟屏通用托管，并与 NapCat 互斥防冲突。

### 6. 主动守护、系统健康自管与内置 Skills
- **未保存文件自动保存（`UnsavedFileGuard`）**：无障碍监听未保存关闭确认弹窗并自动点击保存，同时唤醒 AI 按当前人格生成动态邀功提示。
- **系统健康感知（`SystemHealthManager`）**：将手机内存占用与 CPU 负载暴露给 AI，使其可按需执行安全的内存回收或定位异常高负载进程。
- **随包内置 Skills（`app/src/main/assets/daemon/skills/` 与 `openclaw/overrides/skills/`）**：
  - `anti-stall-progression`：消除情景对话中的反复确认与原地踏步；
  - `credit-claiming-praise`：自动保存与主动协助后的人格化邀功互动；
  - `qq-hybrid-hosting`：QQ NapCat 专属托管与通用虚拟屏协同策略；
  - `system-health-care`：内存/CPU 健康监测与自维护策略。
- **插件与远程访问**：支持 OpenClaw 插件 ZIP 导入、启停与热重载，并提供可选的局域网 / Tailscale 远程 Web 控制台。

---

## 架构概览

```text
+-------------------------------------------------------------------+
|  Web Console (daemon/web)  &  悬浮球 / AI 浏览器 (Android UI)       |
+-------------------------------------------------------------------+
                | HTTP / SSE (127.0.0.1:18790)          | Binder / Intent
                v                                       v
+-------------------------------------+   +-------------------------+
|  Jarvis Daemon v2 (Node.js)         |   |  Android 原生桥接服务     |
|  - turn-router / agent-loop         |<->|  - DeviceCapabilityBridge|
|  - persona / memory / state engine  |   |  - Root / Shizuku 执行层 |
|  - scheduler / web-search / skills  |   |  - 无障碍 / 通知 / OCR   |
+-------------------------------------+   |  - 虚拟屏 / NapCat 桥接  |
                | Local Gateway           +-------------------------+
                v
+-------------------------------------------------------------------+
|  内嵌 OpenClaw Runtime (Android arm64 Node 24.18 + OpenClaw 2026.9.7) |
|  - jarvis-device-bridge 插件 & android-compat 兼容层               |
+-------------------------------------------------------------------+
```

---

## 运行模式与权限支持

| 能力项 | 仅基础权限（无障碍/通知/悬浮窗） | Shizuku 模式（免 Root） | Root 模式（`uid=0`） |
| --- | :---: | :---: | :---: |
| 对话伴侣、记忆、AI 浏览器、实时搜索 | ✅ | ✅ | ✅ |
| 悬浮助手球、语音输入与 TTS 朗读 | ✅ | ✅ | ✅ |
| 无障碍点击/识屏、未保存文件自动保存 | ✅ | ✅ | ✅ |
| Shell 截屏、精准输入、无障碍自启保活 | ❌ | ✅ | ✅ |
| 系统负载排查与受控进程清理 | 部分 | ✅（Shell 权限范围） | ✅（完整权限） |
| 底层 Root 专属操作与系统级托管 | ❌ | ❌ | ✅ |

---

## 仓库目录结构

```text
app/
├── build.gradle.kts                      # Android 配置 (compileSdk 35, minSdk 26, arm64-v8a)
└── src/
    ├── main/
    │   ├── aidl/                         # Shizuku UserService AIDL 接口
    │   ├── assets/
    │   │   ├── daemon/                   # Jarvis Daemon v2 (core / skills / web)
    │   │   ├── openclaw/                 # 内嵌 runtime.bundle.zip 与 Android overrides
    │   │   └── remote/                   # 远程 Web 控制台静态页
    │   ├── java/com/jarvis/app/          # MainActivity、JarvisApplication 与 runtime/ 桥接层
    │   └── res/                          # 图标、通知矢量图标与视觉资源
    └── test/
        ├── java/                         # JUnit 单元测试 (Shizuku / VoiceEngine 等)
        └── node/                         # Node.js 单元测试 (Daemon / UI / 路由等)
docs/                                     # 架构设计、可行性评审与问题修复记录
tools/                                    # Android arm64 Runtime 组装脚本与美术辅助脚本
CHANGELOG.md                              # 版本变更记录
```

---

## 开发与构建

### 环境要求
- **JDK 17**
- **Android SDK**（`compileSdk = 35`、`minSdk = 26`，目标 ABI：`arm64-v8a`）
- **Node.js**（用于运行本地 `node --test` 单元测试）

### 命令行构建

```powershell
# 构建 Debug APK（输出：app/build/outputs/apk/debug/app-debug.apk）
.\gradlew.bat :app:assembleDebug --no-daemon

# 构建 Release APK（已开启 R8 压缩与资源裁剪）
.\gradlew.bat :app:assembleRelease --no-daemon
```

### 运行测试

```powershell
# Android 单元测试
.\gradlew.bat :app:testDebugUnitTest --no-daemon

# Daemon & Web Console 单元测试
node --test app/src/test/node/*.test.mjs
```

### 内嵌 OpenClaw Runtime 归档
OpenClaw 上游固定在 `2026.9.7`（commit `c074824a27c96d3983043f9eeb33823cd1772d8c`，MIT License）。如需重新拉取并组装 Android arm64 运行时归档至 `app/src/main/assets/openclaw/runtime.bundle.zip`，可运行：

```powershell
.\tools\fetch-android-runtime.ps1
```

首次启动时，Jarvis 会自动校验并安全解压归档至应用私有目录，并递归同步 `openclaw/overrides` 中的内置插件、Skills 与 Android 兼容补丁；若设备不支持内嵌运行时，设置页仍支持切换至 Termux 备用部署。

---

## 更多文档

- 版本更新记录：[CHANGELOG.md](CHANGELOG.md)
- 架构与设计基线：[docs/openclaw-root-agent-design.md](docs/openclaw-root-agent-design.md)
- 插件管理说明：[docs/plugin-management.md](docs/plugin-management.md)
- 运行时工具清单：[docs/runtime-tools.md](docs/runtime-tools.md)
- 前台服务超时修复说明：[docs/foreground-service-timeout-fix.md](docs/foreground-service-timeout-fix.md)
