package com.zmf.agent.uikit.glass

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 带顶部玻璃带的页面骨架（第三十六批按椒盐音乐连续帧重新扒制）。
 *
 * ## 与椒盐同构的四条实测判据（`第三十六批\玻璃连续帧\规格v2.md`）
 *
 *  - **带内是同一份内容的模糊副本**：同坐标、同尺度（跨帧互相关 dy 差 ≤1dp、x 位移 0、缩放 1.00）。
 *  - **模糊 σ ≈ 5.3dp**（16px @3.0x），深浅两色、全带高恒定。
 *  - **不透明度自下而上渐隐**：α(y) 从带顶 0（实测 54.3dp 处为 0）线性升到带底 0.95；
 *    空处逐位等于页面底色 ⇒ **没有白/黑洗色层**，雾感全部来自「模糊 × α」。
 *  - **带底 1 行硬切、无高光线**：那道「分界线」不是画出来的，是被切断的模糊内容本身；
 *    没有内容经过时两边同底色，边自然消失。
 *
 * ## 机制（三层嵌套，各管一件事）
 *
 * ```
 * 带高裁剪层            clipToBounds()
 *   └ 不透明度渐变层    graphicsLayer { compositingStrategy = Offscreen } + DstIn 纵向 α 渐变
 *       └ 模糊层        graphicsLayer { renderEffect = BlurEffect(σ) } + drawLayer(contentLayer)
 * ```
 *
 *  - **内容层**：`contentLayer.record { drawContent() }` 把整页录成一层像素，随后只重放
 *    `y >= 带高` 的那一段（`clipRect`）。带区因此**不画清晰内容**，不存在「清晰 + 模糊」两层叠加。
 *  - **模糊层**比带高多留 3σ（`bleed`）：带底那几行的模糊要吃到带下的内容，才不会有拖尾；
 *    多出来的部分由最外层的 `clipToBounds` 裁掉。
 *  - **渐变层用 `DstIn` 乘 α**：必须先模糊、后上渐变（同一层里 `renderEffect` 是在整层画完之后
 *    才作用，若把渐变放在模糊层内部，模糊会把 α 斜坡糊成一条软边，带底硬切就没了）。
 *  - **带底**：带内是 α 渐隐的模糊内容、带外是清晰内容，两者在带底一行内切换，形成硬边；不画线。
 *
 * API<31 没有 `RenderEffect`：整条玻璃面关掉（带区不画内容、不模糊），不崩。
 *
 * ## 接入形态（页面零改动）
 *
 * ```
 * GlassScaffold(header = { SettingsTitleBar(title, onBack) }) {
 *     GlassScrollColumn { /* 原有内容 */ }
 * }
 * ```
 *
 *  - `Column` 形态：内容用 [GlassScrollColumn]，自带顶距；
 *  - `LazyColumn` 形态：页面自己的列表读 [LocalGlassContentTopInset] 作为 `contentPadding` 上内距。
 *
 * 带高＝[header] 的实测高度（口径不动）。
 *
 * ## 玻璃面的复用
 *
 * 那条「三层嵌套」的玻璃面被抽成 [GlassFace]：本骨架用它画顶部带，页面内的叠层
 * （标签条 [GlassBandOverlay]）用同一份实现叠第二层，因此全应用只有一套玻璃代码、一组参数。
 * 骨架出发录制的内容层通过 [LocalGlassSurface] 下发，叠层重放同一份像素。
 */
@Composable
fun GlassScaffold(
    header: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    config: GlassBandConfig = GlassBandConfig(),
    content: @Composable ColumnScope.() -> Unit
) {
    val scrollState = LocalGlassScrollState.current ?: rememberGlassScrollState()
    val density = LocalDensity.current
    var headerHeightPx by remember { mutableIntStateOf(0) }
    val bandHeight = with(density) { headerHeightPx.toDp() }
    val sigmaPx = with(density) { config.blurRadius.toPx() }
    val bandPx = headerHeightPx.toFloat()
    // 玻璃是否启用：API<31 无 RenderEffect（模糊不会生效），与「σ=0」一样退化为 plain 页面
    val glassEnabled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        sigmaPx > 0f && headerHeightPx > 0
    val contentLayer = rememberGraphicsLayer()
    // 内容层供本骨架的带区与页面内的叠层（如标签条）共用：只录一份，多处重放
    val surface = remember(contentLayer, config) { GlassSurface(contentLayer, config) }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        // 内容层对整页可见（含顶栏）：标签条叠层要读同一份内容层与原点
        CompositionLocalProvider(LocalGlassSurface provides surface) {
            // 唯一的内容实例：录一层像素供带区重放；带区本身不画清晰内容
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .onGloballyPositioned { coordinates ->
                        surface.originInRoot = coordinates.positionInRoot()
                    }
                    .then(
                        if (glassEnabled) {
                            Modifier.drawWithContent {
                                contentLayer.record { this@drawWithContent.drawContent() }
                                clipRect(0f, bandPx, size.width, size.height) {
                                    drawLayer(contentLayer)
                                }
                            }
                        } else {
                            Modifier
                        }
                    )
            ) {
                CompositionLocalProvider(
                    LocalGlassContentTopInset provides bandHeight,
                    LocalGlassScrollState provides scrollState
                ) {
                    Column(modifier = Modifier.fillMaxSize(), content = content)
                }
            }

            // 玻璃面：带宽裁剪 → α 渐变 → 模糊重放
            if (glassEnabled) {
                GlassFace(
                    bandHeight = bandHeight,
                    config = config,
                    contentLayer = contentLayer,
                    modifier = Modifier.align(Alignment.TopCenter)
                )
            }

            // 置顶内容：声明在玻璃面之后，因此画在其上；高度回写给下一帧的玻璃面
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .onGloballyPositioned { coordinates ->
                        val height = coordinates.size.height
                        if (height != headerHeightPx) headerHeightPx = height
                    }
            ) {
                header()
            }
        }
    }
}

