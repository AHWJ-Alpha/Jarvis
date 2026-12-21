package com.jarvis.app.runtime

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import com.jarvis.app.BuildConfig
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

enum class PrivilegedBackend(val key: String, val label: String) {
    ROOT("root", "Root (uid=0)"),
    SHIZUKU("shizuku", "Shizuku (uid=2000)"),
    WIRELESS_ADB("wireless_adb", "无线调试 ADB (uid=2000)"),
    NONE("none", "无特权")
}

/**
 * Shizuku 兼容桥接器：
 * - 统一探测 Shizuku 服务存活性、授权状态与运行 UID（ADB=2000 或 Root=0）；
 * - 按需绑定 AIDL UserService（ShizukuShellUserService），并在服务断开时自动重连；
 * - 所有调用均做安全异常隔离，在未安装 Shizuku 或本地 JVM 单测环境下零崩溃。
 */
object ShizukuBridge {
    const val REQUEST_CODE_PERMISSION = 18792
    private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

    private val bindLock = Any()
    private val serviceRef = AtomicReference<IShizukuShellService?>(null)
    @Volatile private var pendingLatch: CountDownLatch? = null
    @Volatile private var boundContextPkg: String = BuildConfig.APPLICATION_ID
    @Volatile private var appContextRef: Context? = null
    @Volatile private var nonProviderBinderRequested = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = if (binder != null && binder.pingBinder()) {
                IShizukuShellService.Stub.asInterface(binder)
            } else {
                null
            }
            serviceRef.set(svc)
            pendingLatch?.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceRef.set(null)
        }
    }

    fun isInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
        true
    }.getOrDefault(false)

    fun isBinderAlive(): Boolean {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            appContextRef?.let { ensureNonProviderBinderRequested(it, waitForBinder = true) }
            return runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        }
        return true
    }

    fun hasPermission(): Boolean = runCatching {
        if (!isBinderAlive()) return@runCatching false
        if (Shizuku.isPreV11()) return@runCatching false
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun isReady(): Boolean = isBinderAlive() && hasPermission()

    fun shizukuUid(): Int = runCatching {
        if (!isBinderAlive()) -1 else Shizuku.getUid()
    }.getOrDefault(-1)

    fun requestPermission(): Boolean = runCatching {
        if (!isBinderAlive()) return@runCatching false
        if (Shizuku.isPreV11()) return@runCatching false
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) return@runCatching true
        Shizuku.requestPermission(REQUEST_CODE_PERMISSION)
        true
    }.getOrDefault(false)

    fun initPackage(context: Context) {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        boundContextPkg = appCtx.packageName
        ensureNonProviderBinderRequested(appCtx, waitForBinder = false)
    }

    private fun ensureNonProviderBinderRequested(context: Context, waitForBinder: Boolean) {
        val procName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { Application.getProcessName() }.getOrDefault("")
        } else ""
        if (procName.isNotBlank() && procName.contains(":")) {
            if (runCatching { Shizuku.pingBinder() }.getOrDefault(false)) return
            val latch = if (waitForBinder) CountDownLatch(1) else null
            val listener = latch?.let { l ->
                Shizuku.OnBinderReceivedListener { l.countDown() }
            }
            if (!nonProviderBinderRequested || waitForBinder) {
                nonProviderBinderRequested = true
                runCatching {
                    if (listener != null) Shizuku.addBinderReceivedListener(listener)
                    ShizukuProvider.enableMultiProcessSupport(false)
                    ShizukuProvider.requestBinderForNonProviderProcess(context)
                    latch?.await(600L, TimeUnit.MILLISECONDS)
                }
                if (listener != null) {
                    runCatching { Shizuku.removeBinderReceivedListener(listener) }
                }
            }
        }
    }

    private fun buildUserServiceArgs(): Shizuku.UserServiceArgs =
        Shizuku.UserServiceArgs(ComponentName(boundContextPkg, ShizukuShellUserService::class.java.name))
            .daemon(false)
            .processNameSuffix("shizuku_shell")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

    private fun ensureServiceLocked(waitMs: Long = 3_000L): IShizukuShellService? {
        val current = serviceRef.get()
        if (current != null && runCatching { current.asBinder().pingBinder() }.getOrDefault(false)) {
            return current
        }
        serviceRef.set(null)
        if (!isReady()) return null
        val latch = CountDownLatch(1)
        pendingLatch = latch
        val bindRequested = runCatching {
            Shizuku.bindUserService(buildUserServiceArgs(), connection)
            true
        }.getOrDefault(false)
        if (!bindRequested) {
            pendingLatch = null
            return null
        }
        runCatching { latch.await(waitMs.coerceIn(500L, 5_000L), TimeUnit.MILLISECONDS) }
        pendingLatch = null
        return serviceRef.get()
    }

    fun exec(command: String, timeoutMs: Long = 8_000L): Pair<Boolean, String> {
        if (command.isBlank()) return false to "empty command"
        if (!isReady()) return false to "shizuku unavailable or permission not granted"
        val svc = synchronized(bindLock) { ensureServiceLocked() }
            ?: return false to "shizuku user service bind failed"
        return runCatching {
            val raw = svc.execCommand(command, timeoutMs)
            ShizukuShellUserService.parseExecResult(raw)
        }.getOrElse { err ->
            serviceRef.set(null)
            false to "shizuku ipc failed: ${err.message ?: err.javaClass.simpleName}"
        }
    }

    fun execBinary(command: String, timeoutMs: Long = 6_000L): ByteArray? {
        if (command.isBlank() || !isReady()) return null
        val svc = synchronized(bindLock) { ensureServiceLocked() } ?: return null
        return runCatching {
            val bytes = svc.execBinary(command, timeoutMs)
            bytes?.takeIf { it.isNotEmpty() }
        }.getOrElse {
            serviceRef.set(null)
            null
        }
    }

    fun unbindQuietly() {
        synchronized(bindLock) {
            serviceRef.set(null)
            runCatching { Shizuku.unbindUserService(buildUserServiceArgs(), connection, true) }
        }
    }
}
