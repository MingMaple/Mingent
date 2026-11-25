package com.zmf.agent.capability.context.recall

import android.content.Context
import com.zmf.agent.core.store.ContextArchiveStore
import com.zmf.agent.core.store.ContextFlowEvent
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/** 检索模式；无法识别的取值返回 null，由工具层折算成 `E_INVALID_ARGUMENT`。 */
enum class RecallMode {
    AUTO,
    LITERAL,
    REGEX,
    KEYWORD;

    companion object {
        fun of(raw: String): RecallMode? = when (raw.trim().lowercase(Locale.ROOT)) {
            "", "auto" -> AUTO
            "literal" -> LITERAL
            "regex" -> REGEX
            "keyword" -> KEYWORD
            else -> null
        }
    }
}

/**
 * 结构化过滤条件。
 *
 * @param turn 轮次。本阶段的流水不带轮次号，传入即按 `E_INVALID_ARGUMENT` 拒绝，
 *   不静默忽略——忽略会让模型以为过滤生效，把「没有命中」误读成「这一轮没有事件」
 */
data class RecallFilter(
    val kind: String? = null,
    val role: String? = null,
    val tool: String? = null,
    val ok: Boolean? = null,
    val since: Long? = null,
    val until: Long? = null,
    val turn: Int? = null
) {
    /** 是否一项都没给：空查询 + 空过滤会被判成 `E_EMPTY_QUERY`。 */
    val isEmpty: Boolean
        get() = kind == null && role == null && tool == null && ok == null &&
            since == null && until == null && turn == null
}

/**
 * 一次检索请求。
 *
 * @param sessionId 目标会话；null 表示当前会话
 * @param limit 返回条数上限，1–50
 * @param orderDescending 同一分数内按事件号倒序（默认）或正序
 * @param around 给定事件号，改取它前后各 3 条，此时忽略 `query` 与排序
 */
data class RecallRequest(
    val query: String = "",
    val mode: RecallMode = RecallMode.AUTO,
    val filter: RecallFilter = RecallFilter(),
    val sessionId: String? = null,
    val limit: Int = 8,
    val orderDescending: Boolean = true,
    val around: Long? = null
)

/** 一条命中：事件本体与分数。 */
data class RecallHit(val event: ContextFlowEvent, val score: Double)

/** 检索结果：命中或带失败码的拒绝。 */
sealed interface RecallOutcome {

    /**
     * 命中（可能为空）。
     *
     * @param total 命中总数（不受 [hits] 长度限制）
     * @param truncated 结果被截断：达到条数上限或时间预算用尽
     * @param note 需要回给模型的固定说明；无则为 null
     */
    data class Hits(
        val sessionId: String,
        val total: Int,
        val hits: List<RecallHit>,
        val truncated: Boolean = false,
        val note: String? = null
    ) : RecallOutcome

    /** 带失败码的拒绝；[code] 与 `_Docs/工具与终端口径.md` 的错误码域一致。 */
    data class Failure(val code: String, val message: String) : RecallOutcome
}

/**
 * 会话可达性判定：由工具层用会话索引实现，单测可替换成假实现。
 *
 * 为什么不让检索层自己读会话表：检索只需要「这条会话还在不在、属于哪个工作区」两个事实，
 * 直接依赖 `SessionStore` 会把一次只读检索拖成整表读取，也让纯逻辑无法在 JVM 里测。
 */
interface ContextSessionGate {
    /** 会话是否存在（含已归档）。 */
    fun exists(sessionId: String): Boolean

    /** 会话所属工作区；未知返回 null。 */
    fun workspaceOf(sessionId: String): String?
}

/**
 * 上下文事件检索：在会话流水的 `preview` 与结构化字段上做只读查询。
 *
 * 层次：本类只做「取事件 → 计分 → 排序」，不写任何数据；落盘由
 * [ContextArchiveStore] 负责，索引由 [ContextRecallIndex] 负责。
 *
 * 检索优先级（论文 §5.3）：字面命中 > 双字组命中 > 结构过滤；同一条事件多路命中时取最高分。
 */
object ContextRecall {

    /** 失败码：空查询且无过滤。 */
    const val E_EMPTY_QUERY = "E_EMPTY_QUERY"

    /** 失败码：正则不合法、过长、含嵌套量词或执行超时。 */
    const val E_BAD_REGEX = "E_BAD_REGEX"

    /** 失败码：参数越界（limit、around、mode、turn）。 */
    const val E_INVALID_ARGUMENT = "E_INVALID_ARGUMENT"

