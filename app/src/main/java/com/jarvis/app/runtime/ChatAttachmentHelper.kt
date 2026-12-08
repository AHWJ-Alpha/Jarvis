package com.jarvis.app.runtime

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

data class UploadedChatAttachment(
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val localPath: String,
    val kind: String, // "image" | "audio" | "document" | "file"
    val extractedPreview: String = ""
) {
    fun buildPromptPrefix(): String = buildString {
        appendLine("【用户上传了附件】")
        appendLine("- 文件名：$displayName")
        appendLine("- 类型：$kind ($mimeType)")
        appendLine("- 大小：${formatSize(sizeBytes)}")
        appendLine("- 本地路径：$localPath")
        if (extractedPreview.isNotBlank()) {
            val label = if (kind == "image") "图片内识别文字(OCR)" else "文件内容节选"
            appendLine("- $label：")
            appendLine("```")
            appendLine(extractedPreview)
            appendLine("```")
        }
        appendLine("请根据用户的要求对上述附件进行分析、总结或修改（如需读写本地文件可直接操作上述本地路径）。")
        appendLine()
    }

    companion object {
        fun formatSize(bytes: Long): String = when {
            bytes < 0L -> "未知"
            bytes < 1024L -> "$bytes B"
            bytes < 1024L * 1024L -> String.format("%.1f KB", bytes / 1024.0)
            else -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
        }
    }
}

object ChatAttachmentHelper {
    private val TEXT_EXTENSIONS = setOf(
        "txt", "md", "markdown", "json", "jsonl", "csv", "xml", "yaml", "yml", "ini", "toml",
        "log", "kt", "java", "py", "js", "ts", "tsx", "jsx", "c", "cpp", "h", "sh", "html", "css", "sql", "gradle"
    )

    fun importFromUri(context: Context, uri: Uri): UploadedChatAttachment? {
        val appContext = context.applicationContext
        val resolver = appContext.contentResolver
        val mime = resolver.getType(uri).orEmpty().ifBlank { "application/octet-stream" }
        var displayName = "attachment_${System.currentTimeMillis()}"
        var sizeBytes = -1L

        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !c.isNull(nameIdx)) displayName = c.getString(nameIdx).trim().ifBlank { displayName }
                    if (sizeIdx >= 0 && !c.isNull(sizeIdx)) sizeBytes = c.getLong(sizeIdx)
                }
            }
        }

        val safeName = displayName.replace(Regex("[^a-zA-Z0-9._\\-\\u4e00-\\u9fa5]"), "_").take(80)
        val uploadsDir = File(appContext.filesDir, "jarvis/uploads").apply { mkdirs() }
        val targetFile = File(uploadsDir, "${System.currentTimeMillis()}_$safeName")

        val copied = runCatching {
            resolver.openInputStream(uri)?.use { input ->
                FileOutputStream(targetFile).use { output ->
                    val buf = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        total += n
                        if (total > 32L * 1024L * 1024L) break // 上限 32MB
                    }
                    if (sizeBytes < 0L) sizeBytes = total
                }
            } ?: return null
            true
        }.getOrDefault(false)
        if (!copied || !targetFile.isFile) return null

        val ext = displayName.substringAfterLast('.', "").lowercase()
        val kind = when {
            mime.startsWith("image/") || ext in setOf("jpg", "jpeg", "png", "webp", "gif", "bmp") -> "image"
            mime.startsWith("audio/") || ext in setOf("mp3", "wav", "m4a", "aac", "ogg", "flac", "opus") -> "audio"
            mime.startsWith("text/") || ext in TEXT_EXTENSIONS || ext in setOf("pdf", "doc", "docx") -> "document"
            else -> "file"
        }

        val preview = when {
            mime.startsWith("text/") || ext in TEXT_EXTENSIONS -> runCatching {
                targetFile.readText(Charsets.UTF_8).take(4000)
            }.getOrDefault("")
            kind == "image" -> runCatching {
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = 2
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                val bmp = BitmapFactory.decodeFile(targetFile.absolutePath, opts) ?: return@runCatching ""
                val rec = MlKitSupport.chineseRecognizer(context)
                val text = Tasks.await(rec.process(InputImage.fromBitmap(bmp, 0)), 6, TimeUnit.SECONDS).text.trim()
                bmp.recycle()
                text.take(1500)
            }.getOrDefault("")
            else -> ""
        }

        return UploadedChatAttachment(
            displayName = displayName,
            mimeType = mime,
            sizeBytes = sizeBytes,
            localPath = targetFile.absolutePath,
            kind = kind,
            extractedPreview = preview
        )
    }
}
