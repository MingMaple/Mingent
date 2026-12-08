package com.zmf.agent.feature.chat

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.snapshots.SnapshotStateList
import com.zmf.agent.core.model.ChatMessage

/**
 * 会话消息表：**每个会话各持一份「已载入窗口」**。
 *
 * 为什么不是一份列表：生成回复期间允许切换会话（用户 2026-11-15 要求）。只有一份列表时，
 * 切会话必然要 `clear + addAll`，正在跑的那一轮就没了写入目标——界面看到的会是新会话的内容，
 * 而回合仍在往同一份列表里追加，两边的消息互相污染。
 *
 * **自阶段 4 起，列表不再等于全会话**：打开会话只载入尾部若干页，更早的内容留在盘上。
 * 因此每个会话除了列表，还要记两个数：
 * - [Window.startOrdinal]：列表第一条消息的绝对序号（= 事件里的 `mno`）；
 * - [Window.total]：全量条数（含未载入）。
 *
 * 「窗口内第 i 条」的绝对序号恒为 `startOrdinal + i`。任何需要「全量」的地方
 * （落盘、回滚、交接件、请求视图起点之前的部分）都必须走 `ChatViewModel.materialize`，
 * 不能拿 `messages.size` 当总量——那只是窗口条数。
 */
internal class SessionMessageStore {

    /** 一条会话的窗口：正文列表 + 它在全量里的位置。 */
    internal class Window(
        val messages: SnapshotStateList<ChatMessage>,
        /** 第一条消息的绝对序号；全量载入时为 0。 */
        var startOrdinal: Int = 0,
        /** 全量条数；未载入的会话为 0。 */
        var total: Int = 0
    ) {

        /**
         * 全量条数：`total` 由 [put] 写入；此后窗口内追加的条数按绝对序号补上。
         *
         * 为什么不能只看 `total`：新建会话没有任何 [put]（文件还不存在），发消息只往 [messages]
         * 里追加，`total` 会一直停在 0；已打开的会话继续追加时 `total` 也不增长。两种情形都会让
         * 「取全量正文」拿到空表或漏掉尾部几条——清空正是靠它取全量，取不到就报「没有可清空的正文」。
         *
         * 取两者较大值而不是直接相加：`total` 包含未载入的更早消息，窗口条数只覆盖尾部一段，
         * 只有窗口涨过 `total` 时（追加过新消息）才需要把它顶上去。
         */
        fun effectiveTotal(): Int = maxOf(total, startOrdinal + messages.size)
    }

    private val windows = HashMap<String, Window>()

    /**
     * 最近访问顺序（LRU）：只看过、没再进去的会话窗口要能丢掉。
     *
     * DSH 的 Session 实例按引用计数回收；我们每打开一条就留一份窗口，长时间翻会话会线性涨内存。
     * 这里只做「上限 + 丢弃最久未用」，丢弃是安全的：窗口随时能从盘上按序号重新读回来。
     */
    private val recent = ArrayDeque<String>()

    /** 该会话的消息列表；第一次访问时就地建一份空的。 */
    fun of(sessionId: String): SnapshotStateList<ChatMessage> = window(sessionId).messages

    /** 该会话的窗口对象（含序号与总量）。 */
    fun window(sessionId: String): Window {
        touch(sessionId)
        return windows.getOrPut(sessionId) { Window(mutableStateListOf()) }
    }

    private fun touch(sessionId: String) {
        recent.remove(sessionId)
        recent.addLast(sessionId)
    }

    /**
     * 把最久未用的窗口丢掉，只留 [max] 份（[keep] 里的永不丢：当前会话与正在跑的回合）。
     *
     * 返回丢掉的 id，供调用方记日志。
     */
    fun trim(max: Int = 6, keep: Set<String> = emptySet()): List<String> {
        val dropped = ArrayList<String>()
        while (windows.size > max) {
            val victim = recent.firstOrNull { it !in keep && windows.containsKey(it) }
                ?: recent.firstOrNull { it !in keep }
                ?: break
            recent.remove(victim)
            windows.remove(victim)
            dropped.add(victim)
        }
        return dropped
    }

    fun startOrdinal(sessionId: String): Int = window(sessionId).startOrdinal

    fun total(sessionId: String): Int = window(sessionId).effectiveTotal()

    /** 整体换掉某会话的窗口（打开会话、加载更早、回滚后重载都走它）。 */
    fun put(sessionId: String, messages: List<ChatMessage>, startOrdinal: Int, total: Int) {
        val window = window(sessionId)
        window.messages.clear()
        window.messages.addAll(messages)
        window.startOrdinal = startOrdinal
        window.total = total
    }

    /** 已经载入内存的会话及其列表；落盘时要把这些覆盖回各自的会话记录。 */
    fun loaded(): Map<String, SnapshotStateList<ChatMessage>> =
        windows.mapValues { it.value.messages }

    /** 会话被真删时一并丢弃内存里那一份，避免 id 复用时读到旧内容。 */
    fun forget(sessionId: String) {
        windows.remove(sessionId)
        recent.remove(sessionId)
    }
}
