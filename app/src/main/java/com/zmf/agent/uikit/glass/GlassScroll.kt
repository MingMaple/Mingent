package com.zmf.agent.uikit.glass

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier

/**
 * 页面级滚动状态：只持有内部滚动容器。
 * 越界位移、阻尼与回弹**不在这里**。此前本文件自带一套：手写 `NestedScrollConnection`
 * 接管滚动余量、按渐近曲线映射成位移、松手用弹簧归零，同时把系统 overscroll 关掉。
 * 那套实现与聊天页（走系统默认拉伸）并存，于是同一台设备上有两种越界手感；
 * 现在统一交给 `AgentTheme` 下发的 Cupertino 越界效果（`LocalOverscrollFactory`），
 * 本层只负责「滚动容器」这一件事。
 */
@Stable
class GlassScrollState internal constructor() {

    /** 内部滚动容器用的状态：可供页面读取（例如「回到顶部」）。 */
    val scroll: ScrollState = ScrollState(0)
}

@Composable
fun rememberGlassScrollState(): GlassScrollState = remember { GlassScrollState() }

/** 当前页面的滚动状态；由 [GlassScaffold] 下发，[GlassScrollColumn] 与玻璃带共用同一份。 */
val LocalGlassScrollState = staticCompositionLocalOf<GlassScrollState?> { null }

/**
 * 纵向滚动容器：不加越界处理，越界由全局 Cupertino 效果负责。
 *
 * 保留 `state` 参数是为了让页面仍能读取/控制位置（回到顶部等），
 * 也避免调用点因为「换个容器」而全部改动。
 */
@Composable
fun Modifier.glassScroll(state: GlassScrollState): Modifier =
    this.verticalScroll(state = state.scroll)

/**
 * 页面内容的纵向滚动容器（Column 形态）：顶距让过玻璃带，底距让过导航栏。
 *
 * 与 `LazyColumn` 形态并列：内容是一列卡片时用它，内容是长列表时页面直接给 `LazyColumn`，
 * 两种形态都从 [LocalGlassContentTopInset] 取顶距。
 */
@Composable
fun GlassScrollColumn(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val state = LocalGlassScrollState.current ?: rememberGlassScrollState()
    val topInset = LocalGlassContentTopInset.current
    Column(
        modifier = modifier
            .fillMaxSize()
            .navigationBarsPadding()
            .glassScroll(state)
            // 顶距在滚动容器内侧：内容整体下移让过玻璃带，但可以滚动到带下直至穿过
            .padding(top = topInset),
        content = content
    )
}
