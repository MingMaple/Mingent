package com.zmf.agent.uikit.markdown

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.zmf.agent.uikit.gesture.blockHorizontalAtEdge

/**
 * 块级数学公式的二维排版与绘制。
 *
 * 版式口径：
 *  - 分式画分数线，根号画折线与上横线，上下标按基线偏移缩放，大运算符按显示样式
 *    把上下限排在正上、正下方，矩阵按列对齐并配定界符，多行对齐环境按奇偶列
 *    右、左对齐；
 *  - 不带底色：保持与正文一致的单色极简，公式独占一行已足以与正文区分；
 *  - 宽度超过可用宽度时横向滑动，滑到边界后余量就地消费，不把外层抽屉或轨迹页拉出
 *    （复用 [blockHorizontalAtEdge]）；
 *  - 宽度未超限时居中；颜色跟随调用方传入的 [color]，字号跟随 [fontSize]；
 *  - 排版结果按公式源码与字号、颜色缓存于本次组合内，不在每帧重复测量。
 *
 * 取舍：公式由 Canvas 绘制，长按选字不包含公式内部字形；公式两侧的正文选字、
 * 复制、整块折叠与朗读不受影响。块级公式在解析结果中按段落块承载，朗读按源码读取，
 * 块下标与朗读脚本单元保持一一对应。
 */
@Composable
internal fun MarkdownMathBlock(
    source: String,
    fontSize: TextUnit,
    color: Color,
    modifier: Modifier = Modifier
) {
    val node = remember(source) { MathLatex.parse(source) }
    if (node == null) {
        // 解析应当是块解析阶段已经通过的；这里仍兜底按原文显示，不抛异常
        Text(
            text = source,
            modifier = modifier.padding(vertical = 4.dp),
            fontSize = fontSize,
            color = color,
            lineHeight = fontSize * 1.45f
        )
        return
    }
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val layout = remember(node, fontSize, color, measurer, density) {
        buildBlockMath(node, fontSize, color, measurer, density)
    }
    val heightDp = with(density) { layout.height.toDp() }
    val widthDp = with(density) { layout.width.toDp() }
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        val innerWidth = maxOf(maxWidth, widthDp)
        val hScroll = rememberScrollState()
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .blockHorizontalAtEdge(hScroll)
                .horizontalScroll(hScroll)
        ) {
            Canvas(
                modifier = Modifier
                    .width(innerWidth)
                    .height(heightDp)
            ) {
                val offsetX = ((size.width - layout.width) / 2f).coerceAtLeast(0f)
                drawMathBox(layout, offsetX, color)
            }
        }
    }
}

/* ------------------------------- 排版盒子 ------------------------------- */

/** 一次绘制指令；坐标相对所属盒子的左上角，文本的 y 为基线纵坐标。 */
private sealed interface MathOp {
    fun shifted(dx: Float, dy: Float): MathOp

    data class TextOp(
        val layout: TextLayoutResult,
        val x: Float,
        val y: Float,
        val scaleY: Float = 1f
    ) : MathOp {
        override fun shifted(dx: Float, dy: Float): MathOp = copy(x = x + dx, y = y + dy)
    }

    data class LineOp(
        val x1: Float,
        val y1: Float,
        val x2: Float,
        val y2: Float,
        val stroke: Float
    ) : MathOp {
        override fun shifted(dx: Float, dy: Float): MathOp =
            copy(x1 = x1 + dx, y1 = y1 + dy, x2 = x2 + dx, y2 = y2 + dy)
    }

    data class RectOp(val x: Float, val y: Float, val w: Float, val h: Float) : MathOp {
        override fun shifted(dx: Float, dy: Float): MathOp = copy(x = x + dx, y = y + dy)
    }
}

/** 排版结果：宽、基线以上与以下的高度，以及相对左上角的绘制指令。 */
private class MathBox(
    val width: Float,
    val ascent: Float,
    val descent: Float,
    val ops: List<MathOp>
) {
    val height: Float get() = ascent + descent
}

/**
 * 以「当前节点基线为纵坐标 0、向上为负」的坐标收集子盒子，构建时统一换算成盒子坐标。
 * 这样纵向堆叠（分式、上下限、矩阵）只需按基线相对位置摆放，不必反复换算顶坐标。
 */
private class BaselineBuilder {
    private val ops = ArrayList<MathOp>()
    private var top = 0f
    private var bottom = 0f
    private var right = 0f

