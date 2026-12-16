package com.zmf.agent.capability.loop

import com.zmf.agent.capability.context.clear.ClearConsent
import com.zmf.agent.capability.context.bands.ContextGate
import com.zmf.agent.capability.context.bands.ContextGateRegistry
import com.zmf.agent.capability.context.ContextCompactor
import com.zmf.agent.capability.context.ContextPolicy
import com.zmf.agent.capability.context.ToolResultPruner
import com.zmf.agent.capability.context.sanitizeToolPairing
import com.zmf.agent.capability.prompt.AgentInstructions
import com.zmf.agent.capability.prompt.PromptBuilder
import com.zmf.agent.capability.prompt.PromptInput
import com.zmf.agent.infra.llm.AnthropicMessagesProvider
import com.zmf.agent.infra.llm.ChatRequest
import com.zmf.agent.infra.llm.LlmEvent
import com.zmf.agent.infra.llm.LlmFailureCodes
import com.zmf.agent.infra.llm.LlmProvider
import com.zmf.agent.infra.llm.ProviderCatalog
import com.zmf.agent.infra.llm.ToolSpec
import com.zmf.agent.infra.llm.UsageBuckets
import com.zmf.agent.core.log.FileLog
import com.zmf.agent.core.log.Lvl
import com.zmf.agent.core.llm.CacheAudit
import com.zmf.agent.capability.tools.displayName
import com.zmf.agent.core.model.ChatMessage
import com.zmf.agent.core.model.ImageMeta
import com.zmf.agent.core.model.ORIGIN_JOB
import com.zmf.agent.core.model.ORIGIN_RECOVERY
import com.zmf.agent.core.model.ORIGIN_SUBAGENT
import com.zmf.agent.core.model.ORIGIN_TOOL_IMAGE
import com.zmf.agent.core.model.TOOL_IMAGE_NOTICE_PREFIX
import com.zmf.agent.core.model.ToolCall
import com.zmf.agent.capability.subagent.SubAgentNotices
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.ToolRegistry
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.capability.tools.spill.SpillStore
import com.zmf.agent.capability.jobs.JobRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 工具行原文截断上限（裁定 E：不去原文、按长度截断，上限值取 120 字）。
 *
 * 依据：120 字足以识别「哪个工具、什么形态的参数」（约等于工具名 + 参数首层结构），
 * 是会话落盘折叠预算头部保留量（4096 字，_Docs/上下文与落盘.md §1.3）的约 3%；
 * 调研判据 8 的「均值 ≤120 B/行」按去原文口径设计，与裁定 E 冲突时按裁定保留截断原文，
 * 全文仍按 sid 在 `sessions/<sid>.jsonl` 取（同一事实只在 JSONL 存全文）。
 */
private const val TOOL_LOG_TEXT_CAP = 120

/** 失败结果里提取稳定错误码（如 `E_SERVICE_UNAVAILABLE`）写进 `code=` 字段；成功行留空。 */
private val TOOL_LOG_CODE = Regex("""\[(E_[A-Z0-9_]+)""")

/** 循环过程中的界面回调；AgentLoop 本身不碰 Compose。 */
interface AgentUi {
    /** 每轮开始前回调轮次序号（从 1 起）；界面只用来显示进度，不参与控制流。 */
    fun onRound(round: Int)
    /** 工具调用即将执行时回调；界面据此先摆出「执行中」的卡片。 */
    fun onToolStarted(call: ToolCall)
    /** 工具执行结束（含失败）时回调一次；界面据此换成最终结果。 */
    fun onToolFinished(call: ToolCall, result: ToolResult)
    /**
     * 一次请求的用量（已按服务商口径归一化，见 [UsageBuckets]）。
     *
     * 仅由该回调统一上报：界面累计成本轮的用量，定时任务与子智能体不关心。
     */
    fun onUsage(usage: UsageBuckets)
    /** 本轮以失败收尾时回调一句给人看的错误；被恢复掉的失败不会触发。 */
    fun onError(message: String)

    /**
     * 终态失败：一次请求在自动重试全部用尽（或本就不该重试）后失败，回合即将收尾。
     *
     * [code] 是稳定分类（见 LlmFailureCodes），界面把失败写进消息流内的错误节点时一并落盘。
     * 默认转给 [onError]，未接错误节点的调用方（定时任务 / 子智能体）行为不变。
     */
    fun onFailure(code: String, message: String) {
        onError(message)
    }

    /**
     * 自动重试排期：null = 重试结束（成功、放弃或被取消）。
     *
     * 只用于界面的倒计时节点；默认空实现，后台路径不显示重试状态。
     */
    fun onModelRetry(info: ModelRetryInfo?) {}

    /**
     * 一次回复的时间统计（毫秒）：模型流累计 + 工具执行累计，循环结束时回调一次。
     *
     * 提供默认空实现：定时任务与子智能体无需计时，不应被迫实现空方法。
     */
    fun onTiming(modelMillis: Long, toolMillis: Long) {}

    /**
     * 一次回复的输出侧统计（本回合）：首 token 等待与纯生成时长、输出 tokens。
     *
     * 单独提供默认空实现，以免影响定时任务与子智能体：它们不显示速度，也不应被迫接收这四个数值。
     * 口径说明：[ttftMillis]/[ttftCount] 为各次请求「发出 → 第一个字」的平均分母；
     * [genMillis] 仅计算「第一个字 → 最后一个字」，不含首字等待，输出速度才具有意义。
     */
    fun onOutputTiming(timing: OutputTiming) {}
}

/**
 * 一次自动重试的排期信息，供界面画倒计时节点（与 DSH 的 model-retry 节点同口径）。
 *
 * [retry] 从 1 起：第 1 次重试表示原始请求失败后的第一次重发。
 * [delayMs] 是本次等待时长（优先 Retry-After，否则本地指数退避）。
 */
data class ModelRetryInfo(
    val retry: Int,
    val maxRetries: Int,
    val delayMs: Long,
    val failureCode: String,
    val failureMessage: String
)

/** 输出侧统计；[ttftCount] 为请求次数，[ttftMillis] 为这些请求的首字等待之和。 */
data class OutputTiming(
    val ttftMillis: Long = 0,
    val ttftCount: Int = 0,
    val genMillis: Long = 0,
    val genTokens: Int = 0,
    /** 生成阶段的细分：思考块 / 正文块 / 工具参数块（互不重叠，来自流式事件类型切换）。 */
    val reasoningMillis: Long = 0,
    val textMillis: Long = 0,
    val toolArgMillis: Long = 0,
    /** 本次回复实际执行的工具调用次数。 */
    val toolCalls: Int = 0
)

/**
 * AgentLoop 组装请求视图时读的摘要状态（内存态，由 ChatViewModel 维护；落盘字段在 ChatSession 里）。
 *
 * [text] 空串 = 没有摘要，请求视图就是 summaryUpTo 之前的全量原文。
 * [fallback] = 上次摘要失败，只发最近 fallbackKeepRounds 轮。
 */
data class ContextSummaryState(
    val text: String = "",
    /** 摘要覆盖到的消息下标，必须是 user 消息边界；越界 / 不是边界时整份摘要都不用（发全量最安全）。 */
    val upTo: Int = 0,
    val fallback: Boolean = false
)

/**
 * Agent 主循环：请求 → 流式输出 → 若有工具调用则执行并回填 → 再次请求，直至模型不再请求工具。
 *
 * 消息列表由调用方持有（Compose 的 SnapshotStateList），循环内部只追加或替换，
 * 界面因此能实时显示「思考 / 正文 / 工具卡」三种状态，历史无需再同步一份。
 */
