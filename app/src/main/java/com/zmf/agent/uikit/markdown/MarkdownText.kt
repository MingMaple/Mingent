package com.zmf.agent.uikit.markdown

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zmf.agent.uikit.common.BoundedScrollColumn
import com.zmf.agent.uikit.components.CopyActionButton
import com.zmf.agent.uikit.gesture.blockHorizontalAtEdge
import com.zmf.agent.uikit.icons.UnwrapIcon
import com.zmf.agent.uikit.icons.WrapIcon
import com.zmf.agent.uikit.theme.UiColors
import com.zmf.agent.uikit.common.NoticeCenter
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate

/**
 * 轻量 Markdown 渲染：纯 Compose 手写解析，不依赖任何第三方库。
 *
 * 支持的语法（只做这些）：
 *  - 围栏代码块 ``` / ~~~（未闭合也当代码块渲染，流式输出常见）
 *  - 行内代码 `code`
 *  - 粗体 **text** / __text__
 *  - 斜体 *text* / _text_
 *  - 标题 # / ## / ###
 *  - 无序列表 "- " "* "（渲染成圆点前缀 + 缩进）
 *  - 有序列表 "1. "（保留原序号）
 *  - 表格：管道语法（表头 + 分隔行 + 数据行），整表超宽时横向滑动
 *  - 分隔线 --- / *** / ___
 *  - 数学公式（LaTeX 子集）：行内 `$...$` 与 `\(...\)`；块级 `$$...$$` 与 `\[...\]`
 *    （可独占一行或出现在段落行内，`$$` 块可跨多行；超宽时横向滑动）
 *  - 其余按普通段落
 *
 * 流式容错：任何未配对的标记（半个 **、单个 `、未闭合的公式定界符）一律按字面输出，
 * 不抛异常，也不吞掉任何字符；`$` 作为货币符号时按上下文判据不进入公式。
 * 代码块与行内代码中的 `$`、`\(`、`\[` 不渲染为公式。
 *
 * 在 MessageRow 里的用法：
 *   MarkdownText(text = content, modifier = Modifier.padding(...))
 */
@Composable
fun MarkdownText(
    text: String,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = 15.sp,
    color: Color = MaterialTheme.colorScheme.onSurface,
    codeBackground: Color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f),
    /**
     * 是否把空行渲染成一段留白。
     *
     * 默认 false（AI 气泡、工具卡）：空行仅作块间分隔，连续空行一律收起；
     * 用户气泡传 true：用户在输入框中输入的换行属于其排版的一部分，
     * 忽略后会仅剩标点。发送时已将 3 个以上连续换行压缩为一个空行，
     * 因此这里最多只会多出一段留白，不会出现整屏空白。
     */
    keepBlankLines: Boolean = false,
    /**
     * 折叠阈值：正文完整高度超过它才折叠。默认 [Dp.Unspecified] = 不折叠（AI 气泡、工具卡走这条）。
     *
     * 折叠按**整块**计算：仅显示完整放得下的块（段落 / 列表项 / 代码块），不在行中间截断，
     * 所以折叠态的结尾一定是某一段的末尾。放不下一块时至少保留第一块。
     */
    foldAt: Dp = Dp.Unspecified,
    /** 折叠态最多占的高度；实际显示高度是「不超过它、且以整块结尾」的那一段。 */
    foldedHeight: Dp = Dp.Unspecified,
    /** true = 展开（整段铺开）；false = 折叠。 */
    expanded: Boolean = true,
    /** 折叠态底部渐变的落点色，一般传气泡底色。 */
    foldColor: Color = Color.Unspecified,
    /** 气泡右下角的展开 / 收起按钮；由调用方提供，这里只负责摆位置。 */
    foldToggle: (@Composable () -> Unit)? = null,
    /**
     * 折叠按钮的落点基准 = **调用方气泡自己的内边距**（右 / 下）。
     *
     * 按钮需置于气泡右下角、距气泡边缘 6dp，因此必须位于正文外框之外的内边距层。
     * 主页气泡为 16/12dp；悬浮小窗更窄更矮，内边距为 10/7dp，需随之调整，
     * 否则按钮会被推出气泡外。
     */
    foldToggleInsetX: Dp = 16.dp,
    foldToggleInsetY: Dp = 12.dp,
    /**
     * 按块双击回调：传入后每个块挂双击手势，参数为该块在块序列中的下标。
     *
     * 默认 null：不挂任何手势，长按选字、链接点击与折叠按钮的行为零变化。
     * 双击只认「按下-抬起且位移未超出手势容差」的两连击：拖动与惯性滑动
     * 在位移超限的那一刻就取消识别，不会被判成双击（朗读跳段依赖这一保证）。
     */
    onBlockDoubleTap: ((Int) -> Unit)? = null
) {
    // 首帧立即解析一次：刚进入屏幕时不能空着等合批。
    // 流式逐 token 时 text 每次都变，若每次变化都全文重解析会占满主线程；
    // 此前的「等 80ms 静默再解析」在连续增量下永远等不到静默，只在偶发的长间隔才提交一次，
    // 表现就是「先出几个字、停住、再整段出现」。改为帧级合批（对齐 DSH 的 notifier：同一帧最多
    // 发布一次累积状态）：每帧最多解析一次，解析的总是这一帧最新的文本；合批只延迟刷新，不丢文本，
    // 最后一版一定会在下一帧被处理。这里再套一层进程级 LRU：列表滑出屏幕后 item 会被回收，
    // 滑回来 remember 已经没了，只靠 remember 的话每次滑回来都要把整段 Markdown 重新切一遍。
    var parsedKey by remember { mutableStateOf(text to keepBlankLines) }
    var blocks by remember { mutableStateOf(parseMarkdownCached(text, keepBlankLines)) }
    val latestText by rememberUpdatedState(text to keepBlankLines)
    LaunchedEffect(Unit) {
        snapshotFlow { latestText }
            // 消费端不重启：解析期间到达的增量只保留最新一版，逐帧推进而不是逐 token 重建
            .conflate()
            .collect {
                if (parsedKey == it) return@collect
                // 等到下一帧再取值：同一帧内到达的多个增量合并成一次提交
                withFrameNanos { }
                val key = latestText
                if (parsedKey == key) return@collect
                blocks = parseMarkdownCached(key.first, key.second)
                parsedKey = key
            }
    }
    if (foldAt == Dp.Unspecified || foldedHeight == Dp.Unspecified) {
        Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((index, block) in blocks.withIndex()) {
                TappableBlock(index, onBlockDoubleTap) {
                    MarkdownBlock(block, fontSize, color, codeBackground)
                }
            }
        }
        return
    }
    val density = LocalDensity.current
    val gapPx = with(density) { 6.dp.roundToPx() }
    val foldAtPx = with(density) { foldAt.roundToPx() }
    val foldedPx = with(density) { foldedHeight.roundToPx() }
    val fadeHeight = 56.dp
    val blockCount = blocks.size
    Layout(
        modifier = modifier,
        content = {
            for ((index, block) in blocks.withIndex()) {
                TappableBlock(index, onBlockDoubleTap) {
                    MarkdownBlock(block, fontSize, color, codeBackground)
                }
            }
            // 末尾两个不是正文：遮罩（盖住折叠处最后一行，暗示「下面还有」）与展开 / 收起按钮
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(fadeHeight)
                    .background(Brush.verticalGradient(listOf(Color.Transparent, foldColor)))
            )
            foldToggle?.invoke()
        }
    ) { measurables, constraints ->
        // 正文按不限高测量：完整高度是「折到第几块」的唯一依据。
        // 宽度仍按父级给的范围走，代码块才能照常横滑。
        val childConstraints = constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity)
        val placeables = (0 until blockCount).map { measurables[it].measure(childConstraints) }
        // 宽度贴合最宽的一块，而不是一律占满父级上限：
        // 折叠路径原先恒定取 constraints.maxWidth，用户气泡因此无论内容长短都撑满整行
        // （「你好」与三行长文一样宽），横屏时右侧空出一大片。改成贴合内容后，
        // 短句保持小气泡，长句与代码块仍由父级 widthIn 的上限封顶。
        val blocksWidth = placeables.maxOfOrNull { it.width } ?: 0
        val width = if (constraints.hasBoundedWidth) {
            blocksWidth.coerceIn(constraints.minWidth, constraints.maxWidth)
        } else {
            blocksWidth
        }
        val total = placeables.sumOf { it.height } + gapPx * (blockCount - 1).coerceAtLeast(0)
        val foldable = total > foldAtPx
        // 折叠态只放到整块为止：一块放不下一行也不切，宁可只留一块
        var visible = blockCount
        if (foldable && !expanded) {
            var used = 0
            var count = 0
            for (index in 0 until blockCount) {
                val next = if (count == 0) placeables[index].height
                else used + gapPx + placeables[index].height
                if (next > foldedPx) break
                used = next
                count++
            }
            visible = count.coerceAtLeast(1)
        }
        val bodyHeight = placeables.take(visible).sumOf { it.height } + gapPx * (visible - 1).coerceAtLeast(0)
        val toggle = measurables[blockCount + 1].measure(Constraints())
        val edge = 6.dp.roundToPx()
        val height = bodyHeight
        layout(width, height) {
            var y = 0
            for (index in 0 until visible) {
                placeables[index].place(0, y)
                y += placeables[index].height + gapPx
            }
            if (!foldable) return@layout
            // 遮罩只盖折叠态的截断处：展开后整段可见，渐变反而会压住正文
            if (!expanded) {
                val fade = measurables[blockCount].measure(Constraints.fixed(width, fadeHeight.roundToPx()))
                fade.place(0, height - fade.height)
            }
            // 按钮始终压在气泡自己的右下角：折叠态是截断处，展开态是整段末尾。
            // 不跟着视线走，也不换角：按钮固定落在气泡右下角那一条上。
            // 压进内边距里（内边距由调用方给：主页 16/12dp、小窗 10/7dp），离气泡边 6dp。
            val toggleX = width + foldToggleInsetX.roundToPx() - edge - toggle.width
            val toggleY = height + foldToggleInsetY.roundToPx() - edge - toggle.height
            toggle.place(toggleX, toggleY)
        }
    }
}

