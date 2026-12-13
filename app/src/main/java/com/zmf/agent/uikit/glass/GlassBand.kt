package com.zmf.agent.uikit.glass

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 玻璃带的外观配置。页面接入时只改这里，不动机制代码。
 *
 * 三个量全部来自椒盐音乐真机连续帧实测（`第三十六批\玻璃连续帧\规格v2.md`），
 * 不含任何洗色/高光参数：椒盐带内空处逐位等于页面底色，洗色层不存在。
 */
@Immutable
data class GlassBandConfig(
    /**
     * 带内模糊半径（dp）。实测椒盐 σ＝16px@3.0x（5.33dp），深浅两色、全带高恒定。
     *
     * 注意 `BlurEffect` 收的是 **Skia 的 blur radius，不是 σ**：
     * `σ = 0.577·radius + 0.5`（与 BlurMaskFilter 同一换算）。要让 σ＝16px 需 radius≈26.9px＝9.0dp；
     * 547 曾按 σ 直接传 5.5dp（16.5px），真机实测 σ 只有 10px，正是这条换算被漏掉。
     *
     * 等于 0 表示关掉玻璃（降级为「带区不画内容」，没有模糊也没有洗色）。
     */
    val blurRadius: Dp = 9.dp,
    /** 带底处被模糊内容的不透明度。实测 0.95（切口处外推 0.95±0.05，没爬到 1.0）。 */
    val bottomAlpha: Float = 0.95f,
    /** α 开始大于 0 的位置（占带高比例）。实测 54.3dp / 156dp ≈ 0.35。 */
    val rampStart: Float = 0.35f
)

/**
 * 顶部内容内距：带高（含状态栏留白）。内容据此留出上内距，滚过之后即可从带下穿过。
 *
 * 由 [GlassScaffold] 下发；未包裹该骨架的页面取默认 0，行为与改动前一致。
 */
val LocalGlassContentTopInset = staticCompositionLocalOf { 0.dp }

/**
 * 页面内容层：由 [GlassScaffold] 录制，供玻璃面（顶部带、标签条叠层）重放模糊副本。
 *
 * [originInRoot] 是内容层原点在窗口里的位置（像素）：叠层据此换算出自己相对内容层的顶边，
 * 模糊副本因此与页面内容逐像素对齐，而不是各自从 0 开始。
 */
@Stable
internal class GlassSurface internal constructor(
    /** 整页像素层：每个可用帧由骨架 `record` 一次，可被多处 `drawLayer` 重放。 */
    val layer: GraphicsLayer,
    /** 本页玻璃参数：叠层据此用**同一组** σ 与 α 渐变，不另立一套。 */
    val config: GlassBandConfig
) {
    /** 内容层原点在窗口中的位置（px），由骨架在布局阶段回写。 */
    var originInRoot: Offset by mutableStateOf(Offset.Zero)
}

/** 当前页面的内容层；不在 [GlassScaffold] 内时为 null，玻璃叠层据此自动降级为「不画」。 */
internal val LocalGlassSurface = staticCompositionLocalOf<GlassSurface?> { null }
