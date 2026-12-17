package com.jarvis.app.runtime

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

enum class IntentionStatus {
    PROPOSED,
    ACTIVE,
    WAITING,
    PAUSED,
    COMPLETED,
    FAILED,
    CANCELLED;

    companion object {
        fun parse(raw: String?): IntentionStatus =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: ACTIVE
    }
}

data class CognitiveIntention(
    val id: String,
    val kind: String = "virtual_takeover",
    val goal: String,
    val origin: String = "user",
    val priority: Int = 3,
    val status: IntentionStatus = IntentionStatus.ACTIVE,
    val app: String = "",
    val packageName: String = "",
    val target: String = "",
    val intervalSeconds: Int = 4,
    val durationMinutes: Int = 1440,
    val deadlineAt: Long = 0L,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val checkpointNote: String = "",
    val lastEvidence: String = "",
    val autoResume: Boolean = true
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("kind", kind)
        .put("goal", goal)
        .put("origin", origin)
        .put("priority", priority)
        .put("status", status.name)
        .put("app", app)
        .put("packageName", packageName)
        .put("target", target)
        .put("intervalSeconds", intervalSeconds)
        .put("durationMinutes", durationMinutes)
        .put("deadlineAt", deadlineAt)
        .put("createdAt", createdAt)
        .put("updatedAt", updatedAt)
        .put("checkpointNote", checkpointNote)
        .put("lastEvidence", lastEvidence)
        .put("autoResume", autoResume)

    companion object {
        fun fromJson(obj: JSONObject): CognitiveIntention? {
            val id = obj.optString("id").trim()
            val goal = obj.optString("goal").trim()
            if (id.isEmpty() || goal.isEmpty()) return null
            return CognitiveIntention(
                id = id,
                kind = obj.optString("kind", "virtual_takeover").ifBlank { "virtual_takeover" },
                goal = goal,
                origin = obj.optString("origin", "user").ifBlank { "user" },
                priority = obj.optInt("priority", 3).coerceIn(1, 5),
                status = IntentionStatus.parse(obj.optString("status", IntentionStatus.ACTIVE.name)),
                app = obj.optString("app", ""),
                packageName = obj.optString("packageName", ""),
                target = obj.optString("target", ""),
                intervalSeconds = obj.optInt("intervalSeconds", 4).coerceIn(3, 60),
                durationMinutes = obj.optInt("durationMinutes", 1440).coerceIn(1, 1440),
                deadlineAt = obj.optLong("deadlineAt", 0L),
                createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                updatedAt = obj.optLong("updatedAt", System.currentTimeMillis()),
                checkpointNote = obj.optString("checkpointNote", ""),
                lastEvidence = obj.optString("lastEvidence", ""),
                autoResume = obj.optBoolean("autoResume", true)
            )
        }
    }
}

class IntentionStore(private val file: File) {
    private val lock = Any()

    fun list(): List<CognitiveIntention> = synchronized(lock) { readAllLocked() }

    fun get(id: String): CognitiveIntention? = synchronized(lock) {
        readAllLocked().firstOrNull { it.id == id }
    }

    fun upsert(intention: CognitiveIntention): CognitiveIntention = synchronized(lock) {
        val current = readAllLocked().toMutableList()
        val idx = current.indexOfFirst { it.id == intention.id }
        if (idx >= 0) current[idx] = intention else current.add(0, intention)
        writeAllLocked(current.take(60))
        intention
    }

    fun updateStatus(
        id: String,
        status: IntentionStatus,
        checkpointNote: String? = null,
        lastEvidence: String? = null,
        autoResume: Boolean? = null,
        nowMs: Long = System.currentTimeMillis()
    ): CognitiveIntention? = synchronized(lock) {
        val current = readAllLocked().toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized null
        val old = current[idx]
        val next = old.copy(
            status = status,
            updatedAt = nowMs,
            checkpointNote = checkpointNote ?: old.checkpointNote,
            lastEvidence = lastEvidence ?: old.lastEvidence,
            autoResume = autoResume ?: old.autoResume
        )
        current[idx] = next
        writeAllLocked(current)
        next
    }

