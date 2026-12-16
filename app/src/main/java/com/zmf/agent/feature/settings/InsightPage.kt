package com.zmf.agent.feature.settings

import androidx.compose.animation.AnimatedContent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zmf.agent.core.prefs.ArchivedFilter
import com.zmf.agent.core.store.InsightColors
import com.zmf.agent.core.store.InsightGlobalView
import com.zmf.agent.core.store.InsightPart
import com.zmf.agent.core.store.InsightRange
import com.zmf.agent.core.store.InsightSessionRow
import com.zmf.agent.core.store.InsightSessionView
import com.zmf.agent.core.store.InsightTiming
import com.zmf.agent.core.store.LedgerComposition
import com.zmf.agent.core.store.SessionComposition
import com.zmf.agent.uikit.components.AdaptiveStatRow
import com.zmf.agent.uikit.components.SubAgentPanel
import com.zmf.agent.uikit.components.SubAgentRowUi
import com.zmf.agent.uikit.icons.SubAgentGlyph
import com.zmf.agent.uikit.common.SaltMenuPopover
import com.zmf.agent.uikit.common.SaltMenuRow
import com.zmf.agent.uikit.common.saltRowClickable
import com.zmf.agent.uikit.components.salt.SettingsTitleBar
import com.zmf.agent.uikit.icons.DshIcons
import com.zmf.agent.uikit.theme.Motion
import com.zmf.agent.uikit.theme.Palette
import com.zmf.agent.uikit.theme.baselineTextDensity
import com.zmf.agent.uikit.theme.UiColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.zmf.agent.uikit.glass.GlassScaffold
import com.zmf.agent.uikit.glass.LocalGlassContentTopInset
import com.zmf.agent.uikit.common.blockTapsOnly

/**
 * 页面内记忆：本次 App 进程内记住全局范围（默认近 7 天）。
 *
 * 不落盘：进程被杀（后台被删除）后回到默认值；页面退出/重进仍保留本次选择。
 */
private object InsightPageMemory {
    var range: InsightRange = InsightRange.WEEK
}

/**
 * 上下文洞察页（单页）。
 *
 * 顶部为本会话模块（三张卡、左上角三个按钮切换），下方为全局统计，最下方为会话列表。
 * 点会话行会滚回顶部并把模块换成该会话；离开页面时仅复位选中的会话与标签页，
 * 全局范围由 [InsightPageMemory] 在本次进程内保留。
 *
 * @param dataEpoch 会话正文版本号（`ChatViewModel.sessionDataEpoch`）。启动预热把其余会话的
 *   正文补进内存后 +1；本页两条现算数据都以它作为加载键，于是预热完成时已打开的页面会在
 *   原位重算一次。预热早已完成的常规启动里该值在开页前即为终值，开页仍只算一次。
 */
