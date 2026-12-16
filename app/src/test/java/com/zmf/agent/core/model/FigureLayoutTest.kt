package com.zmf.agent.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 图示的纯 Kotlin 计算：思维导图布局与函数图采样。
 *
 * 覆盖确定性（同输入两次结果一致）、节点/连线数量与坐标单调性、采样点数上限、
 * 非有限点断开以及全无有效点时的参数错误码。
 */
class FigureLayoutTest {

    private fun sampleMindmap(): MindmapNode = MindmapNode(
        text = "分数除法",
        children = listOf(
            MindmapNode("意义", children = listOf(MindmapNode("已知总量与份数"))),
            MindmapNode("计算法则", note = "除以一个数等于乘它的倒数", children = listOf(
                MindmapNode("约分"),
                MindmapNode("倒数")
            ))
        )
    )

    @Test
    fun `mindmap layout is deterministic and connects parents to children`() {
        val first = FigureLayouts.mindmap(sampleMindmap(), "分数除法")
        val second = FigureLayouts.mindmap(sampleMindmap(), "分数除法")
        assertEquals(first, second)
        assertEquals(6, first.nodes.size)
        assertEquals(5, first.edges.size)
        assertTrue(first.width > 0f)
        assertTrue(first.height > 0f)
        first.nodes.forEach { box ->
            assertTrue(box.x >= 0f && box.y >= 0f)
            assertTrue(box.width > 0f && box.height > 0f)
        }
        // 子节点在父节点右侧
        for (edge in first.edges) {
            val parent = first.nodes[edge.from]
            val child = first.nodes[edge.to]
            assertTrue("子节点应在父节点右侧", child.x > parent.x)
            assertTrue(child.depth == parent.depth + 1)
        }
    }

    @Test
    fun `mindmap title reserves vertical space and layout stays finite`() {
        val plain = FigureLayouts.mindmap(sampleMindmap(), null)
        val titled = FigureLayouts.mindmap(sampleMindmap(), "标题")
        assertTrue(titled.height > plain.height)
        assertTrue(firstNodesFinite(titled))
    }

    private fun firstNodesFinite(layout: MindmapLayout): Boolean =
        layout.nodes.all { it.x.isFinite() && it.y.isFinite() && it.width.isFinite() && it.height.isFinite() }

    @Test
    fun `plot samples expression at requested count and computes y range`() {
        val spec = PlotSpec(
            series = listOf(PlotSeries(
                expression = FigureExpression.compile("x^2"),
                expressionSource = "x^2",
                samples = 5
            )),
            xRange = AxisRange(-2.0, 2.0)
        )
        val first = FigureLayouts.plot(spec)
        val second = FigureLayouts.plot(spec)
        assertEquals(first, second)
        assertEquals(1, first.series.size)
        val segment = first.series[0].segments.single()
        assertEquals(5, segment.size)
        assertEquals(-2.0, segment[0].x, 1e-12)
        assertEquals(4.0, segment[0].y, 1e-12)
        assertEquals(0.0, segment[2].y, 1e-12)
        assertEquals(4.0, segment[4].y, 1e-12)
        assertTrue(first.yMax > 4.0)
        assertTrue(first.yMin < 0.0)
    }

    @Test
    fun `plot breaks curve at non finite points`() {
        val spec = PlotSpec(
            series = listOf(PlotSeries(
                expression = FigureExpression.compile("1/x"),
                expressionSource = "1/x",
                samples = 3
            )),
            xRange = AxisRange(-1.0, 1.0)
        )
        val samples = FigureLayouts.plot(spec)
        assertEquals(2, samples.series[0].segments.size)
        val points = samples.series[0].segments.flatten()
        assertEquals(2, points.size)
        points.forEach { assertTrue(it.y.isFinite()) }
    }

    @Test
    fun `plot derives x range from points and rejects empty result`() {
        val spec = PlotSpec(
            series = listOf(PlotSeries(points = listOf(PlotPoint(1.0, 2.0), PlotPoint(3.0, 4.0))))
        )
        val samples = FigureLayouts.plot(spec)
        assertEquals(1.0, samples.xMin, 0.0)
        assertEquals(3.0, samples.xMax, 0.0)
        assertTrue(samples.series[0].isPoints)
        val segment = samples.series[0].segments.single()
        assertEquals(2, segment.size)

        val empty = PlotSpec(
            series = listOf(PlotSeries(
                expression = FigureExpression.compile("sqrt(x)"),
                expressionSource = "sqrt(x)",
                samples = 10
            )),
            xRange = AxisRange(-4.0, -1.0)
        )
        try {
            FigureLayouts.plot(empty)
            fail("没有有效点时应当拒绝")
        } catch (e: FigureException) {
            assertEquals("E_INVALID_ARGUMENT", e.code)
            assertNotNull(e.message)
        }
    }

    @Test
    fun `plot expression count is capped by parser and mapped to finite pixels`() {
        val spec = PlotSpec(
            series = listOf(PlotSeries(
                expression = FigureExpression.compile("(x^3 - 2*x)/3"),
                expressionSource = "(x^3 - 2*x)/3",
                samples = 400
            ))
        )
        val samples = FigureLayouts.plot(spec)
        assertEquals(400, samples.series[0].segments.sumOf { it.size })
        assertTrue(samples.series[0].segments.all { seg -> seg.all { it.x.isFinite() && it.y.isFinite() } })
        assertFalse(samples.yMin >= samples.yMax)
    }
}
