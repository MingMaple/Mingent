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
 * - 正文上限 4000 字，超出即截断（截断点是硬上限，不因为「怕丢内容」放宽）。
 */
object CapsuleWriter {

    private const val TAG = "context"

    /** 胶囊正文上限：与论文 §4.1 一致，4000 字。 */
    const val MAX_BODY_CHARS = 4000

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
        at: Long = System.currentTimeMillis()
    ): Boolean {
        if (sessionId.isBlank()) return false
        val trimmed = body.trim()
        if (trimmed.isEmpty()) {
            FileLog.log(TAG, "胶囊正文为空，不写：" + sessionId)
            return false
        }
        val text = render(sessionId, trimmed, trigger, at)
        val ok = ContextArchiveStore.writeCapsule(context, sessionId, text, at)
        if (ok) {
            FileLog.log(
                TAG,
                "胶囊已写入：" + sessionId + "（" + trigger + "，正文 " + trimmed.take(MAX_BODY_CHARS).length +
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
    fun render(sessionId: String, body: String, trigger: String, at: Long): String {
        val time = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
            .format(java.util.Date(at))
        val clipped = if (body.length > MAX_BODY_CHARS) body.take(MAX_BODY_CHARS) else body
        return buildString {
            append("# 上下文胶囊 · 会话 ").append(sessionId).append('\n')
            append('\n')
            append("- 写入时间：").append(time).append('\n')
            append("- 触发来源：").append(trigger).append('\n')
            append("- 正文上限：").append(MAX_BODY_CHARS).append(" 字（超出截断）\n")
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
}
