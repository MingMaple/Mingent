package com.zmf.agent.app.navigation

import android.content.Context
import android.os.Build
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideOutVertically
import androidx.compose.runtime.remember
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.zmf.agent.capability.subagent.SubAgentRegistry
import com.zmf.agent.core.model.TextMode
import com.zmf.agent.core.prefs.ShareTargetPrefs
import com.zmf.agent.feature.chat.AppPage
import com.zmf.agent.feature.chat.BrowserState
import com.zmf.agent.feature.chat.WebTabStore
import com.zmf.agent.feature.chat.ChatComposerArea
import com.zmf.agent.feature.chat.ChatItem
import com.zmf.agent.feature.chat.ChatMessageList
import com.zmf.agent.feature.chat.ChatOverlays
import com.zmf.agent.feature.chat.ChatSubAgentPanel
import com.zmf.agent.feature.chat.ChatTopBar
import com.zmf.agent.feature.chat.ChatUiState
import com.zmf.agent.feature.chat.ChatViewModel
import com.zmf.agent.feature.chat.ShareArea
import com.zmf.agent.feature.chat.ShareIntake
import com.zmf.agent.feature.chat.SharePreparingArea
import com.zmf.agent.feature.chat.PreviewTabs
import com.zmf.agent.feature.chat.TracePage
import com.zmf.agent.feature.chat.ViewerTarget
import com.zmf.agent.uikit.components.salt.SaltFullPane
import com.zmf.agent.uikit.layout.LocalUiWindow
import kotlinx.coroutines.CoroutineScope
import java.io.File
import com.zmf.agent.uikit.glass.GlassScaffold

/**
 * 抽屉以内的全部内容：聊天列、轨迹页、二级页层与浮层。
 *
 * 这一层只决定「轨迹页用整屏滑入还是右侧辅窗格」，以及聊天列的限宽与居中；
 * 具体的页面、浮层与业务仍由各自模块组合。把它从 [ChatShell] 拆出来，
 * 是为了让外壳只负责抽屉形态，内容只负责窗格形态，两层不互相掺入。
 *
 * @param splitTrace 内容宽度充足时，轨迹改为右侧辅窗格，聊天区保持可见可输入
 */
@Composable
internal fun ChatMainContent(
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
    baseFontSp: Int,
    onBaseFontSpChange: (Int) -> Unit,
    textMode: TextMode,
    onTextModeChange: (TextMode) -> Unit,
    onPickFile: () -> Unit,
    onLogLaunch: (String) -> Unit,
    onImportLaunch: () -> Unit,
    splitTrace: Boolean
) {
    var page by ui.page
    val window = LocalUiWindow.current

    // 轨迹辅窗格打开时，聊天列实际可用宽度会再窄一截：气泡与内容列按压缩后的宽度计算
    val traceVisible = splitTrace && page == AppPage.TRACE
    // 轨迹页是连体平移的浮层：默认看不见，但它的整条时间线会在首帧跟着正文一起组合，
    // 白白占掉冷启动第一帧的时间。首屏放行后延后一会儿再组合（用户点开轨迹时立即组合）。
    var tracePanelReady by remember { mutableStateOf(false) }
    LaunchedEffect(page, viewModel.startupReady) {
        when {
            tracePanelReady -> Unit
            page == AppPage.TRACE -> tracePanelReady = true
            !viewModel.startupReady -> Unit
            else -> {
                kotlinx.coroutines.delay(400)
                tracePanelReady = true
            }
        }
    }
    val chatPaneWidth = if (traceVisible) {
        (window.paneWidthDp - window.tracePaneWidth - 1.dp).coerceAtLeast(200.dp)
    } else {
        window.paneWidthDp
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Row(modifier = Modifier.fillMaxSize()) {
            Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                CompositionLocalProvider(
                    LocalUiWindow provides window.withinPane(chatPaneWidth, window.paneHeightDp)
                ) {
                    if (splitTrace) {
                        ChatColumn(
                            viewModel = viewModel,
                            ui = ui,
                            context = context,
                            listState = listState,
                            items = items,
                            imageRoot = imageRoot,
                            statusRounds = statusRounds,
                            statusSteps = statusSteps,
                            subAgentEntries = subAgentEntries,
                            imeVisible = imeVisible,
                            onPickFile = onPickFile,
                            onLogLaunch = onLogLaunch
                        )
                    } else {
                        // 轨迹页与聊天页为一对连体平移面板：向左滑动将聊天页推出左边界、
                        // 轨迹页从右侧补入。它必须仍位于内容子树内，抽屉手势与轨迹手势才互不冲突。
                        SaltFullPane(
                            open = page == AppPage.TRACE,
                            onOpenChange = { open -> page = if (open) AppPage.TRACE else null },
                            gestureEnabled = page == null || page == AppPage.TRACE,
                            panel = {
                                if (tracePanelReady) {
                                    TracePage(
                                        sessionTitle = viewModel.currentTitle(),
                                        messages = viewModel.messages,
                                        imageRoot = imageRoot,
                                        onBack = { page = null }
                                    )
                                }
                            }
                        ) {
                            ChatColumn(
                                viewModel = viewModel,
                                ui = ui,
                                context = context,
                                listState = listState,
                                items = items,
                                imageRoot = imageRoot,
                                statusRounds = statusRounds,
                                statusSteps = statusSteps,
                                subAgentEntries = subAgentEntries,
                                imeVisible = imeVisible,
                                onPickFile = onPickFile,
                                onLogLaunch = onLogLaunch
                            )
                        }
                    }
                }
            }

            if (traceVisible) {
                // 分隔线沿用既有 stroke 色，不新建配色
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .width(1.dp)
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f))
                )
                Box(
                    modifier = Modifier
                        .width(window.tracePaneWidth)
                        .fillMaxHeight()
                ) {
                    CompositionLocalProvider(
                        LocalUiWindow provides window.withinPane(window.tracePaneWidth, window.paneHeightDp)
                    ) {
                        TracePage(
                            sessionTitle = viewModel.currentTitle(),
                            messages = viewModel.messages,
                            imageRoot = imageRoot,
                            onBack = { page = null },
                            closeButton = true
                        )
                    }
                }
            }
        }

        // 以下三层仍作为整个内容区的浮层：在常驻抽屉与辅窗格模式下同样只覆盖内容区，不盖住抽屉
        ChatSubAgentPanel(
            ui = ui,
            viewModel = viewModel,
            subAgentEntries = subAgentEntries
        )

        ChatPageLayers(
            viewModel = viewModel,
            ui = ui,
            baseFontSp = baseFontSp,
            onBaseFontSpChange = onBaseFontSpChange,
            subAgentEntries = subAgentEntries,
            onImportLaunch = onImportLaunch
        )

        ChatOverlays(
            viewModel = viewModel,
            ui = ui,
            context = context,
            scope = scope,
            imageRoot = imageRoot,
            subAgentEntries = subAgentEntries,
            textMode = textMode,
            onTextModeChange = onTextModeChange
        )
    }
}