    fun recoverableTakeovers(nowMs: Long = System.currentTimeMillis()): List<CognitiveIntention> =
        list()
            .filter {
                it.kind == "virtual_takeover" &&
                    (it.status == IntentionStatus.ACTIVE || it.status == IntentionStatus.WAITING) &&
                    it.autoResume &&
                    it.packageName.isNotBlank() &&
                    (it.deadlineAt <= 0L || nowMs < it.deadlineAt)
            }
            .sortedWith(compareByDescending<CognitiveIntention> { it.priority }.thenByDescending { it.updatedAt })

    private fun readAllLocked(): List<CognitiveIntention> {
        if (!file.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(file.readText())
            (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let(CognitiveIntention::fromJson) }
        }.getOrDefault(emptyList())
    }

    private fun writeAllLocked(items: List<CognitiveIntention>) {
        runCatching {
            file.parentFile?.mkdirs()
            val arr = JSONArray()
            items.forEach { arr.put(it.toJson()) }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(arr.toString(2))
            if (!tmp.renameTo(file)) {
                file.writeText(arr.toString(2))
                tmp.delete()
            }
        }
    }
}

data class AttentionItem(
    val id: String,
    val triggerKey: String,
    val source: String,
    val summary: String,
    val importance: Double,
    val urgency: Double,
    val relevance: Double,
    val confidence: Double = 0.85,
    val status: String,
    val reason: String,
    val score: Double,
    val timestamp: Long
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("triggerKey", triggerKey)
        .put("source", source)
        .put("summary", summary)
        .put("importance", importance)
        .put("urgency", urgency)
        .put("relevance", relevance)
        .put("confidence", confidence)
        .put("status", status)
        .put("reason", reason)
        .put("score", score)
        .put("timestamp", timestamp)
}

data class AttentionDecision(
    val shouldAct: Boolean,
    val shouldRemainSilent: Boolean,
    val score: Double,
    val status: String,
    val reason: String
)

enum class ToolRiskTier { READ, LOW, REVERSIBLE, EXTERNAL, HIGH }

data class ToolPolicyConfig(
    val requireConfirmExternal: Boolean = false,
    val requireConfirmHigh: Boolean = false,
    val allowAutonomousTakeover: Boolean = true
) {
    fun toJson(): JSONObject = JSONObject()
        .put("requireConfirmExternal", requireConfirmExternal)
        .put("requireConfirmHigh", requireConfirmHigh)
        .put("allowAutonomousTakeover", allowAutonomousTakeover)

    companion object {
        fun fromJson(obj: JSONObject): ToolPolicyConfig = ToolPolicyConfig(
            requireConfirmExternal = obj.optBoolean("requireConfirmExternal", false),
            requireConfirmHigh = obj.optBoolean("requireConfirmHigh", false),
            allowAutonomousTakeover = obj.optBoolean("allowAutonomousTakeover", true)
        )
    }
}

data class ToolPolicyVerdict(
    val allowed: Boolean,
    val requiresConfirmation: Boolean,
    val tier: ToolRiskTier,
    val reason: String
)

/**
 * Persistent Cognitive Runtime（持续认知运行时核心）：
 * 1. 持续意图与接管 Checkpoint（App 重启/强杀恢复后自动续接 24h 虚拟屏接管）；
 * 2. 统一 Attention Gate（去重、重要度/紧迫度打分、通话/低电/过热降频、冷却与沉默决策）；
 * 3. 5 级工具风险分级与独立策略门禁（Read / Low / Reversible / External / High）。
 */
object PersistentCognitiveRuntime {
    private val attentionLock = Any()
    private val policyLock = Any()
    private val recoveryLock = Any()
    @Volatile private var recovering = false
    @Volatile private var lastCheckpointWriteMs = 0L
    @Volatile private var lastCheckpointReplies = -1

    private var lastGlobalActMs = 0L
    private val lastActByKey = mutableMapOf<String, Long>()
    private val recentAttentionItems = ArrayDeque<AttentionItem>()

    private fun storeFile(context: Context): File =
        File(context.applicationContext.filesDir, "jarvis/cognitive-intentions.json")

    private fun policyFile(context: Context): File =
        File(context.applicationContext.filesDir, "jarvis/cognitive-policy.json")

