package com.zmf.agent.app.navigation

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.zmf.agent.capability.subagent.SubAgentRegistry
import com.zmf.agent.core.model.TextMode
import com.zmf.agent.core.prefs.ThemeMode
import com.zmf.agent.feature.chat.AppPage
import com.zmf.agent.feature.chat.BrowserState
import com.zmf.agent.feature.chat.ChatItem
import com.zmf.agent.feature.chat.ChatUiState
import com.zmf.agent.feature.chat.ChatViewModel
import com.zmf.agent.feature.chat.PreviewTabs
import com.zmf.agent.uikit.components.salt.SaltDrawer
import com.zmf.agent.uikit.gesture.XOwner
import com.zmf.agent.uikit.layout.LocalUiWindow
import com.zmf.agent.uikit.layout.UiWindowProvider
import kotlinx.coroutines.CoroutineScope
import java.io.File

/**
 * 聊天页的外壳：底色 → 横向安全区 → 窗口度量 → 抽屉形态（覆盖式 / 横屏常驻）→ [ChatMainContent]。
 *
 * 这一层只负责「抽屉以什么形态出现」，不包含聊天列、轨迹页、页面层与浮层；
 * 内容侧的窗格切换见 [ChatMainContent]。两层拆分后，竖屏覆盖式与横屏常驻式
 * 只在这里分流，内容侧完全复用同一份实现。
 */
