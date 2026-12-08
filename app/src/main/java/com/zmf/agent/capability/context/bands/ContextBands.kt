package com.zmf.agent.capability.context.bands

/**
 * 上下文水位所在的档位。
 *
 * 三线取代原来的单线 0.4：低水位什么都不做，整理线只提示、建议线加重提示、强制线由闸门自己压。
 * 「该整理」与「必须压」不再被压成同一个动作。
 */
enum class ContextTier {
    /** 低水位：不提示、不压缩。 */
    NONE,

    /** 整理线（默认 0.35）：注入「可择机压缩」，压缩仍由助手决定。 */
    SOFT,

    /** 建议线（默认 0.50）：语气加重，仍由助手决定。 */
    ADVISE,

    /** 强制线（默认 0.65）：闸门自行压缩，不等助手。 */
    HARD
}

/**
 * 三线判定：按窗口比例分档，纯函数，无状态、无 I/O。
 *
 * 分档只做一件事——把「整份请求估算 ÷ 上下文窗口」映射成 [ContextTier]。
 * 闸门、提示注入、计数上限都在调用方，本类不持有会话状态，因此可以对每个边界值直接断言。
 *
 * 为什么比例是常量而不读 `ContextPolicy.triggerRatio`：0.4 那条线是「留多少原文」与
 * 「何时兜底」的口径，三线是「何时提示、何时强制」的口径，两者取值可以不同。
 * 三条线固定为窗口比例，不随保留预算变化；用户的调整入口留在上下文配置页。
 */
data class ContextBands(
    val softRatio: Float = DEFAULT_SOFT_RATIO,
    val adviseRatio: Float = DEFAULT_ADVISE_RATIO,
    val hardRatio: Float = DEFAULT_HARD_RATIO
) {

    /**
     * 按水位比例分档。边界值归上档：0.35 算整理线、0.50 算建议线、0.65 算强制线。
     *
     * 水位未知（窗口 ≤ 0、估算 ≤ 0）与无法识别的值（NaN）一律返回 [ContextTier.NONE]：
     * 判不出来时什么都不做，比按「强制线」误压一次安全。
     */
    fun tierOf(ratio: Float): ContextTier {
        if (ratio.isNaN() || ratio <= 0f) return ContextTier.NONE
        return when {
            ratio >= hardRatio -> ContextTier.HARD
            ratio >= adviseRatio -> ContextTier.ADVISE
            ratio >= softRatio -> ContextTier.SOFT
            else -> ContextTier.NONE
        }
    }

    /** 按原始 token 数分档：调用方手里已有估算与窗口时不必自己先除一遍。 */
    fun tierOf(tokens: Int, window: Int): ContextTier {
        if (window <= 0 || tokens <= 0) return ContextTier.NONE
        return tierOf(tokens.toFloat() / window.toFloat())
    }

    /** 该档位是否需要压缩（只有强制线由闸门自己压）。 */
    fun forcesCompaction(tier: ContextTier): Boolean = tier == ContextTier.HARD

    /** 该档位是否需要给助手提示（整理线与建议线各提示一次，强制线由闸门接管）。 */
    fun prompts(tier: ContextTier): Boolean = tier == ContextTier.SOFT || tier == ContextTier.ADVISE

    companion object {
        /** 整理线：只提示，不压缩。 */
        const val DEFAULT_SOFT_RATIO = 0.35f

        /** 建议线：提示语气加重。 */
        const val DEFAULT_ADVISE_RATIO = 0.50f

        /** 强制线：闸门自行压缩。 */
        const val DEFAULT_HARD_RATIO = 0.65f

        /**
         * 助手可发起压缩的次数上限：达到该次数后关闭助手入口与提示，只保留强制线。
         *
         * 为什么要关：助手在高压水位下反复「压一点、再压一点」，每压一次都要一次摘要请求，
         * 收益却越来越低；到顶后只留闸门这一条路径，逼助手把当前工作收尾。
         */
        const val MAX_ASSISTANT_COMPACTIONS = 4

        /**
         * 压缩总次数上限：达到该次数后不再压缩，转清空流程。
         *
         * 为什么不是无限压：摘要本身也占上下文，压到后来「摘要 + 保留尾部」已经贴住窗口，
         * 再压也压不动，此时唯一有效动作是清空。
         */
        const val MAX_COMPACTIONS = 6

        /** 默认三条线。 */
        val DEFAULT = ContextBands()

        /** 助手还能不能主动调用压缩（计数未达 [MAX_ASSISTANT_COMPACTIONS]）。 */
        fun assistantEntryOpen(compactionCount: Int): Boolean =
            compactionCount < MAX_ASSISTANT_COMPACTIONS

        /** 还能不能压缩（计数未达 [MAX_COMPACTIONS]）；到顶后任何路径都不再压。 */
        fun compactionAllowed(compactionCount: Int): Boolean =
            compactionCount < MAX_COMPACTIONS
    }
}

