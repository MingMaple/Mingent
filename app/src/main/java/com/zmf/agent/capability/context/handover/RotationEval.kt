package com.zmf.agent.capability.context.handover

import com.zmf.agent.core.model.ChatMessage
import org.json.JSONArray
import org.json.JSONObject

/** 清理/换任评估用到的重复与事件信号，只统计最近一次压缩之后的消息。 */
data class RotationSignals(
    val repeatErrors: Int = 0,
    val repeatFiles: Int = 0,
    val repeatCalls: Int = 0,
    val milestone: Boolean = false,
    val userRequest: Boolean = false
)

/** 评估输入：与 `dsh-handover 1.4.0` 的 `judgeRotationScore` 同口径。 */
data class RotationInput(
    val windowTokens: Int = 0,
    val used: Int? = null,
    val softTokens: Int? = null,
    val roi: Double? = null,
    val roiHistory: List<Double> = emptyList(),
    val lowRoiStreak: Int? = null,
    val cumulativeShadowedTokens: Int = 0,
    val shadowedHistory: List<Int> = emptyList(),
    val repeatErrors: Int = 0,
    val repeatFiles: Int = 0,
    val repeatCalls: Int = 0,
    val milestone: Boolean = false,
    val userRequest: Boolean = false,
    val roiFloor: Double = RotationEval.ROI_FLOOR,
    val threshold: Int = RotationEval.THRESHOLD
)

/** 评估结果：分数、是否命中、是否因低水位静默与中文理由。 */
data class RotationAssessment(
    val score: Int,
    val threshold: Int,
    val hit: Boolean,
    val muted: Boolean,
    val reasons: List<String>,
    val conditions: Map<String, Int> = emptyMap()
)

/**
 * 会话级评估状态：累计遮蔽、压缩收益历史、连续低收益与已提示标记。
 *
 * 落盘在 `ChatSession.rotationState`（JSON 字符串）；旧会话缺键时按默认值读。
 * 换任评估命中后按「清空上下文」办理，因此本状态只决定是否注入提示，不直接清空。
 */
data class RotationState(
    val shadowedTotal: Int = 0,
    val shadowedHistory: List<Int> = emptyList(),
    val roi: Double? = null,
    val roiHistory: List<Double> = emptyList(),
    val lowRoiStreak: Int = 0,
    /** 待校准的压缩前请求水位；压缩成功时写入，下一请求按当前水位结算收益。 */
    val pendingBefore: Int? = null,
    /** 待校准那次压缩的遮蔽 token 量，用于判断下一次读数是否尚未刷新。 */
    val pendingShadowed: Int = 0,
    val pendingRetries: Int = 0,
    val notified: Boolean = false,
    val lastCheckAt: Long = 0L,
    val lastCheckCount: Int = -1,
    val lastHit: Boolean = false,
    val lastMuted: Boolean = false,
    val lastScore: Int = 0,
    val lastThreshold: Int = RotationEval.THRESHOLD,
    val lastReasons: List<String> = emptyList()
) {

    fun toJson(): String {
        val obj = JSONObject()
        obj.put("shadowedTotal", shadowedTotal)
        obj.put("shadowedHistory", JSONArray(shadowedHistory))
        if (roi != null && roi.isFinite()) obj.put("roi", roi)
        obj.put("roiHistory", JSONArray(roiHistory.filter { it.isFinite() }))
        obj.put("lowRoiStreak", lowRoiStreak)
        if (pendingBefore != null && pendingBefore > 0) obj.put("pendingBefore", pendingBefore)
        if (pendingShadowed > 0) obj.put("pendingShadowed", pendingShadowed)
        if (pendingRetries > 0) obj.put("pendingRetries", pendingRetries)
        obj.put("notified", notified)
        obj.put("lastCheckAt", lastCheckAt)
        obj.put("lastCheckCount", lastCheckCount)
        obj.put("lastHit", lastHit)
        obj.put("lastMuted", lastMuted)
        obj.put("lastScore", lastScore)
        obj.put("lastThreshold", lastThreshold)
        obj.put("lastReasons", JSONArray(lastReasons))
        return obj.toString()
    }

    companion object {
        fun parse(raw: String?): RotationState {
            if (raw.isNullOrBlank()) return RotationState()
            return try {
                val obj = JSONObject(raw)
                val shadowHist = ArrayList<Int>()
                obj.optJSONArray("shadowedHistory")?.let { array ->
                    for (i in 0 until array.length()) shadowHist.add(array.optInt(i, 0))
                }
                val roiHist = ArrayList<Double>()
                obj.optJSONArray("roiHistory")?.let { array ->
                    for (i in 0 until array.length()) {
                        val value = array.optDouble(i, Double.NaN)
                        if (value.isFinite()) roiHist.add(value)
                    }
                }
                val reasons = ArrayList<String>()
                obj.optJSONArray("lastReasons")?.let { array ->
                    for (i in 0 until array.length()) {
                        val text = array.optString(i, "")
                        if (text.isNotBlank()) reasons.add(text)
                    }
                }
                val roi = if (obj.has("roi")) {
                    obj.optDouble("roi", Double.NaN).takeIf { it.isFinite() }
                } else {
                    null
                }
                RotationState(
                    shadowedTotal = obj.optInt("shadowedTotal", 0),
                    shadowedHistory = shadowHist,
                    roi = roi,
                    roiHistory = roiHist,
                    lowRoiStreak = obj.optInt("lowRoiStreak", 0),
                    pendingBefore = if (obj.has("pendingBefore")) {
                        obj.optInt("pendingBefore", 0).takeIf { it > 0 }
                    } else {
                        null
                    },
                    pendingShadowed = obj.optInt("pendingShadowed", 0),
                    pendingRetries = obj.optInt("pendingRetries", 0),
                    notified = obj.optBoolean("notified", false),
                    lastCheckAt = obj.optLong("lastCheckAt", 0L),
                    lastCheckCount = obj.optInt("lastCheckCount", -1),
                    lastHit = obj.optBoolean("lastHit", false),
                    lastMuted = obj.optBoolean("lastMuted", false),
                    lastScore = obj.optInt("lastScore", 0),
                    lastThreshold = obj.optInt("lastThreshold", RotationEval.THRESHOLD),
                    lastReasons = reasons
                )
            } catch (e: Exception) {
                RotationState()
            }
        }
    }
}

