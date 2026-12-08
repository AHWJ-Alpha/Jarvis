package com.jarvis.app.runtime

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * 全应用设置 AI 自主读写控制器（`app.settings` / `jarvis_app_settings`）：
 * 允许 AI 根据用户的自然语言含义读取和修改应用所有常规设置，
 * 但从底层严格禁止读取或修改任何 API Key / Token（modelApiKey / visionApiKey / apiKey / bridgeToken）。
 */
class AppSettingsManager(private val context: Context) {
    private val appContext = context.applicationContext
    private val configPrefs = appContext.getSharedPreferences("jarvis_config", Context.MODE_PRIVATE)

    fun executeCapability(arguments: JSONObject): CapabilityResult {
        return when (val action = arguments.optString("action", "get").trim().lowercase()) {
            "get", "list", "status" -> getAllSafeSettings()
            "update", "set" -> updateSafeSettings(arguments)
            else -> CapabilityResult(false, "未知的 app.settings action：$action（支持 get / update）")
        }
    }

    fun getAllSafeSettings(): CapabilityResult {
        val floating = FloatingAssistantPreferences.load(appContext)
        val remoteAccess = RemoteAccessManager(appContext)
        val dndData = SocialWatchdogManager(appContext).getDndStatus().data
        val data = JSONObject()
            .put("modeOverride", configPrefs.getString("mode_override", "follow") ?: "follow")
            .put("restrictionMode", configPrefs.getBoolean("restrictionMode", true))
            .put("commandChannelEnabled", configPrefs.getBoolean("commandChannelEnabled", false))
            .put("commandPrefix", configPrefs.getString("commandPrefix", "/claw") ?: "/claw")
            .put("deepThinkingEnabled", configPrefs.getBoolean("deepThinkingEnabled", false))
            .put("reasoningEffort", configPrefs.getString("reasoningEffort", "off") ?: "off")
            .put("modelName", configPrefs.getString("modelName", "") ?: "")
            .put("modelBaseUrl", configPrefs.getString("modelBaseUrl", "") ?: "")
            .put("modelChain", configPrefs.getString("modelChain", "") ?: "")
            .put("deepThinkingModel", configPrefs.getString("deepThinkingModel", "") ?: "")
            .put("visionModel", configPrefs.getString("visionModel", "") ?: "")
            .put("visionBaseUrl", configPrefs.getString("visionBaseUrl", "") ?: "")
            .put("mentorPrompt", configPrefs.getString("mentorPrompt", "") ?: "")
            .put("worldBook", configPrefs.getString("worldBook", "") ?: "")
            .put("floatingEnabled", configPrefs.getBoolean("floatingAssistantEnabled", false))
            .put("floatingSizeDp", floating.sizeDp)
            .put("floatingShape", floating.shape.name.lowercase())
            .put("avatarHideSeconds", floating.hideSeconds)
            .put("doubleGesture", floating.doubleTap.name.lowercase())
            .put("doubleTask", floating.doubleTapTask)
            .put("tripleGesture", floating.tripleTap.name.lowercase())
            .put("tripleTask", floating.tripleTapTask)
            .put("accessibilityAutoConnect", AccessibilityStartupManager(appContext).autoConnect)
            .put("remoteServerEnabled", remoteAccess.enabled)
            .put("remoteDeviceControl", remoteAccess.remoteDeviceControl)
            .put("dnd", dndData)
            .put("apiKeysProtected", true)

        return CapabilityResult(true, "已读取当前全部可配置设置（API Key 已受底层安全保护不予暴露）", data)
    }