/** 聊天列：顶栏、消息流、输入区，按内容列上限居中。 */
@Composable
private fun ChatColumn(
    viewModel: ChatViewModel,
    ui: ChatUiState,
    context: Context,
    listState: LazyListState,
    items: List<ChatItem>,
    imageRoot: File,
    statusRounds: Int,
    statusSteps: Int,
    subAgentEntries: List<SubAgentRegistry.Entry>,
    imeVisible: Boolean,
    onPickFile: () -> Unit,
    onLogLaunch: (String) -> Unit
) {
    var page by ui.page
    var drawerOpen by ui.drawerOpen
    var topBarHeightPx by ui.topBarHeightPx
    var subAgentPanelOpen by ui.subAgentPanelOpen
    val subAgentRunning = subAgentEntries.count { it.state == SubAgentRegistry.RUNNING }
    // 顶栏入口只按未归档成员计数：归档成员不在面板列出，数量与之保持一致。
    val subAgentCount = subAgentEntries.count { !it.archived }
    val window = LocalUiWindow.current
    val scope = rememberCoroutineScope()
    // 预览页的标签总数（文件标签页与管理页合计）：为 0 时顶栏不出现入口（与计划、网页同一口径）。
    // 读快照状态列表的 size 即建立订阅，标签增删会自动重组，无需额外状态。
    val previewCount = PreviewTabs.countFor(viewModel.currentSessionId, context)
    // 取 16dp（不用 24dp）：模糊后仍需辨认下方文字轮廓，24dp 会使整屏变为纯色
    val blurRadiusPx = with(LocalDensity.current) { 16.dp.toPx() }

    Surface(
        modifier = Modifier
            .fillMaxSize()
            // 虚化半径跟随查看器的出入场进度（两者同一条动画）。半径在图层阶段读取，
            // 只重绘这一层，不触发整个聊天列重组，滑动与缩放期间不会因此掉帧
            .graphicsLayer {
                val progress = ui.viewerProgress.floatValue
                renderEffect = if (progress > 0.01f) {
                    BlurEffect(blurRadiusPx * progress, blurRadiusPx * progress, TileMode.Clamp)
                } else {
                    null
                }
            },
        color = MaterialTheme.colorScheme.background
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(
                modifier = Modifier
                    .widthIn(max = window.chatMaxWidth)
                    .fillMaxWidth()
                    .fillMaxHeight()
            ) {
                // 顶栏与消息列表同属一个玻璃骨架：列表铺满整页、从玻璃带下穿过，
                // 顶栏画在玻璃之上且不参与滚动。带高取顶栏实测高，横屏自动跟着变。
                // （2026-12-10 回退：顶栏随滚折叠已撤，UI 与机制保持与重构前一致。）
                GlassScaffold(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    header = {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .onGloballyPositioned { topBarHeightPx = it.size.height }
                        ) {
                        ChatTopBar(
                        viewModel = viewModel,
                        onMenuClick = { drawerOpen = true },
                        // 常驻抽屉时菜单按钮没有意义，隐藏后把宽度留给标题与入口
                        menuVisible = !window.permanentDrawer,
                        compact = window.compactChrome,
                        traceAvailable = window.traceSplitPane,
                        onTraceClick = { page = AppPage.TRACE },
                        subAgentCount = subAgentCount,
                        subAgentRunning = subAgentRunning,
                        onSubAgentClick = { subAgentPanelOpen = !subAgentPanelOpen },
                        plans = viewModel.plans,
                        onPlanClick = {
                            viewModel.reloadPlans()
                            page = AppPage.PLAN
                        },
                        // 顶栏网页图标按会话判据：当前会话、挂起表或磁盘恢复表中存在可见标签；
                        // 静默占用不点亮入口，管理页与无痕页计入。
                        browserOpen = BrowserState.hasVisibleTabsFor(viewModel.currentSessionId) {
                            WebTabStore.has(context.applicationContext, it)
                        },
                        // 从主页进入浏览页没有来路：返回即回主页（若上次是从预览页进来的，来路已作废）
                        onBrowserClick = {
                            ui.browserReturnPage.value = null
                            page = AppPage.BROWSER
                        },
                        previewCount = previewCount,
                        onPreviewClick = { page = AppPage.PREVIEW }
                    )
                        }
                    }
                ) {
                ChatMessageList(
                    viewModel = viewModel,
                    ui = ui,
                    context = context,
                    imageRoot = imageRoot,
                    items = items,
                    listState = listState,
                    imeVisible = imeVisible
                )
                }

                // 底部槽位：常规输入区与分享面板共用同一位置，一次只画一块。
                // 分享进入时面板自下而上顶替常规输入区（附件行在面板之上）；
                // 发送或取消时面板整块下滑出屏，下面的常规输入区原样露出——两段位移都发生在
                // 同一槽位，消息列表不会先塌后撑。高度变化交给 AnimatedContent 的 SizeTransform
                // 平滑过渡，clip=false 让下滑的那块能越过动画中的高度继续往下走。
                val shareDraft by ui.shareDraft
                val shareVisible by ui.shareVisible
                val sharePreparing by ui.sharePreparing
                var shareSending by remember { mutableStateOf(false) }
                var shareFailure by remember { mutableStateOf<String?>(null) }
                // 新一批内容进来时清掉上一批的进度与错误，避免失败文案带到下一次分享
                LaunchedEffect(shareDraft) {
                    shareSending = false
                    shareFailure = null
                    ui.shareSent.value = false
                }
                // 未决提问由输入区自己挂在输入条上方（见 Composer 的 ask 参数），不占这个槽位：
                // 提问期间输入条照常可用，只是输入区自己的伴随面板让位。
                // 输入法占位挂在**底部槽位**上（全屏唯一一处）：槽位整体抬高 ime，
                // 消息列表在上方以 weight(1f) 占剩余高度，于是自动少掉同样的高度——
                // 布局结果与「整列加底部内距」完全相同（顶栏位置、列表顶/底边界、输入区位置逐一相同），
                // 但重排范围缩到底部槽位与列表两处，顶栏的约束不变、不参与重测。
                AnimatedContent(
                    modifier = Modifier.then(imeBottomPlacement(drawerOpen)),
                    targetState = shareVisible,
                    transitionSpec = {
                        if (targetState) {
                            (slideInVertically(tween(220)) { it } + fadeIn(tween(160))) togetherWith
                                fadeOut(tween(120))
                        } else {
                            fadeIn(tween(160)) togetherWith
                                (slideOutVertically(tween(220)) { it } + fadeOut(tween(160)))
                        }.using(SizeTransform(clip = false))
                    },
                    label = "shareSlot"
                ) { sharing ->
                    val draftNow = shareDraft
                    if (sharing && (sharePreparing || draftNow == null)) {
                        // 会话已经切到目标，内容还在导入：先占住输入区，避免用户对着旧输入框发空消息
                        SharePreparingArea(onCancel = { ui.shareVisible.value = false })
                    } else if (sharing && draftNow != null) {
                        ShareArea(
                            draft = draftNow,
                            workspaces = viewModel.workspaceList,
                            sessions = viewModel.sessionList,
                            // 目标 = 当前会话：面板里选目标即真的切换，抽屉里切换后目标键也随之变化
                            currentSessionId = viewModel.currentSessionId,
                            currentWorkspaceId = viewModel.currentWorkspaceId,
                            sending = shareSending,
                            failure = shareFailure,
                            // 删除某个分享文件（长文附件或普通文件）：中转文件同步删除，只保留用户写的那句话
                            onRemoveFile = { rel ->
                                ShareIntake.discardFile(draftNow, rel)
                                ui.shareDraft.value = if (rel == draftNow.longTextRelPath) {
                                    draftNow.copy(longTextRelPath = null, longTextChars = 0)
                                } else {
                                    draftNow.copy(fileRelPaths = draftNow.fileRelPaths - rel)
                                }
                            },
                            onRemoveImage = { rel ->
                                ShareIntake.discardFile(draftNow, rel)
                                ui.shareDraft.value = draftNow.copy(
                                    imageRelPaths = draftNow.imageRelPaths - rel
                                )
                            },
                            // 点缩略图看大图：路径相对中转批次解析，查看器本身与主页共用
                            onPreviewImage = { index ->
                                ui.viewer.value = ViewerTarget(
                                    paths = draftNow.imageRelPaths,
                                    startIndex = index,
                                    rootPath = draftNow.sourceRootPath
                                )
                            },
                            // 发送已提交时不再受理放弃：否则面板消失但消息仍会发出
                            onCancel = { if (!shareSending) ui.shareVisible.value = false },
                            onTargetPicked = { picked ->
                                shareFailure = null
                                // 选目标就是切会话：与抽屉同一套动作，生成期间同样允许切换——
                                // 切过去只是换看到哪条会话，不会打断正在跑的那一轮
                                if (!viewModel.selectShareTarget(picked)) {
                                    shareFailure = "目标会话或工作区已不存在，请重新选择"
                                } else {
                                    // 记住本次落点：一小时内的下一次分享回到这条会话
                                    ShareTargetPrefs.remember(context, viewModel.currentSessionId)
                                }
                            },
                            onSend = { body ->
                                shareFailure = null
                                shareSending = true
                                viewModel.sendShare(body, draftNow, scope) { failure ->
                                    shareSending = false
                                    if (failure != null) {
                                        shareFailure = failure
                                    } else {
                                        // 发送成功：面板退场，常规输入区露出，消息即出现在当前会话中。
                                        // 先记「已发出」，退场收尾据此直接删除中转批次，不再移交一次
                                        ui.wasAtBottom.value = true
                                        ui.shareSent.value = true
                                        ui.shareVisible.value = false
                                    }
                                }
                            }
                        )
                    } else {
                        ChatComposerArea(
                            viewModel = viewModel,
                            ui = ui,
                            context = context,
                            imageRoot = imageRoot,
                            statusRounds = statusRounds,
                            statusSteps = statusSteps,
                            onPickFile = onPickFile,
                            onLogLaunch = onLogLaunch
                        )
                    }
                }
            }
        }
    }
}

