package com.zmf.agent.core.store

import com.zmf.agent.core.llm.CostBook
import com.zmf.agent.core.model.ChatMessage
import com.zmf.agent.core.text.TokenEstimate
import java.util.TreeMap

/**
 * 价目签名：供费用派生缓存判断价目规则是否变化。
 *
 * 取几个固定模型在固定高峰时刻的计价结果做探针，任一价目或检索单价变化都会改变结果。
 * 只读常量与纯计算，不访问存储；探针时刻固定，不随系统时间变化。
 */
object InsightPricing {

    private val probeAt: Long = java.time.LocalDateTime.of(2026, 1, 5, 10, 0)
        .atZone(java.time.ZoneId.of("Asia/Shanghai"))
        .toInstant()
        .toEpochMilli()

    /** 当前价目签名；与上次不同即令费用派生缓存失效。 */
    fun stamp(): Long {
        var h = -0x5c5c5c5c5c5c5c5cL
        val models = listOf(
            "deepseek/deepseek-flash",
            "deepseek/deepseek-v4-pro",
            "deepseek/deepseek-v4-flash"
        )
        for (model in models) {
            val cost = CostBook.costOf(
                usageModel = model,
                promptTokens = 1_000_000,
                completionTokens = 1_000_000,
                cachedTokens = 250_000,
                uncachedTokens = 750_000,
                cacheWriteTokens = 0,
                atMillis = probeAt
            )
            val bits = cost?.toRawBits() ?: 0L
            h = mix(h, bits)
        }
        return mix(h, CostBook.SEARCH_CNY_PER_REQUEST.toRawBits())
    }

    private fun mix(seed: Long, value: Long): Long {
        var x = seed xor value
        x = (x xor (x ushr 30)) * -0x40a7b892e31b1a47L
        x = (x xor (x ushr 27)) * -0x6b2fb644ecceee15L
        return x xor (x ushr 31)
    }
}

/**
 * 会话记录的廉价版本签名。
 *
 * 会话记录为不可变数据类，每次写回都会产生新对象；这里取对象身份与所有影响统计口径的字段，
 * 任一变化即视为新版本。不读取消息正文，也不逐条比较消息内容。
 */
data class InsightRecordTag(
    val id: String,
    val recordRef: Int,
    val recordMessagesRef: Int,
    val updatedAt: Long,
    val title: String,
    val archived: Boolean,
    val workspaceId: String?,
    val blank: Boolean,
    val msgCount: Int,
    val promptTokens: Int,
    val completionTokens: Int,
    val requests: Int,
    val steps: Int,
    val toolCalls: Int,
    val modelMillis: Long,
    val toolMillis: Long,
    val cacheHitTokens: Int,
    val cacheMissTokens: Int,
    val cacheWriteTokens: Int,
    val ttftMillis: Long,
    val ttftCount: Int,
    val genMillis: Long,
    val genTokens: Int,
    val reasoningMillis: Long,
    val textMillis: Long,
    val toolArgMillis: Long,
    val turns: Int,
    val composition: SessionComposition,
    val contextSummary: String,
    val summaryUpTo: Int,
    val lastSummaryAt: Long,
    val inheritedUsage: InheritedUsage,
    val waterPromptTokens: Int,
    val waterAnchorIndex: Int,
    val waterRoute: String
)

/** 构造会话记录的廉价版本签名。 */
fun insightRecordTag(session: ChatSession): InsightRecordTag = InsightRecordTag(
    id = session.id,
    recordRef = System.identityHashCode(session),
    recordMessagesRef = System.identityHashCode(session.messages),
    updatedAt = session.updatedAt,
    title = session.title,
    archived = session.archived,
    workspaceId = session.workspaceId,
    blank = session.blank,
    msgCount = session.msgCount,
    promptTokens = session.promptTokens,
    completionTokens = session.completionTokens,
    requests = session.requests,
    steps = session.steps,
    toolCalls = session.toolCalls,
    modelMillis = session.modelMillis,
    toolMillis = session.toolMillis,
    cacheHitTokens = session.cacheHitTokens,
    cacheMissTokens = session.cacheMissTokens,
    cacheWriteTokens = session.cacheWriteTokens,
    ttftMillis = session.ttftMillis,
    ttftCount = session.ttftCount,
    genMillis = session.genMillis,
    genTokens = session.genTokens,
    reasoningMillis = session.reasoningMillis,
    textMillis = session.textMillis,
    toolArgMillis = session.toolArgMillis,
    turns = session.turns,
    composition = session.composition,
    contextSummary = session.contextSummary,
    summaryUpTo = session.summaryUpTo,
    lastSummaryAt = session.lastSummaryAt,
    inheritedUsage = session.inheritedUsage,
    waterPromptTokens = session.waterPromptTokens,
    waterAnchorIndex = session.waterAnchorIndex,
    waterRoute = session.waterRoute
)

