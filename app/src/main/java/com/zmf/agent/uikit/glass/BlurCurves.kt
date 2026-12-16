package com.zmf.agent.uikit.glass

/**
 * 玻璃带纵向不透明度曲线的纯函数。
 *
 * 第三十六批从椒盐音乐 81 帧连续过程扒出的机制（`第三十六批\玻璃连续帧\规格v2.md`）：
 * 带内由**模糊内容自下而上渐隐**构成，不采用「整片固定不透明度的模糊」——
 *
 *     α(y) = bottomAlpha · clamp((y/H − rampStart) / (1 − rampStart), 0, 1)
 *
 * 实测（歌曲页，H＝带高 156dp）：y=54.3dp 处 α→0，带底 α=0.95；同一 y 上设置页（H＝109dp）
 * 读数偏高，说明端点随带高走而不是屏幕绝对口径。σ 恒定 16px@3.0x（≈5.3dp），与 y 无关。
 * 带内没有白/黑洗色（空处逐位等于页面底色），也没有画出来的分界线——带底那道边是
 * 「模糊内容被 1 行硬切」的结果。
 *
 * 只依赖 `kotlin.math`，可在 `:app:test` 直接测。
 */
object BlurCurves {

    /**
     * 不透明度渐变停靠点：返回 (fraction, alpha) 列表，fraction 相对**带高**。
     *
     * 前两点为 0（带顶到 [rampStart] 之间完全透明，状态栏区因此是一块干净底色），
     * 之后线性升到带底的 [bottomAlpha]；曲线止于带底缘，不向带外延伸。
     */
    fun alphaStops(rampStart: Float, bottomAlpha: Float): List<Pair<Float, Float>> {
        val start = rampStart.coerceIn(0f, 1f)
        val bottom = bottomAlpha.coerceIn(0f, 1f)
        return listOf(
            0f to 0f,
            start to 0f,
            1f to bottom
        )
    }

    /** 任意位置的不透明度（与 [alphaStops] 同一函数，供测试与调试读数用）。 */
    fun alphaAt(fraction: Float, rampStart: Float, bottomAlpha: Float): Float {
        val start = rampStart.coerceIn(0f, 1f)
        val bottom = bottomAlpha.coerceIn(0f, 1f)
        if (fraction <= start) return 0f
        val t = ((fraction - start) / (1f - start)).coerceIn(0f, 1f)
        return bottom * t
    }
}
