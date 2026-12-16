package com.zmf.agent.infra.figure

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import com.zmf.agent.core.model.AngleShape
import com.zmf.agent.core.model.ArcShape
import com.zmf.agent.core.model.CircleShape
import com.zmf.agent.core.model.FigureRendered
import com.zmf.agent.core.model.FigureScene
import com.zmf.agent.core.model.GeometryShape
import com.zmf.agent.core.model.GeometrySpec
import com.zmf.agent.core.model.LineShape
import com.zmf.agent.core.model.MindmapSpec
import com.zmf.agent.core.model.PlotSpec
import com.zmf.agent.core.model.PointShape
import com.zmf.agent.core.model.PolygonShape
import com.zmf.agent.core.model.SegmentShape
import com.zmf.agent.core.model.SampledPlotSeries
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 图示渲染器：用 Android Canvas 把结构化场景画成 PNG。
 *
 * 固定浅色纸面背景与中性配色，不读取主题、不引用 uikit；同一场景重复渲染得到相同像素与字节。
 * 渲染同步执行，调用方须在 IO 线程调用。
 */
object AndroidFigureRenderer {

    private const val PAPER = 0xFFFAF8F2.toInt()
    private const val INK = 0xFF2B2B2B.toInt()
    private const val MUTED = 0xFF8A8A8A.toInt()
    private const val LINE = 0xFF4A5560.toInt()
    private const val NODE_FILL = 0xFFF0ECE2.toInt()
    private const val GRID = 0xFFE6E1D6.toInt()

    /** 曲线固定色序；只用于区分系列，不随主题变化。 */
    private val SERIES_COLORS = intArrayOf(
        0xFF3B5B7A.toInt(),
        0xFF7A4E3B.toInt(),
        0xFF3B7A6A.toInt(),
        0xFF6A5A8A.toInt(),
        0xFF8A6A1F.toInt()
    )

    /** 把场景渲染为 PNG；同一场景的结果在字节与像素上一致。 */
    fun render(scene: FigureScene): FigureRendered = when (val spec = scene.spec) {
        is MindmapSpec -> renderMindmap(scene.title, spec)
        is GeometrySpec -> renderGeometry(scene.title, spec)
        is PlotSpec -> renderPlot(scene.title, spec)
    }

    // ------------------------------------------------------------ 思维导图