/**
 * 正文列表的版本签名。
 *
 * [recordBacked] 为真表示传入的正是会话记录自带的那份正文，记录签名的对象身份已能覆盖其变化；
 * 否则按列表长度与逐条对象引用混合指纹判断（只取对象标识，不读取、不哈希正文）。
 */
data class InsightBodyKey(
    val recordBacked: Boolean,
    val size: Int,
    val fingerprint: Long
)

/** 构造正文列表的版本签名；[body] 与 [record].messages 是同一份时走记录签名。 */
fun insightBodyKey(body: List<ChatMessage>, record: ChatSession): InsightBodyKey {
    if (body === record.messages) return InsightBodyKey(true, body.size, 0L)
    return InsightBodyKey(false, body.size, messageFingerprint(body))
}

/** 仅按内存中的正文列表构造版本签名（用于没有对应会话记录的派生量）。 */
fun liveBodyKey(body: List<ChatMessage>): InsightBodyKey =
    InsightBodyKey(false, body.size, messageFingerprint(body))

/** 逐条对象引用混合指纹：消息不可变，任一追加、替换、截断都会改变引用组合。 */
private fun messageFingerprint(messages: List<ChatMessage>): Long {
    var h = -0x61c8864680b583ebL xor messages.size.toLong()
    for (message in messages) {
        var x = System.identityHashCode(message).toLong() * -0x61c8864680b583ebL
        x = x xor message.createdAt
        h = (h xor x)
        h = java.lang.Long.rotateLeft(h, 27) * 5 + 0x52dce729L
    }
    return h
}

/** 会话统计派生缓存的键：记录签名 + 正文签名 + 分叉边界 + 请求起点。 */
data class InsightSessionKey(
    val record: InsightRecordTag,
    val body: InsightBodyKey,
    val inheritedMessages: Int,
    val requestFrom: Int
)

/** 全局行派生缓存的键：记录签名 + 正文签名 + 价目签名。 */
data class InsightRowKey(
    val record: InsightRecordTag,
    val body: InsightBodyKey,
    val priceStamp: Long
)

/** 提示词趋势缓存的键：正文签名 + 分叉边界。 */
data class InsightTrendKey(
    val body: InsightBodyKey,
    val inheritedMessages: Int
)

/**
 * 会话洞察的消息派生量：只依赖正文与请求起点，不含提示词常量、子智能体与当前模型窗口。
 *
 * 字段与旧全量循环逐项对应：缓存命中/未命中/写入、工具调用数、是否有自身用量，
 * 以及请求区间内 user/assistant/tool 三段的逐条估算和。
 */
data class InsightSessionDerived(
    val cacheHit: Int = 0,
    val cacheMiss: Int = 0,
    val cacheWrite: Int = 0,
    val toolCalls: Int = 0,
    val hasOwnUsage: Boolean = false,
    val requestUserTokens: Int = 0,
    val requestAssistantTokens: Int = 0,
    val requestToolResultTokens: Int = 0
)

/**
 * 全量计算一份会话洞察的消息派生量。
 *
 * @param all 会话全文（或当前窗口，由调用方决定，口径与原实现一致）
 * @param inheritedMessages 分叉克隆的条数；自身统计从这里之后开始
 * @param requestFrom 请求视图起点（摘要覆盖或兜底裁剪后的绝对下标）
 */
