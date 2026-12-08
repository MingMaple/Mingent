package com.zmf.agent.capability.context.bands

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 闸门判定：档位 + 计数 + 已提示键 → 动作。
 *
 * 重点守三条边界，它们都会造成「悄悄不提示」或「一轮压两次」：
 * 1. 同档只提示一次，换档要重新提示；
 * 2. 计数到 6 后不压缩，并把 `atLimit` 交回执行方（文案不再出在本类）；
 * 3. 计数只随成功压缩增加，换窗口导致档位跳变时不动一分。
 */
class ContextGatePlanTest {

    private val bands = ContextBands.DEFAULT

    @Test
    fun `soft line prompts once and remembers the tier`() {
        val first = bands.plan(ContextTier.SOFT, compactionCount = 0, notifiedTier = "")
        assertNotNull(first.notice)
        assertEquals(TIER_SOFT, first.notifiedTier)
        assertFalse(first.compact)

        val again = bands.plan(ContextTier.SOFT, compactionCount = 0, notifiedTier = TIER_SOFT)
        assertNull("同档第二次不得重复提示", again.notice)
    }

    @Test
    fun `advise line prompts once and upgrades from soft`() {
        val upgraded = bands.plan(ContextTier.ADVISE, 0, TIER_SOFT)
        assertNotNull("换档要重新提示", upgraded.notice)
        assertEquals(TIER_ADVISE, upgraded.notifiedTier)

        val again = bands.plan(ContextTier.ADVISE, 0, TIER_ADVISE)
        assertNull(again.notice)
    }

    /** 强制线由闸门自己压，不再向助手讨价：有可压内容时只返回 compress。 */
    @Test
    fun `hard line compacts instead of prompting`() {
        val plan = bands.plan(ContextTier.HARD, 0, "")
        assertTrue(plan.compact)
        assertNull(plan.notice)
        assertEquals("压缩成功后去重键清空", "", plan.notifiedTier)
        assertFalse(plan.atLimit)
    }

    /** 计数 4、5 只关助手入口，闸门仍可压：4 是「助手别再主动压」，不是「谁都别压」。 */
    @Test
    fun `gate still compacts between assistant limit and hard limit`() {
        assertFalse(ContextBands.assistantEntryOpen(4))
        assertTrue(bands.plan(ContextTier.HARD, 4, "").compact)
        assertTrue(bands.plan(ContextTier.HARD, 5, "").compact)
    }

    /**
     * 计数到 6：不再压缩，并把「到上限」这件事交回执行方。
     *
     * 文案不在本类：`ContextState` 要按「到上限」说「请用户发 /clear」并负责去重，
     * 本类只回 `atLimit` 与去重键，避免两处各留一句真相。
     */
    @Test
    fun `limit stops compaction and hands the prompt to the gate owner`() {
        assertFalse(ContextBands.compactionAllowed(6))
        val first = bands.plan(ContextTier.HARD, 6, "")
        assertFalse("到上限不得再压", first.compact)
        assertTrue(first.atLimit)
        assertNull("文案由执行方给，本类不再持有", first.notice)
        assertEquals(TIER_HARD, first.notifiedTier)

        val again = bands.plan(ContextTier.HARD, 6, TIER_HARD)
        assertNull(again.notice)
        assertTrue(again.atLimit)
    }

    /** 到上限后水位掉下强制线：什么都不做（既不压也不提示），不要每秒提醒一次。 */
    @Test
    fun `limit stays silent below the hard line`() {
        val plan = bands.plan(ContextTier.ADVISE, 6, TIER_HARD)
        assertNull(plan.notice)
        assertFalse(plan.compact)
        assertFalse(plan.atLimit)
        assertEquals("低档不应改动去重键", TIER_HARD, plan.notifiedTier)
    }

    /** 没有可压内容（分界未前移）时不压，也不劝助手压。 */
    @Test
    fun `nothing to compact means no compaction and no prompt`() {
        val hard = bands.plan(ContextTier.HARD, 0, "", canCompact = false)
        assertFalse(hard.compact)
        assertNull(hard.notice)

        val soft = bands.plan(ContextTier.SOFT, 0, "", canCompact = false)
        assertNull(soft.notice)
    }

    @Test
    fun `low water does nothing`() {
        val plan = bands.plan(ContextTier.NONE, 0, "")
        assertNull(plan.notice)
        assertFalse(plan.compact)
        assertFalse(plan.atLimit)
        assertEquals("", plan.notifiedTier)
    }

    /** 提示正文是常量：同档反复算出的字节必须一致，否则注入那一步的尾部会逐轮漂移。 */
    @Test
    fun `tier texts are byte stable`() {
        val a = bands.plan(ContextTier.SOFT, 0, "").notice
        val b = bands.plan(ContextTier.SOFT, 0, "").notice
        assertEquals(a, b)
        // 到上限没有文案：两个档位都不产出正文，尾部因此不会因为「等清空」而多一段
        assertNull(bands.plan(ContextTier.HARD, 6, "").notice)
        assertNull(bands.plan(ContextTier.HARD, 6, TIER_HARD).notice)
    }

    /**
     * 换模型（窗口变小）导致档位跳变时，压缩计数不动。
     *
     * 这里按闸门真实的调用序列走一遍：计数只由「成功压缩」推进，档位怎么跳都不参与。
     */
    @Test
    fun `window change never resets the compaction count`() {
        var count = 0
        // 大窗口：水位低，一次都没压
        assertEquals(ContextTier.NONE, bands.tierOf(100_000, 1_000_000))
        // 换成小窗口：同一份请求估算变成强制线，压一次
        assertEquals(ContextTier.HARD, bands.tierOf(100_000, 128_000))
        if (bands.plan(ContextTier.HARD, count, "").compact) count++
        assertEquals(1, count)
        // 再换回大窗口：档位掉到 NONE，计数必须保持
        assertEquals(ContextTier.NONE, bands.tierOf(100_000, 1_000_000))
        assertEquals(1, count)
        // 再换回小窗口：接着往后数，不从 0 重来
        if (bands.plan(ContextTier.HARD, count, "").compact) count++
        assertEquals(2, count)
    }

}
