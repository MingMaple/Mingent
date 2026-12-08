package com.zmf.agent.capability.context.recall

import com.zmf.agent.core.store.ContextArchiveStore
import com.zmf.agent.core.store.ContextFlowEvent
import java.util.Locale

/**
 * 会话流水的内存索引。
 *
 * 三张表：`token → seq` 倒排、`kind → seq`、`tool → seq`。检索时先用结构化过滤与倒排缩小候选，
 * 再对候选逐条计分。索引不落盘：进程重启后首次检索按需重建，成本与单会话事件数线性相关，
 * 而单会话上限只有两万条。
 *
 * 只缓存最近 [MAX_CACHED] 个会话（对齐插件 `recall.mjs` 的 2 份）：索引体积与事件数成正比，
 * 缓存整个会话表会在长会话多的设备上占掉几十 MB 堆内存，而实际检索几乎总落在同一两条会话上。
 */
internal class ContextRecallIndex private constructor(
    val sessionId: String,
    val events: List<ContextFlowEvent>,
    private val bySeq: Map<Long, ContextFlowEvent>,
    private val tokens: Map<String, LongArray>,
    private val kinds: Map<String, LongArray>,
    private val tools: Map<String, LongArray>
) {

    /** 按事件号取事件；不存在返回 null。 */
    fun event(seq: Long): ContextFlowEvent? = bySeq[seq]

    /** 含该 token 的事件号；不存在返回空数组。 */
    fun seqsOfToken(token: String): LongArray = tokens[token] ?: EMPTY

    /** 该类型的事件号；不存在返回空数组。 */
    fun seqsOfKind(kind: String): LongArray = kinds[kind] ?: EMPTY

    /** 该工具的事件号（工具名按小写比对）；不存在返回空数组。 */
    fun seqsOfTool(tool: String): LongArray = tools[tool.lowercase(Locale.ROOT)] ?: EMPTY

    /** 索引的指纹：事件表一变（追加、轮转后重读、清空）或外部改写代号推进就必须重建。 */
    private class Stamp(val generation: Long, val size: Int, val firstSeq: Long, val lastSeq: Long)

    companion object {

        /** 同时缓存的会话数。 */
        private const val MAX_CACHED = 2

        private val EMPTY = LongArray(0)

        private const val CACHE_CAPACITY = 4

        /** 访问序 LRU：命中即移到队尾，超限淘汰最久未用的那个会话。 */
        private val cache = object : LinkedHashMap<String, Entry>(CACHE_CAPACITY, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
                size > MAX_CACHED
        }

        private class Entry(val stamp: Stamp, val index: ContextRecallIndex)

        /**
         * 取索引：事件表未变时复用缓存，变了就地重建。
         *
         * 指纹取「改写代号 + 条数 + 首尾事件号」：事件号单调递增，任何追加都会改变末号；
         * 轮转后重读会把上一代并入，首号可能变小，同样会改变指纹；备份导入这类绕过落盘层的
         * 外部改写由 [ContextArchiveStore.bumpGeneration] 推进代号来识别。
         */
        @Synchronized
        fun of(sessionId: String, events: List<ContextFlowEvent>): ContextRecallIndex {
            val stamp = Stamp(
                generation = ContextArchiveStore.generation(),
                size = events.size,
                firstSeq = events.firstOrNull()?.seq ?: 0L,
                lastSeq = events.lastOrNull()?.seq ?: 0L
            )
            val cached = cache[sessionId]
            if (cached != null && cached.stamp.generation == stamp.generation &&
                cached.stamp.size == stamp.size &&
                cached.stamp.firstSeq == stamp.firstSeq && cached.stamp.lastSeq == stamp.lastSeq
            ) {
                return cached.index
            }
            val built = build(sessionId, events)
            cache[sessionId] = Entry(stamp, built)
            return built
        }

        /**
         * 作废某会话的索引。会话删除时与落盘清理同批调用：
         * 只删文件不作废索引，本进程内仍能检索到已删会话的记录。
         */
        @Synchronized
        fun forget(sessionId: String) {
            cache.remove(sessionId)
        }

        /** 仅供单测观察缓存规模。 */
        @Synchronized
        internal fun cachedCount(): Int = cache.size

        /** 建索引：一次遍历同时填三张表。 */
        internal fun build(sessionId: String, events: List<ContextFlowEvent>): ContextRecallIndex {
            val bySeq = HashMap<Long, ContextFlowEvent>(events.size)
            val tokens = HashMap<String, MutableList<Long>>()
            val kinds = HashMap<String, MutableList<Long>>()
            val tools = HashMap<String, MutableList<Long>>()
            for (event in events) {
                bySeq[event.seq] = event
                for (token in tokensOf(event.preview)) {
                    tokens.getOrPut(token) { ArrayList() }.add(event.seq)
                }
                kinds.getOrPut(event.kind.lowercase(Locale.ROOT)) { ArrayList() }.add(event.seq)
                if (event.tool.isNotEmpty()) {
                    tools.getOrPut(event.tool.lowercase(Locale.ROOT)) { ArrayList() }.add(event.seq)
                }
            }
            return ContextRecallIndex(
                sessionId = sessionId,
                events = events,
                bySeq = bySeq,
                tokens = tokens.mapValues { it.value.toLongArray() },
                kinds = kinds.mapValues { it.value.toLongArray() },
                tools = tools.mapValues { it.value.toLongArray() }
            )
        }

        /**
         * 把一段文本切成检索用 token：中文按双字组，拉丁与数字按整词，统一小写。
         *
         * 与 `session_search` 同口径：中文双字组保证「上下文压缩」不会命中只含「上下文」的无关记录，
         * 拉丁整词避免 `tool` 命中 `toolbar`。单字中文保留单字，避免两个字的词被拆分为空集。
         */
        internal fun tokensOf(text: String): List<String> {
            if (text.isEmpty()) return emptyList()
            val lower = text.lowercase(Locale.ROOT)
            val out = LinkedHashSet<String>()
            val latin = StringBuilder()
            val cjk = StringBuilder()

            fun flushLatin() {
                if (latin.isEmpty()) return
                out.add(latin.toString())
                latin.clear()
            }

            fun flushCjk() {
                if (cjk.isEmpty()) return
                val run = cjk.toString()
                cjk.clear()
                if (run.length <= 2) {
                    out.add(run)
                } else {
                    for (i in 0..run.length - 2) out.add(run.substring(i, i + 2))
                }
            }

            for (ch in lower) {
                when {
                    isCjk(ch) -> {
                        flushLatin()
                        cjk.append(ch)
                    }
                    ch.isLetterOrDigit() || ch == '_' || ch == '-' || ch == '.' || ch == '/' -> {
                        flushCjk()
                        latin.append(ch)
                    }
                    else -> {
                        flushLatin()
                        flushCjk()
                    }
                }
            }
            flushLatin()
            flushCjk()
            return out.toList()
        }

        /** 是否为中日韩统一表意文字。 */
        private fun isCjk(ch: Char): Boolean {
            val code = ch.code
            return code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF || code in 0xF900..0xFAFF
        }
    }
}