fun computeSessionDerived(
    all: List<ChatMessage>,
    inheritedMessages: Int,
    requestFrom: Int
): InsightSessionDerived {
    val start = inheritedMessages.coerceIn(0, all.size)
    var cacheHit = 0
    var cacheMiss = 0
    var cacheWrite = 0
    var toolCalls = 0
    var hasOwnUsage = false
    for (i in start until all.size) {
        val message = all[i]
        when (message.role) {
            "tool" -> toolCalls++
            "assistant" -> {
                if (message.usageModel.isNotBlank() &&
                    (message.promptTokens > 0 || message.completionTokens > 0)
                ) {
                    hasOwnUsage = true
                }
                if (message.usageCacheReported) {
                    cacheHit += message.cachedTokens
                    cacheMiss += message.uncachedInputTokens
                }
                cacheWrite += message.cacheWriteTokens ?: 0
            }
        }
    }
    val from = requestFrom.coerceIn(0, all.size)
    var user = 0
    var assistant = 0
    var tool = 0
    for (i in from until all.size) {
        val tokens = TokenEstimate.message(all[i])
        when (TokenEstimate.roleCode(all[i].role)) {
            'u' -> user += tokens
            'a' -> assistant += tokens
            't' -> tool += tokens
        }
    }
    return InsightSessionDerived(
        cacheHit = cacheHit,
        cacheMiss = cacheMiss,
        cacheWrite = cacheWrite,
        toolCalls = toolCalls,
        hasOwnUsage = hasOwnUsage,
        requestUserTokens = user,
        requestAssistantTokens = assistant,
        requestToolResultTokens = tool
    )
}

/** 按天累计的一行用量：全局会话行的整数口径统计可由按天桶求和得到。 */
data class InsightDayAggregate(
    val tokens: Long = 0L,
    val rounds: Int = 0,
    val cacheHit: Int = 0,
    val cacheMiss: Int = 0,
    val cacheWrite: Int = 0,
    val pricedTurns: Int = 0,
    val allTurns: Int = 0,
    val maxCreatedAt: Long = Long.MIN_VALUE
)

/** 一条可计价助手的费用样本：按消息原序保存，求和顺序与旧全量算法一致。 */
data class InsightCostEntry(
    val createdAt: Long,
    val costCny: Double
)

/**
 * 全局会话行的派生数据：按天分桶的整数用量、按原序保存的费用样本，
 * 外加「消息之外那部分用量」的费用。
 *
 * 费用保留逐条样本而不按天汇总，是因为浮点加法不满足结合律，按天分组求和会与旧算法差最后一位；
 * 顺序累加样本即可逐位相等。费用样本只存已算好的数值，范围查询不再调用 [UsageCost] 或 [CostBook]。
 * [unmessagedExtra] 与原全量口径一致，只在「全部」范围（起点为 0）时补入。
 */
data class InsightRowDerived(
    val days: Map<String, InsightDayAggregate>,
    val costEntries: List<InsightCostEntry>,
    val unmessagedExtra: CostSummary?
)

/**
 * 全量计算一份全局行派生数据。
 *
 * 费用逐条调用 [UsageCost.turnCost] 后按消息原序保留；整数用量按消息发生日期归桶。
 * 消息之外那部分费用调用 [UsageCost.unmessaged]。
 */