    fun addBox(box: MathBox, x: Float, baseline: Float) {
        val boxTop = baseline - box.ascent
        val boxBottom = baseline + box.descent
        if (boxTop < top) top = boxTop
        if (boxBottom > bottom) bottom = boxBottom
        if (x + box.width > right) right = x + box.width
        for (op in box.ops) ops.add(op.shifted(x, boxTop))
    }

    /** 纵向拉伸绘制一个字形（括号、竖线），并让字形竖直中心落在 [centerY]。 */
    fun addStretched(box: MathBox, x: Float, centerY: Float, scaleY: Float) {
        val half = box.height * scaleY / 2f
        if (centerY - half < top) top = centerY - half
        if (centerY + half > bottom) bottom = centerY + half
        if (x + box.width > right) right = x + box.width
        val baseline = centerY + (box.ascent - box.descent) / 2f
        val dy = baseline - box.ascent
        for (op in box.ops) {
            val moved = op.shifted(x, dy)
            ops.add(
                if (moved is MathOp.TextOp) moved.copy(scaleY = moved.scaleY * scaleY) else moved
            )
        }
    }

    fun addRect(x: Float, topY: Float, w: Float, h: Float) {
        if (topY < top) top = topY
        if (topY + h > bottom) bottom = topY + h
        if (x + w > right) right = x + w
        ops.add(MathOp.RectOp(x, topY, w, h))
    }

    fun addLine(x1: Float, y1: Float, x2: Float, y2: Float, stroke: Float) {
        val half = stroke / 2f
        if (minOf(y1, y2) - half < top) top = minOf(y1, y2) - half
        if (maxOf(y1, y2) + half > bottom) bottom = maxOf(y1, y2) + half
        if (maxOf(x1, x2) + half > right) right = maxOf(x1, x2) + half
        ops.add(MathOp.LineOp(x1, y1, x2, y2, stroke))
    }

    fun build(minWidth: Float = 0f): MathBox {
        val ascent = -top
        val descent = bottom
        val width = maxOf(right, minWidth)
        val shifted = if (ascent != 0f) ops.map { it.shifted(0f, ascent) } else ops
        return MathBox(width, ascent, descent, shifted)
    }
}

/* ------------------------------- 排版算法 ------------------------------- */

private fun emOf(fontSize: TextUnit, density: Density): Float = with(density) { fontSize.toPx() }

private fun buildBlockMath(
    node: MathNode,
    fontSize: TextUnit,
    color: Color,
    measurer: TextMeasurer,
    density: Density
): MathBox {
    val box = buildNode(node, fontSize, color, measurer, density, display = true)
    val pad = emOf(fontSize, density) * 0.30f
    if (box.ops.isEmpty()) return MathBox(box.width, box.ascent + pad, box.descent + pad, emptyList())
    val ops = box.ops.map { it.shifted(0f, pad) }
    return MathBox(box.width, box.ascent + pad, box.descent + pad, ops)
}

private fun roleSpacingEm(node: MathNode): Float = when {
    node is MathNode.Sym && node.role == MathRole.REL -> 0.26f
    node is MathNode.Sym && node.role == MathRole.BIN -> 0.16f
    node is MathNode.Sym && node.role == MathRole.PUNCT -> 0.12f
    else -> 0f
}

