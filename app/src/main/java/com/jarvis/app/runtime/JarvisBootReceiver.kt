package com.jarvis.app.runtime

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 开机自启与覆盖安装后自动恢复守护接收器：
 * 手机重启或 App 更新后自动拉起 JarvisBridgeService（恢复无障碍重连、Gateway、ButlerEventHub 与 24h 群聊守护）。
 * 拉起统一走 ServiceStartGuard，避免服务被系统拒绝时形成连崩循环。
 */
class JarvisBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val ctx = context ?: return
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            val started = ServiceStartGuard.requestStart(ctx, "boot:$action")
            if (started) Log.i("JarvisBoot", "Auto-started JarvisBridgeService on $action")
        }
    }
}