/**
 * 玻璃面：把内容层的一段模糊重放，并按 α 渐变遮蔽。
 *
 * 顶部玻璃带与标签条叠层共用这一份实现——两处的 σ、α 渐变与 `DstIn` 叠法完全同源，
 * 页面里不会再出现第二套玻璃代码。
 *
 * 结构就是 [GlassScaffold] 文档里的三层嵌套：
 *
 * ```
 * 带区裁剪层            clipToBounds() + height(带高)
 *   └ 不透明度渐变层    graphicsLayer { compositingStrategy = Offscreen } + DstIn 纵向 α 渐变
 *       └ 模糊层        graphicsLayer { renderEffect = BlurEffect(σ) } + 重放内容层的一段
 * ```
 *
 * 模糊层比带高多留 3σ（向下）：带底那几行要吃到带下的内容，才不会有拖尾；
 * 多出来的部分由最外层的 `clipToBounds` 裁掉。
 *
 * @param bandHeight 带高：α 渐变在这段高度内从 0 升到 [GlassBandConfig.bottomAlpha]
 * @param contentLayer 要模糊重放的内容层；null 表示这段没有可录制的 Compose 内容
 *   （浏览页的 WebView 画不进 Compose 图层），此时带内画页面底色，机制不变
 * @param topInContentPx 本面顶边在内容层坐标里的 y（像素）：叠层据此取到与自己对齐的那一段
 * @param alphaFromBottom α 渐变方向：true 时带顶不透明、带底渐隐（压在网页上的头部带用），
 *   默认带顶透明、带底不透明（内容从带下穿过的页面玻璃带）
 */
@Composable
internal fun GlassFace(
    bandHeight: Dp,
    modifier: Modifier = Modifier,
    config: GlassBandConfig = GlassBandConfig(),
    contentLayer: GraphicsLayer? = null,
    topInContentPx: Float = 0f,
    alphaFromBottom: Boolean = false
) {
    val density = LocalDensity.current
    val sigmaPx = with(density) { config.blurRadius.toPx() }
    val bandPx = with(density) { bandHeight.toPx() }
    // API<31 没有 RenderEffect、σ=0、带高为 0（顶栏收起）：整块不画，不崩
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || sigmaPx <= 0f || bandPx <= 0f) return
    val veilHeight = with(density) { (bandPx + sigmaPx * 3f).toDp() }
    val background = MaterialTheme.colorScheme.background

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(bandHeight)
            .clipToBounds()
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(veilHeight)
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                .drawWithContent {
                    drawContent()
                    // DstIn：用纵向 α 渐变的 alpha 乘掉本层的不透明度（α 沿带高、按带高截止）
                    drawRect(
                        brush = Brush.verticalGradient(
                            colorStops = BlurCurves
                                .alphaStops(config.rampStart, config.bottomAlpha)
                                .map { (fraction, alpha) ->
                                    fraction to Color.White.copy(alpha = alpha)
                                }
                                .toTypedArray(),
                            startY = if (alphaFromBottom) bandPx else 0f,
                            endY = if (alphaFromBottom) 0f else bandPx
                        ),
                        blendMode = BlendMode.DstIn
                    )
                }
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        renderEffect = BlurEffect(
                            radiusX = sigmaPx,
                            radiusY = sigmaPx,
                            edgeTreatment = TileMode.Clamp
                        )
                    }
                    .drawBehind {
                        val layer = contentLayer
                        if (layer == null) {
                            drawRect(background)
                        } else {
                            // 本面顶边对齐内容层的 topInContentPx
                            translate(top = -topInContentPx) { drawLayer(layer) }
                        }
                    }
            )
        }
    }
}

/**
 * 标签条玻璃叠层：在自身区域上再叠一层与所在区域**同参数**的玻璃，标签处因此遮蔽更深。
 *
 * 与所在区域的玻璃蒙版叠加（两层同一套 σ 与 α 渐变，经 `DstIn` 相乘），不引入洗色层：
 * 椒盐带内空处逐位等于页面底色，雾感全部来自「模糊 × α」，再加一层白/黑蒙版就会发灰。
 *
 * 只重放骨架已经录好的内容层，不额外录制；不在 [GlassScaffold] 内（没有内容层）时什么都不画，
 * 因此可以无条件挂在共用顶栏上，由页面是否接玻璃决定它是否出现。
 */
@Composable
internal fun GlassBandOverlay(modifier: Modifier = Modifier) {
    val surface = LocalGlassSurface.current ?: return
    val density = LocalDensity.current
    var bandHeightPx by remember { mutableFloatStateOf(0f) }
    var topInContentPx by remember { mutableFloatStateOf(0f) }
    Box(
        modifier = modifier.onGloballyPositioned { coordinates ->
            // 叠层相对内容层的顶边：模糊副本因此与页面内容对齐
            val top = coordinates.positionInRoot().y - surface.originInRoot.y
            if (top != topInContentPx) topInContentPx = top
            val height = coordinates.size.height.toFloat()
            if (height != bandHeightPx) bandHeightPx = height
        }
    ) {
        if (bandHeightPx > 0f) {
            GlassFace(
                bandHeight = with(density) { bandHeightPx.toDp() },
                // 参数取自骨架下发的那份：σ、α 渐变的端点与带区完全一致
                config = surface.config,
                contentLayer = surface.layer,
                topInContentPx = topInContentPx
            )
        }
    }
}
