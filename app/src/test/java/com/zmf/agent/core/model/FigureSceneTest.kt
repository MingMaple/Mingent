package com.zmf.agent.core.model

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 图示场景解析、限制与表达式求值的单元测试。
 *
 * 覆盖：三种 kind 的字段与默认值、各项上限的错误码、格式错误表达式的拒绝，
 * 以及白名单表达式的求值与定义域外结果。
 */
class FigureSceneTest {

    private fun expectCode(code: String, block: () -> Unit) {
        try {
            block()
            fail("应当抛出 FigureException(" + code + ")")
        } catch (e: FigureException) {
            assertEquals(e.message, code, e.code)
            assertFalse(e.message.isNullOrBlank())
        }
    }

    private fun mindmapSpec(): JSONObject = JSONObject().put(
        "root",
        JSONObject()
            .put("text", "分数除法")
            .put(
                "children",
                JSONArray()
                    .put(JSONObject().put("text", "意义"))
                    .put(JSONObject().put("text", "计算法则").put("note", "除以一个数等于乘它的倒数"))
            )
    )

    private fun geometrySpec(): JSONObject = JSONObject()
        .put("shapes", JSONArray()
            .put(JSONObject().put("type", "point").put("x", 100).put("y", 200).put("label", "A"))
            .put(JSONObject().put("type", "segment").put("x1", 0).put("y1", 0).put("x2", 1000).put("y2", 1000))
            .put(JSONObject().put("type", "line").put("x1", 200).put("y1", 300).put("x2", 800).put("y2", 600))
            .put(JSONObject().put("type", "circle").put("cx", 500).put("cy", 500).put("r", 200))
            .put(JSONObject().put("type", "polygon").put("points", JSONArray()
                .put(JSONObject().put("x", 100).put("y", 100))
                .put(JSONObject().put("x", 300).put("y", 100))
                .put(JSONObject().put("x", 200).put("y", 300))))
            .put(JSONObject().put("type", "arc").put("cx", 500).put("cy", 500).put("r", 300)
                .put("startAngle", 0).put("sweepAngle", 90))
            .put(JSONObject().put("type", "angle").put("vertex", JSONObject().put("x", 100).put("y", 100))
                .put("from", JSONObject().put("x", 300).put("y", 100))
                .put("to", JSONObject().put("x", 100).put("y", 300))))
        .put("labels", JSONArray().put(JSONObject().put("x", 500).put("y", 50).put("text", "图形")))

    @Test
    fun `valid mindmap parses tree and title`() {
        val scene = FigureSpecParser.parse("mindmap", mindmapSpec(), " 分数除法 ")
        assertEquals(FigureKind.MINDMAP, scene.kind)
        assertEquals("分数除法", scene.title)
        val spec = scene.spec as MindmapSpec
        assertEquals("分数除法", spec.root.text)
        assertEquals(2, spec.root.children.size)
        assertEquals("除以一个数等于乘它的倒数", spec.root.children[1].note)
    }

    @Test
    fun `unknown kind is rejected with invalid argument`() {
        expectCode("E_INVALID_ARGUMENT") {
            FigureSpecParser.parse("diagram", mindmapSpec())
        }
    }

    @Test
    fun `mindmap depth over four and node count over eighty are too large`() {
        var deep = JSONObject().put("text", "第5层")
        for (depth in 4 downTo 1) deep = JSONObject().put("text", "第" + depth + "层").put("children", JSONArray().put(deep))
        expectCode("E_TOO_LARGE") {
            FigureSpecParser.parse("mindmap", JSONObject().put("root", deep))
        }

        val children = JSONArray()
        for (i in 0 until FigureLimits.MAX_ELEMENTS) {
            children.put(JSONObject().put("text", "节点" + i))
        }
        val wide = JSONObject().put("root", JSONObject().put("text", "根").put("children", children))
        expectCode("E_TOO_LARGE") {
            FigureSpecParser.parse("mindmap", wide)
        }
    }