/** 一个块的最小渲染单元：段落 / 标题 / 列表项 / 代码块 / 空行 / 分隔线。 */
@Composable
private fun MarkdownBlock(
    block: MdBlock,
    fontSize: TextUnit,
    color: Color,
    codeBackground: Color
) {
    when (block) {
        is MdBlock.Paragraph -> if (block.math) {
            MarkdownMathBlock(block.content, fontSize, color)
        } else {
            MarkdownParagraph(block.content, fontSize, color, codeBackground)
        }
        is MdBlock.Heading -> MarkdownHeading(block.level, block.content, fontSize, color, codeBackground)
        is MdBlock.ListItem -> MarkdownListItem(
            marker = block.marker,
            content = block.content,
            indent = block.indent,
            fontSize = fontSize,
            color = color,
            codeBackground = codeBackground
        )
        is MdBlock.Code -> MarkdownCodeBlock(
            code = block.code,
            lang = block.lang,
            fontSize = fontSize,
            color = color,
            codeBackground = codeBackground,
            // 气泡里的代码块不设限高、不开块内竖滚：整段随消息一起铺开，
            // 快速滑动经过它时手势仍然归外层列表，不会被块内滚动截走
            boundedBody = false,
            // 行内滑动到边界后的余量就地消费：继续推动不应拉出抽屉，也不应进入轨迹页
            // （滑到尽头后应无响应，不得由父层接力）
            blockHorizontalAtEdge = true
        )
        // 空行：仅在用户气泡中出现（见 keepBlankLines），一段留白对应一个换行
        MdBlock.Blank -> Spacer(Modifier.height(8.dp))
        is MdBlock.Table -> MarkdownTable(block, fontSize, color, codeBackground)
        is MdBlock.Quote -> Row(
            // 竖线要跟着文字高度走：先取整行的最小固有高度，竖线再按它填满
            modifier = Modifier
                .height(IntrinsicSize.Min)
                .fillMaxWidth()
                .padding(vertical = 2.dp)
        ) {
            Box(
                modifier = Modifier
                    .width(2.dp)
                    .fillMaxHeight()
                    .background(color.copy(alpha = 0.22f))
            )
            Spacer(Modifier.width(10.dp))
            Box(modifier = Modifier.weight(1f)) {
                MarkdownParagraph(block.content, fontSize, color, codeBackground)
            }
        }
        MdBlock.Divider -> Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 2.dp)
                .height(1.dp)
                .background(color.copy(alpha = 0.15f))
        )
    }
}

/* ------------------------------- 渲染单元 ------------------------------- */

@Composable
private fun MarkdownParagraph(
    content: String,
    fontSize: TextUnit,
    color: Color,
    codeBackground: Color
) {
    // 链接色跟着主题走：深色下强调蓝要提亮一档，否则贴在近黑底上只有 3.4:1
    val linkColor = UiColors.accentFg
    val annotated = remember(content, fontSize, codeBackground, linkColor) {
        inlineAnnotatedCached(content, fontSize, codeBackground, linkColor)
    }
    Text(
        text = annotated,
        fontSize = fontSize,
        color = color,
        lineHeight = fontSize * 1.45f
    )
}

@Composable
private fun MarkdownHeading(
    level: Int,
    content: String,
    fontSize: TextUnit,
    color: Color,
    codeBackground: Color
) {
    // 层级越大字号越大：比例基于当前正文字号，便于调用方整体缩放。
    val scale = when (level) {
        1 -> 1.5f
        2 -> 1.32f
        else -> 1.16f
    }
    val headingSize = fontSize * scale
    val linkColor = UiColors.accentFg
    val annotated = remember(content, headingSize, codeBackground, linkColor) {
        inlineAnnotatedCached(content, headingSize, codeBackground, linkColor)
    }
    Text(
        text = annotated,
        fontSize = headingSize,
        fontWeight = FontWeight.SemiBold,
        color = color,
        lineHeight = headingSize * 1.32f,
        modifier = Modifier.padding(top = 2.dp, bottom = 2.dp)
    )
}

@Composable
private fun MarkdownListItem(
    marker: String,
    content: String,
    indent: Int,
    fontSize: TextUnit,
    color: Color,
    codeBackground: Color
) {
    // 链接色跟着主题走：深色下强调蓝要提亮一档，否则贴在近黑底上只有 3.4:1
    val linkColor = UiColors.accentFg
    val annotated = remember(content, fontSize, codeBackground, linkColor) {
        inlineAnnotatedCached(content, fontSize, codeBackground, linkColor)
    }
    val lineHeight = fontSize * 1.45f
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = (indent * 12).dp),
        verticalAlignment = Alignment.Top
    ) {
        Text(text = marker, fontSize = fontSize, color = color, lineHeight = lineHeight)
        Text(
            text = annotated,
            modifier = Modifier.weight(1f),
            fontSize = fontSize,
            color = color,
            lineHeight = lineHeight
        )
    }
}

/**
 * 表格最小列宽：内容再短也留出可读宽度，避免单字列挤成一竖。
 */
private val TableMinColumn = 48.dp

/** 表格最大列宽：超过即在该宽度内换行，整表超宽由横向滑动承担，不把正文压成细条。 */
private val TableMaxColumn = 220.dp

/** 单元格内边距：横向留列间呼吸，纵向与正文行距相称。 */
private val TableCellPaddingX = 10.dp
private val TableCellPaddingY = 6.dp

/** 右缘渐隐带宽度：与代码预览页同一取值，提示整表还能继续横向滑动。 */
private val TableFadeWidth = 24.dp

/**
 * 表格：表头加粗、其下一条分隔线，数据行之间以更淡的横线区分。
 *
 * 列宽按单元格实测内容逐列取最大值（限在 [TableMinColumn] 与 [TableMaxColumn] 之间），
 * 整表超出可用宽度时横向滑动，不压缩列宽；横向滑到边界后余量就地消费，
 * 不把抽屉或轨迹页拉出来（与代码块同一口径）。
 * 单元格内容仍走一遍行内解析：粗体、行内代码与链接在表内照常生效。
 */
