package com.zmf.agent.capability.subagent

import android.content.Context
import com.zmf.agent.core.store.SubAgentStore
import com.zmf.agent.core.store.SubAgentSummary
import com.zmf.agent.core.store.SubAgentDayStats
import com.zmf.agent.core.store.SubAgentContextSnapshot
import com.zmf.agent.core.store.SubAgentContentLoader
import com.zmf.agent.core.store.SessionComposition
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.UUID

/**
 * 子智能体的登记表，服务子任务面板与续聊恢复。
 *
 * 记录摘要经 [com.zmf.agent.core.store.SubAgentStore] 落盘，进程重启后从摘要索引恢复，
 * 正文与统计明细以隐藏子会话为准。记录带发起会话 id（[Entry.sessionId]），面板按会话过滤
 * （[snapshot] 带参重载）；SubAgentRunner 负责写入，界面订阅 [version] 后读取快照。
 * 写入发生在 IO 协程、读取发生在 Compose 主线程，因此整张表由一把锁保护，对外仅提供不可变快照，
 * 读取结果始终一致（不会出现面板中某条记录仅更新一半的情况）。
 */
object SubAgentRegistry {

    /** 运行中。 */
    const val RUNNING = "running"

    /** 已结束并拿到结论。 */
    const val DONE = "done"

    /** 结束了但失败（超时 / 异常 / 空结论），原因记在 [Entry.error]。 */
    const val FAILED = "failed"

    /** 面板中单条结论的最大字符数：完整结论仍通过工具结果传递，此处仅用于了解概要。 */
    const val RESULT_LIMIT = 400

    /** 续聊记录最多留多少条：超出丢最早的，但首条 user 必须保留（否则模型看不到最初的委托）。 */
    private const val MAX_TRANSCRIPT = 200

    /** 单条记录正文的上限，防止超长工具输出把内存撑大。 */
    private const val MAX_TURN_CHARS = 4000

    /** 一条子任务的登记信息。 */
    data class Entry(
        val id: String,
        /** 发起该子智能体的会话 id；空串表示调用方未提供会话。仅用于按会话筛选，不改变执行机制。 */
        val sessionId: String = "",
        val description: String,
        /** [RUNNING] / [DONE] / [FAILED]。 */
        val state: String,
        /** 已执行的轮数（AgentLoop 的轮次，从 1 开始；0 = 尚未开始）。 */
        val rounds: Int,
        val startedAt: Long,
        /** 结束时间；仍在运行时为 0。 */
        val finishedAt: Long,
        /** 成功结论，只保留前 [RESULT_LIMIT] 字符。 */
        val result: String,
        /** 失败原因，只保留前 [RESULT_LIMIT] 字符。 */
        val error: String,
        /** 最初的委托内容，续聊时让模型知道它在做什么。 */
        val prompt: String = "",
        /** 多轮子智能体执行完仍可续聊；单轮的收尾即结束，协议上不再接受消息。 */
        val multiTurn: Boolean = false,
        /** 可续跑的对话记录，供面板展示与 resume 重建上下文。 */
        val transcript: List<SubAgentTurn> = emptyList(),
        /** 这条记录用的模型：续聊沿用同一个，不中途换模型。 */
        val model: String = "",
        /** 最后一次写入时间。 */
        val updatedAt: Long = 0L,
        /** 隐藏子会话 id；成员正文与上下文事件落在这个会话下。 */
        val childSessionId: String = "",
        /** 归档标记：归档只释放活跃名额，不删除正文、上下文与统计。 */
        val archived: Boolean = false,
        /** 成员统计摘要；按请求累加，费用按全部计费请求是否都有价目判定。 */
        val stats: SubAgentStats = SubAgentStats(),
        /** 最近一次上下文快照：只含分段数字，不含正文；旧数据缺省 null。 */
        val contextSnapshot: SubAgentContextSnapshot? = null
    )

    /** 活跃成员上限：与同时运行上限 8 并存。 */
    const val MAX_ACTIVE = 32

    /** 归档/恢复结果。 */
    data class ArchiveOutcome(val ok: Boolean, val message: String)

    private val lock = Any()

