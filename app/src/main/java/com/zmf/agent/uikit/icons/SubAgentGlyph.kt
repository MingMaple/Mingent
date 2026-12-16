package com.zmf.agent.uikit.icons

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.zmf.agent.uikit.theme.Palette

/**
 * 子智能体图标：左侧一枚父节点，经两条连线连到右侧上下两枚子节点。
 *
 * 画布 17dp、线宽 1.5dp，颜色默认取中性，与顶栏计划、网页、轨迹图标同一套线稿口径。
 */
@Composable
fun SubAgentGlyph(
    modifier: Modifier = Modifier,
    color: Color = Palette.Neutral
) {
    Canvas(modifier = modifier.size(17.dp)) {
        val stroke = 1.5.dp.toPx()
        val radius = 1.55.dp.toPx()
        val parent = Offset(size.width * 0.16f, size.height * 0.50f)
        val top = Offset(size.width * 0.84f, size.height * 0.22f)
        val bottom = Offset(size.width * 0.84f, size.height * 0.78f)
        val joinX = size.width * 0.48f
        drawLine(
            color = color,
            start = parent,
            end = Offset(joinX, parent.y),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
        drawLine(
            color = color,
            start = Offset(joinX, parent.y),
            end = Offset(joinX, top.y),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
        drawLine(
            color = color,
            start = Offset(joinX, parent.y),
            end = Offset(joinX, bottom.y),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
        drawLine(
            color = color,
            start = Offset(joinX, top.y),
            end = top,
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
        drawLine(
            color = color,
            start = Offset(joinX, bottom.y),
            end = bottom,
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
        drawCircle(color = color, radius = radius, center = parent, style = Stroke(width = stroke))
        drawCircle(color = color, radius = radius, center = top, style = Stroke(width = stroke))
        drawCircle(color = color, radius = radius, center = bottom, style = Stroke(width = stroke))
    }
}