@Composable
private fun MarkdownTable(
    block: MdBlock.Table,
    fontSize: TextUnit,
    color: Color,
    codeBackground: Color
) {
    // 表内多为键值短句，字号比正文小一档，否则列宽会被轻易撑满
    val cellSize = fontSize * 0.92f
    val cellLine = cellSize * 1.45f
    val linkColor = UiColors.accentFg
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val headerStyle = remember(cellSize, cellLine) {
        TextStyle(fontSize = cellSize, lineHeight = cellLine, fontWeight = FontWeight.SemiBold)
    }
    val bodyStyle = remember(cellSize, cellLine) {
        TextStyle(fontSize = cellSize, lineHeight = cellLine)
    }
    val headerCells = remember(block, cellSize, codeBackground, linkColor) {
        block.header.map { inlineAnnotatedCached(it, cellSize, codeBackground, linkColor) }
    }
    val bodyCells = remember(block, cellSize, codeBackground, linkColor) {
        block.rows.map { row -> row.map { inlineAnnotatedCached(it, cellSize, codeBackground, linkColor) } }
    }
    val minWidthPx = with(density) { TableMinColumn.roundToPx() }
    val maxWidthPx = with(density) { TableMaxColumn.roundToPx() }
    // 逐列取单行实测宽度的最大值：超过上限的单元格按上限换行，不会无限拉宽整表
    val columnPx = remember(headerCells, bodyCells, cellSize) {
        val widths = IntArray(block.header.size) { minWidthPx }
        fun grow(index: Int, text: AnnotatedString, style: TextStyle) {
            val measured = measurer.measure(
                text = text,
                style = style,
                maxLines = 1,
                constraints = Constraints(maxWidth = maxWidthPx)
            ).size.width
            if (measured > widths[index]) widths[index] = measured
        }
        headerCells.forEachIndexed { index, text -> grow(index, text, headerStyle) }
        bodyCells.forEach { row -> row.forEachIndexed { index, text -> grow(index, text, bodyStyle) } }
        widths
    }
    val columnDp = remember(columnPx) {
        columnPx.map { with(density) { it.toDp() } + TableCellPaddingX * 2 }
    }
    val tableWidth = columnDp.fold(0.dp) { sum, width -> sum + width }
    val hScroll = rememberScrollState()
    // 整表超宽才需要右缘渐隐；不超宽时连离屏图层都不建
    val scrollable = hScroll.maxValue > 0
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(codeBackground)
    ) {
        Column(
            modifier = Modifier
                .then(Modifier.blockHorizontalAtEdge(hScroll))
                .then(
                    if (scrollable) {
                        Modifier
                            // 表格底色只有约 7% 不透明度，普通半透明遮罩盖不暗正文；
                            // 只好离屏合成后用 DstIn 把右缘像素的 alpha 直接抹掉，
                            // 露出表格自身的底色，形成真正的渐隐
                            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                            .drawWithContent {
                                drawContent()
                                // 滚到末尾后不再遮挡最后一列
                                if (hScroll.value < hScroll.maxValue) {
                                    val fade = TableFadeWidth.toPx()
                                    drawRect(
                                        brush = Brush.horizontalGradient(
                                            colors = listOf(Color.Black, Color.Transparent),
                                            startX = size.width - fade,
                                            endX = size.width
                                        ),
                                        blendMode = BlendMode.DstIn
                                    )
                                }
                            }
                    } else {
                        Modifier
                    }
                )
                .horizontalScroll(hScroll)
        ) {
            Row(modifier = Modifier.width(tableWidth)) {
                headerCells.forEachIndexed { index, text ->
                    TableCell(text, columnDp[index], block.aligns[index], headerStyle, color)
                }
            }
            TableRule(color, tableWidth, strong = true)
            bodyCells.forEachIndexed { rowIndex, cells ->
                Row(modifier = Modifier.width(tableWidth)) {
                    cells.forEachIndexed { index, text ->
                        TableCell(text, columnDp[index], block.aligns[index], bodyStyle, color)
                    }
                }
                if (rowIndex != bodyCells.lastIndex) TableRule(color, tableWidth, strong = false)
            }
        }
    }
}

/**
 * 一个单元格：宽度含内边距，文字按列对齐方式摆放。
 * 单元格自身不画背景与边框，分隔靠 [TableRule]，整表才保持单色极简。
 */
@Composable
private fun TableCell(
    text: AnnotatedString,
    width: Dp,
    align: MdAlign,
    style: TextStyle,
    color: Color
) {
    Box(
        modifier = Modifier
            .width(width)
            .padding(horizontal = TableCellPaddingX, vertical = TableCellPaddingY)
    ) {
        Text(
            text = text,
            modifier = Modifier.fillMaxWidth(),
            style = style,
            color = color,
            textAlign = when (align) {
                MdAlign.START -> TextAlign.Start
                MdAlign.CENTER -> TextAlign.Center
                MdAlign.END -> TextAlign.End
            }
        )
    }
}

/**
 * 表格横线：表头下一条略深，数据行之间更淡。
 *
 * 宽度取整表宽度而不是 `fillMaxWidth`：横向滚动区内宽度不受限，
 * 撑满父级在这里量不出来，会退化成 0 宽而整条消失。
 */
@Composable
private fun TableRule(color: Color, width: Dp, strong: Boolean) {
    Box(
        modifier = Modifier
            .width(width)
            .height(1.dp)
            .background(color.copy(alpha = if (strong) 0.18f else 0.08f))
    )
}

/**
 * 围栏代码块：顶部一条工具条（语言 / 复制 / 换行），下面是行号列 + 代码体。
 *
 * 默认**单行横滑**（不折行，长行通过横向滑动阅读），点按换行按钮后改为完整换行；
 * 行号等宽右对齐、半透明灰，宽度按总行数取 2–3 位。
 *
 * 工具条右端是两枚**图标按钮**（复制、换行），均常显：两枚合起来约 62dp，
 * 远比先前的文字槽窄，因此不再需要「触点后浮现」的显隐机制，功能区宽度恒定。
 * 复制成功后图标在 1.2 秒内改为对勾，随后复原；换行按钮按状态显示两枚不同图形（换行 / 取消换行），
 * 不用底色蒙版表示生效。
 *
 * 正文是否限高由 [boundedBody] 决定：
 *  - true（工具卡）：限高 240dp（[BoundedScrollColumn]），内容可容纳时随整页滚动，超出时在区块内纵向滚动；
 *  - false（聊天气泡）：不设上限、不开块内竖滚，整段随消息铺开，快速滑动不被截走。
 * 调用方明确给出 [maxBodyHeight] 时按它的值。
 *
 * 「横滑到边界不传给外层」用同包的 [blockHorizontalAtEdge]：气泡里的代码块同样要拦住，
 * 否则滑至行末后继续推动会拉出抽屉或进入轨迹页。
 *
 * ToolBlock 会复用本函数：参数区 / 命令区不要行号、不要复制按钮（[showCopy] = false），
 * 此时工具条只剩语言标签与换行按钮，换行按钮仍贴右端。
 */
@Composable
internal fun MarkdownCodeBlock(
    code: String,
    lang: String,
    fontSize: TextUnit,
    color: Color,
    codeBackground: Color,
    modifier: Modifier = Modifier,
    showCopy: Boolean = true,
    showLineNumbers: Boolean = true,
    maxBodyHeight: Dp = Dp.Unspecified,
    blockHorizontalAtEdge: Boolean = false,
    boundedBody: Boolean = true
) {
    // 代码块字号按正文字号等比缩小，默认 15sp -> 约 13sp。
    val codeFontSize = fontSize * 0.88f
    val codeLineHeight = codeFontSize * 1.5f
    val context = LocalContext.current
    // 每块独立：默认关（单行横滑），开启换行后完整折行。
    // 不设置 key：流式输出逐段增长时不得重置用户选择的状态。
    var wrapMode by remember { mutableStateOf(false) }
    var copied by remember(code) { mutableStateOf(false) }
    val hScroll = rememberScrollState()
    val langLabel = if (lang.isBlank()) "代码" else lang
    // 行号列：宽度按最长行号实测取宽。等宽字体在连续字号下的实际字宽不等于
    // 「0.62 × 字号」这一经验系数，手写比例会在放大时偏窄、末位被裁。
    val lines = remember(code) { code.split('\n') }
    val gutter = remember(lines) { lines.indices.joinToString("\n") { (it + 1).toString() } }
    val gutterDigits = lines.size.toString().length.coerceIn(2, 3)
    val localDensity = LocalDensity.current
    val gutterMeasurer = rememberTextMeasurer()
    val gutterWidth = remember(gutterDigits, codeFontSize, codeLineHeight, localDensity) {
        val style = TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = codeFontSize,
            lineHeight = codeLineHeight
        )
        // 等宽字体下每一位数字等宽，全 9 的最长串即为最宽行号
        val widest = gutterMeasurer.measure(
            text = AnnotatedString("9".repeat(gutterDigits)),
            style = style,
            softWrap = false
        )
        with(localDensity) { widest.size.width.toDp() } + 2.dp
    }
    val lineNumberColor = color.copy(alpha = 0.32f)
    // 正文限高：内容可容纳时随整页滚动，超出时在区块内纵向滚动（不影响横向滑动）。
    // 调用方提供明确高度时使用该值，否则按 240dp。
    val bodyMaxHeight = if (maxBodyHeight != Dp.Unspecified) maxBodyHeight else 240.dp
    // 复制成功后显示对勾，1.2 秒后复原
    LaunchedEffect(copied) {
        if (copied) {
            delay(1200)
            copied = false
        }
    }
    // 工具条图标色：未开启的操作图标用半透明灰，已开启态提高不透明度。
    // 不改为 AccentBlue（#0078FF）：主题是单色的，饱和蓝在整屏里是唯一的杂色。
    val toolbarColor = color.copy(alpha = 0.5f)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(codeBackground, RoundedCornerShape(12.dp))
            .padding(vertical = 8.dp)
    ) {
        // 工具条要跟着**可用宽度**走，而不是跟着某个固定尺寸：
        // 主页气泡宽 350dp、工具卡更宽，小窗却能被拖到很窄又随时拉宽。
        // 窄到放不下两枚按钮时先丢掉「复制」，保住换行按钮仍贴右端、点得到。
        BoxWithConstraints {
            val copyVisible = showCopy && maxWidth >= ToolbarCopyMinWidth
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    // 右内距 4dp：按钮 30dp、图标 14dp，图形右缘正好落在文字右内距 12dp 处，
                    // 与正文的右边线对齐，不因按钮外框而显得缩进不同
                    .padding(start = 12.dp, end = 4.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 左：语言标识（或「代码」「参数」这类标签）。
                // 用 weight(1f) 占满剩余宽度，把两枚按钮一起推到右端：
                // 标签表示「下方内容的类型」，按钮是「对这块内容的操作」，左右分开后才不会混为一类。
                Text(
                    text = langLabel,
                    modifier = Modifier.weight(1f),
                    fontSize = 11.sp,
                    color = color.copy(alpha = 0.45f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.width(8.dp))
                if (copyVisible) {
                    // 复制走公共实现（成功态换对勾、常显），与工具卡、思考块、轨迹明细卡同一份
                    CopyActionButton(
                        copied = copied,
                        ink = color,
                        onClick = {
                            copyCode(context, code, langLabel)
                            copied = true
                        }
                    )
                    Spacer(Modifier.width(CodeToolbarGap))
                }
                // 两枚图标按当前状态显示：未换行时给「换行」，已换行时给「取消换行」。
                // 不再用底色蒙版表示生效——图形本身说明点击后会发生什么。
                IconButton30(onClick = { wrapMode = !wrapMode }) {
                    Icon(
                        imageVector = if (wrapMode) UnwrapIcon else WrapIcon,
                        contentDescription = if (wrapMode) "取消换行" else "换行",
                        tint = if (wrapMode) color.copy(alpha = 0.92f) else toolbarColor,
                        modifier = Modifier.size(CodeToolbarIconSize)
                    )
                }
            }
        }
        // 正文按调用方口径决定是否限高：气泡里不限高、不内滚（滑动始终归外层列表），
        // 工具卡仍保留限高与「滚到边界就地截住」的行为
        val body: @Composable () -> Unit = {
            if (wrapMode) {
                // 折行模式：每个逻辑行单独一个 Row，行号才能和「折成多行的那一行」逐行对齐。
                // 只有用户主动开启换行才走这条分支（长代码建节点会多一些），
                // 平时走下面那个只有两个 Text 的两列布局。
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp)
                ) {
                    lines.forEachIndexed { index, line ->
                        Row(modifier = Modifier.fillMaxWidth()) {
                            if (showLineNumbers) {
                                CodeLineNumber(
                                    text = (index + 1).toString(),
                                    width = gutterWidth,
                                    fontSize = codeFontSize,
                                    lineHeight = codeLineHeight,
                                    color = lineNumberColor
                                )
                                Spacer(Modifier.width(8.dp))
                            }
                            Text(
                                // 空行写成空格：Text("") 在 Compose 里量不出行高，整行会塌掉
                                text = line.ifEmpty { " " },
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(end = 12.dp),
                                fontFamily = FontFamily.Monospace,
                                fontSize = codeFontSize,
                                lineHeight = codeLineHeight,
                                softWrap = true,
                                color = color
                            )
                        }
                    }
                }
            } else {
                // 单行横滑模式：行号列钉在左边不跟着滑，代码体自己横向滚动。
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp)
                ) {
                    if (showLineNumbers) {
                        CodeLineNumber(
                            text = gutter,
                            width = gutterWidth,
                            fontSize = codeFontSize,
                            lineHeight = codeLineHeight,
                            color = lineNumberColor
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            // 拦截器置于 horizontalScroll 之前（即外层），才能获知行内剩余位移
                            .then(
                                if (blockHorizontalAtEdge) {
                                    Modifier.blockHorizontalAtEdge(hScroll)
                                } else {
                                    Modifier
                                }
                            )
                            .horizontalScroll(hScroll)
                    ) {
                        Text(
                            text = code,
                            modifier = Modifier.padding(end = 12.dp),
                            fontFamily = FontFamily.Monospace,
                            fontSize = codeFontSize,
                            lineHeight = codeLineHeight,
                            softWrap = false,
                            color = color
                        )
                    }
                }
            }
        }
        if (boundedBody) {
            BoundedScrollColumn(maxHeight = bodyMaxHeight) { body() }
        } else {
            Column(modifier = Modifier.fillMaxWidth()) { body() }
        }
    }
}