/**
 * 输入法占位：底部槽位要抬高多少。
 *
 * 为什么不再把 inset 换算成 Dp 再以 `.padding` 施加：`WindowInsets.ime` 是快照状态，
 * 键盘动画期间逐帧变化，在组合期读它（`getBottom`）会让调用方的组合每帧失效——
 * 这是弹收键盘掉帧的主因。[windowInsetsPadding] 在**测量阶段**读同一份 inset：
 * 值仍然逐帧更新，但只触发重排、不触发组合，且与键盘上滑属于同一段运动（不滞后也不提前）。
 *
 * Android 10 及更早只在结束时上报一次终值（相当于瞬移），沿用 tween 补出过渡；
 * 那条路径上 inset 不逐帧变化，组合期读取不会造成逐帧重组。
 *
 * 抽屉展开时键盘由抽屉内的搜索框持有：这一层不让位，否则背后主页的输入区会随之上移。
 */
@Composable
private fun imeBottomPlacement(drawerOpen: Boolean): Modifier {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        return if (drawerOpen) Modifier else Modifier.windowInsetsPadding(WindowInsets.ime)
    }
    val imeBottomDp = with(LocalDensity.current) { WindowInsets.ime.getBottom(this).toDp() }
    val animated = animateDpAsState(
        targetValue = imeBottomDp,
        animationSpec = tween(durationMillis = 240),
        label = "imeBottomPadding"
    ).value
    return Modifier.padding(bottom = if (drawerOpen) 0.dp else animated)
}
