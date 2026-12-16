package com.zmf.agent.uikit.icons

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/**
 * DSH 图标源里的几枚：加号（IconPlus）、列表 + 笔（IconListPen），以及侧边栏工作区分组用的文件夹。
 *
 * 规范沿用原图：viewBox 16×16、线宽 1，stroke 与 fill 均使用 currentColor。
 * 取色统一为 SolidColor(Color.Black)，实际颜色由调用方 Icon(tint = ...) 决定；
 * 深浅色主题复用同一形状，无需各绘一套。
 */

/** 统一 builder：16×16 画布，尺寸同为 16dp，与图标源一一对应。 */
private fun dshIcon(): ImageVector.Builder = ImageVector.Builder(
    defaultWidth = 16.dp,
    defaultHeight = 16.dp,
    viewportWidth = 16f,
    viewportHeight = 16f
)

/**
 * 只描边、不填色的路径；端点 / 拐角都收圆。
 * 线宽作为参数：文件夹这类分组标题图标需略粗于细线图标以保持视觉分量，默认仍为 1。
 */
private fun ImageVector.Builder.strokePath(data: String, width: Float = 1f) = addPath(
    pathData = addPathNodes(data),
    fill = null,
    stroke = SolidColor(Color.Black),
    strokeLineWidth = width,
    strokeLineCap = StrokeCap.Round,
    strokeLineJoin = StrokeJoin.Round
)

/** 只填色、不描边的路径。 */
private fun ImageVector.Builder.fillPath(data: String) = addPath(
    pathData = addPathNodes(data),
    fill = SolidColor(Color.Black),
    stroke = null,
    strokeLineWidth = 1f,
    strokeLineCap = StrokeCap.Round,
    strokeLineJoin = StrokeJoin.Round
)

/** 加号：两条 stroke，可直接识别为「添加」。 */
val PlusIcon: ImageVector = dshIcon().apply {
    strokePath("M8 2V14")
    strokePath("M2 8H14")
}.build()

/**
 * 换行：顶行整行，第二行在右端折返并向左回收，末端一个左向箭头。
 *
 * 规格与 DSH 图标源一致：16 网格、线宽 1、端点与拐角均为圆角。
 * 只画一种形态——开关是否开启由按钮底色与图标不透明度表达，
 * 不再切换两套图形：两种形状并置时容易被读成两个不同的动作。
 */
val WrapIcon: ImageVector = dshIcon().apply {
    strokePath("M2.4 3.9H13.6")
    strokePath("M2.4 8.1H9.4")
    strokePath("M9.4 8.1C12.6 8.1 12.6 12.3 9.4 12.3H5.2")
    strokePath("M7.0 10.5L5.2 12.3L7.0 14.1")
}.build()

/**
 * 取消换行：三行全部直通右端，中间一行末端带右向箭头。
 *
 * 与 [WrapIcon] 同一规格（16 网格、线宽 1），两枚并置时形状差异明确：
 * 折返箭头表示「折到下一行」，右向箭头表示「不折、向右延伸」。
 * 工具栏按当前状态显示其中一枚：未换行时显示 [WrapIcon]，已换行时显示本图。
 */
val UnwrapIcon: ImageVector = dshIcon().apply {
    strokePath("M2.4 3.9H13.6")
    strokePath("M2.4 8.1H10.2")
    strokePath("M8.8 6.7L10.2 8.1L8.8 9.5")
    strokePath("M2.4 12.3H13.6")
}.build()

/**
 * IconListPen（列表 + 笔）：前两条 stroke 是列表里的两行字，
 * 后三条 fill 分别为纸片外框、笔身与笔尖，组合后表示「查看清单并记录」。
 */