/**
 * 代码块的行号：等宽、右对齐、半透明灰，宽度按总行数固定成 2–3 位。
 * 与代码正文使用同一个 fontSize / lineHeight，逐行方能对齐。
 */
@Composable
private fun CodeLineNumber(
    text: String,
    width: Dp,
    fontSize: TextUnit,
    lineHeight: TextUnit,
    color: Color
) {
    Text(
        text = text,
        modifier = Modifier.width(width),
        fontFamily = FontFamily.Monospace,
        fontSize = fontSize,
        lineHeight = lineHeight,
        color = color,
        textAlign = TextAlign.End,
        // 行号本身不得折行：折行会使后续代码行整体偏移
        softWrap = false,
        maxLines = Int.MAX_VALUE
    )
}

/** 工具条图标按钮的边长：图标之外留出按压余量，与气泡尾部按钮同档（30dp）。 */
private val CodeToolbarButtonSize = 30.dp

/** 图标本体尺寸：小于按钮，涟漪才不会贴住图形。 */
private val CodeToolbarIconSize = 14.dp

/** 两枚按钮的间距：紧邻但不相接，避免连点时误触另一枚。 */
private val CodeToolbarGap = 2.dp

/**
 * 工具条保留「复制」的最小可用宽度。
 *
 * 两枚图标按钮合计约 62dp，小窗被拖到 48dp 时仍会溢出：
 * 窄于该阈值时先丢掉「复制」，只留语言标签与换行按钮（极窄窗口中的内容本就难以辨认）。
 */
private val ToolbarCopyMinWidth = 96.dp

/** 工具条上的一枚图标按钮：固定边长、圆角、整块可点，默认水波纹。 */
@Composable
private fun IconButton30(onClick: () -> Unit, glyph: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            .size(CodeToolbarButtonSize)
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        glyph()
    }
}

/**
 * 把代码块正文放进系统剪贴板；[label] 是剪贴板条目的显示名（「代码」「思考过程」等）。
 *
 * 空串直接忽略；API 33 起系统自带复制提示，所以只在更低版本手动弹「已复制」。
 */
internal fun copyCode(context: Context, code: String, label: String = "代码") {
    if (code.isEmpty()) return
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    manager?.setPrimaryClip(ClipData.newPlainText(label, code))
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        NoticeCenter.info("已复制")
    }
}

/* ------------------------------- 行内解析 ------------------------------- */

/** 尚未写入 AnnotatedString 的一段样式。 */
private class PendingSpan(val style: SpanStyle, val start: Int, val end: Int)

/** 尚未写入 AnnotatedString 的一段链接：文字已在 sb 中，只等 addLink。 */
private class PendingLink(val url: String, val start: Int, val end: Int)

/** 行内嵌套（粗体套代码等）的最大递归层数，防止病态输入。 */
private const val MAX_INLINE_DEPTH = 4

/** 一段正文里最多认这么多个链接：病态输入（整屏 URL）不至于建几万个节点。 */
private const val MAX_LINKS = 64

/** 链接色使用全局强调蓝；下划线是「该文字可点击」的唯一直接提示。 */
private fun linkStyles(linkColor: Color): TextLinkStyles = TextLinkStyles(
    style = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)
)

/**
 * 点链接之后去哪儿：交给 [LinkRouter]（聊天界面在场时注册成「进内置浏览页」）。
 *
 * 使用单例而不是每次新建：AnnotatedString 按原文缓存，若 listener 每次更换，
 * LinkAnnotation 的 equals 将始终不成立，进程级 LRU 缓存失去意义。
 */
private object LinkOpenListener : LinkInteractionListener {
    override fun onClick(link: LinkAnnotation) {
        val url = (link as? LinkAnnotation.Clickable)?.tag ?: return
        LinkRouter.open(url)
    }
}

/**
 * 行内解析入口：`**粗体**`、`*斜体*`、行内代码、链接与数学公式。
 *
 * 可见性为 internal 是为单测直接核对公式与货币判据；缓存入口见 [inlineAnnotatedCached]。
 */
internal fun inlineAnnotated(
    raw: String,
    fontSize: TextUnit,
    codeBackground: Color,
    linkColor: Color
): AnnotatedString {
    if (raw.isEmpty()) return AnnotatedString("")
    val sb = StringBuilder(raw.length)
    val spans = ArrayList<PendingSpan>()
    val links = ArrayList<PendingLink>()
    // 行内代码与公式中的网址不按链接处理：它们是供用户阅读与复制的文本，点击没有意义
    val codeRanges = ArrayList<IntArray>()
    collectInline(
        s = raw,
        base = SpanStyle(),
        fontSize = fontSize,
        codeFontSize = fontSize * 0.92f,
        codeBackground = codeBackground,
        depth = 0,
        sb = sb,
        spans = spans,
        links = links,
        codeRanges = codeRanges
    )
    // Markdown 链接之外，模型常将 URL 直接写入正文：此处补充裸链接识别
    autoLink(sb.toString(), links, codeRanges)
    return buildAnnotatedString {
        append(sb.toString())
        for (span in spans) {
            addStyle(span.style, span.start, span.end)
        }
        for (link in links) {
            addLink(LinkAnnotation.Clickable(link.url, linkStyles(linkColor), LinkOpenListener), link.start, link.end)
        }
    }
}

/**
 * 正文中的裸链接。字符白名单仅包含 URL 中实际出现的符号：
 * 因此「见 https://a.com/x。这是正文」会在中文句号处自然断开，不会将后续整句并入链接。
 */
