package com.zmf.agent.capability.context

import android.content.Context
import com.zmf.agent.core.log.FileLog
import com.zmf.agent.core.model.ChatMessage
import kotlin.math.round
import com.zmf.agent.infra.llm.ProviderCatalog

/**
 * 上下文压缩策略（摘要式滚动压缩）。
 *
 * 语义：命中闸门时，把「最早的若干轮」交给模型生成摘要，并与上一条摘要融合成新摘要（滚动），
 * 旧消息**不删除**（界面仍完整显示），仅不再进入请求；最近 [fallbackKeepRounds] 轮始终发送原文。
 * 只影响「发给模型的请求视图」，界面渲染 / 回滚 / 重新生成用的仍是全量消息。
 */
data class ContextPolicy(
    /** 总开关：关掉就完全不摘要、不裁轮，全量历史照发。 */
    val enabled: Boolean = true,
    /**
     * 闸门①：估算 tokens / 上下文窗口达到这个比例就摘要（0.1..0.95）。
     *
     * 默认 0.4：DeepSeek 是 1M 窗口，0.4 约等于 419k tokens 才摘要，
     * 太早摘要会多消耗一次模型请求，太晚又接近上限，40% 是留足余量的水位线。
     */
    val triggerRatio: Float = DEFAULT_TRIGGER_RATIO,
    /** 闸门②开关：关掉就只按比例触发（长对话里对「条数」不敏感时用）。 */
    val triggerByCount: Boolean = true,
    /** 闸门②：自上次摘要后新增的 user 消息数达到这个数就摘要（1..20）。 */
    val triggerCount: Int = DEFAULT_TRIGGER_COUNT,
    /** 保留轮数的下限（2..20）：预算再小也至少保留该轮数的原文；摘要失败时的兜底窗口与此相同。 */
    val fallbackKeepRounds: Int = DEFAULT_KEEP_ROUNDS,
    /**
     * 逐字保留近期历史的预算比例（作用于窗口减去输出预留下的可用量）。
     *
     * 默认 0.16：它才是「留多少原文」的主口径，轮数只是下限。
     * 取值 0.05..0.4，越界在 [ContextStore.normalize] 里夹住。
     */
    val retainRatio: Float = DEFAULT_RETAIN_RATIO,
    /**
     * 逐字保留的绝对 token 预算；> 0 时优先于 [retainRatio]。
     *
     * 为什么保留两种配置：比例随窗口变化，更换小模型时无需修改设置；绝对 token 值与阈值同样直观，
     * 用户需要固定保留 20k tokens 时无需换算比例。
     */
    val retainTokens: Int = 0,
    /**
     * 摘要用哪个模型。
     *
     * 空串 = 跟随当前对话模型（同时复用当前请求通道）；非空时编码成 `providerId|model`，
     * 摘要请求按该提供商的 Key / 端点发；旧版本落盘的裸模型名按当前 provider 解释。
     */
    val summaryModel: String = "",
    /**
     * 由模型自主压缩（自动式），对应「启用压缩」下方那个子开关。
     *
     * 打开后机械式闸门（触发比例／条数阈值／步边界强制线）整体失效，改由助手按水位提示
     * 自行调用 `context_compact`（压缩）或走授权清空（换任）；上面那些配置项一起置灰但**值保留**，
     * 关掉子开关即恢复原样。清空授权语义（只由用户发 `/clear` 发起、回合末执行）不随本开关变化。
     *
     * 与 [enabled] 的关系：父开关关着时子开关恒为关（见 [mechanicalGates]），
     * 但**不覆写**本字段——那是用户的记忆值，父开关重新打开后要原样恢复。
     */
    val agentDriven: Boolean = false
) {

    /**
     * 机械式闸门是否生效：总开关打开，且没有切到「由模型自主压缩」。
     *
     * 界面置灰、闸门判定、开局额度三处共用这一条，避免三处各判一次而走偏。
     * 注意它不等于 [enabled]：父开关关掉时机械式同样不生效（原本就是全量发送）。
     */
    val mechanicalGates: Boolean get() = enabled && !agentDriven

    /**
     * 设置页 / 侧边栏显示的一行说明，例如「0.4 窗口 · 16 条 · 留 8 轮 / 16%」。
     *
     * 设置页能修改的每一项（触发比例 / 条数 / 保留轮数 / 保留预算）都需在该行体现，
     * 用户修改后即可确认所调整的档位。
     */
    val summary: String
        get() {
            if (!enabled) return "关闭"
            // 自动式下比例／条数那些参数都不生效，只写这一句：日志里要能一眼看出走的是哪套实现
            if (agentDriven) return "由模型自主"
            // 只留两位小数：0.4f 直接 toString 可能变成 0.40000001
            val ratioText = (round(triggerRatio * 100f).toInt() / 100f).toString()
            val countText = if (triggerByCount) " · " + triggerCount + " 条" else ""
            // 绝对预算优先显示 token，否则显示百分比：和逐字保留的实际口径一致
            val retainText = if (retainTokens > 0) {
                retainTokens.toString() + " tok"
            } else {
                round(retainRatio * 100f).toInt().toString() + "%"
            }
            return ratioText + " 窗口" + countText + " · 留 " + fallbackKeepRounds + " 轮 / " + retainText
        }

    companion object {
        /** 40% 窗口（1M 窗口 ≈ 419k tokens）才触发摘要，参数可在设置页改。 */
        const val DEFAULT_TRIGGER_RATIO = 0.4f
        const val DEFAULT_TRIGGER_COUNT = 16
        const val DEFAULT_KEEP_ROUNDS = 8

        /** 逐字保留的默认比例：0.16，约占可动窗口的六分之一。 */
        const val DEFAULT_RETAIN_RATIO = 0.16f

        /** 合法范围：读盘、落盘、设置页三处共用，越界一律夹住。 */
        const val MIN_RATIO = 0.1f
        const val MAX_RATIO = 0.95f
        const val MIN_RETAIN_RATIO = 0.05f
        const val MAX_RETAIN_RATIO = 0.4f
        const val MIN_TRIGGER_COUNT = 1
        const val MAX_TRIGGER_COUNT = 20
        const val MIN_KEEP_ROUNDS = 2
        const val MAX_KEEP_ROUNDS = 20
    }
}

