# 前台服务超时导致启动失败（0.0.17 → 修复）

## 症状

真机（Xiaomi M2007J3SC / Android 17 / HyperOS 4.0 / targetSdk 35）上打开 Jarvis，
界面停在「未能连上 Jarvis Daemon (:18790)」，日志尾巴是上一轮运行留下的旧 pid。
点「重启守护进程」也只是再崩一次。

## 证据

`adb logcat -b crash`：

```text
ForegroundServiceDidNotStopInTimeException:
  A foreground service of type dataSync did not stop within its timeout:
  ComponentInfo{com.jarvis.app/com.jarvis.app.runtime.JarvisBridgeService}
```

`adb shell dumpsys usagestats`：

```text
2026-12-05 11:45:07  FOREGROUND_SERVICE_START  JarvisBridgeService
2026-12-05 17:45:18  FOREGROUND_SERVICE_STOP   JarvisBridgeService   ← 正好 6 小时
```

之后每一次拉起：

```text
ForegroundServiceStartNotAllowedException:
  Time limit already exhausted for foreground service type dataSync
  at com.jarvis.app.runtime.JarvisBridgeService.onCreate(JarvisBridgeService.kt:153)
```

`am_crash` 记录显示 07:04–07:13 之间连崩 13 次，每次都带走整个 `:daemon` 进程。

## 根因

三层叠加，缺一层都不会崩得这么彻底。

### 1. 前台服务类型选错：`dataSync`

`JarvisBridgeService` 干的是「常驻本地 HTTP 桥 + 看护 Node 守护进程」，
不是数据同步。而 Android 15（API 35）给 `dataSync` 加了**每 24 小时累计 6 小时**的硬配额：
超时即杀，配额耗尽后**当天该包不允许再以该类型进入前台**。

### 2. 没有实现 `Service.onTimeout()`

API 35 规定：前台服务超时时系统调用 `onTimeout(startId)`，应用必须在此 `stopSelf()`。
不实现则系统抛 `RemoteServiceException` 直接判死进程 —— 从「优雅退出」变成「崩溃」。

### 3. `startForeground()` 裸调，异常炸穿 `:daemon` 进程

`onCreate` 里的 `startForeground` 没有任何保护。一旦被拒，异常从 `onCreate` 冒出：

```text
Unable to create service ... → Process com.jarvis.app:daemon has died: prcp FGS
```

Node 守护进程是 `:daemon` 的子进程，父死子随 → 18790 端口消失 → 界面报「连不上 Daemon」。
叠加 `START_STICKY` + `JarvisBootReceiver` + `DaemonAlarmReceiver` + `MainActivity`
四个入口的无脑重试，形成「拉起 → 崩溃 → 再拉起」的连崩循环。

## 修复

| 文件 | 改动 |
| --- | --- |
| `app/src/main/AndroidManifest.xml` | `JarvisBridgeService` 的 `foregroundServiceType` 由 `dataSync` 改为 `specialUse`，并补 `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` 说明。`specialUse` 无时间配额。 |
| `JarvisBridgeService.kt` | 新增 `enterForeground()`：走 `ServiceCompat.startForeground(..., FOREGROUND_SERVICE_TYPE_SPECIAL_USE)`，失败逐级降级（先无类型，再退化为后台服务），**任何情况下不向外抛异常**。 |
| `JarvisBridgeService.kt` | 新增 `onTimeout(startId)`：`stopForeground(REMOVE)` + `stopSelf(startId)`，把系统判定的超时变成优雅退出。 |
| `JarvisBridgeService.kt` | `onStartCommand` 里补一次前台声明（`START_STICKY` 重启时 `onCreate` 未必重跑）。 |
| `ServiceStartGuard.kt`（新增） | 所有拉起入口共用失败计数 + 指数退避（60s→900s，上限 15 分钟）。状态写文件而非 SharedPreferences，因为拉起方跨 `主进程` 与 `:daemon` 两个进程。用户主动操作（打开 App / 点重启按钮）`force=true` 绕过退避。 |
| `JarvisBootReceiver.kt` / `DaemonAlarmReceiver.kt` / `MainActivity.kt` | 改走 `ServiceStartGuard.requestStart()`。 |

## 验证（真机）

```text
I JarvisStart: start requested (main-activity)
I JarvisBridge: Entered foreground (specialUse)
I JarvisBridge: Listening on 127.0.0.1:18791
I JarvisDaemon: started=true Jarvis Daemon 已就绪 (:18790, 1.752s)
```

- `dumpsys activity services`：`isForeground=true`，`types=0x40000000`（`FOREGROUND_SERVICE_TYPE_SPECIAL_USE`）
- `curl http://127.0.0.1:18790/api/health` → `{"ok":true,...}`
- `logcat -b crash` 中 `com.jarvis.app` 计数 = 0
- `files/jarvis/bridge-start-guard.txt`：`failures=0`

## 遗留

- `FOREGROUND_SERVICE_DATA_SYNC` 权限声明仍保留在 manifest（未使用，可后续清理）。
- `FloatingAssistantService` 用的是 `specialUse|microphone`，本身无 6 小时配额，本次未改动；
  但它的 `startForeground` 同样依赖 `runCatching` 兜底，与本次修复思路一致。
- 真实长时间（>6h）驻留验证需要跑满一个配额窗口，本次未做。
