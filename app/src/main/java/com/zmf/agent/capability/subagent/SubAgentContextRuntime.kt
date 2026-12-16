package com.zmf.agent.capability.subagent

import android.content.Context
import com.zmf.agent.capability.config.ApiConfig
import com.zmf.agent.capability.context.ContextCompactor
import com.zmf.agent.capability.context.ContextEvent
import com.zmf.agent.capability.context.ContextEventKind
import com.zmf.agent.capability.context.ContextEventStore
import com.zmf.agent.capability.context.ContextPolicy
import com.zmf.agent.capability.context.ContextStore
import com.zmf.agent.capability.context.ContextSummarizer
import com.zmf.agent.capability.context.ToolResultPruner
import com.zmf.agent.capability.context.bands.CompactOutcome
import com.zmf.agent.capability.context.bands.ContextGate
import com.zmf.agent.capability.context.handover.HandoverMechanism
import com.zmf.agent.capability.context.sanitizeToolPairing
import com.zmf.agent.capability.context.validSummaryUpTo
import com.zmf.agent.capability.loop.ContextSummaryState
import com.zmf.agent.capability.prompt.PromptBuilder
import com.zmf.agent.capability.port.ContextBreakdown
import com.zmf.agent.capability.port.ContextPolicyView
import com.zmf.agent.capability.port.ContextReading
import com.zmf.agent.core.llm.CostBook
import com.zmf.agent.core.log.FileLog
import com.zmf.agent.core.model.ChatMessage
import com.zmf.agent.core.store.ContextArchiveStore
import com.zmf.agent.core.store.ContextFlowDraft
import com.zmf.agent.core.store.SubAgentDayStats
import com.zmf.agent.core.store.SubAgentContextSnapshot
import com.zmf.agent.core.store.LedgerComposition
import com.zmf.agent.core.store.SessionComposition
import com.zmf.agent.core.store.SessionStore
import com.zmf.agent.core.store.PlanStore
import com.zmf.agent.core.store.UsageLedger
import com.zmf.agent.capability.tools.ToolRegistry
import com.zmf.agent.infra.llm.ProviderCatalog
import com.zmf.agent.infra.llm.ProviderStore
import com.zmf.agent.infra.llm.UsageBuckets
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * 子智能体自身的上下文运行时：普通压缩线，按成员自己的隐藏子会话读写。
 *
 * 不写胶囊、锚点、微快照与原文窗口；压缩锁与计数不与父会话共享。工具在子智能体内调用
 * `context_status`、`context_compact` 时通过 [SubAgentContextRuntimeRegistry] 找到本实例。
 */
