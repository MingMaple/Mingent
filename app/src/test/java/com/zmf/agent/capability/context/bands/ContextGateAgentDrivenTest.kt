package com.zmf.agent.capability.context.bands

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「由模型自主压缩」下的闸门：机械式整体不介入，但水位提示必须保留。
 *
 * 为什么提示不能一起停掉：自动式靠模型自己判断时机，水位是它唯一的依据；
 * 若连提示都停，模型只会在服务端报超限之后才知道要压，兜底就从「保险」变成了「常态」。
 */
class ContextGateAgentDrivenTest {

    private val bands = ContextBands.DEFAULT

    @Test
    fun `hard line does not compact in auto mode`() {
        val plan = bands.plan(
            tier = ContextTier.HARD,
            compactionCount = 0,
            notifiedTier = "",
            canCompact = true,
            agentDriven = true
        )
        assertFalse("自动式下强制线也不由闸门压缩", plan.compact)
        assertFalse(plan.atLimit)
        assertNotNull("但必须提示模型自己压", plan.notice)
        assertEquals(TIER_HARD, plan.notifiedTier)
        assertTrue("文案不能说闸门会压", plan.notice!!.contains("不会自动压缩"))
    }

    @Test
    fun `hard line still compacts in mechanical mode`() {
        // 回归：不传 agentDriven 时行为与今天完全一致
        val plan = bands.plan(ContextTier.HARD, compactionCount = 0, notifiedTier = "", canCompact = true)
        assertTrue(plan.compact)
        assertNull(plan.notice)
    }

    @Test
    fun `soft and advise still prompt once in auto mode`() {
        val soft = bands.plan(ContextTier.SOFT, 0, "", agentDriven = true)
        assertNotNull(soft.notice)
        assertEquals(tierText(ContextTier.SOFT), soft.notice)
        assertFalse(soft.compact)

        val softAgain = bands.plan(ContextTier.SOFT, 0, TIER_SOFT, agentDriven = true)
        assertNull("同档仍只提示一次", softAgain.notice)

        val advise = bands.plan(ContextTier.ADVISE, 0, TIER_SOFT, agentDriven = true)
        assertNotNull(advise.notice)
        assertEquals(TIER_ADVISE, advise.notifiedTier)
    }

    @Test
    fun `hard tier still reports limit in auto mode`() {
        // 到 6 次上限：自动式同样只提示、不再压，文案由执行方给
        val plan = bands.plan(
            tier = ContextTier.HARD,
            compactionCount = ContextBands.MAX_COMPACTIONS,
            notifiedTier = "",
            agentDriven = true
        )
        assertTrue(plan.atLimit)
        assertFalse(plan.compact)
    }

    @Test
    fun `tier text differs only on hard line`() {
        assertEquals(
            tierText(ContextTier.SOFT),
            tierText(ContextTier.SOFT, agentDriven = true)
        )
        assertEquals(
            tierText(ContextTier.ADVISE),
            tierText(ContextTier.ADVISE, agentDriven = true)
        )
        assertTrue(tierText(ContextTier.HARD) != tierText(ContextTier.HARD, agentDriven = true))
        assertNull(tierText(ContextTier.NONE, agentDriven = true))
    }
}
