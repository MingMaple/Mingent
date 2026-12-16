package com.zmf.agent.core.model

import kotlin.math.max
import kotlin.math.min

/** 思维导图布局后的一个节点框：坐标以输出画布的像素为单位，原点在左上角。 */
data class MindmapBox(
    val text: String,
    val note: String?,
    val depth: Int,
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float
)

/** 思维导图的一条父子连线：下标指向 [MindmapLayout.nodes]。 */
data class MindmapEdge(val from: Int, val to: Int)

/** 思维导图的确定性布局结果；同一棵树两次计算得到相同坐标。 */
data class MindmapLayout(
    val width: Float,
    val height: Float,
    val nodes: List<MindmapBox>,
    val edges: List<MindmapEdge>
)

/** 一条已采样的函数曲线：每个子列表是一段连续的有限点，点之间断开表示定义域外。 */
data class SampledPlotSeries(
    val label: String?,
    val segments: List<List<PlotPoint>>,
    val isPoints: Boolean
)

/** 函数图的采样结果与最终轴范围（y 范围可能由采样点自动确定）。 */
data class PlotSamples(
    val xMin: Double,
    val xMax: Double,
    val yMin: Double,
    val yMax: Double,
    val series: List<SampledPlotSeries>
)

/**
 * 纯 Kotlin 的图示计算：思维导图布局与函数图采样。
 *
 * 放在 core/model 是为了不依赖 Android 界面即可单测；渲染器只负责把这些坐标画到 Canvas 上。
 */
object FigureLayouts {

    private const val PAD = 40f
    private const val TOP = 40f
    private const val TITLE_SPACE = 48f
    private const val LEVEL_GAP = 64f
    private const val SIBLING_GAP = 16f
    private const val MAX_NODE_WIDTH = 360f
    private const val MIN_NODE_WIDTH = 96f
    private const val CHAR_WIDTH = 20f
    private const val NODE_PAD = 32f
    private const val NODE_HEIGHT = 56f
    private const val NOTE_NODE_HEIGHT = 76f

    /**
     * 计算思维导图的节点框与连线。
     *
     * 节点按深度从左到右分列，同层列宽取该层最宽节点；兄弟子树自上而下依次排布，
     * 父节点在其子树高度内居中。高度与宽度随内容增长，渲染器负责缩放进画布。
     */
    fun mindmap(root: MindmapNode, title: String? = null): MindmapLayout {
        val maxDepth = maxDepth(root)
        val maxWidthAtDepth = FloatArray(maxDepth + 1)
        collectMaxWidths(root, 1, maxWidthAtDepth)
        val xAt = FloatArray(maxDepth + 1)
        var left = PAD
        xAt[1] = left
        for (depth in 1 until maxDepth) {
            left += maxWidthAtDepth[depth] + LEVEL_GAP
            xAt[depth + 1] = left
        }
        val top = if (title.isNullOrEmpty()) TOP else TOP + TITLE_SPACE
        val nodes = ArrayList<MindmapBox>()
        val edges = ArrayList<MindmapEdge>()

        fun place(node: MindmapNode, depth: Int, subtreeTop: Float, parent: Int): Float {
            val nodeIndex = nodes.size
            nodes.add(MindmapBox(node.text, node.note, depth, 0f, 0f, 0f, 0f))
            if (parent >= 0) edges.add(MindmapEdge(parent, nodeIndex))
            var cursor = subtreeTop
            for (child in node.children) {
                val childHeight = place(child, depth + 1, cursor, nodeIndex)
                cursor += childHeight + SIBLING_GAP
            }
            val childrenHeight = if (node.children.isEmpty()) 0f else cursor - SIBLING_GAP - subtreeTop
            val boxHeight = if (node.note == null) NODE_HEIGHT else NOTE_NODE_HEIGHT
            val subtreeHeight = max(boxHeight, childrenHeight)
            val y = subtreeTop + (subtreeHeight - boxHeight) / 2f
            val width = nodeWidth(node)
            nodes[nodeIndex] = MindmapBox(node.text, node.note, depth, xAt[depth], y, width, boxHeight)
            return subtreeHeight
        }

        val totalHeight = place(root, 1, top, -1)
        val width = xAt[maxDepth] + maxWidthAtDepth[maxDepth] + PAD
        val height = top + totalHeight + PAD
        return MindmapLayout(width, height, nodes, edges)
    }