@Composable
fun ContextInsightPage(
    initialSessionId: String,
    currentSessionId: String,
    workspaces: List<Pair<String, String>>,
    dataEpoch: Int = 0,
    onBack: () -> Unit,
    loadSession: (String) -> InsightSessionView,
    loadGlobal: (InsightRange) -> InsightGlobalView,
    loadSubAgent: (String) -> InsightSessionView? = { null },
    subAgentRows: List<SubAgentRowUi> = emptyList(),
    hasSubAgents: Boolean = false,
    initialSubagentId: String? = null,
    subAgentRevision: Any? = null,
    onViewedSubagentChange: (String?) -> Unit = {},
    onOpenSubAgentConversation: (String) -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    val scroll = rememberScrollState()
    var viewedId by remember { mutableStateOf(initialSubagentId ?: initialSessionId) }
    var viewedSubagentId by remember { mutableStateOf(initialSubagentId) }
    var range by remember { mutableStateOf(InsightPageMemory.range) }
    var tab by remember { mutableIntStateOf(0) }
    var panelOpen by remember { mutableStateOf(false) }
    var rootTopPx by remember { mutableIntStateOf(0) }
    var iconBottomPx by remember { mutableIntStateOf(0) }
    // 全局与会话视图都要读盘聚合，放到后台执行；加载完成前不渲染对应区块
    var global by remember { mutableStateOf<InsightGlobalView?>(null) }
    var session by remember { mutableStateOf<InsightSessionView?>(null) }
    // 图表收到按下的次数：按下落在图表里时由图表 +1，页面据此不收起浮层
    var chartPressTick by remember { mutableIntStateOf(0) }
    // 页面已经看到过的图表按下次数
    var seenPressTick by remember { mutableIntStateOf(0) }
    // 外部触摸计数：每点一次图表之外 +1，图表据此收起浮层
    var dismissTick by remember { mutableIntStateOf(0) }
    // 加载键里带 dataEpoch（会话正文版本号）：首屏提前放行后，预热约 0.4 s 才补完其余会话正文；
    // 若用户恰好在这个窗口里打开本页，两张卡都只按 range/viewedId 算一次，会停在偏小的数字。
    // 预热完成时 dataEpoch +1，这里随之重算一次——用户不需要切会话或退出重进。
    // 预热早已完成的常规启动里 dataEpoch 在开页前就是终值，键不变，开页仍只算一次。
    // 重算期间 global/session 保留旧值，只做同值替换或一次数值纠正，不出现加载态或闪空。
    LaunchedEffect(range, dataEpoch) {
        global = withContext(Dispatchers.IO) { loadGlobal(range) }
    }
    LaunchedEffect(viewedId, viewedSubagentId, dataEpoch, subAgentRevision) {
        val sub = viewedSubagentId
        session = withContext(Dispatchers.IO) {
            if (sub != null) {
                loadSubAgent(sub) ?: InsightSessionView(
                    title = subAgentRows.firstOrNull { it.id == sub }?.title?.ifBlank { null } ?: "子智能体",
                    isCurrent = false,
                    isSubagent = true,
                    contextAvailable = false
                )
            } else {
                loadSession(viewedId)
            }
        }
    }
    // 归档或恢复只由助手触发；正在查看的子智能体从列表消失时，同步回到当前会话统计。
    LaunchedEffect(subAgentRows, subAgentRevision, viewedSubagentId) {
        val sub = viewedSubagentId ?: return@LaunchedEffect
        if (subAgentRows.none { it.id == sub }) {
            viewedSubagentId = null
            viewedId = currentSessionId
            tab = 0
            onViewedSubagentChange(null)
        }
    }
    BackHandler(enabled = panelOpen) { panelOpen = false }

    // 洞察页视觉锁定在统一的设计基准（fontScale = 1）：整页不随全局基准字号变化，
    // 避免窄屏或大字号下标签被挤成竖排、按钮被撑满整行。页面版式因此保持既定形态。
    val baseDensity = LocalDensity.current
    CompositionLocalProvider(
        LocalDensity provides baselineTextDensity(baseDensity)
    ) {
        GlassScaffold(
            modifier = Modifier.blockTapsOnly(),
            header = { SettingsTitleBar(title = "上下文洞察", onBack = onBack) }
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .onGloballyPositioned { rootTopPx = it.boundsInRoot().top.toInt() }
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(scroll)
                        .padding(top = LocalGlassContentTopInset.current)
                        /*
                         * 收起浮层的唯一入口：触摸/滑动/点击统计图表之外的任何位置。
                         * 判定不用坐标：图表在滚动容器里的 boundsInRoot 与触点不在同一套空间，
                         * 改用「图表有没有收到这次按下」——图表在自己的 Main 阶段把计数 +1，
                         * 这里在 Final 阶段（子到父，晚于图表）比对计数，没变就说明按在图表之外。
                         * 只观察、不消费，图表与其它控件的手势完全不受影响。
                         */
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Final)
                                    if (event.type != PointerEventType.Press) continue
                                    if (chartPressTick == seenPressTick) {
                                        dismissTick++
                                    } else {
                                        seenPressTick = chartPressTick
                                    }
                                }
                            }
                        }
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 28.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        session?.let { loadedSession ->
                            SessionModule(
                                session = loadedSession,
                                tab = tab,
                                onTab = { tab = it },
                                showSubAgentIcon = viewedSubagentId == null &&
                                    viewedId == currentSessionId && hasSubAgents,
                                onOpenSubAgentPanel = { panelOpen = !panelOpen },
                                onSubAgentIconBounds = { iconBottomPx = it.bottom.toInt() },
                                onBackToCurrent = {
                                    viewedSubagentId = null
                                    viewedId = currentSessionId
                                    tab = 0
                                    onViewedSubagentChange(null)
                                    scope.launch { scroll.animateScrollTo(0) }
                                }
                            )
                        }

                        if (viewedSubagentId != null && session != null) {
                            SubAgentConversationCard(
                                session = session,
                                onOpen = { viewedSubagentId?.let(onOpenSubAgentConversation) }
                            )
                        }

                        global?.let { loadedGlobal ->
                            GlobalSection(
                                global = loadedGlobal,
                                range = range,
                                onRange = {
                                    range = it
                                    InsightPageMemory.range = it
                                },
                                onPickSession = { row ->
                                    viewedSubagentId = null
                                    viewedId = row.id
                                    tab = 0
                                    onViewedSubagentChange(null)
                                    scope.launch { scroll.animateScrollTo(0) }
                                },
                                workspaces = workspaces,
                                chartDismissTick = dismissTick,
                                onChartPress = { chartPressTick++ }
                            )
                        }
                    }
                }
                if (panelOpen) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(Unit) { detectTapGestures { panelOpen = false } }
                    )
                    val topPadding = with(LocalDensity.current) {
                        (iconBottomPx - rootTopPx).coerceAtLeast(0).toFloat().toDp()
                    } + 6.dp
                    SubAgentPanel(
                        rows = subAgentRows,
                        onOpen = { id ->
                            panelOpen = false
                            viewedSubagentId = id
                            viewedId = id
                            tab = 0
                            onViewedSubagentChange(id)
                            scope.launch { scroll.animateScrollTo(0) }
                        },
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = topPadding, end = 12.dp)
                    )
                }
            }
        }
    }
}

