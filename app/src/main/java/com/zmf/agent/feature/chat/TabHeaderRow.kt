package com.zmf.agent.feature.chat

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zmf.agent.uikit.common.TopIconButton
import com.zmf.agent.uikit.glass.GlassBandOverlay
import com.zmf.agent.uikit.icons.PlusIcon
import kotlin.math.roundToInt

/**
 * 独立页的顶栏：返回、标签条与页级动作共用一行。
 *
 * 选中条目即当前页面的名字，因此不再另起一行写静态标题——「浏览」「预览」「计划」三页
 * 原先都是「标题行 + 标签条」两行，标签条并入后顶栏稳定在 44–48dp（`_Docs/UI与配色规范.md` §4.6）。
 *
 * @param items 标签条目；选中项的文本充当页面标题，过长时省略
 * @param onBack 返回主页；不关闭页面内容
 * @param onAddTab 标签区右侧的加号（预览页用它打开管理标签页）；null 表示不画
 * @param actions 页级动作（刷新、导出等），排在加号右侧、固定不参与横滑
 */
@Composable
internal fun TabHeaderRow(
    items: List<TabStripItem>,
    selectedKey: String?,
    onSelect: (String) -> Unit,
    onClose: (String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onAddTab: (() -> Unit)? = null,
    entryToken: Any? = null,
    actions: @Composable RowScope.() -> Unit = {}
) {
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(44.dp)
            // 压缩：左右内距收到 2dp，把顶栏宽度尽量让给标签条（判据：标签条可用宽度增加）
            .padding(start = 2.dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TopIconButton(glyph = "←", onClick = onBack)
        // 标签条按当前枚数均分返回键与动作区之间的宽度：两枚时各自收窄，尽量一屏看全；
        // 单枚上限 190dp，枚数再多则落到 96dp 下限后转为横向滑动。
        Box(modifier = Modifier.weight(1f)) {
            // 标签条处再叠一层与所在区域同参数的玻璃（同一 σ、同一 α 渐变、同一 DstIn 叠法），
            // 与顶栏玻璃蒙版相乘，标签处遮蔽更深。不接玻璃的页面（没有内容层）自动不画。
            GlassBandOverlay(modifier = Modifier.matchParentSize())
            BoxWithConstraints {
                val count = items.size.coerceAtLeast(1)
                // 先按标题内容算自然宽度（文本 + 40dp 槽位），再按可用宽度等比缩小，下限 96dp；
                // 缩小后仍放不下时保持最小宽度并转横向滚动。短标题不再被均分宽度拉长。
                val usable = (maxWidth - 8.dp - 6.dp * (count - 1)).coerceAtLeast(0.dp)
                val natural = items.map { item ->
                    val textPx = textMeasurer.measure(
                        text = item.label,
                        style = TextStyle(fontSize = 13.sp)
                    ).size.width
                    val textDp = with(density) { textPx.toDp() }
                    (textDp + 40.dp).coerceIn(96.dp, 190.dp)
                }
                val naturalSum = natural.fold(0.dp) { acc, width -> acc + width }
                val widths = if (naturalSum <= usable || naturalSum.value <= 0f) {
                    natural
                } else {
                    val factor = usable.value / naturalSum.value
                    val scaled = natural.map { (it * factor).coerceAtLeast(96.dp) }
                    val scaledSum = scaled.fold(0.dp) { acc, width -> acc + width }
                    if (scaledSum > usable) List(count) { 96.dp } else scaled
                }
                TabStrip(
                    items = items,
                    selectedKey = selectedKey,
                    onSelect = onSelect,
                    onClose = onClose,
                    modifier = Modifier.fillMaxWidth(),
                    horizontalPadding = 4.dp,
                    maxItemWidth = 190.dp,
                    itemWidths = widths,
                    entryToken = entryToken
                )
            }
        }
        if (onAddTab != null) {
            TopIconButton(
                icon = PlusIcon,
                contentDescription = "打开新标签页",
                size = 32.dp,
                onClick = onAddTab
            )
        }
        actions()
    }
}

/**
 * 可随滑动收起的顶栏容器，两种放置方式：
 *
 * - [reserveSpace] = true（预览页）：顶栏占正文空间，收起后正文实打实多出一行。正文是预加载好的
 *   Compose 内容，高度变化不会让内容跳位。
 * - [reserveSpace] = false（浏览页）：顶栏尺寸不变、整块向上平移出屏，网页始终按原尺寸排版。
 *   网页以视口高度（100vh）布局，只要视图高度变一点就会重排：内容下移、顶部露出空白带、
 *   底部输入框被顶出屏幕——所以这里绝不能占位。代价是展开时压住网页顶部一条，与 via 一致。
 *
 * @param opaque 是否用页面底色铺一层。接了玻璃的页面（预览、浏览）传 false：带区要透出后面的
 *   玻璃面/网页，自己再铺一层底色就把玻璃盖掉了。
 */
@Composable
internal fun HideableHeader(
    visible: Boolean,
    modifier: Modifier = Modifier,
    reserveSpace: Boolean = true,
    /** 由调用方驱动的展开进度（1 展开 / 0 收起）；&lt; 0 时用内部动画。 */
    progress: Float = -1f,
    /** 顶栏实际高度（px）：浏览页据此在网页上方留出等高的空位（占位立即变化、动画只走视觉）。 */
    onHeight: (Int) -> Unit = {},
    opaque: Boolean = true,
    content: @Composable () -> Unit
) {
    val inner by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
        label = "header-hide"
    )
    val p = if (progress >= 0f) progress else inner
    Layout(
        modifier = modifier.clipToBounds(),
        content = {
            if (opaque) {
                Surface(color = MaterialTheme.colorScheme.background) { content() }
            } else {
                content()
            }
        }
    ) { measurables, constraints ->
        val placeables = measurables.map {
            it.measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
        }
        val height = placeables.maxOfOrNull { it.height } ?: 0
        if (height > 0) onHeight(height)
        val width = placeables.maxOfOrNull { it.width } ?: constraints.maxWidth
        if (reserveSpace) {
            val shown = (height * p).roundToInt().coerceIn(0, height)
            layout(width, shown) { placeables.forEach { it.place(0, shown - height) } }
        } else {
            val offset = ((p - 1f) * height).roundToInt()
            // 完全收起时把自身体积压到 0：否则那块看不见的区域仍会拦住网页顶部的点击
            val own = if (p > 0f) height else 0
            layout(width, own) { placeables.forEach { it.place(0, offset) } }
        }
    }
}
