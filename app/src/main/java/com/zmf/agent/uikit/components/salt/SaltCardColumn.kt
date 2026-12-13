package com.zmf.agent.uikit.components.salt

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.RoundedColumn

/**
 * 卡片容器端口（批次 1 接入，2026-12-10）：SaltUI [RoundedColumn] 的零外距包装。
 *
 * SaltUI RoundedColumn 自带默认外距（水平 16dp、垂直 8dp），本工程的卡片外距由页面
 * 自己的排列控制，故统一传 `PaddingValues(0.dp)`；颜色由调用方显式给（不取
 * SaltColors.subBackground 默认值），保持与旧版卡片同色。形状走 SaltTheme.shapes.medium
 * （默认 16dp 圆角，与旧版卡片的 RoundedCornerShape(16.dp) 一致）。
 *
 * 视觉差异：RoundedColumn 自带一道 hairline 描边（SaltColors.stroke，极低对比），
 * 旧版卡片无描边。
 *
 * ## 卡内行间约定（批次 40，2026-12-12）
 *
 * **卡内不画行间线**：同一张圆角卡里的多行（可点跳页行、只读信息行、开关行、滑杆行、
 * 展开区选项行）之间都不再加 `HorizontalDivider` 或其他横线，行与行靠各自的上下内距与
 * 留白区分；卡片**之间**的间距（页面级 `spacedBy`）不受此约定约束，照常保留。
 *
 * 依据是抽屉上半部分那张卡（`主页／终端／设置`）：同一张卡内三行没有线，按压仍有涟漪，
 * 行距读起来依旧清楚。卡内加线会让「一张卡」被读成「一列独立条目」，与那张基准卡不一致。
 *
 * **涟漪**由行自身的 [com.zmf.agent.uikit.common.saltCardRow] 提供（矩形波纹，四角由本容器的
 * clip 裁剪），删线不影响按压反馈，也不得为了「补回」线的高度而插入额外 `Spacer`。
 */
@Composable
fun SaltCardColumn(
    modifier: Modifier = Modifier,
    color: Color,
    content: @Composable ColumnScope.() -> Unit
) {
    RoundedColumn(
        modifier = modifier,
        paddingValues = PaddingValues(0.dp),
        color = color,
        content = content
    )
}
