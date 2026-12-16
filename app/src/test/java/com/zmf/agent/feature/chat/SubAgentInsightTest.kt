package com.zmf.agent.feature.chat

import com.zmf.agent.core.store.InsightColors
import com.zmf.agent.core.store.SessionComposition
import com.zmf.agent.core.store.SubAgentContentLoader
import com.zmf.agent.core.store.SubAgentContextSnapshot
import com.zmf.agent.core.store.SubAgentSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 子智能体统计视图的纯摘要装配；不依赖 Android，不读取隐藏子会话正文。 */
class SubAgentInsightTest {

    @Test
    fun legacySummaryWithoutSnapshotStaysUnavailable() {
        val view = subAgentInsightView(
            SubAgentSummary(
                id = "sa-old",
                description = "旧成员",
                requests = 2,
                promptTokens = 100,
                completionTokens = 20,
                cacheHitTokens = 2,
                cacheMissTokens = 1,
                pricedRequests = 2,
                costCny = 0.5
            )
        )
        assertFalse(view.contextAvailable)
        assertEquals(0, view.window)
        assertEquals(0, view.estimatedTokens)
        assertEquals(0f, view.ratio, 0f)
        assertTrue(view.parts.isEmpty())
        assertEquals(2f / 3f, view.cacheRate ?: -1f, 0.0001f)
        assertEquals(0.5, view.costCny ?: -1.0, 0.0001)
        assertEquals(100, view.promptTokens)
        assertEquals(20, view.completionTokens)
    }

    @Test
    fun snapshotFeedsWindowRatioAndSevenParts() {
        val snapshot = SubAgentContextSnapshot(
            windowTokens = 200_000,
            estimatedTokens = 50_000,
            systemTokens = 1_000,
            skillsTokens = 200,
            summaryTokens = 300,
            toolsTokens = 4_000,
            userTokens = 500,
            assistantTokens = 600,
            toolResultsTokens = 700,
            snapshotAt = 123L
        )
        val view = subAgentInsightView(
            SubAgentSummary(
                id = "sa-new",
                description = "新成员",
                contextSnapshot = snapshot,
                requests = 3,
                pricedRequests = 3,
                costCny = 1.25
            )
        )
        assertTrue(view.contextAvailable)
        assertEquals(200_000, view.window)
        assertEquals(50_000, view.estimatedTokens)
        assertEquals(0.25f, view.ratio, 0.0001f)
        assertEquals(
            listOf(
                Triple("系统提示词", 1_000, InsightColors.SYSTEM),
                Triple("工具定义", 4_000, InsightColors.TOOLS),
                Triple("用户消息", 500, InsightColors.USER),
                Triple("注入内容", 300, InsightColors.INJECT),
                Triple("技能注入", 200, InsightColors.SKILLS),
                Triple("助手消息", 600, InsightColors.ASSISTANT),
                Triple("工具结果", 700, InsightColors.TOOL_RESULTS)
            ),
            view.parts.map { Triple(it.label, it.tokens, it.colorArgb) }
        )
    }

    @Test
    fun buildingViewDoesNotTouchContentCache() {
        val before = SubAgentContentLoader.currentId()
        val view = subAgentInsightView(
            SubAgentSummary(
                id = "sa-cache",
                contextSnapshot = SubAgentContextSnapshot(
                    windowTokens = 100,
                    estimatedTokens = 10,
                    systemTokens = 10
                )
            )
        )
        assertTrue(view.contextAvailable)
        assertEquals(before, SubAgentContentLoader.currentId())
    }

    @Test
    fun unpricedRequestHidesCostWhileTokensRemain() {
        val view = subAgentInsightView(
            SubAgentSummary(
                id = "sa-cost",
                requests = 2,
                pricedRequests = 1,
                unpricedRequests = 1,
                costCny = 0.3,
                promptTokens = 100,
                completionTokens = 10
            )
        )
        assertEquals(null, view.costCny)
        assertEquals(100, view.promptTokens)
        assertEquals(10, view.completionTokens)
    }

    @Test
    fun compositionAndTimingFeedTheSamePanelsAsMainSession() {
        val composition = SessionComposition(
            system = 10,
            skills = 6,
            tools = 20,
            user = 30,
            inject = 5,
            assistant = 40,
            toolResults = 7,
            output = 50
        )
        val view = subAgentInsightView(
            SubAgentSummary(
                id = "sa-rich",
                composition = composition,
                requests = 2,
                modelMillis = 1_000,
                toolMillis = 500,
                ttftMillis = 100,
                ttftCount = 2,
                genMillis = 200,
                genTokens = 40,
                reasoningMillis = 30,
                textMillis = 70,
                toolArgMillis = 10
            )
        )
        assertEquals(composition, view.tokenComposition)
        assertEquals(100, view.ttftMillis)
        assertEquals(30, view.reasoningMillis)
        assertEquals(70, view.textMillis)
        assertEquals(10, view.toolArgMillis)
        assertEquals(500, view.toolMillis)
        assertEquals(1_500, view.activeMillis)
        assertEquals(200, view.outputSpeed)
    }
}
