package com.jarvis.app.runtime

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * 全应用自定义图片存储管理器：
 * 支持悬浮球头像、对话页封面图、助手/工作区头像从手机相册自由替换，并实时广播版本刷新 UI 与悬浮窗。
 */
object CustomArtworkStore {
    enum class Slot(val fileName: String, val label: String, val maxDimPx: Int) {
        FLOATING_AVATAR("floating_avatar.jpg", "悬浮球头像", 512),
        CHAT_BANNER("chat_banner.jpg", "对话页封面", 1280),
        ASSISTANT_AVATAR("assistant_avatar.jpg", "助手头像", 512)
    }

    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    private fun fileFor(context: Context, slot: Slot): File =
        File(File(context.applicationContext.filesDir, "jarvis/custom_artwork"), slot.fileName)

    fun hasCustom(context: Context, slot: Slot): Boolean = fileFor(context, slot).isFile

    fun loadBitmap(context: Context, slot: Slot): Bitmap? {
        val file = fileFor(context, slot)
        if (!file.isFile) return null
        return runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
    }

    fun saveFromUri(context: Context, slot: Slot, uri: Uri): Boolean {
        val appContext = context.applicationContext
        return runCatching {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            appContext.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, boundsOpts)
            }
            val rawW = boundsOpts.outWidth.coerceAtLeast(1)
            val rawH = boundsOpts.outHeight.coerceAtLeast(1)
            var sample = 1
            while ((rawW / sample) > slot.maxDimPx * 2 || (rawH / sample) > slot.maxDimPx * 2) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = appContext.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)
            } ?: return false

            val finalBitmap = scaleDownIfNeeded(decoded, slot.maxDimPx)
            val target = fileFor(appContext, slot)
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            FileOutputStream(tmp).use { out ->
                finalBitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
            }
            if (finalBitmap !== decoded) finalBitmap.recycle()
            decoded.recycle()

            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            _version.value = _version.value + 1
            if (slot == Slot.FLOATING_AVATAR) {
                FloatingAssistantService.refresh(appContext)
            }
            true
        }.getOrDefault(false)
    }

    fun reset(context: Context, slot: Slot) {
        val appContext = context.applicationContext
        runCatching { fileFor(appContext, slot).delete() }
        _version.value = _version.value + 1
        if (slot == Slot.FLOATING_AVATAR) {
            FloatingAssistantService.refresh(appContext)
        }
    }

    fun saveFromBase64(context: Context, slot: Slot, dataUrlOrBase64: String): Boolean {
        val appContext = context.applicationContext
        return runCatching {
            val clean = dataUrlOrBase64.substringAfter("base64,", dataUrlOrBase64).trim()
            if (clean.isEmpty()) return false
            val bytes = Base64.decode(clean, Base64.DEFAULT)
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return false
            val finalBitmap = scaleDownIfNeeded(decoded, slot.maxDimPx)
            val target = fileFor(appContext, slot)
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            FileOutputStream(tmp).use { out ->
                finalBitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
            }
            if (finalBitmap !== decoded) finalBitmap.recycle()
            decoded.recycle()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            _version.value = _version.value + 1
            if (slot == Slot.FLOATING_AVATAR) {
                FloatingAssistantService.refresh(appContext)
            }
            true
        }.getOrDefault(false)
    }

    fun loadBase64Preview(context: Context, slot: Slot): String {
        val bmp = loadBitmap(context, slot) ?: return ""
        return runCatching {
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 86, baos)
            bmp.recycle()
            "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        }.getOrDefault("")
    }

    private fun scaleDownIfNeeded(bitmap: Bitmap, maxDim: Int): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val longest = maxOf(w, h)
        if (longest <= maxDim) return bitmap
        val ratio = maxDim.toFloat() / longest.toFloat()
        val newW = (w * ratio).toInt().coerceAtLeast(1)
        val newH = (h * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, newW, newH, true)
    }
}
