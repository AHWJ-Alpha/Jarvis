package com.jarvis.app.runtime

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

data class ModelListResult(
    val ok: Boolean,
    val models: List<String> = emptyList(),
    val latencyMs: Long = 0L,
    val httpCode: Int = 0,
    val message: String = ""
)

data class SpeedTestResult(
    val ok: Boolean,
    val latencyMs: Long = 0L,
    val httpCode: Int = 0,
    val message: String = ""
)

/**
 * 轻量 OpenAI 兼容接口探测工具：支持「获取模型列表」与「接口测速」（不依赖 OpenClaw 重启，直接测当前输入的 URL 与 Key）。
 */
object ModelEndpointProbe {

    private fun normalizeBaseUrl(raw: String): String {
        var url = raw.trim().trimEnd('/')
        if (url.endsWith("/chat/completions")) {
            url = url.removeSuffix("/chat/completions")
        } else if (url.endsWith("/models")) {
            url = url.removeSuffix("/models")
        }
        return url.trimEnd('/')
    }

    suspend fun fetchModels(baseUrl: String, apiKey: String): ModelListResult = withContext(Dispatchers.IO) {
        val base = normalizeBaseUrl(baseUrl)
        if (base.isBlank()) {
            return@withContext ModelListResult(ok = false, message = "请先填写模型 Base URL")
        }
        val key = apiKey.trim()
        val start = System.currentTimeMillis()
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("$base/models").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 12_000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "Jarvis/1.0")
                if (key.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer $key")
                }
            }
            val code = conn.responseCode
            val latency = System.currentTimeMillis() - start
            val body = readBody(conn, code in 200..299)
            if (code !in 200..299) {
                val errHint = extractErrorMessage(body).ifBlank { "HTTP $code" }
                return@withContext ModelListResult(
                    ok = false,
                    latencyMs = latency,
                    httpCode = code,
                    message = "获取模型失败（HTTP $code · ${latency}ms）：$errHint"
                )
            }
            val models = parseModelIds(body)
            if (models.isEmpty()) {
                return@withContext ModelListResult(
                    ok = false,
                    latencyMs = latency,
                    httpCode = code,
                    message = "接口返回成功（${latency}ms），但未解析到可用模型列表"
                )
            }
            ModelListResult(
                ok = true,
                models = models,
                latencyMs = latency,
                httpCode = code,
                message = "已获取 ${models.size} 个模型（${latency}ms），点击下方模型名即可选用"
            )
        } catch (e: Exception) {
            val latency = System.currentTimeMillis() - start
            ModelListResult(
                ok = false,
                latencyMs = latency,
                message = "获取模型异常（${latency}ms）：${e.message ?: e.javaClass.simpleName}"
            )
        } finally {
            conn?.disconnect()
        }
    }

    suspend fun speedTest(baseUrl: String, apiKey: String, modelName: String): SpeedTestResult = withContext(Dispatchers.IO) {
        val base = normalizeBaseUrl(baseUrl)
        if (base.isBlank()) {
            return@withContext SpeedTestResult(ok = false, message = "请先填写模型 Base URL")
        }
        val key = apiKey.trim()
        val model = modelName.trim()

        // 若已填模型名，直接发一条极短对话请求测真实推理延迟；未填则测 /models 连通与鉴权延迟。
        if (model.isBlank()) {
            val res = fetchModels(base, key)
            return@withContext if (res.ok) {
                SpeedTestResult(
                    ok = true,
                    latencyMs = res.latencyMs,
                    httpCode = res.httpCode,
                    message = "Key 可用 · 接口延迟 ${res.latencyMs}ms（共 ${res.models.size} 个模型，点「获取模型」可选用）"
                )
            } else {
                SpeedTestResult(
                    ok = false,
                    latencyMs = res.latencyMs,
                    httpCode = res.httpCode,
                    message = res.message
                )
            }
        }

        val start = System.currentTimeMillis()
        var conn: HttpURLConnection? = null
        try {
            val payload = JSONObject().apply {
                put("model", model)
                put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "hi")))
                put("max_tokens", 5)
                put("stream", false)
            }.toString()

            conn = (URL("$base/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 10_000
                readTimeout = 20_000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "Jarvis/1.0")
                if (key.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer $key")
                }
                outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val latency = System.currentTimeMillis() - start
            val body = readBody(conn, code in 200..299)
            if (code in 200..299) {
                val rating = when {
                    latency < 800 -> "极快"
                    latency < 2000 -> "良好"
                    latency < 5000 -> "偏慢"
                    else -> "较慢"
                }
                SpeedTestResult(
                    ok = true,
                    latencyMs = latency,
                    httpCode = code,
                    message = "测速成功 · $model 响应 ${latency}ms（$rating · HTTP $code）"
                )
            } else {
                val errHint = extractErrorMessage(body).ifBlank { "HTTP $code" }
                SpeedTestResult(
                    ok = false,
                    latencyMs = latency,
                    httpCode = code,
                    message = "测速失败（HTTP $code · ${latency}ms）：$errHint"
                )
            }
        } catch (e: Exception) {
            val latency = System.currentTimeMillis() - start
            SpeedTestResult(
                ok = false,
                latencyMs = latency,
                message = "测速失败（${latency}ms）：${e.message ?: e.javaClass.simpleName}"
            )
        } finally {
            conn?.disconnect()
        }
    }

    private fun readBody(conn: HttpURLConnection, ok: Boolean): String {
        val stream = (if (ok) conn.inputStream else conn.errorStream) ?: return ""
        return BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
    }

    private fun parseModelIds(raw: String): List<String> {
        val trimmed = raw.trim()
        val result = LinkedHashSet<String>()
        try {
            if (trimmed.startsWith("[")) {
                extractIdsFromArray(JSONArray(trimmed), result)
            } else if (trimmed.startsWith("{")) {
                val obj = JSONObject(trimmed)
                obj.optJSONArray("data")?.let { extractIdsFromArray(it, result) }
                if (result.isEmpty()) {
                    obj.optJSONArray("models")?.let { extractIdsFromArray(it, result) }
                }
            }
        } catch (_: Exception) {
        }
        return result.toList().sorted()
    }

    private fun extractIdsFromArray(arr: JSONArray, out: MutableSet<String>) {
        for (i in 0 until arr.length()) {
            val item = arr.opt(i)
            when (item) {
                is String -> item.trim().takeIf { it.isNotEmpty() }?.let(out::add)
                is JSONObject -> {
                    val id = item.optString("id").ifBlank { item.optString("name") }.trim()
                    if (id.isNotEmpty()) out.add(id)
                }
            }
        }
    }

    private fun extractErrorMessage(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return try {
            val obj = JSONObject(trimmed)
            val err = obj.opt("error")
            when (err) {
                is JSONObject -> err.optString("message").ifBlank { err.toString() }
                is String -> err
                else -> obj.optString("message").ifBlank { trimmed.take(120) }
            }
        } catch (_: Exception) {
            trimmed.take(120)
        }
    }
}