/**
 * 闸门在某一刻的结论：注入哪段提示、是否当场压缩、提示去重键写哪一档。
 *
 * 纯数据：由 [ContextBands.plan] 算，闸门只负责执行（写字段、发摘要请求、记事件）。
 * 这样「到线该做什么」可以脱离 Android 与磁盘单测，不会因为一个字段写错而变成「悄悄不压了」。
 */
data class GatePlan(
    /** 本次请求尾部要注入的提示正文；null = 不注入。 */
    val notice: String?,
    /** 是否当场压缩（强制线，且未到上限、本回合还没压过）。 */
    val compact: Boolean,
    /** 要写入会话 `notifiedTier` 的值；与现值相同则不写。 */
    val notifiedTier: String,
    /** 已到压缩总上限：本次只提示、不再压缩；清空与否由用户发 `/clear` 决定（文案由执行方给）。 */
    val atLimit: Boolean
)

/**
 * 三线闸门的判定：把「档位 + 压缩计数 + 已提示档位」映射成 [GatePlan]。
 *
 * 三条硬规则：
 * 1. **同档只提示一次**：`notifiedTier` 记录已提示过的档位，压缩成功后由调用方清空；
 * 2. **到上限不静默**：计数达 [ContextBands.MAX_COMPACTIONS] 后不再压缩，强制线上返回 `atLimit`，
 *    由执行方（`ContextState`）给出「请用户发 /clear」的收尾提示——本类不持有文案；
 * 3. **计数只随成功压缩增加**：本函数只读 [compactionCount]，绝不按档位推算或清零，
 *    因此换模型导致窗口变小、档位跳变时计数不变。
 *
 * @param canCompact 本次是否具备压缩条件（分界确实前移）；为 false 时不压缩、也不提示整理
 * @param agentDriven 是否处于「由模型自主压缩」：为 true 时强制线也不自行压缩，
 *   改为提示助手自己压（文案见 [tierText]）；已达上限的判定与文案不变
 */
fun ContextBands.plan(
    tier: ContextTier,
    compactionCount: Int,
    notifiedTier: String,
    canCompact: Boolean = true,
    agentDriven: Boolean = false
): GatePlan {
    if (tier == ContextTier.NONE) {
        return GatePlan(notice = null, compact = false, notifiedTier = notifiedTier, atLimit = false)
    }
    val atLimit = tier == ContextTier.HARD && !ContextBands.compactionAllowed(compactionCount)
    // 已到总上限：除了「强制线到了」这一条要说明，低档一律不出声——此时劝助手压缩是假话，
    // 而每步重复一条「已停止压缩」只会刷屏。
    if (!ContextBands.compactionAllowed(compactionCount) && tier != ContextTier.HARD) {
        return GatePlan(notice = null, compact = false, notifiedTier = notifiedTier, atLimit = false)
    }
    if (atLimit) {
        // 到上限：不再压缩，交回执行方去提示。
        // **文案不在这里给**：「到了上限该说什么」由闸门执行方（ContextState）决定——
        // 它还要负责去重与落 `notifiedTier`，本类只知道判定。
        return GatePlan(notice = null, compact = false, notifiedTier = TIER_HARD, atLimit = true)
    }
    if (tier == ContextTier.HARD) {
        if (agentDriven) {
            // 自动式：闸门不动手，改成提示助手「自己压」——文案不能说「闸门会立即压缩」，
            // 否则模型会等一个不会发生的动作。同档仍然只提示一次（notifiedTier 照旧去重）。
            val notice = if (notifiedTier == TIER_HARD) null else tierText(tier, agentDriven = true)
            return GatePlan(notice = notice, compact = false, notifiedTier = TIER_HARD, atLimit = false)
        }
        // 强制线：闸门自己压，不等助手；提示与压缩不同时出现（压完水位就下来了）。
        // 压缩成功后 notifiedTier 由调用方清空，再抬头时仍会重新提示。
        return GatePlan(
            notice = null,
            compact = canCompact,
            notifiedTier = if (canCompact) "" else notifiedTier,
            atLimit = false
        )
    }
    if (!canCompact) {
        return GatePlan(notice = null, compact = false, notifiedTier = notifiedTier, atLimit = false)
    }
    val key = tierKey(tier)
    val notice = if (notifiedTier == key) null else tierText(tier, agentDriven)
    return GatePlan(notice = notice, compact = false, notifiedTier = key, atLimit = false)
}