    private fun renderMindmap(title: String?, spec: MindmapSpec): FigureRendered {
        val layout = com.zmf.agent.core.model.FigureLayouts.mindmap(spec.root, title)
        val naturalW = max(1f, layout.width)
        val naturalH = max(1f, layout.height)
        val width = naturalW.roundToInt().coerceIn(
            com.zmf.agent.core.model.FigureLimits.MIN_PNG_LONG_EDGE,
            com.zmf.agent.core.model.FigureLimits.MAX_PNG_LONG_EDGE
        )
        val height = naturalH.roundToInt().coerceIn(
            com.zmf.agent.core.model.FigureLimits.MIN_PNG_LONG_EDGE,
            com.zmf.agent.core.model.FigureLimits.MAX_PNG_LONG_EDGE
        )
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(PAPER)
            val scale = min(width / naturalW, height / naturalH)
            canvas.save()
            canvas.translate((width - naturalW * scale) / 2f, (height - naturalH * scale) / 2f)
            canvas.scale(scale, scale)
            if (!title.isNullOrEmpty()) {
                drawFittedLeftText(canvas, title, 40f, 58f, naturalW - 80f, INK, 28f)
            }
            val edgePaint = strokePaint(MUTED, 3f)
            for (edge in layout.edges) {
                val parent = layout.nodes[edge.from]
                val child = layout.nodes[edge.to]
                val x1 = parent.x + parent.width
                val y1 = parent.y + parent.height / 2f
                val x2 = child.x
                val y2 = child.y + child.height / 2f
                val path = Path()
                path.moveTo(x1, y1)
                val mid = (x1 + x2) / 2f
                path.cubicTo(mid, y1, mid, y2, x2, y2)
                canvas.drawPath(path, edgePaint)
            }
            val fill = fillPaint(NODE_FILL)
            val border = strokePaint(LINE, 3f)
            for (box in layout.nodes) {
                val rect = RectF(box.x, box.y, box.x + box.width, box.y + box.height)
                canvas.drawRoundRect(rect, 14f, 14f, fill)
                canvas.drawRoundRect(rect, 14f, 14f, border)
                val centerX = box.x + box.width / 2f
                if (box.note.isNullOrEmpty()) {
                    drawFittedText(canvas, box.text, centerX, box.y + box.height / 2f + 6f, box.width - 20f, INK, 18f)
                } else {
                    drawFittedText(canvas, box.text, centerX, box.y + box.height / 2f - 4f, box.width - 20f, INK, 18f)
                    drawFittedText(canvas, box.note, centerX, box.y + box.height / 2f + 20f, box.width - 20f, MUTED, 13f)
                }
            }
            canvas.restore()
            return encode(bitmap, width, height)
        } finally {
            bitmap.recycle()
        }
    }

    // ------------------------------------------------------------ 几何图

    private fun renderGeometry(title: String?, spec: GeometrySpec): FigureRendered {
        val side = 1024
        val padding = 90f
        val inner = side - 2f * padding
        val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(PAPER)
            if (!title.isNullOrEmpty()) drawFittedLeftText(canvas, title, 44f, 54f, side - 88f, INK, 26f)
            val box = RectF(padding, padding, side - padding, side - padding)
            val grid = strokePaint(GRID, 1.5f)
            for (i in 1 until 10) {
                val x = padding + inner * i / 10f
                val y = padding + inner * i / 10f
                canvas.drawLine(x, box.top, x, box.bottom, grid)
                canvas.drawLine(box.left, y, box.right, y, grid)
            }
            canvas.drawRect(box, strokePaint(MUTED, 2f))
            val sx: (Float) -> Float = { v -> padding + v / 1000f * inner }
            val sy: (Float) -> Float = { v -> padding + (1f - v / 1000f) * inner }
            canvas.save()
            canvas.clipRect(box)
            for (shape in spec.shapes) drawGeometryShape(canvas, shape, sx, sy, inner, box)
            for (label in spec.labels) {
                drawFittedBoxText(canvas, label.text, sx(label.x), sy(label.y) + 8f, box, INK, 24f)
            }
            canvas.restore()
            return encode(bitmap, side, side)
        } finally {
            bitmap.recycle()
        }
    }

    private fun drawGeometryShape(
        canvas: Canvas,
        shape: GeometryShape,
        sx: (Float) -> Float,
        sy: (Float) -> Float,
        inner: Float,
        box: RectF
    ) {
        val stroke = strokePaint(LINE, 4f)
        val fill = fillPaint(NODE_FILL)
        when (shape) {
            is PointShape -> {
                val x = sx(shape.x)
                val y = sy(shape.y)
                canvas.drawCircle(x, y, 7f, fillPaint(INK))
                if (!shape.label.isNullOrEmpty()) {
                    drawFittedBoxText(canvas, shape.label, x + 40f, y - 18f, box, INK, 22f)
                }
            }
            is SegmentShape -> canvas.drawLine(sx(shape.x1), sy(shape.y1), sx(shape.x2), sy(shape.y2), stroke)
            is LineShape -> drawExtendedLine(canvas, shape, sx, sy, stroke)
            is CircleShape -> {
                val r = shape.r / 1000f * inner
                canvas.drawCircle(sx(shape.cx), sy(shape.cy), r, stroke)
            }
            is PolygonShape -> drawPolygon(canvas, shape, sx, sy, fill, stroke)
            is ArcShape -> {
                val r = shape.r / 1000f * inner
                val cx = sx(shape.cx)
                val cy = sy(shape.cy)
                val oval = RectF(cx - r, cy - r, cx + r, cy + r)
                // 数学角逆时针为正，屏幕 y 轴向下，故起角与扫过角都取相反数
                canvas.drawArc(oval, -shape.startAngle, -shape.sweepAngle, false, stroke)
            }
            is AngleShape -> drawAngle(canvas, shape, sx, sy, stroke, box)
        }
    }

    private fun drawExtendedLine(
        canvas: Canvas,
        shape: LineShape,
        sx: (Float) -> Float,
        sy: (Float) -> Float,
        paint: Paint
    ) {
        val x1 = sx(shape.x1)
        val y1 = sy(shape.y1)
        val x2 = sx(shape.x2)
        val y2 = sy(shape.y2)
        val dx = x2 - x1
        val dy = y2 - y1
        val length = sqrt(dx * dx + dy * dy)
        if (length < 1e-6f) return
        val ux = dx / length
        val uy = dy / length
        val reach = 4096f
        canvas.drawLine(x1 - ux * reach, y1 - uy * reach, x2 + ux * reach, y2 + uy * reach, paint)
    }

    private fun drawPolygon(
        canvas: Canvas,
        shape: PolygonShape,
        sx: (Float) -> Float,
        sy: (Float) -> Float,
        fill: Paint,
        stroke: Paint
    ) {
        if (shape.points.size < 3) return
        val path = Path()
        val first = shape.points[0]
        path.moveTo(sx(first.x), sy(first.y))
        for (i in 1 until shape.points.size) {
            val p = shape.points[i]
            path.lineTo(sx(p.x), sy(p.y))
        }
        path.close()
        canvas.drawPath(path, fill)
        canvas.drawPath(path, stroke)
    }

    private fun drawAngle(
        canvas: Canvas,
        shape: AngleShape,
        sx: (Float) -> Float,
        sy: (Float) -> Float,
        paint: Paint,
        box: RectF
    ) {
        val vx = sx(shape.vertex.x)
        val vy = sy(shape.vertex.y)
        val fx = sx(shape.from.x)
        val fy = sy(shape.from.y)
        val tx = sx(shape.to.x)
        val ty = sy(shape.to.y)
        val fromLength = sqrt((fx - vx) * (fx - vx) + (fy - vy) * (fy - vy))
        val toLength = sqrt((tx - vx) * (tx - vx) + (ty - vy) * (ty - vy))
        val r = min(70f, min(fromLength, toLength) * 0.35f)
            .coerceAtLeast(16f)
        val a1 = atan2(fy - vy, fx - vx)
        val a2 = atan2(ty - vy, tx - vx)
        var diff = a2 - a1
        val pi = Math.PI.toFloat()
        while (diff > pi) diff -= 2f * pi
        while (diff < -pi) diff += 2f * pi
        if (abs(abs(diff) - Math.PI.toFloat() / 2f) < 0.02f) {
            val p1x = vx + cos(a1) * r
            val p1y = vy + sin(a1) * r
            val p2x = vx + cos(a2) * r
            val p2y = vy + sin(a2) * r
            val cornerX = p1x + p2x - vx
            val cornerY = p1y + p2y - vy
            val path = Path()
            path.moveTo(p1x, p1y)
            path.lineTo(cornerX, cornerY)
            path.lineTo(p2x, p2y)
            canvas.drawPath(path, paint)
        } else {
            val oval = RectF(vx - r, vy - r, vx + r, vy + r)
            canvas.drawArc(oval, Math.toDegrees(a1.toDouble()).toFloat(), Math.toDegrees(diff.toDouble()).toFloat(), false, paint)
        }
        if (!shape.label.isNullOrEmpty()) {
            val mid = a1 + diff / 2f
            val lx = vx + cos(mid) * (r + 16f)
            val ly = vy + sin(mid) * (r + 16f) + 8f
            drawFittedBoxText(canvas, shape.label, lx, ly, box, INK, 22f)
        }
    }

    // ------------------------------------------------------------ 函数图

    private fun renderPlot(title: String?, spec: PlotSpec): FigureRendered {
        val samples = com.zmf.agent.core.model.FigureLayouts.plot(spec)
        val width = 1280
        val height = 800
        val left = 96f
        val right = 44f
        val top = 72f
        val bottom = 66f
        val plot = RectF(left, top, width - right, height - bottom)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(PAPER)
            if (!title.isNullOrEmpty()) drawFittedLeftText(canvas, title, 42f, 46f, width - 84f, INK, 26f)
            val grid = strokePaint(GRID, 1.5f)
            for (i in 0..4) {
                val f = i / 4f
                val x = plot.left + plot.width() * f
                val y = plot.bottom - plot.height() * f
                canvas.drawLine(x, plot.top, x, plot.bottom, grid)
                canvas.drawLine(plot.left, y, plot.right, y, grid)
            }
            canvas.drawRect(plot, strokePaint(MUTED, 2f))
            drawPlotTicks(canvas, plot, samples.xMin, samples.xMax, samples.yMin, samples.yMax)
            val mx: (Double) -> Float = { v ->
                plot.left + ((v - samples.xMin) / (samples.xMax - samples.xMin)).toFloat() * plot.width()
            }
            val my: (Double) -> Float = { v ->
                plot.bottom - ((v - samples.yMin) / (samples.yMax - samples.yMin)).toFloat() * plot.height()
            }
            canvas.save()
            canvas.clipRect(plot)
            for (i in samples.series.indices) {
                val color = SERIES_COLORS[i % SERIES_COLORS.size]
                drawPlotSeries(canvas, samples.series[i], mx, my, color)
            }
            canvas.restore()
            drawPlotLabels(canvas, plot, samples.series)
            return encode(bitmap, width, height)
        } finally {
            bitmap.recycle()
        }
    }

    private fun drawPlotTicks(
        canvas: Canvas,
        plot: RectF,
        xMin: Double,
        xMax: Double,
        yMin: Double,
        yMax: Double
    ) {
        val paint = textPaint(MUTED, 15f)
        for (i in 0..4) {
            val f = i / 4.0
            val x = plot.left + plot.width() * i / 4f
            drawCenteredText(canvas, formatTick(xMin + (xMax - xMin) * f), x, plot.bottom + 26f, paint)
            val y = plot.bottom - plot.height() * i / 4f
            val text = formatTick(yMin + (yMax - yMin) * f)
            val w = paint.measureText(text)
            canvas.drawText(text, plot.left - 12f - w, y + 5f, paint)
        }
    }

    private fun drawPlotLabels(canvas: Canvas, plot: RectF, series: List<SampledPlotSeries>) {
        val labels = ArrayList<String>()
        for (item in series) {
            val label = item.label?.trim().orEmpty()
            if (label.isNotEmpty() && label !in labels) labels.add(label)
        }
        if (labels.isEmpty()) return
        var y = plot.top + 24f
        labels.take(8).forEachIndexed { index, label ->
            val color = SERIES_COLORS[index % SERIES_COLORS.size]
            val marker = fillPaint(color)
            canvas.drawCircle(plot.right - 156f, y - 6f, 6f, marker)
            drawFittedLeftText(canvas, label, plot.right - 144f, y, 136f, MUTED, 16f)
            y += 24f
        }
    }

    private fun drawPlotSeries(
        canvas: Canvas,
        series: SampledPlotSeries,
        mx: (Double) -> Float,
        my: (Double) -> Float,
        color: Int
    ) {
        val stroke = strokePaint(color, 4f)
        for (segment in series.segments) {
            if (segment.size == 1) {
                val p = segment[0]
                canvas.drawCircle(mx(p.x), my(p.y), 4.5f, fillPaint(color))
                continue
            }
            if (series.isPoints) {
                for (p in segment) canvas.drawCircle(mx(p.x), my(p.y), 4.5f, fillPaint(color))
            }
            val path = Path()
            path.moveTo(mx(segment[0].x), my(segment[0].y))
            for (i in 1 until segment.size) path.lineTo(mx(segment[i].x), my(segment[i].y))
            canvas.drawPath(path, stroke)
        }
    }

    private fun formatTick(value: Double): String {
        if (abs(value) < 1e-12) return "0"
        val rounded = Math.round(value * 10000.0) / 10000.0
        return if (abs(rounded) < 1e12 && rounded == rounded.toLong().toDouble()) {
            rounded.toLong().toString()
        } else {
            String.format(Locale.US, "%.4g", value)
        }
    }

    // ------------------------------------------------------------ 绘制与编码工具

    private fun textPaint(color: Int, size: Float): Paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            textSize = size
            typeface = Typeface.DEFAULT
            textAlign = Paint.Align.LEFT
        }

    private fun strokePaint(color: Int, width: Float): Paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = width
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

    private fun fillPaint(color: Int): Paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }

    private fun drawCenteredText(canvas: Canvas, text: String, centerX: Float, baseline: Float, paint: Paint) {
        val width = paint.measureText(text)
        canvas.drawText(text, centerX - width / 2f, baseline, paint)
    }

    /** 在 [maxWidth] 内绘制单行文字：先按比例缩小字号，仍放不下则截断并加省略号。 */
    private fun drawFittedText(
        canvas: Canvas,
        text: String,
        centerX: Float,
        baseline: Float,
        maxWidth: Float,
        color: Int,
        preferredSize: Float
    ) {
        val fitted = fitText(text, maxWidth, color, preferredSize)
        drawCenteredText(canvas, fitted.text, centerX, baseline, fitted.paint)
    }

    /** 左对齐的单行适配文字；用于图题与图例。 */
    private fun drawFittedLeftText(
        canvas: Canvas,
        text: String,
        left: Float,
        baseline: Float,
        maxWidth: Float,
        color: Int,
        preferredSize: Float
    ) {
        val fitted = fitText(text, maxWidth.coerceAtLeast(1f), color, preferredSize)
        canvas.drawText(fitted.text, left, baseline, fitted.paint)
    }

    /**
     * 在 [box] 内居中的适配文字：先缩到框内可用宽度，再夹住中心与基线，
     * 防止几何标签贴边时被画布或剪裁区裁掉。
     */
    private fun drawFittedBoxText(
        canvas: Canvas,
        text: String,
        centerX: Float,
        baseline: Float,
        box: RectF,
        color: Int,
        preferredSize: Float
    ) {
        val inset = 10f
        val fitted = fitText(text, (box.width() - 2f * inset).coerceAtLeast(1f), color, preferredSize)
        val width = fitted.paint.measureText(fitted.text)
        val safeCenter = centerX.coerceIn(
            box.left + inset + width / 2f,
            box.right - inset - width / 2f
        )
        val safeBaseline = baseline.coerceIn(box.top + fitted.paint.textSize + 4f, box.bottom - 8f)
        drawCenteredText(canvas, fitted.text, safeCenter, safeBaseline, fitted.paint)
    }

    /** 适配尺寸的单行文字：超出 [maxWidth] 时按比例缩小字号，最低 10，仍放不下则加省略号。 */
    private fun fitText(text: String, maxWidth: Float, color: Int, preferredSize: Float): FittedText {
        val paint = textPaint(color, preferredSize)
        var size = preferredSize
        val measured = paint.measureText(text)
        if (measured > maxWidth && measured > 0f) {
            size = max(10f, preferredSize * maxWidth / measured)
            paint.textSize = size
        }
        var shown = text
        if (paint.measureText(shown) > maxWidth) {
            val suffix = "…"
            while (shown.length > 1 && paint.measureText(shown + suffix) > maxWidth) {
                shown = shown.dropLast(1)
            }
            shown += suffix
        }
        return FittedText(shown, paint)
    }

    private data class FittedText(val text: String, val paint: Paint)

    private fun encode(bitmap: Bitmap, width: Int, height: Int): FigureRendered {
        val out = ByteArrayOutputStream()
        val ok = bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        if (!ok) throw IllegalStateException("PNG 编码失败")
        return FigureRendered(width, height, out.toByteArray())
    }
}