/**
 * 上下文快照：界面上「现在塞给模型多少」的唯一口径。
 *
 * 全部为粗略估算（复用 [ContextCompactor.estimate]），并非服务端真实 usage；仅用于显示水位与判断闸门。
 */
data class ContextSnapshot(
    val estimatedTokens: Int = 0,
    val window: Int = 0,
    /** estimatedTokens / window，0f = 空对话。 */
    val ratio: Float = 0f,
    /** 不再按原文发送的消息条数（已摘要覆盖的 + 兜底裁掉的）。 */
    val coveredMessages: Int = 0,
    val totalMessages: Int = 0,
    val hasSummary: Boolean = false,
    val lastSummaryAt: Long = 0L
)

/**
 * 策略落盘（和权限档、思考档同一个 prefs 文件）。
 *
 * 旧版的 mode / keep_rounds / token_budget 三个键语义已废弃，此处既不读也不写；
 * enabled 复用同名键（含义由「裁轮」调整为「摘要」，默认值仍为 true），其余改用新键名，
 * 旧用户升级后直接采用新默认值，不受旧值影响。
 */
object ContextStore {

    private const val PREFS_NAME = "app_prefs"
    private const val KEY_ENABLED = "context_compact_enabled"
    // 下面三个键就是设置页「可改的三项」：触发比例 / 条数阈值 / 保留轮数，读写都覆盖
    private const val KEY_RATIO = "context_trigger_ratio"
    private const val KEY_COUNT = "context_trigger_count"
    private const val KEY_KEEP_ROUNDS = "context_fallback_keep_rounds"
    private const val KEY_BY_COUNT = "context_trigger_by_count"
    private const val KEY_SUMMARY_MODEL = "context_summary_model"