/** 一次请求评估的结果：新状态与需要注入的提示（null 表示本次不注入）。 */
data class RotationDecision(
    val state: RotationState,
    val prompt: String?
)

/**
 * `dsh-handover 1.4.0` 换任评估的 APP 移植：评分与阈值按插件实现，
 * 命中后办理的是清空上下文（`/clear` 授权 + `context_clear`），不是换任。
 */
object RotationEval {

    const val ROI_FLOOR = 0.30
    const val THRESHOLD = 3
    const val CHECK_GAP_MS = 60_000L

    private const val ROI_LOW = 1
    private const val ROI_SEVERE = 2
    private const val ROI_STREAK = 3
    private const val SHADOW_2X = 1
    private const val SHADOW_4X = 2
    private const val CADENCE_LOW = 1
    private const val CADENCE_HIGH = 2
    private const val REPEAT_ONE = 1
    private const val REPEAT_MULTI = 2
    private const val MILESTONE = 2
    private const val USER_REQUEST = 3
    private const val REPEAT_COUNT = 3
    private const val REPEAT_FILE_COUNT = 5
    private const val REPEAT_CALL_COUNT = 5
    /** 校准重试上限：与插件一致，超过后改用最后读数结算。 */
    private const val SETTLE_RETRIES = 8

    /** 整条用户消息就是清空/重置要求时才算；讨论、长文与疑问句不算。 */
    private val USER_REQUEST_RE = Regex(
        "^(?:请|现在|马上|立即|立刻|直接|帮我)?\\s*(?:办理)?\\s*" +
            "(?:换任|重置上下文|重置会话|清空上下文|清空会话|清空|新开会话|新开一个会话|重开一个会话|" +
            "交接给下一任|交给下一任)(?:\\u5427)?[。.\\uFF01\\x21]?$"
    )
    private val MILESTONE_RE = Regex("里程碑|阶段性完成|阶段完成|收尾阶段|交付完成")
    private val READ_TOOL_RE = Regex("^(read|read_file|fs_read|view_image|read_text)$", RegexOption.IGNORE_CASE)
    private val PATH_KEYS = listOf("file_path", "path", "target", "notebook_path", "source", "destination")