    private fun maxDepth(node: MindmapNode): Int {
        var deepest = 1
        for (child in node.children) {
            deepest = max(deepest, 1 + maxDepth(child))
        }
        return deepest
    }

    private fun collectMaxWidths(node: MindmapNode, depth: Int, widths: FloatArray) {
        widths[depth] = max(widths[depth], nodeWidth(node))
        for (child in node.children) collectMaxWidths(child, depth + 1, widths)
    }

    private fun nodeWidth(node: MindmapNode): Float {
        val chars = max(node.text.length, node.note?.length ?: 0)
        return min(MAX_NODE_WIDTH, max(MIN_NODE_WIDTH, chars * CHAR_WIDTH + NODE_PAD))
    }

    /**
     * 采样函数图：表达式按 x 范围等距采样，非有限结果处断开曲线；点列按原顺序成段。
     *
     * x 范围未给时：全部为点列则取点列的 x 最小与最大值（相等时向两侧各扩 1），
     * 否则取 `[-10, 10]`。y 范围未给时按全部有效点自动留 5% 边距。
     *
     * @throws FigureException 所有曲线在给定范围内都没有可绘制的有限点时。
     */
    fun plot(spec: PlotSpec): PlotSamples {
        val xRange = spec.xRange ?: defaultXRange(spec)
        val seriesOut = ArrayList<SampledPlotSeries>(spec.series.size)
        var yLow = Double.POSITIVE_INFINITY
        var yHigh = Double.NEGATIVE_INFINITY

        for (series in spec.series) {
            val segments = ArrayList<List<PlotPoint>>()
            if (series.expression != null) {
                val count = series.samples.coerceIn(FigureLimits.MIN_SAMPLES, FigureLimits.MAX_SAMPLES)
                var current = ArrayList<PlotPoint>()
                for (i in 0 until count) {
                    val x = if (count == 1) {
                        xRange.min
                    } else {
                        xRange.min + (xRange.max - xRange.min) * i.toDouble() / (count - 1).toDouble()
                    }
                    val y = series.expression.eval(x)
                    if (y == null) {
                        if (current.isNotEmpty()) {
                            segments.add(current)
                            current = ArrayList()
                        }
                    } else {
                        current.add(PlotPoint(x, y))
                        if (y < yLow) yLow = y
                        if (y > yHigh) yHigh = y
                    }
                }
                if (current.isNotEmpty()) segments.add(current)
            } else {
                val points = series.points.orEmpty()
                if (points.isNotEmpty()) {
                    for (point in points) {
                        if (point.y < yLow) yLow = point.y
                        if (point.y > yHigh) yHigh = point.y
                    }
                    segments.add(points)
                }
            }
            if (segments.isNotEmpty()) {
                seriesOut.add(SampledPlotSeries(series.label, segments, series.points != null))
            }
        }

        if (seriesOut.isEmpty() || !yLow.isFinite() || !yHigh.isFinite()) {
            throw FigureException(
                "E_INVALID_ARGUMENT",
                "plot 的曲线在给定范围内没有可绘制的点；请检查表达式定义域与 xRange 后重试。"
            )
        }
        val yRange = spec.yRange ?: run {
            if (yHigh - yLow < 1e-12) {
                AxisRange(yLow - 1.0, yHigh + 1.0)
            } else {
                val margin = (yHigh - yLow) * 0.05
                AxisRange(yLow - margin, yHigh + margin)
            }
        }
        return PlotSamples(xRange.min, xRange.max, yRange.min, yRange.max, seriesOut)
    }

    private fun defaultXRange(spec: PlotSpec): AxisRange {
        val hasExpression = spec.series.any { it.expression != null }
        if (hasExpression) return AxisRange(-10.0, 10.0)
        var low = Double.POSITIVE_INFINITY
        var high = Double.NEGATIVE_INFINITY
        for (series in spec.series) {
            for (point in series.points.orEmpty()) {
                if (point.x < low) low = point.x
                if (point.x > high) high = point.x
            }
        }
        if (!low.isFinite() || !high.isFinite()) return AxisRange(-10.0, 10.0)
        if (low == high) return AxisRange(low - 1.0, high + 1.0)
        return AxisRange(low, high)
    }
}
