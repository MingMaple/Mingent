package com.zmf.agent.uikit.glass

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 玻璃带纵向不透明度曲线的纯函数测试。
 *
 * 现行口径（第三十六批，按椒盐音乐 81 帧连续过程实测）：
 *  - α 从带顶 0（实测 54.3dp 处为 0）线性升到带底 0.95；
 *  - 空处逐位等于页面底色 ⇒ 没有洗色层，这条曲线是带内唯一的外观量。
 */
class BlurCurvesTest {

    @Test
    fun alphaStops_zeroUntilRampStart() {
        val stops = BlurCurves.alphaStops(rampStart = 0.35f, bottomAlpha = 0.95f)
        assertEquals(0f, stops.first().second, 1e-6f)
        assertEquals(0f, stops.first { it.first == 0.35f }.second, 1e-6f)
    }

    @Test
    fun alphaStops_reachesBottomAlphaAtBandBottom() {
        val stops = BlurCurves.alphaStops(rampStart = 0.35f, bottomAlpha = 0.95f)
        assertEquals(1f, stops.last().first, 1e-6f)
        assertEquals(0.95f, stops.last().second, 1e-6f)
    }

    @Test
    fun alphaStops_monotonicNonDecreasing() {
        val stops = BlurCurves.alphaStops(rampStart = 0.35f, bottomAlpha = 0.95f)
        for (i in 1 until stops.size) {
            assertTrue("alpha 应单调不减", stops[i].second >= stops[i - 1].second)
            assertTrue("fraction 应严格递增", stops[i].first > stops[i - 1].first)
        }
    }

    @Test
    fun alphaAt_matchesRampShape() {
        // 带顶一半处（0.675 = 0.35 与 1 的中点）应为带底值的一半
        assertEquals(0f, BlurCurves.alphaAt(0.20f, 0.35f, 0.95f), 1e-6f)
        assertEquals(0.475f, BlurCurves.alphaAt(0.675f, 0.35f, 0.95f), 1e-4f)
        assertEquals(0.95f, BlurCurves.alphaAt(1f, 0.35f, 0.95f), 1e-6f)
    }

    @Test
    fun alphaAt_clampedInputs() {
        // 越界输入被夹回 [0,1]
        assertEquals(1f, BlurCurves.alphaStops(2f, 2f).last().second, 1e-6f)
        assertEquals(0f, BlurCurves.alphaStops(-0.5f, -0.5f).last().second, 1e-6f)
        assertEquals(0f, BlurCurves.alphaAt(1.5f, 0f, 0f), 1e-6f)
    }
}
