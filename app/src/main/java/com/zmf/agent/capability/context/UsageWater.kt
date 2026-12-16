package com.zmf.agent.capability.context

/**
 * 用服务端返回的真实输入 tokens 校正上下文水位（仅 DeepSeek 预设启用）。
 *
 * 口径：当前水位＝上次请求的真实输入 tokens＋该请求产出的 assistant 消息及其后新增消息的估算。
 * 锚点不可用（没有真实值、下标越界或路由已变）时回落分段估算；其他模型始终走估算。
 */
object UsageWater {

    /**
     * @param estimated 当前请求视图的分段估算总量
     * @param promptTokens 上次请求服务端返回的输入 tokens（含缓存命中）
     * @param anchorIndex 上次请求产出的 assistant 消息绝对下标（该消息未包含在上次输入中）
     * @param sessionRoute 记录锚点时的 provider|model
     * @param currentRoute 当前 provider|model
     * @param totalMessages 当前会话消息总数
     * @param deltaTokens 从 anchorIndex 到末尾消息的估算 tokens
     */
    fun resolve(
        estimated: Int,
        promptTokens: Int,
        anchorIndex: Int,
        sessionRoute: String,
        currentRoute: String,
        totalMessages: Int,
        deltaTokens: Int
    ): Int {
        if (promptTokens <= 0 || anchorIndex < 0 || anchorIndex >= totalMessages) return estimated
        if (sessionRoute.isEmpty() || sessionRoute != currentRoute) return estimated
        return (promptTokens + deltaTokens.coerceAtLeast(0)).coerceAtLeast(0)
    }
}