val PlanIcon: ImageVector = dshIcon().apply {
    strokePath("M4.9375 5.90295H11.0625")
    strokePath("M4.9375 9.02991H8.27841")
    fillPath(
        "M12.5 1.32617C13.3039 1.32617 14 1.95171 14 2.77637V7.61328L13 8.68164V2.77637" +
            "C13 2.55186 12.8007 2.32617 12.5 2.32617H3.5C3.1993 2.32617 3 2.55186 3 2.77637" +
            "V13.2246C3.00044 13.4489 3.19963 13.6738 3.5 13.6738H8.32812L7.39258 14.6738H3.5" +
            "C2.69637 14.6738 2.00042 14.0489 2 13.2246V2.77637C2 1.95171 2.69613 1.32617 3.5 1.32617H12.5Z"
    )
    fillPath(
        "M8.97212 14.3693C9.17511 14.5723 9.37811 14.7753 9.5811 14.9783C9.67012 14.8953 " +
            "9.75914 14.8123 9.84815 14.7293C11.4505 13.2352 13.0528 11.7411 14.6551 10.247" +
            "C14.7441 10.164 14.8331 10.081 14.9221 9.99803C14.5989 9.6748 14.2756 9.35157 " +
            "13.9524 9.02834C13.8694 9.11736 13.7864 9.20637 13.7034 9.29539C12.2093 10.8977 " +
            "10.7152 12.5 9.22113 14.1023C9.13813 14.1913 9.05513 14.2803 8.97212 14.3693Z"
    )
    fillPath(
        "M11.6323 13.7841C11.6323 14.0395 11.6323 14.295 11.6323 14.5504C11.6812 14.5523 " +
            "11.7301 14.5543 11.779 14.5562C12.659 14.5913 13.539 14.6263 14.419 14.6614" +
            "C14.4679 14.6633 14.5168 14.6653 14.5657 14.6672C14.5657 14.3339 14.5657 14.0006 " +
            "14.5657 13.6672C14.5168 13.6692 14.4679 13.6711 14.419 13.6731C13.539 13.7081 " +
            "12.659 13.7432 11.779 13.7783C11.7301 13.7802 11.6812 13.7821 11.6323 13.7841Z"
    )
}.build()

/**
 * 工作区分组用的文件夹：圆角外框与顶部小盖（左半段为平顶，经一道斜边落至右半段顶部），纯描边。
 *
 * 线宽取 1.4 而不是 1：该图标与 14sp 半粗工作区名并排，线宽更细会弱于文字，
 * 无法体现分组层级。viewBox 仍为 16×16，使用同一套 builder，颜色仍交由调用方 tint。
 */
val FolderIcon: ImageVector = dshIcon().apply {
    strokePath(
        "M1.4 10.8V5.0C1.4 4.3 1.9 3.8 2.6 3.8H5.4L6.9 5.2H13.4C14.1 5.2 14.6 5.7 14.6 6.4" +
            "V10.8C14.6 11.5 14.1 12.0 13.4 12.0H2.6C1.9 12.0 1.4 11.5 1.4 10.8Z",
        width = 1.4f
    )
}.build()

/**
 * 关闭：两条交叉的斜线，16 网格。
 *
 * 线宽取 1.3 而不是 1：这枚图标在浮层标题行以 14dp 呈现，按 16 网格等比缩到 0.875 倍后
 * 1 的线宽只剩约 0.88dp，在浅底上偏细；1.3 缩后仍接近 1.1dp，与相邻 12sp 标题的分量相当。
 */
val CloseIcon: ImageVector = dshIcon().apply {
    strokePath("M3.6 3.6L12.4 12.4", width = 1.3f)
    strokePath("M12.4 3.6L3.6 12.4", width = 1.3f)
}.build()

/**
 * 向左的返回箭头：一横 + 一个左向箭头头部，16 网格。
 *
 * 只取「←」这一种形态，不画外圈：本工程里返回一律用箭头，不用「‹」文字符，
 * 文字符在 13sp 上会随字号缩放而变形。
 */
val ArrowLeftIcon: ImageVector = dshIcon().apply {
    strokePath("M12.6 8H3.6", width = 1.3f)
    strokePath("M7.0 4.4L3.4 8L7.0 11.6", width = 1.3f)
}.build()

