package com.zmf.agent.core.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * 图示场景解析与校验（纯 Kotlin，不依赖 Android 界面）。
 *
 * 输入为模型给出的 `kind` 与 `spec`（已解析的 JSON 对象），输出为按图种建模的 [FigureScene]。
 * 所有失败以 [FigureException] 抛出：参数与语法问题用 `E_INVALID_ARGUMENT`，
 * 超过 [FigureLimits] 上限用 `E_TOO_LARGE`；说明文字给出字段位置与可修正的下一步。
 */
object FigureSpecParser {

    /** 解析并校验一个场景；[titleRaw] 为空或空白时视为无标题。 */
    fun parse(kindRaw: String, spec: JSONObject, titleRaw: String? = null): FigureScene {
        val kindText = kindRaw.trim()
        val kind = when (kindText) {
            "mindmap" -> FigureKind.MINDMAP
            "geometry" -> FigureKind.GEOMETRY
            "plot" -> FigureKind.PLOT
            else -> invalid(
                "kind 只能取 mindmap、geometry 或 plot，收到的是「" + kindText + "」；请修改 kind 后重试。"
            )
        }
        val title = titleRaw?.trim()?.takeIf { it.isNotEmpty() }
        if (title != null && title.length > FigureLimits.MAX_TITLE_CHARS) {
            tooLarge(
                "title 超过 " + FigureLimits.MAX_TITLE_CHARS + " 个字符上限；请缩短标题后重试。"
            )
        }
        val bytes = spec.toString().toByteArray(Charsets.UTF_8).size
        if (bytes > FigureLimits.MAX_JSON_BYTES) {
            tooLarge(
                "spec 的 JSON 有 " + bytes + " 字节，超过 32 KB 上限；请精简节点、图元或标签后重试。"
            )
        }
        val parsed = when (kind) {
            FigureKind.MINDMAP -> parseMindmap(spec)
            FigureKind.GEOMETRY -> parseGeometry(spec)
            FigureKind.PLOT -> parsePlot(spec)
        }
        return FigureScene(kind, title, parsed)
    }

    // ------------------------------------------------------------ 思维导图

    private fun parseMindmap(spec: JSONObject): MindmapSpec {
        val root = spec.optJSONObject("root")
            ?: invalid("spec.root 必须是节点对象；请按 {text, note?, children?} 填写根节点后重试。")
        var count = 0
        fun node(obj: JSONObject, depth: Int, where: String): MindmapNode {
            if (depth > FigureLimits.MAX_MINDMAP_DEPTH) {
                tooLarge(
                    where + " 位于第 " + depth + " 层，思维导图最多 " +
                        FigureLimits.MAX_MINDMAP_DEPTH + " 层；请减少层级后重试。"
                )
            }
            count++
            if (count > FigureLimits.MAX_ELEMENTS) {
                tooLarge(
                    "思维导图节点总数超过 " + FigureLimits.MAX_ELEMENTS +
                        " 个上限；请合并或删除部分节点后重试。"
                )
            }
            val text = obj.requireText("text", where)
            val note = obj.optionalText("note", where)
            val children = ArrayList<MindmapNode>()
            val rawChildren = obj.opt("children")
            if (rawChildren != null && rawChildren !== JSONObject.NULL) {
                if (rawChildren !is JSONArray) {
                    invalid(where + ".children 必须是节点数组；请改为数组或省略该键。")
                }
                for (i in 0 until rawChildren.length()) {
                    val child = rawChildren.optJSONObject(i)
                        ?: invalid(
                            where + ".children[" + i + "] 必须是节点对象；请按 {text, note?, children?} 填写。"
                        )
                    children.add(node(child, depth + 1, where + ".children[" + i + "]"))
                }
            }
            return MindmapNode(text, note, children)
        }
        return MindmapSpec(node(root, 1, "spec.root"))
    }

    // ------------------------------------------------------------ 几何图