    /** 失败码：会话不存在或已删除，或不在当前工作区。 */
    const val E_SESSION_NOT_FOUND = "E_SESSION_NOT_FOUND"

    /** 提示码：检索超出时间预算（仍返回已有结果，不作为失败）。 */
    const val E_TIMEOUT = "E_TIMEOUT"

    /** 结果条数上限。 */
    const val MAX_LIMIT = 50

    /** 默认返回条数。 */
    const val DEFAULT_LIMIT = 8

    /** 正则源码长度上限。 */
    const val MAX_REGEX_CHARS = 200

    /** 正则执行时限；超时按 [E_BAD_REGEX] 拒绝。 */
    const val REGEX_TIMEOUT_MS = 500L

    /** 单次检索的时间预算；用尽后返回已有结果。 */
    const val TIME_BUDGET_MS = 2_000L

    /** `around` 的前后跨度。 */
    const val AROUND_SPAN = 3

    private const val SCORE_LITERAL = 1.0
    private const val SCORE_TOKEN = 0.8
    private const val SCORE_STRUCTURE = 0.3
    private const val SCORE_AROUND_CENTER = 1.0
    private const val SCORE_AROUND_NEIGHBOR = 0.5

    /**
     * 执行一次检索。
     *
     * 判定顺序固定为「参数 → 会话 → 内容」：参数错误与会话不存在都能立刻给出确定的拒绝，
     * 先判参数可避免「查询词写错」被报成「会话不存在」。
     */
    fun recall(
        context: Context,
        currentSessionId: String,
        request: RecallRequest,
        gate: ContextSessionGate
    ): RecallOutcome {
        validate(request)?.let { return it }
        val target = request.sessionId?.takeIf { it.isNotBlank() } ?: currentSessionId
        sessionFailure(target, currentSessionId, gate)?.let { return it }
        val events = ContextArchiveStore.read(context, target)
        return recall(target, request, events)
    }

    /** 纯逻辑主体：给定事件表执行检索，不碰磁盘与安卓 Context。 */
    internal fun recall(sessionId: String, request: RecallRequest, events: List<ContextFlowEvent>): RecallOutcome {
        validate(request)?.let { return it }
        val index = ContextRecallIndex.of(sessionId, events)
        request.around?.let { return around(sessionId, it, request, index) }
        return search(sessionId, request, index)
    }

    /**
     * 会话可达性判定，单独暴露供单测直接驱动。
     *
     * 「已删除会话返回 `E_SESSION_NOT_FOUND` 而不是空结果」是硬要求：空结果会被读成
     * 「这条会话没有相关记录」，而事实是记录已随会话删除，两者对排查的含义完全不同。
     */
    internal fun sessionFailure(
        target: String,
        currentSessionId: String,
        gate: ContextSessionGate
    ): RecallOutcome.Failure? {
        if (target.isBlank()) {
            return RecallOutcome.Failure(E_SESSION_NOT_FOUND, "当前没有正在进行的会话，无法确定检索范围。")
        }
        if (!gate.exists(target)) {
            return RecallOutcome.Failure(
                E_SESSION_NOT_FOUND,
                "会话 " + target + " 不存在或已删除，其上下文流水已一并清除。"
            )
        }
        if (target != currentSessionId && gate.workspaceOf(target) != gate.workspaceOf(currentSessionId)) {
            return RecallOutcome.Failure(
                E_SESSION_NOT_FOUND,
                "只允许检索本会话或同一工作区的会话；会话 " + target + " 不在当前工作区。"
            )
        }
        return null
    }

    /** 参数校验；全部通过返回 null。 */
    internal fun validate(request: RecallRequest): RecallOutcome.Failure? {
        if (request.limit !in 1..MAX_LIMIT) {
            return RecallOutcome.Failure(
                E_INVALID_ARGUMENT,
                "limit 必须在 1 到 " + MAX_LIMIT + " 之间，收到 " + request.limit + "。"
            )
        }
        request.around?.let { seq ->
            if (seq <= 0L) {
                return RecallOutcome.Failure(E_INVALID_ARGUMENT, "around 必须是正整数事件号，收到 " + seq + "。")
            }
        }
        if (request.filter.turn != null) {
            return RecallOutcome.Failure(
                E_INVALID_ARGUMENT,
                "本版流水不记录轮次号，turn 过滤不可用；改用 since／until 限定时间，或用 around 定位事件号。"
            )
        }
        val query = request.query.trim()
        // around 本身就是一次定位查询：它取代 query 与排序，因此不要求 query 非空
        if (query.isEmpty() && request.filter.isEmpty && request.around == null) {
            return RecallOutcome.Failure(
                E_EMPTY_QUERY,
                "query 为空时必须至少给一个过滤条件（kind／role／tool／ok／since／until）。"
            )
        }
        if (request.mode == RecallMode.REGEX) {
            if (query.length > MAX_REGEX_CHARS) {
                return RecallOutcome.Failure(
                    E_BAD_REGEX,
                    "正则最长 " + MAX_REGEX_CHARS + " 字，当前 " + query.length + " 字。"
                )
            }
            if (hasNestedQuantifier(query)) {
                return RecallOutcome.Failure(
                    E_BAD_REGEX,
                    "正则含嵌套量词（如 (a+)+），存在灾难性回溯风险，请改写为等价但不嵌套的形式。"
                )
            }
            try {
                Pattern.compile(query)
            } catch (e: PatternSyntaxException) {
                return RecallOutcome.Failure(E_BAD_REGEX, "正则不合法：" + (e.description ?: "无法解析"))
            }
        }
        return null
    }

