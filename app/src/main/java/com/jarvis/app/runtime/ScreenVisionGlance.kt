package com.jarvis.app.runtime

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * 视觉“随时看”按需识图引擎（ScreenVisionGlance）：
 * - 平时 0 耗电、0 截屏、0 Token；
 * - 仅在 AI 主动想看一眼主人屏幕上的图片/视频/表情包时触发：
 *   1. 自动跳过银行/支付/锁屏/通话等隐私与免打扰场景；
 *   2. Root 抓取 1 帧并压缩为长边 ≤ 720px 的轻量 JPEG（~40KB），阅后即焚临时文件；
 *   3. 调用手机已配置的识图模型（留空自动回退主对话模型）看懂画面，并写入 O(1) 行为时间线。
 */
object ScreenVisionGlance {

    fun glance(context: Context, prompt: String = "用简短自然的中文描述手机屏幕上正在看的图片、视频画面或主要内容（1~2句话）。"): CapabilityResult {
        val app = context.applicationContext
        val fgPkg = ForegroundAppTracker.currentPackage().orEmpty()
        if (fgPkg.isNotBlank() && ButlerActivityTimeline.isSensitivePackage(fgPkg)) {
            return CapabilityResult(false, "隐私护栏：当前位于敏感/支付界面，已拒绝截屏识图")
        }
        if (runCatching { ProactiveAssistantManager(app).isInCall() }.getOrDefault(false)) {
            return CapabilityResult(false, "免打扰护栏：当前通话中，跳过屏幕视觉查看")
        }

        val prefs = app.getSharedPreferences("jarvis_config", Context.MODE_PRIVATE)
        val baseUrl = prefs.getString("visionBaseUrl", "")?.trim().orEmpty()
            .ifBlank { prefs.getString("modelBaseUrl", "")?.trim().orEmpty() }
            .trimEnd('/')
        val model = prefs.getString("visionModel", "")?.trim().orEmpty()
            .ifBlank { prefs.getString("modelName", "")?.trim().orEmpty() }
        val apiKey = prefs.getString("visionApiKey", "")?.trim().orEmpty()
            .ifBlank { prefs.getString("modelApiKey", "")?.trim().orEmpty() }
        if (baseUrl.isBlank() || model.isBlank()) {
            return CapabilityResult(false, "未配置识图或对话模型，无法视觉查看屏幕")
        }

        val b64 = captureCompressedBase64(app)
            ?: return CapabilityResult(false, "截屏失败（需要 Root 完全模式权限）")

        return analyzeBase64(app, b64, fgPkg, prompt)
    }

    /** 直接分析本机已存在的图片/截屏文件（供 ScreenshotWatcher 自动看一眼主人的每张截屏）。 */
    fun analyzeImageFile(
        context: Context,
        filePath: String,
        prompt: String = "主人刚刚手动截了这张屏。用1~2句简短自然的中文描述这张截图里的核心画面、文字或人物内容，方便你立刻和主人搭话或吐槽。"
    ): CapabilityResult {
        val app = context.applicationContext
        val fgPkg = ForegroundAppTracker.currentPackage().orEmpty()
        if (fgPkg.isNotBlank() && ButlerActivityTimeline.isSensitivePackage(fgPkg)) {
            return CapabilityResult(false, "隐私护栏：当前位于敏感/支付界面，跳过截屏识图")
        }
        val b64 = compressFileToBase64(app, filePath)
            ?: return CapabilityResult(false, "无法读取截屏文件：$filePath")
        return analyzeBase64(app, b64, fgPkg, prompt)
    }