    /**
     * 快照版本号：每次快照**实际发生变化**时 +1。
     *
     * 采用订阅 StateFlow 而非定时轮询：空闲时不会周期性唤醒并分配列表快照。
     * 使用 StateFlow 而非 Compose 的 mutableStateOf：写入发生在 IO 线程（Runner 中），
     * StateFlow 本身线程安全，也不要求调用方在组合中先持有它。
     */
    val version = MutableStateFlow(0)

    /** 对外快照：每次修改都换成新的 List，读者手里的旧引用不会被后续写入改掉。 */
    @Volatile
    private var entries: List<Entry> = emptyList()

    private var seq = 0

    @Volatile
    private var appContext: Context? = null

    private var loaded = false

    /** 启动或首次执行前从落盘摘要索引恢复成员；只做一次。 */
    fun ensureLoaded(context: Context) {
        synchronized(lock) {
            appContext = context.applicationContext
            if (loaded) return
            loaded = true
            val persisted = SubAgentStore.load(context)
            if (entries.isEmpty() && persisted.isNotEmpty()) {
                val now = System.currentTimeMillis()
                entries = persisted.map { s ->
                    val interrupted = s.state == RUNNING
                    s.toEntry().copy(
                        state = if (interrupted) FAILED else s.state,
                        finishedAt = if (interrupted && s.finishedAt == 0L) now else s.finishedAt,
                        error = if (interrupted) "进程重启时仍在运行，已按中断处理" else s.toEntry().error
                    )
                }
                bump()
                persistLocked()
            }
        }
    }

    /** 重新从落盘读取；测试与备份导入后使用。 */
    fun reload(context: Context) {
        synchronized(lock) {
            appContext = context.applicationContext
            loaded = true
            entries = SubAgentStore.load(context).map { it.toEntry() }
            bump()
        }
    }

    private fun persistLocked() {
        val ctx = appContext ?: return
        if (!loaded) return
        SubAgentStore.replaceAll(ctx, entries.map { it.toSummary() })
    }

    /** 登记一条「运行中」，返回它在面板里的 id。 */
    fun begin(description: String, multiTurn: Boolean = false, sessionId: String = ""): String =
        synchronized(lock) {
            seq++
            // id 规则（P24）：sa-<序号>-<随机段>。序号保证可读与排序；随机段防止其他来源猜测/枚举
            // 存活子智能体的 id——跨会话归属由 SubAgentRunner.resume 的 sessionId 比对承担，随机段是第二道防线。
            val id = "sa-" + seq + "-" + UUID.randomUUID().toString().take(8)
            val now = System.currentTimeMillis()
            entries = entries + Entry(
                id = id,
                sessionId = sessionId,
                description = description,
                state = RUNNING,
                rounds = 0,
                startedAt = now,
                finishedAt = 0L,
                result = "",
                error = "",
                multiTurn = multiTurn,
                updatedAt = now
            )
            bump()
            persistLocked()
            id
        }

    /** 这条记录是否可续聊：记录不存在或不是多轮，一律返回 false。 */
    fun canContinue(id: String): Boolean = find(id)?.multiTurn == true

    /** 记录本轮轮次；已结束的记录不再修改（收尾后迟到的进度回调不得将状态改回运行中）。 */
    fun progress(id: String, rounds: Int) {
        replace(id) { entry -> if (entry.state == RUNNING) entry.copy(rounds = rounds) else entry }
    }

    /** 成功收尾：结论截到 [RESULT_LIMIT] 字符。 */
    fun finish(id: String, result: String) {
        val now = System.currentTimeMillis()
        replace(id) { entry ->
            entry.copy(state = DONE, finishedAt = now, result = result.take(RESULT_LIMIT), updatedAt = now)
        }
    }

    /** 失败收尾：原因截到 [RESULT_LIMIT] 字符。 */
    fun fail(id: String, error: String) {
        val now = System.currentTimeMillis()
        replace(id) { entry ->
            entry.copy(state = FAILED, finishedAt = now, error = error.take(RESULT_LIMIT), updatedAt = now)
        }
    }