    // 逐字保留预算：比例与绝对 token 各一个键。旧版本无这两个键，读取时使用默认值（16% / 0），向后兼容。
    private const val KEY_RETAIN_RATIO = "context_retain_ratio"
    private const val KEY_RETAIN_TOKENS = "context_retain_tokens"

    /**
     * 子开关「由模型自主压缩」。旧用户没有这个键：按 false 读入（机械式），升级后行为不变。
     *
     * 单独一个键而不是并进 KEY_ENABLED：父开关关闭时子开关显示为关，但用户选过的状态要留住，
     * 两个语义必须分开存。
     */
    private const val KEY_AGENT_DRIVEN = "context_agent_driven"

    /**
     * 策略 → 键值对：落盘与单测共用。
     *
     * 抽出来是为了让「存取往返」可以脱离 Android 测：`prefs` 只是这份映射的载体，
     * 键名与类型一变，写在这里的只有一处。
     */
    internal fun encode(policy: ContextPolicy): Map<String, Any> = linkedMapOf(
        KEY_ENABLED to policy.enabled,
        KEY_RATIO to policy.triggerRatio,
        KEY_BY_COUNT to policy.triggerByCount,
        KEY_COUNT to policy.triggerCount,
        KEY_KEEP_ROUNDS to policy.fallbackKeepRounds,
        KEY_RETAIN_RATIO to policy.retainRatio,
        KEY_RETAIN_TOKENS to policy.retainTokens,
        KEY_SUMMARY_MODEL to policy.summaryModel,
        KEY_AGENT_DRIVEN to policy.agentDriven
    )

    /**
     * 键值对 → 策略：缺键一律取 [defaults] 里的默认值（旧用户没有 `context_agent_driven` 就是这一条），
     * 读完立刻归一化。
     *
     * @param read 取一个键；第二个参数是该键的默认值，调用方按默认值的类型决定用哪种读取方法
     */
    internal fun decode(read: (String, Any) -> Any?): ContextPolicy = normalize(
        ContextPolicy(
            enabled = read(KEY_ENABLED, defaults.enabled) as? Boolean ?: defaults.enabled,
            triggerRatio = read(KEY_RATIO, defaults.triggerRatio) as? Float ?: defaults.triggerRatio,
            triggerByCount = read(KEY_BY_COUNT, defaults.triggerByCount) as? Boolean
                ?: defaults.triggerByCount,
            triggerCount = read(KEY_COUNT, defaults.triggerCount) as? Int ?: defaults.triggerCount,
            fallbackKeepRounds = read(KEY_KEEP_ROUNDS, defaults.fallbackKeepRounds) as? Int
                ?: defaults.fallbackKeepRounds,
            retainRatio = read(KEY_RETAIN_RATIO, defaults.retainRatio) as? Float
                ?: defaults.retainRatio,
            retainTokens = read(KEY_RETAIN_TOKENS, defaults.retainTokens) as? Int
                ?: defaults.retainTokens,
            summaryModel = read(KEY_SUMMARY_MODEL, defaults.summaryModel) as? String
                ?: defaults.summaryModel,
            agentDriven = read(KEY_AGENT_DRIVEN, defaults.agentDriven) as? Boolean
                ?: defaults.agentDriven
        )
    )

    /** 默认策略：缺键时的取值来源，也是设置页「恢复默认」与测试的参照。 */
    private val defaults = ContextPolicy()