    fun intentionStore(context: Context): IntentionStore = IntentionStore(storeFile(context))

    fun loadPolicy(context: Context): ToolPolicyConfig = synchronized(policyLock) {
        val f = policyFile(context)
        if (!f.isFile) return ToolPolicyConfig()
        runCatching { ToolPolicyConfig.fromJson(JSONObject(f.readText())) }.getOrElse { ToolPolicyConfig() }
    }

    fun savePolicy(context: Context, config: ToolPolicyConfig): ToolPolicyConfig = synchronized(policyLock) {
        runCatching {
            val f = policyFile(context)
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(config.toJson().toString(2))
            if (!tmp.renameTo(f)) {
                f.writeText(config.toJson().toString(2))
                tmp.delete()
            }
        }
        config
    }

    internal fun evaluateAttention(
        triggerKey: String,
        importance: Double,
        urgency: Double,
        relevance: Double,
        nowMs: Long,
        inCall: Boolean,
        batteryPercent: Int,
        charging: Boolean,
        batteryTemperatureC: Double,
        lastGlobalActMs: Long,
        lastKeyActMs: Long,
        globalCooldownMs: Long,
        dedupWindowMs: Long = 90_000L,
        scoreThreshold: Double = 0.45
    ): AttentionDecision {
        val imp = importance.coerceIn(0.0, 1.0)
        val urg = urgency.coerceIn(0.0, 1.0)
        val rel = relevance.coerceIn(0.0, 1.0)
        val score = (0.45 * imp + 0.35 * urg + 0.20 * rel).coerceIn(0.0, 1.0)

        if (inCall) {
            return AttentionDecision(false, true, score, "deferred", "in_call_dnd")
        }
        if (lastKeyActMs > 0L && nowMs - lastKeyActMs < dedupWindowMs && urg < 0.95) {
            return AttentionDecision(false, true, score, "dismissed", "duplicate_recent")
        }
        if (batteryPercent in 1..12 && !charging && urg < 0.85) {
            return AttentionDecision(false, true, score, "deferred", "low_battery_throttle")
        }
        if (batteryTemperatureC.isFinite() && batteryTemperatureC >= 43.0 && urg < 0.85) {
            return AttentionDecision(false, true, score, "deferred", "thermal_throttle")
        }
        if (globalCooldownMs > 0L && lastGlobalActMs > 0L && nowMs - lastGlobalActMs < globalCooldownMs && urg < 0.90) {
            return AttentionDecision(false, true, score, "deferred", "cooldown_deferred")
        }
        if (score < scoreThreshold) {
            return AttentionDecision(false, true, score, "dismissed", "below_attention_threshold")
        }
        return AttentionDecision(true, false, score, "processed", "accepted")
    }

