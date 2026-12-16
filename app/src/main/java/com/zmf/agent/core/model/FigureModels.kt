package com.zmf.agent.core.model

/**
 * 回复内图示的数据模型与限制。
 *
 * 图示由模型给出结构化场景，应用负责校验、布局与渲染；[FigureScene] 只描述内容，
 * 不含颜色、字体与画布尺寸。PNG 由 [FigureRef.image] 指向的工作区文件承载。
 */
object FigureLimits {

    /** 场景 JSON（spec）的 UTF-8 字节上限。 */
    const val MAX_JSON_BYTES = 32 * 1024

    /** 节点或图元（含几何标签）的总数上限。 */
    const val MAX_ELEMENTS = 80

    /** 思维导图允许的最大层数（根节点为第 1 层）。 */
    const val MAX_MINDMAP_DEPTH = 4

    /** 单个标签（节点文字、说明、几何标签、曲线标签）的字符上限。 */
    const val MAX_LABEL_CHARS = 40

    /** 图示标题的字符上限。 */
    const val MAX_TITLE_CHARS = 80

    /** 每条函数曲线的采样点数上限。 */
    const val MAX_SAMPLES = 400

    /** 每条函数曲线的采样点数下限。 */
    const val MIN_SAMPLES = 2

    /** 输出 PNG 长边的最小像素数。 */
    const val MIN_PNG_LONG_EDGE = 640

    /** 输出 PNG 长边的最大像素数。 */
    const val MAX_PNG_LONG_EDGE = 2048

    /** 输出 PNG 的字节上限。 */
    const val MAX_PNG_BYTES = 4 * 1024 * 1024

    /** 白名单表达式的嵌套深度上限。 */
    const val MAX_EXPRESSION_DEPTH = 32
}

/**
 * 图示场景解析或校验失败。
 *
 * [code] 直接取工具错误码（`E_INVALID_ARGUMENT` 或 `E_TOO_LARGE`），
 * [message] 为中文可修正说明，工具回执格式为 `[code] message`。
 */
class FigureException(val code: String, message: String) : Exception(message)

/**
 * 一条消息引用的图示。
 *
 * [source] 是场景源 JSON 的工作区相对路径，[image] 是渲染出的 PNG 工作区相对路径，
 * [title] 为可选标题。两者只存路径，不存图片字节或 base64。
 */
data class FigureRef(val source: String, val image: String, val title: String? = null)

/** 渲染结果：PNG 字节与像素尺寸；由 [com.zmf.agent.capability.port.FigureRender] 返回。 */
class FigureRendered(val width: Int, val height: Int, val png: ByteArray)

/** 图种。`wire` 为模型参数与源 JSON 中的取值。 */
enum class FigureKind(val wire: String) {
    MINDMAP("mindmap"),
    GEOMETRY("geometry"),
    PLOT("plot")
}

/** 一个已校验的图示场景：图种、可选标题与按图种分别建模的内容。 */
data class FigureScene(val kind: FigureKind, val title: String?, val spec: FigureSpec)

/** 场景内容的公共接口，由三种图种各自的规格实现。 */
sealed interface FigureSpec

/** 思维导图规格：模型只给树结构，坐标由 [FigureLayouts.mindmap] 计算。 */
data class MindmapSpec(val root: MindmapNode) : FigureSpec

/** 思维导图节点；[note] 为一行简短说明，[children] 为子节点。 */
data class MindmapNode(
    val text: String,
    val note: String? = null,
    val children: List<MindmapNode> = emptyList()
)

/** 几何图规格：图元与自由标签的坐标都是 0–1000 的归一化值（y 轴向上）。 */
data class GeometrySpec(
    val shapes: List<GeometryShape>,
    val labels: List<GeoLabel>
) : FigureSpec

/** 几何图元：点、线段、直线、圆、多边形、弧与角标记。 */
sealed interface GeometryShape

/** 归一化平面坐标（0–1000）。 */
data class GeoPoint(val x: Float, val y: Float)

/** 点；[label] 为可选的名称标签。 */
data class PointShape(val x: Float, val y: Float, val label: String? = null) : GeometryShape

/** 线段，两个端点不得重合。 */
data class SegmentShape(
    val x1: Float, val y1: Float, val x2: Float, val y2: Float
) : GeometryShape

/** 直线：过给定两点并向画布边界延伸。 */
data class LineShape(
    val x1: Float, val y1: Float, val x2: Float, val y2: Float
) : GeometryShape

/** 圆；[r] 同样按 0–1000 归一化。 */
data class CircleShape(val cx: Float, val cy: Float, val r: Float) : GeometryShape

/** 多边形；至少 3 个顶点。 */
data class PolygonShape(val points: List<GeoPoint>) : GeometryShape

/** 圆弧：圆心、半径、起始角与扫过角，单位为度，正角为逆时针。 */
data class ArcShape(
    val cx: Float, val cy: Float, val r: Float,
    val startAngle: Float, val sweepAngle: Float
) : GeometryShape

/** 角标记：以 [vertex] 为顶点、两条射线分别指向 [from] 与 [to]；直角自动画方角。 */
data class AngleShape(
    val vertex: GeoPoint, val from: GeoPoint, val to: GeoPoint, val label: String? = null
) : GeometryShape

/** 几何图上的自由文字标签。 */
data class GeoLabel(val x: Float, val y: Float, val text: String)

/** 一条坐标轴范围，要求 [min] 小于 [max]。 */
data class AxisRange(val min: Double, val max: Double)

/** 函数图规格：一个或多个曲线系列，可给 x 轴与 y 轴范围。 */
data class PlotSpec(
    val series: List<PlotSeries>,
    val xRange: AxisRange? = null,
    val yRange: AxisRange? = null
) : FigureSpec

/** 函数图的一个数据点。 */
data class PlotPoint(val x: Double, val y: Double)

/**
 * 函数图的一个系列：或为白名单表达式（[expression]），或为点列（[points]），二者只取其一。
 *
 * [samples] 仅对表达式有效，表示在 x 轴范围内的采样点数。
 */
data class PlotSeries(
    val expression: CompiledFigureExpression? = null,
    val expressionSource: String? = null,
    val points: List<PlotPoint>? = null,
    val label: String? = null,
    val samples: Int = 200
)