    /** 从 prefs 读策略并归一化；越界的保留预算会回落并记一条告警。 */
    fun load(context: Context): ContextPolicy {
        val p = prefs(context)
        val policy = decode { key, def ->
            when (def) {
                is Boolean -> p.getBoolean(key, def)
                is Int -> p.getInt(key, def)
                is Float -> p.getFloat(key, def)
                is String -> p.getString(key, def) ?: def
                else -> def
            }
        }
        warnIfRetainClamped(policy)
        return policy
    }

    /** 归一化后写入 prefs：越界值在这一步被夹住，写盘后由调用方负责刷新界面。 */
    fun save(context: Context, policy: ContextPolicy) {
        val p = normalize(policy)
        val editor = prefs(context).edit()
        for ((key, value) in encode(p)) {
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Float -> editor.putFloat(key, value)
                is String -> editor.putString(key, value)
            }
        }
        editor.apply()
        warnIfRetainClamped(p)
    }

    /** 将越界值限制在合法范围：即使传入 0 或 200，也不会使闸门变为「永不触发」或「每句都触发」。 */
    fun normalize(policy: ContextPolicy): ContextPolicy = policy.copy(
        triggerRatio = policy.triggerRatio.coerceIn(ContextPolicy.MIN_RATIO, ContextPolicy.MAX_RATIO),
        triggerCount = policy.triggerCount.coerceIn(
            ContextPolicy.MIN_TRIGGER_COUNT,
            ContextPolicy.MAX_TRIGGER_COUNT
        ),
        fallbackKeepRounds = policy.fallbackKeepRounds.coerceIn(
            ContextPolicy.MIN_KEEP_ROUNDS,
            ContextPolicy.MAX_KEEP_ROUNDS
        ),
        retainRatio = policy.retainRatio.coerceIn(
            ContextPolicy.MIN_RETAIN_RATIO,
            ContextPolicy.MAX_RETAIN_RATIO
        ),
        // 负数 token 预算无意义：按 0 处理（表示改用比例）
        retainTokens = policy.retainTokens.coerceAtLeast(0)
    )

    /** 未校正的保留预算（token）：绝对值为优先，否则按 (W − 输出预留) × 比例。 */
    private fun rawRetainBudget(policy: ContextPolicy, windowTokens: Int, outputReserveTokens: Int): Int {
        val usable = (windowTokens - outputReserveTokens.coerceAtLeast(0)).coerceAtLeast(0)
        return if (policy.retainTokens > 0) policy.retainTokens else (usable * policy.retainRatio).toInt()
    }

    /**
     * 逐字保留预算（token），已按触发阈值校正。
     *
     * 规则是「保留预算必须小于触发阈值」，否则永远压不动。
     * 这里选择回落并告警，避免 App 因此无法启动：越界时按阈值的 80% 计算。
     *
     * @param outputReserveTokens 请求输出预留；对话请求不设 max_tokens，所以默认 0。
     */
    fun retainBudgetTokens(
        policy: ContextPolicy,
        windowTokens: Int = ProviderCatalog.DEFAULT_CONTEXT_WINDOW,
        outputReserveTokens: Int = 0
    ): Int {
        val window = windowTokens.coerceAtLeast(0)
        if (window <= 0) return 0
        val raw = rawRetainBudget(policy, window, outputReserveTokens).coerceAtLeast(0)
        val threshold = (window * policy.triggerRatio).toInt()
        if (threshold <= 0) return 0
        return if (raw >= threshold) (threshold * 0.8f).toInt().coerceAtLeast(1) else raw
    }

    /** 现在的保留预算是否因为「不小于触发阈值」被回落了（日志与设置页提示用）。 */
    fun retainClamped(
        policy: ContextPolicy,
        windowTokens: Int = ProviderCatalog.DEFAULT_CONTEXT_WINDOW
    ): Boolean {
        val window = windowTokens.coerceAtLeast(1)
        val threshold = (window * policy.triggerRatio).toInt()
        if (threshold <= 0) return false
        return rawRetainBudget(policy, window, 0) >= threshold
    }

    /**
     * 保留预算越界时记一条告警。
     *
     * 只在读盘 / 存盘时判断一次：这两个时点没有「当前模型」的上下文可读，按兜底窗口告警；
     * 只写日志，实际压缩阈值按当前模型窗口计算（见 [retainBudgetTokens]）。
     * 若在每次请求中判断，将产生大量重复日志。
     */
    private fun warnIfRetainClamped(policy: ContextPolicy) {
        if (!retainClamped(policy)) return
        val window = ProviderCatalog.DEFAULT_CONTEXT_WINDOW
        val threshold = (window * policy.triggerRatio).toInt()
        FileLog.log(
            "context",
            "保留预算 " + rawRetainBudget(policy, window, 0) + " 不小于触发阈值 " + threshold +
                "，已按阈值的 80% 回落为 " + retainBudgetTokens(policy, window)
        )
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}