/**
 * 向下的折角：两笔 V 形，用于「点开有列表」的按键尾部。
 *
 * 线宽 1.2：它常与 12sp 文字同一行，过粗会抢字，过细在浅底上几乎看不见。
 */
val ChevronDownIcon: ImageVector = dshIcon().apply {
    strokePath("M4.0 6.4L8 10.4L12 6.4", width = 1.2f)
}.build()

/**
 * 24×24 网格的一套：抽屉中「主页 / 终端 / 设置」三行，以及其他页面的界面骨架图标。
 *
 * 规范与上述 16 网格图标一致（仅描边、端点与拐角圆角、SolidColor 黑、实际颜色交由 Icon(tint)），
 * 仅网格改为 24、线宽统一为 1.8：这三枚需与 16sp 正文并排，线宽过细会显得单薄。
 */
private fun saltIcon24(): ImageVector.Builder = ImageVector.Builder(
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f
)

/** 24 网格上的统一线宽。 */
private const val ICON_STROKE = 1.8f

/** 8 齿齿轮的外轮廓：24 网格、中心 (12,12)，外径 9.3、齿根 7.0、内孔 3.3。 */
private const val GEAR_OUTLINE =
    "M10.71 2.79L13.29 2.79L13.69 5.21L15.61 6.00L17.60 4.57L19.43 6.40L18.00 8.39" +
        "L18.79 10.31L21.21 10.71L21.21 13.29L18.79 13.69L18.00 15.61L19.43 17.60" +
        "L17.60 19.43L15.61 18.00L13.69 18.79L13.29 21.21L10.71 21.21L10.31 18.79" +
        "L8.39 18.00L6.40 19.43L4.57 17.60L6.00 15.61L5.21 13.69L2.79 13.29L2.79 10.71" +
        "L5.21 10.31L6.00 8.39L4.57 6.40L6.40 4.57L8.39 6.00L10.31 5.21Z"

/** 齿轮的内孔：半径 3.3 的圆，由四段三次贝塞尔曲线构成（矢量路径中对齐更容易）。 */
private const val GEAR_HUB =
    "M12 8.7C13.82 8.7 15.3 10.18 15.3 12C15.3 13.82 13.82 15.3 12 15.3" +
        "C10.18 15.3 8.7 13.82 8.7 12C8.7 10.18 10.18 8.7 12 8.7Z"

/**
 * 抽屉三行（主页 / 终端 / 设置）用的三枚图标：24 网格线稿，同一套线宽与圆角。
 *
 * 置于 object 中便于调用方识别「这三枚属于同一套」，也避免在文件中新增多个同级 val。
 */
object DshIcons {

    /** 终端：圆角方框内含一个「>」，尾部带一小段下划线，表示一行命令行。 */
    val Terminal: ImageVector = saltIcon24().apply {
        strokePath(
            "M6.4 3.6C4.8 3.6 3.6 4.8 3.6 6.4V17.6C3.6 19.2 4.8 20.4 6.4 20.4H17.6" +
                "C19.2 20.4 20.4 19.2 20.4 17.6V6.4C20.4 4.8 19.2 3.6 17.6 3.6H6.4Z",
            width = ICON_STROKE
        )
        strokePath("M7.4 9.1L10.4 12L7.4 14.9", width = ICON_STROKE)
        strokePath("M12.4 15H16.2", width = ICON_STROKE)
    }.build()

    /** 主页：一道屋顶折线、两侧墙与地面，墙顶与屋顶线贴合，不留间隙。 */
    val Home: ImageVector = saltIcon24().apply {
        strokePath("M3.6 10.9L12 3.6L20.4 10.9", width = ICON_STROKE)
        strokePath(
            "M6.3 8.9V19.3C6.3 19.9 6.8 20.4 7.4 20.4H16.6C17.2 20.4 17.7 19.9 17.7 19.3V8.9",
            width = ICON_STROKE
        )
    }.build()

