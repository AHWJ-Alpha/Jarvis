package com.jarvis.app.runtime

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.File

/**
 * 拉起 JarvisBridgeService 的统一闸门。
 *
 * 背景：Bridge 服务被系统拒绝（前台服务配额耗尽、权限被撤、机型后台限制）时，
 * 开机接收器、闹钟接收器、MainActivity 会各自立刻重试，形成「拉起→崩溃→再拉起」的
 * 连崩循环（实机曾 9 分钟连崩 13 次，且每次崩溃都会带走同进程的 Node 守护进程）。
 *
 * 这里用文件而非 SharedPreferences 记录状态：拉起方分布在主进程与 :daemon 两个进程，
 * 而 SharedPreferences 不保证跨进程可见。失败计数与退避时间对所有入口共享。
 */
object ServiceStartGuard {
    private const val TAG = "JarvisStart"

    /** 一次拉起后，若在这段时间内服务仍未成功进入前台，就判定这次拉起失败。 */
    private const val CONFIRM_WINDOW_MS = 60_000L

    private fun stateFile(context: Context) = File(context.filesDir, "jarvis/bridge-start-guard.txt")

    private data class State(
        val failures: Int = 0,
        val nextAttemptAtMs: Long = 0L,
        val lastAttemptAtMs: Long = 0L,
        val lastForegroundAtMs: Long = 0L,
    )

    private fun read(context: Context): State {
        val file = stateFile(context)
        if (!file.isFile) return State()
        return runCatching {
            val map = file.readText().lineSequence()
                .mapNotNull { line ->
                    val idx = line.indexOf('=')
                    if (idx <= 0) null else line.substring(0, idx).trim() to line.substring(idx + 1).trim()
                }
                .toMap()
            State(
                failures = map["failures"]?.toIntOrNull() ?: 0,
                nextAttemptAtMs = map["nextAttemptAtMs"]?.toLongOrNull() ?: 0L,
                lastAttemptAtMs = map["lastAttemptAtMs"]?.toLongOrNull() ?: 0L,
                lastForegroundAtMs = map["lastForegroundAtMs"]?.toLongOrNull() ?: 0L,
            )
        }.getOrElse {
            Log.w(TAG, "start guard state unreadable, resetting", it)
            State()
        }
    }

    private fun write(context: Context, state: State) {
        runCatching {
            val file = stateFile(context)
            file.parentFile?.mkdirs()
            file.writeText(
                buildString {
                    appendLine("failures=${state.failures}")
                    appendLine("nextAttemptAtMs=${state.nextAttemptAtMs}")
                    appendLine("lastAttemptAtMs=${state.lastAttemptAtMs}")
                    appendLine("lastForegroundAtMs=${state.lastForegroundAtMs}")
                }
            )
        }.onFailure { Log.w(TAG, "start guard state unwritable", it) }
    }

    /**
     * 请求拉起 Bridge 服务。
     * @param force true 表示用户主动操作（点了重启按钮），无视退避窗口。
     * @return 是否真的发起了拉起请求（false = 被退避窗口挡下）。
     */
    fun requestStart(context: Context, reason: String, force: Boolean = false): Boolean {
        val appCtx = context.applicationContext
        val now = System.currentTimeMillis()
        val state = read(appCtx)

        // 上一次拉起是否「无疾而终」：发起了但服务没进前台，计入失败。
        val unconfirmed = state.lastAttemptAtMs > 0L &&
            state.lastForegroundAtMs < state.lastAttemptAtMs &&
            now - state.lastAttemptAtMs > CONFIRM_WINDOW_MS
        val effective = if (unconfirmed) {
            State(
                failures = state.failures + 1,
                nextAttemptAtMs = now + backoffMs(state.failures + 1),
                lastAttemptAtMs = state.lastAttemptAtMs,
                lastForegroundAtMs = state.lastForegroundAtMs,
            ).also { write(appCtx, it) }
        } else {
            state
        }

        if (!force && now < effective.nextAttemptAtMs) {
            Log.i(TAG, "start suppressed ($reason): backoff ${(effective.nextAttemptAtMs - now) / 1000}s left")
            return false
        }

        val dispatched = runCatching {
            ContextCompat.startForegroundService(appCtx, Intent(appCtx, JarvisBridgeService::class.java))
            true
        }.getOrElse {
            Log.w(TAG, "startForegroundService rejected ($reason)", it)
            false
        }

        write(
            appCtx,
            effective.copy(
                lastAttemptAtMs = now,
                nextAttemptAtMs = if (dispatched) effective.nextAttemptAtMs
                else now + backoffMs(effective.failures + 1),
                failures = if (dispatched) effective.failures else effective.failures + 1,
            )
        )
        if (dispatched) Log.i(TAG, "start requested ($reason)")
        return dispatched
    }

    /** Bridge 服务成功进入前台后调用，清零失败计数。 */
    fun markForeground(context: Context) {
        val appCtx = context.applicationContext
        write(appCtx, State(lastForegroundAtMs = System.currentTimeMillis()))
    }

    internal fun backoffMs(consecutiveFailures: Int): Long {
        val exp = (consecutiveFailures - 1).coerceIn(0, 4)
        return (60_000L shl exp).coerceAtMost(900_000L)
    }
}