fun computeRowDerived(session: ChatSession, body: List<ChatMessage>): InsightRowDerived {
    val own = body.drop(session.inheritedUsage.messages)
    val days = TreeMap<String, InsightDayAggregate>()
    val costEntries = ArrayList<InsightCostEntry>()
    for (message in own) {
        val date = UsageLedger.dateText(message.createdAt)
        var agg = days[date] ?: InsightDayAggregate()
        if (message.createdAt > agg.maxCreatedAt) agg = agg.copy(maxCreatedAt = message.createdAt)
        when (message.role) {
            "user" -> if (message.countsAsRound) agg = agg.copy(rounds = agg.rounds + 1)
            "assistant" -> {
                agg = agg.copy(tokens = agg.tokens + message.promptTokens + message.completionTokens)
                if (message.usageCacheReported) {
                    agg = agg.copy(
                        cacheHit = agg.cacheHit + message.cachedTokens,
                        cacheMiss = agg.cacheMiss + message.uncachedInputTokens
                    )
                }
                agg = agg.copy(cacheWrite = agg.cacheWrite + (message.cacheWriteTokens ?: 0))
                if (message.usageModel.isNotBlank() &&
                    (message.promptTokens > 0 || message.completionTokens > 0)
                ) {
                    agg = agg.copy(allTurns = agg.allTurns + 1)
                    val cost = UsageCost.turnCost(message)
                    if (cost != null) {
                        agg = agg.copy(pricedTurns = agg.pricedTurns + 1)
                        costEntries.add(InsightCostEntry(message.createdAt, cost))
                    }
                }
            }
        }
        days[date] = agg
    }
    return InsightRowDerived(
        days = days,
        costEntries = costEntries,
        unmessagedExtra = UsageCost.unmessaged(session, own)
    )
}

/** 一段范围的全局行用量汇总（不含子智能体）。 */
data class InsightRowTotals(
    val rounds: Int,
    val tokens: Long,
    val cacheHit: Int,
    val cacheMiss: Int,
    val cacheWrite: Int,
    val costCny: Double,
    val pricedTurns: Int,
    val allTurns: Int
)

/**
 * 从按天派生数据求一段范围的汇总；返回 null 表示该范围遇到当前时刻之后的同日消息，
 * 调用方应退回 [rowRangeDirect] 精确过滤（正常数据不会进入此分支）。
 */
fun rowRangeOf(derived: InsightRowDerived, fromMs: Long, toMs: Long): InsightRowTotals? {
    val fromDate = if (fromMs <= 0L) "" else UsageLedger.dateText(fromMs)
    val toDate = if (toMs >= Long.MAX_VALUE / 2) "\uFFFF" else UsageLedger.dateText(toMs)
    var rounds = 0
    var tokens = 0L
    var cacheHit = 0
    var cacheMiss = 0
    var cacheWrite = 0
    var costCny = 0.0
    var pricedTurns = 0
    var allTurns = 0
    for ((date, agg) in derived.days) {
        if (date < fromDate || date > toDate) continue
        if (date == toDate && agg.maxCreatedAt > toMs) return null
        rounds += agg.rounds
        tokens += agg.tokens
        cacheHit += agg.cacheHit
        cacheMiss += agg.cacheMiss
        cacheWrite += agg.cacheWrite
        pricedTurns += agg.pricedTurns
        allTurns += agg.allTurns
    }
    // 费用按消息原序逐条相加：与旧全量算法同顺序，避免浮点分组造成的末位差异
    for (entry in derived.costEntries) {
        if (entry.createdAt < fromMs || entry.createdAt > toMs) continue
        costCny += entry.costCny
    }
    if (fromMs == 0L) {
        derived.unmessagedExtra?.let { extra ->
            pricedTurns += extra.pricedTurns
            allTurns += extra.allTurns
            costCny += extra.cny
        }
    }
    return InsightRowTotals(
        rounds = rounds,
        tokens = tokens,
        cacheHit = cacheHit,
        cacheMiss = cacheMiss,
        cacheWrite = cacheWrite,
        costCny = costCny,
        pricedTurns = pricedTurns,
        allTurns = allTurns
    )
}

/**
 * 直接按正文精确计算一段范围的全局行用量（旧全量算法的同一实现）。
 *
 * 用于缓存缺失或按天桶无法精确覆盖同一天未来时刻消息时的回退，结果与旧算法逐项相等。
 */
fun rowRangeDirect(
    session: ChatSession,
    body: List<ChatMessage>,
    fromMs: Long,
    toMs: Long
): InsightRowTotals {
    val own = body.drop(session.inheritedUsage.messages)
    var tokens = 0L
    var rounds = 0
    var hit = 0
    var miss = 0
    var write = 0
    for (message in own) {
        if (message.createdAt < fromMs || message.createdAt > toMs) continue
        when (message.role) {
            "user" -> if (message.countsAsRound) rounds++
            "assistant" -> {
                tokens += message.promptTokens.toLong() + message.completionTokens
                if (message.usageCacheReported) {
                    hit += message.cachedTokens
                    miss += message.uncachedInputTokens
                }
                write += message.cacheWriteTokens ?: 0
            }
        }
    }
    val cost = UsageCost.session(session.copy(messages = body), fromMs, toMs)
    return InsightRowTotals(
        rounds = rounds,
        tokens = tokens,
        cacheHit = hit,
        cacheMiss = miss,
        cacheWrite = write,
        costCny = cost.cny,
        pricedTurns = cost.pricedTurns,
        allTurns = cost.allTurns
    )
}