    /** 设置：8 齿齿轮外轮廓 + 中间一个内孔，跟 Terminal / Home 同一套线宽。 */
    val Gear: ImageVector = saltIcon24().apply {
        strokePath(GEAR_OUTLINE, width = ICON_STROKE)
        strokePath(GEAR_HUB, width = ICON_STROKE)
    }.build()

    // ── 设置首页的一级入口：与上述三枚使用同一套 24 网格与线宽，
    //    仅这些行为 15sp 正文，图标缩至 18dp 使用。全部仅描边，颜色交由 Icon(tint)。

    /** 包管理：立方包裹，顶面菱形与两条前棱，表示为「一个盒子」。 */
    val Package: ImageVector = saltIcon24().apply {
        strokePath("M12 3.4L20.1 8.0V16.0L12 20.6L3.9 16.0V8.0Z", width = ICON_STROKE)
        strokePath("M3.9 8.0L12 12.6L20.1 8.0", width = ICON_STROKE)
        strokePath("M12 12.6V20.6", width = ICON_STROKE)
    }.build()

    /** 数据：数据库圆柱，上面一个椭圆口、中间一道分层线。 */
    val Database: ImageVector = saltIcon24().apply {
        strokePath(
            "M4.2 6.9C4.2 5.3 7.7 4.0 12 4.0C16.3 4.0 19.8 5.3 19.8 6.9V17.1" +
                "C19.8 18.7 16.3 20.0 12 20.0C7.7 20.0 4.2 18.7 4.2 17.1Z",
            width = ICON_STROKE
        )
        strokePath(
            "M4.2 12.0C4.2 13.6 7.7 14.9 12 14.9C16.3 14.9 19.8 13.6 19.8 12.0",
            width = ICON_STROKE
        )
    }.build()

    /** 模型：芯片，圆角方块外面四个引脚、里面一个核心方块。 */
    val Chip: ImageVector = saltIcon24().apply {
        strokePath(
            "M7.2 5.2H16.8C17.9 5.2 18.8 6.1 18.8 7.2V16.8" +
                "C18.8 17.9 17.9 18.8 16.8 18.8H7.2C6.1 18.8 5.2 17.9 5.2 16.8V7.2" +
                "C5.2 6.1 6.1 5.2 7.2 5.2Z",
            width = ICON_STROKE
        )
        // 核心方块取 5.2 单位：过小在 18dp 下会合并为一点，形似摄像头而不是芯片
        strokePath("M9.4 9.4H14.6V14.6H9.4Z", width = ICON_STROKE)
        strokePath("M12 3.4V5.2", width = ICON_STROKE)
        strokePath("M12 18.8V20.6", width = ICON_STROKE)
        strokePath("M3.4 12H5.2", width = ICON_STROKE)
        strokePath("M18.8 12H20.6", width = ICON_STROKE)
    }.build()

    /** 上下文洞察：眼睛造型，表示「仅查看、不修改」，中间为瞳孔。 */
    val Eye: ImageVector = saltIcon24().apply {
        strokePath(
            "M2.9 12C5.4 7.6 8.5 5.8 12 5.8C15.5 5.8 18.6 7.6 21.1 12" +
                "C18.6 16.4 15.5 18.2 12 18.2C8.5 18.2 5.4 16.4 2.9 12Z",
            width = ICON_STROKE
        )
        strokePath(
            "M12 9.3C13.491 9.3 14.7 10.509 14.7 12C14.7 13.491 13.491 14.7 12 14.7" +
                "C10.509 14.7 9.3 13.491 9.3 12C9.3 10.509 10.509 9.3 12 9.3Z",
            width = ICON_STROKE
        )
    }.build()

