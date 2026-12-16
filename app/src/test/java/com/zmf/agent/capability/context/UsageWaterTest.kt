package com.zmf.agent.capability.context

import org.junit.Assert.assertEquals
import org.junit.Test

class UsageWaterTest {

    @Test
    fun `valid anchor uses actual prompt tokens plus estimated delta`() {
        assertEquals(
            1200,
            UsageWater.resolve(
                estimated = 1000,
                promptTokens = 1100,
                anchorIndex = 3,
                sessionRoute = "deepseek|deepseek-flash",
                currentRoute = "deepseek|deepseek-flash",
                totalMessages = 5,
                deltaTokens = 100
            )
        )
    }

    @Test
    fun `missing or stale anchor falls back to estimate`() {
        val base = UsageWater.resolve(
            estimated = 1000,
            promptTokens = 1100,
            anchorIndex = 3,
            sessionRoute = "deepseek|deepseek-flash",
            currentRoute = "deepseek|deepseek-flash",
            totalMessages = 5,
            deltaTokens = 100
        )
        assertEquals(1200, base)
        assertEquals(1000, UsageWater.resolve(1000, 0, 3, "a|b", "a|b", 5, 100))
        assertEquals(1000, UsageWater.resolve(1000, 1100, -1, "a|b", "a|b", 5, 100))
        assertEquals(1000, UsageWater.resolve(1000, 1100, 5, "a|b", "a|b", 5, 100))
        assertEquals(1000, UsageWater.resolve(1000, 1100, 3, "a|b", "a|c", 5, 100))
        assertEquals(1000, UsageWater.resolve(1000, 1100, 3, "", "a|b", 5, 100))
    }

    @Test
    fun `negative delta is clamped`() {
        assertEquals(
            1100,
            UsageWater.resolve(1000, 1100, 3, "a|b", "a|b", 5, -50)
        )
    }
}