    private fun parseGeometry(spec: JSONObject): GeometrySpec {
        val shapesArray = spec.optJSONArray("shapes")
            ?: invalid("spec.shapes 必须是图元数组；请提供至少一个图元后重试。")
        val labelsArray = spec.opt("labels")?.takeIf { it !== JSONObject.NULL }
        if (labelsArray != null && labelsArray !is JSONArray) {
            invalid("spec.labels 必须是 {x, y, text} 数组；请改为数组或省略该键。")
        }
        val labelCount = (labelsArray as? JSONArray)?.length() ?: 0
        val total = shapesArray.length() + labelCount
        if (total == 0) {
            invalid("geometry 至少需要一个图元；请在 spec.shapes 中添加点、线段、直线、圆、多边形、弧或角标记。")
        }
        if (total > FigureLimits.MAX_ELEMENTS) {
            tooLarge(
                "几何图图元与标签共 " + total + " 个，超过 " + FigureLimits.MAX_ELEMENTS +
                    " 个上限；请删除部分内容后重试。"
            )
        }
        val shapes = ArrayList<GeometryShape>(shapesArray.length())
        for (i in 0 until shapesArray.length()) {
            val item = shapesArray.optJSONObject(i)
                ?: invalid("spec.shapes[" + i + "] 必须是图元对象；请检查 type 与坐标字段。")
            shapes.add(parseShape(item, "spec.shapes[" + i + "]"))
        }
        val labels = ArrayList<GeoLabel>(labelCount)
        val labelsJson = labelsArray as? JSONArray ?: JSONArray()
        for (i in 0 until labelCount) {
            val item = labelsJson.optJSONObject(i)
                ?: invalid("spec.labels[" + i + "] 必须是 {x, y, text} 对象。")
            val where = "spec.labels[" + i + "]"
            labels.add(
                GeoLabel(
                    x = item.coord("x", where),
                    y = item.coord("y", where),
                    text = item.requireText("text", where)
                )
            )
        }
        return GeometrySpec(shapes, labels)
    }

    private fun parseShape(obj: JSONObject, where: String): GeometryShape {
        val type = obj.opt("type")?.takeIf { it is String } as? String
            ?: invalid(where + ".type 必须是字符串；可取 point、segment、line、circle、polygon、arc 或 angle。")
        return when (type.trim()) {
            "point" -> PointShape(
                x = obj.coord("x", where),
                y = obj.coord("y", where),
                label = obj.optionalText("label", where)
            )
            "segment" -> segmentLike(obj, where, line = false)
            "line" -> segmentLike(obj, where, line = true)
            "circle" -> {
                val r = obj.coord("r", where, allowZero = false)
                CircleShape(obj.coord("cx", where), obj.coord("cy", where), r)
            }
            "polygon" -> parsePolygon(obj, where)
            "arc" -> {
                val r = obj.coord("r", where, allowZero = false)
                val sweep = obj.requireNumber("sweepAngle", where).toFloat()
                if (sweep == 0f || kotlin.math.abs(sweep) > 360f) {
                    invalid(where + ".sweepAngle 必须是非零且绝对值不超过 360 的度数；请检查扫过角。")
                }
                ArcShape(
                    cx = obj.coord("cx", where),
                    cy = obj.coord("cy", where),
                    r = r,
                    startAngle = obj.requireNumber("startAngle", where).toFloat(),
                    sweepAngle = sweep
                )
            }
            "angle" -> parseAngle(obj, where)
            else -> invalid(
                where + ".type 取「" + type + "」不认识；可取 point、segment、line、circle、polygon、arc 或 angle。"
            )
        }
    }

    private fun segmentLike(obj: JSONObject, where: String, line: Boolean): GeometryShape {
        val x1 = obj.coord("x1", where)
        val y1 = obj.coord("y1", where)
        val x2 = obj.coord("x2", where)
        val y2 = obj.coord("y2", where)
        if (x1 == x2 && y1 == y2) {
            invalid(
                where + " 的两个端点重合；请把 " + (if (line) "line" else "segment") +
                    " 改为两个不同的点。"
            )
        }
        return if (line) LineShape(x1, y1, x2, y2) else SegmentShape(x1, y1, x2, y2)
    }

    private fun parsePolygon(obj: JSONObject, where: String): PolygonShape {
        val array = obj.optJSONArray("points")
            ?: invalid(where + ".points 必须是顶点数组；请提供至少 3 个 {x, y} 顶点。")
        if (array.length() < 3) {
            invalid(where + ".points 至少需要 3 个顶点；请补齐多边形顶点。")
        }
        if (array.length() > FigureLimits.MAX_ELEMENTS) {
            tooLarge(where + ".points 超过 " + FigureLimits.MAX_ELEMENTS + " 个顶点上限；请精简顶点后重试。")
        }
        val points = ArrayList<GeoPoint>(array.length())
        for (i in 0 until array.length()) {
            val p = array.optJSONObject(i)
                ?: invalid(where + ".points[" + i + "] 必须是 {x, y} 对象。")
            val pw = where + ".points[" + i + "]"
            points.add(GeoPoint(p.coord("x", pw), p.coord("y", pw)))
        }
        return PolygonShape(points)
    }

