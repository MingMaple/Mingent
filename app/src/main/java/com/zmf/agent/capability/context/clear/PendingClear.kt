package com.zmf.agent.capability.context.clear

import java.util.concurrent.ConcurrentHashMap

/**
 * 一次「已受理、待回合结束执行」的清空请求。
 *
 * @param sessionId 要清空的会话
 * @param reason 助手写的清空理由（1–200 字）：进 `CLEAR` 事件与交接件抬头，事后能回答「为什么清」
 * @param at 受理时刻
 */
data class PendingClearRequest(val sessionId: String, val reason: String, val at: Long)

/**
 * 已受理的清空请求：工具在这里登记，[com.zmf.agent.feature.chat.ContextState] 在回合收口时执行。
 *
 * 为什么不在工具里直接清：工具的调用处在回合中途，此时请求视图正按历史段构建，清空会让
 * 已派发的工具调用与其结果不再配对（我们的视图按历史段拼，DSH 换容器不受此限）。
 * 因此工具只做「校验授权 → 消费 → 登记」，真正的清空落在回合结束。
 *
 * 与 DSH 的对应关系：对应其 `ho_handover rotate` 被受理后由生命周期在回合边界推进的做法；
 * 差异是我们没有换任容器，登记表只是一条待执行的意图，进程退出即失效（与 [ClearConsent] 同口径）。
 */
object PendingClear {

    /** 一条会话同时只挂一个待执行请求：授权本身一次性，重复登记只会是重复调用。 */
    private val pending = ConcurrentHashMap<String, PendingClearRequest>()

    /** 登记一次待执行清空；同名会话已有登记时以后者为准。 */
    fun register(
        sessionId: String,
        reason: String,
        at: Long = System.currentTimeMillis()
    ): PendingClearRequest {
        val request = PendingClearRequest(sessionId, reason.trim(), at)
        if (sessionId.isNotBlank()) pending[sessionId] = request
        return request
    }

    /** 是否有待执行请求；只看有没有，不取走。 */
    fun peek(sessionId: String): PendingClearRequest? = pending[sessionId]

    /** 取走待执行请求：返回非 null 即表示「这一次由调用方执行」，同一请求不会被取第二次。 */
    fun take(sessionId: String): PendingClearRequest? = pending.remove(sessionId)

    /** 丢弃待执行请求；会话被删、清空失败不再重试时调用。 */
    fun forget(sessionId: String) {
        pending.remove(sessionId)
    }

    /** 清空全部登记；仅测试使用。 */
    fun reset() {
        pending.clear()
    }
}
