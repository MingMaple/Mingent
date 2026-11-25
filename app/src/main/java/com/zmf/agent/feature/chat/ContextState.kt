package com.zmf.agent.feature.chat

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import com.zmf.agent.capability.config.ApiConfig
import com.zmf.agent.capability.context.ContextCompactor
import com.zmf.agent.capability.context.ContextEvent
import com.zmf.agent.capability.context.ContextEventKind
import com.zmf.agent.capability.context.ContextEventStore
import com.zmf.agent.capability.context.ContextPolicy
import com.zmf.agent.capability.context.ContextSnapshot
import com.zmf.agent.capability.context.ContextStore
import com.zmf.agent.capability.context.ContextSummarizer
import com.zmf.agent.capability.context.ToolResultPruner
import com.zmf.agent.capability.context.contextSummarySystemText
import com.zmf.agent.capability.context.sanitizeToolPairing
import com.zmf.agent.capability.context.validSummaryUpTo
import com.zmf.agent.capability.loop.ContextSummaryState
import com.zmf.agent.capability.loop.OutputTiming
import com.zmf.agent.capability.prompt.AgentInstructions
import com.zmf.agent.capability.prompt.PromptBuilder
import com.zmf.agent.capability.prompt.PromptInput
import com.zmf.agent.capability.prompt.TtsPromptInjection
import com.zmf.agent.capability.tools.AuxUsage
import com.zmf.agent.capability.tools.ToolRegistry
import com.zmf.agent.core.llm.CostBook
import com.zmf.agent.core.log.FileLog
import com.zmf.agent.core.model.ChatMessage
import com.zmf.agent.core.model.ORIGIN_RECOVERY
import com.zmf.agent.core.prefs.TtsPrefs
import com.zmf.agent.core.store.ChatSession
import com.zmf.agent.core.store.ContextArchiveStore
import com.zmf.agent.core.store.ContextFlowDraft
import com.zmf.agent.core.store.InheritedUsage
import com.zmf.agent.core.store.InsightColors
import com.zmf.agent.core.store.SessionStore
import com.zmf.agent.infra.llm.LlmEvent
import com.zmf.agent.infra.llm.ToolSpec
import com.zmf.agent.core.store.InsightDay
import com.zmf.agent.core.store.InsightGlobalView
import com.zmf.agent.core.store.InsightPart
import com.zmf.agent.core.store.InsightRange
import com.zmf.agent.core.store.InsightSessionRow
import com.zmf.agent.core.store.InsightSessionView
import com.zmf.agent.core.store.InsightTiming
import com.zmf.agent.core.store.LedgerComposition
import com.zmf.agent.core.store.LedgerSnapshot
import com.zmf.agent.core.store.LedgerUsage
import com.zmf.agent.core.store.merge
import com.zmf.agent.core.store.SessionComposition
import com.zmf.agent.core.store.UsageCost
import com.zmf.agent.core.store.UsageLedger
import com.zmf.agent.core.store.hourlyBucketsOf
import com.zmf.agent.core.store.legacyCoversRange
import com.zmf.agent.infra.llm.LlmProvider
import com.zmf.agent.infra.llm.ProviderCatalog
import com.zmf.agent.infra.llm.ProviderFactory
import com.zmf.agent.infra.llm.ProviderStore
import com.zmf.agent.infra.llm.UsageBuckets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import java.io.File
import java.util.Calendar

/** 洞察页趋势只显示最近这几次回复，数量过多将无法辨识变化。 */
private const val INSIGHT_TREND_POINTS = 20

/**
 * 用量折线最多显示的点数。
 *
 * 取值需容纳「近 30 天」，否则会被提前合并。跨度超过上限时按等宽分桶合并邻近日期，
 * 只保留趋势信息。
 */
private const val SERIES_MAX_POINTS = 31

/**
 * 溢出恢复的等待上限。
 *
 * 摘要请求自身超时为 60 秒（ContextSummarizer.TIMEOUT_MS），此处再放宽 30 秒；
 * 超过仍未回调说明链路异常，应放弃本轮。
 */
private const val OVERFLOW_COMPACT_TIMEOUT_MS = 90_000L

/**
 * 上下文与用量的状态与动作：策略、水位、摘要压缩、统计快照、时间账、本轮 usage 计数。
 *
 * 跨模块依赖通过构造参数注入（消息表、会话表及其写入口、当前会话 id、请求链路、
 * 工作区根目录、落盘入口），避免本类直接持有整个 ViewModel。
 */