    /** 换任评估的纯评分：五项判据按分值相加，达到门槛即命中。 */
    fun judge(input: RotationInput): RotationAssessment {
        val reasons = ArrayList<String>()
        val conditions = LinkedHashMap<String, Int>()
        val floor = if (input.roiFloor > 0 && input.roiFloor.isFinite()) input.roiFloor else ROI_FLOOR

        // 判据一：压缩收益。连续 2 次低于下限，或单次低于下限的一半。
        val hist = input.roiHistory.filter { it.isFinite() }
        val roi = input.roi ?: hist.lastOrNull()
        var streak = input.lowRoiStreak ?: run {
            var count = 0
            for (i in hist.indices.reversed()) {
                if (hist[i] < floor) count++ else break
            }
            count
        }
        var roiPoints = 0
        if (roi != null && roi < floor) {
            if (streak >= 2) {
                roiPoints = ROI_STREAK
                reasons.add("压缩收益连续 $streak 次低于 ${pctText(floor)}（最近 ${pctText(roi)}）")
            } else if (roi < floor * 0.5) {
                roiPoints = ROI_SEVERE
                reasons.add("压缩收益 ${pctText(roi)}，低于下限的一半")
            } else {
                roiPoints = ROI_LOW
                reasons.add("压缩收益 ${pctText(roi)} 低于 ${pctText(floor)}")
            }
        }
        conditions["roi"] = roiPoints

        // 判据二：累计遮蔽。2 倍、4 倍窗口两档；单独不触发。
        val window = input.windowTokens
        val shadow = input.cumulativeShadowedTokens
        val shadowRatio = if (window > 0 && shadow > 0) shadow.toDouble() / window else null
        var shadowPoints = 0
        if (shadowRatio != null) {
            if (shadowRatio >= 4.0) {
                shadowPoints = SHADOW_4X
                reasons.add("累计遮蔽 ${"%.1f".format(shadowRatio)} 倍窗口")
            } else if (shadowRatio >= 2.0) {
                shadowPoints = SHADOW_2X
                reasons.add("累计遮蔽 ${"%.1f".format(shadowRatio)} 倍窗口")
            }
        }
        conditions["shadow"] = shadowPoints

        // 判据三：压缩节奏。本次遮蔽与上次的比，至少 3 次压缩后才判。
        val shadowHist = input.shadowedHistory.filter { it > 0 }
        var cadencePoints = 0
        if (shadowHist.size >= 3) {
            val cur = shadowHist[shadowHist.size - 1]
            val prev = shadowHist[shadowHist.size - 2]
            val prev2 = shadowHist[shadowHist.size - 3]
            val ratio = if (prev > 0) cur.toDouble() / prev else null
            val prevRatio = if (prev2 > 0) prev.toDouble() / prev2 else null
            if (ratio != null && ratio < 0.5) {
                if (ratio < 0.25 || (prevRatio != null && prevRatio < 0.5)) {
                    cadencePoints = CADENCE_HIGH
                    reasons.add("压缩增量比连续走低（最近 ${"%.2f".format(ratio)}）")
                } else {
                    cadencePoints = CADENCE_LOW
                    reasons.add("压缩增量比 ${"%.2f".format(ratio)} 低于 0.5")
                }
            }
        }
        conditions["cadence"] = cadencePoints

        // 判据四：重复与循环。门槛 3 次，避免把正常重试与重读算进来。
        val kinds = ArrayList<String>()
        if (input.repeatErrors >= REPEAT_COUNT) kinds.add("同一错误 ${input.repeatErrors} 次")
        if (input.repeatFiles >= REPEAT_FILE_COUNT) kinds.add("同一文件读取 ${input.repeatFiles} 次")
        if (input.repeatCalls >= REPEAT_CALL_COUNT) kinds.add("同工具同参数 ${input.repeatCalls} 次")
        val repeatPoints = when {
            kinds.isEmpty() -> 0
            kinds.size >= 2 -> REPEAT_MULTI
            else -> REPEAT_ONE
        }
        if (kinds.isNotEmpty()) reasons.add(kinds.joinToString("；"))
        conditions["repeat"] = repeatPoints

        // 判据五：里程碑或用户要求。用户要求可直接命中，里程碑作加分项。
        var eventPoints = 0
        if (input.userRequest) {
            eventPoints = USER_REQUEST
            reasons.add("用户明确要求清空上下文")
        } else if (input.milestone) {
            eventPoints = MILESTONE
            reasons.add("已到里程碑")
        }
        conditions["milestone"] = if (input.milestone) 1 else 0
        conditions["userRequest"] = if (input.userRequest) 1 else 0
        conditions["event"] = eventPoints

        val score = roiPoints + shadowPoints + cadencePoints + repeatPoints + eventPoints
        val threshold = input.threshold
        val hit = score >= threshold
        val used = input.used
        val soft = input.softTokens
        if (hit && used != null && soft != null && used < soft && !input.userRequest && !input.milestone) {
            val allReasons = ArrayList<String>()
            allReasons.add("水位 ${kText(used)} 低于整理线 ${kText(soft)}：条件只记录，不提示")
            allReasons.addAll(reasons)
            return RotationAssessment(
                score = score,
                threshold = threshold,
                hit = false,
                muted = true,
                reasons = allReasons,
                conditions = conditions
            )
        }
        return RotationAssessment(
            score = score,
            threshold = threshold,
            hit = hit,
            muted = false,
            reasons = reasons,
            conditions = conditions
        )
    }

