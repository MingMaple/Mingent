package com.zmf.agent.uikit.components.salt

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import com.moriafly.salt.ui.Switcher
import com.moriafly.salt.ui.UnstableSaltUiApi

/**
 * Salt 开关（端口包装）：批次 1 起内部实现换为 SaltUI 3.1.0 的 [Switcher]，2026-12-10。
 *
 * 历史：曾按 Salt Player 截图采样自绘（46×26dp、圆点↔竖条、弹簧位移），几何与 SaltUI
 * Switcher 同源（46×26dp、关态圆点、开态竖条），故为 D 调研表「直接替换」项。
 *
 * 语义不变（硬约束：只换皮）：
 *  - 调用方仍持有 [checked] 状态，点击回调携带**目标值**（Switcher 内部 `onChange(!state)`）；
 *  - 无障碍语义不变：Switcher 内部 `Modifier.toggleable(value = state)` 提供开关角色与状态播报。
 *
 * 视觉差异（对照旧自绘版，四组合截图另录）：
 *  - 开态轨道取 SaltColors.highlight（AgentTheme 映射 = Palette.Accent，深浅同值 #4176E6）；
 *    旧版浅 #4D5C93 / 深 #B6C4FF；
 *  - 开态滑块取 SaltColors.onHighlight（浅=白、深=墨 #0F1013）；旧版两态均纯白；
 *  - 关态轨道 = subText 的 10% 透明度（旧版为专用色 Light/DarkSwitchOff）；
 *  - 动画为 SaltUI 的 tween + 回弹 easing（旧版 Motion.spring）。
 *
 * disabled：SaltUI Switcher 无 enabled 参数——禁用时改传无回调的重载（按下不响应）
 * 并整体降到 0.35 透明度，与旧版禁用观感一致。
 */
@OptIn(UnstableSaltUiApi::class)
@Composable
fun SaltSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    if (enabled) {
        Switcher(
            state = checked,
            onChange = onCheckedChange,
            modifier = modifier
        )
    } else {
        Switcher(
            state = checked,
            modifier = modifier.alpha(0.35f)
        )
    }
}
