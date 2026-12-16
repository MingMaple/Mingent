package com.zmf.agent.capability.context.capsule

import android.content.Context
import com.zmf.agent.core.log.FileLog
import com.zmf.agent.core.store.ContextArchiveStore

/**
 * 压缩胶囊：一次压缩之后留给「下一步」的最小交接件。
 *
 * 与摘要的分工：
 * - **摘要**（`contextSummary`）是给模型读的历史替身，替换进请求前缀，越长越像原文；
 * - **胶囊**是给人、也给下一个回合的助手看的交接件，只回答「目标是什么、做到哪、下一步做什么」，
 *   落成 `appdata/context/capsule/<会话 id>.md`，不进入请求。
 *
 * 两者不能互相顶替：摘要被折叠进上下文，胶囊独立留在磁盘上；会话被清空（阶段 3）时胶囊仍保留。
 *
 * 写入约定：
 * - 只留最新一份，旧份挪进 `context/archive/<会话 id>/<时间戳>.md`；
 * - 先写 `.tmp` 再改名，写失败就撤掉半份，**不覆盖上一份可用胶囊**；
 * - 正文上限 4000 字：超出时按优先级裁剪——约束原文最先保留，其次是目标与状态，最后是其余段落；
 *   裁剪后在末尾写明省略段数，读的人据此知道「这份胶囊不完整」。约束本身已超上限时只注明、不再裁别的段落。
 *   上限是硬上限，不因为「怕丢内容」放宽。
 */
object CapsuleWriter {

    private const val TAG = "context"

    /** 胶囊正文上限：与论文 §4.1 一致，4000 字。 */
    const val MAX_BODY_CHARS = 4000

    /** 机制兜底胶囊渲染上限：与 dsh-handover 1.4.0 的 capsuleMaxChars 一致。 */
    const val MECHANISM_MAX_BODY_CHARS = 4600

    /** 触发来源的固定说法，写进胶囊抬头，便于日后回看「这份是谁让写的」。 */
    const val TRIGGER_GATE = "闸门强制压缩"
    const val TRIGGER_ASSISTANT = "助手自主压缩"
    const val TRIGGER_MANUAL = "手动压缩"

    /**
     * 写一份胶囊，返回是否写入成功。
     *
     * @param body 胶囊正文（目标 / 已完成 / 下一步）；空白正文直接失败：没有正文的胶囊
     *   比没有胶囊更糟——它会让下一个回合以为「已经有交接件了」。
     * @param trigger 触发来源，取 [TRIGGER_GATE]／[TRIGGER_ASSISTANT]／[TRIGGER_MANUAL]
     */
    fun write(
        context: Context,
        sessionId: String,
        body: String,
        trigger: String,
        at: Long = System.currentTimeMillis(),
        limit: Int = MAX_BODY_CHARS
    ): Boolean {
        if (sessionId.isBlank()) return false
        val trimmed = body.trim()
        if (trimmed.isEmpty()) {
            FileLog.log(TAG, "胶囊正文为空，不写：" + sessionId)
            return false
        }
        val text = render(sessionId, trimmed, trigger, at, limit)
        val ok = ContextArchiveStore.writeCapsule(context, sessionId, text, at)
        if (ok) {
            FileLog.log(
                TAG,
                "胶囊已写入：" + sessionId + "（" + trigger + "，正文 " + trimmed.take(limit).length +
                    " 字，旧份已归档）"
            )
        }
        return ok
    }

    /**
     * 胶囊全文：抬头（谁、何时、在哪）＋ 正文 ＋ 召回行。
     *
     * 抬头与召回行是固定结构，正文才是唯一的变量：检索时按抬头就能判断「这份是不是这次压缩的产物」。
     */
    fun render(
        sessionId: String,
        body: String,
        trigger: String,
        at: Long,
        limit: Int = MAX_BODY_CHARS
    ): String {
        val time = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
            .format(java.util.Date(at))
        val clipped = fitBody(body, limit)
        return buildString {
            append("# 上下文胶囊 · 会话 ").append(sessionId).append('\n')
            append('\n')
            append("- 写入时间：").append(time).append('\n')
            append("- 触发来源：").append(trigger).append('\n')
            append("- 正文上限：").append(limit).append(" 字（超出截断）\n")
            append("- 事件流水：appdata/context/events/").append(sessionId).append(".jsonl\n")
            append('\n')
            append("---\n")
            append('\n')
            append(clipped).append('\n')
            append('\n')
            append("---\n")
            append('\n')
            append("## 召回\n")
            append('\n')
            append("本文件只是交接件，不含原文。需要原文细节时：\n")
            append("- 用 `context_recall` 按关键词检索本会话的流水（压缩区间、工具调用、错误）；\n")
            append("- 需要整段对话时读会话文件 `appdata/sessions/").append(sessionId).append(".jsonl`。\n")
        }
    }

