package com.jarvis.app.runtime

import android.content.Context
import android.content.Intent
import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList

data class FloatingAssistantSnapshot(
    val taskLabel: String = "",
    val operation: String = "",
    val completedOperations: Int = 0,
    val attemptedOperations: Int = 0,
    val busy: Boolean = false,
    val result: String = "",
    val returnPackage: String? = null,
    val showReturnChoice: Boolean = false,
    val hadAccessibilityOperation: Boolean = false,
    val accessibilityActive: Boolean = false
)

/** In-process progress/events shared by the task coordinator, device bridge and overlay. */
object FloatingAssistantController {
    interface OverlayStealthHandler {
        fun hideForCapture(): Boolean
        fun restoreAfterCapture()
    }

    @Volatile
    var snapshot: FloatingAssistantSnapshot = FloatingAssistantSnapshot()
        private set

    @Volatile
    private var stealthHandler: OverlayStealthHandler? = null
    private val captureLock = Any()

    private val listeners = CopyOnWriteArrayList<(FloatingAssistantSnapshot) -> Unit>()
    @Volatile private var pendingVoiceOrigin: String? = null

    fun registerStealthHandler(handler: OverlayStealthHandler?) {
        stealthHandler = handler
    }

    fun <T> withOverlayHiddenForCapture(settleMs: Long = 160L, block: () -> T): T = synchronized(captureLock) {
        val handler = stealthHandler
        val hidden = runCatching { handler?.hideForCapture() == true }.getOrDefault(false)
        if (hidden && settleMs > 0L) {
            runCatching { Thread.sleep(settleMs) }
        }
        try {
            block()
        } finally {
            if (hidden) {
                runCatching { handler?.restoreAfterCapture() }
            }
        }
    }
    fun observe(listener: (FloatingAssistantSnapshot) -> Unit) {
        listeners += listener
        listener(snapshot)
    }

    fun removeObserver(listener: (FloatingAssistantSnapshot) -> Unit) {
        listeners -= listener
    }

    fun taskStarted(label: String) {
        val origin = if (label == "悬浮窗对话") pendingVoiceOrigin ?: ForegroundAppTracker.currentPackage()
            else ForegroundAppTracker.currentPackage()
        pendingVoiceOrigin = null
        publish(FloatingAssistantSnapshot(taskLabel = label, busy = true, returnPackage = origin))
    }

    fun rememberVoiceOrigin() {
        pendingVoiceOrigin = ForegroundAppTracker.currentPackage()
    }

    fun clearVoiceOrigin() {
        pendingVoiceOrigin = null
    }

    fun isAccessibilityInterferingOperation(label: String): Boolean {
        val norm = label.trim().lowercase()
        if (norm.isEmpty()) return false
        return norm.startsWith("accessibility.") ||
            norm == "phone.action" ||
            norm == "app.launch" ||
            norm == "ocr.read" ||
            norm == "butler.hub" ||
            norm.startsWith("screen.") ||
            norm == "openclaw_action" ||
            norm.startsWith("jarvis_phone_") ||
            norm.startsWith("jarvis_app_") ||
            norm.startsWith("jarvis_screen_") ||
            norm.startsWith("jarvis_ocr_")
    }

    fun operationStarted(label: String) {
        val old = snapshot
        val a11yOp = isAccessibilityInterferingOperation(label)
        if (!old.busy && !a11yOp) return
        publish(
            old.copy(
                operation = label,
                result = if (old.busy) "" else old.result,
                hadAccessibilityOperation = old.hadAccessibilityOperation || a11yOp,
                accessibilityActive = old.accessibilityActive || a11yOp
            )
        )
    }

    fun operationFinished(success: Boolean) {
        val old = snapshot
        if (!old.busy && !old.accessibilityActive) return
        publish(old.copy(
            operation = "",
            attemptedOperations = if (old.busy) old.attemptedOperations + 1 else old.attemptedOperations,
            completedOperations = if (old.busy) old.completedOperations + if (success) 1 else 0 else old.completedOperations,
            accessibilityActive = false
        ))
    }

    fun taskFinished(result: String, suppressReturnChoice: Boolean = false) {
        val old = snapshot
        publish(old.copy(
            operation = "",
            busy = false,
            accessibilityActive = false,
            result = result.take(220),
            showReturnChoice = !suppressReturnChoice && old.hadAccessibilityOperation && old.returnPackage != null
        ))
    }

    fun dismissReturnChoice() = publish(snapshot.copy(showReturnChoice = false, returnPackage = null, hadAccessibilityOperation = false))

    fun reportLaunchFailure(message: String) {
        Log.w("JarvisFloating", message)
        val old = snapshot
        publish(old.copy(result = message.take(220), showReturnChoice = false))
    }

    fun showBubbleMessage(message: String, label: String = "主动助理") {
        val old = snapshot
        publish(old.copy(
            taskLabel = if (old.busy) old.taskLabel else label,
            result = message.take(280)
        ))
    }

    fun resetForServiceStart() {
        if (!snapshot.busy && snapshot.showReturnChoice) dismissReturnChoice()
    }

    private fun publish(next: FloatingAssistantSnapshot) {
        snapshot = next
        listeners.forEach { listener -> runCatching { listener(next) } }
    }
}

enum class FloatingLaunchAction { VOICE_TASK, OPEN_MAIN_CHAT }
/** Remembers the last user-facing app seen by the enabled accessibility service. */
object ForegroundAppTracker {
    private const val MAX_AGE_MS = 20 * 60 * 1000L
    @Volatile private var lastPackage: String? = null
    @Volatile private var lastSeenAt: Long = 0L
    @Volatile private var lastExternalPackageName: String? = null
    @Volatile private var lastExternalSeenAt: Long = 0L

    fun record(packageName: String?) {
        val name = packageName?.trim().orEmpty()
        if (name.isBlank() || isTransientSystemUi(name)) return
        val now = System.currentTimeMillis()
        lastPackage = name
        lastSeenAt = now
        if (!name.equals("com.jarvis.app", ignoreCase = true)) {
            lastExternalPackageName = name
            lastExternalSeenAt = now
        }
    }

    fun currentPackage(): String? = lastPackage?.takeIf {
        System.currentTimeMillis() - lastSeenAt in 0..MAX_AGE_MS
    }

    fun lastExternalPackage(): String? = lastExternalPackageName?.takeIf {
        System.currentTimeMillis() - lastExternalSeenAt in 0..MAX_AGE_MS
    }

    fun launch(context: Context, packageName: String): Boolean {
        if (packageName.isBlank()) return false
        val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
        return runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private fun isTransientSystemUi(packageName: String): Boolean {
        val name = packageName.lowercase()
        return name in setOf(
            "com.android.systemui", "com.android.permissioncontroller", "com.google.android.googlequicksearchbox",
            "com.miui.securitycenter", "com.miui.voiceassist", "com.xiaomi.mibrain.speech"
        ) || name.contains("inputmethod") || name.contains("keyboard") || name.contains("speech") || name.contains("voice")
    }
}