class AgentLoop(
    private val provider: LlmProvider,
    private val registry: ToolRegistry,
    private val model: String,
    private val maxRounds: Int = 10,
    /** 每次请求前读取当前模型；子智能体跟随主会话当前设置，null 时用构造时的 model。 */
    private val requestModel: (() -> String)? = null,
    /** 每次请求前读取当前思考开关与强度；null 时用 run 参数。 */
    private val requestThinking: (() -> Pair<Boolean, String?>)? = null,
    /** 上下文压缩策略；每次请求前读取，修改设置后立即生效。 */
    private val contextPolicy: () -> ContextPolicy = { ContextPolicy() },
    /** 当前会话的摘要状态；同样每次请求前读取，摘要生成后即可生效。 */
    private val contextState: () -> ContextSummaryState = { ContextSummaryState() },
    /**
     * 系统提示词输入（环境 / 权限档 / Skill / 附加指令 / 覆盖）。
     *
     * 同样每次请求前读取：切换工作区、权限档或附加指令，均无需重建 AgentLoop。
     * 默认值为兜底输入，调用方尚未接线时也能获得身份、环境与「工作区档」提示。
     */
    private val promptProvider: () -> PromptInput = { PromptInput() },
    /**
     * 当前 provider × 模型的窗口，仅用于提示词「偏长」告警线。
     *
     * 以前这里取默认 1,048,576，小窗口模型会算出错误的告警线；默认值保留只为未接线的调用方兜底。
     */
    private val windowTokens: () -> Int = { ProviderCatalog.DEFAULT_CONTEXT_WINDOW },
    /**
     * 三线闸门（阶段 2）：请求装配时问「要不要提示」，步边界问「要不要强制压缩」。
     *
     * 默认从进程登记处取（见 `ContextGateRegistry`）：构造点分散在聊天页、定时任务与子智能体，
     * 逐个加参数会扩散改动面。定时任务与子智能体那条路径不登记，于是没有闸门——后台本就不生成摘要。
     * 没有闸门时行为与阶段 1 完全一致：不提示、不压缩，只沿用已有的摘要视图。
     */
    private val contextGate: () -> ContextGate? = { ContextGateRegistry.current }
) {

    /**
     * 上次注入的工作区指令指纹，仅用于在日志中标记「内容已变」，不参与是否注入的判断。
     *
     * 为什么不依据指纹决定是否注入：指令仅进入请求视图、不写入 messages，请求视图每轮重建，
     * 按指纹跳过将导致第 2..N 轮工具调用缺少工作区约定。
     */
    private var injectedInstructionsHash: String? = null

    /**
     * 该次循环取哪个上下文闸门。
     *
     * 主会话用登记处的当前闸门；子智能体只接受自身上下文运行时（[ContextGate.forSubAgent]），
     * 避免把父会话闸门误用到不属于它的回合里。
     */
    private fun gateFor(ctx: ToolContext): ContextGate? =
        if (ctx.isSubAgent) contextGate()?.takeIf { it.forSubAgent } else contextGate()

    /** 当前请求使用的模型；子智能体每次请求读取主会话设置。 */
    private fun effectiveModel(): String = requestModel?.invoke()?.takeIf { it.isNotBlank() } ?: model

    /**
     * 本回合的清空授权状态：首次调用时从 `ClearConsent` 取定，此后整回合不再变化。
     *
     * 取定一次、不在每步重读，是为了让同一回合内的 system 首段逐字节稳定（缓存不变量）；
     * 跨回合会重新取，因为新建循环实例本就不承载上一回合的状态。
     *
     * 子智能体一律不给：它的 `sessionId` 指向父会话，授权行会让它替父会话清空。
     */
    private fun clearConsentThisTurn(ctx: ToolContext): Boolean {
        clearConsentForTurn?.let { return it }
        val granted = !ctx.isSubAgent && ClearConsent.peek(ctx.sessionId)
        clearConsentForTurn = granted
        if (granted) {
            FileLog.log(
                "context",
                "系统提示附清空授权行（本回合内固定）：" + ctx.sessionId,
                sessionId = ctx.sessionId
            )
        }
        return granted
    }

    /**
     * 本回合「尚未发出」的消息下标下界，由 [run] 在开局时确定。
     *
     * 运行时快照只允许挂在这个下标及之后的消息上：这条消息是本回合新出现的，
     * 还没进过任何请求，所以写它不会改动已发出的历史字节。下标低于它的消息一律只读，
     * 需要更新状态时改为在请求末尾追加一条独立快照消息。
     */
    private var turnSnapshotFrom = Int.MAX_VALUE

    /**
     * 本回合是否已经做过快照落位（挂载或决定追加）。
     *
     * 挂载只允许发生在**本回合首次组装请求**时：一旦请求发出去，那条 user 消息就成了历史，
     * 再回填就等于改写历史中段字节。此后本回合的快照变化一律在请求末尾追加。
     */
    private var snapshotDecided = false

    /**
     * 本回合进入快照落位判定的请求序号（从 1 起），**仅用于日志，不参与判定**。
     *
     * 快照落位原先是静默的，真机日志无法区分「挂载 / 追加 / 判定不发」；
     * 这个序号只给 `snapshot` 前缀的日志提供「本回合第几次请求」的上下文，不参与任何分支条件。
     */
    private var snapshotSeq = 0

    /**
     * 本回合是否把清空授权行拼进 system；null = 本回合还没有组装过请求。
     *
     * 只在**本回合首次组装**时读一次授权表：授权一次性，工具消费之后状态就变了；若每步都重读，
     * 同一回合内 system 首段会中途改写，该回合其余步骤的前缀缓存全部作废。
     * 冻结到回合末不影响语义——一次授权只对应一次清空，重复调用本来就会被工具拒绝。
     */
    private var clearConsentForTurn: Boolean? = null

    /**
     * 上一轮 provider 流的毫秒数。
     *
     * 计时必须紧贴 stream / collect 的边界：streamOnce 还需拼装提示词、读取工作区指令，
     * 将这部分计入模型耗时会把磁盘 IO 混入模型统计。
     */
    private var lastStreamMillis = 0L

    /** 上一次请求「发出 → 第一个字」的毫秒数；一次都没出字（失败 / 只调工具）时保持 0。 */
    private var lastTtftMillis = 0L

    /** 上一次请求「第一个字 → 最后一个字」的毫秒数：输出速度只用这一段，不含等首字。 */
    private var lastGenMillis = 0L

    /** 上一次请求生成阶段的细分：思考 / 正文 / 工具参数各自的毫秒（按事件类型切块累计）。 */
    private var lastReasoningMillis = 0L
    private var lastTextMillis = 0L
    private var lastToolArgMillis = 0L

    /** 上一次请求的输入缓存命中 token 数（服务端没返回就是 0）。 */
    private var lastCachedTokens = 0

    /**
     * 缓存归因基线：上一次请求的输入总量 / 模型 / 是否上报过缓存 / 结束时间。
     *
     * 只用于下一次请求的归因，不参与请求组装；失败轮不更新基线（没有可信用量）。
     */
    private var prevPromptTokens: Int? = null
    private var prevModel: String? = null
    private var prevReportedCache = false
    private var prevFinishedAt: Long? = null

    /**
     * 最近一次请求的缓存未命中归因（内存态）。
     *
     * 只供日志复核与后续任务读取：不落盘、不进请求，也不接界面（本批不做 UI 展示）。
     */
    var cacheAudit: CacheAudit.Result? = null
        private set

    /** 上一次请求的输出 tokens（来自 usage）：生成速度的分子。 */
    private var lastRequestOutputTokens = 0

    /**
     * 本次尝试失败时向用户展示的完整语句（可能带有「请求失败（HTTP 400）：」前缀）。
     *
     * 为什么先保存、由 run 统一上报：流开始报错时尚未确定能否「压缩后重发」，
     * 立即调用 ui.onError 会使恢复成功后界面仍保留一条已失败的红色提示。
     */
    private var lastFailure = ""

    /**
     * 同上，仅保存提供方原文（不含本应用添加的前缀）：判断「是否上下文溢出」需依据原文，
     * 前缀中的 HTTP 码与中文说明不应参与匹配。
     */
    private var lastFailureRaw = ""

    /** 与 [lastFailure] 配套的稳定分类（AUTH / RATE_LIMIT / SERVER ...），由提供方给出。 */
    private var lastFailureCode = ""

    private companion object {
        /**
         * 交计划的工具名。
         *
         * 为什么单独硬编码该名称：写计划是唯一「产出即收尾」的工具，计划已交用户审阅，
         * 若再请求一轮，模型只会补充「以上是计划」，浪费一次请求。
         */
        const val PLAN_TOOL = "write_plan"

        /** 序列哈希的分隔符：消息之间与角色/正文之间各一个，避开正文常见字符组合。 */
        private const val SEQ_DELIM = "\u0001"
        private const val SEQ_ROLE_DELIM = "\u0002"

        /**
         * 按会话记录上一请求的「条数 / 序列哈希 / 仅请求视图尾差条数」，
         * 供序列前缀断言跨回合比较（[AgentLoop] 每回合新建实例，实例字段跨不了回合）。
         * 每次请求整条覆盖，不积累历史。
         */
        private val lastSeqBySession = java.util.concurrent.ConcurrentHashMap<String, Triple<Int, String, Int>>()

        /**
         * 状态变化时写入运行时快照「本轮变化」行的短句。
         *
         * 状态变化不再单独追加「（系统提示）…」消息（该类消息仅在该次请求出现、下一轮即消失），
         * 而是并入快照，与状态行同处一块，模型读取状态时必定同时读取变化提示。
         */
        const val PLAN_MODE_ON_NOTICE = "用户把模式切到了「计划模式」"
        const val PLAN_MODE_OFF_NOTICE = "用户关掉了「计划模式」，回到普通模式"

        /**
         * 达到工具轮数上限后追加的代发指令。
         *
         * 后台执行没有人可以追问，此刻直接收尾会让整轮没有正文；要求模型基于已获信息作答，
         * 再由调用方以空工具表重发一次，即可保证无人值守路径一定有产出。
         */
        const val WRAP_UP_PROMPT =
            "本轮工具调用次数已达上限。请直接基于上文已经获取到的信息给出最终答复，" +
                "不要再调用任何工具；若信息确实不足，请在答复中说明缺少哪部分信息。"

        /**
         * 自动重试参数，与 DSH 的默认策略逐项一致：
         * 最多 5 次、初始 500ms、指数翻倍、上限 10s、±10% 抖动；优先采用服务端 Retry-After。
         */
        const val RETRY_MAX = 5
        const val RETRY_INITIAL_DELAY_MS = 500L
        const val RETRY_MAX_DELAY_MS = 10_000L
        const val RETRY_JITTER_RATIO = 0.1

    }

    /** 上一次请求的前缀指纹（system 长度 / 摘要 + 工具表摘要）：变化时记录一行 [cache] 日志。 */
    private var lastCacheFingerprint: String? = null

    /** 前缀指纹用的 8 位摘要：仅用于判断「是否变化」，不用于任何安全用途。 */
    private fun shortHash(text: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-1")
            .digest(text.toByteArray(Charsets.UTF_8))
        val out = StringBuilder(8)
        for (i in 0 until 4) {
            val v = digest[i].toInt() and 0xFF
            out.append("0123456789abcdef"[v shr 4]).append("0123456789abcdef"[v and 0x0F])
        }
        return out.toString()
    }

    /** 日志摘录一条请求消息：角色 + 正文前缀（换行折叠成空格），用于核对注入点相邻关系。 */
    private fun describeTail(message: ChatMessage?): String =
        if (message == null) {
            "无"
        } else {
            message.role + ":" + message.content.replace("\n", " ").take(48)
        }

    /** 当前路由是否支持「历史内 system 更新」：只有原生协议且模型能力位为真时才成立。 */
    private fun supportsMidConvoSystem(): Boolean =
        (provider as? AnthropicMessagesProvider)?.supportsMidConvoSystemMessages(effectiveModel()) == true

    /**
     * 当前路由是否走 Files 的「路径直传」：图片由 provider 按工作区路径逐张读文件上传。
     *
     * 为真时请求视图里不再挂任何 base64——挂载会把全部历史图同时驻留内存，正是 OOM 峰值来源。
     * 判定与 provider 内部同源（[AnthropicMessagesProvider.usesFileImages]），两处不能各说各话：
     * 一边不挂 base64、另一边却要内联，图片会静默丢失。
     */
    private fun usesFileImages(): Boolean =
        (provider as? AnthropicMessagesProvider)?.usesFileImages(effectiveModel()) == true

    /**
     * 稳定层在请求里的落位：位置 0 的文本一经发出即固定，文本变化改为在历史之后追加。
     *
     * 位置 0 是 provider 前缀缓存的第一段，替换它会让整段历史从第一个字节起失效。
     * 因此文本变化时保留位置 0 的旧文本不动，把**完整的新稳定层**追加到请求末尾，
     * 由端点按「最新一条 system 即完整有效提示」解读（与 DSH 的 node 0 + 追加节点同构）。
     * 追加只进请求视图：不写回 messages、不落盘。
     *
     * 按会话记两份进程内存状态（[pinnedOrigin] / [pinnedEmitted]）：messages 从不保存 system 消息，
     * 稳定层也无法从历史重建，所以进程重启后只能按当前文本重新定基准（本次请求为替换）。
     *
     * 追加文本只存在于请求视图，不写回 messages；因此只要当前文本仍不同于位置 0，
     * 每一条后续请求都必须在末尾重发它，否则下一轮模型就看不到这份新文本。
     * [StableSystemPins] 记录的「上次发出」只用于判断是否要记一行日志，不决定是否追加。
     * 位置 0 则**始终**用最初的原始文本，绝不用最新文本——那等于改写前缀，正是本方法要避免的。
     *
     * 不做追加的两种情况：子智能体（固定 systemOverride，稳定层恒定，没有可追加的内容）、
     * 通道不支持历史内 system（没有追加通道，只能替换位置 0，保持原行为）。
     *
     * @return 位置 0 的文本 to 需要追加到末尾的文本；前者为 null 表示本次不输出 system
     */
    private fun stableSystemFor(toolContext: ToolContext, current: String?): Pair<String?, String?> {
        if (current == null) return null to null
        if (toolContext.isSubAgent || !supportsMidConvoSystem()) return current to null
        val resolved = StableSystemPins.resolve(toolContext.sessionId, current)
        if (resolved.changed) {
            // 变更只在真发生时记一行：稳定层通常逐轮不变，安静才说明前缀没被动过
            FileLog.log(
                "prompt",
                "稳定层文本已变：位置 0 保留旧文本（" + resolved.origin.length + " 字），" +
                    "末尾追加新文本（" + current.length + " 字）"
            )
        }
        return resolved.origin to resolved.appended
    }

    /**
     * 用历史里最后一条带用量的 assistant 回填归因基线。
     *
     * 聊天页每回合 `newLoop()` 重建实例：不回填的话，跨回合的第一个请求会被误判为「首轮」。
     * 失败轮不写用量（promptTokens = 0），自然跳过。
     */
    private fun seedBaseline(messages: List<ChatMessage>) {
        if (prevPromptTokens != null) return
        val last = messages.lastOrNull { it.role == "assistant" && it.promptTokens > 0 } ?: return
        prevPromptTokens = last.promptTokens
        prevModel = last.usageModel.ifEmpty { null }
        prevReportedCache = last.usageCacheReported
        prevFinishedAt = last.createdAt
    }

    /**
     * 执行一次完整回复。
     *
     * @param userText 这条提问的正文；**null = 不追加新的用户消息**，直接在当前历史之后继续执行。
     *   插话（忙时写入历史的那条 user 消息）之后本轮可能已结束，需要再执行一回合接续，
     *   此时不得重复追加相同消息，否则模型会看到同一提问出现两次。
     */
    suspend fun run(
        messages: MutableList<ChatMessage>,
        userText: String?,
        thinking: Boolean,
        thinkingEffort: String?,
        toolContext: ToolContext,
        ui: AgentUi,
        /** 这条提问附带的图片：工作区相对路径（随会话落盘，模型与界面都能按路径回溯原图）。 */
        images: List<String> = emptyList(),
        /**
         * [images] 对应的 base64 data URL，只对本次请求有效（不落盘）。
         *
         * 由调用方读盘后即时生成：模型接口需要 data URL，磁盘上仅有文件；将其存入会话会使 sessions.json 膨胀。
         */
        imageDataUrls: List<String> = emptyList(),
        /**
         * 历史图片 + 本轮新图的 base64 override：key = 图片相对路径（如 uploads/img-xxx.png），value = dataUrl。
         *
         * 不修改 Session 的 messages 对象（否则 base64 在内存中累积导致 OOM），
         * 仅在组装 request 视图时，对每条带 images 路径的 user 消息按路径查此 Map，
         * 命中则 clone 消息 + 临时挂上 base64，用完 GC 回收。
         */
        imageDataUrlByPath: Map<String, String> = emptyMap(),
        /**
         * 上下文溢出的恢复入口：返回 true = 已经压过、请求视图需要重建。
         *
         * 默认 null：子智能体与定时任务没有摘要能力，也不应被这条恢复路径改变行为。
         * 仅在压缩功能开启且调用方确实接入该回调时重发一次，且只重发这一次。
         */
        onOverflow: (suspend () -> Boolean)? = null,
        /**
         * 落盘检查点：调用方在这里把会话写进磁盘。
         *
         * 两个必设屏障：**发送模型请求之前**（内容 = 已提问 + 已获取的结果）、**执行有副作用的工具之前**
         * （内容 = 已记录的调用意图）。此前仅在回合结束时落盘，进程被杀会丢失整轮：实测曾出现
         * 19 条降至 14 条。null = 不落盘（子智能体 / 定时任务按原逻辑执行）。
         */
        onCheckpoint: (suspend (String) -> Unit)? = null,
        /**
         * [userText] 是不是 App 代发的。
         *
         * 只有真实用户输入才可能构成高危操作的一次性授权；计划页的「按计划开始执行」
         * 由 App 以 user 角色代发，必须标记为 true：否则模型可将授权码写入计划，
         * 用户点击按钮即形成一次伪造授权。
         */
        userTextProgrammatic: Boolean = false,
        /**
         * 本轮是否无人值守（定时任务等后台执行方）。
         *
         * 为 true 时，达到工具轮数上限不直接报错收尾，而是追加代发指令、以空工具表再请求一次，
         * 保证后台路径仍产出正文；聊天页保持 false，行为与原来一致。
         */
        unattended: Boolean = false,
        /**
         * 朗读口径文本：仅在**本回合由循环代为追加 opener**（[userText] 非空）时使用，写进该条
         * opener 的 `ttsNotice` 字段并随消息持久化。聊天页的 opener 由调用方先行追加（字段已在消息上），
         * 传默认值即可。判定见 [com.zmf.agent.capability.prompt.TtsPromptInjection]。
         */
        ttsNoticeOnUserText: String? = null,
        /** 与 [ttsNoticeOnUserText] 配套的口径种类（`speak` / `plain`），供状态表校验。 */
        ttsNoticeKindOnUserText: String = "",
        /**
         * 已由调用方落盘的提问消息：非 null 时直接接进本轮开头，不再按 [userText] 自造一条。
         *
         * 定时任务用它在「提问先落盘、再执行」之后把**同一条对象**交给循环：自造副本的
         * `createdAt` 与盘上那条不同，后台检查点的差分会把同一句提问当成新消息重复追加。
         */
        opener: ChatMessage? = null
    ): Int {
        if (opener != null) {
            messages.add(opener)
        } else if (userText != null) {
            messages.add(
                ChatMessage(
                    role = "user",
                    content = userText,
                    images = images,
                    imageDataUrls = imageDataUrls,
                    programmatic = userTextProgrammatic,
                    ttsNotice = ttsNoticeOnUserText.orEmpty(),
                    ttsNoticeKind = if (ttsNoticeOnUserText.isNullOrEmpty()) "" else ttsNoticeKindOnUserText
                )
            )
        }
        // 本回合的开局边界：最后一条是 user 时它可能还没发出（调用方在起跑前写入正文），
        // 允许挂快照；否则只有本回合内新增的消息（下标 >= 当前长度）才允许挂。
        turnSnapshotFrom = if (messages.lastOrNull()?.role == "user") messages.size - 1 else messages.size
        snapshotDecided = false
        snapshotSeq = 0
        seedBaseline(messages)
        var round = 0
        var modelMillis = 0L
        var toolMillis = 0L
        // 输出侧账目：首字等待按请求累加，生成时长只累计真正出过字的那些请求
        var ttftMillis = 0L
        var ttftCount = 0
        var genMillis = 0L
        var genTokens = 0
        var reasoningMillis = 0L
        var textMillis = 0L
        var toolArgMillis = 0L
        var toolCalls = 0
        /** 把最近一次请求的耗时与输出侧账目并入本轮累计（正常轮、溢出重发、收尾各一次）。 */
        fun accrue() {
            modelMillis += lastStreamMillis
            if (lastTtftMillis > 0) {
                ttftMillis += lastTtftMillis
                ttftCount++
            }
            genMillis += lastGenMillis
            genTokens += lastRequestOutputTokens
            reasoningMillis += lastReasoningMillis
            textMillis += lastTextMillis
            toolArgMillis += lastToolArgMillis
        }
        try {
            while (round < maxRounds) {
                round++
                ui.onRound(round)
                // 后台任务结算的「繁忙注入」：每轮开始前，把本会话新结算的任务作为一条代发 user 消息
                // 接进历史，让模型在这一轮就去 job_output 读结果。取走即清空，每个结算只注入一次。
                val finished = JobRegistry.drainNotifications(toolContext.sessionId)
                if (finished.isNotEmpty()) {
                    messages.add(
                        ChatMessage(
                            role = "user",
                            content = JobRegistry.notificationText(finished),
                            programmatic = true,
                            // 只给模型读：界面按「后台任务状态更新」的触发行展示，不画成用户气泡
                            origin = ORIGIN_JOB
                        )
                    )
                    FileLog.log(
                        "jobs",
                        "繁忙注入：会话 " + toolContext.sessionId + " 有 " + finished.size +
                            " 个后台任务已结算"
                    )
                }
                // D2 子智能体结论转交：与后台任务的繁忙注入并列，下一轮开头取走并追加为
                // 代发 user 消息（origin=ORIGIN_SUBAGENT）。界面画成「子智能体结论回传」触发行，不计轮次。
                val notices = SubAgentNotices.drain(toolContext.sessionId)
                if (notices.isNotEmpty()) {
                    for (notice in notices) {
                        messages.add(
                            ChatMessage(
                                role = "user",
                                content = notice,
                                programmatic = true,
                                origin = ORIGIN_SUBAGENT
                            )
                        )
                    }
                    FileLog.log(
                        "subagent",
                        "结论转交：会话 " + toolContext.sessionId + " 共 " + notices.size + " 条子智能体结论进上下文"
                    )
                }
                var assistantIndex = messages.size
                messages.add(ChatMessage(role = "assistant", content = ""))
                var completed =
                    streamOnce(
                        messages, assistantIndex, thinking, thinkingEffort, toolContext, ui, onCheckpoint,
                        imageDataUrlByPath = imageDataUrlByPath
                    )
                accrue()

                // 溢出恢复：只提供一次机会。
                // 为什么不是「重试到成功」：溢出说明发送内容过多，压缩一次仍不足时应让用户知晓，
                // 否则会在同一轮重复消耗整次请求。
                if (!completed && canRecoverOverflow(onOverflow)) {
                    FileLog.log(
                        "context",
                        "溢出恢复：压缩后重发第 " + round + " 轮（原文：" + lastFailureRaw.take(200) + "）"
                    )
                    val compacted = onOverflow != null && onOverflow.invoke()
                    if (compacted) {
                        // 失败的尝试已删除占位消息，此处按当前长度重新占位
                        assistantIndex = messages.size
                        messages.add(ChatMessage(role = "assistant", content = ""))
                        completed =
                            streamOnce(
                                messages, assistantIndex, thinking, thinkingEffort, toolContext, ui, onCheckpoint,
                                imageDataUrlByPath = imageDataUrlByPath
                            )
                        accrue()
                    }
                }
                if (!completed) {
                    // 无法恢复（未接线 / 未开启压缩 / 压缩未生效）或重发仍失败：原样返回提供方信息，
                    // 不包装为「压缩失败」，也不吞没：用户需要看到提供方的原始说明
                    if (lastFailure.isNotEmpty()) ui.onFailure(lastFailureCode, lastFailure)
                    return round
                }
                val calls = messages.getOrNull(assistantIndex)?.toolCalls.orEmpty()
                if (calls.isEmpty()) return round

                // 本轮产出计划后立即结束：计划已落地，不再请求下一轮
                var producedPlan = false
                // 工具结果必须紧跟所属的 assistant(tool_calls)：插话可能已经追加在本轮末尾，
                // 结果按顺序插在 assistant 之后，插话自然留在最后——下一次请求先读工具结果、再读插话，
                // 与 DSH 的「插话投递到下一步」一致，且不会把工具调用与结果拆开（拆开就是 400）。
                var toolInsertAt = assistantIndex + 1
                // 工具回传的图片：先收集，等本批工具结果全部写入后再统一追加。
                // 图片以独立的 user 消息回传模型，若夹在 tool 消息之间会打断 tool_calls 与结果的配对。
                val imageFollowUps = ArrayList<ChatMessage>()
                // 工具并发边界（与 DSH 的 executionMode 同口径）：只有声明并发安全且本次不写盘的
                // 调用可重叠（当前为子智能体类），其余每个调用独占一段、构成屏障。
                // 消息仍只由本协程按模型顺序回注，配对与顺序不因并发改变。
                for (batch in ToolBatch.plan(calls) { registry.parallelSafe(it) }) {
                    for (call in batch.calls) {
                        ui.onToolStarted(call)
                        toolCalls++
                        if (call.name == PLAN_TOOL) producedPlan = true
                        // 屏障②：执行有副作用的工具之前落盘。
                        // 仅为「已派发」保留证据：若在工具执行中崩溃，重载后能看到该调用并补一条「结果未知」，
                        // 而非让模型误判未执行或已执行。只读工具不写盘，避免多余的 IO。
                        if (registry.mutates(call)) checkpoint(onCheckpoint, "before-tool:" + call.name)
                    }
                    // 工具耗时按段墙钟计：并发段只算一次重叠区间，避免把并行时长累加成多份
                    val toolStartedAt = System.nanoTime()
                    val results = executeToolBatch(batch) { call ->
                        withContext(Dispatchers.IO) { registry.execute(call, toolContext) }
                    }
                    toolMillis += (System.nanoTime() - toolStartedAt) / 1_000_000
                    // 本段工具墙钟（并发段重叠只计一次）：接进工具行的 dur_ms 字段（调研 4.3）
                    val batchMillis = (System.nanoTime() - toolStartedAt) / 1_000_000
                    for ((index, call) in batch.calls.withIndex()) {
                        val raw = results[index]
                        // 超长输出不整段写入上下文：落盘后仅返回「头 + 省略 + 尾 + 文件路径」，
                        // 模型需要细节时再用 read_file 分页读取。
                        val result = if (raw.ok) {
                            val spilled = withContext(Dispatchers.IO) {
                                SpillStore.process(toolContext.context, toolContext.sessionId, call.name, raw.text)
                            }
                            if (spilled.spilled) {
                                // 仅替换正文：图片字段属于本次结果，不得因文本落盘而丢失
                                if (raw is ToolResult.Ok) raw.copy(text = spilled.text)
                                else ToolResult.Ok(spilled.text)
                            } else {
                                raw
                            }
                        } else {
                            raw
                        }
                        // 工具行 = 检索键 + 结论（裁定 E：args/result 保留原文但截断到 TOOL_LOG_TEXT_CAP；
                        // 全文只在会话 JSONL，轨迹页从 messages 现推，日志不再存第三份全文）
                        FileLog.log(
                            Lvl.INFO,
                            "tool",
                            sessionId = toolContext.sessionId
                        ) {
                            val code = if (result.ok) "" else TOOL_LOG_CODE.find(result.text)?.groupValues?.get(1) ?: ""
                            call.name + " ok=" + result.ok + " dur_ms=" + batchMillis +
                                " code=" + code +
                                " args=" + call.arguments.take(TOOL_LOG_TEXT_CAP) +
                                " result=" + result.text.take(TOOL_LOG_TEXT_CAP)
                        }
                        ui.onToolFinished(call, result)
                        messages.add(
                            toolInsertAt++,
                            ChatMessage(
                                role = "tool",
                                content = result.text,
                                toolCallId = call.id,
                                toolName = call.name,
                                toolOk = result.ok
                            )
                        )
                        if (result is ToolResult.Ok && result.imageDataUrls.isNotEmpty()) {
                            // 该消息只承载图片：不写 usage，programmatic=true 使其不参与轮次统计。
                            // origin 标明来源，界面因此不把它画成用户气泡——图片本身由工具卡呈现
                            // （与 DSH 的 `tool.call.images` 同构），这条消息只负责把图片交给模型。
                            imageFollowUps.add(
                                ChatMessage(
                                    role = "user",
                                    programmatic = true,
                                    origin = ORIGIN_TOOL_IMAGE,
                                    content = TOOL_IMAGE_NOTICE_PREFIX + call.name + " 返回的图片",
                                    images = result.imagePaths,
                                    imageDataUrls = result.imageDataUrls
                                )
                            )
                        }
                    }
                }
                for (message in imageFollowUps) messages.add(toolInsertAt++, message)

                // X04 屏障③：步边界——工具结果回注后、下一次请求前。
                // 一步内多个只读工具之间的进度从此入盘：一步内执行两个工具后杀进程，
                // 重启能看到这一步之前的全部消息与该步结果，不出现整轮丢失
                checkpoint(onCheckpoint, "step")

                // 步边界三线闸门（阶段 2）：工具结果已回注、下一次请求尚未组装，此处判一次水位。
                // 到强制线就地压缩（同一回合最多一次，与回合开局判定共享标记）；提示不在这里注入——
                // 它只进下一次请求的尾部（见上方 [RequestAssembly] 的 contextNotice）。
                gateFor(toolContext)?.compactAtStepBoundary(toolContext.sessionId)

                if (producedPlan) {
                    // 记入日志是因为该轮结束得「早」：无正文、无下一轮，排查时需确认由工具触发
                    FileLog.log("plan", "write_plan 已产出计划，结束本轮")
                    return round
                }
            }
            if (unattended) {
                // 无人值守收尾：后台执行没有人可以追问，直接报错会让整轮没有任何答复，
                // 定时任务据此判为失败并连发失败通知（2026-11-07 新闻任务实测）。
                // 先追加一条代发指令，再以空工具表请求一次：模型此时无法调用工具，只能依据已获信息作答。
                FileLog.log("loop", "达到工具轮数上限 " + maxRounds + "，改为无工具收尾")
                round++
                ui.onRound(round)
                messages.add(
                    ChatMessage(role = "user", content = WRAP_UP_PROMPT, programmatic = true)
                )
                val wrapIndex = messages.size
                messages.add(ChatMessage(role = "assistant", content = ""))
                val wrapped = streamOnce(
                    messages = messages,
                    index = wrapIndex,
                    thinking = thinking,
                    thinkingEffort = thinkingEffort,
                    toolContext = toolContext,
                    ui = ui,
                    onCheckpoint = onCheckpoint,
                    tools = emptyList(),
                    imageDataUrlByPath = imageDataUrlByPath
                )
                accrue()
                // 收尾请求本身失败时仍要留一句原因：调用方据此区分「未产出答复」与「请求失败」
                if (!wrapped && lastFailure.isNotEmpty()) {
                    ui.onFailure(lastFailureCode, "达到工具轮数上限后收尾失败：" + lastFailure)
                }
                return round
            }
            // 非请求类终态失败也走错误节点：主会话重进后仍能看到，不再只留输入框上方临时提示
            ui.onFailure(
                "TOOL_ROUND_LIMIT",
                "本轮已连续调用 " + maxRounds + " 次工具，先停下等你确认下一步。"
            )
            return round
        } finally {
            // 放在 finally：被「停止」打断的那一轮也需上报已消耗的时间，
            // 否则计时仅在成功回合中累计，任务一旦停止即整段丢失
            ui.onTiming(modelMillis, toolMillis)
            ui.onOutputTiming(
                OutputTiming(
                    ttftMillis = ttftMillis,
                    ttftCount = ttftCount,
                    genMillis = genMillis,
                    genTokens = genTokens,
                    reasoningMillis = reasoningMillis,
                    textMillis = textMillis,
                    toolArgMillis = toolArgMillis,
                    toolCalls = toolCalls
                )
            )
        }
    }

    /**
     * 调一次落盘检查点，失败**只记日志、不拦回合**。
     *
     * 此处有意比 fail-closed 更宽松（写入失败也不拦截请求 / 工具）：
     * 写失败几乎只由「磁盘满」这类全局故障引起，此时拦截模型请求会导致用户无法提问，
     * 也无法请求模型协助清理。因此降级为 best-effort，但必须留痕。
     */
    private suspend fun checkpoint(onCheckpoint: (suspend (String) -> Unit)?, reason: String) {
        if (onCheckpoint == null) return
        try {
            onCheckpoint(reason)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLog.log("session", "检查点写盘失败（" + reason + "）：" + (e.message ?: e.javaClass.simpleName))
        }
    }

    /**
     * 被卸载图片的模型可见占位文本，对齐 DSH 的 `offloadedImageText`。
     *
     * 含当前路径与可用时的规范化尺寸、字节数。措辞固定：同一历史每轮生成的文本必须逐字一致，
     * 否则占位文本进入请求正文后会让前缀缓存失效。
     */
    private fun offloadedImageText(path: String, meta: ImageMeta?): String {
        val detail = if (meta != null && meta.width > 0 && meta.height > 0) {
            "（" + meta.width + "x" + meta.height + "，" + (meta.bytes / 1024 / 1024) + "MB）"
        } else ""
        return "［图片已省略：" + path + detail + " 因超出单次请求图片预算未传输］"
    }

    /**
     * 这次失败值不值得试一次「压缩后重发」。
     *
     * 三个条件缺一不可：调用方给了压缩入口、压缩功能是开的、失败原因确实是上下文超限。
     * 前两条保证「未接线的调用方（子智能体 / 定时任务）与未开启压缩的用户」行为完全不变：
     * 未开启压缩则无内容可压，额外执行一次摘要只会增加用户等待时间。
     */
    private fun canRecoverOverflow(onOverflow: (suspend () -> Boolean)?): Boolean {
        if (onOverflow == null) return false
        if (!contextPolicy().enabled) return false
        // 提供方原文优先：本应用添加的中文前缀不参与判断
        return isContextOverflow(if (lastFailureRaw.isNotEmpty()) lastFailureRaw else lastFailure)
    }

    /**
     * 提供方说的是不是「上下文太长」。
     *
     * 为什么仅识别这几组词：各家措辞不同（DeepSeek 常用 "maximum context length" / "too many tokens"），
     * 误判代价明确：浪费一次完整请求，且可能将「网络中断」误判为「上下文溢出」，误导用户。
     * 因此宁可漏判（用户仍可手动触发压缩），也不放宽至「只要提及 token 即判定」。
     */
    private fun isContextOverflow(message: String): Boolean {
        val text = message.lowercase()
        if (text.isEmpty()) return false
        if (text.contains("context length")) return true
        if (text.contains("context window")) return true
        if (text.contains("maximum context")) return true
        if (text.contains("too many tokens")) return true
        // 「exceeds ... token(s)」「... token limit exceeded」这类组合：两个词都得在，避免单词误伤
        if (text.contains("exceeds") && text.contains("token")) return true
        if (text.contains("too long") && text.contains("token")) return true
        return false
    }

    /**
     * 跑一轮流式请求。返回 false 表示这一轮失败，失败原文记在 [lastFailure] / [lastFailureRaw]，
     * 由调用方决定「压缩后重发」还是「直接报给用户」；流中不上报，因为这两种可能尚未区分。
     */
    private suspend fun streamOnce(
        messages: MutableList<ChatMessage>,
        index: Int,
        thinking: Boolean,
        thinkingEffort: String?,
        toolContext: ToolContext,
        ui: AgentUi,
        onCheckpoint: (suspend (String) -> Unit)? = null,
        /** 本次请求下发的工具表；null = 使用注册表当前快照，空表 = 声明「本轮不能调用工具」。 */
        tools: List<ToolSpec>? = null,
        /** 按图片相对路径查 base64 dataUrl，为 request 视图临时挂到消息上。 */
        imageDataUrlByPath: Map<String, String> = emptyMap()
    ): Boolean {
        // 先清零：请求拼装阶段就抛异常时，调用方读到的应该是「这一轮没等到模型」，
        // 而不是上一轮留下的旧耗时
        lastStreamMillis = 0L
        lastTtftMillis = 0L
        lastGenMillis = 0L
        lastReasoningMillis = 0L
        lastTextMillis = 0L
        lastToolArgMillis = 0L
        lastCachedTokens = 0
        lastRequestOutputTokens = 0
        // 失败信息也一样：只属于本次尝试。留着上一次的，会把正常请求误判成「又溢出了」
        lastFailure = ""
        lastFailureRaw = ""
        val history = ArrayList<ChatMessage>(index)
        for (i in 0 until index) history.add(messages[i])
        // 只改「发给模型的请求视图」，messages 与界面历史一律不动
        val policy = contextPolicy()
        val state = contextState()

        // ① 摘要覆盖过的部分不再进入请求：从 user 边界 summaryUpTo 起（分界始终落在整轮开头）
        var start = 0
        var withSummary = false
        // 此处仅判断「是否存在摘要」：摘要开关控制「自动触发」，手动压缩生成的摘要在任何情况下均应生效
        if (state.text.isNotEmpty()) {
            val upTo = state.upTo
            // upTo == history.size 表示「摘要覆盖了全部历史」：此时没有下一条可判角色，
            // 先短路放行，否则会静默退回全量发送（旧写法 `0 until size` 的漏）。
            val boundaryMessage = history.getOrNull(upTo)
            val boundaryOk = boundaryMessage == null || boundaryMessage.role == "user" ||
                (boundaryMessage.role == "assistant" && boundaryMessage.toolCalls.isNotEmpty())
            if (upTo in 0..history.size && boundaryOk) {
                start = upTo
                withSummary = true
            } else {
                // 回滚 / 删除消息后分界可能失效：宁可多带原文，也不将一轮切成半截
                FileLog.log("context", "摘要分界失效（" + upTo + " / " + history.size + " 条），本次退回全量")
            }
        }

        // ② 摘要失败的兜底：只发最近 fallbackKeepRounds 轮原文（整轮边界，工具消息不会断）
        if (policy.enabled && state.fallback) {
            val fallbackStart = history.size - ContextCompactor.compact(history, policy).messages.size
            if (fallbackStart > start) start = fallbackStart
        }

        // 每次请求前读取提示词输入（权限档 / 计划模式均在其中，用户中途切换后下一句即生效）。
        // 摘要不再进入快照 / 提示词：它作为独立的检查点消息插在历史之前（见下方 withSummary 部分）。
        val input = promptProvider()

        // 运行时快照：只挂在本回合新出现、尚未发出的那条 user 消息上，**只写一次**，此后逐字节复用。
        // 必须在下方 sanitized / request 组装**之前**挂载：组装读取的是消息对象，挂载晚一步这一轮
        // 的快照就无法发出，只会在下一轮出现（模型会回答「本轮没有附带新的状态块」）。
        // 「本轮变化」由**历史中最后一份快照**比对得出，不使用实例字段（字段在 run() 开头即被清空，
        // 跨轮切换将无法获得变化提示）。与上一份完全相同则不追加。
        val previous = messages.indices.reversed()
            .map { messages[it].runtimeSnapshot }
            .firstOrNull { it.isNotEmpty() }
        val changeLines = ArrayList<String>(2)
        if (previous != null) {
            if (!previous.contains(PromptBuilder.permissionStateLine(toolContext.permission))) {
                changeLines += "用户把权限档切到了「" + toolContext.permission.displayName() + "」"
            }
            if (!previous.contains(PromptBuilder.planStateLine(input.planMode))) {
                changeLines += if (input.planMode) PLAN_MODE_ON_NOTICE else PLAN_MODE_OFF_NOTICE
            }
        }
        val snapshotOwner = messages.indexOfLast { it.role == "user" }
        // 已发出的消息不得回填快照：回填会改动历史中段字节，从该条起的前缀缓存全部失效。
        // 因此挂载只发生在**本回合首次组装请求**时，且目标必须是本回合新出现的消息
        // （下标不早于 [turnSnapshotFrom]）；之后（工具循环跨分钟、溢出重发、插话续跑）
        // 一律改为在请求末尾追加一条独立快照消息，不写回 messages。
        var appendedSnapshot: String? = null
        PromptBuilder.buildRuntimeSnapshot(input, changeLines, windowTokens())?.let { snapshot ->
            snapshotSeq++
            if (!snapshotDecided && snapshotOwner >= turnSnapshotFrom &&
                messages[snapshotOwner].runtimeSnapshot.isEmpty() && previous != snapshot
            ) {
                messages[snapshotOwner] = messages[snapshotOwner].copy(runtimeSnapshot = snapshot)
                FileLog.log("snapshot",
                    "挂载到第 " + snapshotOwner + " 条 user（本回合首步），长度 " +
                        snapshot.length + "，sha8 " + shortHash(snapshot))
            } else if (snapshot != previous) {
                // 基准 = 历史里最后一份快照（落盘的那份）。追加消息不写回 [ChatMessage]、不落盘，
                // 上一轮的追加在本次请求里已不存在，因此不能用「本回合追加过的文本」当基准，
                // 否则会把旧快照当成已发出的最新状态而漏发。同一文本不重复追加。
                appendedSnapshot = snapshot
                FileLog.log("snapshot",
                    "末尾追加（本回合第 " + snapshotSeq + " 次请求），长度 " + snapshot.length +
                        "，sha8 " + shortHash(snapshot) + "，基准 sha8 " + (previous?.let { shortHash(it) } ?: "无"))
            } else {
                FileLog.log("snapshot",
                    "本轮不追加：文本与已发出的最后一份相同（sha8 " + shortHash(snapshot) + "）")
            }
            // 无论这次是挂载、追加还是判定「无需发送」，本回合的快照落位到此为止：
            // 下一次组装请求时，任何已有消息都已经被发出去过，只能追加。
            snapshotDecided = true
        } ?: FileLog.log("snapshot", "本轮无快照（构建返回 null）")
        // [history] 是本函数开头从 messages 拷贝出来的一份（同对象引用）：刚替换的那条必须同步回去，
        // 否则下方 sanitized / request 获取到的仍为**没有快照的旧对象**：
        // 此处曾两次出现同一问题，第一次是在 request 组装之后才挂载快照。
        if (snapshotOwner in history.indices) history[snapshotOwner] = messages[snapshotOwner]

        // 恢复标记（origin=recovery）只是写给界面的记录，不进模型视图：
        // 模型看到的是恢复时补齐的「结局未知」工具结果（见 SessionController.closeOpenToolCalls），
        // 若把这句当用户指令发过去，模型会把它读成「请重试」而在新回合里原样重跑上一条命令。
        val tail = history.subList(start, history.size)
            .filterNot { it.role == "user" && it.origin == ORIGIN_RECOVERY }
        val sanitized = tail.sanitized()
         // 压缩触发条件满足后，超长的工具输出在**请求视图**中折叠中段（见 [ToolResultPruner]：
        // 普通线按 DSH 阈值，自动式按强制线；低于压力线不变）。仅修改本次发送的字节，
        // 不修改 messages 与界面；同一段内容的折叠形态恒定，前缀缓存不会因其逐轮波动。
        val pruneActive = withSummary || (policy.enabled && state.fallback) ||
            (gateFor(toolContext)?.shouldPruneToolResults(toolContext.sessionId) == true)
        val viewMessages = if (pruneActive) ToolResultPruner.prune(sanitized) else sanitized
        // system 只放**稳定层**（身份 / 环境 / 权限事实 / 边界 / 工具总则 / 沙箱与删除 / 沟通 / 记忆 /
         // 计划确认 / Skill / 附加指令）：
         // 契约是同一会话内**一字不变**：它位于请求最前缀，只有保持恒定才能命中 provider 的前缀缓存。
         // 会变的（权限档 / 计划模式 / 工作区 / 时间 / 摘要）全部走末尾的运行时快照。
         // 用户改附加指令 / 导入删除 Skill 时稳定层文本会变：位置 0 一经发出即固定，变化改为
         // 在历史之后追加一条完整的新 system（见 [stableSystemFor]），只有通道不支持历史内 system 时才替换。
        // 清空授权行：追加在稳定层成型**之后**，长提示词不会把它裁掉；用户整份覆盖提示词时不追加
        // （覆盖即表示不需要额外注入）。授权状态在本回合内固定，因此相邻两步的 system 逐字节相同。
        val systemText = PromptBuilder.withConsentLine(
            PromptBuilder.buildStable(input, windowTokens()),
            input.systemOverride.isNullOrBlank() && clearConsentThisTurn(toolContext)
        )
        val (slotSystem, appendedSystem) = stableSystemFor(toolContext, systemText)

        // 工作区指令文件（AGENTS.md / CLAUDE.md 系列）：每次请求前读取，用户修改文件后下一轮即生效。
         // 存在时必须每轮携带：指令仅进入请求视图、不写入 messages，请求视图每轮重建，
         // 缺少一轮则模型少一轮约定可参考。位置固定在 system 之后、历史之前，前缀亦保持稳定。
        val instructions = withContext(Dispatchers.IO) { AgentInstructions.load(toolContext.workspaceRoot) }
        if (instructions != null) {
            FileLog.log(
                "instructions",
                "injected " + instructions.displayPath + " " + instructions.text.length +
                    " chars hash=" + instructions.hash
            )
            if (instructions.hash != injectedInstructionsHash) {
                FileLog.log(
                    "instructions",
                    "内容已变（" + (injectedInstructionsHash ?: "无") + " → " + instructions.hash + "）"
                )
            }
            injectedInstructionsHash = instructions.hash
        } else {
            // 文件被删除时也要清除指纹：相同内容重新出现时仍能记录一行「内容已变」
            injectedInstructionsHash = null
        }

        // 位序与展开规则全在 [RequestAssembly]：system → 工作区指令 → 压缩检查点 → 正文 →
         // 逐条展开（运行时快照）→ 朗读口径行 → 三线提示 → 尾部追加快照 → 追加 system（插在末尾快照之前）。
         // 检查点是**合成 user 消息**，紧跟 system / 工作区指令之后、原文之前：这样
         // 「system + 指令 + 检查点」成为永久复用的前缀，压缩不打断后续缓存。
         // 拼装本身不读盘、不写日志，因此可以按「同一份历史 + 两份不同尾部快照」做逐字节断言。
         // 三线提示（阶段 2）：只问这一次请求要不要带一段提示，同档只出现一次（去重键在会话字段里）。
         // 提示走尾部块、绝不写进 messages：写历史会让从该条起的前缀缓存全部失效。
        val requestGate = gateFor(toolContext)
        val tierNotice = requestGate?.noticeForRequest(toolContext.sessionId)
        val injectedMessages = requestGate?.injectionsForRequest(toolContext.sessionId).orEmpty()
         val request = ArrayList(
             RequestAssembly.buildRequestMessages(
                 system = slotSystem,
                 instructions = instructions,
                 checkpointSummary = if (withSummary) state.text else null,
                 viewMessages = viewMessages,
                 appendedSnapshot = appendedSnapshot,
                 appendedSystem = appendedSystem,
                 contextNotice = tierNotice,
                 injectedMessages = injectedMessages
             )
         )
        val ttsNoticeSeen = request.any { it.role == "user" && it.ttsNotice.isNotEmpty() }

        // 序列前缀断言（带朗读口径的会话才记）：把本次请求的消息序列与同一会话上一请求对比——
        // 前 K 条（K = 上一请求条数 − 其仅存在于请求视图的尾差）必须逐字节一致。
        // 朗读提示随消息持久化、位置恒定，属于序列的稳定部分；相邻请求（跨回合亦然）一致
        // ⇒ 历史段未被改写，服务端前缀缓存可完整复用。
        // 尾差 = 上一请求末尾「不写回消息」的追加条（三线提示 / 追加快照 / 追加 system）。
        if (ttsNoticeSeen) {
            val seqHash = shortHash(request.joinToString(SEQ_DELIM) { it.role + SEQ_ROLE_DELIM + it.content })
            val prev = lastSeqBySession[toolContext.sessionId]
            val tailOnly = (if (appendedSnapshot != null) 1 else 0) +
                (if (appendedSystem != null) 1 else 0) +
                (if (tierNotice != null) 1 else 0) +
                injectedMessages.size
            val verdict = if (prev == null) {
                "本进程该会话首次记录"
            } else {
                val comparableCount = prev.first - prev.third
                if (comparableCount in 1..request.size) {
                    val prefixHash = shortHash(
                        request.take(comparableCount).joinToString(SEQ_DELIM) { it.role + SEQ_ROLE_DELIM + it.content }
                    )
                    if (prefixHash == prev.second) {
                        "与上一请求前 " + comparableCount + " 条一致（历史段未改写）"
                    } else {
                        "与上一请求前 " + comparableCount + " 条不一致（历史段被改写，需排查）"
                    }
                } else {
                    "上一请求序列 " + prev.first + " 条不可比（超出本次范围）"
                }
            }
            lastSeqBySession[toolContext.sessionId] = Triple(request.size, seqHash, tailOnly)
            FileLog.log(
                "tts",
                "请求序列 " + request.size + " 条 sha8 " + seqHash + "；" + verdict +
                    "；尾部摘录：" + request.takeLast(4).joinToString(" | ") { describeTail(it) }
            )
        }
         // 模式 / 权限档的「刚刚变了」语句不再单独发送：它已作为「本轮变化」写入运行时快照
        // （见上方 changeLines），与状态行同处一块。位置与来源仅保留一处，模型不会在
        // 「快照与末尾提示不一致」之间作出选择。
        if (start > 0 || withSummary) {
            FileLog.log(
                "context",
                "请求视图：摘要" + (if (withSummary) "已带" else "未带") + "，原文从第 " + start + " 条起，" +
                    history.size + " 条历史 → " + request.size + " 条请求（约 " +
                    ContextCompactor.estimate(request) + " tokens）"
            )
        }
        // 工具表与系统提示词使用同一个 planMode 来源，避免「提示词声明处于计划模式、工具表却提供写工具」
        // 工具表恒定（不按档位 / 计划模式裁剪）：进出模式或切换档位不改变请求前缀，缓存不会整体失效
        val specs = tools ?: registry.specs()
        // 记一行「本轮到底下发了哪些工具」：档位、计划模式、工具名。
         // 为何记录此行：模型曾两次声称「只有只读工具、没有 write_file」，而工具表实际包含该工具；
        // 日志仅记录档位、不记录工具表时，此类争议只能依靠推理定案；记录此行即可一次查清。
        FileLog.log(
            "tools",
            "本轮工具表 " + specs.size + " 个（档位=" + toolContext.permission.name +
                "，计划模式=" + (if (input.planMode) "开" else "关") + "）：" +
                specs.joinToString(", ") { it.name }
        )
         // 前缀指纹：system 与工具表分别判断「是否变化」，仅在变化时记录一行。
         // 前缀缓存按字节前缀匹配，任一处的变化都会导致从变化处起全部重新计算；
         // 记录该行后可快速定性「本轮为何未命中」，无需再依靠推理。
        val cacheSystem = request.firstOrNull { it.role == "system" }?.content.orEmpty()
        // 描述也属于工具定义（模型看到的是 name + description + 参数 schema），
         // 早期仅拼接 name 与 parametersJson 长度，修改描述时指纹不变，诊断会误判为「工具表未变化」。
        val cacheTools = specs.joinToString("|") { it.name + ":" + it.description.length + ":" + it.parametersJson.length }
        val fingerprint = cacheSystem.length.toString() + "/" + shortHash(cacheSystem) +
            " tools=" + specs.size + "/" + shortHash(cacheTools)
        if (fingerprint != lastCacheFingerprint) {
            FileLog.log(
                "cache",
                "请求前缀指纹变了：" + fingerprint +
                    (lastCacheFingerprint?.let { "（上一份 " + it + "）" } ?: "（本进程首次）")
            )
            lastCacheFingerprint = fingerprint
        }

        val calls = LinkedHashMap<Int, ToolCall>()
        var content = ""
        var reasoning = ""
        var reasoningSignature = ""
        var failed = false
        // 本次尝试的失败分类与等待时长：重试判定、退避等待与最终错误节点都用这一份
        var attemptFailureCode = ""
        var attemptRetryAfterMs: Long? = null
        var attemptFailureText = ""
        var attemptFailureRaw = ""

        // 跨尝试累计：重试的是同一次「本轮请求」，计时口径与单次一致（等待时间不算模型耗时）
        var totalStreamMs = 0L
        var totalTtftMs = 0L
        var totalTtftCount = 0
        var totalGenMs = 0L
        var totalReasoningMs = 0L
        var totalTextMs = 0L
        var totalToolArgMs = 0L

        /** 把跨尝试累计的计时回填到本轮字段：成功与失败两条路径都要用这一份。 */
        fun applyTimingTotals() {
            lastStreamMillis = totalStreamMs
            lastReasoningMillis = totalReasoningMs
            lastTextMillis = totalTextMs
            lastToolArgMillis = totalToolArgMs
            lastTtftMillis = if (totalTtftCount > 0) totalTtftMs / totalTtftCount else 0L
            lastGenMillis = totalGenMs
        }

        /**
         * 界面写入节流窗：约一帧。
         *
         * 一次 `messages[index] = ...` 是整表一条状态记录，一次替换会让所有读过该列表的组合
         * （顶部状态行、输入区、消息列、每个可见回合）在同一帧里全部失效重组。模型输出速率
         * 高于刷新率时，这些重组叠加在同一帧上，是流式掉帧的主因；而 MarkdownText 本身已按帧
         * 合批（`snapshotFlow` + `conflate` + `withFrameNanos`），逐 token 写入换不来任何多出的
         * 可见帧——同一帧内被丢弃的中间版本，在改动前也从未被渲染过。
         *
         * 因此写入降到「至多约每帧一次」：中间版本直接丢弃，不排队。丢弃只延迟刷新，不丢文本：
         * 流正常结束、被取消、抛异常三条路径都会调用一次 `publish(force = true)`。
         */
        val publishIntervalNanos = 16_000_000L
        var lastPublishAtNanos = 0L

        /**
         * 把流里的当前内容写回 messages 的 assistant 占位：替换同一个下标，界面才能实时刷新。
         *
         * [force] 为 true 时跳过节流窗，立即写入——用于流结束、取消、异常这三处收尾，
         * 保证落盘与重试判定读到的一定是最后一个 token 之后的最新内容。
         */
        fun publish(force: Boolean = false) {
            if (index !in messages.indices) return
            val now = System.nanoTime()
            if (!force && now - lastPublishAtNanos < publishIntervalNanos) return
            lastPublishAtNanos = now
            messages[index] = ChatMessage(
                role = "assistant",
                content = content,
                reasoningContent = reasoning.ifEmpty { null },
                reasoningSignature = reasoningSignature.ifEmpty { null },
                toolCalls = calls.values.toList()
            )
        }

        /**
         * 跑一次请求尝试。
         *
         * 自动重试复用同一个函数：每次尝试都清空上一次的半截输出、过滤器与计时块，
         * 保证「重试成功后界面看到的内容」与「单次成功」逐字节一致。
         */
        suspend fun attempt(): Boolean {
            content = ""
            reasoning = ""
            calls.clear()
            failed = false
            // 新一次尝试必须有独立的节流窗：清零后第一次增量立即上屏，不等上一轮遗留的时间戳
            lastPublishAtNanos = 0L
            attemptFailureCode = ""
            attemptRetryAfterMs = null
            attemptFailureText = ""
            attemptFailureRaw = ""
            val contentFilter = DsmlFilter("正文")
            val reasoningFilter = DsmlFilter("思考")

            // 仅统计「等待模型」这一段：请求拼装、读取工作区指令均在此之前，不应计入模型耗时
            val streamStartedAt = System.nanoTime()
            // 首字与末字时间：TTFT 与「纯生成速度」均由这两个时间点计算。
             // 仅统计实际产生内容的片段（思考内容也算，属于模型输出），工具调用增量不计，该部分无 token 速率。
            var firstTokenAt = 0L
            var lastTokenAt = 0L
            /**
             * 生成阶段的块计时：流式事件按类型切换即切块（思考 / 正文 / 工具参数）。
             *
             * DSH 使用 block-start 标记切块；此处没有该标记，但事件类型本身即为分界，
             * 一段结束到下一段开始之间的空档归入下一段，三段互不重叠，合计即整个生成窗口。
             */
            var blockKind = 0
            var blockStartAt = 0L
            var reasoningMs = 0L
            var textMs = 0L
            var toolArgMs = 0L
            fun switchBlock(kind: Int, at: Long) {
                if (blockKind != 0) {
                    val d = (at - blockStartAt) / 1_000_000
                    when (blockKind) {
                        1 -> reasoningMs += d
                        2 -> textMs += d
                        3 -> toolArgMs += d
                    }
                }
                blockKind = kind
                blockStartAt = at
            }
            /** 记录一次增量时间戳：首次调用确定首字起点，之后每次更新末字时间。 */
            fun markToken() {
                val now = System.nanoTime()
                if (firstTokenAt == 0L) firstTokenAt = now
                lastTokenAt = now
            }
             // 屏障①：发送请求前落盘。此刻历史中已有用户提问与上次的工具结果，
            // 在此崩溃仅丢失「尚未生成的回答」，不会产生无法解释的不完整记录。
            checkpoint(onCheckpoint, "before-request")
            // 图片 base64 只为 request 视图临时挂上：不修改 messages（那会累积 base64 导致 OOM），
            // 只替换 request ArrayList 里的引用——克隆消息、挂 imageDataUrls，用完 GC 回收。
            // 被卸载的图片（消息自带 imageOffload）不挂 base64，改为在正文末尾追加占位文本。
            //
            // Files 通道反过来：图片由 provider 按路径逐张读文件上传，请求视图里一张 base64 都不挂——
            // 挂载会把全部历史图同时驻留内存（OOM 峰值的来源）。占位文本仍要追加给模型。
            val fileImages = usesFileImages()
            if (fileImages) {
                if (request.any { it.imageOffload.isNotEmpty() }) {
                    for (i in request.indices) {
                        val m = request[i]
                        if (m.role != "user" || m.images.isEmpty() || m.imageOffload.isEmpty()) continue
                        val notes = m.images.filter { it in m.imageOffload }
                            .map { offloadedImageText(it, m.imageMeta.firstOrNull { meta -> meta.path == it }) }
                        if (notes.isEmpty()) continue
                        request[i] = m.copy(content = m.content + "\n\n" + notes.joinToString("\n"))
                    }
                }
            } else if (imageDataUrlByPath.isNotEmpty() || request.any { it.imageOffload.isNotEmpty() }) {
                for (i in request.indices) {
                    val m = request[i]
                    if (m.role != "user" || m.images.isEmpty()) continue
                    val urls = if (imageDataUrlByPath.isEmpty()) emptyList()
                    else m.images.mapNotNull { imageDataUrlByPath[it] }
                    val notes = if (m.imageOffload.isEmpty()) emptyList()
                    else m.images.filter { it in m.imageOffload }
                        .map { offloadedImageText(it, m.imageMeta.firstOrNull { meta -> meta.path == it }) }
                    if (urls.isEmpty() && notes.isEmpty()) continue
                    request[i] = m.copy(
                        content = if (notes.isEmpty()) m.content
                        else m.content + "\n\n" + notes.joinToString("\n"),
                        imageDataUrls = urls
                    )
                }
            }

        try {
            val requestThinkingNow = requestThinking?.invoke()
            val requestModelNow = effectiveModel()
            val thinkingNow = requestThinkingNow?.first ?: thinking
            val effortNow = if (thinkingNow) {
                requestThinkingNow?.second ?: thinkingEffort
            } else {
                null
            }
            provider.stream(
                ChatRequest(
                    model = requestModelNow,
                    messages = request,
                    tools = specs,
                    thinking = thinkingNow,
                    reasoningEffort = effortNow,
                    // Files 通道把根目录交给 provider：它按 messages 里的相对路径逐张读文件上传，
                    // 请求期不生成任何 base64；内联通道保持 null，行为完全不变。
                    imageRoot = if (fileImages) toolContext.workspaceRoot.absolutePath else null
                )
            ).collect { event ->
                when (event) {
                    is LlmEvent.ReasoningDelta -> {
                        switchBlock(1, System.nanoTime())
                        val visible = reasoningFilter.feed(event.text)
                        if (visible.isNotEmpty()) {
                            markToken()
                            reasoning += visible
                            publish()
                        }
                    }

                    is LlmEvent.ReasoningSignature -> {
                        // 只累计，不触发界面刷新：签名不是给人看的内容
                        reasoningSignature += event.signature
                    }

                    is LlmEvent.ContentDelta -> {
                        switchBlock(2, System.nanoTime())
                        val visible = contentFilter.feed(event.text)
                        if (visible.isNotEmpty()) {
                            markToken()
                            content += visible
                            publish()
                        }
                    }

                    is LlmEvent.ToolCallDelta -> {
                        switchBlock(3, System.nanoTime())
                        val prev = calls[event.index]
                        calls[event.index] = ToolCall(
                            id = event.id ?: prev?.id.orEmpty(),
                            name = event.name ?: prev?.name.orEmpty(),
                            arguments = (prev?.arguments.orEmpty()) + event.argumentsDelta.orEmpty()
                        )
                        publish()
                    }

                    is LlmEvent.Finished -> {
                        // 归一化仅在此处执行一次：将各家 usage 转换为统一结构，界面、落盘、日志均使用该结果
                        val buckets = UsageBuckets.of(
                            promptTokens = event.promptTokens,
                            completionTokens = event.completionTokens,
                            cachedTokens = event.cachedTokens,
                            cacheReported = event.cacheReported,
                            cacheWriteTokens = event.cacheWriteTokens,
                            reasoningTokens = event.reasoningTokens,
                            promptIncludesCache = event.promptIncludesCache
                        )
                        lastCachedTokens = buckets.cacheReadTokens
                        lastRequestOutputTokens = buckets.completionTokens
                        // 一行用量记录：命中率后续通过日志复核，不依赖状态行的单一数值。
                        // 实测参考：97.6K 输入 / 8 轮时命中 84.7%，属该长度的正常范围。
                        val hitText = if (buckets.cacheReadReported && buckets.promptTokens > 0) {
                            String.format(
                                java.util.Locale.US,
                                "%.1f%%",
                                buckets.cacheReadTokens * 100.0 / buckets.promptTokens
                            )
                        } else {
                            "未上报"
                        }
                        FileLog.log(
                            "usage",
                            "输入=" + buckets.promptTokens + " 未缓存=" + buckets.uncachedInputTokens +
                                " 缓存读取=" + buckets.cacheReadTokens + "（" + hitText + "）" +
                                " 缓存写入=" + (buckets.cacheWriteTokens?.toString() ?: "未上报") +
                                " 输出=" + buckets.completionTokens
                        )
                        ui.onUsage(buckets)
                        // 缓存归因：只观测，不改变本次请求；服务商从未上报缓存时不产生结论
                        if (buckets.cacheReadReported || (buckets.cacheWriteTokens ?: 0) > 0) {
                            val audit = CacheAudit.audit(
                                CacheAudit.Input(
                                    prevPromptTokens = prevPromptTokens,
                                    prevModel = prevModel,
                                    prevReportedCache = prevReportedCache,
                                    promptTokens = buckets.promptTokens,
                                    cacheReadTokens = buckets.cacheReadTokens,
                                    cacheWriteTokens = buckets.cacheWriteTokens ?: 0,
                                    idleMillis = prevFinishedAt?.let {
                                        (System.currentTimeMillis() - it).coerceAtLeast(0)
                                    },
                                    model = requestModelNow
                                )
                            )
                            cacheAudit = audit
                            FileLog.log(
                                "cache",
                                "未命中归因：" + audit.reason + " miss=" + audit.missTokens +
                                    " tok（输入=" + buckets.promptTokens +
                                    " 读取=" + buckets.cacheReadTokens + "）",
                                sessionId = toolContext.sessionId
                            )
                        }
                        // 基线无条件前移：本轮无论是否产出归因，下一轮都以它作为参照
                        prevPromptTokens = buckets.promptTokens
                        prevModel = requestModelNow
                        prevReportedCache = prevReportedCache || buckets.cacheReadReported
                        prevFinishedAt = System.currentTimeMillis()
                    }

                    is LlmEvent.Failed -> {
                        failed = true
                        attemptFailureCode = event.failureCode
                        attemptRetryAfterMs = event.retryAfterMs
                        attemptFailureRaw = event.message
                        attemptFailureText = if (event.code > 0) {
                            "请求失败（HTTP " + event.code + "）：" + event.message
                        } else {
                            // 提供方的文案本身已是完整句子（如「请求失败，请检查网络连接后重试」），
                            // 不再加前缀，避免出现「请求失败：请求失败…」
                            event.message.ifBlank { "请求失败：未返回具体原因；请检查网络连接与模型配置后重试。" }
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            // 用户点停止 / 切走会话 / 回合被取消：节流窗里可能还压着最后一两个 token，
            // 这里补写一次再抛出，否则落盘正文会比改动前（逐 token 写入）少一截。
            // 只补写，不 flush 过滤器尾部缓冲——那是既有的取消语义，不在这里改变。
            publish(force = true)
            throw e
        } catch (e: Exception) {
            failed = true
            // 提供方通常已把网络异常转成 Failed；这里兜住其余异常（连接被重置、DNS 失败等）
            attemptFailureCode = if (
                e is java.net.SocketTimeoutException || e is java.io.InterruptedIOException
            ) {
                LlmFailureCodes.TIMEOUT
            } else {
                LlmFailureCodes.TRANSPORT
            }
            attemptFailureRaw = e.message.orEmpty()
            attemptFailureText = "请求异常：" + (e.message ?: e.javaClass.simpleName)
        } finally {
            // 取消也需记录：用户点击停止时，本轮等待时间已实际消耗
            val endedAt = System.nanoTime()
            switchBlock(0, endedAt)
            totalStreamMs += (endedAt - streamStartedAt) / 1_000_000
            totalReasoningMs += reasoningMs
            totalTextMs += textMs
            totalToolArgMs += toolArgMs
            if (firstTokenAt > 0L) {
                totalTtftMs += (firstTokenAt - streamStartedAt) / 1_000_000
                totalTtftCount++
                // 仅产生一个字时 lastTokenAt == firstTokenAt：生成时长按 0 计算，速度计算处自行兜底，避免除零
                totalGenMs += (lastTokenAt - firstTokenAt) / 1_000_000
            }
        }

        content += contentFilter.flush()
        reasoning += reasoningFilter.flush()
        if (contentFilter.tripped || reasoningFilter.tripped) {
            ui.onError("模型输出里出现了不在允许范围的标记，已截断，不会显示到界面")
        }

        // 空响应与 DSH 同样归为可重试失败：流正常结束却一个字都没有，多半是服务端瞬时问题
        if (!failed && content.isBlank() && calls.isEmpty()) {
            failed = true
            attemptFailureCode = LlmFailureCodes.EMPTY_RESPONSE
            attemptFailureRaw = "模型没有返回任何内容"
            attemptFailureText = "模型没有返回任何内容"
        }
        // 收尾强制写入：把过滤器 flush 出来的尾部，以及节流窗内压着的最后一个增量落到 messages。
        // 后续的重试判定（本轮有没有产出、有没有工具调用）、工具执行与落盘都读这一份，
        // 因此这里不能依赖节流窗——改动前每个 token 都写，最后一次写入恰好也在这一刻。
        publish(force = true)
        return !failed
        }

        // 自动重试：与 DSH 一致，最多 RETRY_MAX 次、指数退避 + 抖动、优先服务端 Retry-After；
        // 鉴权 / 额度 / 参数类失败不重试，直接交给调用方判溢出或上报。
        var retry = 0
        while (true) {
            if (attempt()) {
                ui.onModelRetry(null)
                applyTimingTotals()
                publish()
                return true
            }
            lastFailureCode = attemptFailureCode
            lastFailureRaw = attemptFailureRaw
            lastFailure = attemptFailureText
            applyTimingTotals()

            val retryAfter = attemptRetryAfterMs
            val retryAllowed = LlmFailureCodes.isRetryable(attemptFailureCode) &&
                retry < RETRY_MAX &&
                (retryAfter == null || retryAfter <= RETRY_MAX_DELAY_MS)
            if (!retryAllowed) {
                ui.onModelRetry(null)
                if (index in messages.indices) messages.removeAt(index)
                return false
            }
            retry++
            val waitMs = retryAfter ?: retryDelayMs(retry)
            FileLog.log(
                "retry",
                "第 " + retry + "/" + RETRY_MAX + " 次重试，等待 " + waitMs + "ms（" +
                    attemptFailureCode + "：" + attemptFailureRaw.take(160) + "）",
                sessionId = toolContext.sessionId
            )
            ui.onModelRetry(
                ModelRetryInfo(retry, RETRY_MAX, waitMs, attemptFailureCode, attemptFailureText)
            )
            // 失败尝试的半截输出不保留：重试的是同一条请求，留着会让用户看到重复内容
            if (index in messages.indices) {
                messages[index] = ChatMessage(role = "assistant", content = "")
            }
            delay(waitMs)
        }
    }

    /**
     * 第 [retry] 次重试的本地等待时长：500ms 起步、逐次翻倍、10s 封顶，带 ±10% 抖动。
     *
     * 抖动用于打散多端同时重试的尖峰；口径与 DSH 的默认策略一致。
     */
    private fun retryDelayMs(retry: Int): Long {
        val exponent = (retry - 1).coerceIn(0, 20)
        val base = (RETRY_INITIAL_DELAY_MS.toDouble() * (1 shl exponent))
            .coerceAtMost(RETRY_MAX_DELAY_MS.toDouble())
        val jitter = 1.0 - RETRY_JITTER_RATIO +
            2 * RETRY_JITTER_RATIO * kotlin.random.Random.nextDouble()
        return (base * jitter).toLong().coerceAtMost(RETRY_MAX_DELAY_MS)
    }

    /**
     * 发送请求前的清洗：丢弃空 assistant 占位、孤立的 tool 消息，以及「有 tool_calls 但结果不完整」的整轮。
     * 停止按钮打断工具执行时，历史中会留下此类不完整轮次，未清洗则下一轮必定返回 400。
     *
     * 实现唯一在 [sanitizeToolPairing]：摘要前缀组装走同一份，两处口径不会分叉。
     */
    private fun List<ChatMessage>.sanitized(): List<ChatMessage> = sanitizeToolPairing()
}

/**
 * 一次回合的产出边界：本轮跑了几轮、新增了哪些消息、最终答复是哪一条。
 *
 * 普通发送与定时任务共用这一口径。答复只从 [added] 里取，历史消息不参与：
 * 请求失败、本轮没有产出正文时返回空串，调用方据此判为失败，而不是把上一轮的答复当成本轮结果。
 */
data class TurnOutcome(
    val rounds: Int,
    val added: List<ChatMessage>
) {
    /** 本轮新增消息里的最后一条有正文的 assistant；没有则为空串。 */
    val reply: String
        get() = added
            .lastOrNull { it.role == "assistant" && it.content.isNotBlank() }
            ?.content
            .orEmpty()
            .trim()
}

/**
 * 伪工具标记过滤。
 *
 * 标记可能被拆分到两个 delta 中（例如「...<|DS」+「ML|>...」），因此尾部可能是标记前缀的
 * 部分需暂缓输出，确认不是标记后再放出；一旦命中即永久截断本轮。
 */
class DsmlFilter(private val label: String) {

    private val pending = StringBuilder()

    var tripped = false
        private set

    /** 喂入一个流式增量，返回此刻可安全显示的部分；末尾可能是标记前缀时先扣住。 */
    fun feed(delta: String): String {
        if (tripped || delta.isEmpty()) return ""
        pending.append(delta)
        val hit = pending.indexOf(MARK)
        if (hit >= 0) {
            tripped = true
            val visible = pending.substring(0, hit)
            pending.setLength(0)
            FileLog.log("dsml", label + " 命中不在允许范围的标记，已截断（截断前 " + visible.length + " 字符）")
            return visible
        }
        var keep = 0
        val maxKeep = minOf(pending.length, MARK.length - 1)
        for (k in maxKeep downTo 1) {
            if (pending.substring(pending.length - k) == MARK.substring(0, k)) {
                keep = k
                break
            }
        }
        val emitLength = pending.length - keep
        if (emitLength <= 0) return ""
        val visible = pending.substring(0, emitLength)
        pending.delete(0, emitLength)
        return visible
    }

    /** 流结束时放出扣住的内容；已命中标记则丢弃并返回空串。 */
    fun flush(): String {
        if (tripped) {
            pending.setLength(0)
            return ""
        }
        val visible = pending.toString()
        pending.setLength(0)
        return visible
    }

    companion object {
        const val MARK = "<|DSML|"
    }
}