class SubAgentContextRuntime(
    private val context: Context,
    val agentId: String,
    val parentSessionId: String,
    val childSessionId: String,
    val messages: MutableList<ChatMessage>,
    private val toolsProvider: () -> ToolRegistry?
) : ContextGate {

    override val forSubAgent: Boolean get() = true

    private var summaryText: String = ""
    private var summaryUpTo: Int = 0
    private var lastSummaryAt: Long = 0L
    private var fallback: Boolean = false
    private var compactedThisTurn: Boolean = false
    private var stats: SubAgentStats = SubAgentStats()
    /** 压缩后仅注入的原文窗口；取出即清，不写回会话，也不写胶囊与锚点。 */
    private val pendingInjections = mutableListOf<String>()

    init {
        val registryStats = SubAgentRegistry.find(agentId)?.stats
        val session = runCatching { SessionStore.loadOne(context.applicationContext, childSessionId) }.getOrNull()
        if (session != null) {
            summaryText = session.contextSummary
            summaryUpTo = session.summaryUpTo
            lastSummaryAt = session.lastSummaryAt
        }
        if (registryStats != null) {
            stats = registryStats
        } else if (session != null) {
            stats = SubAgentStats(
                promptTokens = session.promptTokens,
                completionTokens = session.completionTokens,
                cacheHitTokens = session.cacheHitTokens,
                cacheMissTokens = session.cacheMissTokens,
                cacheWriteTokens = session.cacheWriteTokens,
                requests = session.requests,
                toolCalls = session.toolCalls,
                steps = session.steps,
                modelMillis = session.modelMillis,
                toolMillis = session.toolMillis,
                wallMs = session.wallMs,
                turns = session.turns,
                composition = session.composition,
                ttftMillis = session.ttftMillis,
                ttftCount = session.ttftCount,
                genMillis = session.genMillis,
                genTokens = session.genTokens,
                reasoningMillis = session.reasoningMillis,
                textMillis = session.textMillis,
                toolArgMillis = session.toolArgMillis
            )
        }
    }

    fun markTurnStart() {
        compactedThisTurn = false
        fallback = false
    }

    fun policy(): ContextPolicy = ContextStore.load(context.applicationContext).copy(agentDriven = false)

    fun systemPrompt(): String {
        val base = SubAgentPrompt.build(context.applicationContext)
        return if (PlanStore.load(context.applicationContext)) {
            base + "\n- 当前处于计划模式：只做调研并提交计划，不修改文件，不执行有副作用的命令。"
        } else {
            base
        }
    }

    fun model(): String = ApiConfig.loadModel(context.applicationContext)

    fun thinking(): Pair<Boolean, String?> {
        val parent = runCatching { SessionStore.loadOne(context.applicationContext, parentSessionId) }.getOrNull()
        val raw = parent?.reasoningEffort?.takeIf { it.isNotEmpty() }
            ?: if (ApiConfig.loadThinkingEnabled(context.applicationContext)) {
                ApiConfig.loadThinkingEffort(context.applicationContext)
            } else {
                "off"
            }
        return if (raw == "off") (false to null) else (true to raw.ifEmpty { null })
    }

    fun windowTokens(): Int {
        val cfg = ProviderStore.current(context.applicationContext)
        return ProviderCatalog.contextWindowOf(cfg, model())
    }

    fun summaryState(): ContextSummaryState {
        if (summaryText.isBlank()) return ContextSummaryState(fallback = fallback)
        val upTo = validSummaryUpTo(messages, summaryUpTo)
        if (upTo == 0) return ContextSummaryState(fallback = fallback)
        return ContextSummaryState(text = summaryText, upTo = upTo, fallback = fallback)
    }

    fun reading(): ContextReading {
        val state = summaryState()
        val start = if (state.text.isBlank()) 0 else state.upTo
        val breakdown = breakdownOf(messages.drop(start))
        val window = windowTokens()
        val total = breakdown.system + breakdown.skills + breakdown.summary +
            breakdown.tools + breakdown.user + breakdown.assistant + breakdown.toolResults
        val p = policy()
        return ContextReading(
            sessionId = childSessionId,
            estimatedTokens = total,
            windowTokens = window,
            ratio = if (window > 0) total.toFloat() / window else 0f,
            coveredMessages = start,
            totalMessages = messages.size,
            hasSummary = state.text.isNotBlank(),
            lastSummaryAt = lastSummaryAt,
            breakdown = breakdown,
            policy = ContextPolicyView(
                enabled = p.enabled,
                triggerRatio = p.triggerRatio,
                triggerCount = p.triggerCount,
                keepRounds = p.fallbackKeepRounds,
                retainRatio = p.retainRatio,
                retainTokens = p.retainTokens
            )
        )
    }

    private fun breakdownOf(visible: List<ChatMessage>): ContextBreakdown {
        val state = summaryState()
        val tools = toolsProvider()?.specs().orEmpty()
        val toolTokens = if (tools.isEmpty()) 0 else ContextCompactor.estimateText(
            tools.joinToString("\n") { it.name + "\n" + it.description + "\n" + it.parametersJson }
        )
        val summaryTokens = if (state.text.isBlank()) 0 else ContextCompactor.estimateText(
            PromptBuilder.checkpointText(state.text)
        )
        var user = 0
        var assistant = 0
        var tool = 0
        for (m in visible) {
            when (m.role) {
                "user" -> user += ContextCompactor.estimate(m)
                "assistant" -> assistant += ContextCompactor.estimate(m)
                "tool" -> tool += ContextCompactor.estimate(m)
            }
        }
        return ContextBreakdown(
            system = PromptBuilder.estimateTokens(systemPrompt()),
            skills = 0,
            summary = summaryTokens,
            tools = toolTokens,
            user = user,
            assistant = assistant,
            toolResults = tool
        )
    }

    private fun totalTokens(): Int {
        val reading = reading()
        return reading.estimatedTokens
    }

    private fun threshold(): Int {
        val p = policy()
        val (providerId, modelId) = ProviderStore.currentId(context.applicationContext) to model()
        return ContextStore.thresholdTokens(p, windowTokens(), providerId, modelId)
    }

    private fun due(): Boolean {
        val p = policy()
        if (!p.enabled) return false
        val (providerId, modelId) = ProviderStore.currentId(context.applicationContext) to model()
        if (!ContextStore.resolveEffective(p, providerId, modelId).auto) return false
        val threshold = threshold()
        return threshold > 0 && totalTokens() >= threshold
    }

    override fun noticeForRequest(sessionId: String): String? = null

    override fun injectionsForRequest(sessionId: String): List<String> {
        if (pendingInjections.isEmpty()) return emptyList()
        val out = pendingInjections.toList()
        pendingInjections.clear()
        return out
    }

    override fun shouldPruneToolResults(sessionId: String): Boolean = due()

    override suspend fun compactAtStepBoundary(sessionId: String): Boolean {
        if (compactedThisTurn || !due()) return false
        compactedThisTurn = true
        return compact("step-boundary")
    }

    override suspend fun compactByAssistant(
        sessionId: String,
        mode: String,
        capsule: String,
        keepTurns: Int
    ): CompactOutcome {
        val p = policy()
        if (!p.enabled) {
            return CompactOutcome(
                ok = false,
                code = "E_CONTEXT_UNAVAILABLE",
                message = "子智能体上下文压缩开关已关闭：本次不压缩，请把结论写进回复。"
            )
        }
        if (compactedThisTurn) {
            return CompactOutcome(ok = false, code = "E_BUSY", message = "本回合已压缩过：不要重复调用。")
        }
        compactedThisTurn = true
        val useFullCompact = when (mode) {
            "full" -> true
            "aggressive", "minimal" -> false
            else -> p.fullCompact
        }
        val ok = compact("assistant", mode = mode, keepTurns = keepTurns, fullCompact = useFullCompact)
        return if (ok) {
            CompactOutcome(ok = true, message = "已压缩子智能体自身上下文。")
        } else {
            CompactOutcome(
                ok = false,
                code = "E_COMPACT_FAILED",
                message = "本次没有可压缩的部分或压缩未成功：不要立刻重试，继续当前工作即可。"
            )
        }
    }

    suspend fun onOverflowCompaction(): Boolean = compact("overflow")

    private suspend fun compact(
        trigger: String,
        mode: String = "auto",
        keepTurns: Int = 0,
        fullCompact: Boolean = false
    ): Boolean {
        val p = policy()
        if (messages.isEmpty()) return false
        val (providerId, modelId) = ProviderStore.currentId(context.applicationContext) to model()
        val effective = ContextStore.resolveEffective(p, providerId, modelId)
        val policy = p.copy(
            triggerRatio = effective.triggerRatio,
            headroomTokens = effective.headroomTokens,
            outputReserveTokens = effective.outputReserveTokens,
            retainRatio = effective.retainRatio,
            retainTokens = effective.retainTokens
        )
        val window = windowTokens()
        val covered = validSummaryUpTo(messages, summaryUpTo)
        val retainRatio = retainRatioOf(mode, p.retainRatio)
        val boundaryPolicy = if (retainRatio == null) {
            policy
        } else {
            policy.copy(
                retainRatio = retainRatio.coerceIn(
                    ContextPolicy.MIN_RETAIN_RATIO,
                    ContextPolicy.MAX_RETAIN_RATIO
                )
            )
        }
        val boundary = if (fullCompact) {
            val fullEnd = ContextCompactor.fullCompactEnd(messages)
            if (fullEnd > 0) {
                fullEnd
            } else {
                ContextCompactor.retainStart(
                    messages,
                    boundaryPolicy,
                    windowTokens = window,
                    outputReserveTokens = effective.outputReserveTokens
                )
            }
        } else {
            ContextCompactor.retainStart(
                messages,
                boundaryPolicy,
                windowTokens = window,
                outputReserveTokens = effective.outputReserveTokens
            )
        }
        if (boundary <= covered) return false
        val aligned = ContextCompactor.summaryEndAligned(messages, covered, boundary)
        val end = if (aligned > covered) aligned else boundary
        val rangeView = try {
            messages.subList(covered, end).sanitizeToolPairing()
        } catch (e: Exception) {
            emptyList()
        }
        if (rangeView.isEmpty()) return false
        val previous = summaryText
        // 原文窗口按压缩前的完整消息计算，与主会话助手压缩同一口径；只在成功后注入一次。
        val keepWindow = if (trigger == "assistant" && keepTurns > 0) {
            HandoverMechanism.keepTurnsText(
                messages = messages,
                requestedTurns = keepTurns,
                maxChars = HandoverMechanism.KEEP_TURNS_MAX_CHARS
            )
        } else {
            ""
        }
        val prefix = ArrayList<ChatMessage>(rangeView.size + 3)
        prefix.add(ChatMessage(role = "system", content = systemPrompt()))
        if (previous.isNotBlank()) {
            prefix.add(ChatMessage(role = "user", content = PromptBuilder.checkpointText(previous)))
        }
        for (message in rangeView) {
            prefix.add(ToolResultPruner.pruneMessage(message))
        }
        val provider = SubAgentDeps.provider?.invoke()
        if (provider == null) {
            FileLog.log("subagent", "压缩跳过：provider 不可用（" + agentId + "）")
            return false
        }
        val text = try {
            ContextSummarizer.summarize(
                provider = provider,
                model = modelId,
                previous = previous,
                prefix = prefix,
                tools = toolsProvider()?.specs().orEmpty(),
                maxTokens = ContextSummarizer.maxOutputTokens(window),
                onUsage = { prompt, cached, completion ->
                    recordUsageValues(prompt, cached, completion, summaryRequest = true)
                }
            )
        } catch (e: Exception) {
            if (!currentCoroutineContext().isActive) throw e
            FileLog.log("subagent", "压缩异常（" + agentId + "）：" + (e.message ?: e.javaClass.simpleName))
            null
        }
        if (text.isNullOrBlank() || ContextCompactor.estimateText(text) >= ContextCompactor.estimate(rangeView)) {
            fallback = true
            persist()
            recordEvent(trigger, ok = false, from = covered, to = end, chars = rangeView.sumOf { it.content.length })
            return false
        }
        summaryText = text
        summaryUpTo = end
        lastSummaryAt = System.currentTimeMillis()
        fallback = false
        persist()
        recordEvent(trigger, ok = true, from = covered, to = end, chars = rangeView.sumOf { it.content.length })
        updateContextSnapshot()
        if (keepWindow.isNotBlank()) pendingInjections.add(keepWindow)
        FileLog.log(
            "subagent",
            "子智能体压缩完成：" + agentId + " " + rangeView.size + " 条 → " + text.length + " 字，分界 " + end +
                "，mode=" + mode + "，keepTurns=" + keepTurns
        )
        return true
    }

    /** 压缩粒度档位 → 保留比例，与主会话的 retainRatioOf 同一口径。 */
    private fun retainRatioOf(mode: String, base: Float): Float? = when (mode) {
        "aggressive" -> base * 0.5f
        "minimal" -> base * 2f
        "full" -> ContextPolicy.MIN_RETAIN_RATIO
        else -> null
    }

    private fun recordEvent(trigger: String, ok: Boolean, from: Int, to: Int, chars: Int) {
        val now = System.currentTimeMillis()
        runCatching {
            ContextEventStore.append(
                context.applicationContext,
                childSessionId,
                ContextEvent(
                    at = now,
                    kind = if (ok) ContextEventKind.COMPRESS else ContextEventKind.FALLBACK,
                    ok = ok,
                    fromMessages = messages.size,
                    foldedMessages = if (ok) to - from else 0,
                    boundary = to,
                    note = "子智能体压缩：" + trigger
                )
            )
            ContextArchiveStore.append(
                context.applicationContext,
                childSessionId,
                ContextFlowDraft(
                    at = now,
                    kind = "compress",
                    ok = ok,
                    from = from,
                    to = to,
                    chars = chars,
                    note = "子智能体压缩：" + trigger
                )
            )
        }
    }

    /** 把当前消息与摘要字段写回隐藏子会话。 */
    fun persist() {
        val now = System.currentTimeMillis()
        runCatching {
            SessionStore.updateSession(context.applicationContext, childSessionId) { disk ->
                disk.copy(
                    messages = messages.toList(),
                    contextSummary = summaryText,
                    summaryUpTo = summaryUpTo,
                    lastSummaryAt = lastSummaryAt,
                    updatedAt = now
                )
            }
        }.onFailure {
            FileLog.log("subagent", "子智能体会话落盘失败（" + agentId + "）：" + (it.message ?: it.javaClass.simpleName))
        }
    }

    fun markTurnCommitted() {
        stats = stats.copy(turns = stats.turns + 1)
        runCatching {
            SessionStore.updateSession(context.applicationContext, childSessionId) { disk ->
                disk.copy(turns = disk.turns + 1)
            }
        }
        persist()
        persistStats()
        updateContextSnapshot()
    }

    /** 把当前请求视图的分段估算写成摘要索引快照；只写数字，不读取成员正文。 */
    private fun updateContextSnapshot() {
        val reading = reading()
        val b = reading.breakdown
        SubAgentRegistry.updateContextSnapshot(
            agentId,
            SubAgentContextSnapshot(
                windowTokens = reading.windowTokens,
                estimatedTokens = reading.estimatedTokens,
                systemTokens = b.system,
                skillsTokens = b.skills,
                summaryTokens = b.summary,
                toolsTokens = b.tools,
                userTokens = b.user,
                assistantTokens = b.assistant,
                toolResultsTokens = b.toolResults,
                snapshotAt = System.currentTimeMillis()
            )
        )
    }

    fun recordToolCall() {
        stats = stats.copy(toolCalls = stats.toolCalls + 1)
        persistStats()
    }

    fun recordUsage(usage: UsageBuckets) {
        val prompt = usage.promptTokens
        val completion = usage.completionTokens
        val cached = usage.cacheReadTokens
        val uncached = usage.uncachedInputTokens
        val write = usage.cacheWriteTokens ?: 0
        val modelId = model()
        val providerId = ProviderStore.currentId(context.applicationContext)
        val usageModel = providerId + "/" + modelId
        val now = System.currentTimeMillis()
        val cost = CostBook.costOf(
            usageModel = usageModel,
            promptTokens = prompt,
            completionTokens = completion,
            cachedTokens = cached,
            uncachedTokens = uncached,
            cacheWriteTokens = write,
            atMillis = now
        )
        val priced = cost != null
        val dayKey = UsageLedger.dateText(now)
        val oldDay = stats.days[dayKey] ?: SubAgentDayStats()
        // 与主会话同一口径：按本次请求视图的估算占比，把真实 prompt tokens 摊成七段，
        // 输出直接取 completionTokens；这是子智能体汇总与全局账本构成明细的来源。
        val b = reading().breakdown
        val breakdownTotal = b.system + b.skills + b.summary + b.tools + b.user + b.assistant + b.toolResults
        val composition = if (breakdownTotal <= 0) {
            SessionComposition(output = completion)
        } else {
            fun part(value: Int): Int =
                (value.toDouble() * prompt / breakdownTotal).roundToInt().coerceAtLeast(0)
            SessionComposition(
                system = part(b.system),
                skills = part(b.skills),
                tools = part(b.tools),
                user = part(b.user),
                inject = part(b.summary),
                assistant = part(b.assistant),
                toolResults = part(b.toolResults),
                output = completion
            )
        }
        stats = stats.copy(
            promptTokens = stats.promptTokens + prompt,
            completionTokens = stats.completionTokens + completion,
            cacheHitTokens = stats.cacheHitTokens + if (usage.cacheReadReported) cached else 0,
            cacheMissTokens = stats.cacheMissTokens + if (usage.cacheReadReported) uncached else 0,
            cacheWriteTokens = stats.cacheWriteTokens + write,
            requests = stats.requests + 1,
            pricedRequests = stats.pricedRequests + if (priced) 1 else 0,
            unpricedRequests = stats.unpricedRequests + if (priced) 0 else 1,
            costCny = stats.costCny + (cost ?: 0.0),
            composition = stats.composition + composition,
            days = stats.days + (dayKey to oldDay.copy(
                promptTokens = oldDay.promptTokens + prompt,
                completionTokens = oldDay.completionTokens + completion,
                cacheHitTokens = oldDay.cacheHitTokens + if (usage.cacheReadReported) cached else 0,
                cacheMissTokens = oldDay.cacheMissTokens + if (usage.cacheReadReported) uncached else 0,
                cacheWriteTokens = oldDay.cacheWriteTokens + write,
                requests = oldDay.requests + 1,
                pricedRequests = oldDay.pricedRequests + if (priced) 1 else 0,
                unpricedRequests = oldDay.unpricedRequests + if (priced) 0 else 1,
                costCny = oldDay.costCny + (cost ?: 0.0)
            ))
        )
        runCatching {
            UsageLedger.record(
                context = context.applicationContext,
                promptTokens = prompt,
                completionTokens = completion,
                cacheHitTokens = if (usage.cacheReadReported) cached else 0,
                cacheMissTokens = if (usage.cacheReadReported) uncached else 0,
                composition = LedgerComposition(
                    system = composition.system,
                    skills = composition.skills,
                    tools = composition.tools,
                    user = composition.user,
                    inject = composition.inject,
                    assistant = composition.assistant,
                    toolResults = composition.toolResults,
                    output = composition.output
                ),
                costCny = cost ?: 0.0,
                requests = 1,
                cacheWriteTokens = write
            )
        }
        runCatching {
            SessionStore.updateSession(context.applicationContext, childSessionId) { disk ->
                disk.copy(
                    promptTokens = disk.promptTokens + prompt,
                    completionTokens = disk.completionTokens + completion,
                    cacheHitTokens = disk.cacheHitTokens + if (usage.cacheReadReported) cached else 0,
                    cacheMissTokens = disk.cacheMissTokens + if (usage.cacheReadReported) uncached else 0,
                    cacheWriteTokens = disk.cacheWriteTokens + write,
                    requests = disk.requests + 1
                )
            }
        }
        persistStats()
    }

    private fun recordUsageValues(prompt: Int, cached: Int, completion: Int, summaryRequest: Boolean) {
        val usage = UsageBuckets.of(
            promptTokens = prompt,
            completionTokens = completion,
            cachedTokens = cached,
            cacheReported = cached > 0,
            cacheWriteTokens = null,
            reasoningTokens = null,
            promptIncludesCache = true
        )
        recordUsage(usage)
        if (summaryRequest) FileLog.log("subagent", "摘要请求用量已记入子会话：" + agentId)
    }

    fun recordTiming(
        modelMs: Long,
        toolMs: Long,
        toolCalls: Int,
        ttftMillis: Long = 0L,
        ttftCount: Int = 0,
        genMillis: Long = 0L,
        genTokens: Int = 0,
        reasoningMillis: Long = 0L,
        textMillis: Long = 0L,
        toolArgMillis: Long = 0L
    ) {
        val now = System.currentTimeMillis()
        val dayKey = UsageLedger.dateText(now)
        val oldDay = stats.days[dayKey] ?: SubAgentDayStats()
        stats = stats.copy(
            modelMillis = stats.modelMillis + modelMs,
            toolMillis = stats.toolMillis + toolMs,
            wallMs = stats.wallMs + modelMs + toolMs,
            toolCalls = stats.toolCalls + toolCalls,
            ttftMillis = stats.ttftMillis + ttftMillis,
            ttftCount = stats.ttftCount + ttftCount,
            genMillis = stats.genMillis + genMillis,
            genTokens = stats.genTokens + genTokens,
            reasoningMillis = stats.reasoningMillis + reasoningMillis,
            textMillis = stats.textMillis + textMillis,
            toolArgMillis = stats.toolArgMillis + toolArgMillis,
            days = stats.days + (dayKey to oldDay.copy(
                toolCalls = oldDay.toolCalls + toolCalls,
                modelMillis = oldDay.modelMillis + modelMs,
                toolMillis = oldDay.toolMillis + toolMs
            ))
        )
        runCatching {
            SessionStore.updateSession(context.applicationContext, childSessionId) { disk ->
                disk.copy(
                    modelMillis = disk.modelMillis + modelMs,
                    toolMillis = disk.toolMillis + toolMs,
                    wallMs = disk.wallMs + modelMs + toolMs,
                    toolCalls = disk.toolCalls + toolCalls,
                    ttftMillis = disk.ttftMillis + ttftMillis,
                    ttftCount = disk.ttftCount + ttftCount,
                    genMillis = disk.genMillis + genMillis,
                    genTokens = disk.genTokens + genTokens,
                    reasoningMillis = disk.reasoningMillis + reasoningMillis,
                    textMillis = disk.textMillis + textMillis,
                    toolArgMillis = disk.toolArgMillis + toolArgMillis
                )
            }
            UsageLedger.recordTiming(
                context = context.applicationContext,
                modelMs = modelMs,
                toolMs = toolMs,
                activeMs = modelMs + toolMs,
                ttftMs = ttftMillis,
                genMs = genMillis,
                reasoningMs = reasoningMillis,
                textMs = textMillis,
                toolArgMs = toolArgMillis,
                genTokens = genTokens,
                toolCalls = toolCalls
            )
        }
        persistStats()
    }

    private fun persistStats() {
        SubAgentRegistry.updateStats(agentId) { stats }
    }
}

/** 活跃子智能体上下文运行时登记处；工具按执行者 agentId 查找自身实例。 */
object SubAgentContextRuntimeRegistry {
    private val map = ConcurrentHashMap<String, SubAgentContextRuntime>()

    fun register(runtime: SubAgentContextRuntime) {
        map[runtime.agentId] = runtime
    }

    fun unregister(agentId: String, runtime: SubAgentContextRuntime? = null) {
        if (runtime == null) map.remove(agentId) else map.remove(agentId, runtime)
    }

    fun find(agentId: String): SubAgentContextRuntime? = map[agentId]
}