private val BARE_URL_REGEX = Regex(
    "https?://[A-Za-z0-9\\-._~:/?#\\[\\]@!$&'()*+,;=%]+",
    RegexOption.IGNORE_CASE
)

/** 去掉地址尾巴上的标点（句末的句号、括号、问号不属于 URL）。 */
private fun trimUrlTail(raw: String): String {
    var end = raw.length
    while (end > 0) {
        val c = raw[end - 1]
        if (c in ".,;:!?'\"") {
            end--
            continue
        }
        // 仅当右括号数量多于左括号时才移除：维基百科式 Foo_(bar) 属于地址本身的一部分
        if (c == ')' || c == ']') {
            val open = if (c == ')') '(' else '['
            val slice = raw.substring(0, end)
            if (slice.count { it == c } > slice.count { it == open }) {
                end--
                continue
            }
        }
        break
    }
    return raw.substring(0, end)
}

private fun autoLink(text: String, links: MutableList<PendingLink>, codeRanges: List<IntArray>) {
    if (text.isEmpty()) return
    for (match in BARE_URL_REGEX.findAll(text)) {
        val trimmed = trimUrlTail(match.value)
        if (trimmed.length <= "https://".length || trimmed.endsWith("//")) continue
        val start = match.range.first
        val end = start + trimmed.length
        // 行内代码中的不建立链接；已被 [文字](地址) 占用的不重复挂载
        if (codeRanges.any { start < it[1] && it[0] < end }) continue
        if (links.any { start < it.end && it.start < end }) continue
        links.add(PendingLink(trimmed, start, end))
        if (links.size >= MAX_LINKS) return
    }
}

/** [文字](地址) 的命中结果：label 要再走一遍行内解析，end 是右括号之后的位置。 */
private class MarkdownLink(val label: String, val url: String, val end: Int)

private fun matchMarkdownLink(s: String, from: Int): MarkdownLink? {
    val closeBracket = s.indexOf(']', from + 1)
    if (closeBracket <= from + 1) return null
    if (closeBracket + 1 >= s.length || s[closeBracket + 1] != '(') return null
    val closeParen = s.indexOf(')', closeBracket + 2)
    if (closeParen <= closeBracket + 2) return null
    val url = normalizeLinkUrl(s.substring(closeBracket + 2, closeParen).trim()) ?: return null
    return MarkdownLink(s.substring(from + 1, closeBracket), url, closeParen + 1)
}

/** 只认 http/https（www. 开头补 https）；相对路径、mailto:、锚点一律不当链接。 */
private fun normalizeLinkUrl(raw: String): String? {
    if (raw.isEmpty()) return null
    val lower = raw.lowercase()
    return when {
        lower.startsWith("http://") || lower.startsWith("https://") -> raw
        lower.startsWith("www.") -> "https://" + raw
        else -> null
    }
}

/**
 * 逐字符扫描，将纯文本与样式区间分别收集。
 * 任何找不到配对分隔符的标记都原样 append，保证不丢字、不抛异常。
 */
private fun collectInline(
    s: String,
    base: SpanStyle,
    fontSize: TextUnit,
    codeFontSize: TextUnit,
    codeBackground: Color,
    depth: Int,
    sb: StringBuilder,
    spans: MutableList<PendingSpan>,
    links: MutableList<PendingLink>,
    codeRanges: MutableList<IntArray>
) {
    if (depth > MAX_INLINE_DEPTH) {
        sb.append(s)
        return
    }
    val n = s.length
    var i = 0
    while (i < n) {
        val ch = s[i]

        // 行内代码：只认同一行内成对的反引号
        if (ch == '`') {
            val close = s.indexOf('`', i + 1)
            if (close > i + 1) {
                val start = sb.length
                sb.append(s, i + 1, close)
                val codeStyle = SpanStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = codeFontSize,
                    background = codeBackground
                )
                spans.add(PendingSpan(base.merge(codeStyle), start, sb.length))
                // 记录该段为行内代码：其中的网址供用户手动复制，后续不建立链接
                codeRanges.add(intArrayOf(start, sb.length))
                // 行内代码若正好是本轮产出的文件路径，就地变成可点链接（对齐 DSH：
                // 只认精确路径或唯一 basename，歧义时保持不可点）
                if (links.size < MAX_LINKS) {
                    val token = s.substring(i + 1, close).trim()
                    FileLinkRouter.urlFor(token)?.let { url -> links.add(PendingLink(url, start, sb.length)) }
                }
                i = close + 1
            } else {
                sb.append(ch)
                i++
            }
            continue
        }

        // 反斜杠转义与 \(...\)、\[...\] 公式：
        // \\、\$ 按字面输出被转义的字符，不开启公式；\( 与 \[ 只有在配对且可解析时才渲染
        if (ch == '\\' && i + 1 < n) {
            val next = s[i + 1]
            when (next) {
                '\\', '$' -> {
                    sb.append(next)
                    i += 2
                    continue
                }
                '(' -> {
                    val end = findParenMathEnd(s, i)
                    if (end > i) {
                        val node = MathLatex.parse(s.substring(i + 2, end))
                        if (node != null) {
                            val start = sb.length
                            appendMathNode(node, sb, spans, fontSize)
                            if (sb.length > start) codeRanges.add(intArrayOf(start, sb.length))
                        } else {
                            // 已配对但无法解析：整段按原文显示
                            sb.append(s, i, end + 2)
                        }
                        i = end + 2
                        continue
                    }
                }
                '[' -> {
                    val end = findBracketMathEnd(s, i)
                    if (end > i) {
                        val node = MathLatex.parse(s.substring(i + 2, end))
                        if (node != null) {
                            val start = sb.length
                            appendMathNode(node, sb, spans, fontSize)
                            if (sb.length > start) codeRanges.add(intArrayOf(start, sb.length))
                        } else {
                            sb.append(s, i, end + 2)
                        }
                        i = end + 2
                        continue
                    }
                }
            }
        }

        // 数学公式：$...$ 行内，$$...$$ 出现在段落行内时按显示样式线性排版
        if (ch == '$') {
            if (i + 1 < n && s[i + 1] == '$') {
                val end = findDoubleDollarInlineEnd(s, i)
                if (end > i) {
                    val node = MathLatex.parse(s.substring(i + 2, end))
                    if (node != null) {
                        val start = sb.length
                        appendMathNode(node, sb, spans, fontSize)
                        if (sb.length > start) codeRanges.add(intArrayOf(start, sb.length))
                    } else {
                        sb.append(s, i, end + 2)
                    }
                    i = end + 2
                    continue
                }
                sb.append("$$")
                i += 2
                continue
            }
            val end = findDollarMathEnd(s, i)
            if (end > i) {
                val node = MathLatex.parse(s.substring(i + 1, end))
                if (node != null) {
                    val start = sb.length
                    appendMathNode(node, sb, spans, fontSize)
                    if (sb.length > start) codeRanges.add(intArrayOf(start, sb.length))
                } else {
                    sb.append(s, i, end + 1)
                }
                i = end + 1
                continue
            }
        }

        // Markdown 链接 [文字](地址)：方括号与地址均不显示，仅保留文字并附加「点击进入内置浏览页」
        if (ch == '[') {
            val mdLink = matchMarkdownLink(s, i)
            if (mdLink != null) {
                val start = sb.length
                // 文字部分同样经过一次行内解析：**粗体链接** 等写法在链接中不得失效
                collectInline(
                    s = mdLink.label,
                    base = base,
                    fontSize = fontSize,
                    codeFontSize = codeFontSize,
                    codeBackground = codeBackground,
                    depth = depth + 1,
                    sb = sb,
                    spans = spans,
                    links = links,
                    codeRanges = codeRanges
                )
                // 链接文字为空（[](url)）时不挂载链接，避免产生不可见的点击区域
                if (sb.length > start) links.add(PendingLink(mdLink.url, start, sb.length))
                i = mdLink.end
                continue
            }
        }

        // 强调：** / __ 为粗体，* / _ 为斜体
        if (ch == '*' || ch == '_') {
            val doubled = i + 1 < n && s[i + 1] == ch
            val delimLen = if (doubled) 2 else 1
            // 单个下划线要求词边界，避免把 snake_case 当成斜体
            val openOk = !(ch == '_' && delimLen == 1) || i == 0 || !s[i - 1].isLetterOrDigit()
            if (openOk) {
                val close = findEmphasisClose(s, i + delimLen, ch, delimLen)
                if (close > i) {
                    val style = if (delimLen == 2) {
                        SpanStyle(fontWeight = FontWeight.Bold)
                    } else {
                        SpanStyle(fontStyle = FontStyle.Italic)
                    }
                    val start = sb.length
                    collectInline(
                        s = s.substring(i + delimLen, close),
                        base = base.merge(style),
                        fontSize = fontSize,
                        codeFontSize = codeFontSize,
                        codeBackground = codeBackground,
                        depth = depth + 1,
                        sb = sb,
                        spans = spans,
                        links = links,
                        codeRanges = codeRanges
                    )
                    spans.add(PendingSpan(style, start, sb.length))
                    i = close + delimLen
                    continue
                }
            }
            // 未配对：按字面输出分隔符本身
            sb.append(s, i, i + delimLen)
            i += delimLen
            continue
        }

        sb.append(ch)
        i++
    }
}

