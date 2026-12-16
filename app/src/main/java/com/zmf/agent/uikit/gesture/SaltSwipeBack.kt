package com.zmf.agent.uikit.gesture

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer

/*
 * 左滑返回的位移跟随：判定归 uikit/gesture 的仲裁器，位移由抽屉写入、页面层只读。
 *
 * 为什么另开一条通道：抽屉的 progress 表达「面板被拉出多少」，恒在 0..1，且只有允许开抽屉的
 * 页面才写。左滑返回恰恰发生在**不允许开抽屉**的三页（计划 / 预览 / 浏览），那里 progress
 * 恒为 0，页面必须靠另一份位移才能跟手。两者天然互斥：progress > 0 时左滑只关抽屉，
 * progress == 0 时左滑才写本通道，因此不存在两套位移同时推动同一层画面的情形。
 *
 * 位移是**像素**而不是比例：跟着手指 1:1 移动，不做阻尼、不做曲线映射，页面边缘始终贴着指位。
 * 松手后的收口（提交返回或弹回原位）同样是一根弹簧，但归抽屉所有，页面层不持有动画。
 *
 * [SwipeBackTrack.offset] 由抽屉累加、不在每次手势开始时归零：归零会打断「上一页离场时手指
 * 已走的那段位移」，退场中的页面会被瞬间推回屏内。代价是绝对值可能带着上一页的余量，因此
 * 每个跟手层在挂载时记下当时的绝对值作为零点，只呈现「挂载之后的位移差」。
 */
@Stable
class SwipeBackTrack {
    /** 抽屉写入的累计位移（px，左滑为负）。读点放在 graphicsLayer 里，逐帧不触发重组。 */
    internal val offset = mutableFloatStateOf(0f)

    /**
     * 退场的**触发源**记录：最近一次退场是否由左滑手势完成。
     *
     * 退场方向只能按「谁触发的」选，不能按页面状态猜：手势越过阈值松手 → 与手指同向（向左滑出）；
     * 按钮与返回键 → 保持原方向（反向滑出，读起来才像「退回上一层」）。目前唯一写入方是抽屉：
     * 提交返回时置 true（fireLeftSwipe），下一次按下时清 false（onDown），因此「一次手势只置一次位」。
     *
     * 普通字段而不是 State：它只在页面可见性变化的那次重组里被读一次，不参与逐帧重组，
     * 与 [offset] 的 graphicsLayer 读点互不影响。
     */
    internal var exitedByGesture = false
}

/** 由抽屉在内容子树外层提供；不在抽屉形态里（横屏常驻、整屏换页）时为 null，跟手自动降级。 */
internal val LocalSwipeBack = staticCompositionLocalOf<SwipeBackTrack?> { null }

/**
 * 让本层页面跟随左滑返回的手指移动。
 *
 * 只做位移，不做判定：何时开始跟、松手提交还是弹回、落到哪一页，全部由
 * `SaltDrawer` 的仲裁与弹簧决定。退场方向也不由本层决定：页面层按
 * [SwipeBackTrack.exitedByGesture] 选方向——手势完成才同向（向左）续完，按钮与返回键保持原方向。
 * 这一位在手势提交的那一刻就已写好，与跟手位移同帧生效，不会出现「松手后先弹回原位再退场」。
 *
 * [enabled] 为该层确实是「当前页」时才为真：下层页面（例如浏览器盖住预览页）不跟手，
 * 否则它会在上层离场时一并位移。
 */
@Composable
fun SaltSwipeBack(enabled: Boolean = true, content: @Composable () -> Unit) {
    val track = LocalSwipeBack.current
    if (track == null || !enabled) {
        content()
        return
    }
    // 挂载时刻的绝对值即本页零点，见文件头
    val base = remember { track.offset.floatValue }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer { translationX = track.offset.floatValue - base }
    ) {
        content()
    }
}