    /** 正文块之间的分隔：一个空行（允许空行里夹空格或制表符）。 */
    private val BLOCK_SEPARATOR = Regex("\n[ \t]*\n")

    /** 块的优先级：数字越小越先保留。 */
    private const val PRIORITY_CONSTRAINT = 0
    private const val PRIORITY_STATE = 1
    private const val PRIORITY_REST = 2

    /** 判定段首标题用的记号：Markdown 标题、列表符号与粗体。 */
    private val HEADING_MARKS = Regex("^[#>*\\-—·\\s]+")

    /** 约束类标题的识别词，命中即整块视为「约束原文」。 */
    private val CONSTRAINT_HEADS = listOf("约束", "硬约束", "规则", "禁止", "红线")

    /** 目标与状态类标题的识别词。 */
    private val STATE_HEADS = listOf("目标", "状态", "已完成", "进度", "下一步", "待办", "当前")

    /**
     * 把正文裁进 [MAX_BODY_CHARS]：**按优先级裁剪，不静默截断**。
     *
     * 口径与 `dsh-handover` 1.1.5 的「兜底胶囊超上限时按优先级裁剪、末尾写明省略条数」对齐：
     * 约束原文最先保留（一条不丢），其次是目标与状态，最后才是其余段落；
     * 裁完在末尾补一行省略说明，读的人据此知道「这份胶囊不完整」。
     *
     * 分三种情形：
     * 1. 未超上限：原样返回，一个字节都不改；
     * 2. 有可识别的标题结构：按块裁剪并计入省略段数；
     * 3. 没有标题结构（自由正文，例如摘要直接充当正文）或约束块本身就超上限：
     *    按原文顺序保留，末尾写明省略的字数或「已超上限」，不猜哪一句更重要。
     */
    private fun fitBody(body: String, limit: Int = MAX_BODY_CHARS): String {
        if (body.length <= limit) return body
        val blocks = body.split(BLOCK_SEPARATOR)
        val priorities = blocks.map { priorityOf(it) }
        if (priorities.all { it == PRIORITY_REST }) {
            return body.take(limit) + "\n\n" + overflowCharsNote(body.length - limit, limit)
        }
        // 按「优先级升序、同级保持原顺序」挑块：先约束，再目标与状态，最后其余。
        val order = blocks.indices.sortedWith(compareBy<Int> { priorities[it] }.thenBy { it })
        val keep = BooleanArray(blocks.size)
        var used = 0
        var keptCount = 0
        for (index in order) {
            val cost = blocks[index].length + if (keptCount == 0) 0 else 2
            // 约束块无条件保留：宁可下一次写一份更短的胶囊，也不让约束在交接件里消失。
            if (priorities[index] == PRIORITY_CONSTRAINT) {
                keep[index] = true
                used += cost
                keptCount++
                continue
            }
            // 其余块要为省略说明预留位置，预留下限按「省略段数」的最大位数估：多留几个字不算浪费
            if (used + cost + overflowNote(blocks.size, limit).length + 2 > limit) continue
            keep[index] = true
            used += cost
            keptCount++
        }
        val omitted = blocks.size - keptCount
        val text = blocks.filterIndexed { index, _ -> keep[index] }.joinToString("\n\n")
        // 约束本身已超上限：不再裁别的，只注明「已超上限」，否则下一步会缺了目标。
        if (used >= limit) {
            return text + "\n\n（正文已超过 " + limit + " 字渲染上限，约束原文完整保留，其余段落未纳入）"
        }
        return text + "\n\n" + overflowNote(omitted, limit)
    }

    /** 省略说明：只说「省了几段」，不列被省内容，避免说明本身又占掉一段正文的位置。 */
    private fun overflowNote(omitted: Int, limit: Int = MAX_BODY_CHARS): String =
        "（正文超过 " + limit + " 字渲染上限，已省略 " + omitted + " 段；约束原文优先保留）"

    /** 无标题结构时的省略说明：按字计，因为此时裁掉的是同一段正文的尾部。 */
    private fun overflowCharsNote(omitted: Int, limit: Int = MAX_BODY_CHARS): String =
        "（正文超过 " + limit + " 字渲染上限，已省略 " + omitted + " 字）"

    /** 块的优先级：按段首标题判定，认不出标题的归入「其余」。 */
    private fun priorityOf(block: String): Int {
        val head = block.lineSequence().firstOrNull { it.isNotBlank() } ?: return PRIORITY_REST
        val title = HEADING_MARKS.replace(head.trim(), "").trim()
        if (CONSTRAINT_HEADS.any { title.startsWith(it) }) return PRIORITY_CONSTRAINT
        if (STATE_HEADS.any { title.startsWith(it) }) return PRIORITY_STATE
        return PRIORITY_REST
    }
}
