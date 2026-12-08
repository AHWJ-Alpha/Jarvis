package com.jarvis.app.runtime

import android.content.Context
import android.database.ContentObserver
import android.os.Environment
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/**
 * 0-Token 截屏实时感知器（ScreenshotWatcher）：
 * 监听小米/澎湃系统截图目录（DCIM/Screenshots & Pictures/Screenshots）以及 MediaStore 媒体库；
 * 每当主人手动截屏，自动防抖读取该张截图并交给 ScreenVisionGlance 压缩识图，让 AI 立刻“看一眼”并自然吐槽/搭话！
 */
object ScreenshotWatcher {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val fileObservers = mutableListOf<FileObserver>()
    private var mediaObserver: ContentObserver? = null
    @Volatile private var started = false
    @Volatile private var lastProcessedPath = ""
    @Volatile private var lastProcessedTs = 0L

    fun start(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            if (started) return
            started = true
        }
        val dirs = listOf(
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "Screenshots"),
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Screenshots")
        )
        dirs.forEach { dir ->
            if (dir.isDirectory) {
                runCatching {
                    @Suppress("DEPRECATION")
                    val obs = object : FileObserver(dir.absolutePath, CLOSE_WRITE or MOVED_TO) {
                        override fun onEvent(event: Int, path: String?) {
                            val name = path?.trim().orEmpty()
                            if (name.isEmpty() || name.startsWith(".")) return
                            val low = name.lowercase()
                            if (!low.endsWith(".png") && !low.endsWith(".jpg") && !low.endsWith(".jpeg") && !low.endsWith(".webp")) return
                            val fullPath = File(dir, name).absolutePath
                            handleNewScreenshot(app, fullPath)
                        }
                    }
                    obs.startWatching()
                    synchronized(lock) { fileObservers += obs }
                }.onFailure {
                    Log.w("JarvisScreenshot", "FileObserver failed for ${dir.absolutePath}", it)
                }
            }
        }

        // MediaStore 双保险（适配 Android 13+ 分区存储权限变更）
        runCatching {
            val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    scope.launch { queryLatestScreenshot(app)?.let { handleNewScreenshot(app, it) } }
                }
            }
            app.contentResolver.registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                true,
                observer
            )
            synchronized(lock) { mediaObserver = observer }
        }.onFailure {
            Log.w("JarvisScreenshot", "MediaStore observer failed", it)
        }
    }

    fun stop(context: Context) {
        synchronized(lock) {
            started = false
            fileObservers.forEach { runCatching { it.stopWatching() } }
            fileObservers.clear()
            mediaObserver?.let { runCatching { context.applicationContext.contentResolver.unregisterContentObserver(it) } }
            mediaObserver = null
        }
    }

    private fun queryLatestScreenshot(context: Context): String? = runCatching {
        val proj = arrayOf(MediaStore.Images.Media.DATA, MediaStore.Images.Media.DATE_ADDED)
        val cursor = context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            proj,
            null,
            null,
            "${MediaStore.Images.Media.DATE_ADDED} DESC"
        )
        cursor?.use {
            if (it.moveToFirst()) {
                val path = it.getString(0).orEmpty()
                val addedSec = it.getLong(1)
                val ageSec = (System.currentTimeMillis() / 1000L) - addedSec
                if (ageSec in -5..12 && (path.contains("Screenshot", ignoreCase = true) || path.contains("截屏"))) {
                    return path
                }
            }
        }
        null
    }.getOrNull()

    private fun handleNewScreenshot(context: Context, fullPath: String) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (fullPath == lastProcessedPath && now - lastProcessedTs < 8_000L) return
            if (now - lastProcessedTs < 3_000L) return
            lastProcessedPath = fullPath
            lastProcessedTs = now
        }
        val cfg = ButlerEventHub.loadConfig(context)
        if (!cfg.enabled || !cfg.watchScreenshots) return

        scope.launch {
            // 等待系统落盘写完
            delay(650L)
            val file = File(fullPath)
            if (!file.isFile || file.length() < 1024L) return@launch
            val vision = ScreenVisionGlance.analyzeImageFile(context, fullPath)
            if (vision.ok) {
                val desc = vision.data.optString("description", vision.message).trim()
                ButlerEventHub.onScreenshotCaptured(context, file.name, desc)
            } else {
                Log.d("JarvisScreenshot", "Vision skipped: ${vision.message}")
            }
        }
    }
}