@Composable
internal fun ChatShell(
    viewModel: ChatViewModel,
    ui: ChatUiState,
    context: Context,
    scope: CoroutineScope,
    listState: LazyListState,
    items: List<ChatItem>,
    imageRoot: File,
    statusRounds: Int,
    statusSteps: Int,
    subAgentEntries: List<SubAgentRegistry.Entry>,
    imeVisible: Boolean,
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
    baseFontSp: Int,
    onBaseFontSpChange: (Int) -> Unit,
    textMode: TextMode,
    onTextModeChange: (TextMode) -> Unit,
    onPickFile: () -> Unit,
    onLogLaunch: (String) -> Unit,
    onImportLaunch: () -> Unit
) {
    var page by ui.page
    var drawerOpen by ui.drawerOpen
    var pagerAtFirstPage by ui.pagerAtFirstPage

    // 抽屉默认是关着的，首帧根本看不见它；但面板里的会话分组树（真机 130 条会话）会在首帧
    // 一起组合，白占掉冷启动第一帧的时间。推迟到第二帧再组合：首帧只画正文骨架，
    // 第二帧补上面板（此时用户还没有机会拉开抽屉，不影响可操作性）。
    var drawerPanelReady by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        drawerPanelReady = true
    }

    // 根底色：窗口为 edgeToEdge，缺少该层时页面滑动的余量会透出系统窗口底色，
    // 二级页透明处也会露出下方重绘内容。
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                // 横屏刘海、挖孔与侧边手势条：只消费水平安全区，纵向仍由各页面自己的 inset 处理
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
                )
        ) {
            UiWindowProvider { window ->
                if (window.permanentDrawer) {
                    // 横屏宽窗口：抽屉常驻在左，不遮罩、不位移；内容区扣除抽屉宽度后独立排版
                    Row(modifier = Modifier.fillMaxSize()) {
                        Box(modifier = Modifier.width(window.drawerWidth).fillMaxHeight()) {
                            ChatDrawerPane(
                                viewModel = viewModel,
                                ui = ui,
                                context = context,
                                themeMode = themeMode,
                                onThemeModeChange = onThemeModeChange
                            )
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .width(1.dp)
                                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f))
                        )
                        Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                            CompositionLocalProvider(
                                LocalUiWindow provides window.withinPane(
                                    window.contentWidth,
                                    window.paneHeightDp
                                )
                            ) {
                                ChatMainContent(
                                    viewModel = viewModel,
                                    ui = ui,
                                    context = context,
                                    scope = scope,
                                    listState = listState,
                                    items = items,
                                    imageRoot = imageRoot,
                                    statusRounds = statusRounds,
                                    statusSteps = statusSteps,
                                    subAgentEntries = subAgentEntries,
                                    imeVisible = imeVisible,
                                    baseFontSp = baseFontSp,
                                    onBaseFontSpChange = onBaseFontSpChange,
                                    textMode = textMode,
                                    onTextModeChange = onTextModeChange,
                                    onPickFile = onPickFile,
                                    onLogLaunch = onLogLaunch,
                                    onImportLaunch = onImportLaunch,
                                    splitTrace = window.traceSplitPane
                                )
                            }
                        }
                    }
                } else {
                    // 四页（计划/预览/浏览/控制台）不允许右滑拉开抽屉，改为左滑返回；
                    // 是否允许开抽屉、横滑归谁、左滑落到哪，三者都由外层声明，页面不各写一套。
                    // 左滑＝系统返回：统一经 onBackPressedDispatcher 派发，与返回键、系统返回手势
                    // 走同一条链（新标签页二级页 → 网页历史 / 文件目录栈 → 回会话主页且不关标签页），
                    // 不在各页面里另写一份「左滑退到哪」。
                    val backDispatcher =
                        androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current
                            ?.onBackPressedDispatcher
                    val swipeBackOnly = page == AppPage.PLAN || page == AppPage.PREVIEW ||
                        page == AppPage.BROWSER || page == AppPage.CONSOLE
                    val swipeBack: (() -> Boolean)? = if (swipeBackOnly) {
                        ({
                            val before = ui.page.value
                            backDispatcher?.onBackPressed()
                            // 页面是否真的离开：被页内消费（二级页/目录栈/网页历史）时为 false，
                            // 抽屉据此把跟随位移弹回原位
                            ui.page.value != before
                        })
                    } else null
                    SaltDrawer(
                        open = drawerOpen,
                        onOpenChange = { drawerOpen = it },
                        // 面板宽度按窗口收敛：320dp 窗口为 216dp，360dp 为 238dp，393dp 及以上收到 268dp 上限
                        panelWidth = window.drawerWidthCover,
                        // 抽屉已展开时必须允许横滑（否则只能靠点遮罩关闭）；三页只允许左滑返回
                        openEnabled = drawerOpen || !swipeBackOnly,
                        onSwipeLeft = swipeBack,
                        // 内容区横向占有：pager 不在首页时归 pager；网页自己能横滚时归网页；
                        // 其余交给仲裁器按「内容区是否派发过横向位移」自行判断，逐页不用标注
                        xOwner = {
                            when {
                                page == AppPage.PACKAGE ->
                                    if (pagerAtFirstPage) XOwner.FREE else XOwner.CHILD
                                page == AppPage.BROWSER -> {
                                    val web = BrowserState.active?.web
                                    val horizontal = web != null && (
                                        web.canScrollHorizontally(1) || web.canScrollHorizontally(-1)
                                        )
                                    if (horizontal) XOwner.CHILD else XOwner.FREE
                                }
                                else -> XOwner.AUTO
                            }
                        },
                        panel = {
                            if (drawerPanelReady) {
                                ChatDrawerPane(
                                    viewModel = viewModel,
                                    ui = ui,
                                    context = context,
                                    themeMode = themeMode,
                                    onThemeModeChange = onThemeModeChange
                                )
                            }
                        }
                    ) {
                        ChatMainContent(
                            viewModel = viewModel,
                            ui = ui,
                            context = context,
                            scope = scope,
                            listState = listState,
                            items = items,
                            imageRoot = imageRoot,
                            statusRounds = statusRounds,
                            statusSteps = statusSteps,
                            subAgentEntries = subAgentEntries,
                            imeVisible = imeVisible,
                            baseFontSp = baseFontSp,
                            onBaseFontSpChange = onBaseFontSpChange,
                            textMode = textMode,
                            onTextModeChange = onTextModeChange,
                            onPickFile = onPickFile,
                            onLogLaunch = onLogLaunch,
                            onImportLaunch = onImportLaunch,
                            splitTrace = false
                        )
                    }
                }
            }
        }
    }
}
