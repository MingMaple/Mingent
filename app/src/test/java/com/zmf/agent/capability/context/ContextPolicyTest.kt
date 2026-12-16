package com.zmf.agent.capability.context

import com.zmf.agent.core.model.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 逐字保留预算的纯逻辑测试：预算随窗口变化，且恒小于触发阈值。
 *
 * 只调用 [ContextStore] 的纯计算函数，不读写 prefs，因此不依赖 Android Context。
 */
class ContextPolicyTest {

    private val policy = ContextPolicy()

    @Test
    fun `retain budget differs with window`() {
        val small = ContextStore.retainBudgetTokens(policy, 131_072)
        val large = ContextStore.retainBudgetTokens(policy, 1_048_576)
        // 131,072 × 0.16 与 1,048,576 × 0.16
        assertEquals(20_971, small)
        assertEquals(167_772, large)
        assertNotEquals(small, large)
    }

    @Test
    fun `retain budget stays below trigger threshold`() {
        for (window in listOf(131_072, 1_048_576)) {
            val budget = ContextStore.retainBudgetTokens(policy, window)
            val threshold = ContextStore.thresholdTokens(policy, window)
            assertTrue("窗口 " + window + " 的预算应小于阈值", budget < threshold)
        }
    }

    @Test
    fun `absolute retain above threshold falls back to eighty percent`() {
        val window = 131_072
        val threshold = ContextStore.thresholdTokens(policy, window)
        val budget = ContextStore.retainBudgetTokens(policy.copy(retainTokens = 100_000), window)
        assertEquals((threshold * 0.8f).toInt(), budget)
        assertTrue(budget < threshold)
    }

    @Test
    fun `clamped flag follows per window threshold`() {
        val absolute = policy.copy(retainTokens = 100_000)
        // 同一绝对预算：小窗口越界，大窗口不越界
        assertTrue(ContextStore.retainClamped(absolute, 131_072))
        assertFalse(ContextStore.retainClamped(absolute, 1_048_576))
    }

    /** 手动压缩在远低于自动阈值时也要有可压区间：只保留最后一轮。 */
    @Test
    fun `manual compaction keeps only the last round`() {
        val history = listOf(
            ChatMessage(role = "user", content = "第一问"),
            ChatMessage(role = "assistant", content = "第一答"),
            ChatMessage(role = "user", content = "第二问"),
            ChatMessage(role = "assistant", content = "第二答"),
            ChatMessage(role = "user", content = "第三问"),
            ChatMessage(role = "assistant", content = "第三答")
        )
        assertEquals(4, ContextCompactor.manualStart(history))
        assertEquals(0, ContextCompactor.manualStart(history.take(2)))
    }
}