    /**
     * 一次请求的评估与节流：水位低于整理线不评估；同压缩次数 60 秒内不重评；
     * 命中且本压缩周期未提示过时返回提示，未命中时复位提示标记。
     */
    fun assessForRequest(
        state: RotationState,
        used: Int?,
        window: Int,
        softTokens: Int,
        signals: RotationSignals,
        now: Long,
        compactionCount: Int
    ): RotationDecision {
        // 先结算上一次压缩的收益：即使本次水位还不到整理线，也要用当前读数完成校准。
        val settled = settlePending(state, used)
        if (window <= 0 || used == null || used <= 0 || used < softTokens) {
            return RotationDecision(settled, null)
        }
        val countChanged = settled.lastCheckCount != compactionCount
        if (!countChanged && settled.lastCheckAt > 0 && now - settled.lastCheckAt < CHECK_GAP_MS) {
            return RotationDecision(settled, null)
        }
        val result = judge(
            RotationInput(
                windowTokens = window,
                used = used,
                softTokens = softTokens,
                roi = settled.roi,
                roiHistory = settled.roiHistory,
                lowRoiStreak = settled.lowRoiStreak,
                cumulativeShadowedTokens = settled.shadowedTotal,
                shadowedHistory = settled.shadowedHistory,
                repeatErrors = signals.repeatErrors,
                repeatFiles = signals.repeatFiles,
                repeatCalls = signals.repeatCalls,
                milestone = signals.milestone,
                userRequest = signals.userRequest
            )
        )
        var next = settled.copy(
            lastCheckAt = now,
            lastCheckCount = compactionCount,
            lastHit = result.hit,
            lastMuted = result.muted,
            lastScore = result.score,
            lastThreshold = result.threshold,
            lastReasons = result.reasons
        )
        var prompt: String? = null
        if (result.hit) {
            if (!settled.notified) {
                prompt = rotationPromptText(result)
                next = next.copy(notified = true)
            }
        } else {
            next = next.copy(notified = false)
        }
        return RotationDecision(next, prompt)
    }

    /** 命中提示：写明分数、理由与办理清空的入口。 */
    fun rotationPromptText(assessment: RotationAssessment): String {
        val reasons = assessment.reasons.filter { it.isNotBlank() }.joinToString("；")
        val detail = if (reasons.isNotEmpty()) "：$reasons。" else "。"
        return "清空评估命中（${assessment.score}/${assessment.threshold}）$detail" +
            "应在当前工作处设断点，尽快办理清空：把关键结论、下一步与必须遵守的约束写进回复，" +
            "然后请用户发送 /clear；收到授权后调用 context_clear 完成清空。"
    }

    /**
     * 压缩成功后的状态更新：累计遮蔽、记录待校准水位与遮蔽量，并复位提示标记。
     *
     * 收益不在压缩返回瞬间结算：此时读到的上下文可能还是压缩前的中间读数；
     * 改由下一请求按 [settlePending] 结算。取不到压缩前水位时只累计遮蔽，不记收益。
     */
    fun updateAfterCompaction(state: RotationState, shadowedTokens: Int, beforeUsed: Int?): RotationState {
        val shadow = shadowedTokens.coerceAtLeast(0)
        val shadowHist = (state.shadowedHistory + shadow).takeLast(4)
        val pending = beforeUsed != null && beforeUsed > 0
        return state.copy(
            shadowedTotal = state.shadowedTotal + shadow,
            shadowedHistory = shadowHist,
            pendingBefore = if (pending) beforeUsed else null,
            pendingShadowed = if (pending) shadow else 0,
            pendingRetries = 0,
            notified = false
        )
    }