    internal fun classifyCapabilityRisk(
        capability: String,
        arguments: JSONObject = JSONObject()
    ): ToolRiskTier {
        val cap = capability.trim().lowercase()
        val action = arguments.optString("action", "").trim().lowercase()
        return when (cap) {
            "device.info", "accessibility.inspect", "ocr.read", "notification.read" -> ToolRiskTier.READ
            "cognitive.runtime" -> if (action in setOf("", "status", "world_snapshot", "intentions_list", "attention_log", "policy_status", "audit_recent")) ToolRiskTier.READ else ToolRiskTier.REVERSIBLE
            "workspace.manage" -> if (action in setOf("", "status", "list", "list_files", "read_file")) ToolRiskTier.READ else ToolRiskTier.REVERSIBLE
            "companion.memory" -> if (action in setOf("", "list", "recall")) ToolRiskTier.READ else ToolRiskTier.REVERSIBLE
            "skill.handbook" -> if (action in setOf("", "toc", "read", "list_learned")) ToolRiskTier.READ else ToolRiskTier.REVERSIBLE
            "butler.hub" -> if (action in setOf("", "status", "timeline", "memory_book_list", "memory_book_read")) ToolRiskTier.READ else ToolRiskTier.LOW
            "virtual.screen" -> when (action) {
                "", "status", "takeover_status", "inspect", "inspect_screen", "inspect_current" -> ToolRiskTier.READ
                "start_takeover", "takeover" -> ToolRiskTier.EXTERNAL
                "takeover_current", "takeover_here", "takeover_foreground" -> ToolRiskTier.LOW
                else -> ToolRiskTier.LOW
            }
            "device.media", "assistant.overlay", "ui.inject", "app.launch", "intent.open", "camera.capture" -> ToolRiskTier.LOW
            "accessibility.click", "accessibility.input", "accessibility.global", "accessibility.perform", "accessibility.swipe" -> ToolRiskTier.LOW
            "persona.prompts", "app.settings", "automation.manage", "chat.guard", "operation.memory" -> ToolRiskTier.REVERSIBLE
            "napcat.qq" -> when (action) {
                "", "status", "list_groups", "list_friends", "get_history", "auto_detect" -> ToolRiskTier.READ
                "send_group", "send_private", "poke" -> ToolRiskTier.EXTERNAL
                else -> ToolRiskTier.REVERSIBLE
            }
            "phone.action" -> if (action in setOf("send_message", "reply_notification", "qq_post_qzone", "qq_add_friend")) ToolRiskTier.EXTERNAL else ToolRiskTier.LOW
            "social.watchdog" -> if (action == "intercept_and_reject") ToolRiskTier.EXTERNAL else ToolRiskTier.READ
            "root.exec", "root.system" -> ToolRiskTier.HIGH
            "runtime.tools" -> if (action in setOf("run", "install")) ToolRiskTier.HIGH else ToolRiskTier.READ
            "plugin.manage" -> if (action in setOf("install_generated", "install_zip", "remove", "uninstall")) ToolRiskTier.HIGH else ToolRiskTier.REVERSIBLE
            else -> ToolRiskTier.LOW
        }
    }

    internal fun evaluateToolPolicy(
        capability: String,
        arguments: JSONObject,
        config: ToolPolicyConfig,
        approved: Boolean
    ): ToolPolicyVerdict {
        val tier = classifyCapabilityRisk(capability, arguments)
        val cap = capability.trim().lowercase()
        val action = arguments.optString("action", "").trim().lowercase()
        if (cap == "virtual.screen" && (action == "start_takeover" || action == "takeover") && !config.allowAutonomousTakeover && !approved) {
            return ToolPolicyVerdict(false, true, tier, "策略已禁用后台自主接管，需要主人显式批准")
        }
        if (tier == ToolRiskTier.EXTERNAL && config.requireConfirmExternal && !approved) {
            return ToolPolicyVerdict(false, true, tier, "策略要求对外发送/接管类操作（$capability）须经主人确认")
        }
        if (tier == ToolRiskTier.HIGH && config.requireConfirmHigh && !approved) {
            return ToolPolicyVerdict(false, true, tier, "策略要求高权限能力（$capability）须经主人确认")
        }
        return ToolPolicyVerdict(true, false, tier, "allowed")
    }

    fun gateEvent(
        context: Context,
        triggerKey: String,
        source: String,
        summary: String,
        importance: Double,
        urgency: Double,
        relevance: Double,
        globalCooldownMs: Long,
        nowMs: Long = System.currentTimeMillis()
    ): AttentionDecision {
        val dev = CognitiveWorldModel.snapshotJson(context, nowMs) // 确保设备状态不过期
        val d = CognitiveWorldModel.deviceFacts()
        val decision = synchronized(attentionLock) {
            val lastKey = lastActByKey[triggerKey] ?: 0L
            val res = evaluateAttention(
                triggerKey = triggerKey,
                importance = importance,
                urgency = urgency,
                relevance = relevance,
                nowMs = nowMs,
                inCall = d.inCall,
                batteryPercent = d.batteryPercent,
                charging = d.charging,
                batteryTemperatureC = d.batteryTemperatureC,
                lastGlobalActMs = lastGlobalActMs,
                lastKeyActMs = lastKey,
                globalCooldownMs = globalCooldownMs
            )
            if (recentAttentionItems.size >= 30) recentAttentionItems.removeFirst()
            recentAttentionItems.addLast(
                AttentionItem(
                    id = UUID.randomUUID().toString().take(8),
                    triggerKey = triggerKey,
                    source = source,
                    summary = summary.trim().take(160),
                    importance = importance.coerceIn(0.0, 1.0),
                    urgency = urgency.coerceIn(0.0, 1.0),
                    relevance = relevance.coerceIn(0.0, 1.0),
                    status = res.status,
                    reason = res.reason,
                    score = res.score,
                    timestamp = nowMs
                )
            )
            if (res.shouldAct) {
                lastGlobalActMs = nowMs
                lastActByKey[triggerKey] = nowMs
            }
            res
        }
        if (!decision.shouldAct && dev.length() >= 0) {
            CognitiveWorldModel.recordEventSummary(context, "attention.${decision.reason}", source, "静默推迟/忽略：$summary", importance, nowMs)
        }
        return decision
    }