/**
 * 把公式语法树写入行内文本与样式区间。
 *
 * 行内公式与正文处在同一段 [AnnotatedString] 中，参与折行与选字，复制时保留公式文本；
 * 上下标以较小字号加基线偏移表现，不改变行高基准。
 */
private fun appendMathNode(
    node: MathNode,
    sb: StringBuilder,
    spans: MutableList<PendingSpan>,
    fontSize: TextUnit
) {
    for (run in renderInlineMath(node)) {
        if (run.text.isEmpty()) continue
        val start = sb.length
        sb.append(run.text)
        var style = SpanStyle()
        if (run.italic) style = style.copy(fontStyle = FontStyle.Italic)
        if (run.bold) style = style.copy(fontWeight = FontWeight.Bold)
        if (run.scale != 1f) style = style.copy(fontSize = fontSize * run.scale)
        if (run.shiftEm != 0f) {
            // 基线偏移是相对公式基准字号的比例，换算成相对该片段自身字号的倍率
            style = style.copy(baselineShift = BaselineShift(run.shiftEm / run.scale))
        }
        if (style != SpanStyle()) spans.add(PendingSpan(style, start, sb.length))
    }
}

/** 从 from 开始找能作为闭合符的位置；找不到返回 -1。 */
private fun findEmphasisClose(s: String, from: Int, ch: Char, delimLen: Int): Int {
    val n = s.length
    var j = from
    while (j <= n - delimLen) {
        val hit = if (delimLen == 2) s[j] == ch && s[j + 1] == ch else s[j] == ch
        if (hit) {
            val after = j + delimLen
            // 包裹的正文非空，且首尾不得为空白
            val innerOk = j > from && !s[from].isWhitespace() && !s[j - 1].isWhitespace()
            // 闭合符后不得紧跟同类字符，避免 `***` 这类混合序列误判
            val tailOk = after >= n || s[after] != ch
            if (innerOk && tailOk) {
                // 单个下划线还要求词尾边界
                if (ch != '_' || delimLen == 2 || after >= n || !s[after].isLetterOrDigit()) {
                    return j
                }
            }
        }
        j++
    }
    return -1
}

/* ------------------------------- 块级解析 ------------------------------- */

/**
 * 按块包裹双击手势：回调为 null 时不包裹任何内容，也不挂载 `pointerInput` 修饰符，
 * 调用方的手势行为与启用前完全一致。
 *
 * 包裹层仅在回调非空时存在，且不消费单击与长按：子节点的链接点击、代码块横滑
 * 与外层的选择文本长按均照常生效。拖动与惯性滑动在位移超限时即取消识别，
 * 不会误触发双击。
 */
@Composable
private fun TappableBlock(
    index: Int,
    onDoubleTap: ((Int) -> Unit)?,
    content: @Composable () -> Unit
) {
    // 回调经 rememberUpdatedState 读取：父级每次重组都会新建 lambda，
    // 若把它放进 pointerInput 的键里，手势状态机将在朗读进度每次刷新时被重置，
    // 两次点按之间若发生重组，双击将无法被识别。
    val currentTap by rememberUpdatedState(onDoubleTap)
    if (onDoubleTap == null) {
        content()
    } else {
        Box(
            modifier = Modifier.pointerInput(index) {
                awaitEachGesture {
                    val down1 = awaitFirstDown(requireUnconsumed = false)
                    val up1 = waitForUpOrCancellation()
                    // 返回 null = 抬起前事件被滚动等消费：这是拖动，不是点按
                    if (up1 == null) return@awaitEachGesture
                    val down2 = withTimeoutOrNull(viewConfiguration.doubleTapTimeoutMillis * 2L) {
                        awaitFirstDown(requireUnconsumed = false)
                    } ?: return@awaitEachGesture
                    val up2 = waitForUpOrCancellation()
                    // 同一块内的两次有效点按即跳段：块就是跳转单位，
                    // 落点在块内的远近不影响语义，因此不再做落点间距校验
                    if (up2 != null) currentTap?.invoke(index)
                }
            }
        ) {
            content()
        }
    }
}

/** 表格列的对齐方式，来自分隔行里的冒号位置。 */
internal enum class MdAlign { START, CENTER, END }

internal sealed interface MdBlock {
    /**
     * 段落。
     *
     * [math] 为 true 时表示这是一个块级数学公式块：[content] 是 LaTeX 源码（不含外层分隔符），
     * 由二维公式排版渲染。仍按段落块承载的原因：朗读脚本按块序列计数下标，复用段落块
     * 可保持块下标与朗读单元一一对应；朗读时公式块跳过，不读 LaTeX 源码。
     */
    data class Paragraph(val content: String, val math: Boolean = false) : MdBlock
    data class Heading(val level: Int, val content: String) : MdBlock
    data class ListItem(val marker: String, val content: String, val indent: Int) : MdBlock
    data class Code(val code: String, val lang: String) : MdBlock
    /** 表格：表头、逐列对齐、数据行；数据行的单元格数已按表头补齐或截断。 */
    data class Table(
        val header: List<String>,
        val aligns: List<MdAlign>,
        val rows: List<List<String>>
    ) : MdBlock
    /** 空行留白：仅在 [MarkdownText] 的 keepBlankLines 开启时产生。 */
    data object Blank : MdBlock
    data object Divider : MdBlock
    /** 引用块：连续的「>」行合成一段，左侧加一条竖线。 */
    data class Quote(val content: String) : MdBlock
}

private val BULLET_REGEX = Regex("^(\\s*)[-*+]\\s+(.*)$")
private val ORDERED_REGEX = Regex("^(\\s*)(\\d{1,3})[.)]\\s+(.*)$")
private val HEADING_REGEX = Regex("^(#{1,3})\\s+(.*)$")
private val DIVIDER_REGEX = Regex("^([-*_])\\1{2,}$")

/** 单张表最多认这么多数据行：病态输入不至于一次建出上万行节点。 */
private const val MAX_TABLE_ROWS = 200

/** 该行是否是表格行：跳过转义后仍含至少一个竖线。 */
private fun isTableRow(line: String): Boolean {
    val text = line.trim()
    if (text.isEmpty()) return false
    var index = 0
    while (index < text.length) {
        val ch = text[index]
        // 转义对整体跳过两格，`\|` 不算分隔符
        if (ch == '\\') {
            index += 2
            continue
        }
        if (ch == '|') return true
        index++
    }
    return false
}

/** 围栏起止行：表格不得把紧随其后的代码块吞进数据行。 */
private fun isFenceLine(line: String): Boolean {
    val text = line.trim()
    return text.startsWith("```") || text.startsWith("~~~")
}

/** 按未转义的竖线切分单元格；首尾竖线不产生空列，`\|` 还原成字面竖线。 */
private fun splitTableRow(line: String): List<String> {
    var text = line.trim()
    if (text.startsWith("|")) text = text.substring(1)
    if (text.endsWith("|") && !text.endsWith("\\|")) text = text.dropLast(1)
    val cells = ArrayList<String>(4)
    val cell = StringBuilder()
    var index = 0
    while (index < text.length) {
        val ch = text[index]
        if (ch == '\\' && index + 1 < text.length && text[index + 1] == '|') {
            cell.append('|')
            index += 2
            continue
        }
        if (ch == '|') {
            cells.add(cell.toString().trim())
            cell.setLength(0)
            index++
            continue
        }
        cell.append(ch)
        index++
    }
    cells.add(cell.toString().trim())
    return cells
}

/** 解析分隔行：每个单元格只能由冒号与连字符组成，否则返回 null，整块退回段落。 */
private fun parseTableAligns(cells: List<String>): List<MdAlign>? {
    if (cells.isEmpty()) return null
    val aligns = ArrayList<MdAlign>(cells.size)
    for (raw in cells) {
        var text = raw.trim()
        val left = text.startsWith(":")
        // 单个冒号（":"）不是分隔符：左侧冒号已被剥离后必须仍有连字符
        val right = text.endsWith(":") && text.length > 1
        if (left) text = text.substring(1)
        if (right) text = text.dropLast(1)
        if (text.isEmpty() || text.any { it != '-' }) return null
        aligns.add(
            when {
                left && right -> MdAlign.CENTER
                right -> MdAlign.END
                else -> MdAlign.START
            }
        )
    }
    return aligns
}

/**
 * 进程级缓存：列表滚出屏幕后 Composable 会被回收，remember 无法保留解析结果。
 *
 * 容量按条目数设置（长对话单屏十余段，64 条足以覆盖来回滚动），key 使用原文与样式参数，
 * 命中即复用，滑回时不再重新切分与构建 AnnotatedString。
 */
// 懒初始化：JVM 单测直接调用 parseMarkdown 时不能触发 android.util.LruCache 桩的构造
private val mdBlocksCache by lazy { android.util.LruCache<String, List<MdBlock>>(64) }
private val inlineCache by lazy { android.util.LruCache<String, AnnotatedString>(128) }