    /**
     * 判断正则是否含嵌套量词。
     *
     * 判据：一个分组闭合后立刻被量词修饰，且该分组内部已经出现过量词（`(a+)+`、`(.*)*`）。
     * 这是保守的启发式——漏判由 [REGEX_TIMEOUT_MS] 兜底，误判的代价只是让模型改写一次正则。
     */
    internal fun hasNestedQuantifier(pattern: String): Boolean {
        // 每层分组记录「内部是否已出现量词」，闭合时把该标记带到外层
        val stack = ArrayList<Boolean>()
        var closedWithQuantifier = false
        var i = 0
        while (i < pattern.length) {
            val ch = pattern[i]
            if (ch == '\\') {
                // 转义字符整体跳过：`\+` 是字面量，不是量词
                i += 2
                closedWithQuantifier = false
            } else if (ch == '[') {
                // 字符类整体跳过：类内的 * + ? 是字面成员
                i++
                while (i < pattern.length && pattern[i] != ']') {
                    i += if (pattern[i] == '\\') 2 else 1
                }
                i++
                closedWithQuantifier = false
            } else if (ch == '(') {
                stack.add(false)
                closedWithQuantifier = false
                i++
            } else if (ch == ')') {
                closedWithQuantifier = if (stack.isEmpty()) false else stack.removeAt(stack.size - 1)
                i++
            } else if (ch == '*' || ch == '+' || ch == '?' || ch == '{') {
                if (closedWithQuantifier) return true
                if (stack.isNotEmpty()) stack[stack.size - 1] = true
                closedWithQuantifier = false
                i++
            } else {
                closedWithQuantifier = false
                i++
            }
        }
        return false
    }

    // ================= 检索主体 =================

    /** 常规检索：结构化过滤 → 文本计分 → 排序 → 取前 limit 条。 */
    private fun search(sessionId: String, request: RecallRequest, index: ContextRecallIndex): RecallOutcome {
        val query = request.query.trim()
        val pattern = if (request.mode == RecallMode.REGEX) Pattern.compile(query) else null
        // 正则整体放进独立线程跑：单条 preview 虽短，灾难性回溯仍会卡住调用线程
        val regexHits = if (pattern != null) {
            regexMatches(pattern, index.events) ?: return RecallOutcome.Failure(
                E_BAD_REGEX,
                "正则执行超过 " + REGEX_TIMEOUT_MS + " 毫秒，已中止；请收窄匹配范围后重试。"
            )
        } else {
            null
        }
        val terms = if (request.mode == RecallMode.LITERAL || request.mode == RecallMode.REGEX) {
            emptyList()
        } else {
            ContextRecallIndex.tokensOf(query)
        }
        // 所有 term 都命中的事件号交集：先算一次，逐条判定即为 O(1)
        val tokenHits: Set<Long>? = if (terms.isEmpty()) null else intersect(index, terms)
        if (request.mode == RecallMode.KEYWORD && tokenHits == null) {
            // 关键词模式下切不出 token（例如只有标点）：按空结果处理，不报参数错误
            return RecallOutcome.Hits(sessionId = sessionId, total = 0, hits = emptyList())
        }

        val deadline = System.currentTimeMillis() + TIME_BUDGET_MS
        var exhausted = false
        var scanned = 0
        val matched = ArrayList<RecallHit>()
        for (event in index.events) {
            if (++scanned % 512 == 0 && System.currentTimeMillis() > deadline) {
                exhausted = true
                break
            }
            if (!matchesFilter(event, request.filter)) continue
            val score = score(event, query, pattern, regexHits, tokenHits)
            if (score > 0.0) matched.add(RecallHit(event, score))
        }

        val comparator = Comparator<RecallHit> { a, b ->
            val byScore = b.score.compareTo(a.score)
            if (byScore != 0) {
                byScore
            } else if (request.orderDescending) {
                b.event.seq.compareTo(a.event.seq)
            } else {
                a.event.seq.compareTo(b.event.seq)
            }
        }
        matched.sortWith(comparator)
        val shown = matched.take(request.limit)
        val truncated = exhausted || matched.size > shown.size
        return RecallOutcome.Hits(
            sessionId = sessionId,
            total = matched.size,
            hits = shown,
            truncated = truncated,
            note = if (exhausted) {
                "检索超出 " + TIME_BUDGET_MS + " 毫秒预算（" + E_TIMEOUT + "），结果可能不完整，请收窄条件。"
            } else {
                null
            }
        )
    }