    @Test
    fun `label over forty chars and json over 32 kb are too large`() {
        val longLabel = "标".repeat(FigureLimits.MAX_LABEL_CHARS + 1)
        expectCode("E_TOO_LARGE") {
            FigureSpecParser.parse(
                "mindmap",
                JSONObject().put("root", JSONObject().put("text", longLabel))
            )
        }
        val huge = mindmapSpec().put("padding", "x".repeat(FigureLimits.MAX_JSON_BYTES))
        expectCode("E_TOO_LARGE") {
            FigureSpecParser.parse("mindmap", huge)
        }
    }

    @Test
    fun `geometry parses all shapes and rejects out of range coordinates`() {
        val geometry = FigureSpecParser.parse("geometry", geometrySpec()).spec as GeometrySpec
        assertEquals(7, geometry.shapes.size)
        assertEquals(1, geometry.labels.size)
        assertTrue(geometry.shapes[0] is PointShape)
        assertTrue(geometry.shapes[6] is AngleShape)

        val bad = geometrySpec()
        bad.getJSONArray("shapes").optJSONObject(0)!!.put("x", 1001)
        expectCode("E_INVALID_ARGUMENT") {
            FigureSpecParser.parse("geometry", bad)
        }
    }

    @Test
    fun `geometry rejects unknown shape type and count over eighty`() {
        val unknown = JSONObject().put("shapes", JSONArray().put(JSONObject().put("type", "star")))
        expectCode("E_INVALID_ARGUMENT") {
            FigureSpecParser.parse("geometry", unknown)
        }
        val shapes = JSONArray()
        for (i in 0..FigureLimits.MAX_ELEMENTS) {
            shapes.put(JSONObject().put("type", "point").put("x", 1).put("y", 1))
        }
        expectCode("E_TOO_LARGE") {
            FigureSpecParser.parse("geometry", JSONObject().put("shapes", shapes))
        }
    }

    @Test
    fun `plot parses expression and point series with ranges`() {
        val spec = JSONObject()
            .put("series", JSONArray()
                .put(JSONObject().put("expr", "sin(x)").put("samples", 100).put("label", "正弦"))
                .put(JSONObject().put("points", JSONArray()
                    .put(JSONObject().put("x", 0).put("y", 0))
                    .put(JSONObject().put("x", 1).put("y", 2)))))
            .put("xRange", JSONArray().put(-3.0).put(3.0))
            .put("yRange", JSONArray().put(-2.0).put(2.0))
        val plot = FigureSpecParser.parse("plot", spec).spec as PlotSpec
        assertEquals(2, plot.series.size)
        assertEquals(100, plot.series[0].samples)
        assertNotNull(plot.series[0].expression)
        assertNull(plot.series[0].points)
        assertEquals(2, plot.series[1].points!!.size)
        assertEquals(3.0, plot.xRange!!.max, 0.0)
        assertEquals(-2.0, plot.yRange!!.min, 0.0)
    }