    /**
     * 父回合被停止时的连带收尾：只把仍在运行的记录改成失败。
     *
     * 与 [fail] 的区别是幂等且不覆盖已收尾的记录——停止发生在收尾之后时，
     * 那条已经拿到的结论必须保持 done，不能被迟到的停止改写成失败。
     */
    fun stop(id: String, reason: String) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val index = entries.indexOfFirst { it.id == id }
            if (index < 0) return
            val entry = entries[index]
            if (entry.state != RUNNING) return
            entries = entries.toMutableList().also {
                it[index] = entry.copy(
                    state = FAILED,
                    finishedAt = now,
                    error = reason.take(RESULT_LIMIT),
                    updatedAt = now
                )
            }
            bump()
            persistLocked()
        }
    }

    /** 用实际委托内容覆盖登记信息（执行至收尾才能取得 prompt/model/transcript）；不修改 state。 */
    fun attach(id: String, prompt: String, model: String, turns: List<SubAgentTurn>) {
        val now = System.currentTimeMillis()
        replace(id) { entry ->
            entry.copy(prompt = prompt, model = model, transcript = trim(turns), updatedAt = now)
        }
    }

    /** 续聊时追加两条（用户新消息、子智能体新结论），同样受条数与长度上限约束。 */
    fun appendTurns(id: String, turns: List<SubAgentTurn>) {
        if (turns.isEmpty()) return
        val now = System.currentTimeMillis()
        replace(id) { entry ->
            entry.copy(transcript = trim(entry.transcript + turns), updatedAt = now)
        }
    }

    /** 续聊开始：把已完成/失败的那条重新标成运行中，并发闸之外再加一道「同一条不能被续两次」。 */
    fun markRunning(id: String) {
        val now = System.currentTimeMillis()
        replace(id) { entry ->
            entry.copy(state = RUNNING, finishedAt = 0L, rounds = 0, updatedAt = now)
        }
    }

    /** 同步读一条记录：resume 要靠它重建上下文。 */
    fun find(id: String): Entry? = synchronized(lock) { entries.firstOrNull { it.id == id } }

    /**
     * Web 作用域解析：若 [sessionId] 是某条记录的隐藏子会话 id 且其父会话 id 非空，
     * 返回父会话 id；否则原样返回。
     *
     * 只读当前内存快照，不加锁也不写盘；空串、未知 id 与旧数据回退原值。
     * Profile、Cookie、网页存储、下载记录、电脑模式与 Cookie 站点记录都按该结果定位。
     */
    fun webScopeOf(sessionId: String): String {
        if (sessionId.isEmpty()) return sessionId
        val parent = entries.firstOrNull {
            it.childSessionId.isNotEmpty() && it.childSessionId == sessionId && it.sessionId.isNotEmpty()
        }?.sessionId
        return parent ?: sessionId
    }

    /**
     * 指定父会话下已登记的全部隐藏子会话 id（去重，保持登记顺序）。
     *
     * 删除主会话时用于定位其子会话的标签表；未登记子会话的旧记录不产生条目。
     */
    fun childSessionIdsOf(parentSessionId: String): List<String> {
        if (parentSessionId.isEmpty()) return emptyList()
        return entries.asSequence()
            .filter { it.sessionId == parentSessionId && it.childSessionId.isNotEmpty() }
            .map { it.childSessionId }
            .distinct()
            .toList()
    }

    /** 某主会话的活跃成员数（未归档；含已完成与失败成员）。 */
    fun activeCount(parentSessionId: String): Int =
        synchronized(lock) { entries.count { it.sessionId == parentSessionId && !it.archived } }

    /** 绑定成员与隐藏子会话 id；正文与上下文事件写到该子会话。 */
    fun attachChildSession(id: String, childSessionId: String) {
        replace(id) { it.copy(childSessionId = childSessionId) }
    }

    /** 累加成员统计摘要。 */
    fun updateStats(id: String, block: (SubAgentStats) -> SubAgentStats) {
        replace(id) { it.copy(stats = block(it.stats), updatedAt = System.currentTimeMillis()) }
    }

    /** 写入最近一次上下文快照（只写摘要数字，不读取正文），并推进版本号、持久化。 */
    fun updateContextSnapshot(id: String, snapshot: SubAgentContextSnapshot) {
        replace(id) { it.copy(contextSnapshot = snapshot, updatedAt = System.currentTimeMillis()) }
    }

    /**
     * 归档或恢复成员（能力层 API，供 subagent_archive 工具与后续 UI 使用）。
     *
     * 运行中的成员不可归档；恢复受 32 个活跃成员限制；重复归档与重复恢复幂等；
     * 归档不删除正文、上下文与统计，也不改变父会话历史汇总。
     */
    fun archive(id: String, archived: Boolean, parentSessionId: String): ArchiveOutcome {
        val entry = find(id) ?: return ArchiveOutcome(false, "子智能体不存在：" + id)
        if (entry.sessionId != parentSessionId) {
            return ArchiveOutcome(false, "该子智能体不属于当前会话：" + id)
        }
        if (entry.archived == archived) {
            return ArchiveOutcome(true, if (archived) "已归档「" + entry.description + "」" else "已恢复「" + entry.description + "」")
        }
        if (archived && entry.state == RUNNING) {
            return ArchiveOutcome(false, "运行中的子智能体不可归档：" + id + "；等它结束后再归档")
        }
        if (!archived && activeCount(parentSessionId) >= MAX_ACTIVE) {
            return ArchiveOutcome(
                false,
                "[E_LIMIT] 活跃子智能体已达 " + MAX_ACTIVE + " 个上限：先归档一个已结束的子智能体再恢复。"
            )
        }
        replace(id) { it.copy(archived = archived, updatedAt = System.currentTimeMillis()) }
        if (archived) SubAgentContentLoader.releaseIf(entry.childSessionId, "归档")
        return ArchiveOutcome(
            true,
            (if (archived) "已归档「" else "已恢复「") + entry.description + "」"
        )
    }

    /** 先截断单条正文，再按条数上限丢弃最早记录（保留首条 user 消息）。 */
    private fun trim(turns: List<SubAgentTurn>): List<SubAgentTurn> {
        val clipped = turns.map { turn ->
            if (turn.text.length <= MAX_TURN_CHARS) {
                turn
            } else {
                turn.copy(text = turn.text.take(MAX_TURN_CHARS) + "…")
            }
        }
        if (clipped.size <= MAX_TRANSCRIPT) return clipped
        val firstUser = clipped.firstOrNull { it.role == "user" }
        val tail = clipped.takeLast(if (firstUser == null) MAX_TRANSCRIPT else MAX_TRANSCRIPT - 1)
        return if (firstUser == null) tail else listOf(firstUser) + tail.filter { it !== firstUser }
    }

    /** 当前全量快照（按创建顺序，新记录在末尾；排序由面板决定）。诊断/日志用途。 */
    fun snapshot(): List<Entry> = entries

    /**
     * 指定会话的快照（P25）：只返回该会话发起的记录。
     * sessionId 为空串的旧记录（调用方未提供会话）不归属任何会话，任何会话面板都不显示。
     */
    fun snapshot(sessionId: String): List<Entry> {
        if (sessionId.isBlank()) return emptyList()
        return entries.filter { it.sessionId == sessionId }
    }

    /** 丢掉所有已结束的记录，只留运行中的。 */
    fun clearFinished() {
        synchronized(lock) {
            val next = entries.filter { it.state == RUNNING }
            // 原本全部为运行中（或原本为空）时不视为变化，避免无意义地刷新界面
            if (next.size != entries.size) {
                entries = next
                bump()
                persistLocked()
            }
        }
    }

    /**
     * 丢弃指定会话的登记条目（X10 会话删除的级联清理）：面板不再为已删会话显示子智能体。
     * 仍在运行中的子智能体也一并移除——发起会话已不存在，其结论无处回写，
     * 协程随回合取消结束，面板里不留孤儿。
     */
    fun clearSession(sessionId: String) {
        if (sessionId.isBlank()) return
        synchronized(lock) {
            val removed = entries.filter { it.sessionId == sessionId }
            val next = entries.filterNot { it.sessionId == sessionId }
            if (next.size != entries.size) {
                entries = next
                bump()
                persistLocked()
                removed.forEach { SubAgentContentLoader.releaseIf(it.childSessionId, "删除父会话") }
            }
            // 父会话删除时即使摘要索引尚未整表载入，也要按归属删掉落盘条目
            appContext?.let { SubAgentStore.removeByParent(it, sessionId) }
        }
    }

    /** 当前运行中的子智能体数（X09 内存采样的活动判定与留证用）。 */
    fun runningCount(): Int = entries.count { it.state == RUNNING }

    private fun Entry.toSummary(): SubAgentSummary = SubAgentSummary(
        id = id,
        sessionId = childSessionId,
        parentSessionId = sessionId,
        description = description,
        state = state,
        startedAt = startedAt,
        finishedAt = finishedAt,
        archived = archived,
        multiTurn = multiTurn,
        model = model,
        updatedAt = updatedAt,
        promptTokens = stats.promptTokens,
        completionTokens = stats.completionTokens,
        cacheHitTokens = stats.cacheHitTokens,
        cacheMissTokens = stats.cacheMissTokens,
        cacheWriteTokens = stats.cacheWriteTokens,
        requests = stats.requests,
        pricedRequests = stats.pricedRequests,
        unpricedRequests = stats.unpricedRequests,
        costCny = stats.costCny,
        toolCalls = stats.toolCalls,
        steps = stats.steps,
        modelMillis = stats.modelMillis,
        toolMillis = stats.toolMillis,
        wallMs = stats.wallMs,
        turns = stats.turns,
        composition = stats.composition,
        ttftMillis = stats.ttftMillis,
        ttftCount = stats.ttftCount,
        genMillis = stats.genMillis,
        genTokens = stats.genTokens,
        reasoningMillis = stats.reasoningMillis,
        textMillis = stats.textMillis,
        toolArgMillis = stats.toolArgMillis,
        days = stats.days,
        contextSnapshot = contextSnapshot
    )

    private fun SubAgentSummary.toEntry(): Entry = Entry(
        id = id,
        sessionId = parentSessionId,
        description = description,
        state = state,
        rounds = 0,
        startedAt = startedAt,
        finishedAt = finishedAt,
        result = "",
        error = "",
        prompt = "",
        multiTurn = multiTurn,
        transcript = emptyList(),
        model = model,
        updatedAt = updatedAt,
        childSessionId = sessionId,
        archived = archived,
        stats = SubAgentStats(
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            cacheHitTokens = cacheHitTokens,
            cacheMissTokens = cacheMissTokens,
            cacheWriteTokens = cacheWriteTokens,
            requests = requests,
            pricedRequests = pricedRequests,
            unpricedRequests = unpricedRequests,
            costCny = costCny,
            toolCalls = toolCalls,
            steps = steps,
            modelMillis = modelMillis,
            toolMillis = toolMillis,
            wallMs = wallMs,
            turns = turns,
            composition = composition,
            ttftMillis = ttftMillis,
            ttftCount = ttftCount,
            genMillis = genMillis,
            genTokens = genTokens,
            reasoningMillis = reasoningMillis,
            textMillis = textMillis,
            toolArgMillis = toolArgMillis,
            days = days
        ),
        contextSnapshot = contextSnapshot
    )

    /** 版本号仅在同一把锁内递增：所有写入路径均已由锁串行化，不会遗漏或重复。 */
    private fun bump() {
        version.value = version.value + 1
    }

    /** 按 id 查找下标并整体替换该条记录；找不到（例如刚被清空）时不做任何操作。 */
    private fun replace(id: String, block: (Entry) -> Entry) {
        synchronized(lock) {
            val index = entries.indexOfFirst { it.id == id }
            if (index >= 0) {
                entries = entries.toMutableList().also { it[index] = block(it[index]) }
                // 找不到记录就不改动版本号：收尾回调晚到这类空操作不应触发界面刷新
                bump()
                persistLocked()
            }
        }
    }
}

/** 子智能体统计摘要：只存累计值，不含正文与按秒明细。 */
data class SubAgentStats(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cacheHitTokens: Int = 0,
    val cacheMissTokens: Int = 0,
    val cacheWriteTokens: Int = 0,
    val requests: Int = 0,
    val pricedRequests: Int = 0,
    val unpricedRequests: Int = 0,
    val costCny: Double = 0.0,
    val toolCalls: Int = 0,
    val steps: Int = 0,
    val modelMillis: Long = 0L,
    val toolMillis: Long = 0L,
    val wallMs: Long = 0L,
    val turns: Int = 0,
    val composition: SessionComposition = SessionComposition(),
    val ttftMillis: Long = 0L,
    val ttftCount: Int = 0,
    val genMillis: Long = 0L,
    val genTokens: Int = 0,
    val reasoningMillis: Long = 0L,
    val textMillis: Long = 0L,
    val toolArgMillis: Long = 0L,
    val days: Map<String, SubAgentDayStats> = emptyMap()
)

/** 子智能体的一轮对话；[tools] 记这一轮调用过的工具名，只用于展示。 */
data class SubAgentTurn(
    val role: String,
    val text: String,
    val tools: List<String> = emptyList()
)
