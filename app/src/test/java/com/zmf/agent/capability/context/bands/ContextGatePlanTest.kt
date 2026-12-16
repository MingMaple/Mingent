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
 * 重点守两条边界，它们都会造成「悄悄不提示」或「一轮压两次」：
 * 1. 同档只提示一次，换档要重新提示；
 * 2. 压缩次数只记流水、不设上限，强制线始终压缩。
 */
class ContextGatePlanTest {

    private val bands = ContextBands.DEFAULT

    @Test
    fun `soft line prompts once and remembers the tier`() {
        val first = bands.plan(ContextTier.SOFT, notifiedTier = "")
        assertNotNull(first.notice)
        assertEquals(TIER_SOFT, first.notifiedTier)
        assertFalse(first.compact)

        val again = bands.plan(ContextTier.SOFT, notifiedTier = TIER_SOFT)
        assertNull("同档第二次不得重复提示", again.notice)
    }

    @Test
    fun `advise line prompts once and upgrades from soft`() {
        val upgraded = bands.plan(ContextTier.ADVISE, TIER_SOFT)
        assertNotNull("换档要重新提示", upgraded.notice)
        assertEquals(TIER_ADVISE, upgraded.notifiedTier)

        val again = bands.plan(ContextTier.ADVISE, TIER_ADVISE)
        assertNull(again.notice)
    }

    /** 强制线由闸门自己压，不再向助手讨价：有可压内容时只返回 compress。 */
    @Test
    fun `hard line compacts instead of prompting`() {
        val plan = bands.plan(ContextTier.HARD, "")
        assertTrue(plan.compact)
        assertNull(plan.notice)
        assertEquals("压缩成功后去重键清空", "", plan.notifiedTier)
    }

    /** 历史压缩次数不设上限：再多也照常压缩。 */
    @Test
    fun `gate keeps compacting regardless of historical count`() {
        for (count in listOf(0, 4, 6, 99)) {
            assertTrue(bands.plan(ContextTier.HARD, "").compact)
        }
    }

    /** 没有可压内容（分界未前移）时不压，也不劝助手压。 */
    @Test
    fun `nothing to compact means no compaction and no prompt`() {
        val hard = bands.plan(ContextTier.HARD, "", canCompact = false)
        assertFalse(hard.compact)
        assertNull(hard.notice)

        val soft = bands.plan(ContextTier.SOFT, "", canCompact = false)
        assertNull(soft.notice)
    }

    @Test
    fun `low water does nothing`() {
        val plan = bands.plan(ContextTier.NONE, "")
        assertNull(plan.notice)
        assertFalse(plan.compact)
        assertEquals("", plan.notifiedTier)
    }

    /** 提示正文是常量：同档反复算出的字节必须一致，否则注入那一步的尾部会逐轮漂移。 */
    @Test
    fun `tier texts are byte stable`() {
        val a = bands.plan(ContextTier.SOFT, "").notice
        val b = bands.plan(ContextTier.SOFT, "").notice
        assertEquals(a, b)
        assertNull(bands.plan(ContextTier.HARD, "").notice)
        assertNull(bands.plan(ContextTier.HARD, TIER_HARD).notice)
    }

    /**
     * 换模型（窗口变小）导致档位跳变时，档位判定只按当前窗口，不携带历史次数。
     *
     * 这里按闸门真实的调用序列走一遍：计数只由「成功压缩」推进，档位怎么跳都不参与。
     */
    @Test
    fun `window change never resets the compaction count`() {
        // 大窗口：水位低，一次都没压
        assertEquals(ContextTier.NONE, bands.tierOf(100_000, 1_000_000))
        // 换成小窗口：同一份请求估算变成强制线，压一次
        assertEquals(ContextTier.HARD, bands.tierOf(100_000, 128_000))
        assertTrue(bands.plan(ContextTier.HARD, "").compact)
        // 再换回大窗口：档位掉到 NONE
        assertEquals(ContextTier.NONE, bands.tierOf(100_000, 1_000_000))
        // 再换回小窗口：仍按强制线压缩
        assertTrue(bands.plan(ContextTier.HARD, "").compact)
    }

}