    private fun parseAngle(obj: JSONObject, where: String): AngleShape {
        fun point(key: String): GeoPoint {
            val p = obj.optJSONObject(key)
                ?: invalid(where + "." + key + " 必须是 {x, y} 对象；请提供顶点与两条射线上的点。")
            return GeoPoint(p.coord("x", where + "." + key), p.coord("y", where + "." + key))
        }
        val vertex = point("vertex")
        val from = point("from")
        val to = point("to")
        if ((from.x == vertex.x && from.y == vertex.y) || (to.x == vertex.x && to.y == vertex.y)) {
            invalid(where + " 的 from 或 to 与 vertex 重合；请把两条射线上的点放到顶点之外。")
        }
        return AngleShape(vertex, from, to, obj.optionalText("label", where))
    }

    // ------------------------------------------------------------ 函数图

    private fun parsePlot(spec: JSONObject): PlotSpec {
        val seriesArray = spec.optJSONArray("series")
            ?: invalid("spec.series 必须是数组；请提供至少一条表达式或点列曲线后重试。")
        if (seriesArray.length() == 0) {
            invalid("spec.series 至少需要一条曲线；请添加 expr 或 points 后重试。")
        }
        if (seriesArray.length() > FigureLimits.MAX_ELEMENTS) {
            tooLarge(
                "函数图曲线数量超过 " + FigureLimits.MAX_ELEMENTS + " 条上限；请减少曲线后重试。"
            )
        }
        val series = ArrayList<PlotSeries>(seriesArray.length())
        for (i in 0 until seriesArray.length()) {
            val item = seriesArray.optJSONObject(i)
                ?: invalid("spec.series[" + i + "] 必须是对象；请按 {expr?, points?, label?, samples?} 填写。")
            series.add(parseSeries(item, "spec.series[" + i + "]"))
        }
        return PlotSpec(
            series = series,
            xRange = parseAxisRange(spec, "xRange"),
            yRange = parseAxisRange(spec, "yRange")
        )
    }

    private fun parseSeries(obj: JSONObject, where: String): PlotSeries {
        val exprRaw = obj.opt("expr")
        val pointsRaw = obj.opt("points")
        val hasExpr = exprRaw != null && exprRaw !== JSONObject.NULL
        val hasPoints = pointsRaw != null && pointsRaw !== JSONObject.NULL
        if (hasExpr == hasPoints) {
            invalid(where + " 必须且只能提供 expr（表达式）或 points（点列）之一；请二选一后重试。")
        }
        val label = obj.optionalText("label", where)
        if (hasExpr) {
            if (exprRaw !is String) {
                invalid(where + ".expr 必须是字符串；请按关于 x 的表达式填写后重试。")
            }
            val source = exprRaw.trim()
            if (source.isEmpty()) {
                invalid(where + ".expr 不能为空；请填写关于 x 的表达式，例如 x^2。")
            }
            val compiled = try {
                FigureExpression.compile(source)
            } catch (e: FigureException) {
                throw FigureException(e.code, where + ".expr：" + (e.message ?: "表达式不合法"))
            }
            val samples = parseSamples(obj, where)
            return PlotSeries(
                expression = compiled,
                expressionSource = source,
                points = null,
                label = label,
                samples = samples
            )
        }
        if (pointsRaw !is JSONArray) {
            invalid(where + ".points 必须是 {x, y} 点数组；请改为数组或改用 expr。")
        }
        if (pointsRaw.length() == 0) {
            invalid(where + ".points 至少需要一个点；请补全点列后重试。")
        }
        if (pointsRaw.length() > FigureLimits.MAX_SAMPLES) {
            tooLarge(
                where + ".points 有 " + pointsRaw.length() + " 个点，超过每条 " +
                    FigureLimits.MAX_SAMPLES + " 点上限；请减少点数后重试。"
            )
        }
        val points = ArrayList<PlotPoint>(pointsRaw.length())
        for (j in 0 until pointsRaw.length()) {
            val p = pointsRaw.optJSONObject(j)
                ?: invalid(where + ".points[" + j + "] 必须是 {x, y} 对象。")
            val pw = where + ".points[" + j + "]"
            points.add(PlotPoint(p.requireNumber("x", pw), p.requireNumber("y", pw)))
        }
        return PlotSeries(expression = null, expressionSource = null, points = points, label = label)
    }