    /** 上下文配置：三根滑杆与各自旋钮，位置错开以体现可调节。 */
    val Sliders: ImageVector = saltIcon24().apply {
        strokePath("M4.0 7.2H20.0", width = ICON_STROKE)
        strokePath("M4.0 12.0H20.0", width = ICON_STROKE)
        strokePath("M4.0 16.8H20.0", width = ICON_STROKE)
        fillPath(
            "M9 5.5C9.939 5.5 10.7 6.261 10.7 7.2C10.7 8.139 9.939 8.9 9 8.9" +
                "C8.061 8.9 7.3 8.139 7.3 7.2C7.3 6.261 8.061 5.5 9 5.5Z"
        )
        fillPath(
            "M15 10.3C15.939 10.3 16.7 11.061 16.7 12C16.7 12.939 15.939 13.7 15 13.7" +
                "C14.061 13.7 13.3 12.939 13.3 12C13.3 11.061 14.061 10.3 15 10.3Z"
        )
        fillPath(
            "M10.6 15.1C11.539 15.1 12.3 15.861 12.3 16.8C12.3 17.739 11.539 18.5 10.6 18.5" +
                "C9.661 18.5 8.9 17.739 8.9 16.8C8.9 15.861 9.661 15.1 10.6 15.1Z"
        )
    }.build()

    /** 长期记忆：书签，表示「留存待查阅的内容」。 */
    val Bookmark: ImageVector = saltIcon24().apply {
        strokePath(
            "M7.2 3.8H16.8C17.3 3.8 17.7 4.2 17.7 4.7V20.2L12 16.2L6.3 20.2V4.7" +
                "C6.3 4.2 6.7 3.8 7.2 3.8Z",
            width = ICON_STROKE
        )
    }.build()

    /** 关于：圆圈内含一个 i（一点一竖），只读信息页的通用符号。 */
    val Info: ImageVector = saltIcon24().apply {
        strokePath(
            "M12 3.4C16.75 3.4 20.6 7.25 20.6 12C20.6 16.75 16.75 20.6 12 20.6" +
                "C7.25 20.6 3.4 16.75 3.4 12C3.4 7.25 7.25 3.4 12 3.4Z",
            width = ICON_STROKE
        )
        strokePath("M12 11.1V16.4", width = ICON_STROKE)
        fillPath(
            "M12 7.35C12.525 7.35 12.95 7.775 12.95 8.3C12.95 8.825 12.525 9.25 12 9.25" +
                "C11.475 9.25 11.05 8.825 11.05 8.3C11.05 7.775 11.475 7.35 12 7.35Z"
        )
    }.build()

    // ── 回收站与归档页的条目图标：与上面同一套 24 网格、1.8 线宽，仅描边。

    /** 文件：右上角折角的一张纸，正文两条横线。 */
    val File: ImageVector = saltIcon24().apply {
        strokePath(
            "M6.8 3.8H13.2L18.2 8.8V19.2C18.2 19.9 17.7 20.4 17.0 20.4H6.8" +
                "C6.1 20.4 5.6 19.9 5.6 19.2V5.0C5.6 4.3 6.1 3.8 6.8 3.8Z",
            width = ICON_STROKE
        )
        strokePath("M13.2 3.9V8.9H18.1", width = ICON_STROKE)
        strokePath("M8.6 13.0H15.2", width = ICON_STROKE)
        strokePath("M8.6 16.2H13.4", width = ICON_STROKE)
    }.build()

    /** 目录：带页签的文件夹，页签左起、折角在右上。 */
    val Folder: ImageVector = saltIcon24().apply {
        strokePath(
            "M3.8 7.4C3.8 6.4 4.6 5.6 5.6 5.6H9.4L11.4 7.8H18.4C19.4 7.8 20.2 8.6 20.2 9.6V17.2" +
                "C20.2 18.2 19.4 19.0 18.4 19.0H5.6C4.6 19.0 3.8 18.2 3.8 17.2V7.4Z",
            width = ICON_STROKE
        )
    }.build()

