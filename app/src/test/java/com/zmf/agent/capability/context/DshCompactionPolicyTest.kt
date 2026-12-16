package com.zmf.agent.capability.context

import com.zmf.agent.core.model.ChatMessage
import com.zmf.agent.core.model.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 普通压缩对齐 DSH 0.3.0-rc.1 的阈值、余量、模型策略与选段口径。 */
class DshCompactionPolicyTest {

    private val policy = ContextPolicy()

    @Test
    fun `threshold uses window ratio and headroom minimum`() {
        assertEquals(838_860, ContextStore.thresholdTokens(policy, 1_048_576))
        assertEquals(134_464, ContextStore.thresholdTokens(policy, 200_000))
    }

    @Test
    fun `threshold subtracts output reserve and headroom`() {
        val value = ContextStore.thresholdTokens(
            windowTokens = 1_000_000,
            outputReserveTokens = 200_000,
            headroomTokens = 65_536,
            triggerRatio = 0.8f
        )
        assertEquals(734_464, value)
        assertEquals(
            0,
            ContextStore.thresholdTokens(
                windowTokens = 50_000,
                outputReserveTokens = 0,
                headroomTokens = 65_536,
                triggerRatio = 0.8f
            )
        )
    }

    @Test
    fun `model policy overrides route values`() {
        val p = policy.copy(
            modelPolicies = listOf(
                ModelCompactionPolicy(
                    provider = "p",
                    model = "m",
                    triggerRatio = 0.7f,
                    headroomTokens = 0,
                    outputReserveTokens = 1_000,
                    retainRatio = 0.5f,
                    auto = false
                )
            )
        )
        val effective = ContextStore.resolveEffective(p, "p", "m")
        assertFalse(effective.auto)
        assertEquals(0.7f, effective.triggerRatio, 0f)
        assertEquals(1_000, effective.outputReserveTokens)
        assertEquals(700_000, ContextStore.thresholdTokens(p, 1_000_000, "p", "m"))
        assertEquals(0.8f, ContextStore.resolveEffective(p, "other", "m").triggerRatio, 0f)
    }

    @Test
    fun `model switch measures history against target window`() {
        val estimate = 200_000
        assertFalse(estimate >= ContextStore.thresholdTokens(policy, 1_048_576))
        assertTrue(estimate >= ContextStore.thresholdTokens(policy, 200_000))
    }

    @Test
    fun `retain budget subtracts output reserve`() {
        val p = policy.copy(retainRatio = 0.16f, triggerRatio = 0.8f)
        assertEquals(144_000, ContextStore.retainBudgetTokens(p, 1_000_000, 100_000))
    }

    @Test
    fun `force keep follows plugin formula`() {
        assertEquals(
            45_000,
            ContextCompactor.forceKeepTokens(
                usedTokens = 100_000,
                shadowTarget = 0.55f,
                keepMinMessages = 20,
                minKeepTokens = 8_000,
                lastMinMessagesTokens = 30_000
            )
        )
        assertEquals(
            6_000,
            ContextCompactor.forceKeepTokens(
                usedTokens = 10_000,
                shadowTarget = 0.55f,
                keepMinMessages = 20,
                minKeepTokens = 8_000,
                lastMinMessagesTokens = 1_000
            )
        )
    }

    @Test
    fun `full compact ends before current tool step`() {
        val history = listOf(
            ChatMessage(role = "user", content = "u1"),
            ChatMessage(role = "assistant", content = "a1"),
            ChatMessage(role = "user", content = "u2"),
            ChatMessage(role = "assistant", content = "", toolCalls = listOf(ToolCall("c1", "terminal", "{}")))
        )
        assertEquals(3, ContextCompactor.fullCompactEnd(history))
        assertEquals(-1, ContextCompactor.fullCompactEnd(history.take(2)))
    }

    @Test
    fun `summary boundary accepts assistant tool step but not plain assistant`() {
        val call = ChatMessage(role = "assistant", content = "", toolCalls = listOf(ToolCall("c1", "terminal", "{}")))
        val plain = ChatMessage(role = "assistant", content = "a")
        val history = listOf(
            ChatMessage(role = "user", content = "u1"),
            call,
            ChatMessage(role = "user", content = "u2"),
            plain
        )
        assertEquals(1, validSummaryUpTo(history, 1))
        assertEquals(0, validSummaryUpTo(history, 3))
    }

    @Test
    fun `force tail start keeps whole rounds`() {
        val history = listOf(
            ChatMessage(role = "user", content = "u1"),
            ChatMessage(role = "assistant", content = "a1"),
            ChatMessage(role = "user", content = "u2"),
            ChatMessage(role = "assistant", content = "a2")
        )
        val start = ContextCompactor.forceTailStart(history, 1)
        assertEquals(2, start)
        assertEquals("user", history[start].role)
        assertEquals(0, ContextCompactor.forceTailStart(history, 0))
    }

    @Test
    fun `fullCompact and model policy defaults are aligned`() {
        assertTrue(ContextPolicy().fullCompact)
        assertEquals(65_536, ContextPolicy().headroomTokens)
        assertEquals(0.8f, ContextPolicy().triggerRatio, 0f)
        assertEquals(8, ContextPolicy().fallbackKeepRounds)
    }

    @Test
    fun `model switch gate requires compaction or rejects target request`() {
        val same = ModelSwitchGate.decide(
            previousRoute = "p|a",
            targetRoute = "p|a",
            auto = true,
            windowTokens = 1_000_000,
            stableTokens = 10_000,
            totalTokens = 500_000,
            thresholdTokens = 800_000,
            canCompact = true
        )
        assertFalse(same.needsCompaction)
        assertTrue(same.allowed)

        val compact = ModelSwitchGate.decide(
            previousRoute = "p|a",
            targetRoute = "p|b",
            auto = true,
            windowTokens = 200_000,
            stableTokens = 10_000,
            totalTokens = 150_000,
            thresholdTokens = 134_464,
            canCompact = true
        )
        assertTrue(compact.needsCompaction)
        assertTrue(compact.allowed)

        val blocked = ModelSwitchGate.decide(
            previousRoute = "p|a",
            targetRoute = "p|b",
            auto = true,
            windowTokens = 200_000,
            stableTokens = 10_000,
            totalTokens = 150_000,
            thresholdTokens = 134_464,
            canCompact = false
        )
        assertFalse(blocked.allowed)
        assertTrue(blocked.rejectMessage.contains("MODEL_SWITCH_COMPACTION_FAILED"))

        val tooSmall = ModelSwitchGate.decide(
            previousRoute = "p|a",
            targetRoute = "p|b",
            auto = true,
            windowTokens = 10_000,
            stableTokens = 10_000,
            totalTokens = 10_000,
            thresholdTokens = 0,
            canCompact = true
        )
        assertFalse(tooSmall.allowed)
    }
}