private fun buildNode(
    node: MathNode,
    fontSize: TextUnit,
    color: Color,
    measurer: TextMeasurer,
    density: Density,
    display: Boolean,
    upright: Boolean = false,
    bold: Boolean = false
): MathBox {
    val em = emOf(fontSize, density)
    return when (node) {
        is MathNode.Row -> {
            val b = BaselineBuilder()
            var x = 0f
            for ((index, child) in node.children.withIndex()) {
                val childBox = buildNode(child, fontSize, color, measurer, density, display, upright, bold)
                b.addBox(childBox, x, 0f)
                x += childBox.width
                if (index < node.children.lastIndex) {
                    val next = node.children[index + 1]
                    x += em * (roleSpacingEm(child) + roleSpacingEm(next)) * 0.5f
                }
            }
            b.build()
        }
        is MathNode.Sym -> measureText(
            text = node.text,
            fontSize = fontSize,
            color = color,
            italic = node.italic && !upright,
            bold = bold,
            measurer = measurer
        )
        is MathNode.TextLit -> measureText(
            text = node.text,
            fontSize = fontSize,
            color = color,
            italic = false,
            bold = bold,
            measurer = measurer
        )
        is MathNode.Frac -> {
            val num = buildNode(node.num, fontSize, color, measurer, density, display, upright, bold)
            val den = buildNode(node.den, fontSize, color, measurer, density, display, upright, bold)
            val axis = em * 0.28f
            val rule = maxOf(1.4f, em * 0.055f)
            val gap = em * 0.13f
            val padX = em * 0.10f
            val width = maxOf(num.width, den.width) + padX * 2f
            val numBaseline = -(axis + rule / 2f + gap + num.descent)
            val denBaseline = -axis + rule / 2f + gap + den.ascent
            val b = BaselineBuilder()
            b.addBox(num, (width - num.width) / 2f, numBaseline)
            b.addBox(den, (width - den.width) / 2f, denBaseline)
            b.addRect(0f, -axis - rule / 2f, width, rule)
            b.build(minWidth = width)
        }
        is MathNode.Sqrt -> {
            val body = buildNode(node.body, fontSize, color, measurer, density, display, upright, bold)
            val index = node.index?.let {
                buildNode(it, fontSize * 0.62f, color, measurer, density, false, upright, bold)
            }
            val radicalWidth = em * 0.62f
            val bodyX = radicalWidth + em * 0.02f
            val bodyBaseline = em * 0.08f
            val bodyTop = bodyBaseline - body.ascent
            val bodyBottom = bodyBaseline + body.descent
            val topBarY = bodyTop - em * 0.10f
            val bottomY = bodyBottom + em * 0.02f
            val totalWidth = bodyX + body.width + em * 0.08f
            val stroke = maxOf(1.4f, em * 0.07f)
            val b = BaselineBuilder()
            b.addBox(body, bodyX, bodyBaseline)
            val p0y = bodyTop + body.height * 0.58f
            val p1x = radicalWidth * 0.24f
            val p1y = p0y + radicalWidth * 0.16f
            val p2x = radicalWidth * 0.50f
            val p3x = radicalWidth * 0.84f
            b.addLine(0f, p0y, p1x, p1y, stroke)
            b.addLine(p1x, p1y, p2x, bottomY, stroke)
            b.addLine(p2x, bottomY, p3x, topBarY, stroke)
            b.addLine(p3x, topBarY, totalWidth, topBarY, stroke)
            index?.let {
                // 开方次数排在根号左上，底边贴近横线
                val idxBaseline = topBarY + em * 0.06f + it.ascent * 0.35f
                b.addBox(it, 0f, idxBaseline)
            }
            b.build(minWidth = totalWidth)
        }
        is MathNode.Scripted -> buildScripted(
            node, fontSize, color, measurer, density, display, upright, bold, em
        )
        is MathNode.BigOp -> measureText(
            text = node.text,
            fontSize = fontSize * node.scale,
            color = color,
            italic = false,
            bold = bold,
            measurer = measurer
        )
        is MathNode.Delim -> {
            val body = buildNode(node.body, fontSize, color, measurer, density, display, upright, bold)
            val gap = em * 0.05f
            val padY = em * 0.08f
            val targetHeight = body.height + padY * 2f
            val openBox = if (node.open.isNotEmpty()) {
                measureText(node.open, fontSize, color, italic = false, bold = false, measurer = measurer)
            } else {
                null
            }
            val closeBox = if (node.close.isNotEmpty()) {
                measureText(node.close, fontSize, color, italic = false, bold = false, measurer = measurer)
            } else {
                null
            }
            val bodyCenter = (body.descent - body.ascent) / 2f
            val b = BaselineBuilder()
            var x = 0f
            if (openBox != null) {
                val k = if (openBox.height > 0f) maxOf(1f, targetHeight / openBox.height) else 1f
                b.addStretched(openBox, 0f, bodyCenter, k)
                x = openBox.width + gap
            }
            b.addBox(body, x, 0f)
            x += body.width
            if (closeBox != null) {
                val k = if (closeBox.height > 0f) maxOf(1f, targetHeight / closeBox.height) else 1f
                b.addStretched(closeBox, x + gap, bodyCenter, k)
            }
            b.build()
        }
        is MathNode.Matrix -> buildMatrix(
            node, fontSize, color, measurer, density, display, upright, bold, em
        )
        is MathNode.Space -> MathBox(maxOf(0f, em * node.widthEm), 0f, 0f, emptyList())
        is MathNode.Upright -> buildNode(
            node.body, fontSize, color, measurer, density, display, upright = true, bold = bold
        )
        is MathNode.Bold -> buildNode(
            node.body, fontSize, color, measurer, density, display, upright = upright, bold = true
        )
    }
}