/**
 * 摘要注入请求时的 system 消息文本。
 *
 * 放成同一个函数：AgentLoop（真发请求）和 ChatViewModel（算 tokens）口径必须一致，
 * 否则水位估算和实际请求会对不上。抬头写清楚「不是用户新发言」，避免模型把摘要当成新指令。
 */
fun contextSummarySystemText(summary: String): String =
    "以下是本次会话更早对话的摘要（由你此前生成，不是用户的新发言，供你续接任务用）：\n" + summary

/**
 * 分界校验：`saved` 是「已覆盖条数」，不是数组下标。
 *
 * 合法域是 `[0, total]`，其中 `== total` 表示**覆盖全部**——`/clear` 写的就是这个值。
 * 旧实现写成 `saved >= messages.size → 0`，于是「覆盖全部」永远判为不在允许范围；`handoverAt` 那个特判
 * 就是为绕开它而加的，现在一并删掉。
 *
 * 必须先短路再判角色：`saved == total` 时根本不存在 `messages[saved]`，先取下标就必然越界。
 * `saved < total` 时才要求分界落在整轮开头（user 消息），否则宁可退回全量也不把一轮切成半截。
 */
fun validSummaryUpTo(total: Int, saved: Int, roleAt: (Int) -> String?): Int {
    if (saved <= 0 || saved > total) return 0
    if (saved == total) return saved
    return if (roleAt(saved) == "user") saved else 0
}

/** 完整正文场景的便捷重载：列表长度即总量，角色直接从列表取。 */
fun validSummaryUpTo(messages: List<ChatMessage>, saved: Int): Int =
    validSummaryUpTo(messages.size, saved) { messages.getOrNull(it)?.role }

/**
 * 请求视图的工具配对清洗：丢弃空 assistant 占位、孤立的 tool 消息，以及「有 tool_calls 但结果不完整」的整组。
 *
 * 主请求视图（AgentLoop 的 sanitized）与摘要前缀共用这一份实现。两处若各写一遍，判断一旦分叉，
 * 摘要请求就会重放主请求早已丢弃的半组工具调用，被服务端以 HTTP 400
 * 「assistant message with 'tool_calls' must be followed by tool messages」拒绝。
 */
fun List<ChatMessage>.sanitizeToolPairing(): List<ChatMessage> {
    val out = ArrayList<ChatMessage>(size)
    var i = 0
    while (i < size) {
        val m = this[i]
        when {
            m.role == "tool" -> i++
            m.role == "assistant" && m.content.isBlank() && m.toolCalls.isEmpty() -> i++
            m.role == "assistant" && m.toolCalls.isNotEmpty() -> {
                var j = i + 1
                val results = ArrayList<ChatMessage>()
                while (j < size && this[j].role == "tool") {
                    results.add(this[j])
                    j++
                }
                val got = results.mapNotNull { it.toolCallId }.toSet()
                // 整组保留或整组丢弃：拆开 assistant(tool_calls) 与它的 tool 结果必然触发 400
                if (m.toolCalls.all { it.id in got }) {
                    out.add(m)
                    out.addAll(results)
                }
                i = j
            }
            else -> {
                out.add(m)
                i++
            }
        }
    }
    return out
}

