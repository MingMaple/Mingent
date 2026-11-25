package com.zmf.agent.capability.context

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
            val threshold = (window * policy.triggerRatio).toInt()
            assertTrue("窗口 " + window + " 的预算应小于阈值", budget < threshold)
        }
    }

    @Test
    fun `absolute retain above threshold falls back to eighty percent`() {
        val window = 131_072
        val threshold = (window * ContextPolicy.DEFAULT_TRIGGER_RATIO).toInt()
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
}