/**
 * 洞察派生缓存：只存可重建的派生结果，不落盘、不作真相源。
 *
 * 所有读写都在内部锁内完成；缺失、版本变化或条目被淘汰时由调用方传入的计算闭包重新全量计算，
 * 因此缓存损坏或清空不影响结果。条目上界为固定值，避免长期驻留。
 */
class InsightCache(
    private val priceProvider: () -> Long = { InsightPricing.stamp() }
) {

    private val lock = Any()
    private val sessionEntries = LinkedHashMap<InsightSessionKey, InsightSessionDerived>(16, 0.75f, true)
    private val rowEntries = LinkedHashMap<InsightRowKey, InsightRowDerived>(16, 0.75f, true)
    private val trendEntries = LinkedHashMap<InsightTrendKey, List<Int>>(8, 0.75f, true)
    private var subAgentStamp: Any? = null
    private var subAgentEntries: List<SubAgentSummary> = emptyList()
    private var subAgentReady = false

    /** 当前价目签名；费用派生键由调用方并入。 */
    fun currentPriceStamp(): Long = priceProvider()

    /** 取会话统计派生量；键不命中时调用 [compute] 全量重算。 */
    fun sessionDerived(key: InsightSessionKey, compute: () -> InsightSessionDerived): InsightSessionDerived =
        cached(sessionEntries, key, MAX_SESSION_ENTRIES, compute)

    /** 取全局行派生量；键不命中时调用 [compute] 全量重算。 */
    fun rowDerived(key: InsightRowKey, compute: () -> InsightRowDerived): InsightRowDerived =
        cached(rowEntries, key, MAX_ROW_ENTRIES, compute)

    /** 取提示词趋势派生量；键不命中时调用 [compute] 全量重算。 */
    fun trend(key: InsightTrendKey, compute: () -> List<Int>): List<Int> =
        cached(trendEntries, key, MAX_TREND_ENTRIES, compute)

    /**
     * 取子智能体摘要快照：同版本直接复用，版本变化时调用 [load] 重新读取并解析。
     *
     * 版本号由调用方从廉价事实构造（写入修订号与文件长度、修改时刻），不逐条比较摘要内容。
     */
    fun subAgents(stamp: Any, load: () -> List<SubAgentSummary>): List<SubAgentSummary> {
        synchronized(lock) {
            if (subAgentReady && subAgentStamp == stamp) return subAgentEntries
            val loaded = ArrayList(load())
            subAgentStamp = stamp
            subAgentEntries = loaded
            subAgentReady = true
            return loaded
        }
    }

    /** 清空全部派生条目；清空后下一次读取自动全量重算。 */
    fun clear() {
        synchronized(lock) {
            sessionEntries.clear()
            rowEntries.clear()
            trendEntries.clear()
            subAgentStamp = null
            subAgentEntries = emptyList()
            subAgentReady = false
        }
    }

    private fun <K, V> cached(
        map: LinkedHashMap<K, V>,
        key: K,
        cap: Int,
        compute: () -> V
    ): V {
        synchronized(lock) {
            map[key]?.let { return it }
        }
        val value = compute()
        synchronized(lock) {
            map[key]?.let { return it }
            map[key] = value
            while (map.size > cap) {
                val iterator = map.entries.iterator()
                if (!iterator.hasNext()) break
                iterator.next()
                iterator.remove()
            }
        }
        return value
    }

    private companion object {
        private const val MAX_SESSION_ENTRIES = 64
        private const val MAX_ROW_ENTRIES = 128
        private const val MAX_TREND_ENTRIES = 16
    }
}