private fun buildScripted(
    node: MathNode.Scripted,
    fontSize: TextUnit,
    color: Color,
    measurer: TextMeasurer,
    density: Density,
    display: Boolean,
    upright: Boolean,
    bold: Boolean,
    em: Float
): MathBox {
    val baseBox = buildNode(node.base, fontSize, color, measurer, density, display, upright, bold)
    val scriptSize = fontSize * 0.68f
    val supBox = node.sup?.let {
        buildNode(it, scriptSize, color, measurer, density, false, upright, bold)
    }
    val subBox = node.sub?.let {
        buildNode(it, scriptSize, color, measurer, density, false, upright, bold)
    }
    val base = node.base
    if (display && base is MathNode.BigOp && base.aboveBelow) {
        val gap = em * 0.10f
        val width = maxOf(baseBox.width, maxOf(supBox?.width ?: 0f, subBox?.width ?: 0f))
        val b = BaselineBuilder()
        b.addBox(baseBox, (width - baseBox.width) / 2f, 0f)
        supBox?.let {
            b.addBox(it, (width - it.width) / 2f, -(baseBox.ascent + gap + it.descent))
        }
        subBox?.let {
            b.addBox(it, (width - it.width) / 2f, baseBox.descent + gap + it.ascent)
        }
        return b.build(minWidth = width)
    }
    val b = BaselineBuilder()
    b.addBox(baseBox, 0f, 0f)
    val dx = baseBox.width + em * 0.04f
    supBox?.let {
        val up = maxOf(em * 0.40f, baseBox.ascent - em * 0.30f - it.ascent)
        b.addBox(it, dx, -up)
    }
    subBox?.let {
        val down = em * 0.22f + maxOf(0f, baseBox.descent - em * 0.25f) * 0.8f
        b.addBox(it, dx, down)
    }
    return b.build()
}

private fun buildMatrix(
    node: MathNode.Matrix,
    fontSize: TextUnit,
    color: Color,
    measurer: TextMeasurer,
    density: Density,
    display: Boolean,
    upright: Boolean,
    bold: Boolean,
    em: Float
): MathBox {
    val aligned = node.kind == MathKind.ALIGNED
    val builtRows: List<List<MathBox>> = node.rows.map { row ->
        row.map { cell ->
            buildNode(cell, fontSize, color, measurer, density, display, upright, bold)
        }
    }
    val cols = builtRows.maxOfOrNull { it.size } ?: 0
    if (cols == 0) return MathBox(0f, 0f, 0f, emptyList())
    val colWidth = FloatArray(cols) { c ->
        builtRows.maxOf { row -> row.getOrNull(c)?.width ?: 0f }
    }
    val rowAscent = FloatArray(builtRows.size) { r -> builtRows[r].maxOfOrNull { it.ascent } ?: 0f }
    val rowDescent = FloatArray(builtRows.size) { r -> builtRows[r].maxOfOrNull { it.descent } ?: 0f }
    val colGap = em * if (aligned) 0.35f else 0.65f
    val rowGap = em * if (aligned) 0.32f else 0.38f
    val colX = FloatArray(cols)
    var cursorX = 0f
    for (c in 0 until cols) {
        colX[c] = cursorX
        cursorX += colWidth[c] + colGap
    }
    val contentWidth = colX[cols - 1] + colWidth[cols - 1]
    var contentHeight = rowGap * (builtRows.size - 1).coerceAtLeast(0)
    for (r in builtRows.indices) contentHeight += rowAscent[r] + rowDescent[r]

    // 以内容竖直中心为基线建立内容盒子：外层与正文混排时视觉居中
    val content = BaselineBuilder()
    var y = -contentHeight / 2f
    for (r in builtRows.indices) {
        val rowHeight = rowAscent[r] + rowDescent[r]
        for (c in 0 until cols) {
            val cell = builtRows[r].getOrNull(c) ?: continue
            val offset = when {
                aligned -> if (c % 2 == 0) colWidth[c] - cell.width else 0f
                else -> (colWidth[c] - cell.width) / 2f
            }
            content.addBox(cell, colX[c] + offset, y + rowAscent[r])
        }
        y += rowHeight + rowGap
    }
    val contentBox = content.build(minWidth = contentWidth)
    val padY = em * 0.10f
    val gap = em * 0.12f
    val targetHeight = contentBox.height + padY * 2f
    val contentCenter = (contentBox.descent - contentBox.ascent) / 2f

    return when (node.kind) {
        MathKind.MATRIX, MathKind.ALIGNED -> contentBox
        MathKind.PMATRIX, MathKind.BMATRIX, MathKind.BBRACE -> {
            val openChar: String
            val closeChar: String
            when (node.kind) {
                MathKind.PMATRIX -> {
                    openChar = "("
                    closeChar = ")"
                }
                MathKind.BMATRIX -> {
                    openChar = "["
                    closeChar = "]"
                }
                else -> {
                    openChar = "{"
                    closeChar = "}"
                }
            }
            val open = measureText(openChar, fontSize, color, italic = false, bold = false, measurer = measurer)
            val close = measureText(closeChar, fontSize, color, italic = false, bold = false, measurer = measurer)
            val openScale = if (open.height > 0f) maxOf(1f, targetHeight / open.height) else 1f
            val closeScale = if (close.height > 0f) maxOf(1f, targetHeight / close.height) else 1f
            val b = BaselineBuilder()
            val contentX = open.width + gap
            b.addBox(contentBox, contentX, 0f)
            b.addStretched(open, 0f, contentCenter, openScale)
            b.addStretched(close, contentX + contentBox.width + gap, contentCenter, closeScale)
            b.build()
        }
        MathKind.VMATRIX, MathKind.DOUBLEV -> {
            val b = BaselineBuilder()
            val stroke = maxOf(1.4f, em * 0.06f)
            val contentX = gap
            b.addBox(contentBox, contentX, 0f)
            val half = contentBox.height / 2f + padY
            val lineTop = contentCenter - half
            val lineBottom = contentCenter + half
            if (node.kind == MathKind.DOUBLEV) {
                val d = em * 0.13f
                b.addLine(0f, lineTop, 0f, lineBottom, stroke)
                b.addLine(d, lineTop, d, lineBottom, stroke)
                val rightX = contentX + contentBox.width + gap
                b.addLine(rightX, lineTop, rightX, lineBottom, stroke)
                b.addLine(rightX + d, lineTop, rightX + d, lineBottom, stroke)
            } else {
                b.addLine(stroke / 2f, lineTop, stroke / 2f, lineBottom, stroke)
                val rightX = contentX + contentBox.width + gap + stroke
                b.addLine(rightX, lineTop, rightX, lineBottom, stroke)
            }
            b.build()
        }
    }
}