    private fun analyzeBase64(app: Context, b64: String, fgPkg: String, prompt: String): CapabilityResult {
        val prefs = app.getSharedPreferences("jarvis_config", Context.MODE_PRIVATE)
        val baseUrl = prefs.getString("visionBaseUrl", "")?.trim().orEmpty()
            .ifBlank { prefs.getString("modelBaseUrl", "")?.trim().orEmpty() }
            .trimEnd('/')
        val model = prefs.getString("visionModel", "")?.trim().orEmpty()
            .ifBlank { prefs.getString("modelName", "")?.trim().orEmpty() }
        val apiKey = prefs.getString("visionApiKey", "")?.trim().orEmpty()
            .ifBlank { prefs.getString("modelApiKey", "")?.trim().orEmpty() }
        if (baseUrl.isBlank() || model.isBlank()) {
            return CapabilityResult(false, "未配置识图或对话模型，无法视觉查看屏幕")
        }

        val endpoint = if (baseUrl.endsWith("/chat/completions")) baseUrl else "$baseUrl/chat/completions"
        val userContent = JSONArray()
            .put(JSONObject().put("type", "text").put("text", prompt.ifBlank { "简短描述屏幕上正在看的内容" }))
            .put(
                JSONObject()
                    .put("type", "image_url")
                    .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$b64"))
            )
        val req = JSONObject()
            .put("model", model)
            .put("stream", false)
            .put("max_tokens", 900)
            .put(
                "messages",
                JSONArray().put(JSONObject().put("role", "user").put("content", userContent))
            )

        return runCatching {
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 8_000
                readTimeout = 35_000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                if (apiKey.isNotBlank()) setRequestProperty("Authorization", "Bearer $apiKey")
            }
            try {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(req.toString()) }
                val code = conn.responseCode
                val raw = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code in 200..299) {
                    val msgObj = JSONObject(raw).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                    val content = msgObj?.optString("content").orEmpty().trim()
                    val reasoning = msgObj?.optString("reasoning_content").orEmpty().trim()
                    val desc = content.ifBlank { reasoning.take(260) }
                    if (desc.isBlank()) {
                        CapabilityResult(false, "识图模型返回空描述")
                    } else {
                        runCatching {
                            ButlerActivityTimeline.recordScreenView(app, fgPkg.ifBlank { "screen" }, "画面：$desc")
                        }
                        CapabilityResult(
                            true,
                            "已看清屏幕画面：$desc",
                            JSONObject().put("description", desc).put("package", fgPkg).put("model", model)
                        )
                    }
                } else {
                    val errDetail = raw.replace(Regex("\\s+"), " ").trim().take(160)
                    val suffix = if (errDetail.isNotBlank()) "：$errDetail" else ""
                    CapabilityResult(false, "识图接口返回 HTTP $code$suffix（当前模型可能不支持多模态图片输入）")
                }
            } finally {
                conn.disconnect()
            }
        }.getOrElse {
            CapabilityResult(false, "识图调用异常：${it.message ?: it.javaClass.simpleName}")
        }
    }

    private fun compressBitmapToBase64(rawBmp: Bitmap): String {
        val scaled = scaleDown(rawBmp, 720)
        if (scaled !== rawBmp) rawBmp.recycle()
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 60, out)
        scaled.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun compressFileToBase64(context: Context, path: String): String? {
        return try {
            val file = File(path)
            val rawBmp = if (file.canRead() && file.length() >= 1024L) {
                BitmapFactory.decodeFile(file.absolutePath)
            } else {
                val safeSrc = path.replace("'", "'\\''")
                val bytes = RootSystemController.execBinary("cat '$safeSrc'", 4_000L)
                if (bytes != null && bytes.size >= 1024) BitmapFactory.decodeByteArray(bytes, 0, bytes.size) else null
            } ?: return null
            compressBitmapToBase64(rawBmp)
        } catch (_: Exception) {
            null
        }
    }

    private fun captureCompressedBase64(context: Context): String? {
        return try {
            val bytes = RootSystemController.execBinary("screencap -p", 6_000L)
            if (bytes != null && bytes.size >= 1024) {
                val rawBmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (rawBmp != null) return compressBitmapToBase64(rawBmp)
            }
            val tmpFile = File(context.cacheDir, "jarvis_glance_${System.currentTimeMillis()}.png")
            try {
                val p = tmpFile.absolutePath
                val (ok, _) = RootSystemController.execFast("screencap -p '$p' && chmod 644 '$p'", 6_000L)
                if (!ok) null else compressFileToBase64(context, p)
            } finally {
                runCatching { tmpFile.delete() }
            }
        } catch (_: Exception) {
            null
        }
    }

    internal fun scaleDown(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val longest = max(w, h)
        if (longest <= maxEdge || longest <= 0) return bitmap
        val ratio = maxEdge.toFloat() / longest.toFloat()
        return Bitmap.createScaledBitmap(bitmap, (w * ratio).toInt().coerceAtLeast(1), (h * ratio).toInt().coerceAtLeast(1), true)
    }
}