class ContextState(
    private val appContext: Context,
    private val scope: CoroutineScope,
    /** 按会话取正文列表：每个会话各持一份，生成中可以切会话。 */
    private val messagesOf: (String) -> SnapshotStateList<ChatMessage>,
    /**
     * 已载入内存的会话正文（未载入的会话不出现）。
     *
     * 洞察页会话行要用它：冷启动时当前会话正文只在内存里，落盘记录仍是索引快照。
     * 不能用 [messagesOf] 代替——它会为未载入的会话就地建一份空列表，把所有未载入会话都算成 0。
     */
    private val loadedMessages: () -> Map<String, List<ChatMessage>>,
    private val currentSessionId: () -> String,
    private val sessions: () -> List<ChatSession>,
    private val writeSessions: (List<ChatSession>) -> Unit,
    private val isStreaming: () -> Boolean,
    /** 写某条会话的「正在压缩上下文…」提示：并行时压缩发生在哪条会话就写哪条。 */
    private val setActivity: (String, String?) -> Unit,
    private val modelName: () -> String,
    private val provider: () -> LlmProvider,
    private val registry: () -> ToolRegistry,
    private val promptInput: () -> PromptInput,
    private val workspaceRoot: () -> File,
    private val usageModel: () -> String,
    private val persistCurrent: () -> Unit,
    private val persistAll: () -> Unit,
    private val reloadSessionDocs: () -> Unit
) {

    /**
     * 展示类读取用的那份正文：永远是**当前显示会话**那一份。
     *
     * 回合内的流式追加、压缩、用量写回不再走它，而是各带自己的 sessionId 调 messagesOf：
     * 每条会话都可以有自己的回合在跑，已经不存在「唯一正在跑的那条会话」可供指认。
     */
    private val messages: SnapshotStateList<ChatMessage> get() = messagesOf(currentSessionId())

    /** 一条会话的摘要文本（空串 = 没有摘要）；回合内按 sessionId 取，展示方按当前会话取。 */
    private fun summaryOf(sessionId: String): String =
        sessions().firstOrNull { it.id == sessionId }?.contextSummary.orEmpty()

    // ---- 按会话分开的回合账目 ----

    /** 正在跑的回合，每条会话各一份；[endTurn] 时移除，[isTurnRunning] 据此判断。 */
    private val turns = mutableMapOf<String, TurnState>()

    /** 取（必要时创建）一条会话的回合账目：beginTurn 之后、endTurn 之前有效。 */
    private fun turnOf(sessionId: String): TurnState = turns.getOrPut(sessionId) { TurnState() }

    /** 这条会话是否有回合在跑：并行之后不能再靠「全进程唯一回合」推断。 */
    fun isTurnRunning(sessionId: String): Boolean = turns.containsKey(sessionId)

    /** 上下文压缩策略（摘要式滚动压缩）：只作用于请求视图，不影响界面历史。 */
    var contextPolicy by mutableStateOf(ContextStore.load(appContext))
        private set

    /** 上下文快照（估算 tokens / 水位 / 覆盖条数）；由 [refreshContext] 算，界面只读。 */
    var contextSnapshot by mutableStateOf(ContextSnapshot())
        private set

    /** 当前会话摘要文本；空串 = 没有摘要，请求视图发全量。直接读会话表，落盘即生效。 */
    val contextSummary: String
        get() = summaryOf(currentSessionId())

    /** 摘要失败后置为 true：请求视图退化为只发送最近 fallbackKeepRounds 轮，不阻塞主请求。 */
    /** 摘要失败的兜底标记，按会话：一条会话压失败不该让别的会话的请求视图被裁。 */
    private val fallbackSessions = mutableSetOf<String>()

    /**
     * 压缩任务按会话记的代际令牌与任务本体。
     *
     * 压缩原来直接挂在控制器作用域上，与回合无关：用户点停止后它会继续跑完并落盘，
     * 收尾时还会把「正在压缩上下文…」清掉——若下一回合已经开跑，清掉的是新回合的标记。
     * 代际令牌让「发起者仍是自己」成为可校验的条件：令牌被换掉（中止或新发起）即视为过期，
     * 过期任务不得写盘、不得清标记。
     */
    private var compactionSeq = 0L
    private val compactionTokens = mutableMapOf<String, Long>()
    private val compactionJobs = mutableMapOf<String, Job>()

    /** 本次压缩是否仍是该会话当前发起的那一次。 */
    private fun isCompactionCurrent(sessionId: String, token: Long): Boolean =
        compactionTokens[sessionId] == token

    /**
     * 中止某条会话正在跑的压缩：令牌作废并取消任务，此后它既不落盘，也不清界面标记。
     *
     * 由回合中止路径调用（见 SendController.stop）：压缩与回合的从属关系只在这一处断开，
     * 手动压缩不受影响（手动压缩在流式中本来就被拒绝）。
     */
    fun abortCompaction(sessionId: String) {
        if (compactionTokens.remove(sessionId) == null) return
        compactionJobs.remove(sessionId)?.cancel()
        FileLog.log("context", "压缩任务已中止，本次结果不再写盘：" + sessionId)
    }

    /** 上下文分段估算（系统提示词 / 工具表 / user / assistant / 工具结果）；由 [refreshContext] 同时刷新。 */
    var contextBreakdown by mutableStateOf(Breakdown())
        private set

    /**
     * 三段常量估算（系统提示词 / 技能目录 / 工具表）的单槽缓存。
     *
     * 为什么这三段可以缓存：它们只由「提示词输入 + 工具表 + 压缩策略」决定，与消息无关，
     * 同一会话内基本恒定（唯一按分钟变化的是运行时快照里的「当前时间」一行）；
     * 而 user / assistant / toolResult 三段随消息变化，不进缓存。
     * 此前一次 refreshContext 里要装配两遍提示词（build 一次、skillSectionTokens 再一次）、
     * 再把全量工具表拼成一个大字符串算长度，且这三项在同一会话内恒定。
     *
     * 上界固定为一条：只保留最近一次成功签名的结果，签名一变即整条作废（不做多份缓存、不做淘汰队列）。
     * 键覆盖：提示词输入（含附加指令、覆盖提示词、planMode、Skill 目录、工作区、时间、目标）、
     * 工具表快照引用（含运行期动态增删）、压缩策略、摘要文本与 summaryUpTo。
     */
    private val breakdownConstants = BreakdownConstants()

    /** [breakdownConstants] 的键与值：任一键字段不同即重算，见 [breakdownConstantsOf]。 */
    private class BreakdownConstants {
        var valid = false
        var input: PromptInput? = null
        var tools: List<ToolSpec>? = null
        var policy: ContextPolicy? = null
        var summary: String = ""
        var summaryUpTo: Int = 0
        var systemTokens = 0
        var skillTokens = 0
        var toolTokens = 0
    }

    /** 一次请求视图的完整结果：水位快照 + 真正会发出去的那份消息列表 + 摘要与分界。 */
    private class RequestView(
        val snapshot: ContextSnapshot,
        val messages: List<ChatMessage>,
        val summary: String,
        val summaryUpTo: Int
    )

    /** 当前会话的摘要/压缩事件（时间正序，只读展示）；换会话与每次压缩动作后刷新。 */
    var contextEventList by mutableStateOf<List<ContextEvent>>(emptyList())
        private set

    /**
     * 最近一次请求的用量文本。
     *
     * 气泡中已内嵌「输入 / 输出」，该字段不渲染；保留仅为兼容旧数据。
     */
    /** 各会话最近一次请求的用量文本（气泡已内嵌，保留仅为兼容旧数据）。 */
    private val usageTexts = mutableStateMapOf<String, String>()

    /** 当前显示会话的那条用量文本。 */
    val usageText: String? get() = usageTexts[currentSessionId()]

    /**
     * 统计页的快照（轮数 / 步数 / token / 上下文水位）。
     *
     * 只有页面需要时才刷新：轮数与水位要遍历消息，不能每帧算，由 [refreshStats] 在进页面时算一次。
     */
    var stats by mutableStateOf(UsageStats())
        private set

    /** 本会话的时间账；换会话、收到 usage、回复收尾都会从会话记录重新读回。 */
    var sessionTiming by mutableStateOf(TimingSnapshot())
        private set

    /**
     * 洞察页专用时间账：只算自分支起的真实用量（分叉继承的那一段已经减掉）。
     *
     * 状态行需呈现「克隆会话」的观感（命中率、token 均继承），洞察页只报真实数据，
     * 两者口径不同，因此拆成两份快照。
     */
    var insightTiming by mutableStateOf(TimingSnapshot())
        private set

    /** 洞察页的提示词长度趋势（最近若干次回复的输入 tokens）；由 [refreshInsight] 刷新。 */
    var insightTrend by mutableStateOf<List<Int>>(emptyList())
        private set

    /**
     * 一条会话的回合账目：用量、回合起点、耗时与输出侧细分。
     *
     * 为什么搬进独立类：原来这些字段各只有一份、靠 turnSession() 指认归属；改成每条会话各跑
     * 一个回合（可并行）之后，归属只能由 sessionId 决定，多个回合同时记也不会互相覆盖。
     */
    private class TurnState {
        /**
         * 本轮（这一次回复）累计的 usage：[recordUsage] 每收到一次就累加，收尾时一次性写入本轮最后一条 assistant。
         *
         * 一轮内可能多次请求模型（每次工具调用后都需再次请求），气泡只显示整轮总量，
         * 因此先累计，待 [writeTurnUsage] 时再写入。
         */
        var promptTokens = 0
        var completionTokens = 0
        /** 本轮命中缓存的输入 tokens，以及服务端是否上报该项（未上报时面板整行不显示）。 */
        var cachedTokens = 0
        var cacheReported = false
        /** 本轮未缓存输入、缓存写入、推理 tokens：仅部分模型提供这几项数据。 */
        var uncachedInputTokens = 0
        var cacheWriteTokens: Int? = null
        var reasoningTokens: Int? = null
        /** 本轮使用的「提供方/模型」，在开始执行时固定，面板据此显示。 */
        var usageModel = ""

        /** 本回合从哪条消息开始（含）：收尾只在 [startIndex, 末尾] 里找本轮最后一条 assistant。 */
        var startIndex = 0

        /** 本次回复的模型 / 工具耗时（毫秒）：AgentLoop 收尾回调一次，[commitTiming] 后清零。 */
        var modelMillis = 0L
        var toolMillis = 0L

        /**
         * 本次回复的输出侧账目（首字等待 / 生成 / 三段细分 / 工具调用次数）。
         *
         * AgentLoop 在收尾时先回 onTiming、再回 onOutputTiming；[commitTiming] 在这之后，
         * 所以这里先攒着，落总账时一次写清。
         */
        var ttftMillis = 0L
        var genMillis = 0L
        var genTokens = 0
        var reasoningMillis = 0L
        var textMillis = 0L
        var toolArgMillis = 0L
        var toolCalls = 0

        /** 本轮起点（毫秒）：用于计算总账的活跃时长（一次回复的实际耗时）。 */
        var startedAt = 0L

        /** 本次回复已跑到的最大轮次（状态行「本次回复步数」的唯一来源，按会话各一份）。 */
        var steps = 0
    }

    // ---- 上下文摘要（滚动压缩） ----

    /** 设置页修改策略：限制到合法范围、落盘、立即重算快照（下一次请求使用新策略）。 */
    fun applyContextPolicy(p: ContextPolicy) {
        contextPolicy = ContextStore.normalize(p)
        ContextStore.save(appContext, contextPolicy)
        refreshContext()
        FileLog.log("context", "策略更新：" + contextPolicy.summary)
    }

    /**
     * 重算快照：估算的是「真正会发出去的那份请求视图」。
     * 有摘要就是 system(摘要) + summaryUpTo 之后的原文，没有摘要就是全量（摘要失败时按兜底轮数裁）。
     * 分母取当前 provider 与模型的上下文窗口（见 [currentWindowTokens]）；不另写估算器，直接复用 ContextCompactor.estimate。
     *
     * 只服务界面与统计（按**当前显示的会话**算）；压缩闸门按回合所属会话现算，见 [shouldSummarize]。
     */
    fun refreshContext() {
        applyContextSnapshot(null)
    }

    /**
     * 界面正在看的那条会话的水位快照（生成中切到别的会话时用）。
     *
     * 与 [refreshContext] 的区别只有落点：这里写 [displaySnapshot]，不动 [contextSnapshot]。
     * 原因：回合的压缩闸门读的是 contextSnapshot，若被显示会话的数字覆盖，闸门会按别人的水位判断。
     */
    fun refreshDisplayContext(sessionId: String) {
        applyContextSnapshot(sessionId)
    }

    /** 显示会话的水位快照；null 表示当前显示的就是回合/当前会话，界面直接用 [contextSnapshot]。 */
    var displaySnapshot by mutableStateOf<ContextSnapshot?>(null)
        private set

    /** 生成中切到别的会话后，界面该显示哪一份水位快照。 */
    fun snapshotFor(displaySessionId: String): ContextSnapshot {
        // 主快照由 refreshContext() 按当前会话算：显示的就是当前会话（或没有回合在跑）时直接用
        if (turns.isEmpty() || displaySessionId == currentSessionId()) return contextSnapshot
        val cached = displaySnapshot
        if (cached != null) return cached
        // 还没算过就地算一份（切换会话时会调 [refreshDisplayContext]，这里的兜底只为首帧不空）
        applyContextSnapshot(displaySessionId)
        return displaySnapshot ?: contextSnapshot
    }

    /** 按给定会话算一次请求视图快照：[displaySessionId] 为 null 时写主快照。 */
    private fun applyContextSnapshot(displaySessionId: String?) {
        val target = displaySessionId ?: currentSessionId()
        // 一次 refresh 只构造一次请求视图：分段估算直接复用这一份，不再自己重建一遍
        val view = resolveRequestView(target)
        if (displaySessionId == null) {
            contextSnapshot = view.snapshot
            // 分段估算在末尾同时刷新一次：便于判断水位主要由系统提示词还是消息历史占用
            refreshContextBreakdown(view.messages, view.summary, view.summaryUpTo)
        } else {
            displaySnapshot = view.snapshot
        }
    }

    /**
     * 当前 provider 与模型的上下文窗口；模型切换后下一次重算即生效。
     *
     * 取值顺序（用户覆盖 → 目录 → 1M 兜底）由 [ProviderCatalog.contextWindowOf] 统一决定，
     * 这里不再写第二套判断。
     */
    private fun currentWindowTokens(): Int =
        ProviderCatalog.contextWindowOf(ProviderStore.current(appContext), ApiConfig.loadModel(appContext))

    /**
     * 请求视图的唯一构造点：快照与分段估算都从这里取，一次调用只拼一份列表。
     *
     * 为什么把「快照」和「消息列表」一起返回：水位估算要遍历请求视图，分段估算要按角色累加同一份列表。
     * 此前两条路径各自 requestView 一次（同一份内容构造两遍），列表越长、消息越大，重复量越大。
     */
    private fun resolveRequestView(sessionId: String): RequestView {
        val list = messagesOf(sessionId)
        // 会话记录只查一次：contextSummary 与 lastSummaryAt 取自同一条记录，不会读到两次不同的快照
        val session = sessions().firstOrNull { it.id == sessionId }
        val summary = session?.contextSummary.orEmpty()
        val upTo = if (summary.isEmpty()) 0 else normalizedSummaryUpTo(sessionId, list)
        val start = requestStart(sessionId, summary, upTo, list)
        val request = requestView(start, summary, upTo, list)
        val tokens = ContextCompactor.estimate(request)
        val window = currentWindowTokens()
        val snapshot = ContextSnapshot(
            estimatedTokens = tokens,
            window = window,
            ratio = if (window > 0) tokens.toFloat() / window else 0f,
            coveredMessages = start,
            totalMessages = list.size,
            hasSummary = summary.isNotEmpty() && upTo > 0,
            lastSummaryAt = session?.lastSummaryAt ?: 0L
        )
        return RequestView(snapshot, request, summary, upTo)
    }

    /**
     * 请求视图的起点：已摘要覆盖到的下标，摘要失败时再被兜底裁轮往后推。
     *
     * refreshContext 与 refreshContextBreakdown 都从这里取，两处口径不会走偏。
     */
    private fun requestStart(
        sessionId: String,
        summary: String,
        upTo: Int,
        list: List<ChatMessage> = messagesOf(sessionId)
    ): Int {
        var start = upTo
        if (contextPolicy.enabled && sessionId in fallbackSessions) {
            start = maxOf(start, ContextCompactor.tailStartIndex(list, contextPolicy.fallbackKeepRounds))
        }
        return start
    }

    /** 真正会发出去的那份请求视图：摘要抬头 + 起点之后的原文（口径与 AgentLoop 一致）。 */
    private fun requestView(
        start: Int,
        summary: String,
        upTo: Int,
        list: List<ChatMessage> = messagesOf(currentSessionId())
    ): List<ChatMessage> {
        val request = ArrayList<ChatMessage>(list.size - start + 1)
        if (summary.isNotEmpty() && upTo > 0) {
            // 抬头和 AgentLoop 用同一个函数，保证估算口径与实际请求一致
            request.add(ChatMessage(role = "system", content = contextSummarySystemText(summary)))
        }
        for (i in start until list.size) request.add(list[i])
        return request
    }

    /**
     * 重算上下文分段估算：system / skill / tool 三段走 [breakdownConstantsOf] 的签名缓存，
     * user / assistant / toolResult 按角色拆分统计（它们随消息变化，不缓存）。
     * 各段相互独立，合计不保证等于水位（摘要抬头同时计入 system 与请求视图）。
     *
     * 这是对外的公开入口，调用方（设置页改完附加指令、洞察页）期望「按当前状态现算」，
     * 因此这里照旧重建一次请求视图；[refreshContext] 那条路径则直接复用已算好的那一份。
     */
    fun refreshContextBreakdown() {
        val id = currentSessionId()
        val summary = contextSummary
        val upTo = if (summary.isEmpty()) 0 else normalizedSummaryUpTo(id)
        val request = requestView(requestStart(id, summary, upTo), summary, upTo, messagesOf(id))
        contextBreakdown = breakdownOf(request, summary, upTo)
    }

    /**
     * 用已构造好的那一份请求视图刷新分段估算（[refreshContext] 专用，省掉重复构造）。
     *
     * [summary] 与 [summaryUpTo] 必须与 [request] 同源（都来自同一次 [resolveRequestView]），
     * 否则摘要段与实际请求视图会错位。
     */
    private fun refreshContextBreakdown(request: List<ChatMessage>, summary: String, summaryUpTo: Int) {
        contextBreakdown = breakdownOf(request, summary, summaryUpTo)
    }

    /**
     * 按给定请求视图算一次分段估算（不经缓存的消息段）。
     *
     * 两个来源共用这一份：公开入口自己构造请求视图，[refreshContext] 复用 [resolveRequestView] 的那一份。
     * 口径必须只写一次——两处各写一遍时，system 是否减去 skill、摘要抬头算不算 system 都会慢慢走偏。
     */
    private fun breakdownOf(request: List<ChatMessage>, summary: String, upTo: Int): Breakdown {
        val summaryText = if (summary.isNotEmpty() && upTo > 0) summary else ""
        // planMode 由 promptInput() 自带（与 AgentLoop 同源）；摘要单独计量，避免将摘要计入提示词段
        // 三段落成局部值再往下走：缓存对象是同一个实例，先取值可避免后续任何重入把它改写
        val constants = breakdownConstantsOf(summary, upTo)
        val systemTokens = constants.systemTokens
        val skillTokens = constants.skillTokens
        val toolTokens = constants.toolTokens
        val summaryTokens = if (summaryText.isBlank()) {
            0
        } else {
            ContextCompactor.estimateText(contextSummarySystemText(summaryText))
        }
        var userTokens = 0
        var assistantTokens = 0
        var toolResultTokens = 0
        for (message in request) {
            when (message.role) {
                // 摘要抬头已计入 system 段，此处跳过 system 以免重复
                "user" -> userTokens += ContextCompactor.estimate(message)
                "assistant" -> assistantTokens += ContextCompactor.estimate(message)
                "tool" -> toolResultTokens += ContextCompactor.estimate(message)
                else -> Unit
            }
        }
        return Breakdown(
            systemTokens = systemTokens,
            skillTokens = skillTokens,
            summaryTokens = summaryTokens,
            toolTokens = toolTokens,
            userTokens = userTokens,
            assistantTokens = assistantTokens,
            toolResultTokens = toolResultTokens
        )
    }

    /**
     * 三段常量的取值入口：签名一致直接返回上次的结果，不一致才重新装配。
     *
     * 一次 refreshContext 里原来要做的事（同一会话内全是常量，却每次都重做）：
     * ① `PromptBuilder.build(promptInput(), 当前窗口)` 装配整份提示词；② `skillSectionTokens(promptInput())`
     * 用同一份输入再装配一遍；③ `registry().specs()` 把全表工具声明拼成一个大字符串再逐字符估算。
     * 现在只在签名变化时做一次，其余情况直接取三个整数。
     *
     * 键的三段来源：
     * - [PromptInput]（数据类，逐字段比较）：覆盖附加指令、覆盖提示词、planMode、Skill 目录、
     *   工作区、权限档、设备版本、当前时间与目标——它们正是 build 与 skillSectionTokens 的全部入参；
     * - 工具表按**快照引用**比较：`specs()` 返回的是注册表里那份不可变列表，注册 / 注销时整体换新引用
     *   （见 ToolRegistry.register / unregister），因此 `===` 等价于「工具集没变」，且不用逐条比全表声明；
     * - 压缩策略、摘要文本与 summaryUpTo：这三项目前不参与三段常量的计算（摘要单独计量、策略只影响起点），
     *   仍纳入签名是为了让「键覆盖所有可能影响这三段的输入」成为一条可审计的规则：
     *   将来若把摘要并进 system 段，缓存不会给出陈旧值，代价只是压缩后多算一次。
     */
    private fun breakdownConstantsOf(summary: String, summaryUpTo: Int): BreakdownConstants {
        val input = promptInput()
        val specs = registry().specs()
        val cache = breakdownConstants
        if (cache.valid &&
            cache.input == input &&
            cache.tools === specs &&
            cache.policy == contextPolicy &&
            cache.summary == summary &&
            cache.summaryUpTo == summaryUpTo
        ) {
            return cache
        }
        val promptOnly = PromptBuilder.build(input, currentWindowTokens())
        val skillTokens = PromptBuilder.skillSectionTokens(input)
        val systemTokens = ((promptOnly?.let { ContextCompactor.estimateText(it) } ?: 0) - skillTokens)
            .coerceAtLeast(0)
        // 工具表按 name、描述与参数 JSON 估算；不构造 JSON 可避免参数非法导致异常。
        // 工具表与真实请求同源（见 ToolRegistry.specs 的说明），估算才不会偏
        val toolTokens = if (specs.isEmpty()) {
            0
        } else {
            ContextCompactor.estimateText(
                specs.joinToString("\n") { it.name + "\n" + it.description + "\n" + it.parametersJson }
            )
        }
        cache.valid = true
        cache.input = input
        cache.tools = specs
        cache.policy = contextPolicy
        cache.summary = summary
        cache.summaryUpTo = summaryUpTo
        cache.systemTokens = systemTokens
        cache.skillTokens = skillTokens
        cache.toolTokens = toolTokens
        return cache
    }

    /**
     * 手动立即压缩（设置页 / 长按按钮）。流式回复中不允许：两路请求抢同一个会话没有意义。
     * 结果通过 [onDone] 回主线程：true = 摘要成功，false = 没做或失败（已退兜底）。
     */
    fun summarizeNow(sessionId: String, onDone: (Boolean) -> Unit = {}, force: Boolean = false) {
        if (isTurnRunning(sessionId)) {
            FileLog.log("context", "正在生成回复，手动压缩先跳过")
            onDone(false)
            return
        }
        startCompaction(sessionId, onDone, force)
    }

    /**
     * 执行压缩（不检查是否正在流式输出）。
     *
     * 溢出恢复必须在流式输出过程中调用：该轮已被提供方按上下文超限拒绝，不压缩则无法重发；
     * 「两路请求争用同一会话」仅对用户手动压缩成立。
     */
    private fun startCompaction(sessionId: String, onDone: (Boolean) -> Unit, force: Boolean) {
        if (!contextPolicy.enabled && !force) {
            FileLog.log("context", "摘要开关关着且未强制，手动压缩跳过")
            onDone(false)
            return
        }
        refreshContext()
        setActivity(sessionId, "正在压缩上下文…")
        // 每次发起都换一个令牌：上一次尚未收尾的任务因此判定为过期（见 [compactionTokens]）
        val token = ++compactionSeq
        compactionTokens[sessionId] = token
        val stillWanted = { isCompactionCurrent(sessionId, token) }
        // LAZY 再启动：先登记 job 再开跑，避免协程在登记前就结束而留下过期引用
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var ok = false
            try {
                ok = try {
                    runSummary(sessionId, stillWanted)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 手动路径同样不应抛出：置兜底标记，请求视图退化为最近几轮
                    if (stillWanted()) {
                        fallbackSessions.add(sessionId)
                        refreshContext()
                        recordCompressFallback(sessionId, "手动压缩异常：" + (e.message ?: e.javaClass.simpleName))
                    }
                    FileLog.log("context", "手动压缩异常，退回兜底：" + e)
                    false
                }
                // 回合已中止（或已被新一次压缩取代）时不得写盘：本次结果已不属于任何人
                if (stillWanted()) {
                    persistAll()
                } else {
                    FileLog.log("context", "压缩结果已过期，跳过落盘：" + sessionId)
                }
            } finally {
                // 只清理自己发起的这次：过期的任务不得清掉下一回合的「正在压缩上下文…」
                if (stillWanted()) {
                    setActivity(sessionId, null)
                    compactionTokens.remove(sessionId)
                    compactionJobs.remove(sessionId)
                }
                // 回调必须恰好一次：溢出恢复以它决定要不要重发同一轮
                onDone(ok)
            }
        }
        compactionJobs[sessionId] = job
        job.start()
    }

    /**
     * AgentLoop 的溢出恢复回调：压缩一次上下文，成功后允许重发同一轮。
     *
     * summarizeNow 为回调式 API，任一分支遗漏回调都会使本轮永久挂起；超时最坏仅本次未压缩成功，
     * AgentLoop 会将提供方原文返回给用户。此处走 [startCompaction] 以避开「流式中不压缩」的限制。
     */
    suspend fun onOverflowCompaction(sessionId: String): Boolean =
        withTimeoutOrNull(OVERFLOW_COMPACT_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                startCompaction(
                    sessionId = sessionId,
                    onDone = { ok -> if (cont.isActive) cont.resume(ok) },
                    force = true
                )
            }
        } ?: false

    /** 清除本会话摘要：请求视图恢复全量（旧消息本来就都在，不需要恢复任何内容）。 */
    fun clearContextSummary() {
        if (isStreaming()) return
        val id = currentSessionId()
        fallbackSessions.remove(id)
        // 清除前的分界需留存记录：该条清除后即不存在，事件中需记录当时压缩至何处
        val boundary = sessions().firstOrNull { it.id == id }?.summaryUpTo ?: 0
        writeSessions(sessions().map {
            if (it.id == id) it.copy(contextSummary = "", summaryUpTo = 0, lastSummaryAt = 0L) else it
        })
        persistCurrent()
        persistAll()
        refreshContext()
        recordContextEvent(id, kind = ContextEventKind.CLEAR, boundary = boundary)
        FileLog.log("context", "已清除会话 " + id + " 的摘要，恢复全量请求视图")
    }

    /** 重读当前会话的上下文事件：列表是只读展示，整份替换即可。 */
    private fun reloadContextEvents() {
        contextEventList = ContextEventStore.load(appContext, currentSessionId())
    }

    /**
     * 记一条上下文事件并立刻刷新列表。
     *
     * 为什么写完马上重读：事件是给人排查用的，用户点完「立即压缩」就该在页面上看到这一条，
     * 待其切换会话再切回后才出现，等同于提示「本次压缩未记录」。
     */
    private fun recordContextEvent(
        sessionId: String,
        kind: ContextEventKind,
        ok: Boolean = true,
        fromMessages: Int = 0,
        foldedMessages: Int = 0,
        boundary: Int = 0,
        keptRounds: Int = 0,
        note: String = ""
    ) {
        val at = System.currentTimeMillis()
        ContextEventStore.append(
            appContext,
            sessionId,
            ContextEvent(
                at = at,
                kind = kind,
                ok = ok,
                fromMessages = fromMessages,
                foldedMessages = foldedMessages,
                boundary = boundary,
                keptRounds = keptRounds,
                note = note
            )
        )
        // 流水与台账同一次调用产生，避免两套口径：台账给设置页看 50 条，流水供检索与取证。
        // 区间取「本次动作涉及的原文」——压缩与兜底是被新遮蔽的一段，清空取它清掉的整段摘要覆盖范围；
        // 预览与锚点取区间内最后一条有正文的消息，检索时据此定位「这次动作落在哪段话之后」。
        val list = messagesOf(sessionId)
        val from = (if (kind == ContextEventKind.CLEAR) 0 else boundary - foldedMessages)
            .coerceAtLeast(0)
            .coerceAtMost(list.size)
        val to = boundary.coerceIn(from, list.size)
        var chars = 0
        var anchor: ChatMessage? = null
        var anchorIndex = -1
        for (i in from until to) {
            val message = list[i]
            chars += message.content.length
            if (message.content.isNotBlank()) {
                anchor = message
                anchorIndex = i
            }
        }
        val raw = anchor?.content?.takeIf { it.isNotBlank() } ?: note
        val preview = raw.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ')
            .trim()
            .take(ContextArchiveStore.PREVIEW_CHARS)
        ContextArchiveStore.append(
            appContext,
            sessionId,
            ContextFlowDraft(
                at = at,
                kind = kind.name.lowercase(),
                role = anchor?.role.orEmpty(),
                tool = anchor?.toolName.orEmpty(),
                ok = ok,
                from = from,
                to = to,
                chars = chars,
                preview = preview,
                ref = anchorIndex
            )
        )
        reloadContextEvents()
    }

    /**
     * 压缩失败 → 退兜底：两条事件一起记。
     *
     * 为什么分两条：失败原因是「这次没压成」，兜底窗口是「没压成之后发的是什么」，
     * 合并为一条则无法按类型分别过滤，页面也无法明确说明。
     */
    private fun recordCompressFallback(sessionId: String, reason: String) {
        // 失败事件也要带上兜底轮数：描述行要写「已退回最近 N 轮」，不传就渲染成 0 轮
        recordContextEvent(
            sessionId = sessionId,
            kind = ContextEventKind.COMPRESS,
            ok = false,
            keptRounds = contextPolicy.fallbackKeepRounds,
            note = reason
        )
        recordContextEvent(
            sessionId = sessionId,
            kind = ContextEventKind.FALLBACK,
            keptRounds = contextPolicy.fallbackKeepRounds
        )
    }

    /**
     * 这次摘要要覆盖到哪：逐字保留区的起点（user 边界）。
     *
     * 保留区的口径按 DSH：优先级是「逐字保留预算（(W−O)×retainRatio 或绝对 token）」，
     * 同时不能低于 fallbackKeepRounds 轮；W 取当前 provider 与模型的窗口（见 [currentWindowTokens]），
     * O 为 0——对话请求不设 max_tokens，与请求口径一致。
     */
    private fun summaryBoundary(sessionId: String): Int =
        ContextCompactor.retainStart(
            messagesOf(sessionId),
            contextPolicy,
            windowTokens = currentWindowTokens()
        )

    /**
     * 任一会话「整份请求」的分段估算：与洞察页同源（[requestFor] + [breakdownOf]）。
     *
     * 并行回合时 [sessionId] 可能不是界面显示的那条，因此正文优先取内存已载入的那份，
     * 未载入才回落落盘记录，不能只读 [messages]。
     */
    private fun requestBreakdownOf(sessionId: String): Breakdown? {
        val session = sessions().firstOrNull { it.id == sessionId } ?: return null
        val all = loadedMessages()[sessionId] ?: session.messages
        val summary = session.contextSummary
        val upTo = if (summary.isEmpty()) 0 else validSummaryUpTo(all, session.summaryUpTo)
        return breakdownOf(requestFor(all, summary, upTo), summary, upTo)
    }

    /**
     * 双触发闸门（或关系）：
     * ① 整份请求估算 tokens / 上下文窗口 ≥ triggerRatio；
     * ② 自上次摘要后新增 user 消息数 ≥ triggerCount（可关）。
     * 前提是「分界确实前移」：无可摘要内容时不触发，避免空转并重复调用模型；
     * 稳定层本身已超窗口时不触发（裁历史压不进窗口），只记一行日志交给超限兜底。
     *
     * 水位与洞察页同口径（整份请求：提示词＋技能＋摘要＋工具表＋三类消息），
     * 按传入的 [sessionId] 现算，不读 [contextSnapshot]：主快照属于界面显示的那条会话，
     * 并行时若拿来判断，A 的回合会按 B 的水位决定压不压。
     */
    fun shouldSummarize(sessionId: String): Boolean {
        val policy = contextPolicy
        if (!policy.enabled) return false
        val window = currentWindowTokens()
        if (window <= 0) return false
        val breakdown = requestBreakdownOf(sessionId) ?: return false
        // 稳定层（提示词+技能+摘要抬头+工具表）本身已超出窗口时，裁历史不可能压进窗口，
        // 本次跳过摘要，交给既有的超限兜底路径，避免每次都做一次注定失败的摘要请求。
        val stableTokens = breakdown.systemTokens + breakdown.skillTokens +
            breakdown.summaryTokens + breakdown.toolTokens
        if (stableTokens >= window) {
            FileLog.log("context", "稳定层超出窗口：" + stableTokens + "/" + window)
            return false
        }
        val boundary = summaryBoundary(sessionId)
        val covered = normalizedSummaryUpTo(sessionId)
        if (boundary <= covered) return false
        // 水位与洞察页同口径：整份请求估算（提示词+技能+摘要+工具表+三类消息）/ 当前窗口
        if (breakdown.totalTokens.toFloat() / window >= policy.triggerRatio) return true
        if (policy.triggerByCount) {
            // 这条即将发出的 user 消息已在起跑前进入正文（见 SendController.startTurn），
            // 直接按现有列表数，不再额外 +1
            var count = 0
            val list = messagesOf(sessionId)
            for (i in covered until list.size) if (list[i].role == "user") count++
            if (count >= policy.triggerCount) return true
        }
        return false
    }

    /**
     * 摘要目标：请求通道与模型。
     *
     * `summaryModel` 的取值有三种：空串（跟随当前对话模型，复用主请求通道）、
     * `providerId|model`（设置页选的固定档，Key 与端点必须跟着那个提供商走）、
     * 裸模型名（旧版本落盘的值，仍按当前 provider 解释）。
     * 配置被删、Key 清空或值损坏时回落到当前对话模型——摘要只是旁路动作，不该因此失败。
     */
    private fun summaryTarget(): Pair<LlmProvider, String> {
        val raw = contextPolicy.summaryModel.trim()
        if (raw.isEmpty()) return provider() to modelName()
        val cut = raw.indexOf('|')
        if (cut <= 0) return provider() to raw
        val providerId = raw.substring(0, cut)
        val model = raw.substring(cut + 1).trim()
        val cfg = ProviderStore.load(appContext).firstOrNull { it.id == providerId }
        if (cfg == null || cfg.apiKey.isBlank() || model.isEmpty()) {
            FileLog.log("context", "摘要模型不可用（" + raw + "），回落到当前模型")
            return provider() to modelName()
        }
        return ProviderFactory.create(cfg, appContext) to model
    }

    /**
     * 跑一次摘要（与上一条摘要融合成新的）：
     * 成功 → 写回会话三字段并落盘；失败/超时/空结果 → 只置兜底标记，主请求照常发。
     *
     * [stillWanted] 是生命周期校验：压缩在独立协程里跑时，回合可能已被用户中止，
     * 此刻既不能写会话字段、也不能记事件（两者都落盘）。写盘前一律复核，过期即放弃本次结果。
     */
    suspend fun runSummary(
        sessionId: String,
        stillWanted: () -> Boolean = { true }
    ): Boolean {
        val policy = contextPolicy
        val list = messagesOf(sessionId)
        val boundary = summaryBoundary(sessionId)
        val covered = normalizedSummaryUpTo(sessionId, list)
        if (boundary <= covered) {
            // 消息数量不足（或已全部被摘要覆盖）：没有可摘要的部分，不额外消耗一次请求
            FileLog.log("context", "没有可摘要的部分（分界 " + boundary + " ≤ 已覆盖 " + covered + "）")
            return false
        }

        // 摘要前缀与主请求共用同一套工具配对清洗：分界两侧的 assistant(tool_calls) 与 tool 结果
        // 可能因回合中断、插话落在结果之前或工具组只回来一部分而不成组；原样重放会被服务端以
        // HTTP 400「assistant message with 'tool_calls' must be followed by tool messages」拒绝。
        // 先按整轮把区间末端对齐到完整轮次，再对区间做一次与主请求视图同口径的清洗。
        val aligned = ContextCompactor.summaryEndAligned(list, covered, boundary)
        val end = if (aligned > covered) aligned else boundary
        val rangeView = list.subList(covered, end).sanitizeToolPairing()
        val dropped = (end - covered) - rangeView.size
        if (end != boundary || dropped > 0) {
            FileLog.log(
                "context",
                "摘要区间清洗：分界 " + boundary + " → " + end + "（尾部未闭合的工具组按整轮移出 " +
                    (boundary - end) + " 条），另丢弃 " + dropped +
                    " 条孤立 tool 或结果不完整的 assistant(tool_calls) 组"
            )
        }
        if (rangeView.isEmpty()) {
            FileLog.log("context", "摘要区间清洗后为空（" + covered + "–" + end + "），本次跳过")
            return false
        }

        val previous = summaryOf(sessionId)
        // 首次压缩前，主请求视图还没有折叠过长工具输出（折叠只在「已有摘要」或兜底时生效）；
        // 此时摘要前缀若折叠，字节就与主请求对不上，缓存从第一条差异处失效。
        val replayPrune = previous.isNotBlank()
        // 摘要请求复用主请求的缓存前缀：把主请求从 system 到分界处的字节**原样重放**，
        // 只把「请压缩」作为最后一条 user 消息追加。system / 工作区指令 / 已有检查点 / 工具表少给或换了
        // 顺序，缓存就断在那一处，摘要调用就从「几乎全命中」退化成「付一整份输入」。
        val prefix = ArrayList<ChatMessage>(rangeView.size + 4)
        PromptBuilder.buildStable(promptInput())?.let {
            prefix.add(ChatMessage(role = "system", content = it))
        }
        AgentInstructions.load(workspaceRoot())?.let {
            prefix.add(
                ChatMessage(
                    role = "user",
                    content = "<system-reminder>Instructions from: " + it.displayPath +
                        "\n\n" + it.text + "</system-reminder>"
                )
            )
        }
        if (previous.isNotBlank()) {
            prefix.add(ChatMessage(role = "user", content = PromptBuilder.checkpointText(previous)))
        }
        for (message in rangeView) {
            // 恢复标记（origin=recovery）主请求视图从不重放，摘要前缀也不得带上，
            // 否则从该条起字节分叉，摘要调用拿不到主请求的热缓存。
            if (message.role == "user" && message.origin == ORIGIN_RECOVERY) continue
            // 与主请求同一口径：待压区间里的超长工具输出先折中段，再喂给摘要器。
            // 摘要器要的是「读懂再压成几段话」，中段原始输出进不了摘要正文，折掉只省不亏；
            // 折叠形态与压缩后的请求视图一致，压完那一轮拼出来的前缀才对得上。
            prefix.add(if (replayPrune) ToolResultPruner.pruneMessage(message) else message)
            if (message.role == "user" &&
                message.runtimeSnapshot.startsWith(PromptBuilder.SNAPSHOT_MARKER)
            ) {
                // 运行状态块在主请求里是单独一条 user 消息，重放时也必须补上，否则那一段字节对不上
                prefix.add(ChatMessage(role = "user", content = message.runtimeSnapshot))
            }
        }
        val startedAt = System.currentTimeMillis()
        val target = summaryTarget()
        // 摘要走独立模型时，服务端缓存天然不与主对话共享：先记一行，便于核对「本应命中却未命中」
        if (target.second != modelName()) {
            FileLog.log(
                "context",
                "摘要使用独立模型，本次不期望缓存命中（摘要=" + target.second + "，主对话=" + modelName() + "）"
            )
        }
        val text = ContextSummarizer.summarize(
            provider = target.first,
            model = target.second,
            previous = previous,
            prefix = prefix,
            tools = registry().specs(),
            // 摘要输出上限随当前模型的窗口缩放：小窗口模型不能按 1M 的 2% 给输出留位
            maxTokens = ContextSummarizer.maxOutputTokens(currentWindowTokens())
        )

        if (text.isNullOrBlank()) {
            // 失败兜底：请求视图仅发送最近 fallbackKeepRounds 轮，绝不阻塞，也不影响主请求。
            // 过期任务连兜底标记也不写：下一回合不该继承一次「不属于它」的失败。
            // isActive 一并校验：直接跑在回合协程里的压缩被取消后同样不得提交。
            if (!currentCoroutineContext().isActive || !stillWanted()) {
                FileLog.log("context", "摘要结果已过期（已中止或已被取代），跳过兜底标记：" + sessionId)
                return false
            }
            fallbackSessions.add(sessionId)
            refreshContext()
            recordCompressFallback(
                sessionId,
                "摘要结果为空（" + (System.currentTimeMillis() - startedAt) + "ms）"
            )
            FileLog.log(
                "context",
                "摘要失败（" + (System.currentTimeMillis() - startedAt) + "ms），兜底只发最近 " +
                    policy.fallbackKeepRounds + " 轮"
            )
            return false
        }

        // 写盘前最后一次复核：回合已中止时，这份摘要不得覆盖会话字段
        if (!currentCoroutineContext().isActive || !stillWanted()) {
            FileLog.log("context", "摘要结果已过期（已中止或已被取代），跳过写回：" + sessionId)
            return false
        }

        // 摘要必须真的比被遮蔽的原文小：否则这次压缩是负收益——多花一次请求，水位反而升高，
        // 下一轮还要再压一次。DSH 同样把「摘要 token 数不小于被遮蔽区间」判为失败。
        // 口径与分段估算一致：摘要正文 vs 本次进摘要的原文区间。
        val summaryTokens = ContextCompactor.estimateText(text)
        val shadowedTokens = ContextCompactor.estimate(rangeView)
        if (summaryTokens >= shadowedTokens) {
            // 与「摘要为空」同一条兜底路径：不写 contextSummary / summaryUpTo / lastSummaryAt
            if (!currentCoroutineContext().isActive || !stillWanted()) {
                FileLog.log("context", "摘要未缩小但结果已过期（已中止或已被取代），跳过兜底标记：" + sessionId)
                return false
            }
            fallbackSessions.add(sessionId)
            refreshContext()
            recordCompressFallback(
                sessionId,
                "摘要未缩小：" + summaryTokens + " tokens ≥ 原文 " + shadowedTokens + " tokens"
            )
            FileLog.log(
                "context",
                "摘要未缩小：摘要 " + summaryTokens + " tokens ≥ 原文 " + shadowedTokens +
                    " tokens，按失败处理（" + (System.currentTimeMillis() - startedAt) + "ms），兜底只发最近 " +
                    policy.fallbackKeepRounds + " 轮"
            )
            return false
        }
        fallbackSessions.remove(sessionId)
        val now = System.currentTimeMillis()
        writeSessions(sessions().map {
            if (it.id == sessionId) {
                it.copy(contextSummary = text, summaryUpTo = end, lastSummaryAt = now)
            } else {
                it
            }
        })
        // 先把三字段写进会话表，再 persistCurrent：后者只覆盖 messages/updatedAt，字段保得住
        persistCurrent()
        refreshContext()
        // 记一条压缩事件：fromMessages 是压缩前的消息数，foldedMessages 与分界同口径（分界即折叠条数）
        recordContextEvent(
            sessionId = sessionId,
            kind = ContextEventKind.COMPRESS,
            ok = true,
            fromMessages = list.size,
            foldedMessages = end,
            boundary = end
        )
        FileLog.log(
            "context",
            "摘要完成：" + rangeView.size + " 条原文 → " + text.length + " 字，分界 " + end +
                "（前缀 " + prefix.size + " 条，含 system/指令/旧检查点）"
        )
        return true
    }

    /** 给 AgentLoop 的视图信息：摘要文本 + 分界 + 兜底标记；分界失效就当作没有摘要（发全量最安全）。 */
    fun summaryState(sessionId: String): ContextSummaryState {
        val summary = summaryOf(sessionId)
        if (summary.isEmpty()) return ContextSummaryState(fallback = sessionId in fallbackSessions)
        val upTo = normalizedSummaryUpTo(sessionId)
        if (upTo <= 0) return ContextSummaryState(fallback = sessionId in fallbackSessions)
        return ContextSummaryState(text = summary, upTo = upTo, fallback = sessionId in fallbackSessions)
    }

    /** 落盘的 summaryUpTo 只有在「是 user 消息边界、且在范围内」时才算数；校验规则见 [validSummaryUpTo]。 */
    private fun normalizedSummaryUpTo(
        sessionId: String,
        list: List<ChatMessage> = messagesOf(sessionId)
    ): Int {
        val saved = sessions().firstOrNull { it.id == sessionId }?.summaryUpTo ?: 0
        return validSummaryUpTo(list, saved)
    }

    // ---- 统计与时间账 ----

    /**
     * 刷新统计里需要遍历消息才得出的那几项（供统计页打开时调用一次）。
     *
     * 上下文水位的口径：真正发给模型的那份请求视图（摘要 + 最近若干轮原文），
     * 就是 refreshContext() 算出的 contextSnapshot.estimatedTokens：界面上的全量历史不算在内；
     * 分母取当前 provider 与模型的上下文窗口（见 [currentWindowTokens]）。不另写估算器。
     */
    fun refreshStats(sessionId: String = currentSessionId()) {
        refreshContext()
        // 总账在内存中读取一次即可（重复调用 load 为空操作）；同时覆盖「进程刚启动尚未读盘」的情况
        UsageLedger.load(appContext)
        val ledger = UsageLedger.snapshot()
        // 本会话累计的唯一来源是会话记录本身（重启后 stats 为空，必须从会话记录读回）
        val session = sessions().firstOrNull { it.id == sessionId }
        // 分叉会话克隆了父会话的记录：这里报的是洞察页口径，只算自分支起的真实用量，
        // 所以统一减掉分叉时继承的基线（普通会话基线是 0，减 0 等于不减）
        val inherited = session?.inheritedUsage ?: InheritedUsage()
        stats = stats.copy(
            // X06：轮数统一读会话字段（回合收尾累计，重启后仍在）；字段为 0（旧数据/极端态）时
            // 回退到消息派生，显示效果与旧版一致
            rounds = session?.turns?.takeIf { it > 0 }
                ?: messagesOf(sessionId).count { it.role == "user" },
            // 本次回复步数按会话取：并行时别的会话的步数不该出现在这一条上
            steps = turns[sessionId]?.steps ?: 0,
            totalPromptTokens = ((session?.promptTokens ?: 0) - inherited.promptTokens).coerceAtLeast(0),
            totalCompletionTokens = ((session?.completionTokens ?: 0) - inherited.completionTokens)
                .coerceAtLeast(0),
            totalRequests = ((session?.requests ?: 0) - inherited.requests).coerceAtLeast(0),
            contextTokens = contextSnapshot.estimatedTokens,
            contextWindow = currentWindowTokens(),
            // 全局历史总账：只增不减，删会话 / 归档 / 清工作区都不动它
            globalPromptTokens = ledger.totalPromptTokens,
            globalCompletionTokens = ledger.totalCompletionTokens,
            globalRequests = ledger.totalRequests,
            todayPromptTokens = ledger.todayPromptTokens,
            todayCompletionTokens = ledger.todayCompletionTokens,
            todayRequests = ledger.todayRequests,
            firstUsedDate = UsageLedger.dateText(ledger.firstUsedAt)
        )
    }

    /**
     * 换了会话（切换 / 新建 / 删除 / 工作区跳转 / 回滚）后统计跟着换：
     * 累计与请求次数从该会话自身的字段读取（不清零，切换离开后返回仍可接续）；
     * 「本次回复步数」和「最近一次用量」归零，轮数与水位按新消息重算。
     */
    fun resetStats(sessionId: String) {
        // 整体换一个新快照：steps / last* 归零；
        // 累计与请求次数由 refreshStats 从当前会话字段读取（不执行清零）
        // 摘要失败的兜底标记是「上一份会话」的状态（回滚也会走到这里），换会话必须清掉，
        // 否则会将其他会话的历史同样裁剪为最近几轮
        fallbackSessions.remove(sessionId)
        // 这条会话自己还有回合在跑时：它的「本次回复步数」与最近一次用量不能被这里清零
        // （commitSteps 收尾时读的就是该会话回合上的 steps，last* 由 writeTurnUsage 补进气泡）
        val running = turns[sessionId]
        stats = if (running == null) {
            UsageStats()
        } else {
            UsageStats(
                steps = running.steps,
                lastPromptTokens = stats.lastPromptTokens,
                lastCompletionTokens = stats.lastCompletionTokens
            )
        }
        // refreshStats 内部会调 refreshContext，水位与覆盖条数一起重算
        refreshStats(sessionId)
        // 显示会话自己就有回合在跑时，主快照就是它的；反之另存一份显示快照，不覆盖回合正在用的数字
        if (isTurnRunning(sessionId) && sessionId != currentSessionId()) {
            refreshDisplayContext(currentSessionId())
        } else {
            displaySnapshot = null
        }
        // 时间账也是「这条会话」的：换会话必须从会话记录重新读，不能把上一条的耗时带过来
        syncSessionTiming()
        // 计划与目标同样按会话存储：切换后需替换为该会话的数据，否则计划页会显示上一会话的计划
        reloadSessionDocs()
        // 上下文事件同样按会话存储：切换后应显示该会话自身的压缩记录
        reloadContextEvents()
    }

    /**
     * 把「本次回复步数」加进本会话累计与全局总账，每次回复结束只调一次
     * （onRound 每轮都会回调，在该回调中累加会重复计）。
     */
    fun commitSteps(sessionId: String) {
        val steps = turnOf(sessionId).steps
        if (steps <= 0) return
        // 本会话累计步数：落进 sessions.json 的会话记录
        writeSessions(sessions().map {
            if (it.id == sessionId) it.copy(steps = it.steps + steps) else it
        })
        UsageLedger.addSteps(appContext, steps)
    }

    /**
     * 把本次回复的时间账加进会话累计，一次回复只加一次（跟 [commitSteps] 同一个位置）。
     *
     * X06：回合收尾同时把「本轮轮数」（追加过用户消息才计，[turnCounts]）与「本轮墙钟」
     * 折进会话字段（turns / wallMs）——重启后累计仍在，界面统一从字段读，不再从消息派生。
     *
     * 写入后立刻同步 [sessionTiming]：面板读的是这个快照，等下一次切会话才刷新会让用户误以为数字未变化。
     */
    fun commitTiming(sessionId: String, turnCounts: Boolean = true) {
        val turn = turnOf(sessionId)
        val model = turn.modelMillis
        val tool = turn.toolMillis
        // 本轮输出 tokens 在 writeTurnUsage 之后仍然留着（计数器要到下一次提问才清零），
        // 所以这里能把它和本轮耗时配成一对落进会话记录，供「输出速度」使用
        val lastOutput = turn.completionTokens
        val active = if (turn.startedAt > 0L) {
            (System.currentTimeMillis() - turn.startedAt).coerceAtLeast(0L)
        } else {
            0L
        }
        turn.modelMillis = 0
        turn.toolMillis = 0
        // 总账按天：一次回复一次，把六段耗时、活跃时长与工具次数一起记进去
        UsageLedger.recordTiming(
            appContext,
            modelMs = model,
            toolMs = tool,
            activeMs = active,
            ttftMs = turn.ttftMillis,
            genMs = turn.genMillis,
            reasoningMs = turn.reasoningMillis,
            textMs = turn.textMillis,
            toolArgMs = turn.toolArgMillis,
            genTokens = turn.genTokens,
            toolCalls = turn.toolCalls
        )
        turn.ttftMillis = 0L
        turn.genMillis = 0L
        turn.genTokens = 0
        turn.reasoningMillis = 0L
        turn.textMillis = 0L
        turn.toolArgMillis = 0L
        turn.toolCalls = 0
        turn.startedAt = 0L
        if (model > 0 || tool > 0 || turnCounts || active > 0) {
            writeSessions(sessions().map {
                if (it.id == sessionId) {
                    it.copy(
                        modelMillis = it.modelMillis + model,
                        toolMillis = it.toolMillis + tool,
                        lastTurnModelMillis = model,
                        lastTurnCompletionTokens = lastOutput,
                        // X06：轮数与墙钟随回合收尾折进会话字段
                        turns = it.turns + (if (turnCounts) 1 else 0),
                        wallMs = it.wallMs + active
                    )
                } else {
                    it
                }
            })
        }
        syncSessionTiming()
    }

    /**
     * X06：回滚 / 删除消息 / 编辑重发之后，按剩余消息重算轮数字段。
     *
     * 轮数累计是「回合收尾 +1」，截断路径必须反向修正，否则回滚后状态行仍显示旧的轮数。
     */
    fun recountTurns(sessionId: String) {
        val count = messagesOf(sessionId).count { it.role == "user" }
        writeSessions(sessions().map {
            if (it.id == sessionId && it.turns != count) it.copy(turns = count) else it
        })
    }

    /** 从当前会话记录读回时间账（本会话累计耗时 + 累计输出 tokens）。 */
    fun syncSessionTiming() {
        val session = sessions().firstOrNull { it.id == currentSessionId() }
        sessionTiming = TimingSnapshot(
            modelMillis = session?.modelMillis ?: 0L,
            toolMillis = session?.toolMillis ?: 0L,
            promptTokens = session?.promptTokens ?: 0,
            completionTokens = session?.completionTokens ?: 0,
            lastTurnModelMillis = session?.lastTurnModelMillis ?: 0L,
            lastTurnOutputTokens = session?.lastTurnCompletionTokens ?: 0,
            cacheHitTokens = session?.cacheHitTokens ?: 0,
            cacheMissTokens = session?.cacheMissTokens ?: 0,
            cacheWriteTokens = session?.cacheWriteTokens ?: 0,
            ttftMillis = session?.ttftMillis ?: 0L,
            ttftCount = session?.ttftCount ?: 0,
            genMillis = session?.genMillis ?: 0L,
            genTokens = session?.genTokens ?: 0
        )
        // 洞察页口径：减掉分叉继承的基线，只留自分支起的真实部分。
        // 缓存与速度三类累计（cacheHit/Miss、ttft、gen）洞察页不展示，这里不填，
        // 避免将继承值误认为该分支自身的数据。
        val inherited = session?.inheritedUsage ?: InheritedUsage()
        insightTiming = TimingSnapshot(
            modelMillis = ((session?.modelMillis ?: 0L) - inherited.modelMillis).coerceAtLeast(0L),
            toolMillis = ((session?.toolMillis ?: 0L) - inherited.toolMillis).coerceAtLeast(0L),
            promptTokens = ((session?.promptTokens ?: 0) - inherited.promptTokens).coerceAtLeast(0),
            completionTokens = ((session?.completionTokens ?: 0) - inherited.completionTokens)
                .coerceAtLeast(0),
            lastTurnModelMillis = ((session?.lastTurnModelMillis ?: 0L) - inherited.lastTurnModelMillis)
                .coerceAtLeast(0L),
            lastTurnOutputTokens = ((session?.lastTurnCompletionTokens ?: 0) -
                inherited.lastTurnCompletionTokens).coerceAtLeast(0)
        )
    }

    /** 全部会话的消息总数，统计页「会话与消息」用；当前会话按内存里的 messages 算，避免落盘滞后。 */
    fun totalMessageCount(): Int =
        sessions().sumOf { if (it.id == currentSessionId()) messages.size else it.messages.size }

    /** 刷新洞察页：上下文水位 + 分段估算 + 全局总账，外加提示词长度趋势。 */
    fun refreshInsight() {
        // refreshContext 内部已经刷新分段估算（同一次请求视图既算水位也算六段），此处不再重复调用
        refreshContext()
        // 总账在内存里读一次就够（load 重复调用是空操作）
        UsageLedger.load(appContext)
        // 分叉会话：克隆过来的历史请求属于父会话的统计，洞察页只画自分支起的请求
        val inheritedMessages =
            sessions().firstOrNull { it.id == currentSessionId() }?.inheritedUsage?.messages ?: 0
        insightTrend = messages
            .drop(inheritedMessages)
            .filter { it.role == "assistant" && it.promptTokens != 0 }
            .takeLast(INSIGHT_TREND_POINTS)
            .map { it.promptTokens }
    }

    // ---- 本轮 usage 计数 ----

    /**
     * 新的一轮开跑：上一轮的用量已经写进气泡了，这里清零重新累计；
     * [TurnState.startIndex] 记下本轮起点，收尾写用量时不会写到上一轮的气泡里。
     */
    fun beginTurn(sessionId: String) {
        // 开账：turnOf 会把这条会话登记进 turns，isTurnRunning 从这里开始为 true
        val turn = turnOf(sessionId)
        usageTexts.remove(sessionId)
        turn.promptTokens = 0
        turn.completionTokens = 0
        turn.cachedTokens = 0
        turn.cacheReported = false
        turn.uncachedInputTokens = 0
        turn.cacheWriteTokens = null
        turn.reasoningTokens = null
        turn.usageModel = usageModel()
        // 回合边界取本回合所属会话那一份正文：并行时另一条会话随时可能在追加消息
        turn.startIndex = messagesOf(sessionId).size
        // 时间账同样按回合清零：AgentLoop 收尾时会把本回合的模型/工具耗时回调一次
        turn.modelMillis = 0
        turn.toolMillis = 0
        turn.ttftMillis = 0L
        turn.genMillis = 0L
        turn.genTokens = 0
        turn.reasoningMillis = 0L
        turn.textMillis = 0L
        turn.toolArgMillis = 0L
        turn.toolCalls = 0
        turn.startedAt = System.currentTimeMillis()
        // 新的一次提问：**本会话**本次回复步数归零；累计 token 与轮数保留（它们是整个会话的）
        turn.steps = 0
        if (sessionId == currentSessionId()) stats = stats.copy(steps = 0)
        // 发送这一刻先对一次水位：状态行与圆环读的是 contextSnapshot，本轮跑完还会再刷一次
        refreshStats()
    }

    /**
     * 语音朗读提示的回合开局判定：返回本轮 opener 应写入的提示文本（null = 不写入）。
     *
     * 开关源是设置页的「按朗读改写回复」（`TtsPrefs.loadWriteForSpeech`，默认关闭），不是朗读总开关：
     * 朗读本身与提示注入是两件事，用户可能只想听正常写法的回复。
     *
     * 判定走 [TtsPromptInjection.decide]；[hasFreshOpener] 为 false（插话续跑等没有新 opener
     * 的回合）时跳过判定也不做状态迁移——开启语 / 恢复语必须挂在最新 opener 上，
     * 挂到已发出的旧消息等于改写历史字节。状态真值取磁盘（`SessionStore.loadOne` 走折叠缓存，
     * 代价为一次缓存命中），因为定时任务的回合会直接在盘上补丁这个字段，内存记录可能滞后。
     * 判定产生状态迁移时同步两处：内存会话记录（落盘路径以内存为准，不同步会被下一轮检查点冲掉）
     * 与磁盘 meta 补丁（立即生效，不等下一次落盘）。重挂检测见 [TtsPromptInjection.decide] 的
     * rearmNeeded：状态 `on` 且最后一次开启语已被摘要覆盖时，在本轮 opener 重新写入一次。
     */
    fun ttsPromptInjection(sessionId: String, hasFreshOpener: Boolean): String? {
        if (!hasFreshOpener) return null
        val session = SessionStore.loadOne(appContext, sessionId)
            ?: return null
        val list = messagesOf(sessionId)
        val covered = normalizedSummaryUpTo(sessionId, list)
        val lastNoticeIdx = list.indexOfLast { it.ttsNotice.isNotEmpty() }
        val rearmNeeded = lastNoticeIdx in 0 until covered
        val decision = TtsPromptInjection.decide(
            switchOn = TtsPrefs.loadWriteForSpeech(appContext),
            state = session.ttsPromptState,
            rearmNeeded = rearmNeeded
        )
        if (decision.newState != session.ttsPromptState) {
            val inMemory = sessions().any { it.id == sessionId }
            if (inMemory) {
                writeSessions(sessions().map {
                    if (it.id == sessionId) it.copy(ttsPromptState = decision.newState) else it
                })
            }
            SessionStore.setTtsPromptState(appContext, sessionId, decision.newState)
            FileLog.log(
                "tts",
                "朗读提示状态 " + session.ttsPromptState + " → " + decision.newState + "（" + sessionId + "）"
            )
        }
        return decision.text
    }

    /** 新一轮开始：记录本次回复已跑到的最大轮次（会话累计由 [commitSteps] 加一次）。 */
    fun noteRound(sessionId: String, round: Int) {
        // 步数取本次回复跑过的最大轮次（不是当前轮次，循环退出时不至于回落）；按会话各记一份
        val turn = turnOf(sessionId)
        turn.steps = maxOf(turn.steps, round)
        // 显示的就是这条会话时同步一份，状态行不必等下一次 refreshStats
        if (sessionId == currentSessionId()) stats = stats.copy(steps = turn.steps)
    }

    /** 清掉最近一次请求的用量文本（新提问 / 回滚时用）。 */
    fun clearUsageText(sessionId: String) {
        usageTexts.remove(sessionId)
    }

    /** 循环收尾回调一次：只累计本次回复的时间账，落会话记录在 [commitTiming] 里做。 */
    fun addTurnTiming(sessionId: String, modelMillis: Long, toolMillis: Long) {
        val turn = turnOf(sessionId)
        turn.modelMillis += modelMillis
        turn.toolMillis += toolMillis
    }

    /**
     * 输出侧账目（首字等待 / 生成时长 / 输出 tokens）：跟 [addTurnTiming] 一起落进会话记录。
     *
     * 落盘而不是只放内存：这两个数决定状态行上的 tok/s 与浮窗里的 TTFT，重启一次就归零
     * 会让用户误以为数字异常。落盘时机即此处：一次回复一次，不会写得太频繁。
     */
    fun recordOutputTiming(sessionId: String, timing: OutputTiming) {
        if (timing.ttftCount == 0 && timing.genTokens == 0 && timing.toolCalls == 0) return
        // 先缓存在本轮：commitTiming 落总账时一并写入（活跃时长以该时刻为终点）
        val turn = turnOf(sessionId)
        turn.ttftMillis = timing.ttftMillis
        turn.genMillis = timing.genMillis
        turn.genTokens = timing.genTokens
        turn.reasoningMillis = timing.reasoningMillis
        turn.textMillis = timing.textMillis
        turn.toolArgMillis = timing.toolArgMillis
        turn.toolCalls = timing.toolCalls
        writeSessions(sessions().map {
            if (it.id == sessionId) {
                it.copy(
                    ttftMillis = it.ttftMillis + timing.ttftMillis,
                    ttftCount = it.ttftCount + timing.ttftCount,
                    genMillis = it.genMillis + timing.genMillis,
                    genTokens = it.genTokens + timing.genTokens,
                    reasoningMillis = it.reasoningMillis + timing.reasoningMillis,
                    textMillis = it.textMillis + timing.textMillis,
                    toolArgMillis = it.toolArgMillis + timing.toolArgMillis
                )
            } else {
                it
            }
        })
        persistCurrent()
        syncSessionTiming()
    }

    /**
     * 回合收尾：把这条会话的回合账目整份丢掉（下次 beginTurn 重新开一份）。
     *
     * 必须在本回合所有记账动作（writeTurnUsage / commitTiming / commitSteps）之后调用：
     * 账目一旦移除，[turnOf] 再被调动就会开出一份空的，收尾数字就写不回去了。
     */
    fun endTurn(sessionId: String) {
        turns.remove(sessionId)
    }

    /**
     * 把本轮累计的 usage 写进本轮最后一条 assistant 消息。
     *
     * 为什么只写最后一条：一轮里的工具调用会产生多条 assistant，胶囊只在气泡底部显示一行，
     * 每条都写就会冒出好几行。[startIndex] 保证不会写到上一轮（插话续跑那种
     * 不追加用户消息的回合也一样）。
     */
    fun writeTurnUsage(sessionId: String) {
        val turn = turnOf(sessionId)
        if (turn.promptTokens <= 0 && turn.completionTokens <= 0) return
        val list = messagesOf(sessionId)
        for (i in list.lastIndex downTo turn.startIndex) {
            if (i < 0) return
            if (list[i].role != "assistant") continue
            list[i] = list[i].copy(
                promptTokens = turn.promptTokens,
                completionTokens = turn.completionTokens,
                cachedTokens = turn.cachedTokens,
                usageCacheReported = turn.cacheReported,
                uncachedInputTokens = turn.uncachedInputTokens,
                cacheWriteTokens = turn.cacheWriteTokens,
                reasoningTokens = turn.reasoningTokens,
                usageModel = turn.usageModel
            )
            return
        }
    }

    /**
     * 收到一次服务端 usage：累加本轮与会话用量、写全局总账，并立刻刷新水位与状态行。
     *
     * 服务端没报的字段（缓存、推理）不累加、也不写成 0，界面上按「未知」显示。
     */
    fun recordUsage(sessionId: String, usage: UsageBuckets) {
        val turn = turnOf(sessionId)
        val promptTokens = usage.promptTokens
        val completionTokens = usage.completionTokens
        usageTexts[sessionId] = "输入 " + promptTokens + " / 输出 " + completionTokens + " tokens"
        // 气泡里要的是整轮总账：单个请求的数字只在这里加总，收尾时一次写进最后一条 assistant
        turn.promptTokens += promptTokens
        turn.completionTokens += completionTokens
        turn.uncachedInputTokens += usage.uncachedInputTokens
        // 缓存读写与推理只认服务端真报过的那次：没报就不累加，面板上整行不显示而不是写 0%
        if (usage.cacheReadReported) {
            turn.cachedTokens += usage.cacheReadTokens
            turn.cacheReported = true
        }
        usage.cacheWriteTokens?.let { turn.cacheWriteTokens = (turn.cacheWriteTokens ?: 0) + it }
        usage.reasoningTokens?.let { turn.reasoningTokens = (turn.reasoningTokens ?: 0) + it }
        // 缓存命中 / 未命中仅认可服务端实际上报的那一次：未上报则不记录，否则界面会显示一个
        // 看似「缓存一次都未命中」的 0%，实际仅因该服务商不提供此字段
        val hitTokens = if (usage.cacheReadReported) usage.cacheReadTokens else 0
        val missTokens = if (usage.cacheReadReported) usage.uncachedInputTokens else 0
        // 计费构成：这次请求视图的估算占比 × 真实 prompt tokens；输出直接取 completion
        val scaled = scaledComposition(promptTokens, completionTokens)
        // 本会话计数写回当前会话记录（切换会话不丢失、返回后可接续），随后落盘
        // 缓存写入单独累计：会话命中率的分母是「未缓存 + 读取 + 写入」，不记这一项就少算分母
        writeSessions(sessions().map {
            if (it.id == sessionId) {
                it.copy(
                    promptTokens = it.promptTokens + promptTokens,
                    completionTokens = it.completionTokens + completionTokens,
                    requests = it.requests + 1,
                    cacheHitTokens = it.cacheHitTokens + hitTokens,
                    cacheMissTokens = it.cacheMissTokens + missTokens,
                    cacheWriteTokens = it.cacheWriteTokens + (usage.cacheWriteTokens ?: 0),
                    composition = it.composition + scaled
                )
            } else {
                it
            }
        })
        persistCurrent()
        // 全局总账：只增不减，跟删会话 / 归档无关，记在同一次 usage 里
        val now = System.currentTimeMillis()
        val cost = CostBook.costOf(
            usageModel = turn.usageModel,
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            cachedTokens = hitTokens,
            uncachedTokens = missTokens,
            cacheWriteTokens = usage.cacheWriteTokens ?: 0,
            atMillis = now
        )
        UsageLedger.record(
            context = appContext,
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            cacheHitTokens = hitTokens,
            cacheMissTokens = missTokens,
            cacheWriteTokens = usage.cacheWriteTokens ?: 0,
            costCny = cost ?: 0.0,
            composition = LedgerComposition(
                system = scaled.system,
                skills = scaled.skills,
                tools = scaled.tools,
                user = scaled.user,
                inject = scaled.inject,
                assistant = scaled.assistant,
                toolResults = scaled.toolResults,
                output = scaled.output
            )
        )
        val ledger = UsageLedger.snapshot()
        // 统计页：最近一次取本次值，本会话累计取会话字段，全局取总账快照
        stats = stats.copy(
            lastPromptTokens = promptTokens,
            lastCompletionTokens = completionTokens,
            totalPromptTokens = stats.totalPromptTokens + promptTokens,
            totalCompletionTokens = stats.totalCompletionTokens + completionTokens,
            totalRequests = stats.totalRequests + 1,
            globalPromptTokens = ledger.totalPromptTokens,
            globalCompletionTokens = ledger.totalCompletionTokens,
            globalRequests = ledger.totalRequests,
            todayPromptTokens = ledger.todayPromptTokens,
            todayCompletionTokens = ledger.todayCompletionTokens,
            todayRequests = ledger.todayRequests,
            firstUsedDate = UsageLedger.dateText(ledger.firstUsedAt)
        )
        // 水位跟着这次请求的上下文重算：一次回复里可能问模型好几次，圆环与状态行必须在
        // 这条回复跑的过程中就往前走，不能等到整轮收尾或者切会话才有变化
        refreshContext()
        // 会话累计输出 tokens 变化：时间账面板读取 sessionTiming，此处同步更新
        syncSessionTiming()
    }

    /**
     * 记一次工具旁路请求的用量（联网检索）。
     *
     * 只并入会话累计与总账：检索结果作为工具结果进入请求，输入构成记在「工具结果」一段；
     * 本轮的上下文水位、状态行与气泡用量都不受影响，它们仍只反映对话请求本身。
     */
    fun recordAuxUsage(sessionId: String, aux: AuxUsage) {
        if (aux.promptTokens <= 0 && aux.completionTokens <= 0 && aux.searchRequests <= 0) return
        val hit = if (aux.cacheReadReported) aux.cachedTokens.coerceAtLeast(0) else 0
        // 旁路未上报缓存时未命中记 0，与主对话一致；费用不能跟着归零，仍按整份输入计价
        val miss = if (aux.cacheReadReported) aux.uncachedInputTokens.coerceAtLeast(0) else 0
        val uncachedForCost = if (aux.cacheReadReported) miss else aux.promptTokens
        val cost = (CostBook.costOf(
            usageModel = aux.model,
            promptTokens = aux.promptTokens,
            completionTokens = aux.completionTokens,
            cachedTokens = hit,
            uncachedTokens = uncachedForCost,
            cacheWriteTokens = aux.cacheWriteTokens,
            atMillis = System.currentTimeMillis()
        ) ?: 0.0) + CostBook.searchCostCny(aux.searchRequests)
        // 会话累计：检索与对话共用同一张会话卡片，请求数与 token 都要算进去；
        // 但缓存命中 / 未命中另记 aux 字段——旁路是一次性短前缀，混进主计数器会把命中率拉低
        writeSessions(sessions().map {
            if (it.id == sessionId) {
                it.copy(
                    promptTokens = it.promptTokens + aux.promptTokens,
                    completionTokens = it.completionTokens + aux.completionTokens,
                    requests = it.requests + aux.modelRequests,
                    auxCacheHitTokens = it.auxCacheHitTokens + hit,
                    auxCacheMissTokens = it.auxCacheMissTokens + miss,
                    composition = it.composition + SessionComposition(toolResults = aux.promptTokens)
                )
            } else {
                it
            }
        })
        persistCurrent()
        UsageLedger.record(
            context = appContext,
            promptTokens = aux.promptTokens,
            completionTokens = aux.completionTokens,
            cacheHitTokens = hit,
            cacheMissTokens = miss,
            composition = LedgerComposition(toolResults = aux.promptTokens),
            costCny = cost,
            requests = aux.modelRequests,
            searches = aux.searchRequests,
            // 旁路命中 / 未命中另记 aux 字段，全局命中率只取对话侧
            aux = true,
            cacheWriteTokens = aux.cacheWriteTokens
        )
        val ledger = UsageLedger.snapshot()
        stats = stats.copy(
            totalPromptTokens = stats.totalPromptTokens + aux.promptTokens,
            totalCompletionTokens = stats.totalCompletionTokens + aux.completionTokens,
            totalRequests = stats.totalRequests + aux.modelRequests,
            globalPromptTokens = ledger.totalPromptTokens,
            globalCompletionTokens = ledger.totalCompletionTokens,
            globalRequests = ledger.totalRequests,
            todayPromptTokens = ledger.todayPromptTokens,
            todayCompletionTokens = ledger.todayCompletionTokens,
            todayRequests = ledger.todayRequests
        )
        syncSessionTiming()
    }

    /**
     * 把会话标题那一次模型请求入账。
     *
     * 标题请求在会话建立时旁路发出，用量不属于任何对话回合；不记账就会让总账比官方少一次请求
     * 与百余 tokens。单价取当前模型、峰谷取发生时刻；输入归「用户」段、输出归「输出」段。
     *
     * @param sessionId 发起标题请求的会话；切走之后结果仍要落回原会话
     */
    fun recordTitleUsage(sessionId: String, finished: LlmEvent.Finished) {
        val prompt = finished.promptTokens.coerceAtLeast(0)
        val completion = finished.completionTokens.coerceAtLeast(0)
        if (prompt <= 0 && completion <= 0) return
        val hit = if (finished.cacheReported) finished.cachedTokens.coerceAtLeast(0) else 0
        val miss = when {
            !finished.cacheReported -> prompt
            finished.promptIncludesCache -> (prompt - hit).coerceAtLeast(0)
            else -> prompt
        }
        val cost = CostBook.costOf(
            usageModel = ProviderStore.current(appContext).id + "/" + ApiConfig.loadModel(appContext),
            promptTokens = prompt,
            completionTokens = completion,
            cachedTokens = hit,
            uncachedTokens = miss,
            cacheWriteTokens = finished.cacheWriteTokens ?: 0,
            atMillis = System.currentTimeMillis()
        ) ?: 0.0
        val id = sessionId.ifEmpty { currentSessionId() }
        writeSessions(sessions().map {
            if (it.id == id) {
                it.copy(
                    promptTokens = it.promptTokens + prompt,
                    completionTokens = it.completionTokens + completion,
                    requests = it.requests + 1,
                    cacheHitTokens = it.cacheHitTokens + hit,
                    cacheMissTokens = it.cacheMissTokens + miss,
                    composition = it.composition +
                        SessionComposition(user = prompt, output = completion)
                )
            } else {
                it
            }
        })
        persistCurrent()
        UsageLedger.record(
            context = appContext,
            promptTokens = prompt,
            completionTokens = completion,
            cacheHitTokens = hit,
            cacheMissTokens = miss,
            cacheWriteTokens = finished.cacheWriteTokens ?: 0,
            composition = LedgerComposition(user = prompt, output = completion),
            costCny = cost
        )
        val ledger = UsageLedger.snapshot()
        stats = stats.copy(
            totalPromptTokens = stats.totalPromptTokens + prompt,
            totalCompletionTokens = stats.totalCompletionTokens + completion,
            totalRequests = stats.totalRequests + 1,
            globalPromptTokens = ledger.totalPromptTokens,
            globalCompletionTokens = ledger.totalCompletionTokens,
            globalRequests = ledger.totalRequests,
            todayPromptTokens = ledger.todayPromptTokens,
            todayCompletionTokens = ledger.todayCompletionTokens,
            todayRequests = ledger.todayRequests
        )
        syncSessionTiming()
    }

    /**
     * 把「本次请求视图的估算构成」折算成计费构成。
     *
     * 服务端给的 prompt tokens 是真实总额，这里按七段估算占比分摊；输出直接取 completion。
     * 先重算一次 breakdown：一次回复里工具结果会变，拿旧快照分摊会让各段比例失真。
     */
    private fun scaledComposition(promptTokens: Int, completionTokens: Int): SessionComposition {
        refreshContextBreakdown()
        val b = contextBreakdown
        val total = b.totalTokens
        if (total <= 0) return SessionComposition(output = completionTokens)
        fun part(value: Int): Int =
            (value.toDouble() * promptTokens / total).roundToInt().coerceAtLeast(0)
        return SessionComposition(
            system = part(b.systemTokens),
            skills = part(b.skillTokens),
            tools = part(b.toolTokens),
            user = part(b.userTokens),
            // 摘要属于「注入内容」
            inject = part(b.summaryTokens),
            assistant = part(b.assistantTokens),
            toolResults = part(b.toolResultTokens),
            output = completionTokens
        )
    }

    /** 本轮（从 startIndex 起）有没有工具结果：用它判断模型是不是真的动手了。 */
    fun turnUsedTools(sessionId: String): Boolean {
        val turn = turnOf(sessionId)
        val list = messagesOf(sessionId)
        for (i in list.lastIndex downTo turn.startIndex) {
            if (i < 0) return false
            if (list[i].role == "tool") return true
        }
        return false
    }

    // ---- 状态行的三个派生值 ----

    /**
     * 状态行显示的轮数：界面历史里用户问过几次。
     *
     * 为什么不用 stats.rounds：那个只有进统计页时才刷，状态行会一直停在旧数字上。
     * 为什么按**当前显示会话**数：生成中切到别的会话时，状态行要描述眼前这条会话，
     * 而不是正在后台生成的那条。
     * 为什么按 countsAsRound 数：系统代发的 user 消息（计划按钮、后台任务结算、peer 投递、
     * 子智能体结论回传）不算用户问过一次，与 ChatMessage.countsAsRound 的口径一致。
     */
    val statusRounds: Int get() = messagesOf(currentSessionId()).count { it.countsAsRound }

    /**
     * 状态行显示的步数：本会话已提交的步数 + 本次回复跑过的步数。
     *
     * 为什么要把两段加起来：stats.steps 只是「本次回复」，每次新提问都会归零，
     * 只看它会让状态行在提问的一瞬间掉回 0。
     * 本次回复跑的步数只在「显示的就是这条会话」时才计入——否则会把后台会话的步数
     * 算到眼前这条上。
     */
    val statusSteps: Int get() {
        val display = currentSessionId()
        val base = sessions().firstOrNull { it.id == display }?.steps ?: 0
        // 「本次回复步数」记在共享的 stats 上：只有显示会话自己有回合在跑（或压根没回合在跑，
        // 即刚收尾、还没被别的会话顶掉）时才加到这一条上，否则会把别人的步数算到眼前这条
        return base + (turns[display]?.steps ?: 0)
    }

    /**
     * 洞察页显示的步数：跟 [statusSteps] 同一口径，但减掉分叉继承的步数。
     *
     * 状态行要「克隆会话」的观感（步数继承），洞察页只报自分支起的真实步数。
     */
    val insightSteps: Int
        get() {
            val inherited =
                sessions().firstOrNull { it.id == currentSessionId() }?.inheritedUsage ?: InheritedUsage()
            return (statusSteps - inherited.steps).coerceAtLeast(0)
        }

    /**
     * 本会话的「活跃时长」：第一条与最后一条消息的时间差。
     *
     * 为什么不用累计耗时：那只是模型和工具真的在跑的时间，中间放着不管的几小时不算；
     * 洞察页要的是「这段对话跨了多久」，所以取消息时间轴的两端。没消息就是 0。
     */
    val statusActiveMillis: Long
        get() {
            if (messages.isEmpty()) return 0L
            // 分叉会话的首条消息是父会话克隆来的：从分叉边界后第一条算起，才只算这条分支真正用掉的时间
            val inherited = sessions().firstOrNull { it.id == currentSessionId() }
                ?.inheritedUsage?.messages ?: 0
            if (inherited >= messages.size) return 0L
            val first = messages[inherited].createdAt
            return (messages.last().createdAt - first).coerceAtLeast(0L)
        }

    /**
     * 洞察页的轮次：只数分叉边界之后的 user 消息。
     *
     * 统计口径与正常任务一致：真人输入与定时系统唤醒都算一轮，唤醒来源不同而已；
     * App 其他代发（计划页按钮、后台任务结算）不算。分叉克隆的历史不计入。
     */
    val insightRounds: Int
        get() {
            val inherited = sessions().firstOrNull { it.id == currentSessionId() }
                ?.inheritedUsage?.messages ?: 0
            return messages.drop(inherited).count { it.countsAsRound }
        }

    // ---- 洞察页数据装配（页面只读，不做业务判断） ----

    /**
     * 组装本会话模块的数据。
     *
     * 当前会话用内存里的消息（含还没落盘的）；其余会话读它自己的消息。
     * 分叉会话一律从 `inheritedUsage.messages` 之后算，克隆段不进任何统计。
     */
    fun insightSession(sessionId: String): InsightSessionView {
        val session = sessions().firstOrNull { it.id == sessionId }
            ?: return InsightSessionView()
        val isCurrent = sessionId == currentSessionId()
        val all = if (isCurrent) messages.toList() else session.messages
        val start = session.inheritedUsage.messages.coerceIn(0, all.size)
        val own = all.drop(start)
        val summary = session.contextSummary
        // 分界校验与聊天页同一份实现，避免两处对「user 边界 / 范围」的判断分叉
        val upTo = if (summary.isEmpty()) 0 else validSummaryUpTo(all, session.summaryUpTo)
        val breakdown: Breakdown
        val estimated: Int
        if (isCurrent) {
            breakdown = contextBreakdown
        } else {
            val request = requestFor(all, summary, upTo)
            breakdown = breakdownOf(request, summary, upTo)
        }
        // 水位按整份请求算（提示词 + 技能 + 摘要 + 工具表 + 三类消息），
        // 与成分条同一口径，避免「成分加起来比水位大几倍」
        estimated = breakdown.totalTokens
        val parts = listOf(
            InsightPart("系统提示词", breakdown.systemTokens, InsightColors.SYSTEM),
            InsightPart("工具定义", breakdown.toolTokens, InsightColors.TOOLS),
            InsightPart("用户消息", breakdown.userTokens, InsightColors.USER),
            InsightPart("注入内容", breakdown.summaryTokens, InsightColors.INJECT),
            InsightPart("技能注入", breakdown.skillTokens, InsightColors.SKILLS),
            InsightPart("助手消息", breakdown.assistantTokens, InsightColors.ASSISTANT),
            InsightPart("工具结果", breakdown.toolResultTokens, InsightColors.TOOL_RESULTS)
        )
        var cacheHit = 0
        var cacheMiss = 0
        var cacheWrite = 0
        var toolCalls = 0
        var hasOwnUsage = false
        for (message in own) {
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
        val cacheRate = if (cacheHit + cacheMiss + cacheWrite > 0) {
            cacheHit.toFloat() / (cacheHit + cacheMiss + cacheWrite)
        } else {
            null
        }
        val inherited = session.inheritedUsage
        val ttft = (session.ttftMillis - inherited.ttftMillis).coerceAtLeast(0L)
        val reasoning = (session.reasoningMillis - inherited.reasoningMillis).coerceAtLeast(0L)
        val textRaw = (session.textMillis - inherited.textMillis).coerceAtLeast(0L)
        val toolArg = (session.toolArgMillis - inherited.toolArgMillis).coerceAtLeast(0L)
        // 老会话只有 genMillis（思考+正文合在一起）：把「新细分没有覆盖到」的那部分补进模型回复，
        // 避免整段旧生成时间归入「其他开销」
        val genMs = (session.genMillis - inherited.genMillis).coerceAtLeast(0L)
        val genLegacy = genMs
        val detailedGen = reasoning + textRaw + toolArg
        val text = textRaw + (genLegacy - detailedGen).coerceAtLeast(0L)
        val toolMs = (session.toolMillis - inherited.toolMillis).coerceAtLeast(0L)
        // 洞察页的「活跃时长」= 模型流 + 工具执行（DSH 同口径），
        // 不使用消息首末差值：该跨度包含数日闲置时间，会使耗时环几乎全部归入「其他」
        val modelMs = (session.modelMillis - inherited.modelMillis).coerceAtLeast(0L)
        val active = modelMs + toolMs
        // 输出速度：与状态行、全局卡片同一口径——分母只算「第一个字到最后一个字」。
        // 早前这里用的是上一轮模型总耗时（含等首字），2 个字的回复会算出 1 tok/s 这种噪声值
        val genOwn = (session.genTokens - inherited.genTokens).coerceAtLeast(0)
        val speed = if (hasOwnUsage && genMs > 0 && genOwn > 0) {
            (genOwn * 1000L / genMs).toInt()
        } else {
            null
        }
        val window = currentWindowTokens()
        return InsightSessionView(
            sessionId = sessionId,
            title = if (isCurrent) "当前上下文" else session.title.ifBlank { "新会话" },
            isCurrent = isCurrent,
            window = window,
            estimatedTokens = estimated,
            ratio = if (window > 0) estimated.toFloat() / window else 0f,
            parts = parts,
            tokenComposition = session.composition.takeIf { !it.isEmpty },
            cacheRate = cacheRate,
            requests = (session.requests - inherited.requests).coerceAtLeast(0),
            activeMillis = active,
            ttftMillis = ttft,
            reasoningMillis = reasoning,
            textMillis = text,
            toolArgMillis = toolArg,
            toolMillis = toolMs,
            outputSpeed = speed,
            // 后台执行只写最终问答，工具中间态不落消息：那部分次数记在会话字段上，两处相加才是全量
            toolCalls = toolCalls + (session.toolCalls - inherited.toolCalls).coerceAtLeast(0)
        )
    }

    /**
     * 组装全局统计区的数据。
     *
     * 口径（2026-10-31 定）：**四个范围都从按天账本求和**，不许再让「全部」去读 `total`——
     * 那样做会得到两套互不相干的数字（`total` 含 v1 时代累计，`days` 只有 v2 起的明细），
     * 表现就是「全部 6.1M / 近 30 天 23K」。历史遗留（`total − Σdays`）作为差额项，
     * 只有范围覆盖到首次使用日时才计入，并摊进折线图最早那几档。
     *
     * **与 dsh 的一处有意差异**：dsh 的全局是「现存各会话之和」，会话被删除后从全局消失；
     * 本应用以账本为准，已删除会话消耗的 token、时长与费用仍计入历史。这是设计选择：
     * 花费真实发生过，不因删除会话而消失。不要为了与 dsh 对齐把这里改成按会话求和。
     */
    fun globalInsight(range: InsightRange): InsightGlobalView {
        UsageLedger.load(appContext)
        val ledger = UsageLedger.snapshot()
        val now = System.currentTimeMillis()
        val fromMs = rangeStart(range)
        val fromDate = UsageLedger.dateText(fromMs)
        val sum = ledger.days
            .filterKeys { range == InsightRange.ALL || it >= fromDate }
            .values
            .fold(LedgerUsage()) { acc, day -> acc.merge(day) }
        // 遗留项表示「第一条有明细的日期之前」的历史。判定见 [legacyCoversRange]：
        // 折线摊分必须用同一份，否则「近 7 天」的图会比上面的区间总量多出一整块历史
        val legacy = ledger.legacy.takeIf {
            legacyCoversRange(range == InsightRange.ALL, ledger.firstUsageDay, fromDate)
        } ?: LedgerUsage()
        val usage = sum.merge(legacy)
        val composition = usage.composition
        val ttft = usage.ttftMs
        val reasoning = usage.reasoningMs
        val text = usage.textMs
        val toolArg = usage.toolArgMs
        val toolExec = usage.toolMs
        val toolCalls = usage.toolCalls
        val hit = usage.cacheHit
        val miss = usage.cacheMiss
        // 写入只取对话侧（usage.cacheWrite）；旁路 auxCacheWrite 不进分母，与气泡/会话行同公式
        val write = usage.cacheWrite
        val tokens = usage.prompt.toLong() + usage.completion
        val requests = usage.requests
        val rounds = usage.rounds
        val genMs = usage.genMs
        val genTokens = usage.genTokens
        val costCny = usage.costCny
        val cacheRate = if (hit + miss + write > 0) hit.toFloat() / (hit + miss + write) else null
        // 与 dsh 同口径：timing.wallMs 是各会话「模型流 + 工具执行」之和，全局即各会话相加。
        // 不使用逐轮的墙钟差值：该口径含重试等待与工具间的空闲，会把「其他开销」撑成主体
        val activeWork = usage.modelMs + usage.toolMs
        val other = (activeWork - ttft - reasoning - text - toolArg - toolExec).coerceAtLeast(0L)
        val speed = if (genMs > 0 && genTokens > 0) {
            (genTokens * 1000L / genMs).toInt()
        } else {
            null
        }
        // 未唤醒的空壳会话不进入统计：它们从未产生请求，计入会话数会把
        // 「新建但没说话」的空壳算成一次使用，列表与计数都会失真。
        // 不能只看 blank：旧数据没有该键，历史里仍会留下 0 消息的「新会话」。
        val all = sessions().filter { it.awakened }
        val rows = all.map { session -> globalRow(session, fromMs, now) }
            .sortedByDescending { it.updatedAt }
        val series = usageSeries(ledger, range, now)
        return InsightGlobalView(
            range = range,
            sessions = all.size,
            archived = all.count { it.archived },
            usageSessions = rows.count { it.tokens > 0 },
            totalTokens = tokens,
            rounds = rounds,
            costCny = costCny.takeIf { it > 0.0 },
            pricedSessions = UsageCost.pricedSessionCount(all, fromMs, now),
            cacheRate = cacheRate,
            toolCalls = toolCalls,
            toolMillis = toolExec,
            activeMillis = activeWork,
            requests = requests,
            series = series,
            // 今天的折线画到当前小时为止；其余范围画满
            seriesEnd = if (range == InsightRange.TODAY) hourOfDay(now) else -1,
            composition = composition.takeIf { !it.isEmpty },
            timing = InsightTiming(
                ttft = ttft,
                reasoning = reasoning,
                text = text,
                toolArg = toolArg,
                toolExec = toolExec,
                other = other,
                active = activeWork
            ),
            outputSpeed = speed,
            rows = rows
        )
    }

    /**
     * 按范围生成折线图序列。
     *
     * 「今天」按整点给出 0 时至 23 时的 24 个点：一天只有一个按天数据，按天序列在这里没有信息量，
     * 而「这一天怎么用的」只有分时才能回答。其余范围沿用按天序列，「全部」在跨度超过
     * [SERIES_MAX_POINTS] 时**等宽分桶**合并邻近若干天——分桶不是滑动平均，所以各档相加仍等于
     * 区间总量（线上看不出「总量对不上」）。
     */
    private fun usageSeries(
        ledger: LedgerSnapshot,
        range: InsightRange,
        now: Long
    ): List<InsightDay> {
        if (range == InsightRange.TODAY) return todayHourSeries(ledger, now)
        val calendar = Calendar.getInstance()
        calendar.timeInMillis = now
        calendar.set(Calendar.HOUR_OF_DAY, 0)
        calendar.set(Calendar.MINUTE, 0)
        calendar.set(Calendar.SECOND, 0)
        calendar.set(Calendar.MILLISECOND, 0)
        val todayCal = calendar.clone() as Calendar
        when (range) {
            InsightRange.WEEK -> calendar.add(Calendar.DAY_OF_YEAR, -6)
            InsightRange.MONTH -> calendar.add(Calendar.DAY_OF_YEAR, -29)
            InsightRange.ALL -> {
                val first = if (ledger.firstUsedAt > 0L) {
                    ledger.firstUsedAt
                } else {
                    ledger.firstDay.ifEmpty { UsageLedger.dateText(todayCal.timeInMillis) }
                        .let { date -> dayCalendar(date)?.timeInMillis ?: now }
                }
                calendar.timeInMillis = first
                calendar.set(Calendar.HOUR_OF_DAY, 0)
                calendar.set(Calendar.MINUTE, 0)
                calendar.set(Calendar.SECOND, 0)
                calendar.set(Calendar.MILLISECOND, 0)
                if (calendar.after(todayCal)) calendar.timeInMillis = todayCal.timeInMillis
            }
        }
        val span = daysBetween(calendar, todayCal)
        if (span <= 0) return emptyList()
        val bucketDays = ((span + SERIES_MAX_POINTS - 1) / SERIES_MAX_POINTS).coerceAtLeast(1)
        val buckets = (span + bucketDays - 1) / bucketDays
        val tokens = LongArray(buckets)
        val requests = LongArray(buckets)
        val searches = LongArray(buckets)
        // 每档的轮次数：既用于摊历史遗留（权重），也让「均匀摊」有个真实依据
        val rounds = LongArray(buckets)
        // 点选后要显示缓存与费用，按档累加；历史遗留摊入的档没有明细，保持 0
        val cacheHit = LongArray(buckets)
        val cacheMiss = LongArray(buckets)
        val cacheWrite = LongArray(buckets)
        val output = LongArray(buckets)
        val cost = DoubleArray(buckets)
        val labels = arrayOfNulls<String>(buckets)
        val cursor = calendar.clone() as Calendar
        for (i in 0 until span) {
            val key = UsageLedger.dateText(cursor.timeInMillis)
            val index = i / bucketDays
            if (labels[index] == null) labels[index] = key
            ledger.days[key]?.let { day ->
                tokens[index] += day.prompt.toLong() + day.completion
                requests[index] += day.requests.toLong()
                searches[index] += day.searches.toLong()
                rounds[index] += day.rounds.toLong()
                cacheHit[index] += day.cacheHit
                cacheMiss[index] += day.cacheMiss
                cacheWrite[index] += day.cacheWrite
                output[index] += day.completion
                cost[index] += day.costCny
            }
            cursor.add(Calendar.DAY_OF_YEAR, 1)
        }
        /*
         * 历史遗留摊进「第一条明细日之前」的档。
         *
         * 为什么要摊：这段用量（v1 时代与已删会话）确实发生过，但没有逐日记录，
         * 不摊就会出现「总量 6.1M、折线只有 23K」的矛盾；全压在某一天又会顶出一根假尖峰。
         * 按天轮次加权：轮次是回填时按消息时间落进按天桶的，是这里唯一可用的分布证据，
         * 所以尖峰正好落在真实忙的那几天。权重全 0 时退化成均匀分布。
         *
         * 是否该摊与上面的区间总量共用 [legacyCoversRange]：窗口整段落在有明细的区间内时
         * （如「近 7 天」）遗留不属于这个范围，摊进来会让各档之和比区间总量多出一整块历史。
         */
        val firstDetailed = ledger.firstUsageDay
        val windowStart = UsageLedger.dateText(calendar.timeInMillis)
        val legacy = ledger.legacy.takeIf {
            legacyCoversRange(range == InsightRange.ALL, firstDetailed, windowStart)
        } ?: LedgerUsage()
        val legacyTokens = legacy.prompt.toLong() + legacy.completion
        if (legacyTokens > 0 || legacy.requests > 0) {
            val targets = (0 until buckets).filter { index ->
                val label = labels[index] ?: return@filter false
                firstDetailed.isEmpty() || label < firstDetailed
            }.ifEmpty { listOf(0) }
            val weights = targets.map { index -> rounds[index] }
            val weightSum = weights.sum()
            val share = LongArray(targets.size)
            for (position in targets.indices) {
                share[position] = if (weightSum > 0L) {
                    legacyTokens * weights[position] / weightSum
                } else {
                    legacyTokens / targets.size
                }
            }
            val deficit = legacyTokens - share.sum()
            if (deficit != 0L) share[share.lastIndex] += deficit
            targets.forEachIndexed { position, index ->
                tokens[index] += share[position]
            }
            // 请求数按同一套权重摊；余数补最后一档，保证 Σ 与总账一致
            val requestShare = LongArray(targets.size)
            for (position in targets.indices) {
                requestShare[position] = if (weightSum > 0L) {
                    legacy.requests.toLong() * weights[position] / weightSum
                } else {
                    legacy.requests.toLong() / targets.size
                }
            }
            val requestDeficit = legacy.requests - requestShare.sum()
            if (requestDeficit != 0L) requestShare[requestShare.lastIndex] += requestDeficit
            targets.forEachIndexed { position, index ->
                requests[index] += requestShare[position]
            }
        }
        val points = ArrayList<InsightDay>(buckets)
        for (index in 0 until buckets) {
            points += InsightDay(
                date = labels[index] ?: "",
                tokens = tokens[index],
                requests = requests[index].toInt(),
                searches = searches[index].toInt(),
                label = shortDate(labels[index] ?: ""),
                cacheHit = cacheHit[index].toInt(),
                cacheMiss = cacheMiss[index].toInt(),
                cacheWrite = cacheWrite[index].toInt(),
                output = output[index].toInt(),
                costCny = cost[index]
            )
        }
        return points
    }

    /** 两个「当天零点」之间的天数差；同一秒返回 0。 */
    private fun daysBetween(from: Calendar, to: Calendar): Int {
        val millis = to.timeInMillis - from.timeInMillis
        return (millis / 86_400_000L).toInt() + 1
    }

    /**
     * 今天按整点的用量：固定 24 个点（0 时至 23 时），横轴全天不随整点移动。
     *
     * 未来时段保持 0，由 [InsightGlobalView.seriesEnd] 控制折线只画到当前小时，
     * 所以图上不会出现「现在之后被画成用量归零」的段落。
     */
    private fun todayHourSeries(ledger: LedgerSnapshot, now: Long): List<InsightDay> {
        val date = UsageLedger.dateText(now)
        return hourlyBucketsOf(ledger.hours, date).mapIndexed { hour, usage ->
            InsightDay(
                date = date,
                tokens = usage.prompt.toLong() + usage.completion,
                requests = usage.requests,
                searches = usage.searches,
                label = hour.toString() + "时",
                cacheHit = usage.cacheHit,
                cacheMiss = usage.cacheMiss,
                cacheWrite = usage.cacheWrite,
                output = usage.completion,
                costCny = usage.costCny
            )
        }
    }

    /** 当前整点（0..23）。 */
    private fun hourOfDay(millis: Long): Int {
        val calendar = Calendar.getInstance()
        calendar.timeInMillis = millis
        return calendar.get(Calendar.HOUR_OF_DAY)
    }

    private fun dayCalendar(date: String): Calendar? {
        if (date.isEmpty()) return null
        return try {
            Calendar.getInstance().apply {
                time = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).parse(date)!!
            }
        } catch (e: Exception) {
            null
        }
    }

    /** 「10-31」；解析失败原样返回。 */
    private fun shortDate(date: String): String = if (date.length >= 10) date.takeLast(5) else date

    private fun globalRow(session: ChatSession, fromMs: Long, toMs: Long): InsightSessionRow {
        // 已载入的内存正文优先：冷启动时当前会话的记录仍是索引快照（无正文），读记录会把轮次算成 0
        val body = loadedMessages()[session.id] ?: session.messages
        val own = body.drop(session.inheritedUsage.messages)
        var tokens = 0L
        var rounds = 0
        var hit = 0
        var miss = 0
        var write = 0
        for (message in own) {
            if (message.createdAt < fromMs || message.createdAt > toMs) continue
            when (message.role) {
                // 轮次与正常任务同口径：真人输入与定时任务唤醒都算，其他 App 代发不算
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
        // 与气泡、会话累计同分母：缓存写入也算一份输入
        val cacheRate = if (hit + miss + write > 0) {
            hit.toFloat() / (hit + miss + write)
        } else {
            null
        }
        // 费用与上方三个数字读同一份正文：UsageCost 内部只看 session.messages，换入 body 才能同源
        val cost = UsageCost.session(session.copy(messages = body), fromMs, toMs)
            .takeIf { it.hasValue }?.cny
        return InsightSessionRow(
            id = session.id,
            title = session.title.ifBlank { "新会话" },
            archived = session.archived,
            workspaceId = session.workspaceId,
            updatedAt = session.updatedAt,
            rounds = rounds,
            tokens = tokens,
            cacheRate = cacheRate,
            costCny = cost
        )
    }

    private fun rangeStart(range: InsightRange): Long {
        if (range == InsightRange.ALL) return 0L
        val cal = Calendar.getInstance()
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        when (range) {
            InsightRange.WEEK -> cal.add(Calendar.DAY_OF_YEAR, -6)
            InsightRange.MONTH -> cal.add(Calendar.DAY_OF_YEAR, -29)
            else -> Unit
        }
        return cal.timeInMillis
    }

    /** 非当前会话的请求视图：摘要抬头 + 起点之后的原文（与 AgentLoop 同一口径）。 */
    private fun requestFor(
        all: List<ChatMessage>,
        summary: String,
        upTo: Int
    ): List<ChatMessage> {
        val request = ArrayList<ChatMessage>(all.size - upTo + 1)
        if (summary.isNotEmpty() && upTo > 0) {
            request.add(ChatMessage(role = "system", content = contextSummarySystemText(summary)))
        }
        for (i in upTo until all.size) request.add(all[i])
        return request
    }
}

/**
 * 上下文分段估算（粗估 tokens，口径同 [ContextCompactor]）。
 *
 * 为什么把「消息」拆成 user / assistant / tool 三段：历史里三者的增长速度完全不同
 * （工具结果才是真正的大头），只给一个合计看不出该压缩谁。
 *
 * 六段合起来才是**整份请求**（提示词 + 摘要 + 工具表 + 三类消息），
 * 水位那条只按「消息 + 摘要」算，两者口径不同、数值不等，界面上必须分开说明。
 */
data class Breakdown(
    /** 系统提示词正文（**不含**会话摘要与 Skill 段）。 */
    val systemTokens: Int = 0,
    /** 技能目录（`<available_skills>` 那一段）单独估算。 */
    val skillTokens: Int = 0,
    /** 会话摘要：它是拼进 system 的一段，单列出来，否则「提示词」会显得莫名其妙地大。 */
    val summaryTokens: Int = 0,
    val toolTokens: Int = 0,
    val userTokens: Int = 0,
    val assistantTokens: Int = 0,
    val toolResultTokens: Int = 0
) {
    /** 三段的合计（旧界面口径「消息占多少」，也是水位里除提示词与工具表之外的部分）。 */
    val messageTokens: Int get() = userTokens + assistantTokens + toolResultTokens

    /** 整份请求的估算：提示词 + 技能 + 摘要 + 工具表 + 三类消息（= 成分条七段之和）。 */
    val totalTokens: Int
        get() = systemTokens + skillTokens + summaryTokens + toolTokens + messageTokens
}

/**
 * 本会话的时间账：模型等待 / 工具执行各自的累计毫秒数，外加会话累计输出 tokens。
 *
 * 分母都是「本会话」，不是全局：用户看的是这条会话到底把时间花在哪。
 */
data class TimingSnapshot(
    val modelMillis: Long = 0,
    val toolMillis: Long = 0,
    /** 本会话累计的输入 / 输出 tokens（状态行右侧那枚胶囊报的是两者之和）。 */
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    /** 上一轮回复的模型耗时与输出 tokens：输出速度只用这一对算（累计值在旧会话里是残缺的）。 */
    val lastTurnModelMillis: Long = 0,
    val lastTurnOutputTokens: Int = 0,
    /** 提示词缓存的累计命中 / 未命中 / 写入输入 tokens。 */
    val cacheHitTokens: Int = 0,
    val cacheMissTokens: Int = 0,
    val cacheWriteTokens: Int = 0,
    /** 首 token 等待累计与次数、纯生成时长与输出 tokens（速度与 TTFT 的分母）。 */
    val ttftMillis: Long = 0,
    val ttftCount: Int = 0,
    val genMillis: Long = 0,
    val genTokens: Int = 0
) {
    /** 首 token 平均（毫秒）；一次都没等到过就是 null，界面显示「—」。 */
    val ttftAverageMillis: Long? get() = if (ttftCount > 0) ttftMillis / ttftCount else null

    /**
     * 输出速度（tok/s）：分子是输出 tokens，分母只算「第一个字到最后一个字」。
     *
     * 为什么**不**用累计模型耗时：该口径含等待首字的时间，网络较慢时会把速度压得远低于实际。
     */
    val tokensPerSec: Int?
        get() = if (genMillis > 0L && genTokens > 0) ((genTokens * 1000L) / genMillis).toInt() else null

    /**
     * 缓存命中率（0–100）；服务端从没报过缓存字段就是 null，界面显示「—」。
     *
     * 分母与气泡「本轮用量」同口径，含缓存写入：读写各占一份输入，只算读和未命中会把
     * 写入那一份从分母里漏掉，Anthropic 兼容端点上算出的命中率偏高。
     */
    val cacheHitPercent: Float?
        get() {
            val total = cacheHitTokens + cacheMissTokens + cacheWriteTokens
            return if (total > 0) cacheHitTokens * 100f / total else null
        }
}
