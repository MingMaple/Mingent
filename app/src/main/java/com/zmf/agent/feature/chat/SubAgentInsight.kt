package com.zmf.agent.feature.chat

import com.zmf.agent.core.store.InsightColors
import com.zmf.agent.core.store.InsightPart
import com.zmf.agent.core.store.InsightSessionView
import com.zmf.agent.core.store.SubAgentSummary

/**
 * 把子智能体摘要装配成统计视图数据；纯函数，不访问存储、不读取子会话正文。
 *
 * 上下文快照存在时按七段填入占用明细，配色与主会话洞察保持一致；旧摘要没有快照时
 * `contextAvailable = false`，界面沿用短横线。其余 Token、费用、请求、工具与耗时字段只读摘要。
 */
internal fun subAgentInsightView(summary: SubAgentSummary): InsightSessionView {
    val cacheTotal = summary.cacheHitTokens + summary.cacheMissTokens + summary.cacheWriteTokens
    val cacheRate = if (cacheTotal > 0) summary.cacheHitTokens.toFloat() / cacheTotal else null
    val allPriced = summary.unpricedRequests == 0 && summary.pricedRequests > 0
    val snapshot = summary.contextSnapshot
    val window = snapshot?.windowTokens ?: 0
    val estimated = snapshot?.estimatedTokens ?: 0
    val ratio = if (window > 0) estimated.toFloat() / window else 0f
    val parts = snapshot?.let { s ->
        listOf(
            InsightPart("系统提示词", s.systemTokens, InsightColors.SYSTEM),
            InsightPart("工具定义", s.toolsTokens, InsightColors.TOOLS),
            InsightPart("用户消息", s.userTokens, InsightColors.USER),
            InsightPart("注入内容", s.summaryTokens, InsightColors.INJECT),
            InsightPart("技能注入", s.skillsTokens, InsightColors.SKILLS),
            InsightPart("助手消息", s.assistantTokens, InsightColors.ASSISTANT),
            InsightPart("工具结果", s.toolResultsTokens, InsightColors.TOOL_RESULTS)
        )
    }.orEmpty()
    return InsightSessionView(
        sessionId = summary.sessionId.ifBlank { summary.id },
        title = summary.description.ifBlank { "子智能体" },
        isCurrent = false,
        window = window,
        estimatedTokens = estimated,
        ratio = ratio,
        parts = parts,
        tokenComposition = summary.composition.takeIf { !it.isEmpty },
        cacheRate = cacheRate,
        requests = summary.requests,
        activeMillis = summary.modelMillis + summary.toolMillis,
        ttftMillis = summary.ttftMillis,
        reasoningMillis = summary.reasoningMillis,
        textMillis = summary.textMillis,
        toolArgMillis = summary.toolArgMillis,
        toolMillis = summary.toolMillis,
        outputSpeed = if (summary.genMillis > 0 && summary.genTokens > 0) {
            (summary.genTokens * 1000L / summary.genMillis).toInt()
        } else {
            null
        },
        toolCalls = summary.toolCalls,
        isSubagent = true,
        costCny = if (allPriced) summary.costCny else null,
        pricedRequests = summary.pricedRequests,
        unpricedRequests = summary.unpricedRequests,
        promptTokens = summary.promptTokens,
        completionTokens = summary.completionTokens,
        cacheHitTokens = summary.cacheHitTokens,
        cacheMissTokens = summary.cacheMissTokens,
        cacheWriteTokens = summary.cacheWriteTokens,
        contextAvailable = snapshot != null,
        turns = summary.turns
    )
}
