package com.zmf.agent.capability.context.bands

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 三线判定的边界值：0.349／0.35／0.499／0.50／0.649／0.65 各自落在哪一档。
 *
 * 分档是闸门、提示注入与计数上限的共同入口，边界差 1‰ 就会让「该提示」变成「该压缩」，
 * 因此每个阈值两侧都断言一次，不写「区间大致正确」这种测法。
 */
class ContextBandsTest {

    private val bands = ContextBands.DEFAULT

    @Test
    fun `soft line starts exactly at 0_35`() {
        assertEquals(ContextTier.NONE, bands.tierOf(0.349f))
        assertEquals(ContextTier.SOFT, bands.tierOf(0.35f))
    }

    @Test
    fun `advise line starts exactly at 0_50`() {
        assertEquals(ContextTier.SOFT, bands.tierOf(0.499f))
        assertEquals(ContextTier.ADVISE, bands.tierOf(0.50f))
    }

    @Test
    fun `hard line starts exactly at 0_65`() {
        assertEquals(ContextTier.ADVISE, bands.tierOf(0.649f))
        assertEquals(ContextTier.HARD, bands.tierOf(0.65f))
    }

    /** 不在允许范围与未知水位一律归低档：判不出来时什么都不做，比按强制线误压一次安全。 */
    @Test
    fun `unknown or illegal ratio falls back to none`() {
        assertEquals(ContextTier.NONE, bands.tierOf(0f))
        assertEquals(ContextTier.NONE, bands.tierOf(-0.1f))
        assertEquals(ContextTier.NONE, bands.tierOf(Float.NaN))
        assertEquals(ContextTier.HARD, bands.tierOf(1.5f))
    }

    /** 原始 token 与窗口的重载必须与比例重载同结论（1,000,000 窗口便于对齐百分比）。 */
    @Test
    fun `token overload agrees with ratio overload`() {
        val window = 1_000_000
        assertEquals(ContextTier.NONE, bands.tierOf(349_000, window))
        assertEquals(ContextTier.SOFT, bands.tierOf(350_000, window))
        assertEquals(ContextTier.ADVISE, bands.tierOf(500_000, window))
        assertEquals(ContextTier.HARD, bands.tierOf(650_000, window))
        // 窗口未知（≤ 0）与估算为 0 时都不判
        assertEquals(ContextTier.NONE, bands.tierOf(650_000, 0))
        assertEquals(ContextTier.NONE, bands.tierOf(0, window))
    }

    @Test
    fun `only the hard line forces compaction and only soft and advise prompt`() {
        assertFalse(bands.forcesCompaction(ContextTier.NONE))
        assertFalse(bands.forcesCompaction(ContextTier.SOFT))
        assertFalse(bands.forcesCompaction(ContextTier.ADVISE))
        assertTrue(bands.forcesCompaction(ContextTier.HARD))

        assertFalse(bands.prompts(ContextTier.NONE))
        assertTrue(bands.prompts(ContextTier.SOFT))
        assertTrue(bands.prompts(ContextTier.ADVISE))
        assertFalse(bands.prompts(ContextTier.HARD))
    }

    /** 计数边界：4 次关助手入口、6 次不再压缩。 */
    @Test
    fun `assistant entry closes at four compactions`() {
        assertTrue(ContextBands.assistantEntryOpen(0))
        assertTrue(ContextBands.assistantEntryOpen(3))
        assertFalse(ContextBands.assistantEntryOpen(4))
        assertFalse(ContextBands.assistantEntryOpen(6))
    }

    @Test
    fun `compaction stops at six`() {
        assertTrue(ContextBands.compactionAllowed(4))
        assertTrue(ContextBands.compactionAllowed(5))
        assertFalse(ContextBands.compactionAllowed(6))
        assertFalse(ContextBands.compactionAllowed(9))
    }

    /** 两档上限是有序的：助手入口先关，总上限后到；否则「4 关入口」这条判据永远走不到。 */
    @Test
    fun `assistant limit comes before the hard limit`() {
        assertTrue(ContextBands.MAX_ASSISTANT_COMPACTIONS < ContextBands.MAX_COMPACTIONS)
    }
}