/**
 * 请求视图的「兜底裁轮」。
 *
 * 正常路径的请求视图是「摘要 + summaryUpTo 之后的原文」（见 AgentLoop）；
 * 摘要失败 / 超时 / 被关掉时才用这里的裁轮兜底：只发最近 [ContextPolicy.fallbackKeepRounds] 轮原文。
 * 删除粒度是「整轮」：一条 user 加它之后到下一个 user 之前的全部内容，
 * 所以 assistant(tool_calls) 与其 tool 结果始终一并保留，不会产生孤立的 tool 消息并触发 400。
 */
object ContextCompactor {

    /** 兜底裁轮的结果：留下的消息、被裁掉的轮数、按 [estimate] 估算的 tokens。 */
    data class Outcome(
        val messages: List<ChatMessage>,
        val droppedRounds: Int,
        val estimatedTokens: Int
    )

    /** 按 [ContextPolicy.fallbackKeepRounds] 裁到最近几轮；压缩关掉或无需裁剪时原样返回。 */
    fun compact(history: List<ChatMessage>, policy: ContextPolicy): Outcome {
        if (!policy.enabled || history.isEmpty()) {
            return Outcome(history, 0, estimate(history))
        }
        val start = tailStartIndex(history, policy.fallbackKeepRounds)
        if (start <= 0) return Outcome(history, 0, estimate(history))

        val kept = ArrayList<ChatMessage>(history.size - start)
        for (i in start until history.size) kept.add(history[i])
        return Outcome(kept, roundCount(history, start), estimate(kept))
    }

    /**
     * 保留最近 [keepRounds] 轮原文时，请求视图该从哪个下标开始（0 = 一条都不裁）。
     *
     * 从后往前数 user 消息，第 keepRounds 个 user 就是保留区的第一轮开头，
     * 所以分界永远落在 user 边界上，绝不会把一轮切成两半（摘要分界也复用它）。
     */
    fun tailStartIndex(history: List<ChatMessage>, keepRounds: Int): Int {
        if (history.isEmpty()) return 0
        val keep = keepRounds.coerceAtLeast(1)
        var seen = 0
        for (i in history.indices.reversed()) {
            if (history[i].role == "user") {
                seen++
                if (seen >= keep) return i
            }
        }
        return 0
    }

    /**
     * 按 token 预算算保留区的起点（0 = 一条都不裁）。
     *
     * 从最后一条向前累加估算 token，超出预算即停止；再向前对齐到整轮开头，
     * 避免将一轮拆分为两半（tool 结果会成为孤立消息，接口直接报错）。
     * 起点永远落在 user 边界上，和 [tailStartIndex] 同一套边界规则。
     */
    fun tailStartByBudget(history: List<ChatMessage>, budgetTokens: Int): Int {
        if (history.isEmpty()) return 0
        if (budgetTokens <= 0) return 0
        var used = 0
        var start = history.size
        for (i in history.indices.reversed()) {
            val cost = estimate(history[i])
            // 至少保留最后一条：预算再小也不得裁掉「刚发出的提问」
            if (start < history.size && used + cost > budgetTokens) break
            used += cost
            start = i
        }
        while (start > 0 && history[start].role != "user") start--
        return start
    }

    /**
     * 摘要分界 = 「逐字保留」的起点：token 预算与轮数下限取更靠前的那个。
     *
     * 为什么两个条件都要：预算才是成本闸门，
     * 轮数是用户可理解的下限（保留 N 轮）；取更靠前的起点，等于「按预算保留，但不低于 N 轮」。
     */
    fun retainStart(
        history: List<ChatMessage>,
        policy: ContextPolicy,
        windowTokens: Int = ProviderCatalog.DEFAULT_CONTEXT_WINDOW,
        outputReserveTokens: Int = 0
    ): Int {
        if (history.isEmpty()) return 0
        val byRounds = tailStartIndex(history, policy.fallbackKeepRounds)
        val budget = ContextStore.retainBudgetTokens(policy, windowTokens, outputReserveTokens)
        val byBudget = tailStartByBudget(history, budget)
        return minOf(byRounds, byBudget)
    }