// ---- 本会话模块 ----

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SessionModule(
    session: InsightSessionView,
    tab: Int,
    onTab: (Int) -> Unit,
    showSubAgentIcon: Boolean,
    onOpenSubAgentPanel: () -> Unit,
    onSubAgentIconBounds: (Rect) -> Unit,
    onBackToCurrent: () -> Unit
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    InsightCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = session.title,
                    modifier = Modifier.weight(1f, fill = false),
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (showSubAgentIcon) {
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .onGloballyPositioned { onSubAgentIconBounds(it.boundsInRoot()) }
                            .saltRowClickable(RoundedCornerShape(8.dp)) { onOpenSubAgentPanel() },
                        contentAlignment = Alignment.Center
                    ) {
                        SubAgentGlyph()
                    }
                }
            }
            if (!session.isCurrent) {
                Text(
                    text = "回到当前",
                    modifier = Modifier
                        .saltRowClickable(RoundedCornerShape(8.dp)) { onBackToCurrent() }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    fontSize = 12.sp,
                    // 文字型的强调：深色要提亮一档，Palette.Accent 在深底上只有 3.4:1
                    color = UiColors.accentFg,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            TabPill(text = "占用明细", selected = tab == 0) { onTab(0) }
            TabPill(text = "Token 统计", selected = tab == 1) { onTab(1) }
            TabPill(text = "耗时统计", selected = tab == 2) { onTab(2) }
        }
        Spacer(Modifier.height(8.dp))
        AnimatedContent(
            targetState = tab,
            transitionSpec = {
                if (targetState > initialState) {
                    (slideInHorizontally(Motion.spring()) { it / 4 } + fadeIn()) togetherWith
                        (slideOutHorizontally { -it / 4 } + fadeOut())
                } else {
                    (slideInHorizontally(Motion.spring()) { -it / 4 } + fadeIn()) togetherWith
                        (slideOutHorizontally { it / 4 } + fadeOut())
                }
            },
            label = "insightTab"
        ) { index ->
            // AnimatedContent 的内容槽是 BoxScope：不套 Column，多行内容会全部叠在同一个位置
            Column(Modifier.fillMaxWidth()) {
                when (index) {
                    1 -> TokenTab(session)
                    2 -> TimingTab(session)
                    else -> CurrentContextTab(session)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CurrentContextTab(view: InsightSessionView) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    if (!view.contextAvailable) {
        DashBlock()
        return
    }
    val partsSum = view.parts.sumOf { it.tokens }
    // 固定组合永远保持一行：先压间距、再按比例缩字号，不换行、不省略、不删单位。
    // 收敛逻辑与上下限见 AdaptiveStatRow；展示型数字不随应用内字号档位放大。
    AdaptiveStatRow(
        leftValue = tokenText(view.estimatedTokens.toLong()),
        leftUnit = " / " + tokenText(view.window.toLong()) + " tokens",
        rightValue = percentText(view.ratio),
        rightLabel = "上下文已用",
        valueColor = onSurface,
        noteColor = onSurface.copy(alpha = 0.45f)
    )
    Spacer(Modifier.height(6.dp))
    StackedBar(
        segments = view.parts.map { it.tokens to argb(it.colorArgb) },
        total = if (view.window > 0) view.window else partsSum
    )
    Spacer(Modifier.height(6.dp))
    for (part in view.parts) {
        PartRow(part, partsSum)
    }
}

@Composable
private fun TokenTab(view: InsightSessionView) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Row(verticalAlignment = Alignment.CenterVertically) {
        Spacer(Modifier.weight(1f))
        Text(
            text = "缓存命中 " + (view.cacheRate?.let { percentText(it) } ?: "—"),
            fontSize = 13.sp,
            color = onSurface.copy(alpha = 0.45f),
            maxLines = 1,
            softWrap = false
        )
    }
    Spacer(Modifier.height(4.dp))
    val composition = view.tokenComposition
    if (composition == null) {
        DashBlock()
        return
    }
    val total = composition.total
    if (total <= 0) {
        DashBlock()
        return
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        DonutRing(
            segments = compositionSegments(composition),
            size = 88.dp,
            centerTop = tokenText(total.toLong()),
            centerBottom = "总用量"
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            CompositionLegend(composition)
        }
    }
}

@Composable
private fun TimingTab(view: InsightSessionView) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Row(verticalAlignment = Alignment.CenterVertically) {
        Spacer(Modifier.weight(1f))
        Text(
            text = "输出速度 " + (view.outputSpeed?.toString()?.plus(" tok/s") ?: "—"),
            fontSize = 13.sp,
            color = onSurface.copy(alpha = 0.45f),
            maxLines = 1,
            softWrap = false
        )
    }
    Spacer(Modifier.height(4.dp))
    val timing = InsightTiming(
        ttft = view.ttftMillis,
        reasoning = view.reasoningMillis,
        text = view.textMillis,
        toolArg = view.toolArgMillis,
        toolExec = view.toolMillis,
        other = (view.activeMillis - view.ttftMillis - view.reasoningMillis - view.textMillis -
            view.toolArgMillis - view.toolMillis).coerceAtLeast(0L),
        active = view.activeMillis
    )
    if (timing.active <= 0L) {
        DashBlock()
        return
    }
    val segments = timingSegments(timing, view.requests, view.toolCalls)
    Row(verticalAlignment = Alignment.CenterVertically) {
        DonutRing(
            segments = segments.map { it.fraction to it.color },
            size = 88.dp,
            centerTop = durationText(timing.active),
            centerBottom = "活跃时长"
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            for (seg in segments) {
                LegendTwoLine(
                    label = seg.label,
                    rightTop = percentText(seg.fraction),
                    rightBottom = durationText(seg.millis) +
                        (seg.count?.let { " · " + it + " 次" } ?: ""),
                    color = seg.color
                )
            }
        }
    }
}

/** 对话卡：只显示轮数与进入动作，正文由打开后按 id 懒加载。 */
@Composable
private fun SubAgentConversationCard(
    session: InsightSessionView?,
    onOpen: () -> Unit
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    InsightCard {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "对话",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = onSurface
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = (session?.turns ?: 0).toString() + " 轮",
                    fontSize = 12.sp,
                    color = onSurface.copy(alpha = 0.45f),
                    maxLines = 1,
                    softWrap = false
                )
            }
            Text(
                text = "打开对话",
                modifier = Modifier
                    .saltRowClickable(RoundedCornerShape(8.dp)) { onOpen() }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                fontSize = 12.sp,
                color = UiColors.accentFg,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

// ---- 全局区 ----

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GlobalSection(
    global: InsightGlobalView,
    range: InsightRange,
    onRange: (InsightRange) -> Unit,
    onPickSession: (InsightSessionRow) -> Unit,
    workspaces: List<Pair<String, String>>,
    chartDismissTick: Int,
    onChartPress: () -> Unit
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Text(
        text = "全局统计",
        fontSize = 17.sp,
        fontWeight = FontWeight.SemiBold,
        color = onSurface,
        modifier = Modifier.padding(top = 4.dp)
    )
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        RangePill("今天", range == InsightRange.TODAY) { onRange(InsightRange.TODAY) }
        RangePill("近 7 天", range == InsightRange.WEEK) { onRange(InsightRange.WEEK) }
        RangePill("近 30 天", range == InsightRange.MONTH) { onRange(InsightRange.MONTH) }
        RangePill("全部", range == InsightRange.ALL) { onRange(InsightRange.ALL) }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        KpiCard(
            label = "全部会话",
            value = global.sessions.toString(),
            sub = "其中已归档 " + global.archived + " 个",
            modifier = Modifier.weight(1f)
        )
        KpiCard(
            label = "累计消耗",
            value = tokenText(global.totalTokens),
            sub = "轮次 " + global.rounds,
            modifier = Modifier.weight(1f)
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        KpiCard(
            label = "费用",
            value = global.costCny?.let { moneyText(it) } ?: "—",
            sub = "已计价 " + global.pricedSessions + "/" + global.sessions + " 个会话",
            modifier = Modifier.weight(1f)
        )
        KpiCard(
            label = "缓存命中",
            value = global.cacheRate?.let { percentText(it) } ?: "—",
            // 说明这个比例的分母：只有真正产生过计费 token 的会话才参与计算
            sub = "含 " + global.usageSessions + " 个会话",
            modifier = Modifier.weight(1f)
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        KpiCard(
            label = "工具调用",
            value = global.toolCalls.toString(),
            sub = "工具执行 " + (if (global.toolMillis > 0) durationText(global.toolMillis) else "—"),
            modifier = Modifier.weight(1f)
        )
        KpiCard(
            label = "活跃时长",
            value = if (global.activeMillis > 0) durationText(global.activeMillis) else "—",
            sub = "模型调用 " + global.requests,
            modifier = Modifier.weight(1f)
        )
    }
    }

    var dayMode by remember { mutableIntStateOf(0) }
    // 点选状态：换范围或换口径即清空，避免下标指向另一条序列
    var selected by remember(range, dayMode) { mutableStateOf<Int?>(null) }
    // 只有点图表之外才收起浮层；点图表内一律切节点
    LaunchedEffect(chartDismissTick) {
        if (chartDismissTick > 0) selected = null
    }
    InsightCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "用量统计",
                modifier = Modifier.weight(1f),
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = onSurface
            )
            // 分桶粒度不写在标题行：只有这一张卡会合并邻近日期，若标注「每 N 天」
            // 会使标题行比其他卡多出一段，视觉上呈未对齐状态
            TabPill(text = "Token", selected = dayMode == 0) { dayMode = 0 }
            Spacer(Modifier.width(6.dp))
            TabPill(text = "请求", selected = dayMode == 1) { dayMode = 1 }
        }
        Spacer(Modifier.height(8.dp))
        val values = global.series.map { if (dayMode == 0) it.tokens else it.requests.toLong() }
        val hourly = range == InsightRange.TODAY
        // 「今天」固定 7 个刻度：0 时在左端、23 时在右端，按 6 等分排开。
        // 位置按比例而不是按小时计算，末段（20→23 仅隔 3 小时）才不会比前段拥挤。
        val ticks = if (hourly) {
            listOf("0时", "4时", "8时", "12时", "16时", "20时", "23时")
                .mapIndexed { index, text -> AxisTick(index / 6f, text) }
        } else {
            // 其余范围沿用「最多 7 个、首末必留」的抽稀，位置按点在下标里的比例
            val series = global.series
            val step = ((series.size + 6) / 7).coerceAtLeast(1)
            series.mapIndexedNotNull { index, day ->
                val keep = index % step == 0 || index == series.lastIndex
                if (!keep) null
                else AxisTick(
                    fraction = if (series.size > 1) index.toFloat() / series.lastIndex else 0.5f,
                    label = day.label
                )
            }
        }
        val point = selected?.let { global.series.getOrNull(it) }
        // 强调色是 @Composable 属性，先读到局部变量，浮层 lambda 里才能用
        val accent = UiColors.accentFill
        // 「今天」的横轴铺满 0 时至 23 时，但只画到当前小时；其余范围画满
        val end = global.seriesEnd.takeIf { it in values.indices } ?: values.lastIndex
        UsageLineChart(
            values = values,
            ticks = ticks,
            color = accent,
            endIndex = end,
            selection = if (point != null) selected else null,
            // 浮层与 DSH 同构：第一行「时段 + 合计」，第二行构成明细；
            // 明细三项始终全列（为 0 也写出来），请求口径只有「请求次数」与「检索 API 次数」两项
            tooltip = { index ->
                val day = global.series.getOrNull(index)
                if (day == null) {
                    null
                } else {
                    val header = if (hourly) {
                        val hour = day.label.removeSuffix("时").toIntOrNull()
                        day.label + " ~ " + (hour?.plus(1)?.let { it.toString() + "时" } ?: "24时")
                    } else {
                        day.label.ifEmpty { day.date }
                    }
                    // 强调色是 @Composable 属性，页面里已经读到 accent，这里沿用
                    if (dayMode == 0) {
                        TooltipData(
                            header = header,
                            total = countText(day.tokens),
                            // 三项始终全列：为 0 也写出来，与 DSH 的构成行一致
                            rows = listOf(
                                TooltipRow(
                                    label = "命中缓存",
                                    value = countText(day.cacheHit.toLong()),
                                    color = accent.copy(alpha = 0.40f)
                                ),
                                TooltipRow(
                                    label = "未命中缓存",
                                    value = countText(day.cacheMiss.toLong()),
                                    color = accent.copy(alpha = 0.70f)
                                ),
                                TooltipRow(
                                    label = "缓存写入",
                                    value = countText(day.cacheWrite.toLong()),
                                    color = accent.copy(alpha = 0.55f)
                                ),
                                TooltipRow(
                                    label = "输出",
                                    value = countText(day.output.toLong()),
                                    color = accent
                                )
                            )
                        )
                    } else {
                        TooltipData(
                            header = header,
                            total = null,
                            rows = listOf(
                                TooltipRow(
                                    label = "请求次数",
                                    value = countText(day.requests.toLong()),
                                    color = accent
                                ),
                                // 检索按次计费、不占 token，与请求数并列给出，不并入任何构成段
                                TooltipRow(
                                    label = "检索 API 次数",
                                    value = countText(day.searches.toLong()),
                                    color = accent.copy(alpha = 0.55f)
                                )
                            )
                        )
                    }
                }
            },
            // 纵轴刻度的写法随口径走：Token 用 1.1M，请求用整数
            axisText = { value -> if (dayMode == 0) tokenText(value) else countText(value) },
            // 点按与拖动都只做「切到最近节点」：浮层平移过去，不关也不重开
            onSelect = { selected = it },
            onChartPress = onChartPress
        )
    }

    InsightCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "Token 统计",
                modifier = Modifier.weight(1f),
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = onSurface
            )
            Text(
                text = "缓存命中 " + (global.cacheRate?.let { percentText(it) } ?: "—"),
                fontSize = 13.sp,
                color = onSurface.copy(alpha = 0.45f),
                maxLines = 1,
                softWrap = false
            )
        }
        Spacer(Modifier.height(6.dp))
        val composition = global.composition
        if (composition == null || composition.total <= 0) {
            DashBlock()
        } else {
            // 各段即为账本记录的全部构成，中心值与段合计一致
            Row(verticalAlignment = Alignment.CenterVertically) {
                DonutRing(
                    segments = ledgerSegments(composition),
                    size = 88.dp,
                    centerTop = tokenText(composition.total.toLong()),
                    centerBottom = "总用量"
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    LedgerLegend(composition)
                }
            }
        }
    }

    InsightCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "耗时统计",
                modifier = Modifier.weight(1f),
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = onSurface
            )
            Text(
                text = "输出速度 " + (global.outputSpeed?.toString()?.plus(" tok/s") ?: "—"),
                fontSize = 13.sp,
                color = onSurface.copy(alpha = 0.45f),
                maxLines = 1,
                softWrap = false
            )
        }
        Spacer(Modifier.height(6.dp))
        if (global.timing.active <= 0L) {
            DashBlock()
        } else {
            val segments = timingSegments(global.timing, global.requests, global.toolCalls)
            Row(verticalAlignment = Alignment.CenterVertically) {
                DonutRing(
                    segments = segments.map { it.fraction to it.color },
                    size = 88.dp,
                    centerTop = durationText(global.timing.active),
                    centerBottom = "活跃时长"
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    for (seg in segments) {
                        LegendTwoLine(
                            label = seg.label,
                            rightTop = percentText(seg.fraction),
                            rightBottom = durationText(seg.millis) +
                                (seg.count?.let { " · " + it + " 次" } ?: ""),
                            color = seg.color
                        )
                    }
                }
            }
        }
    }

    SessionListCard(
        rows = global.rows,
        onPick = onPickSession,
        workspaces = workspaces
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SessionListCard(
    rows: List<InsightSessionRow>,
    onPick: (InsightSessionRow) -> Unit,
    workspaces: List<Pair<String, String>>
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    var query by remember { mutableStateOf("") }
    var workspaceFilter by remember { mutableStateOf<String?>(null) }
    // 默认隐藏已归档，三档与抽屉菜单同序同文案；状态只在页面内，离开即复位（不读写 DrawerPrefs）
    var archiveFilter by remember { mutableStateOf(ArchivedFilter.HIDE) }
    var visibleCount by remember { mutableIntStateOf(5) }
    var menuOpen by remember { mutableStateOf(false) }
    var filterAnchor by remember { mutableStateOf(Rect.Zero) }
    LaunchedEffect(workspaceFilter, archiveFilter, query) {
        visibleCount = 5
    }
    val archiveRows = rows.filter { row ->
        when (archiveFilter) {
            ArchivedFilter.HIDE -> !row.archived
            ArchivedFilter.SHOW -> true
            ArchivedFilter.ONLY -> row.archived
        }
    }
    val filtered = archiveRows.filter { row ->
        val workspaceOk = when (workspaceFilter) {
            null -> true
            WORKSPACE_NONE -> row.workspaceId == null
            else -> row.workspaceId == workspaceFilter
        }
        workspaceOk && (query.isBlank() || row.title.contains(query, ignoreCase = true))
    }
    val shown = filtered.take(visibleCount)
    // 会话归属的名称：未分组与已删工作区都落到「未分类」，避免此处出现空白
    val spaceNames = remember(workspaces) { workspaces.toMap() }
    val workspaceName: (String?) -> String = { id ->
        spaceNames[id] ?: "未分类"
    }
    val archiveLabel = ARCHIVED_FILTER_LABELS.first { it.first == archiveFilter }.second
    InsightCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "会话",
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = onSurface
            )
            Text(
                text = " " + archiveRows.size,
                modifier = Modifier.weight(1f),
                fontSize = 12.sp,
                color = onSurface.copy(alpha = 0.45f)
            )
            // 锚点固定宽度并让文字靠右：三个选项的标签长短不同，若锚点随文字变宽，
            // 伴随面板贴着锚点右缘弹，位置就会在「中间偏右」与「最右侧」之间跳
            Box(modifier = Modifier.width(184.dp), contentAlignment = Alignment.CenterEnd) {
                Row(
                    modifier = Modifier
                        .onGloballyPositioned { filterAnchor = it.boundsInWindow() }
                        .saltRowClickable(RoundedCornerShape(8.dp)) { menuOpen = true }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = archiveLabel,
                        fontSize = 12.sp,
                        color = onSurface.copy(alpha = 0.65f),
                        maxLines = 1,
                        softWrap = false
                    )
                    Text(
                        text = " ▾",
                        fontSize = 11.sp,
                        color = onSurface.copy(alpha = 0.45f),
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
        // 与抽屉「视图选项」里的会话分类菜单同一个组件、同一套圆角／字号／勾选态；
        // 只是状态本地持有，不读写 DrawerPrefs，也不影响抽屉
        if (menuOpen) {
            SaltMenuPopover(anchor = filterAnchor, onDismiss = { menuOpen = false }) {
                ARCHIVED_FILTER_LABELS.forEach { (filter, label) ->
                    SaltMenuRow(
                        text = label,
                        trailing = {
                            if (filter == archiveFilter) {
                                Icon(
                                    imageVector = DshIcons.Check,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                    tint = Palette.Neutral
                                )
                            }
                        }
                    ) {
                        archiveFilter = filter
                        menuOpen = false
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        BasicTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
                .padding(horizontal = 10.dp, vertical = 6.dp),
            textStyle = TextStyle(fontSize = 13.sp, color = onSurface),
            decorationBox = { inner ->
                if (query.isBlank()) {
                    Text(
                        text = "搜索标题",
                        fontSize = 13.sp,
                        color = onSurface.copy(alpha = 0.35f)
                    )
                }
                inner()
            }
        )
        Spacer(Modifier.height(6.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            WorkspaceChip(
                text = "全部 " + archiveRows.size,
                selected = workspaceFilter == null
            ) { workspaceFilter = null }
            for (space in workspaces) {
                val count = archiveRows.count { it.workspaceId == space.first }
                if (count > 0) {
                    WorkspaceChip(
                        text = space.second + " " + count,
                        selected = workspaceFilter == space.first
                    ) { workspaceFilter = space.first }
                }
            }
            val noneCount = archiveRows.count { it.workspaceId == null }
            if (noneCount > 0) {
                WorkspaceChip(
                    text = "未分组 " + noneCount,
                    selected = workspaceFilter == WORKSPACE_NONE
                ) { workspaceFilter = WORKSPACE_NONE }
            }
        }
        Spacer(Modifier.height(2.dp))
        if (filtered.isEmpty()) {
            DashBlock()
        } else {
            for (row in shown) {
                Row(
                    // 左右越出卡片内距、波纹铺到卡片边缘；行内再用等量内距把文字放回原位。
                    // 行高显式收紧：默认正文行高 24sp 会让 14sp 与 11sp 的三行各占 24dp，
                    // 五条会话因此把整张卡拉长近一半
                    modifier = Modifier
                        .fillMaxWidth()
                        .bleedHorizontal(16.dp)
                        .saltRowClickable(RectangleShape) { onPick(row) }
                        // 左侧比模块标题再缩进一档（16 + 12），三行整块因此不与标题齐头；
                        // 右侧仍保留 16dp，可点区域与波纹靠 bleed 铺到卡片边缘
                        .padding(start = 28.dp, top = 6.dp, end = 16.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        // 标题与相对时间同行。两者字号不同（14sp / 11sp），若按盒子居中，
                        // 小字的基线会比标题高约 5px，中文标题下看着「浮」起来；改为基线对齐，
                        // 视觉上的底边才是齐的
                        Row {
                            Text(
                                text = row.title,
                                modifier = Modifier
                                    .weight(1f)
                                    .alignByBaseline(),
                                fontSize = 14.sp,
                                lineHeight = 18.sp,
                                color = onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = relativeTime(row.updatedAt),
                                modifier = Modifier
                                    .padding(start = 8.dp)
                                    .alignByBaseline(),
                                fontSize = 11.sp,
                                lineHeight = 18.sp,
                                color = onSurface.copy(alpha = 0.35f),
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                        // 第二行给出归属与规模：工作区 · 轮次 · 累计 token
                        Text(
                            text = buildString {
                                append(workspaceName(row.workspaceId))
                                append(" · ")
                                append(row.rounds).append(" 轮 · ")
                                append(tokenText(row.tokens))
                                if (row.archived) append(" · 已归档")
                            },
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            color = onSurface.copy(alpha = 0.45f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        // 第三行只留质量指标：缓存命中与估算费用（没有价目时不写占位，避免出现「· —」）
                        Text(
                            text = buildString {
                                append(row.cacheRate?.let { "缓存 " + percentText(it) } ?: "缓存 —")
                                row.costCny?.let { append(" · ").append(moneyText(it)) }
                            },
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            color = onSurface.copy(alpha = 0.35f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
            if (filtered.size > visibleCount) {
                Text(
                    text = "展开其余 " + (filtered.size - visibleCount) + " 个会话",
                    modifier = Modifier
                        .fillMaxWidth()
                        .saltRowClickable(RoundedCornerShape(10.dp)) {
                            visibleCount += 5
                        }
                        .padding(vertical = 10.dp),
                    fontSize = 12.sp,
                    // 与下方「收起」成对：展开/收起属次要操作，不使用强调色。
                    color = onSurface.copy(alpha = 0.55f),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
            } else if (visibleCount > 5) {
                Text(
                    text = "收起",
                    modifier = Modifier
                        .fillMaxWidth()
                        .saltRowClickable(RoundedCornerShape(10.dp)) {
                            visibleCount = 5
                        }
                        .padding(vertical = 10.dp),
                    fontSize = 12.sp,
                    color = onSurface.copy(alpha = 0.55f),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
            }
        }
    }
}

@Composable
private fun WorkspaceChip(text: String, selected: Boolean, onClick: () -> Unit) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(
                // 胶囊一律墨底反白：全 App 的 chip 只这一种选中形态，不分单选多选
                if (selected) onSurface
                else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.04f)
            )
            .saltRowClickable(RoundedCornerShape(16.dp), onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Text(
            text = text,
            fontSize = 12.sp,
            color = if (selected) MaterialTheme.colorScheme.surface else onSurface.copy(alpha = 0.55f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 140.dp)
        )
    }
}

private const val WORKSPACE_NONE = "__none__"

/** 会话分类三档的文案与顺序，与抽屉「视图选项」里的菜单逐字一致。 */
private val ARCHIVED_FILTER_LABELS = listOf(
    ArchivedFilter.HIDE to "隐藏已归档",
    ArchivedFilter.SHOW to "全部对话（显示已归档）",
    ArchivedFilter.ONLY to "仅显示已归档"
)

/**
 * 让该行左右各越出一段内距，铺到卡片边缘。
 *
 * 卡片统一给内容 16dp 横向内距。会话行若停在这条内距之内，点击波纹就会在卡片内部
 * 圈出一块矩形，看起来像被裁过；这里把测量宽度放宽、并左移同样的距离，
 * 行内再用等量内距把文字放回原位——文字位置不变，可点区域与波纹铺满整行。
 */
private fun Modifier.bleedHorizontal(inset: Dp): Modifier = layout { measurable, constraints ->
    val extra = inset.roundToPx()
    if (!constraints.hasBoundedWidth) {
        val placeable = measurable.measure(constraints)
        return@layout layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }
    val width = constraints.maxWidth + extra * 2
    val placeable = measurable.measure(
        Constraints(
            minWidth = width,
            maxWidth = width,
            minHeight = constraints.minHeight,
            maxHeight = constraints.maxHeight
        )
    )
    layout(constraints.maxWidth, placeable.height) { placeable.place(-extra, 0) }
}

// ---- 组件与格式化 ----

private data class TimingSeg(
    val label: String,
    val millis: Long,
    val count: Int?,
    val fraction: Float,
    val color: Color
)

private fun timingSegments(
    timing: InsightTiming,
    requests: Int,
    toolCalls: Int
): List<TimingSeg> {
    val total = timing.total.coerceAtLeast(1L)
    fun seg(label: String, millis: Long, count: Int?, colorArgb: Long) = TimingSeg(
        label = label,
        millis = millis,
        count = count,
        fraction = millis.toFloat() / total,
        color = argb(colorArgb)
    )
    return listOf(
        seg("模型等待", timing.ttft, requests, InsightColors.ASSISTANT),
        seg("模型思考", timing.reasoning, requests, InsightColors.INJECT),
        seg("模型回复", timing.text, requests, InsightColors.OUTPUT),
        seg("工具参数", timing.toolArg, toolCalls, InsightColors.TOOLS),
        seg("工具执行", timing.toolExec, toolCalls, InsightColors.TOOL_RESULTS),
        seg("其他开销", timing.other, null, InsightColors.OTHER)
    )
}

private fun compositionSegments(c: SessionComposition): List<Pair<Float, Color>> =
    compositionSegments(c.system, c.skills, c.tools, c.user, c.inject, c.assistant, c.toolResults, c.output)

private fun ledgerSegments(c: LedgerComposition): List<Pair<Float, Color>> =
    compositionSegments(c.system, c.skills, c.tools, c.user, c.inject, c.assistant, c.toolResults, c.output)

private fun compositionSegments(
    system: Int,
    skills: Int,
    tools: Int,
    user: Int,
    inject: Int,
    assistant: Int,
    toolResults: Int,
    output: Int
): List<Pair<Float, Color>> {
    val total = (system + skills + tools + user + inject + assistant + toolResults + output)
        .coerceAtLeast(1)
    return listOf(
        part("系统提示词", system, total, InsightColors.SYSTEM),
        part("工具定义", tools, total, InsightColors.TOOLS),
        part("用户消息", user, total, InsightColors.USER),
        part("注入内容", inject, total, InsightColors.INJECT),
        part("技能注入", skills, total, InsightColors.SKILLS),
        part("助手消息", assistant, total, InsightColors.ASSISTANT),
        part("工具结果", toolResults, total, InsightColors.TOOL_RESULTS),
        part("输出", output, total, InsightColors.OUTPUT)
    )
}

@Composable
private fun CompositionLegend(c: SessionComposition) =
    CompositionLegend(c.system, c.skills, c.tools, c.user, c.inject, c.assistant, c.toolResults, c.output)

@Composable
private fun LedgerLegend(c: LedgerComposition) =
    CompositionLegend(c.system, c.skills, c.tools, c.user, c.inject, c.assistant, c.toolResults, c.output)

@Composable
private fun CompositionLegend(
    system: Int,
    skills: Int,
    tools: Int,
    user: Int,
    inject: Int,
    assistant: Int,
    toolResults: Int,
    output: Int
) {
    val total = (system + skills + tools + user + inject + assistant + toolResults + output)
        .coerceAtLeast(1)
    val rows = listOf(
        Triple("系统提示词", system, InsightColors.SYSTEM),
        Triple("工具定义", tools, InsightColors.TOOLS),
        Triple("用户消息", user, InsightColors.USER),
        Triple("注入内容", inject, InsightColors.INJECT),
        Triple("技能注入", skills, InsightColors.SKILLS),
        Triple("助手消息", assistant, InsightColors.ASSISTANT),
        Triple("工具结果", toolResults, InsightColors.TOOL_RESULTS),
        Triple("输出", output, InsightColors.OUTPUT)
    )
    rows.forEach { (label, tokens, color) ->
        LegendTwoLine(label, percentText(tokens.toFloat() / total), tokenOrDash(tokens), argb(color))
    }
}

private fun tokenOrDash(tokens: Int): String = if (tokens > 0) "≈" + tokenText(tokens.toLong()) else "—"

@Composable
private fun PartRow(part: InsightPart, partsSum: Int) {
    LegendRow(
        label = part.label,
        tokens = part.tokens.toLong(),
        fraction = if (partsSum > 0) part.tokens.toFloat() / partsSum else null,
        color = argb(part.colorArgb)
    )
}

@Composable
private fun InsightCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp)),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            content = content
        )
    }
}

@Composable
private fun KpiCard(
    label: String,
    value: String,
    sub: String,
    modifier: Modifier = Modifier
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = 14.dp, vertical = 9.dp)
    ) {
        Text(text = label, fontSize = 11.sp, color = onSurface.copy(alpha = 0.45f), maxLines = 1)
        Spacer(Modifier.height(1.dp))
        Text(
            text = value,
            fontSize = 20.sp,
            fontWeight = FontWeight.SemiBold,
            color = onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = sub,
            fontSize = 10.sp,
            color = onSurface.copy(alpha = 0.35f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun TabPill(text: String, selected: Boolean, onClick: () -> Unit) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(
                // 与模型页分段同一规范：单选控件选中即为墨底反白。
                // 数据本身使用的八种颜色保持不变，此处仅处理外壳。
                if (selected) onSurface
                else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.04f)
            )
            .saltRowClickable(RoundedCornerShape(10.dp), onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Text(
            text = text,
            fontSize = 13.sp,
            color = if (selected) MaterialTheme.colorScheme.surface else onSurface.copy(alpha = 0.55f)
        )
    }
}

@Composable
private fun RangePill(text: String, selected: Boolean, onClick: () -> Unit) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(
                // 与同页上方三个分段、模型页分段一致：单选即墨底反白
                if (selected) onSurface
                else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.04f)
            )
            .saltRowClickable(RoundedCornerShape(10.dp), onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Text(
            text = text,
            fontSize = 13.sp,
            color = if (selected) MaterialTheme.colorScheme.surface else onSurface.copy(alpha = 0.55f)
        )
    }
}

@Composable
private fun DashBlock() {
    Text(
        text = "—",
        modifier = Modifier.padding(vertical = 10.dp),
        fontSize = 15.sp,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
    )
}

private fun argb(value: Long): Color = Color(value.toInt())

private fun part(label: String, tokens: Int, total: Int, colorArgb: Long): Pair<Float, Color> =
    (tokens.toFloat() / total) to argb(colorArgb)

/**
 * 费用显示。
 *
 * 小于一分钱时写「<¥0.01」而不是「¥0.00」：后者会被读成「没花钱」，
 * 而实际只是两位小数放不下。
 */
private fun moneyText(value: Double): String = when {
    value < 0 && value > -0.01 -> ">-¥0.01"
    value > 0 && value < 0.01 -> "<¥0.01"
    else -> "¥" + String.format(Locale.US, "%.2f", value)
}

private fun relativeTime(millis: Long): String {
    if (millis <= 0L) return "—"
    val diff = (System.currentTimeMillis() - millis).coerceAtLeast(0L)
    val minutes = diff / 60_000L
    if (minutes < 1L) return "不足 1 分钟"
    if (minutes < 60L) return minutes.toString() + " 分钟前"
    val hours = minutes / 60L
    if (hours < 24L) return hours.toString() + " 小时前"
    val days = hours / 24L
    if (days < 7L) return days.toString() + " 天前"
    return SimpleDateFormat("MM-dd", Locale.US).format(Date(millis))
}
