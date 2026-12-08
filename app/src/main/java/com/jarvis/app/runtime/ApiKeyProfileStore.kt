package com.jarvis.app.runtime

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class ApiKeyProfile(
    val id: String = UUID.randomUUID().toString().take(8),
    val label: String,
    val apiKey: String,
    val baseUrl: String = "",
    val modelName: String = "",
    val createdAt: Long = System.currentTimeMillis()
) {
    fun maskedKey(): String {
        val k = apiKey.trim()
        if (k.length <= 8) return if (k.isEmpty()) "未填写" else "••••"
        return "${k.take(4)}••••${k.takeLast(4)}"
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("label", label)
        .put("apiKey", apiKey)
        .put("baseUrl", baseUrl)
        .put("modelName", modelName)
        .put("createdAt", createdAt)

    companion object {
        fun fromJson(obj: JSONObject): ApiKeyProfile = ApiKeyProfile(
            id = obj.optString("id").ifBlank { UUID.randomUUID().toString().take(8) },
            label = obj.optString("label").ifBlank { "未命名方案" },
            apiKey = obj.optString("apiKey"),
            baseUrl = obj.optString("baseUrl"),
            modelName = obj.optString("modelName"),
            createdAt = obj.optLong("createdAt", System.currentTimeMillis())
        )
    }
}

/**
 * 本地多 API Key 方案管理器：仅由设置界面管理，绝不暴露给任何 AI 工具。
 */
object ApiKeyProfileStore {
    private val lock = Any()

    private fun storeFile(context: Context): File =
        File(context.applicationContext.filesDir, "jarvis/api_key_profiles.json")

    fun loadAll(context: Context): Pair<List<ApiKeyProfile>, String> = synchronized(lock) {
        val root = readRoot(context)
        val activeId = root.optString("activeId", "")
        val arr = root.optJSONArray("profiles") ?: JSONArray()
        val list = mutableListOf<ApiKeyProfile>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val p = ApiKeyProfile.fromJson(obj)
            if (p.apiKey.isNotBlank()) list += p
        }
        list to activeId
    }

    fun saveProfile(context: Context, profile: ApiKeyProfile, markActive: Boolean = false): List<ApiKeyProfile> =
        synchronized(lock) {
            val root = readRoot(context)
            val arr = root.optJSONArray("profiles") ?: JSONArray()
            val list = mutableListOf<ApiKeyProfile>()
            var replaced = false
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val existing = ApiKeyProfile.fromJson(obj)
                if (existing.id == profile.id) {
                    list += profile
                    replaced = true
                } else {
                    list += existing
                }
            }
            if (!replaced) list += profile
            val nextArr = JSONArray()
            list.forEach { nextArr.put(it.toJson()) }
            root.put("profiles", nextArr)
            if (markActive) root.put("activeId", profile.id)
            writeRoot(context, root)
            list
        }

    fun setActive(context: Context, profileId: String) = synchronized(lock) {
        val root = readRoot(context)
        root.put("activeId", profileId)
        writeRoot(context, root)
    }

    fun deleteProfile(context: Context, profileId: String): List<ApiKeyProfile> = synchronized(lock) {
        val root = readRoot(context)
        val arr = root.optJSONArray("profiles") ?: JSONArray()
        val list = mutableListOf<ApiKeyProfile>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val p = ApiKeyProfile.fromJson(obj)
            if (p.id != profileId) list += p
        }
        val nextArr = JSONArray()
        list.forEach { nextArr.put(it.toJson()) }
        root.put("profiles", nextArr)
        if (root.optString("activeId") == profileId) root.put("activeId", "")
        writeRoot(context, root)
        list
    }

    private fun readRoot(context: Context): JSONObject = runCatching {
        val f = storeFile(context)
        if (f.isFile) JSONObject(f.readText()) else JSONObject()
    }.getOrDefault(JSONObject())

    private fun writeRoot(context: Context, root: JSONObject) {
        runCatching {
            val f = storeFile(context)
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(root.toString(2))
            if (!tmp.renameTo(f)) {
                f.writeText(root.toString(2))
                tmp.delete()
            }
        }
    }
}