    /**
     * 结算待校准的压缩收益；读数未刷新（未下降或降幅不足遮蔽量一半）时重试，
     * 超过 [SETTLE_RETRIES] 次按最后读数结算（收益可为负），读数不可用时只丢弃待校准、不追加假数。
     */
    fun settlePending(state: RotationState, used: Int?): RotationState {
        val before = state.pendingBefore ?: return state
        val clearPending = state.copy(pendingBefore = null, pendingShadowed = 0, pendingRetries = 0)
        if (used == null || used <= 0) return clearPending
        val shadowed = state.pendingShadowed
        val stale = used >= before || (shadowed > 0 && before - used < shadowed / 2)
        if (stale) {
            val retries = state.pendingRetries + 1
            if (retries <= SETTLE_RETRIES) {
                return state.copy(pendingRetries = retries)
            }
            // 兜底结算：以最后读数结算，收益可能为负，但继续记账，避免低收益永不触发
        }
        val roi = (before - used).toDouble() / before
        val roiHist = (state.roiHistory + roi).takeLast(3)
        var streak = 0
        for (i in roiHist.indices.reversed()) {
            if (roiHist[i] < ROI_FLOOR) streak++ else break
        }
        return clearPending.copy(
            roi = roi,
            roiHistory = roiHist,
            lowRoiStreak = streak
        )
    }

    /**
     * 从消息中收集信号：真实用户消息、里程碑、工具失败与重复调用/读文件。
     *
     * 与 `dsh-handover 1.4.0` 同口径：错误键取全文（超长时保留首尾），避免长路径错误的后半段被截掉后
     * 把不同失败合成同一错误；同一助手步骤里并行读同一文件、或以相同参数重复调用同一工具，只计一次。
     */
    fun collectSignals(messages: List<ChatMessage>): RotationSignals {
        var userRequest = false
        var milestone = false
        val errCount = HashMap<String, Int>()
        val fileSteps = HashMap<String, MutableSet<Int>>()
        val callSteps = HashMap<String, MutableSet<Int>>()
        messages.forEachIndexed { step, m ->
            if (m.role == "user" && !m.programmatic) {
                val text = m.content.trim()
                if (text.isNotEmpty()) {
                    if (USER_REQUEST_RE.matches(text)) userRequest = true
                    if (MILESTONE_RE.containsMatchIn(text)) milestone = true
                }
            } else if (m.role == "tool" && m.toolOk == false) {
                val raw = m.content
                val keyText = if (raw.length > 800) raw.take(400) + "|" + raw.takeLast(400) else raw
                val key = keyText.replace(Regex("\\s+"), " ").trim()
                if (key.isNotEmpty()) errCount[key] = (errCount[key] ?: 0) + 1
            } else if (m.role == "assistant") {
                for (call in m.toolCalls) {
                    val argsText = call.arguments
                    val args = try {
                        JSONObject(argsText)
                    } catch (e: Exception) {
                        null
                    }
                    val canonical = args?.toString() ?: argsText.trim()
                    val callKey = call.name + " " + canonical
                    callSteps.getOrPut(callKey) { mutableSetOf() }.add(step)
                    if (READ_TOOL_RE.matches(call.name) && args != null) {
                        for (key in PATH_KEYS) {
                            val path = args.optString(key, "").trim()
                            if (path.isNotEmpty()) {
                                fileSteps.getOrPut(path) { mutableSetOf() }.add(step)
                            }
                        }
                    }
                }
            }
        }
        return RotationSignals(
            repeatErrors = errCount.values.maxOrNull() ?: 0,
            repeatFiles = fileSteps.values.maxOfOrNull { it.size } ?: 0,
            repeatCalls = callSteps.values.maxOfOrNull { it.size } ?: 0,
            milestone = milestone,
            userRequest = userRequest
        )
    }

    private fun pctText(value: Double): String {
        if (!value.isFinite()) return "未核"
        val n = Math.round(value * 1000.0) / 10.0
        return if (n == Math.floor(n)) n.toInt().toString() + "%" else n.toString() + "%"
    }

    private fun kText(value: Int): String = Math.round(value / 1000.0).toString() + "K"
}