    /**
     * 摘要区间的末端安全对齐：区间 [start, end) 若停在未闭合的工具组上，按整轮前移到轮首。
     *
     * 触发条件（任一）：末条是带 `tool_calls` 的 assistant（结果落在区间之外）；
     * 末条是 tool，但其前置工具组的结果条数或 `tool_call_id` 不完整。
     * 这类历史来自回合被中断、插话落在工具结果之前或工具组只回来一部分。
     *
     * 返回的新末端必然是 user 边界（区间内找不到 user 时返回 [start]，表示本次没有可摘要的部分）。
     * 只移动区间末端，不拆分 `assistant(tool_calls)+tool` 的配对。
     */
    fun summaryEndAligned(history: List<ChatMessage>, start: Int, end: Int): Int {
        var e = end.coerceIn(start.coerceAtLeast(0), history.size)
        while (e > start) {
            if (!endsWithOpenToolGroup(history, e)) break
            val roundStart = (e - 1 downTo start).firstOrNull { history[it].role == "user" } ?: return start
            if (roundStart <= start) return start
            e = roundStart
        }
        return e
    }

    /** 区间末尾是否停在「未闭合的工具组」上：末条为 assistant(tool_calls)，或 tool 结果无法配平前置调用。 */
    private fun endsWithOpenToolGroup(history: List<ChatMessage>, end: Int): Boolean {
        val last = history[end - 1]
        if (last.role == "assistant") return last.toolCalls.isNotEmpty()
        if (last.role != "tool") return false
        val got = HashSet<String>()
        var k = end - 1
        while (k >= 0 && history[k].role == "tool") {
            history[k].toolCallId?.let { got.add(it) }
            k--
        }
        if (k < 0) return true
        val owner = history[k]
        if (owner.role != "assistant" || owner.toolCalls.isEmpty()) return true
        return !owner.toolCalls.all { it.id in got }
    }

    /** 前缀 [0, start) 里有几轮：按 user 数算，开头没有 user 的脏数据按一轮算。 */
    private fun roundCount(history: List<ChatMessage>, start: Int): Int {
        var count = 0
        for (i in 0 until start) if (history[i].role == "user") count++
        return if (count == 0) 1 else count
    }

    /** 整段历史的估算 tokens：逐条累加，用于水位判断，不要求精确。 */
    fun estimate(messages: List<ChatMessage>): Int = messages.sumOf { estimate(it) }

    /** 单条消息的估算 tokens：固定开销 + 正文 + 推理 + 工具名与参数。 */
    fun estimate(message: ChatMessage): Int {
        var tokens = 8 // 每条消息的固定开销（role 等）
        tokens += estimateText(message.content)
        message.reasoningContent?.let { tokens += estimateText(it) }
        for (call in message.toolCalls) {
            tokens += estimateText(call.name) + estimateText(call.arguments)
        }
        return tokens
    }

    /**
     * 粗估：中文/全角约 1 字 1 token，英文数字约 4 字 1 token。
     *
     * 公开出来是给「上下文三段估算」用的：系统提示词与工具表不是 ChatMessage，
     * 也得用同一套口径量，否则三段加起来和水位对不上。
     */
    fun estimateText(text: String): Int {
        if (text.isEmpty()) return 0
        var wide = 0
        var narrow = 0
        for (ch in text) {
            val code = ch.code
            if (code in 0x2E80..0x9FFF || code in 0xF900..0xFAFF || code in 0xFF00..0xFFEF) wide++
            else narrow++
        }
        return wide + narrow / 4
    }
}