    /** 回收站：带盖的桶，盖上一道提手、桶内两条竖线。 */
    val Trash: ImageVector = saltIcon24().apply {
        strokePath("M4.8 7.2H19.2", width = ICON_STROKE)
        strokePath("M9.6 4.0H14.4", width = ICON_STROKE)
        strokePath(
            "M6.9 7.2V18.8C6.9 19.6 7.5 20.2 8.3 20.2H15.7C16.5 20.2 17.1 19.6 17.1 18.8V7.2",
            width = ICON_STROKE
        )
        strokePath("M10.4 10.6V16.6", width = ICON_STROKE)
        strokePath("M13.6 10.6V16.6", width = ICON_STROKE)
    }.build()

    /** 成功：圆圈内一个对勾，用于提示条的状态位。 */
    val Check: ImageVector = saltIcon24().apply {
        strokePath(
            "M12 3.4C16.75 3.4 20.6 7.25 20.6 12C20.6 16.75 16.75 20.6 12 20.6" +
                "C7.25 20.6 3.4 16.75 3.4 12C3.4 7.25 7.25 3.4 12 3.4Z",
            width = ICON_STROKE
        )
        strokePath("M8.2 12.2L10.9 14.9L15.9 9.6", width = ICON_STROKE)
    }.build()

    /** 失败：圆圈内一个感叹号，用于提示条的状态位。 */
    val Alert: ImageVector = saltIcon24().apply {
        strokePath(
            "M12 3.4C16.75 3.4 20.6 7.25 20.6 12C20.6 16.75 16.75 20.6 12 20.6" +
                "C7.25 20.6 3.4 16.75 3.4 12C3.4 7.25 7.25 3.4 12 3.4Z",
            width = ICON_STROKE
        )
        strokePath("M12 7.6V13.2", width = ICON_STROKE)
        fillPath(
            "M12 15.4C12.55 15.4 13 15.85 13 16.4C13 16.95 12.55 17.4 12 17.4" +
                "C11.45 17.4 11 16.95 11 16.4C11 15.85 11.45 15.4 12 15.4Z"
        )
    }.build()

    /** 归档：一只带槽的收纳盒，槽口一道横线，表示「放进去、不占用主列表」。 */
    val Archive: ImageVector = saltIcon24().apply {
        strokePath(
            "M4.2 9.0C4.2 8.2 4.8 7.6 5.6 7.6H18.4C19.2 7.6 19.8 8.2 19.8 9.0V17.6" +
                "C19.8 18.8 18.8 19.8 17.6 19.8H6.4C5.2 19.8 4.2 18.8 4.2 17.6V9.0Z",
            width = ICON_STROKE
        )
        strokePath("M4.2 12.2H9.0", width = ICON_STROKE)
        strokePath("M15.0 12.2H19.8", width = ICON_STROKE)
        strokePath("M9.0 12.2C9.0 13.7 10.3 14.9 12.0 14.9C13.7 14.9 15.0 13.7 15.0 12.2", width = ICON_STROKE)
    }.build()

    /**
     * 语音朗读：一只喇叭与两道声波，表示「把文字读出来」。
     *
     * 与上面同一套 24 网格、1.8 线宽、仅描边；两道声波分别对应近距离与远距离的音量。
     */
    val Speaker: ImageVector = saltIcon24().apply {
        strokePath("M11.4 6.3L7.4 9.7H4.6V14.3H7.4L11.4 17.7Z", width = ICON_STROKE)
        strokePath("M14.5 9.5C15.5 10.5 15.5 13.5 14.5 14.5", width = ICON_STROKE)
        strokePath("M17.2 7.1C19.2 9.1 19.2 14.9 17.2 16.9", width = ICON_STROKE)
    }.build()