private fun parseMarkdownCached(source: String, keepBlankLines: Boolean): List<MdBlock> {
    // 同一段原文在两种模式下解析结果不同，缓存 key 必须包含模式，否则一种模式会读取另一种模式的结果
    val key = (if (keepBlankLines) "B:" else "N:") + source
    mdBlocksCache.get(key)?.let { return it }
    val parsed = parseMarkdown(source, keepBlankLines)
    mdBlocksCache.put(key, parsed)
    return parsed
}

private fun inlineAnnotatedCached(
    content: String,
    fontSize: TextUnit,
    codeBackground: Color,
    linkColor: Color
): AnnotatedString {
    // 链接色必须进 key：否则浅色解析出的蓝会被深色直接命中，深色下链接仍是那支暗蓝
    // 产物代次同样进 key：同一段文字在不同会话里是否可点并不相同
    val key = content.length.toString() + "|" + fontSize.value + "|" + codeBackground.value +
        "|" + linkColor.value + "|" + FileLinkRouter.generation + "|" + content
    inlineCache.get(key)?.let { return it }
    val built = inlineAnnotated(content, fontSize, codeBackground, linkColor)
    inlineCache.put(key, built)
    return built
}

/**
 * 增量 Markdown 解析器。
 *
 * 流式回复每帧只在尾部追加文本。除空行去重依赖前一块之外，各块解析互不依赖，
 * 因此只要找到「追加内容无法再改写的行边界」，边界之前的块整段复用，只重解析边界之后的行。
 *
 * 边界规则：
 *  - 末块仍可能生长（段落、表格、引用、未闭合围栏）→ 复用除末块外的全部块，从末块起始行重解析；
 *  - 末块已定型且文本以换行结束 → 复用全部块，只重解析末尾空行；
 *  - 其余（末行还没写完）→ 从末块起始行重解析。
 */
internal class MarkdownParser {

    /** 某个文本前缀的解析快照；多槽位避免「正文与工具输出交替刷新」互相顶掉。 */
    private class Snapshot(
        val keepBlankLines: Boolean,
        val text: String,
        val lines: List<String>,
        val blocks: List<MdBlock>,
        /** 与 [blocks] 一一对应的块起始行。 */
        val starts: IntArray,
        /** 下次追加时可从这一行开始重解析。 */
        val boundary: Int,
        /** [blocks] 中可复用的前缀块数。 */
        val reuseBlocks: Int,
        /** 最后一个非空行块的下标；-1 表示没有。 */
        val contentIndex: Int,
        val contentMayGrow: Boolean,
        /** 最后一个非空行块之前那一块的起始行；-1 表示没有。 */
        val prevContentStart: Int
    )

    private val slots = arrayOfNulls<Snapshot>(4)

    @Synchronized
    fun parse(source: String, keepBlankLines: Boolean): List<MdBlock> {
        val text = normalizeLineEndings(source)
        var best: Snapshot? = null
        for (slot in slots) {
            if (slot == null || slot.keepBlankLines != keepBlankLines) continue
            if (slot.text == text) return slot.blocks
            if (text.startsWith(slot.text) && (best == null || slot.text.length > best.text.length)) best = slot
        }

        val prev = best
        val lines: List<String>
        val reused: List<MdBlock>
        val from: Int
        val prior: MdBlock?
        if (prev == null) {
            lines = text.split('\n')
            reused = emptyList()
            from = 0
            prior = null
        } else {
            // 旧行列表的末行可能被追加内容改写，其余行原样保留，避免整串重新切分
            val appended = text.substring(prev.text.length)
            val merged = ArrayList<String>(prev.lines.size + 8)
            merged.addAll(prev.lines.subList(0, prev.lines.size - 1))
            merged.addAll((prev.lines.last() + appended).split('\n'))
            lines = merged
            reused = prev.blocks.subList(0, prev.reuseBlocks)
            from = prev.boundary
            prior = reused.lastOrNull()
        }

        val tail = parseTail(lines, from, keepBlankLines, prior)
        val blocks: List<MdBlock>
        val starts: IntArray
        if (tail.blocks.isEmpty()) {
            blocks = reused
            starts = when {
                prev == null -> IntArray(0)
                else -> prev.starts.copyOf(prev.reuseBlocks)
            }
        } else {
            blocks = if (reused.isEmpty()) {
                tail.blocks
            } else {
                ArrayList<MdBlock>(reused.size + tail.blocks.size).apply {
                    addAll(reused)
                    addAll(tail.blocks)
                }
            }
            starts = IntArray(reused.size + tail.starts.size) { index ->
                if (index < reused.size) prev!!.starts[index] else tail.starts[index - reused.size]
            }
        }

        val tailContent = lastContentIndex(tail.blocks)
        val contentIndex: Int
        val contentMayGrow: Boolean
        val prevContentStart: Int
        if (tailContent >= 0) {
            contentIndex = reused.size + tailContent
            contentMayGrow = tail.mayGrow[tailContent]
            prevContentStart = when {
                tailContent > 0 -> tail.starts[tailContent - 1]
                reused.isNotEmpty() -> prev!!.starts[reused.size - 1]
                else -> -1
            }
        } else {
            contentIndex = prev?.contentIndex ?: -1
            contentMayGrow = prev?.contentMayGrow ?: false
            prevContentStart = prev?.prevContentStart ?: -1
        }
        // 末个非空行块之后的空行不影响它；但空行被写成内容时，可能把前一段「段落」改判为表头。
        // 只有「末行确实是空行」才能只重解析这一行：形如结束围栏的行单独解析会被当成新的起始围栏。
        val boundary = when {
            contentIndex !in blocks.indices -> 0
            !contentMayGrow && lines.last().isBlank() -> lines.size - 1
            blocks[contentIndex] is MdBlock.Paragraph && prevContentStart >= 0 -> prevContentStart
            else -> starts[contentIndex]
        }
        val reuseBlocks = countStartsBelow(starts, boundary)
        remember(
            Snapshot(
                keepBlankLines, text, lines, blocks, starts,
                boundary, reuseBlocks, contentIndex, contentMayGrow, prevContentStart
            ),
            prev
        )
        return blocks
    }

    private fun remember(snapshot: Snapshot, prev: Snapshot?) {
        val old = slots.indexOf(prev)
        val free = slots.indexOf(null)
        val index = when {
            old >= 0 -> old
            free >= 0 -> free
            else -> {
                var victim = 0
                for (k in 1 until slots.size) {
                    if (slots[k]!!.text.length < slots[victim]!!.text.length) victim = k
                }
                victim
            }
        }
        slots[index] = snapshot
    }
}

private class Tail(
    val blocks: List<MdBlock>,
    val starts: IntArray,
    val mayGrow: BooleanArray
)

private fun lastContentIndex(blocks: List<MdBlock>): Int {
    for (index in blocks.indices.reversed()) {
        if (blocks[index] !is MdBlock.Blank) return index
    }
    return -1
}

/** [starts] 升序，返回起始行严格小于 [boundary] 的块数。 */
private fun countStartsBelow(starts: IntArray, boundary: Int): Int {
    var low = 0
    var high = starts.size
    while (low < high) {
        val mid = (low + high) ushr 1
        if (starts[mid] < boundary) low = mid + 1 else high = mid
    }
    return low
}

/**
 * 从 [from] 行起切片。逐行处理，未闭合的围栏会把剩下的所有行都收进代码块。
 *
 * [priorLast] 是复用前缀的最后一块，只用于空行去重（连续空行只留一段留白）。
 */
