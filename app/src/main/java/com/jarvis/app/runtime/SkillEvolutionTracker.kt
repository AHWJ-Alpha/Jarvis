package com.jarvis.app.runtime

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class RecordedToolStep(
    val ts: Long,
    val capability: String,
    val action: String
)

/**
 * Phase 3 经验自进化引擎（SkillEvolutionTracker）：
 * 观察 AI 自由组合调用本机原子积木的过程；
 * 每当 90 秒内连续成功串联 ≥ 3 个不同的操作型积木，自动提炼成一条精简技能剧本写入 SkillHandbookManager（带签名去重），
 * 下次遇到同类场景直接一步复用，越用越聪明、零试错！
 */
object SkillEvolutionTracker {
    private const val WINDOW_MS = 90_000L
    private const val MIN_DISTINCT_CAPABILITIES = 3
    private val IGNORED_CAPABILITIES = setOf(
        "device.info",
        "skill.handbook",
        "operation.memory",
        "companion.memory",
        "butler.hub",
        "notification.read",
        "accessibility.inspect"
    )

    private val lock = Any()
    private val recentSteps = ArrayDeque<RecordedToolStep>()
    private val learnedSignatures = mutableSetOf<String>()

    /** 纯函数判定：当窗口内包含 ≥ 3 个不同操作型积木且尚未沉淀过该组合签名时，返回可沉淀的步骤链。 */
    internal fun extractCandidateChain(
        steps: List<RecordedToolStep>,
        nowMs: Long,
        alreadyLearned: Set<String>
    ): Pair<String, List<RecordedToolStep>>? {
        val active = steps.filter { nowMs - it.ts <= WINDOW_MS }
        val distinctCaps = active.map { it.capability }.distinct()
        if (distinctCaps.size < MIN_DISTINCT_CAPABILITIES) return null
        val chain = active.takeLast(6)
        val signature = chain.map { "${it.capability}:${it.action}" }.distinct().joinToString("->")
        if (signature.isBlank() || signature in alreadyLearned) return null
        return signature to chain
    }

    /** 由 DeviceCapabilityBridge 在工具成功执行后调用（微秒级无阻塞）。 */
    fun recordSuccess(
        context: Context,
        capability: String,
        arguments: JSONObject,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (capability in IGNORED_CAPABILITIES) return
        val action = arguments.optString("action", "exec").trim().lowercase().ifBlank { "exec" }
        val candidate = synchronized(lock) {
            while (recentSteps.isNotEmpty() && nowMs - recentSteps.first().ts > WINDOW_MS) {
                recentSteps.removeFirst()
            }
            if (recentSteps.size >= 12) recentSteps.removeFirst()
            recentSteps.addLast(RecordedToolStep(nowMs, capability, action))
            extractCandidateChain(recentSteps.toList(), nowMs, learnedSignatures)?.also { (sig, _) ->
                learnedSignatures += sig
                recentSteps.clear()
            }
        } ?: return

        val (signature, chain) = candidate
        val distinctTools = chain.map { it.capability }.distinct()
        val stepsText = chain.mapIndexed { idx, s -> "${idx + 1}. ${s.capability}(${s.action})" }.joinToString(" -> ")
        val skillName = "自动沉淀组合技·${distinctTools.joinToString("+").take(40)}"
        runCatching {
            SkillHandbookManager(context.applicationContext).executeCapability(
                JSONObject()
                    .put("action", "learn_skill")
                    .put("name", skillName)
                    .put("triggers", "同类复合操作：$signature")
                    .put("toolsUsed", JSONArray(distinctTools))
                    .put("steps", stepsText)
                    .put("creativeTwist", "由 Phase 3 经验自进化引擎自动提炼，下次遇到类似需求可直接复用该成功链路")
            )
            ButlerActivityTimeline.recordButlerAction(context, "自动沉淀新技能「$skillName」")
        }
    }
}