private fun measureText(
    text: String,
    fontSize: TextUnit,
    color: Color,
    italic: Boolean,
    bold: Boolean,
    measurer: TextMeasurer
): MathBox {
    if (text.isEmpty()) return MathBox(0f, 0f, 0f, emptyList())
    val style = TextStyle(
        color = color,
        fontSize = fontSize,
        fontStyle = if (italic) FontStyle.Italic else FontStyle.Normal,
        fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal
    )
    val layout = measurer.measure(
        text = text,
        style = style,
        softWrap = false,
        maxLines = 1
    )
    val ascent = layout.firstBaseline
    val descent = (layout.size.height - ascent).coerceAtLeast(0f)
    return MathBox(
        width = layout.size.width.toFloat(),
        ascent = ascent,
        descent = descent,
        ops = listOf(MathOp.TextOp(layout, 0f, ascent))
    )
}

/* ------------------------------- 绘制 ------------------------------- */

private fun DrawScope.drawMathBox(box: MathBox, offsetX: Float, color: Color) {
    for (op in box.ops) {
        when (op) {
            is MathOp.TextOp -> drawMathText(op, offsetX, color)
            is MathOp.LineOp -> drawLine(
                color = color,
                start = Offset(offsetX + op.x1, op.y1),
                end = Offset(offsetX + op.x2, op.y2),
                strokeWidth = op.stroke
            )
            is MathOp.RectOp -> drawRect(
                color = color,
                topLeft = Offset(offsetX + op.x, op.y),
                size = Size(op.w, op.h)
            )
        }
    }
}

private fun DrawScope.drawMathText(op: MathOp.TextOp, offsetX: Float, color: Color) {
    val topLeftY = op.y - op.layout.firstBaseline
    if (op.scaleY == 1f) {
        drawText(
            textLayoutResult = op.layout,
            topLeft = Offset(offsetX + op.x, topLeftY),
            color = color
        )
        return
    }
    // 纵向拉伸定界符：以字形自身竖直中心为轴缩放，中心对齐公式内容中心
    val pivotY = op.layout.size.height / 2f - op.layout.firstBaseline
    translate(left = offsetX + op.x, top = op.y) {
        scale(scaleX = 1f, scaleY = op.scaleY, pivot = Offset(0f, pivotY)) {
            drawText(
                textLayoutResult = op.layout,
                topLeft = Offset(0f, -op.layout.firstBaseline),
                color = color
            )
        }
    }
}
