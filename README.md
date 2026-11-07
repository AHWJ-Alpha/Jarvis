# Jarvis

Jarvis 是面向已 root Android 手机的本地 AI 代理。当前仓库处于第一步骨架阶段，使用 Kotlin、Jetpack Compose 和 Android Gradle Plugin。

OpenClaw upstream is pinned to `2026.9.7` at commit `c074824a27c96d3983043f9eeb33823cd1772d8c` under the MIT license. Its Gateway requires Node `>=24.16.0 <25` or `>=26.1.0`, pnpm, and native npm dependencies. Jarvis will prefer an embedded arm64 runtime and fall back to a Termux Gateway when the device cannot run the embedded runtime.

## 内置运行时构建契约

要生成真正的单 APK 运行版本，需要将经过 Android arm64 验证的归档放到：

```text
app/src/main/assets/openclaw/runtime.bundle.zip
```

归档必须包含以下文件，并且 `node` 是 Android bionic 可执行文件：

```text
node                  # Android arm64 Node.js >=24.16
openclaw.mjs          # OpenClaw 2026.9.7 入口
node_modules/         # 在 Android arm64 上安装/编译后的依赖
```

Jarvis 首次启动会安全解压该归档到 `files/jarvis/runtime`，校验路径不允许越界，并启动：

```text
node openclaw.mjs gateway --bind loopback
```

当前 APK 已携带一个约 223 MB 的 Android arm64 候选归档，包含官方 Termux Node.js 24.18.0 bionic 二进制、运行库、OpenClaw 2026.9.7 和依赖。启动器会自动解压并优先启动它；如果实机上的原生依赖或动态链接失败，设置页仍提供 Termux 备用部署。该候选包需要在至少一台 Android arm64 设备上完成 Gateway 健康检查后，才能作为正式发布包。

重新获取并组装候选归档：

```powershell
.\tools\fetch-android-runtime.ps1
```

该脚本固定下载 URL 和 SHA-256，使用官方 Termux aarch64 Node 包；OpenClaw 依赖在 Windows 上只用于组装，最终的 `node-pty`、`koffi` 等原生模块仍必须在 Android arm64 真机验证。归档约 223 MB，建议通过 Git LFS 或 Release artifact 分发。

OpenClaw 访问 Android 软硬件通过 `DeviceCapabilityBridge` 的能力协议完成。摄像头、无障碍、OCR、通知和 root helper 必须分别授予 Android 权限，并经过 Jarvis 的风险确认和审计日志；root 权限本身不会绕过 Android 沙盒、SELinux 或硬件专属权限。

内置归档还包含 `jarvis-device-bridge` OpenClaw 插件。Gateway 启动时通过 `openclaw-home/openclaw.json` 加载它，模型工具列表会出现 `jarvis_device_info`、`jarvis_camera_capture`、`jarvis_accessibility_inspect`、`jarvis_accessibility_click`、`jarvis_ocr_read`、`jarvis_notification_read` 和 `jarvis_root_exec`，每个调用都经过本地 Bridge。

当前已接通的能力：

- `device.info`：设备桥接健康检查。
- `camera.capture`：请求相机权限并调起系统相机，图片保存到 Jarvis 私有 captures 目录。
- `accessibility.inspect`：读取当前无障碍节点文字。
- `accessibility.click`：通过无障碍手势提交坐标点击。
- `ocr.read`：使用无障碍节点文字作为无图像 OCR 的前置结果。
- `notification.read`：读取 Jarvis 通知监听服务缓存的最近通知。
- `root.exec`：仅在明确批准后执行，并写入审计日志。

纯图像 OCR、QQ 专用适配器和更细粒度的 root 工具仍需按设备和应用逐项验证，不能仅靠一个 root 开关保证所有软件兼容。

## 打开与构建

用 Android Studio 打开 `D:\Jarvis`，等待 Gradle 同步后运行 `app` 配置。命令行构建：

```powershell
$env:JAVA_HOME = "D:\JDK"
$env:ANDROID_SDK_ROOT = "C:\Users\lenovo\AppData\Local\Android\Sdk"
.\gradlew.bat :app:assembleDebug --no-daemon
```

Debug APK：`app/build/outputs/apk/debug/app-debug.apk`

## 主题阵容与 mist_night

主题阵容为 4+1「冷雾」：

| 主题 id | 名称 | 本轮变化 |
| --- | --- | --- |
| `deep_night` | 深海夜航 | 微调 |
| `ink_moon` | 水墨山月 | 微调 |
| `sakura_night` | 樱夜校园 | 降甜 |
| `paper_minimal` | 纸感极简 | 改走冷雾浅色 |
| `mist_night` | 雾夜缠影 | 新增（`morning_bento` 已删除） |

`mist_night`（雾夜缠影，「雾蓝 · 玻璃棱边」）以玻璃/霜/呼吸感作为全局视觉：毛玻璃卡片（API31+ blur+saturation，低版本回退）、1dp 白 6% 内描边、5s 呼吸光点、180–240ms 柔和进出场与 0.98 软按压；深底 #0F1218 / 浅底 #F4F5F9、主色雾蓝 #8FA8C8。

### 插画管线（mist_night v3，一行命令）

NoobAI-XL + add-detail-xl LoRA(0.5)、hires 1.25x、32 步 / CFG 6 / DPM++ 2M Karras、clip_skip 2；tint 0.08→0.16 色调融合；mist 边界提示词解封（仅个人使用）。源图在 `artwork/themes-v2/mist_night/`，产物 webp 落 `app/src/main/res/drawable-nodpi/theme_mist_night_*.webp`。

```powershell
& "D:\sd-webui-aki(1)\sd-webui-aki-v4.11.1-cu128\python\python.exe" tools/generate-theme-v2.py --theme mist_night   # 资源闸门：powershell -File artwork/themes-v2/verify_assets.ps1 需 BUDGET_ALL_OK
```

### 双人插画双图裁切

同一张任务插画出两份产物：`task_wide`（1536x640 双人构图）供横屏，`task_tall` 取其右三分之一纯裁切（480x640）供竖屏——横屏用 wide、竖屏用 tall，纯裁切零拉伸。

## 当前首步范围

- Jarvis 主界面和四个入口：对话、任务、工作区、设置。
- 本地配置保存：限制模式、root 模式、QQ 命令通道开关和命令前缀。
- root 完全模式的三秒警告弹窗。
- OpenAI-compatible 对话模型请求，支持模型回退链、API Key、全局提示词和世界书。
- 独立识图模型配置，Base URL、API Key 和模型名为空时继承对话模型。
- 深度思考开关和 `off`、`minimal`、`low`、`medium`、`high`、`max` 六档 `reasoning_effort`。
- AI Classroom 兼容 JSON 导入/导出；可直接导入其 classes JSON 的第一个课堂配置。
- OpenClaw version pin, private runtime directories, Bridge Token, root probe, and plugin directory bootstrap.
- Plugin manifest parsing, HTTPS download, and SHA-256 verification.
- 设计基线见 `docs/openclaw-root-agent-design.md`。

## 后续实现顺序

1. Android Keystore、模型网关流式响应和视觉请求在设备能力桥中的进一步编排。
2. 全局/工作区人格、世界书、示例和记忆。
3. Tool Broker、审计日志和权限确认状态机。
4. NotificationListener、Accessibility、OCR/CV 和通用应用自动化。
5. QQ 命令通道与普通消息分流。
6. 受限 `su` helper、标准/完全 root 模式和后台任务。