    @Test
    fun `plot rejects invalid expressions, sample counts and series shapes`() {
        fun plot(series: JSONObject): JSONObject = JSONObject().put("series", JSONArray().put(series))

        expectCode("E_INVALID_ARGUMENT") {
            FigureSpecParser.parse("plot", plot(JSONObject().put("expr", "foo(x)")))
        }
        expectCode("E_INVALID_ARGUMENT") {
            FigureSpecParser.parse("plot", plot(JSONObject().put("expr", "y + 1")))
        }
        expectCode("E_INVALID_ARGUMENT") {
            FigureSpecParser.parse("plot", plot(JSONObject().put("expr", "x; import os")))
        }
        expectCode("E_INVALID_ARGUMENT") {
            FigureSpecParser.parse("plot", plot(JSONObject().put("expr", "x^2").put("samples", 1)))
        }
        expectCode("E_TOO_LARGE") {
            FigureSpecParser.parse("plot", plot(JSONObject().put("expr", "x^2").put("samples", 401)))
        }
        expectCode("E_INVALID_ARGUMENT") {
            FigureSpecParser.parse(
                "plot",
                plot(JSONObject().put("expr", "x").put("points", JSONArray().put(JSONObject().put("x", 1).put("y", 1))))
            )
        }
        expectCode("E_INVALID_ARGUMENT") {
            FigureSpecParser.parse("plot", plot(JSONObject().put("samples", 10)))
        }
        expectCode("E_TOO_LARGE") {
            val points = JSONArray()
            for (i in 0..FigureLimits.MAX_SAMPLES) {
                points.put(JSONObject().put("x", i).put("y", i))
            }
            FigureSpecParser.parse("plot", plot(JSONObject().put("points", points)))
        }
        expectCode("E_INVALID_ARGUMENT") {
            FigureSpecParser.parse(
                "plot",
                plot(JSONObject().put("expr", "x")).put("xRange", JSONArray().put(2).put(2))
            )
        }
    }

    @Test
    fun `expression precedence and whitelist evaluate as expected`() {
        assertEquals(9.0, FigureExpression.compile("x^2").eval(3.0)!!, 1e-12)
        assertEquals(-9.0, FigureExpression.compile("-x^2").eval(3.0)!!, 1e-12)
        assertEquals(512.0, FigureExpression.compile("2^3^2").eval(0.0)!!, 1e-12)
        assertEquals(-6.0, FigureExpression.compile("2*-3").eval(0.0)!!, 1e-12)
        assertEquals(1.0, FigureExpression.compile("sin(pi/2)").eval(0.0)!!, 1e-12)
        assertEquals(1.0, FigureExpression.compile("log(e)").eval(0.0)!!, 1e-12)
        assertEquals(3.0, FigureExpression.compile("sqrt(abs(-9))").eval(0.0)!!, 1e-12)
        assertEquals(2.5, FigureExpression.compile("x/2 + 1").eval(3.0)!!, 1e-12)
    }

    @Test
    fun `expression rejects non finite results instead of returning them`() {
        assertNull(FigureExpression.compile("1/x").eval(0.0))
        assertNull(FigureExpression.compile("sqrt(x)").eval(-1.0))
        assertNull(FigureExpression.compile("log(x)").eval(0.0))
    }

    @Test
    fun `expression rejects unknown names and excessive nesting`() {
        expectCode("E_INVALID_ARGUMENT") { FigureExpression.compile("y + 1") }
        expectCode("E_INVALID_ARGUMENT") { FigureExpression.compile("evil(1)") }
        expectCode("E_INVALID_ARGUMENT") { FigureExpression.compile("x.toString()") }
        expectCode("E_INVALID_ARGUMENT") { FigureExpression.compile("2x") }
        expectCode("E_INVALID_ARGUMENT") { FigureExpression.compile("2(x+1)") }
        expectCode("E_INVALID_ARGUMENT") { FigureExpression.compile("sin x") }
        expectCode("E_INVALID_ARGUMENT") { FigureExpression.compile("x sin(x)") }
        val deep = "(".repeat(40) + "x" + ")".repeat(40)
        expectCode("E_TOO_LARGE") { FigureExpression.compile(deep) }
    }

    @Test
    fun `figures stay out of image lists on the message model`() {
        val ref = FigureRef(source = "figures/a.figure.json", image = "figures/a.png", title = "图")
        val message = ChatMessage(role = "assistant", content = "看图", figures = listOf(ref))
        assertEquals(listOf(ref), message.figures)
        assertTrue(message.images.isEmpty())
        assertTrue(message.imageDataUrls.isEmpty())
        assertTrue(message.imageOffload.isEmpty())
        assertTrue(message.imageMeta.isEmpty())
    }
}