    /**
     * 分享：三个节点与两条连线，即系统里通行的「交给其他应用」符号。
     *
     * 用于预览页顶栏。原入口是「↗」，与浏览页的「转发」同形，两个不同动作共用一个字形会误读；
     * 分享要表达的是「这份内容由用户挑一个应用接手」，节点图正好表示一物分发给多方。
     */
    val Share: ImageVector = saltIcon24().apply {
        strokePath("M15.2 6A2.4 2.4 0 1 0 20 6A2.4 2.4 0 1 0 15.2 6", width = ICON_STROKE)
        strokePath("M4 12A2.4 2.4 0 1 0 8.8 12A2.4 2.4 0 1 0 4 12", width = ICON_STROKE)
        strokePath("M15.2 18A2.4 2.4 0 1 0 20 18A2.4 2.4 0 1 0 15.2 18", width = ICON_STROKE)
        strokePath("M15.1 7.4L8.9 10.6", width = ICON_STROKE)
        strokePath("M8.9 13.4L15.1 16.6", width = ICON_STROKE)
    }.build()

    /**
     * 重新读取：一圈缺了右上角的弧线加一个指向缺口的箭头，表示「从头再来一遍」。
     *
     * 用于管理页顶栏的「重新读取」与文件页顶栏的「刷新」：两页动作语义都是重读当前内容，
     * 共用一枚图形不会误读。
     */
    val Refresh: ImageVector = saltIcon24().apply {
        strokePath("M20 12a8 8 0 1 1-2.34-5.66", width = ICON_STROKE)
        strokePath("M20.4 3.6v4.3h-4.3", width = ICON_STROKE)
    }.build()

    /** 搜索文件：圆环加一段斜柄，系统通行的「查找」符号。 */
    val Search: ImageVector = saltIcon24().apply {
        strokePath("M16.7 10.5a6.2 6.2 0 1 1-12.4 0a6.2 6.2 0 0 1 12.4 0", width = ICON_STROKE)
        strokePath("M15.1 15.1L20.2 20.2", width = ICON_STROKE)
    }.build()

    /** 浏览器：圆角窗框 + 顶部工具栏线 + 左上角一枚圆点，表示一个网页窗口。 */
    val Browser: ImageVector = saltIcon24().apply {
        strokePath(
            "M4.4 6.2C4.4 5.2 5.2 4.4 6.2 4.4H17.8C18.8 4.4 19.6 5.2 19.6 6.2" +
                "V17.8C19.6 18.8 18.8 19.6 17.8 19.6H6.2C5.2 19.6 4.4 18.8 4.4 17.8Z",
            width = ICON_STROKE
        )
        strokePath("M4.4 9.4H19.6", width = ICON_STROKE)
        strokePath("M8.1 6.9a0.7 0.7 0 1 1-1.4 0a0.7 0.7 0 0 1 1.4 0", width = ICON_STROKE)
    }.build()

    /** 下载：向下箭头落进托盘，系统通行的「下载/落地」符号。 */
    val Download: ImageVector = saltIcon24().apply {
        strokePath("M12 4.4V14.2", width = ICON_STROKE)
        strokePath("M8.2 10.4L12 14.2L15.8 10.4", width = ICON_STROKE)
        strokePath(
            "M4.8 16.0V18.0C4.8 18.99 5.61 19.8 6.6 19.8H17.4C18.39 19.8 19.2 18.99 19.2 18.0V16.0",
            width = ICON_STROKE
        )
    }.build()

    /** 浏览记录：一圈带回转箭头的弧线内一架钟针。 */
    val History: ImageVector = saltIcon24().apply {
        strokePath("M20 12a8 8 0 1 1-2.34-5.66", width = ICON_STROKE)
        strokePath("M20.4 3.6v4.3h-4.3", width = ICON_STROKE)
        strokePath("M12 7.6V12.4L15.2 14.2", width = ICON_STROKE)
    }.build()