/** 会话字段 `notifiedTier` 的取值：档位名小写。 */
fun tierKey(tier: ContextTier): String = when (tier) {
    ContextTier.SOFT -> TIER_SOFT
    ContextTier.ADVISE -> TIER_ADVISE
    ContextTier.HARD -> TIER_HARD
    ContextTier.NONE -> ""
}

const val TIER_SOFT = "soft"
const val TIER_ADVISE = "advise"
const val TIER_HARD = "hard"

/**
 * 提示正文：固定文本、不含时间与数字，逐步注入时字节恒定。
 *
 * 只进本次请求的尾部（见 `RequestAssembly` 的 `contextNotice`），不写历史、不改稳定层：
 * 下一步不再重发上一步的提示，历史段因此仍逐字节复用。
 *
 * [agentDriven] 为 true 时机械式不介入，强制线也不会自动压缩，因此强制线的文案必须改成
 * 「请你自己压」，其余两档本来就写给助手看，措辞不变。
 */
fun tierText(tier: ContextTier, agentDriven: Boolean = false): String? = when (tier) {
    ContextTier.SOFT ->
        "上下文水位已过整理线。有合适的断点时可以调用 context_compact 压缩：" +
            "先把胶囊写清楚（目标、已完成、下一步），再压缩。"
    ContextTier.ADVISE ->
        "上下文水位已过建议线。请尽快择机调用 context_compact 压缩：" +
            "胶囊里写清目标与下一步，压缩后接着做，不要从头复述。"
    ContextTier.HARD ->
        if (agentDriven) {
            "上下文水位已过强制线，本次不会自动压缩。请立刻调用 context_compact 压缩：" +
                "胶囊里写清目标、已完成与下一步，压缩后以胶囊为交接件继续。"
        } else {
            "上下文水位已过强制线，闸门会立即压缩。压缩后以胶囊为交接件继续。"
        }
    ContextTier.NONE -> null
}

/** 到上限时的说明由闸门执行方给（`ContextState` 的 `CLEAR_PENDING_TEXT` / `CLEAR_FAILED_TEXT`）。 */

/**
 * 闸门端口：三线判定的执行方。
 *
 * 由 `ContextState` 实现（它持有会话表、水位与摘要请求），由 [AgentLoop] 在请求装配与步边界调用。
 * 分成端口而不是让 `capability` 直接依赖 `feature/chat`：分层方向不变，装配点也不必逐个改构造参数
 * （构造点分散在聊天页、定时任务与子智能体，且都在本阶段的写域之外）。
 */
interface ContextGate {

    /**
     * 本次请求尾部要不要注入提示。
     *
     * 返回正文即注入一次，并把 `notifiedTier` 写成对应档位（同档此后不再返回）；
     * 不注入返回 null。**不写历史**：提示只进本次请求的尾部块。
     */
    fun noticeForRequest(sessionId: String): String?

    /**
     * 步边界判定：到强制线就地压缩一次。
     *
     * 同一回合最多一次（与回合开局判定共享同一个回合标记）；返回 true 表示本次确实压过。
     */
    suspend fun compactAtStepBoundary(sessionId: String): Boolean

    /**
     * 助手自主压缩（`context_compact` 工具）：按助手给的粒度压一次，并用助手写的胶囊覆盖交接件。
     *
     * 不做参数校验（capsule 非空、长度、mode 合法由工具层做）：这里只判「能不能压」——
     * 计数到顶、已有压缩在跑、压缩开关关闭。
     */
    suspend fun compactByAssistant(sessionId: String, mode: String, capsule: String): CompactOutcome
}

/**
 * 助手自主压缩的结果。
 *
 * 失败一律带稳定码（与 `_Docs/工具与终端口径.md` 的域归并一致），由工具原样回给模型：
 * 模型要能区分「这次不行，等会儿再试」（`E_BUSY`）与「不用再试了」（`E_LIMIT`）。
 */
data class CompactOutcome(
    val ok: Boolean,
    /** 失败码：`E_BUSY` / `E_LIMIT` / `E_CONTEXT_UNAVAILABLE`；成功为空串。 */
    val code: String = "",
    /** 给人看的一句话；成功时是结果摘要。 */
    val message: String = ""
)

/**
 * 闸门实例的登记处。
 *
 * 进程内只有一份 `ContextState`（由聊天 ViewModel 持有），它构造时登记、销毁时注销。
 * `AgentLoop` 的默认参数在这里取当前实例：定时任务与子智能体那两条构造路径不登记，
 * 于是自然没有闸门——后台本就不生成摘要。
 */
object ContextGateRegistry {

    @Volatile
    private var gate: ContextGate? = null

    fun register(instance: ContextGate) {
        gate = instance
    }

    fun unregister(instance: ContextGate) {
        if (gate === instance) gate = null
    }

    val current: ContextGate?
        get() = gate
}
