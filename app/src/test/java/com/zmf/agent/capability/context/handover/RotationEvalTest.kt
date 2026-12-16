package com.zmf.agent.capability.context.handover

import com.zmf.agent.core.model.ChatMessage
import com.zmf.agent.core.model.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RotationEvalTest {

    @Test
    fun `score adds five criteria and hits at threshold three`() {
        val result = RotationEval.judge(
            RotationInput(
                windowTokens = 100_000,
                roi = 0.2,
                cumulativeShadowedTokens = 250_000,
                repeatErrors = 3
            )
        )
        assertEquals(1 + 1 + 1, result.score)
        assertTrue(result.hit)
        assertFalse(result.muted)
        assertTrue(result.reasons.any { it.contains("压缩收益") })
        assertTrue(result.reasons.any { it.contains("累计遮蔽") })
        assertTrue(result.reasons.any { it.contains("同一错误") })
    }

    @Test
    fun `roi severe and streak get higher points`() {
        val severe = RotationEval.judge(RotationInput(roi = 0.10, lowRoiStreak = 1))
        assertEquals(2, severe.score)
        assertFalse(severe.hit)

        val streak = RotationEval.judge(RotationInput(roiHistory = listOf(0.2, 0.1)))
        assertEquals(3, streak.score)
        assertTrue(streak.hit)
        assertTrue(streak.reasons.any { it.contains("连续 2 次") })
    }

    @Test
    fun `shadow cadence repeat and milestone points match plugin`() {
        assertEquals(2, RotationEval.judge(RotationInput(windowTokens = 1000, cumulativeShadowedTokens = 4000)).score)
        assertEquals(1, RotationEval.judge(RotationInput(windowTokens = 1000, cumulativeShadowedTokens = 2000)).score)
        val cadenceHigh = RotationEval.judge(RotationInput(shadowedHistory = listOf(100, 90, 20)))
        assertEquals(2, cadenceHigh.score)
        val repeatMulti = RotationEval.judge(
            RotationInput(repeatErrors = 3, repeatFiles = 5)
        )
        assertEquals(2, repeatMulti.score)
        val milestone = RotationEval.judge(
            RotationInput(windowTokens = 1000, cumulativeShadowedTokens = 2000, milestone = true)
        )
        assertEquals(3, milestone.score)
        assertTrue(milestone.hit)
    }

    @Test
    fun `user request hits directly and is not muted below soft line`() {
        val result = RotationEval.judge(
            RotationInput(
                windowTokens = 1000,
                used = 100,
                softTokens = 350,
                userRequest = true
            )
        )
        assertEquals(3, result.score)
        assertTrue(result.hit)
        assertFalse(result.muted)
        assertEquals(listOf("用户明确要求清空上下文"), result.reasons)
    }

    @Test
    fun `low water only records and does not prompt`() {
        val result = RotationEval.judge(
            RotationInput(
                windowTokens = 1000,
                used = 200,
                softTokens = 350,
                cumulativeShadowedTokens = 4000,
                roi = 0.2
            )
        )
        assertEquals(3, result.score)
        assertFalse(result.hit)
        assertTrue(result.muted)
        assertTrue(result.reasons.first().contains("水位"))
    }

    @Test
    fun `assessForRequest notifies once per compaction cycle and throttles`() {
        val state = RotationState(shadowedTotal = 2500, roi = 0.1, lowRoiStreak = 1)
        val signals = RotationSignals()
        val first = RotationEval.assessForRequest(
            state,
            used = 800,
            window = 1000,
            softTokens = 350,
            signals = signals,
            now = 1_000_000L,
            compactionCount = 0
        )
        assertNotNull(first.prompt)
        assertTrue(first.state.notified)
        assertTrue(first.state.lastHit)

        val second = RotationEval.assessForRequest(
            first.state,
            used = 800,
            window = 1000,
            softTokens = 350,
            signals = signals,
            now = 1_030_000L,
            compactionCount = 0
        )
        assertNull("同一压缩周期 60 秒内不重评", second.prompt)
        assertEquals(first.state, second.state)
    }

    @Test
    fun `low water skips assessment entirely`() {
        val state = RotationState(shadowedTotal = 9000)
        val decision = RotationEval.assessForRequest(
            state,
            used = 300,
            window = 1000,
            softTokens = 350,
            signals = RotationSignals(),
            now = 5L,
            compactionCount = 2
        )
        assertNull(decision.prompt)
        assertEquals(state, decision.state)
    }

    @Test
    fun `compaction updates shadow and pending then settles roi at next request`() {
        val start = RotationState(
            shadowedTotal = 1000,
            shadowedHistory = listOf(100, 200, 300),
            roiHistory = listOf(0.5),
            notified = true
        )
        val next = RotationEval.updateAfterCompaction(start, shadowedTokens = 400, beforeUsed = 2000)
        assertEquals(1400, next.shadowedTotal)
        assertEquals(listOf(100, 200, 300, 400), next.shadowedHistory)
        assertEquals(2000, next.pendingBefore)
        assertEquals(400, next.pendingShadowed)
        assertEquals(listOf(0.5), next.roiHistory)
        assertFalse(next.notified)

        val settled = RotationEval.settlePending(next, used = 1600)
        assertEquals(0.2, settled.roi ?: -1.0, 1e-9)
        assertEquals(listOf(0.5, 0.2), settled.roiHistory)
        assertEquals(1, settled.lowRoiStreak)
        assertNull(settled.pendingBefore)
        assertEquals(0, settled.pendingRetries)
    }

    @Test
    fun `pending roi retries stale readings and falls back after eight retries`() {
        val pending = RotationState(
            shadowedTotal = 400,
            pendingBefore = 2000,
            pendingShadowed = 400,
            pendingRetries = 8
        )
        val settled = RotationEval.settlePending(pending, used = 1900)
        assertEquals(0.05, settled.roi ?: -1.0, 1e-9)
        assertEquals(listOf(0.05), settled.roiHistory)
        assertEquals(1, settled.lowRoiStreak)
        assertNull(settled.pendingBefore)

        val firstStale = RotationEval.settlePending(pending.copy(pendingRetries = 0), used = 2000)
        assertEquals(1, firstStale.pendingRetries)
        assertEquals(2000, firstStale.pendingBefore)
        assertEquals(emptyList<Double>(), firstStale.roiHistory)
    }

    @Test
    fun `invalid reading drops pending without adding fake roi`() {
        val pending = RotationState(pendingBefore = 2000, pendingShadowed = 400)
        val cleared = RotationEval.settlePending(pending, used = 0)
        assertNull(cleared.pendingBefore)
        assertEquals(emptyList<Double>(), cleared.roiHistory)
        assertNull(cleared.roi)
    }

    @Test
    fun `collectSignals reads real user messages repeats and programmatic filter`() {
        val messages = listOf(
            ChatMessage(role = "user", content = "请清空上下文"),
            ChatMessage(role = "user", content = "里程碑：第一版交付完成"),
            ChatMessage(role = "user", content = "请清空上下文", programmatic = true),
            ChatMessage(role = "tool", content = "错误：文件不存在", toolOk = false),
            ChatMessage(role = "tool", content = "错误：文件不存在", toolOk = false),
            ChatMessage(role = "tool", content = "错误：文件不存在", toolOk = false)
        )
        val calls = (1..5).map {
            ChatMessage(
                role = "assistant",
                toolCalls = listOf(ToolCall("c$it", "read_file", "{\"path\":\"A.kt\"}"))
            )
        }
        val signals = RotationEval.collectSignals(messages + calls)
        assertEquals(3, signals.repeatErrors)
        assertEquals(5, signals.repeatFiles)
        assertEquals(5, signals.repeatCalls)
        assertTrue(signals.milestone)
        assertTrue(signals.userRequest)
    }

    @Test
    fun `same assistant step repeated reads and calls count once per step`() {
        val readCall = ToolCall("c", "read_file", "{\"path\":\"A.kt\"}")
        val sameStep = ChatMessage(
            role = "assistant",
            toolCalls = (1..5).map { readCall.copy(id = "c$it") }
        )
        val single = RotationEval.collectSignals(listOf(sameStep))
        assertEquals(1, single.repeatFiles)
        assertEquals(1, single.repeatCalls)

        val twoSteps = RotationEval.collectSignals(
            listOf(
                sameStep,
                sameStep.copy(toolCalls = (1..5).map { readCall.copy(id = "d$it") })
            )
        )
        assertEquals(2, twoSteps.repeatFiles)
        assertEquals(2, twoSteps.repeatCalls)
    }

    @Test
    fun `long error keys keep both ends and do not merge distinct failures`() {
        val prefix = "失败：无法读取工作区文件 ".repeat(40)
        val suffixA = "A".repeat(300) + "尾部甲"
        val suffixB = "B".repeat(300) + "尾部乙"
        val messages = listOf(
            ChatMessage(role = "tool", content = prefix + suffixA, toolOk = false),
            ChatMessage(role = "tool", content = prefix + suffixB, toolOk = false),
            ChatMessage(role = "tool", content = prefix + suffixA, toolOk = false),
            ChatMessage(role = "tool", content = prefix + suffixA, toolOk = false)
        )
        val signals = RotationEval.collectSignals(messages)
        assertEquals(3, signals.repeatErrors)
    }

    @Test
    fun `rotation state json round trips and bad input falls back`() {
        val state = RotationState(
            shadowedTotal = 1234,
            shadowedHistory = listOf(1, 2),
            roi = 0.4,
            roiHistory = listOf(0.4, 0.3),
            lowRoiStreak = 1,
            pendingBefore = 2000,
            pendingShadowed = 400,
            pendingRetries = 2,
            notified = true,
            lastCheckAt = 99L,
            lastCheckCount = 2,
            lastHit = true,
            lastScore = 4,
            lastThreshold = 3,
            lastReasons = listOf("累计遮蔽 2.0 倍窗口")
        )
        assertEquals(state, RotationState.parse(state.toJson()))
        assertEquals(RotationState(), RotationState.parse(""))
        assertEquals(RotationState(), RotationState.parse("not json"))
    }
}