    /** Cookie：圆环内四枚圆点，表示站点数据里的碎片。 */
    val Cookie: ImageVector = saltIcon24().apply {
        strokePath(
            "M12 3.6C16.64 3.6 20.4 7.36 20.4 12C20.4 16.64 16.64 20.4 12 20.4" +
                "C7.36 20.4 3.6 16.64 3.6 12C3.6 7.36 7.36 3.6 12 3.6Z",
            width = ICON_STROKE
        )
        fillPath("M8.6 10.4C9.04 10.4 9.4 10.04 9.4 9.6C9.4 9.16 9.04 8.8 8.6 8.8C8.16 8.8 7.8 9.16 7.8 9.6C7.8 10.04 8.16 10.4 8.6 10.4Z")
        fillPath("M14.6 9.4C15.04 9.4 15.4 9.04 15.4 8.6C15.4 8.16 15.04 7.8 14.6 7.8C14.16 7.8 13.8 8.16 13.8 8.6C13.8 9.04 14.16 9.4 14.6 9.4Z")
        fillPath("M11.4 14.6C11.84 14.6 12.2 14.24 12.2 13.8C12.2 13.36 11.84 13 11.4 13C10.96 13 10.6 13.36 10.6 13.8C10.6 14.24 10.96 14.6 11.4 14.6Z")
        fillPath("M15.8 13.6C16.24 13.6 16.6 13.24 16.6 12.8C16.6 12.36 16.24 12 15.8 12C15.36 12 15 12.36 15 12.8C15 13.24 15.36 13.6 15.8 13.6Z")
    }.build()

    /**
     * 更多操作：横向三点，系统通行的「展开面板」符号。
     *
     * 用于浏览页顶栏的面板按钮。原为字符「⋯」，字重与基线随系统字体漂移，
     * 与同排矢量图标不齐；统一为矢量后三枚按钮同源同规格。
     */
    val More: ImageVector = saltIcon24().apply {
        strokePath("M5.2 12a0.9 0.9 0 1 1-1.8 0a0.9 0.9 0 0 1 1.8 0", width = ICON_STROKE)
        strokePath("M12.9 12a0.9 0.9 0 1 1-1.8 0a0.9 0.9 0 0 1 1.8 0", width = ICON_STROKE)
        strokePath("M20.6 12a0.9 0.9 0 1 1-1.8 0a0.9 0.9 0 0 1 1.8 0", width = ICON_STROKE)
    }.build()

    // ── 工具卡与提问条目的图标：24 网格、1.8 线宽，仅描边，颜色交由调用方 tint。

    /** 提问：圆圈内一个问号，与 DSH 提问条目的图标同义。 */
    val Question: ImageVector = saltIcon24().apply {
        strokePath(
            "M12 3.4C16.75 3.4 20.6 7.25 20.6 12C20.6 16.75 16.75 20.6 12 20.6" +
                "C7.25 20.6 3.4 16.75 3.4 12C3.4 7.25 7.25 3.4 12 3.4Z",
            width = ICON_STROKE
        )
        strokePath(
            "M9.2 9.4C9.2 7.9 10.3 6.9 12 6.9C13.6 6.9 14.8 7.9 14.8 9.4" +
                "C14.8 10.5 14.1 11.2 13.2 11.8C12.4 12.3 12 12.8 12 13.7",
            width = ICON_STROKE
        )
        fillPath(
            "M12 15.9C12.55 15.9 13 16.35 13 16.9C13 17.45 12.55 17.9 12 17.9" +
                "C11.45 17.9 11 17.45 11 16.9C11 16.35 11.45 15.9 12 15.9Z"
        )
    }.build()

    /** 编辑：一支斜放的铅笔，表示写入或修改文件。 */
    val Edit: ImageVector = saltIcon24().apply {
        strokePath(
            "M4.4 19.6L5.4 15.6L16.2 4.8C16.8 4.2 17.8 4.2 18.4 4.8L19.2 5.6" +
                "C19.8 6.2 19.8 7.2 19.2 7.8L8.4 18.6L4.4 19.6Z",
            width = ICON_STROKE
        )
        strokePath("M14.5 6.5L17.5 9.5", width = ICON_STROKE)
    }.build()

    /** 星芒：四角星，用于未归类的通用工具。 */
    val Sparkle: ImageVector = saltIcon24().apply {
        strokePath(
            "M12 3.2L13.8 9.4L20 11.2L13.8 13L12 19.2L10.2 13L4 11.2L10.2 9.4Z",
            width = ICON_STROKE
        )
    }.build()
}