    /** 取某事件号前后各 [AROUND_SPAN] 条；结构化过滤照常生效。 */
    private fun around(
        sessionId: String,
        center: Long,
        request: RecallRequest,
        index: ContextRecallIndex
    ): RecallOutcome {
        val from = center - AROUND_SPAN
        val to = center + AROUND_SPAN
        val hits = ArrayList<RecallHit>()
        for (event in index.events) {
            if (event.seq < from || event.seq > to) continue
            if (!matchesFilter(event, request.filter)) continue
            hits.add(RecallHit(event, if (event.seq == center) SCORE_AROUND_CENTER else SCORE_AROUND_NEIGHBOR))
        }
        hits.sortBy { it.event.seq }
        return RecallOutcome.Hits(sessionId = sessionId, total = hits.size, hits = hits)
    }

    /** 结构化过滤：逐项「与」。 */
    private fun matchesFilter(event: ContextFlowEvent, filter: RecallFilter): Boolean {
        if (filter.kind != null && !event.kind.equals(filter.kind, ignoreCase = true)) return false
        if (filter.role != null && !event.role.equals(filter.role, ignoreCase = true)) return false
        if (filter.tool != null && !event.tool.equals(filter.tool, ignoreCase = true)) return false
        if (filter.ok != null && event.ok != filter.ok) return false
        if (filter.since != null && event.at < filter.since) return false
        if (filter.until != null && event.at > filter.until) return false
        return true
    }

    /**
     * 计分：字面命中 1.0，双字组／整词命中 0.8，只有结构化过滤 0.3。
     * 同一事件多路命中时取最高分（`maxOf` 的语义），不累加——累加会让长 preview 天然占优。
     */
    private fun score(
        event: ContextFlowEvent,
        query: String,
        pattern: Pattern?,
        regexHits: Set<Long>?,
        tokenHits: Set<Long>?
    ): Double {
        if (pattern != null) return if (regexHits != null && event.seq in regexHits) SCORE_LITERAL else 0.0
        if (query.isEmpty()) return SCORE_STRUCTURE
        var best = 0.0
        if (event.preview.contains(query, ignoreCase = true)) best = SCORE_LITERAL
        if (best == 0.0 && tokenHits != null && event.seq in tokenHits) best = SCORE_TOKEN
        return best
    }

    /** 多个 term 对应事件号的交集；任一 term 无命中即返回空集。 */
    private fun intersect(index: ContextRecallIndex, terms: List<String>): Set<Long> {
        var acc: MutableSet<Long> = HashSet()
        var first = true
        for (term in terms) {
            val seqs = index.seqsOfToken(term).toMutableSet()
            if (seqs.isEmpty()) return emptySet()
            if (first) {
                acc = seqs
                first = false
            } else {
                acc.retainAll(seqs)
            }
            if (acc.isEmpty()) return emptySet()
        }
        return acc
    }

    /**
     * 在独立线程里跑正则，超时即放弃。
     *
     * 用一次性线程池而不是共享池：一次超时说明正则已失控，线程可能仍在回溯，
     * 复用它会污染下一次检索；`shutdownNow` 后立即丢弃。
     */
    private fun regexMatches(pattern: Pattern, events: List<ContextFlowEvent>): Set<Long>? {
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "ctx-recall-regex").apply { isDaemon = true }
        }
        return try {
            val task = executor.submit<Set<Long>> {
                val hits = HashSet<Long>()
                for (event in events) {
                    if (Thread.currentThread().isInterrupted) break
                    if (pattern.matcher(event.preview).find()) hits.add(event.seq)
                }
                hits
            }
            task.get(REGEX_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            null
        } catch (e: Exception) {
            null
        } finally {
            executor.shutdownNow()
        }
    }
}