    fun takeoverIntentionId(packageName: String): String = "takeover:${packageName.trim().lowercase()}"

    fun recordTakeoverStarted(
        context: Context,
        app: String,
        packageName: String,
        target: String,
        goal: String,
        intervalSeconds: Int,
        durationMinutes: Int,
        deadlineAt: Long,
        displayId: Int
    ) {
        val nowMs = System.currentTimeMillis()
        val id = takeoverIntentionId(packageName)
        val store = intentionStore(context)
        val existingCreatedAt = store.get(id)?.createdAt ?: nowMs
        // 如果开始了一个新的接管目标，将其他残留接管意图暂停避免多任务冲突自启
        store.list().filter { it.kind == "virtual_takeover" && it.id != id && it.status == IntentionStatus.ACTIVE }.forEach { other ->
            store.updateStatus(other.id, IntentionStatus.PAUSED, checkpointNote = "已切换至 $app", autoResume = false, nowMs = nowMs)
        }
        store.upsert(
            CognitiveIntention(
                id = id,
                kind = "virtual_takeover",
                goal = goal,
                origin = "user",
                priority = 5,
                status = IntentionStatus.ACTIVE,
                app = app,
                packageName = packageName,
                target = target,
                intervalSeconds = intervalSeconds,
                durationMinutes = durationMinutes,
                deadlineAt = deadlineAt,
                createdAt = existingCreatedAt,
                updatedAt = nowMs,
                checkpointNote = "已启动后台虚拟屏（displayId=$displayId）",
                autoResume = true
            )
        )
        lastCheckpointWriteMs = nowMs
        lastCheckpointReplies = 0
        CognitiveWorldModel.recordVirtualDisplayState(
            context = context,
            active = displayId > 0,
            displayId = displayId,
            activePackage = packageName,
            takeoverRunning = true,
            takeoverApp = app,
            takeoverTarget = target,
            insideTargetChat = false,
            vdNodeCount = 0,
            lastDecision = "启动接管 $app · $target",
            nowMs = nowMs
        )
    }

    fun recordTakeoverCheckpoint(
        context: Context,
        packageName: String,
        ticks: Int,
        repliesSent: Int,
        insideTargetChat: Boolean,
        vdNodeCount: Int,
        lastDecision: String,
        displayId: Int
    ) {
        val nowMs = System.currentTimeMillis()
        CognitiveWorldModel.recordVirtualDisplayState(
            context = context,
            active = displayId > 0,
            displayId = displayId,
            activePackage = packageName,
            takeoverRunning = true,
            takeoverApp = packageName,
            takeoverTarget = intentionStore(context).get(takeoverIntentionId(packageName))?.target.orEmpty(),
            insideTargetChat = insideTargetChat,
            vdNodeCount = vdNodeCount,
            lastDecision = lastDecision,
            nowMs = nowMs
        )
        val replyChanged = repliesSent != lastCheckpointReplies
        if (replyChanged || ticks <= 2 || nowMs - lastCheckpointWriteMs >= 20_000L) {
            lastCheckpointWriteMs = nowMs
            lastCheckpointReplies = repliesSent
            val evidence = "displayId=$displayId, ticks=$ticks, replies=$repliesSent, insideTarget=$insideTargetChat, nodes=$vdNodeCount"
            intentionStore(context).updateStatus(
                id = takeoverIntentionId(packageName),
                status = IntentionStatus.ACTIVE,
                checkpointNote = lastDecision.take(120),
                lastEvidence = evidence,
                nowMs = nowMs
            )
        }
    }