    private fun parseSamples(obj: JSONObject, where: String): Int {
        if (!obj.has("samples") || obj.isNull("samples")) return 200
        val value = obj.opt("samples")
        if (value !is Number) {
            invalid(where + ".samples 必须是整数；请填写 " + FigureLimits.MIN_SAMPLES + "–" +
                FigureLimits.MAX_SAMPLES + " 之间的采样点数。")
        }
        val d = value.toDouble()
        if (!d.isFinite() || d != kotlin.math.floor(d)) {
            invalid(where + ".samples 必须是整数；请填写 " + FigureLimits.MIN_SAMPLES + "–" +
                FigureLimits.MAX_SAMPLES + " 之间的采样点数。")
        }
        if (d > FigureLimits.MAX_SAMPLES) {
            tooLarge(
                where + ".samples 为 " + value + "，超过每条 " + FigureLimits.MAX_SAMPLES +
                    " 点的上限；请减小采样点数后重试。"
            )
        }
        if (d < FigureLimits.MIN_SAMPLES) {
            invalid(
                where + ".samples 至少为 " + FigureLimits.MIN_SAMPLES + "；请增大采样点数后重试。"
            )
        }
        return d.toInt()
    }

    private fun parseAxisRange(spec: JSONObject, key: String): AxisRange? {
        if (!spec.has(key) || spec.isNull(key)) return null
        val array = spec.opt(key)
        if (array !is JSONArray || array.length() != 2) {
            invalid("spec." + key + " 必须是 [最小值, 最大值] 两个数字的数组；请修改范围后重试。")
        }
        val values = ArrayList<Double>(2)
        for (i in 0..1) {
            val value = array.opt(i)
            if (value !is Number) {
                invalid("spec." + key + "[" + i + "] 必须是数字；请修改范围后重试。")
            }
            val d = value.toDouble()
            if (!d.isFinite()) {
                invalid("spec." + key + "[" + i + "] 必须是有限数字；请修改范围后重试。")
            }
            values.add(d)
        }
        if (values[0] >= values[1]) {
            invalid("spec." + key + " 的最小值必须小于最大值；请调整范围后重试。")
        }
        return AxisRange(values[0], values[1])
    }

    // ------------------------------------------------------------ 字段工具

    private fun invalid(message: String): Nothing =
        throw FigureException("E_INVALID_ARGUMENT", message)

    private fun tooLarge(message: String): Nothing =
        throw FigureException("E_TOO_LARGE", message)

    private fun JSONObject.requireNumber(key: String, where: String): Double {
        val value = opt(key)
        if (value !is Number) {
            invalid(where + "." + key + " 必须是数字；请检查该字段并修改后重试。")
        }
        val d = value.toDouble()
        if (!d.isFinite()) {
            invalid(where + "." + key + " 必须是有限数字；请检查该字段并修改后重试。")
        }
        return d
    }

    private fun JSONObject.requireText(key: String, where: String): String {
        val value = opt(key)
        if (value !is String) {
            invalid(where + "." + key + " 必须是字符串；请填写文字后重试。")
        }
        val text = value.trim()
        if (text.isEmpty()) {
            invalid(where + "." + key + " 不能为空；请填写文字后重试。")
        }
        if (text.length > FigureLimits.MAX_LABEL_CHARS) {
            tooLarge(
                where + "." + key + " 超过 " + FigureLimits.MAX_LABEL_CHARS +
                    " 个字符上限；请缩短标签后重试。"
            )
        }
        return text
    }

    private fun JSONObject.optionalText(key: String, where: String): String? {
        if (!has(key) || isNull(key)) return null
        val value = opt(key)
        if (value !is String) {
            invalid(where + "." + key + " 必须是字符串；请填写文字或省略该键。")
        }
        val text = value.trim()
        if (text.isEmpty()) return null
        if (text.length > FigureLimits.MAX_LABEL_CHARS) {
            tooLarge(
                where + "." + key + " 超过 " + FigureLimits.MAX_LABEL_CHARS +
                    " 个字符上限；请缩短标签后重试。"
            )
        }
        return text
    }

    /** 几何坐标：必须是 0–1000 的归一化值；[allowZero] 为 false 时还要求大于 0（半径）。 */
    private fun JSONObject.coord(key: String, where: String, allowZero: Boolean = true): Float {
        val d = requireNumber(key, where)
        val min = if (allowZero) 0.0 else 0.0
        if (d < min || d > 1000.0 || (!allowZero && d == 0.0)) {
            invalid(
                where + "." + key + " 为 " + d + "，超出 0–1000 的归一化范围" +
                    (if (allowZero) "" else "或不是正数") + "；请按 0–1000 坐标重新填写。"
            )
        }
        return d.toFloat()
    }
}