private fun parseTail(
    lines: List<String>,
    from: Int,
    keepBlankLines: Boolean,
    priorLast: MdBlock?
): Tail {
    val blocks = ArrayList<MdBlock>(8)
    val starts = ArrayList<Int>(8)
    val grows = ArrayList<Boolean>(8)

    fun add(block: MdBlock, start: Int, mayGrow: Boolean) {
        blocks.add(block)
        starts.add(start)
        grows.add(mayGrow)
    }

    var i = from
    while (i < lines.size) {
        val raw = lines[i]
        val trimmed = raw.trim()

        // 1. 围栏代码块（含未闭合）
        val fence = when {
            trimmed.startsWith("```") -> "```"
            trimmed.startsWith("~~~") -> "~~~"
            else -> null
        }
        if (fence != null) {
            // "```kotlin" 的首个词当语言标识，只用于代码块工具条展示
            val lang = trimmed.removePrefix(fence).trim()
            val body = StringBuilder()
            var closed = false
            var j = i + 1
            while (j < lines.size) {
                val candidate = lines[j].trim()
                if (candidate.startsWith(fence) && candidate.removePrefix(fence).trim().isEmpty()) {
                    closed = true
                    break
                }
                if (body.isNotEmpty()) body.append('\n')
                // 仅移除行尾空白：行首前导空格必须原样保留，否则缩进会消失
                body.append(lines[j].replace("\t", "    ").trimEnd())
                j++
            }
            // 只去首尾空行，保留每行前导空格
            // 未闭合围栏会把后续行继续收进来，属于仍可能生长的末块
            add(MdBlock.Code(trimBlankEdges(body.toString()), lang), i, mayGrow = !closed)
            i = if (closed) j + 1 else lines.size
            continue
        }

        // 2. 空行：默认只作分隔，不产生块（块间距统一由 Column 控制）；
        //    用户气泡打开 keepBlankLines 时留一段空白，连续多个空行也只留一段
        if (trimmed.isEmpty()) {
            val last = if (blocks.isNotEmpty()) blocks.last() else priorLast
            if (keepBlankLines && last != null && last !is MdBlock.Blank) {
                add(MdBlock.Blank, i, mayGrow = false)
            }
            i++
            continue
        }

        // 2.1 块级数学公式：$$...$$ 与 \[...\]（可独占一行或跨多行；未闭合与不可解析按原文显示）
        val mathBlock = parseMathBlock(lines, i)
        if (mathBlock != null) {
            add(mathBlock.block, i, mayGrow = mathBlock.mayGrow)
            i = mathBlock.nextLine
            continue
        }

        // 3. 标题
        val heading = HEADING_REGEX.matchEntire(trimmed)
        if (heading != null) {
            add(
                MdBlock.Heading(heading.groupValues[1].length, heading.groupValues[2].trim()),
                i,
                mayGrow = false
            )
            i++
            continue
        }

        // 4. 分隔线（先于列表判断，"---" 优先当分隔线）
        if (DIVIDER_REGEX.matches(trimmed)) {
            add(MdBlock.Divider, i, mayGrow = false)
            i++
            continue
        }

        // 5. 表格：表头行 + 对齐分隔行 + 连续数据行。
        // 识别条件是「下一行能解析成等列数的分隔行」，正文里孤立的竖线不会被误判；
        // 流式输出时只写了一半（表头已出、分隔行未出）的那一瞬仍按段落显示，补齐即转为表格。
        if (isTableRow(raw)) {
            val header = splitTableRow(raw)
            val aligns = if (i + 1 < lines.size) parseTableAligns(splitTableRow(lines[i + 1])) else null
            if (aligns != null && aligns.size == header.size) {
                val rows = ArrayList<List<String>>(8)
                var j = i + 2
                while (j < lines.size && rows.size < MAX_TABLE_ROWS &&
                    isTableRow(lines[j]) && !isFenceLine(lines[j])
                ) {
                    val cells = splitTableRow(lines[j])
                    // 列数以表头为准：多余列丢弃、缺列补空，渲染层不必再处理参差
                    rows.add(List(header.size) { index -> cells.getOrElse(index) { "" } })
                    j++
                }
                // 后续数据行会继续并入本表，属于仍可能生长的末块
                add(MdBlock.Table(header, aligns, rows), i, mayGrow = true)
                i = j
                continue
            }
        }

        // 6. 无序列表
        val bullet = BULLET_REGEX.matchEntire(raw)
        if (bullet != null) {
            add(
                MdBlock.ListItem(
                    marker = "• ",
                    content = bullet.groupValues[2].trim(),
                    indent = indentLevelOf(bullet.groupValues[1])
                ),
                i,
                mayGrow = false
            )
            i++
            continue
        }

        // 7. 有序列表：保留原序号
        val ordered = ORDERED_REGEX.matchEntire(raw)
        if (ordered != null) {
            add(
                MdBlock.ListItem(
                    marker = ordered.groupValues[2] + ". ",
                    content = ordered.groupValues[3].trim(),
                    indent = indentLevelOf(ordered.groupValues[1])
                ),
                i,
                mayGrow = false
            )
            i++
            continue
        }

        // 8. 引用块：连续的「>」行合成一段，去掉标记后按段落渲染
        if (trimmed.startsWith(">")) {
            val body = StringBuilder()
            var j = i
            while (j < lines.size && lines[j].trim().startsWith(">")) {
                if (body.isNotEmpty()) body.append('\n')
                body.append(lines[j].trim().removePrefix(">").removePrefix(" ").trimEnd())
                j++
            }
            // 后续「>」行会继续并入本段引用
            add(MdBlock.Quote(body.toString().trim()), i, mayGrow = true)
            i = j
            continue
        }

        // 9. 普通段落：下一行若是表格分隔行，本行会改判为表头，属于仍可能生长的末块。
        //    行内出现可解析的 $$...$$ 或 \[...\] 时拆为正文与公式块，公式单独成块。
        val pieces = splitDisplayMathLine(trimmed)
        if (pieces.size > 1 || pieces.firstOrNull() is MathLinePiece.Display) {
            for (piece in pieces) {
                when (piece) {
                    is MathLinePiece.Display -> add(
                        MdBlock.Paragraph(piece.source, math = true),
                        i,
                        mayGrow = true
                    )
                    is MathLinePiece.Text -> {
                        val text = piece.text.trim()
                        if (text.isNotEmpty()) add(MdBlock.Paragraph(text), i, mayGrow = true)
                    }
                }
            }
            i++
            continue
        }
        add(MdBlock.Paragraph(trimmed), i, mayGrow = true)
        i++
    }
    return Tail(blocks, starts.toIntArray(), grows.toBooleanArray())
}

/** 块级公式的解析结果：块、下一行下标与是否可能继续生长。 */
private class ParsedMathBlock(val block: MdBlock, val nextLine: Int, val mayGrow: Boolean)

/**
 * 尝试把从 [i] 行起的块级公式（`$$...$$` 或 `\[...\]`）解析成块。
 *
 * 返回 null 表示本行不是块级公式起始行，或闭符之后还有文字（交由段落分支的行内公式拆分处理）。
 * 未闭合（流式输出未写完）或已闭合但无法解析时，返回按原文显示的段落块：不抛异常、不吞字符。
 */
private fun parseMathBlock(lines: List<String>, i: Int): ParsedMathBlock? {
    val trimmed = lines[i].trim()
    val opener: String
    val closer: String
    when {
        trimmed.startsWith("$$") -> {
            opener = "$$"
            closer = "$$"
        }
        trimmed.startsWith("\\[") -> {
            opener = "\\["
            closer = "\\]"
        }
        else -> return null
    }
    val rest = trimmed.substring(opener.length)
    val singleClose = rest.indexOf(closer)
    if (singleClose >= 0) {
        val tail = rest.substring(singleClose + closer.length).trim()
        if (tail.isNotEmpty()) return null
        val content = rest.substring(0, singleClose).trim()
        if (content.isNotEmpty() && MathLatex.parse(content) != null) {
            return ParsedMathBlock(MdBlock.Paragraph(content, math = true), i + 1, mayGrow = false)
        }
        return ParsedMathBlock(MdBlock.Paragraph(trimmed), i + 1, mayGrow = true)
    }
    var j = i + 1
    while (j < lines.size) {
        val candidate = lines[j].trim()
        val closeIndex = candidate.indexOf(closer)
        if (closeIndex >= 0 && candidate.substring(closeIndex + closer.length).trim().isEmpty()) {
            val body = buildString {
                if (rest.isNotEmpty()) append(rest)
                for (k in i + 1 until j) {
                    append('\n')
                    append(lines[k].trim())
                }
                val lastPart = candidate.substring(0, closeIndex)
                if (lastPart.isNotEmpty()) {
                    append('\n')
                    append(lastPart)
                }
            }.trim()
            if (body.isNotEmpty() && MathLatex.parse(body) != null) {
                return ParsedMathBlock(MdBlock.Paragraph(body, math = true), j + 1, mayGrow = false)
            }
            val raw = lines.subList(i, j + 1).joinToString("\n") { it.trim() }.trim()
            return ParsedMathBlock(MdBlock.Paragraph(raw), j + 1, mayGrow = true)
        }
        j++
    }
    // 未闭合：剩余行整体按原文显示，保留原文中的定界符
    val raw = lines.subList(i, lines.size).joinToString("\n") { it.trim() }.trimEnd()
    return ParsedMathBlock(MdBlock.Paragraph(raw), lines.size, mayGrow = true)
}

private fun normalizeLineEndings(source: String): String =
    if (source.indexOf('\r') >= 0) source.replace("\r\n", "\n").replace('\r', '\n') else source

private val markdownParser = MarkdownParser()

internal fun parseMarkdown(source: String, keepBlankLines: Boolean = false): List<MdBlock> =
    markdownParser.parse(source, keepBlankLines)

/** 行首缩进折算层级（2 空格算一层，最多 3 层，避免深层列表跑出屏幕）。 */
private fun indentLevelOf(leading: String): Int {
    val spaces = leading.length
    if (spaces <= 0) return 0
    return (spaces / 2).coerceIn(0, 3)
}

/**
 * 代码块只去掉首尾的空行，每行前导空格（缩进）原样保留。
 * 解析时逐行仅执行 trimEnd，因此此处是唯一修改空白的位置。
 */
private fun trimBlankEdges(code: String): String {
    if (code.isEmpty()) return code
    val lines = code.split('\n')
    var start = 0
    var end = lines.lastIndex
    while (start <= end && lines[start].isBlank()) start++
    while (end >= start && lines[end].isBlank()) end--
    if (start > end) return ""
    return lines.subList(start, end + 1).joinToString("\n")
}