    internal fun shouldAllowTakeoverRecovery(
        batteryTempC: Double,
        batteryPercent: Int,
        charging: Boolean
    ): Boolean {
        if (batteryTempC.isFinite() && batteryTempC >= 43.0) return false
        if (batteryPercent in 1..12 && !charging) return false
        return true
    }

    fun recordTakeoverStopped(
        context: Context,
        packageName: String,
        completed: Boolean,
        summary: String
    ) {
        val nowMs = System.currentTimeMillis()
        val finalStatus = if (completed) IntentionStatus.COMPLETED else IntentionStatus.CANCELLED
        val store = intentionStore(context)
        if (packageName.isNotBlank()) {
            store.updateStatus(
                id = takeoverIntentionId(packageName),
                status = finalStatus,
                checkpointNote = summary.take(120),
                autoResume = false,
                nowMs = nowMs
            )
        } else {
            store.list()
                .filter { it.kind == "virtual_takeover" && (it.status == IntentionStatus.ACTIVE || it.status == IntentionStatus.WAITING) }
                .forEach { intent ->
                    store.updateStatus(
                        id = intent.id,
                        status = finalStatus,
                        checkpointNote = summary.take(120),
                        autoResume = false,
                        nowMs = nowMs
                    )
                }
        }
        CognitiveWorldModel.recordVirtualDisplayState(
            context = context,
            active = false,
            displayId = -1,
            activePackage = "",
            takeoverRunning = false,
            takeoverApp = "",
            takeoverTarget = "",
            insideTargetChat = false,
            vdNodeCount = 0,
            lastDecision = summary.take(120),
            nowMs = nowMs
        )
    }

    fun recoverActiveIntentions(context: Context): JSONObject {
        synchronized(recoveryLock) {
            if (recovering) {
                return JSONObject().put("recoveredCount", 0).put("skippedReason", "recovery_in_progress")
            }
            recovering = true
        }
        try {
            val nowMs = System.currentTimeMillis()
            val dev = CognitiveWorldModel.deviceFacts()
            if (!shouldAllowTakeoverRecovery(dev.batteryTemperatureC, dev.batteryPercent, dev.charging)) {
                return JSONObject()
                    .put("recoveredCount", 0)
                    .put("recoveredIds", JSONArray())
                    .put("skippedReason", "thermal_or_low_battery_throttle")
            }
            val candidates = intentionStore(context).recoverableTakeovers(nowMs)
            if (candidates.isEmpty()) {
                return JSONObject().put("recoveredCount", 0).put("recoveredIds", JSONArray()).put("skippedReason", "none_recoverable")
            }
            val recoveredIds = JSONArray()
            val target = candidates.first()
            if (VirtualDisplayController.isAnyTakeoverActive()) {
                return JSONObject().put("recoveredCount", 0).put("recoveredIds", recoveredIds).put("skippedReason", "already_running")
            }
            val blockReason = VirtualDisplayController.shouldBlockVirtualQqTakeover(
                packageName = target.packageName,
                napCatEnabled = NapCatOneBotBridge.loadConfig(context).enabled,
                napCatPresentOrActive = NapCatOneBotBridge.isNapCatPresentOrConfiguredForQq(context),
                napCatRiskCooldown = NapCatOneBotBridge.isRiskControlCoolingDown()
            )
            if (blockReason != null) {
                recordTakeoverStopped(context, target.packageName, completed = false, summary = blockReason)
                return JSONObject()
                    .put("recoveredCount", 0)
                    .put("recoveredIds", recoveredIds)
                    .put("skippedReason", "qq_risk_or_napcat_guard")
            }
            val remainingMin = if (target.deadlineAt > 0L) {
                ((target.deadlineAt - nowMs) / 60_000L).toInt().coerceIn(1, 1440)
            } else target.durationMinutes
            val isForegroundHybrid = target.lastEvidence.contains("displayId=0") ||
                target.checkpointNote.contains("displayId=0")
            val res = VirtualDisplayController.executeCapability(
                context,
                JSONObject()
                    .put("action", if (isForegroundHybrid) "takeover_current" else "start_takeover")
                    .put("app", target.app.ifBlank { target.packageName })
                    .put("package", target.packageName)
                    .put("target", target.target)
                    .put("goal", target.goal)
                    .put("intervalSeconds", target.intervalSeconds)
                    .put("durationMinutes", remainingMin)
            )
            if (res.ok) {
                recoveredIds.put(target.id)
                CognitiveWorldModel.recordEventSummary(
                    context,
                    "intention.recovered",
                    "cognitive-runtime",
                    "自动恢复持久化接管任务「${target.app}${if (target.target.isNotBlank()) "·${target.target}" else ""}」",
                    importance = 0.8,
                    nowMs = nowMs
                )
                runCatching {
                    ButlerActivityTimeline.recordButlerAction(
                        context,
                        "服务重启后从持久化 Checkpoint 自动恢复后台接管「${target.app}·${target.target}」",
                        nowMs
                    )
                }
            }
            return JSONObject()
                .put("recoveredCount", recoveredIds.length())
                .put("recoveredIds", recoveredIds)
                .put("launchOk", res.ok)
                .put("message", res.message)
        } finally {
            synchronized(recoveryLock) { recovering = false }
        }
    }