    fun updateSafeSettings(arguments: JSONObject): CapabilityResult {
        // 严格底层拦截：禁止 AI 尝试修改或触碰任何 API Key / Token 字段
        val forbiddenHit = FORBIDDEN_SECRET_KEYS.filter { key ->
            arguments.has(key) || (arguments.optJSONObject("settings")?.has(key) == true)
        }
        if (forbiddenHit.isNotEmpty()) {
            return CapabilityResult(
                false,
                "安全限制：不允许 AI 修改或读取任何 API Key / Token 字段（已拦截：${forbiddenHit.joinToString(", ")}）"
            )
        }

        val payload = arguments.optJSONObject("settings") ?: arguments
        val changed = mutableListOf<String>()
        val editor = configPrefs.edit()
        var syncGateway = false
        var floatingChanged = false
        var floatingAppearance = FloatingAssistantPreferences.load(appContext)
        var appearanceDirty = false

        if (payload.has("modeOverride")) {
            val v = payload.optString("modeOverride").trim().lowercase()
            if (v in setOf("follow", "light", "dark")) {
                editor.putString("mode_override", v)
                changed += "modeOverride=$v"
            }
        }
        if (payload.has("restrictionMode")) {
            val v = payload.optBoolean("restrictionMode")
            editor.putBoolean("restrictionMode", v)
            changed += "restrictionMode=$v"
        }
        if (payload.has("commandChannelEnabled")) {
            val v = payload.optBoolean("commandChannelEnabled")
            editor.putBoolean("commandChannelEnabled", v)
            changed += "commandChannelEnabled=$v"
        }
        if (payload.has("commandPrefix")) {
            val v = payload.optString("commandPrefix").trim().ifBlank { "/claw" }
            editor.putString("commandPrefix", v)
            changed += "commandPrefix=$v"
        }
        if (payload.has("deepThinkingEnabled")) {
            val v = payload.optBoolean("deepThinkingEnabled")
            editor.putBoolean("deepThinkingEnabled", v)
            syncGateway = true
            changed += "deepThinkingEnabled=$v"
        }
        if (payload.has("reasoningEffort")) {
            val v = payload.optString("reasoningEffort").trim().lowercase()
            if (v in setOf("off", "minimal", "low", "medium", "high", "max")) {
                editor.putString("reasoningEffort", v)
                if (v != "off") editor.putBoolean("deepThinkingEnabled", true)
                syncGateway = true
                changed += "reasoningEffort=$v"
            }
        }
        if (payload.has("modelName")) {
            val v = payload.optString("modelName").trim()
            if (v.isNotBlank()) {
                editor.putString("modelName", v)
                syncGateway = true
                changed += "modelName=$v"
            }
        }
        if (payload.has("modelBaseUrl")) {
            val v = payload.optString("modelBaseUrl").trim()
            if (v.isNotBlank()) {
                editor.putString("modelBaseUrl", v)
                syncGateway = true
                changed += "modelBaseUrl=$v"
            }
        }
        if (payload.has("modelChain")) {
            val v = payload.optString("modelChain").trim()
            editor.putString("modelChain", v)
            syncGateway = true
            changed += "modelChain已更新"
        }
        if (payload.has("deepThinkingModel")) {
            val v = payload.optString("deepThinkingModel").trim()
            editor.putString("deepThinkingModel", v)
            syncGateway = true
            changed += "deepThinkingModel=$v"
        }
        if (payload.has("visionModel")) {
            val v = payload.optString("visionModel").trim()
            editor.putString("visionModel", v)
            syncGateway = true
            changed += "visionModel=$v"
        }
        if (payload.has("visionBaseUrl")) {
            val v = payload.optString("visionBaseUrl").trim()
            editor.putString("visionBaseUrl", v)
            syncGateway = true
            changed += "visionBaseUrl=$v"
        }
        if (payload.has("mentorPrompt")) {
            val v = payload.optString("mentorPrompt").trim()
            editor.putString("mentorPrompt", v)
            changed += "mentorPrompt已更新"
        }
        if (payload.has("worldBook")) {
            val v = payload.optString("worldBook").trim()
            editor.putString("worldBook", v)
            changed += "worldBook已更新"
        }
        if (payload.has("remoteDeviceControl")) {
            val v = payload.optBoolean("remoteDeviceControl")
            RemoteAccessManager(appContext).remoteDeviceControl = v
            changed += "remoteDeviceControl=$v"
        }
        if (payload.has("remoteServerEnabled")) {
            val v = payload.optBoolean("remoteServerEnabled")
            RemoteAccessManager(appContext).enabled = v
            runCatching {
                androidx.core.content.ContextCompat.startForegroundService(
                    appContext,
                    android.content.Intent(appContext, JarvisBridgeService::class.java)
                        .setAction(JarvisBridgeService.ACTION_SYNC_REMOTE)
                )
            }
            changed += "remoteServerEnabled=$v"
        }
        if (payload.has("accessibilityAutoConnect")) {
            val v = payload.optBoolean("accessibilityAutoConnect")
            AccessibilityStartupManager(appContext).autoConnect = v
            changed += "accessibilityAutoConnect=$v"
        }
        if (payload.has("floatingEnabled")) {
            val v = payload.optBoolean("floatingEnabled")
            editor.putBoolean("floatingAssistantEnabled", v)
            floatingChanged = true
            changed += "floatingEnabled=$v"
            if (v) FloatingAssistantService.show(appContext) else FloatingAssistantService.hide(appContext)
        }
        if (payload.has("floatingSizeDp")) {
            val v = payload.optInt("floatingSizeDp", floatingAppearance.sizeDp).coerceIn(44, 88)
            floatingAppearance = floatingAppearance.copy(sizeDp = v)
            appearanceDirty = true
            changed += "floatingSizeDp=${v}dp"
        }
        if (payload.has("floatingShape")) {
            val raw = payload.optString("floatingShape").trim().lowercase()
            val shape = FloatingShape.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) || it.label == raw }
            if (shape != null) {
                floatingAppearance = floatingAppearance.copy(shape = shape)
                appearanceDirty = true
                changed += "floatingShape=${shape.label}"
            }
        }
        if (payload.has("avatarHideSeconds")) {
            val v = payload.optInt("avatarHideSeconds", floatingAppearance.hideSeconds).coerceIn(3, 300)
            floatingAppearance = floatingAppearance.copy(hideSeconds = v)
            appearanceDirty = true
            changed += "avatarHideSeconds=${v}s"
        }
        if (payload.has("doubleGesture")) {
            val raw = payload.optString("doubleGesture").trim().lowercase()
            val g = FloatingGestureAction.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) || it.label == raw }
            if (g != null) {
                floatingAppearance = floatingAppearance.copy(doubleTap = g)
                appearanceDirty = true
                changed += "doubleGesture=${g.label}"
            }
        }
        if (payload.has("doubleTask")) {
            val v = payload.optString("doubleTask").trim()
            floatingAppearance = floatingAppearance.copy(doubleTapTask = v)
            appearanceDirty = true
            changed += "doubleTask已更新"
        }
        if (payload.has("tripleGesture")) {
            val raw = payload.optString("tripleGesture").trim().lowercase()
            val g = FloatingGestureAction.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) || it.label == raw }
            if (g != null) {
                floatingAppearance = floatingAppearance.copy(tripleTap = g)
                appearanceDirty = true
                changed += "tripleGesture=${g.label}"
            }
        }
        if (payload.has("tripleTask")) {
            val v = payload.optString("tripleTask").trim()
            floatingAppearance = floatingAppearance.copy(tripleTapTask = v)
            appearanceDirty = true
            changed += "tripleTask已更新"
        }

        editor.apply()

        if (appearanceDirty) {
            floatingAppearance.save(appContext)
            FloatingAssistantService.refresh(appContext)
        } else if (!floatingChanged && payload.has("modeOverride")) {
            FloatingAssistantService.refresh(appContext)
        }

        // 勿扰相关设置转发给 SocialWatchdogManager
        val dndArgs = JSONObject()
        if (payload.has("followSystemDnd")) dndArgs.put("followSystemDnd", payload.optBoolean("followSystemDnd"))
        if (payload.has("dndEnabled")) dndArgs.put("dndEnabled", payload.optBoolean("dndEnabled"))
        if (payload.has("dndReplyTemplate")) dndArgs.put("dndReplyTemplate", payload.optString("dndReplyTemplate"))
        if (payload.has("dndUseAiPersona")) dndArgs.put("dndUseAiPersona", payload.optBoolean("dndUseAiPersona"))
        if (payload.has("dndCooldownSeconds")) dndArgs.put("dndCooldownSeconds", payload.optInt("dndCooldownSeconds"))
        if (dndArgs.length() > 0) {
            SocialWatchdogManager(appContext).configureDndMode(dndArgs)
            changed += "勿扰自动代回设置已同步"
        }

        if (syncGateway) {
            runCatching { GatewayConfig(appContext).synchronize() }
        }

        if (changed.isEmpty()) {
            return CapabilityResult(false, "未提供有效的可修改设置字段（API Key 禁止修改）")
        }

        _version.value = _version.value + 1
        return CapabilityResult(
            true,
            "已根据你的意图自动更新 ${changed.size} 项设置：${changed.joinToString("、")}",
            JSONObject()
                .put("changed", JSONArray(changed))
                .put("currentSettings", getAllSafeSettings().data)
        )
    }

    companion object {
        private val _version = MutableStateFlow(0)
        val version: StateFlow<Int> = _version.asStateFlow()

        fun notifyChanged() {
            _version.value = _version.value + 1
        }

        private val FORBIDDEN_SECRET_KEYS = setOf(
            "modelApiKey", "visionApiKey", "apiKey", "api_key", "key", "token", "bridgeToken", "gatewayToken"
        )
    }
}