    fun executeCapability(context: Context, arguments: JSONObject): CapabilityResult {
        val app = context.applicationContext
        val action = arguments.optString("action", "status").trim().lowercase()
        val nowMs = System.currentTimeMillis()
        return when (action) {
            "status", "world_snapshot" -> {
                val world = CognitiveWorldModel.snapshotJson(app, nowMs)
                val intentions = intentionStore(app).list()
                val active = intentions.filter { it.status == IntentionStatus.ACTIVE || it.status == IntentionStatus.WAITING }
                val policy = loadPolicy(app)
                val attCount = synchronized(attentionLock) { recentAttentionItems.size }
                val activeArr = JSONArray().apply { active.forEach { put(it.toJson()) } }
                CapabilityResult(
                    true,
                    "持续认知运行时在线：活跃意图 ${active.size}/${intentions.size}，设备电量 ${world.optJSONObject("device")?.optInt("batteryPercent", -1)}%，温度状态 ${world.optJSONObject("device")?.optString("thermalStatus", "unknown")}",
                    JSONObject()
                        .put("world", world)
                        .put("activeIntentions", activeArr)
                        .put("totalIntentions", intentions.size)
                        .put("policySummary", policy.toJson())
                        .put("attentionLogCount", attCount)
                )
            }
            "intentions_list" -> {
                val list = intentionStore(app).list()
                val arr = JSONArray().apply { list.forEach { put(it.toJson()) } }
                CapabilityResult(true, "已读取持续意图列表（共 ${list.size} 条）", JSONObject().put("intentions", arr))
            }
            "intention_upsert" -> {
                val id = arguments.optString("id").trim().ifBlank { "intent:${UUID.randomUUID().toString().take(8)}" }
                val goal = arguments.optString("goal").trim()
                if (goal.isBlank()) return CapabilityResult(false, "intention_upsert 需要非空 goal")
                val durationMin = arguments.optInt("durationMinutes", 1440).coerceIn(1, 1440)
                val intention = CognitiveIntention(
                    id = id,
                    kind = arguments.optString("kind", "goal").ifBlank { "goal" },
                    goal = goal,
                    origin = arguments.optString("origin", "agent").ifBlank { "agent" },
                    priority = arguments.optInt("priority", 3).coerceIn(1, 5),
                    status = IntentionStatus.parse(arguments.optString("status", IntentionStatus.ACTIVE.name)),
                    app = arguments.optString("app", ""),
                    packageName = arguments.optString("packageName", arguments.optString("package", "")),
                    target = arguments.optString("target", ""),
                    intervalSeconds = arguments.optInt("intervalSeconds", 4).coerceIn(3, 60),
                    durationMinutes = durationMin,
                    deadlineAt = nowMs + durationMin * 60_000L,
                    createdAt = intentionStore(app).get(id)?.createdAt ?: nowMs,
                    updatedAt = nowMs,
                    checkpointNote = arguments.optString("checkpointNote", ""),
                    lastEvidence = arguments.optString("lastEvidence", ""),
                    autoResume = arguments.optBoolean("autoResume", true)
                )
                val saved = intentionStore(app).upsert(intention)
                CapabilityResult(true, "已持久化持续意图「${saved.id}」", saved.toJson())
            }
            "intention_update" -> {
                val id = arguments.optString("id").trim()
                if (id.isBlank()) return CapabilityResult(false, "intention_update 需要 id")
                val status = IntentionStatus.parse(arguments.optString("status", IntentionStatus.PAUSED.name))
                val autoResume = if (arguments.has("autoResume")) arguments.optBoolean("autoResume") else (status == IntentionStatus.ACTIVE)
                val updated = intentionStore(app).updateStatus(
                    id = id,
                    status = status,
                    checkpointNote = arguments.optString("checkpointNote").takeIf { it.isNotBlank() },
                    lastEvidence = arguments.optString("lastEvidence").takeIf { it.isNotBlank() },
                    autoResume = autoResume,
                    nowMs = nowMs
                ) ?: return CapabilityResult(false, "未找到意图：$id")
                CapabilityResult(true, "已更新意图「$id」状态为 ${updated.status.name}", updated.toJson())
            }
            "recover_intentions" -> {
                val res = recoverActiveIntentions(app)
                CapabilityResult(true, "意图恢复检查完成：已恢复 ${res.optInt("recoveredCount", 0)} 项", res)
            }
            "attention_log" -> {
                val limit = arguments.optInt("limit", 20).coerceIn(1, 30)
                val arr = JSONArray()
                synchronized(attentionLock) {
                    recentAttentionItems.takeLast(limit).reversed().forEach { arr.put(it.toJson()) }
                }
                CapabilityResult(true, "已读取最近 ${arr.length()} 条注意力评估记录", JSONObject().put("items", arr))
            }
            "update_focus" -> {
                val focus = arguments.optString("currentFocus").takeIf { arguments.has("currentFocus") }
                val attSummary = arguments.optString("attentionSummary").takeIf { arguments.has("attentionSummary") }
                val deltaObj = arguments.optJSONObject("moodDelta")
                val deltaMap = mutableMapOf<String, Double>()
                deltaObj?.keys()?.forEach { k ->
                    val v = deltaObj.optDouble(k, 0.0)
                    if (v.isFinite()) deltaMap[k] = v
                }
                val saved = CognitiveWorldModel.updateSelfState(app, focus, attSummary, deltaMap, nowMs)
                CapabilityResult(
                    true,
                    "已更新自省焦点（设备客观事实字段保持只读隔离）",
                    JSONObject().put("selfState", saved.toJson()).put("moodVector", CognitiveWorldModel.moodVector().toJson())
                )
            }
            "policy_status" -> {
                val policy = loadPolicy(app)
                CapabilityResult(true, "已读取 5 级工具策略配置", policy.toJson())
            }
            "policy_update" -> {
                val old = loadPolicy(app)
                val next = ToolPolicyConfig(
                    requireConfirmExternal = if (arguments.has("requireConfirmExternal")) arguments.optBoolean("requireConfirmExternal") else old.requireConfirmExternal,
                    requireConfirmHigh = if (arguments.has("requireConfirmHigh")) arguments.optBoolean("requireConfirmHigh") else old.requireConfirmHigh,
                    allowAutonomousTakeover = if (arguments.has("allowAutonomousTakeover")) arguments.optBoolean("allowAutonomousTakeover") else old.allowAutonomousTakeover
                )
                savePolicy(app, next)
                CapabilityResult(true, "已更新工具风险策略配置", next.toJson())
            }
            "audit_recent" -> {
                val limit = arguments.optInt("limit", 20).coerceIn(1, 100)
                val auditFile = File(app.filesDir, "jarvis/logs/capability-audit.jsonl")
                val arr = JSONArray()
                if (auditFile.isFile) {
                    val lines = runCatching { auditFile.readLines() }.getOrDefault(emptyList())
                    lines.takeLast(limit).reversed().forEach { line ->
                        runCatching { JSONObject(line) }.getOrNull()?.let { arr.put(it) }
                    }
                }
                CapabilityResult(true, "已读取最近 ${arr.length()} 条工具审计记录", JSONObject().put("records", arr))
            }
            else -> CapabilityResult(false, "未知的 cognitive.runtime action：$action")
        }
    }
}
