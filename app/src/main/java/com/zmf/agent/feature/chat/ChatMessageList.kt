package com.zmf.agent.feature.chat

import android.content.Context
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.zmf.agent.capability.runtime.AskBridge
import com.zmf.agent.capability.tts.TtsRuntime
import com.zmf.agent.core.log.FileLog
import com.zmf.agent.core.log.Lvl
import com.zmf.agent.core.prefs.TtsPrefs
import com.zmf.agent.capability.tts.TtsSource
import com.zmf.agent.uikit.layout.LocalUiWindow
import com.zmf.agent.uikit.markdown.FileLinkRouter
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import java.io.File
import com.zmf.agent.uikit.glass.LocalGlassContentTopInset

/**
 * 「加载更早」只由点击驱动，不做自动补页。
 *
 * 此前这里有一个「首个可见条目进入窗口顶部 8 条以内即自动 loadEarlier」的预取阈值。
 * 它把 DSH「距顶 ≤ 2 个视口才预取」的预取门槛换成了「8 个条目」，实际效果是：
 * 长会话每屏只放得下三四条，滚到离顶还有两屏时就已经自动补页，
 * 折叠行在屏幕上只闪一下就变成「正在加载」，用户既看不到提示也来不及点，
 * 与「较远内容收束成一行可点击提示、点击后加载一部分」的原机制相反。
 * 现在恢复为纯点击：滚动到顶部看到那一行，点它才补一页。
 */

/**
 * 消息流与其上的两层浮层：面板遮罩、分叉时的「瞬灭」盖板。
 *
 * 为 Column 中占用剩余高度的一格，因此必须保留 `weight(1f)`——这也是其声明为 ColumnScope
 * 扩展的原因：`Modifier.weight` 仅在该作用域内可用。
 */
@Composable
internal fun ColumnScope.ChatMessageList(
    viewModel: ChatViewModel,
    ui: ChatUiState,
    context: Context,
    imageRoot: File,
    items: List<ChatItem>,
    listState: LazyListState,
    imeVisible: Boolean
) {
    val scope = rememberCoroutineScope()
    var viewer by ui.viewer
    var selectionTarget by ui.selectionTarget
    var selectionVisible by ui.selectionVisible
    var imageMenuTarget by ui.imageMenuTarget
    var imageMenuVisible by ui.imageMenuVisible
    var rollbackUserIndex by ui.rollbackUserIndex
    var turnUsage by ui.turnUsage
    var forkReloading by ui.forkReloading
    val composerPanel = ui.composerPanel
    val forkReloadAlpha by animateFloatAsState(
        targetValue = if (forkReloading) 1f else 0f,
        animationSpec = tween(durationMillis = if (forkReloading) 70 else 140),
        label = "forkReload"
    )
    val forkWithReload: (() -> Unit) -> Unit = { action -> ui.forkWithReload(scope, action) }

    // 提问通道与聊天页同生共死：组合建立时绑定本页实现，销毁时仅清除自己绑定的那一份，
    // 重复建立或销毁均不产生副作用。
    DisposableEffect(context) {
        QuestionCenter.bind(context)
        AskBridge.port = QuestionCenter
        onDispose {
            // 仅清除自己绑定的那一份：其他界面若已接管端口，不得将其一并撤销
            if (AskBridge.port === QuestionCenter) AskBridge.port = null
        }
    }

    // 前后台切换：回到前台取消待作答通知，退到后台时为当前会话的挂起提问补发通知。
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> QuestionCenter.onForeground()
                Lifecycle.Event.ON_PAUSE -> QuestionCenter.onBackground(viewModel.currentSessionId)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 消息条数：本文件从 messages 里唯一需要订阅的结构信息。
    // SnapshotStateList 的 size 与 get() 记在同一份状态记录上，直接读会让整列在每次流式
    // 写入时失效（正文本身由各行按索引自读，不需要这一层跟着重组）。
    // 收口成 derivedStateOf 后，依赖照旧随写入失效，但重算只是 O(1) 的 size，值不变就不通知。
    val messageCount by remember(viewModel) {
        derivedStateOf { viewModel.messages.size }
    }

    // 本会话产出的文件：卡片、正文里的产物链接、预览页列表三处共用同一份推导结果。
    // 推导只读每条消息的 produced：attachProduced 只会追加并按路径去重，从不改写既有条目，
    // 因此「消息条数 + 产物总数」足以判定有无新产物；配合会话 id 与本会话工作区根缓存结果，
    // 流式逐 token 重组时不再重扫整轮并重算绝对路径。messages 是就地变异的快照列表，
    // 不能直接拿列表或消息当键，否则永远不会失效。
    // 产物总数本身也要收口：它是每次组合都遍历全表的 O(n)，此前每重组一次就扫一遍。
    // derivedStateOf 只在其依赖（会话 id、messages 列表本身）变化后重读一次，其余重组直接取值。
    // 不能改用「消息条数」当 remember 键：attachProduced 以整体替换消息元素的方式追加产物，
    // 条数不变而产物变多，按条数缓存会漏掉这一类更新（产物卡片与正文链接将不再刷新）。
    val producedCount by remember {
        derivedStateOf { viewModel.messages.sumOf { it.produced.size } }
    }
    val producedFiles = remember(
        viewModel.currentSessionId,
        messageCount,
        producedCount,
        imageRoot
    ) {
        ProducedFiles.of(viewModel.messages, imageRoot)
    }
    // 行内代码里的产物路径按这一份集合解析；换会话或新写出文件时重挂一次
    DisposableEffect(producedFiles) {
        FileLinkRouter.attach { token -> ProducedFiles.match(producedFiles, token)?.path }
        FileLinkRouter.open = { path ->
            // 在预览页里点开文件链接＝进入下一层：记下来路，系统返回时逐层退回
            if (ui.page.value == AppPage.PREVIEW) {
                PreviewTabs.openChild(path)
            } else {
                PreviewTabs.open(path)
            }
            ui.page.value = AppPage.PREVIEW
            true
        }
        onDispose { FileLinkRouter.attach(null) }
    }
    val openPreview: (String) -> Unit = { path ->
        PreviewTabs.open(path)
        ui.page.value = AppPage.PREVIEW
    }

    // 长按小窗仅在列表未滑动时弹出。
    fun longPressAllowed(): Boolean = !listState.isScrollInProgress

    val density = LocalDensity.current
    val window = LocalUiWindow.current
    // 顶部玻璃带的高度：消息从这里往下排，向上滚动时从带下穿过（带内仍是同一条列表）
    val glassTopInset = LocalGlassContentTopInset.current
    val bottomTolerancePx = with(density) { 200.dp.toPx() }.toInt()
    // 列表底部内容内距：视口下沿与「最后一条真正贴底时的下沿」相差这一块，
    // 贴底计算与 contentPadding 必须共用同一份取值，否则底部会固定留出可上滑的空区。
    val listBottomInset = if (window.compactChrome) 8.dp else 16.dp
    val listBottomInsetPx = with(density) { listBottomInset.toPx() }.toInt()
    // 吸附允许补的最大差额：只补测不准的那几 dp，不承担「回到刚离开的位置」这种整屏位移。
    val settleSlackPx = with(density) { 12.dp.toPx() }.toInt()
    // 提问不再挂在消息列末尾：它在输入区槽位以伴随面板形态出现（见 QuestionPanel），
    // 这张列表只负责消息本身，滚动跟随也就回到「最后一条消息」这一种目标。
    // 自动重试节点：跟随在本轮消息之后占用列表最后一格（对齐 DSH 把 model-retry 放进消息流）
    val retryInfo = viewModel.modelRetry
    val retryItemIndex = if (retryInfo != null && items.isNotEmpty()) items.size else -1
    val followIndex = if (retryItemIndex >= 0) retryItemIndex else items.lastIndex
    // 跟随触发键：新消息 / 工具返回 / 流式正文任一变化即滚动到底。
    //
    // 其中「末条正文长度」「末条思考长度」是逐帧变化的读数。写在这里（组合期）会让整个
    // 消息列随每次流式写入失效重组，而它们只服务于「要不要跟到底部」这一件事。
    // 因此改由下方 snapshotFlow 在协程里订阅：值仍逐帧到达、比较规则仍是 equals、
    // 触发点与改前逐项一致，但不再产生任何组合失效。
    // items / followIndex 通过 rememberUpdatedState 取最新值，协程无需随它们重启。
    // 底部内距随之一起取最新值：Activity 声明了 orientation 不重建，横竖屏切换会改 compactChrome，
    // 而这条协程不再随组合重启，直接捕获会一直用到旧值。
    val itemsState = rememberUpdatedState(items)
    val followIndexState = rememberUpdatedState(followIndex)
    val followInsetState = rememberUpdatedState(listBottomInsetPx)

    // 流式期间的「最后一条助手消息」下标。
    // 工具结果以 role="tool" 追加至 messages，工具执行的数秒内 messages 末尾不是 assistant：
    // 若以 messages.lastIndex 作为判据，本回合会被判断为「已经结束」，过程区折叠，
    // 待下一轮 assistant 消息到达后又自动展开（2026-10-30 用户反馈的偶发折叠）。
    // 角色序列仅在追加或回滚时变化，均与条数绑定，因此按条数记忆，token 级重组无需重扫。
    val lastAssistantIndex = remember(viewModel.currentSessionId, messageCount) {
        viewModel.messages.indexOfLast { it.role == "assistant" }
    }

    // 最后一条「用户亲手发送」的提问下标。
    //
    // 插话会立刻在末尾追加一条 user 消息：被它插入其后的那一轮，从用户视角已经结束
    // （没有最终输出，只有过程），过程区应当立刻折叠成计数行，而不是把一整排工具卡摊在表面。
    // 只认非代发消息：后台任务结算注入的是 programmatic = true，那不算用户开口，
    // 它注入时本轮仍在继续，不触发折叠。
    val lastUserIndex = remember(viewModel.currentSessionId, messageCount) {
        viewModel.messages.indexOfLast { it.role == "user" && !it.programmatic }
    }

    // 朗读总开关：按「当前页 + 会话」读一次偏好。
    // 设置页改完开关返回聊天页时页面值会变，此处随键重读，气泡上的喇叭立刻按新状态出现或消失，
    // 不必重启；换会话同样重读，避免把上一个会话的页面状态留到下一个会话。
    val speakEnabled = remember(ui.page.value, viewModel.currentSessionId) {
        TtsPrefs.loadEnabled(context)
    }

    // 自动朗读：本会话由「运行中」转为「已结束」的那一刻，把最新助手回合交给朗读运行时。
    // 触发点放在界面层而不是 SendController 的收尾段：收尾段处于 NonCancellable，
    // 任何阻塞都会拖住会话释放。同一回合用「会话 + 首条消息索引 + 文本长度」去重，
    // 切走再切回、或同一条回复被重新渲染，都不会重复开口。
    // 总开关关闭时不开口：条件在每次收尾时刻现读偏好，开关改动无需重启本协程。
    var spokenTurnKey by remember { mutableStateOf("") }
    LaunchedEffect(viewModel.currentSessionId) {
        var wasStreaming = viewModel.isStreaming
        snapshotFlow { viewModel.isStreaming }.collect { streaming ->
            if (wasStreaming && !streaming && TtsPrefs.loadEnabled(context) &&
                TtsPrefs.loadAutoSpeak(context)
            ) {
                val messages = viewModel.messages
                val turn = buildChatItems(messages).lastOrNull() as? ChatItem.AssistantItem
                val sources = turn?.indices?.mapNotNull { index ->
                    messages.getOrNull(index)?.content?.takeIf { content -> content.isNotBlank() }
                        ?.let { TtsSource(index, it) }
                }.orEmpty()
                val script = buildTtsScript(sources)
                val key = viewModel.currentSessionId + "|" +
                    (turn?.indices?.firstOrNull() ?: -1) + "|" + script.fullText.length
                if (script.units.isNotEmpty() && key != spokenTurnKey) {
                    spokenTurnKey = key
                    TtsRuntime.speak(context, script, viewModel.currentSessionId)
                }
            }
            wasStreaming = streaming
        }
    }

    // 键盘弹起时视口会先变矮：此时再判断「是否停在底部」，原本贴底的位置已被顶开，
    // 判断结果始终为「不在底部」，列表不会移动。因此在键盘收起期间持续记录该判断，
    // 真正弹起时使用「弹起前」的记录。
    var wasAtBottom by ui.wasAtBottom
    LaunchedEffect(imeVisible) {
        if (imeVisible) return@LaunchedEffect
        snapshotFlow { listState.isNearBottom(bottomTolerancePx) }.collect { wasAtBottom = it }
    }

    // 手势优先于位置：用户往回翻过，就锁住「不吸底」，直到他自己滑回末尾。
    //
    // 只用 200dp 容差判「贴底」是不够的：上翻 349px 仍被判为贴底，流式回复一变高，
    // settle 就把列表拽回底部（2026-11-28 真机：settle 执行 animateScrollBy(397)）。
    // 容差留给键盘动画，吸附是否允许另由这道手势锁决定。
    // 贴底手势锁放在 ui（共享状态）里：玻璃带把本列表整份再组合一次（带内模糊副本），
    // 本地 remember 的锁会各持一份、互不相认，上翻时被副本的吸底协程拽回底部（2026-12-10）。
    var userAwayFromBottom by ui.bottomLocked
    // 回到末尾的判定要严：末条下沿落在视口内且距底不超过一个条目高。
    val returnToBottomPx = with(density) { 24.dp.toPx() }.toInt()
    // 诊断（保留）：手势抬起的时刻。吸底日志带出「距手势结束多少毫秒」，
    // 才能把 0.6–1.5 秒的回弹拆分为「手势滑停 + 120ms 延迟 + 动画」三段。只记时间，不参与判定。
    var gestureEndAt by remember { mutableStateOf(0L) }
    LaunchedEffect(listState) {
        // 只在「进入滚动的那一帧」记一行：滚动中的位置/末条高度每帧都在变，
        // 逐帧记会把日志刷满（首版即如此，512KB 二十秒就轮转一档）。
        var scrollingBefore = false
        snapshotFlow {
            val info = listState.layoutInfo
            val tail = info.visibleItemsInfo.lastOrNull()
            val tailGap = if (tail != null && tail.index == followIndexState.value)
                tail.offset + tail.size - info.viewportEndOffset else Int.MAX_VALUE
            Triple(listState.isScrollInProgress, listState.lastScrolledBackward, tailGap)
        }.collect { (scrolling, backward, tailGap) ->
            // 置锁只看方向：backward=true 说明上一次滚动是往列表开头去（用户在翻历史），
            // 手势结束的那一帧 scrolling 已落回 false、backward 仍是 true——
            // 若按「scrolling && backward」判定，结束帧两个分支都不中，锁保持未置位，
            // 紧随其后的吸底协程就把列表拽回底部（2026-12-10 真机：上翻 576px 被吸回）。
            if (backward) userAwayFromBottom = true
            else if (!scrolling && tailGap <= returnToBottomPx) userAwayFromBottom = false
            if (scrolling) {
                // 手势开始也要记：只有「开始过」才说明事件真的到达了列表。
                if (gestureEndAt != 0L) gestureEndAt = 0L
                if (!scrollingBefore) {
                    scrollingBefore = true
                    // 「手势开始/结束」两条保留 INFO（调研 4.5：判「吸底/回位」的唯一证据）
                    FileLog.log(Lvl.INFO, "session") {
                        "滚动诊断 手势开始：逆向=" + backward +
                            " 首项=" + listState.firstVisibleItemIndex +
                            " 偏移=" + listState.firstVisibleItemScrollOffset +
                            " 手势锁=" + userAwayFromBottom
                    }
                }
                return@collect
            }
            scrollingBefore = false
            gestureEndAt = android.os.SystemClock.uptimeMillis()
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()
            val tail = info.visibleItemsInfo.lastOrNull { it.index == followIndexState.value }
            FileLog.log(Lvl.INFO, "session") {
                "滚动诊断 手势结束：逆向=" + backward +
                    " 贴底判断=" + listState.isNearBottom(bottomTolerancePx) +
                    " 首项=" + listState.firstVisibleItemIndex +
                    " 偏移=" + listState.firstVisibleItemScrollOffset +
                    " 手势锁=" + userAwayFromBottom +
                    " 项下标=" + (last?.index ?: -1) + " 末条距底=" +
                    (tail?.let { it.offset + it.size - info.viewportEndOffset } ?: -1) + "px"
            }
        }
    }

    // 诊断（保留）：跟随日志上一次记过的消息条数，用来把逐字刷新折成一条一行。
    var followedLoggedSize by remember { mutableStateOf(-1) }
    // 用户自己发消息 = 明确要看这一条：手势锁此时解除一次。
    // 手势锁挡的是「后台在长、人在读历史」，不挡「我刚发的消息去哪了」。
    var seenUserMessages by remember(viewModel.currentSessionId) { mutableStateOf(-1) }
    // 新消息 / 工具返回 / 流式正文任一变化都会让上面的键变化。仅在用户原本贴底时跟随，
    // 向上翻阅历史时不被拉回底部（此前每次工具调用都会弹回底部）。
    // 读数搬进 snapshotFlow 后，逐帧变化只驱动这一条协程，不再让消息列重组；
    // collectLatest 保留「新触发取消上一次未走完的滚动」这一原有语义。
    LaunchedEffect(listState) {
        snapshotFlow {
            listOf(
                itemsState.value.size,
                viewModel.messages.size,
                viewModel.messages.lastOrNull()?.content?.length ?: 0,
                viewModel.messages.lastOrNull()?.reasoningContent?.length ?: 0,
                // 重试节点的出现 / 翻次也要触发跟随，否则它可能停在视口外
                viewModel.modelRetry?.retry ?: 0,
                viewModel.messages.count { it.role == "user" }
            )
        }.collectLatest { values ->
            val userCount = values.last()
            if (seenUserMessages < 0) {
                seenUserMessages = userCount
            } else if (userCount > seenUserMessages) {
                seenUserMessages = userCount
                userAwayFromBottom = false
                FileLog.log(Lvl.DEBUG, "session") {
                    "滚动诊断 发送解除手势锁：user 条数=" + userCount
                }
            }
            // 手势锁优先：用户往回翻过就不再跟随，直到他自己滑回末尾。
            if (userAwayFromBottom) return@collectLatest
            if (!wasAtBottom) return@collectLatest
            // 诊断（保留）：跟随只在条数变化时记一行（流式逐字刷新不记），
            // 否则一次回答就能刷满半份日志，把真正要看的吸底行冲掉。
            val messageSize = viewModel.messages.size
            if (messageSize != followedLoggedSize) {
                followedLoggedSize = messageSize
                FileLog.log(Lvl.DEBUG, "session") {
                    "滚动诊断 follow：条数=" + itemsState.value.size + "/" + messageSize +
                        " 贴底判断=true 手势中=" + listState.isScrollInProgress
                }
            }
            followBottom(listState, followIndexState.value, followInsetState.value)
        }
    }

    // 冷启动 / 切换会话的首次落位：必须直接落在最后一条，不停在列表顶部。
    // 为什么不能仅依赖上述跟随逻辑：该逻辑需读取 wasAtBottom，而 wasAtBottom 由下方
    // 「是否贴底」采样写入：重新打开 App 时列表仍在顶部，采样先行得出 false，
    // 跟随逻辑因此被抵消，最终停留在顶部。
    // 此处单独设置一次性锚定：无论当前位置如何，先落至最后一条并恢复「贴底」前提。
    var anchoredInitialPosition by remember(viewModel.currentSessionId) { mutableStateOf(false) }
    // 离开会话时记下阅读位置（绝对序号 + 项内偏移），切回来再恢复。
    //
    // 必须记住「最后一帧非空」的那份列表：切会话时 items 会先被清空再重组，
    // 取最新值得拿到空表，据此换算出的序号一律是 0，回位就落到会话顶部
    // （2026-11-26 真机日志：`阅读位置保存：…项下标=15 … 项数=0`）。
    val itemsForSave = androidx.compose.runtime.remember(viewModel.currentSessionId) {
        androidx.compose.runtime.mutableStateOf(items)
    }
    // 窗口起点与列表配套留一份快照：dispose 时再去问，可能已经是新会话的起点，序号会整体平移
    val baseForSave = androidx.compose.runtime.remember(viewModel.currentSessionId) {
        androidx.compose.runtime.mutableStateOf(viewModel.transcriptStart(viewModel.currentSessionId))
    }
    androidx.compose.runtime.SideEffect {
        if (items.isNotEmpty()) {
            itemsForSave.value = items
            baseForSave.value = viewModel.transcriptStart(viewModel.currentSessionId)
        }
    }
    androidx.compose.runtime.DisposableEffect(viewModel.currentSessionId) {
        val id = viewModel.currentSessionId
        onDispose {
            val list = itemsForSave.value
            // 一条都没有就不写：宁可保留上一次的记录，也不要覆盖成「序号 0」把用户送回顶部
            if (list.isEmpty()) return@onDispose
            val position = listState.firstVisibleItemIndex
            val base = baseForSave.value
            val ordinal = when (val item = list.getOrNull(position)) {
                is ChatItem.UserItem -> base + item.index
                is ChatItem.AssistantItem -> base + item.indices.first()
                // 折叠行代表「窗口首条」
                is ChatItem.LoadEarlier -> base
                null -> base
            }
            SessionScrollMemory.save(id, ordinal, listState.firstVisibleItemScrollOffset)
            // 诊断（保留）：回位偏移时凭这行判断「记下的序号」是否就是离开时那一条，
            // 以及此刻的窗口起点（窗口被重建过就会整体平移）。
            FileLog.log(Lvl.DEBUG, "session") {
                "阅读位置保存：" + id + "，序号=" + ordinal + " 窗口起=" + base +
                    " 项下标=" + position + " 偏移=" + listState.firstVisibleItemScrollOffset +
                    " 项数=" + list.size
            }
        }
    }
    LaunchedEffect(items.size, viewModel.currentSessionId) {
        if (anchoredInitialPosition || items.isEmpty()) {
            // 诊断（保留）：这条 effect 的键含 items.size，进入会话后仍会因新条目重跑；
            // 记一行证明它是被一次性锚定挡下的、并没有第二次改滚动位置。
            FileLog.log(Lvl.DEBUG, "session") {
                "滚动诊断 恢复跳过：锚定=" + anchoredInitialPosition +
                    " 项数=" + items.size + " 会话=" + viewModel.currentSessionId
            }
            return@LaunchedEffect
        }
        // 有记录就回原位，没有才落底。恢复成功即置 anchoredInitialPosition，
        // 不让下面的「落底」逻辑再覆盖一次。
        val id = viewModel.currentSessionId
        val saved = SessionScrollMemory.peek(id)
        if (saved != null) {
            val starts = items.mapNotNull { item ->
                when (item) {
                    is ChatItem.UserItem -> item.index
                    is ChatItem.AssistantItem -> item.indices.first()
                    is ChatItem.LoadEarlier -> null
                }
            }
            val target = restoreItemIndex(saved.ordinal, viewModel.transcriptStart(id), starts)
            // 诊断（保留）：与上面「保存」那行配对读——序号对而目标项偏一，问题在映射；
            // 序号本身就不对，问题在保存时机（窗口起点已变）。
            FileLog.log(Lvl.DEBUG, "session") {
                "阅读位置恢复：" + id + "，记录序号=" + saved.ordinal +
                    " 窗口起=" + viewModel.transcriptStart(id) + " 目标项=" + target.index +
                    " 夹取=" + target.clamped + " 项数=" + items.size +
                    " 锚定=" + anchoredInitialPosition +
                    " 首项=" + (if (items.firstOrNull() is ChatItem.LoadEarlier) "折叠行" else "消息")
            }
            if (target.index >= 0) {
                val offset = if (items.firstOrNull() is ChatItem.LoadEarlier) 1 else 0
                if (target.clamped) {
                    FileLog.log(Lvl.DEBUG, "session") {
                        "阅读位置早于已载入区，退让到窗口首条：" + id + "（序号 " + saved.ordinal + "）"
                    }
                }
                try {
                    listState.scrollToItem(target.index + offset, saved.offset)
                } finally {
                    SessionScrollMemory.forget(id)
                    wasAtBottom = false
                    anchoredInitialPosition = true
                }
                return@LaunchedEffect
            }
        }
        wasAtBottom = true
        // 先完成滚动，再放开绘制：两次状态写入位于同一协程，中间不会插入新的一帧。
        // 若在滚动前放开绘制，读盘完成后会先呈现会话顶部一帧，随后再跳到底部。
        FileLog.log(Lvl.DEBUG, "session") {
            "滚动诊断 首屏落底：会话=" + id + " 项数=" + items.size + " 末项=" + items.lastIndex
        }
        try {
            followBottom(listState, items.lastIndex, listBottomInsetPx)
        } finally {
            anchoredInitialPosition = true
        }
    }

    // 距顶自动预取已移除：补页只由用户点击折叠行触发（见文件头对 [EARLIER_PREFETCH_TOP_ITEMS] 的说明）。

    // 键盘动画期间逐帧跟随底部：视口每减少 Δ，列表同步滚动 Δ，最后一条消息在屏幕上保持不动。
    // 效果为「输入框与列表同步运动」。仅在原本贴底时跟随，翻阅历史时不打断。
    //
    // 仅跟随「视口变矮」方向。键盘收起时视口变高，此时按 Δ 滚动（Δ 为负）等于将内容
    // 向下推移，最后一条连同气泡底部的用量胶囊会被推至输入框与待办条下方：遮挡由此产生。
    //
    // inset 在本 effect 内部按快照订阅，不再由外层作为参数传入：外层在组合期读它会让整页组合
    // 随键盘动画逐帧失效；而把逐帧变化的值当 key 又会每帧取消并重启本协程，上一帧未走完的滚动
    // 被中断后差额永久丢失，最后由下方 settle 补滚一次；用户看到的是键盘停住后列表再跳动一次。
    // 读取改在协程内进行：值仍逐帧到达，每帧的差额一次走完。
    // 取值口径与原先的 imePad 一致：抽屉展开时记为 0（此时键盘由抽屉内的搜索框持有）。
    // inset 只在本协程内读取，不向上共享：上方贴底采样已回退为「键盘收起期间采样」，
    // 不再需要它转成容差。
    val imeInsets = WindowInsets.ime
    var appliedImePadPx by remember { mutableStateOf(0f) }
    LaunchedEffect(listState, imeInsets, density) {
        snapshotFlow {
            if (ui.drawerOpen.value) 0 else imeInsets.getBottom(density)
        }.collect { rawPx ->
            val targetPx = rawPx.toFloat()
            val delta = targetPx - appliedImePadPx
            // 先记录「已跟至何处」再决定是否移动：中途让位（不在底部）时，下一次差值才不会计算错误
            appliedImePadPx = targetPx
            if (delta <= 0f) return@collect
            if (!wasAtBottom) return@collect
            listState.scroll { scrollBy(delta) }
        }
    }

    // 消息区的可见高度：键盘开合、待办条、待发附件行、排队行的出现或收起均会改变该值。这些兄弟节点从下方占用列表空间，视口变化后原本贴底的条目可能落到视口外，因此「贴底」需随视口变化重新计算。
    // 视口稳定后再次校准底部。不得将 imePad / 视口值放入 effect 的 key：键盘动画期间其逐帧变化，effect 会被取消并重启数十次，相当于每帧安排一次延迟吸附，这是掉帧的主要原因。
    // 使用 collectLatest 仅在视口稳定 120ms 后执行一次。
    //
    // 同时监听「最后一条的高度」：消息正文、工具卡与图片的最终高度常在首次测量之后才落定，
    // 只监听视口会漏掉这一类变化，那时底部就会留下固定的可上滑余量。
    // 跟随下标与上面那条协程共用同一份 rememberUpdatedState（followIndexState）
    LaunchedEffect(listState) {
        // 诊断（保留）：记下上一次快照，才能说清这次重发是「视口变了」还是「末条高度变了」。
        var prevPair: Pair<Int, Int>? = null
        snapshotFlow {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()
            info.viewportEndOffset to (if (last?.index == followIndexState.value) last.size else 0)
        }.collectLatest { current ->
            val previous = prevPair
            prevPair = current
            delay(120)
            // 诊断（保留）：只记一笔现场，不改判定。吸底真的动了才值得看这一行。
            val info = listState.layoutInfo
            val tail = info.visibleItemsInfo.lastOrNull { it.index == followIndexState.value }
            val tailBottomDist = tail?.let { it.offset + it.size - info.viewportEndOffset } ?: -1
            val source = when {
                previous == null -> "首帧"
                previous.first != current.first && previous.second != current.second -> "视口+末条高"
                previous.first != current.first -> "视口"
                previous.second != current.second -> "末条高"
                else -> "无变化"
            }
            FileLog.log(Lvl.DEBUG, "session") {
                "滚动诊断 settle 现场：触发源=" + source +
                    " 视口=" + (previous?.first ?: -1) + "→" + current.first +
                    " 末条高=" + (previous?.second ?: -1) + "→" + current.second +
                    " 贴底判断=" + wasAtBottom +
                    " 手势锁=" + userAwayFromBottom +
                    " 手势中=" + listState.isScrollInProgress +
                    " 逆向=" + listState.lastScrolledBackward +
                    " 距手势结束=" + (if (gestureEndAt == 0L) "无" else
                        (android.os.SystemClock.uptimeMillis() - gestureEndAt).toString() + "ms") +
                    " 末条距底=" + tailBottomDist + "px"
            }
            // 吸附只在「没有手势、用户在底部、并且差得不多」时补差：
            // 末条高度变化会把「末条高」那一项从 size 变成 0，从而在用户上翻时也发出一次；
            // 这类触发只允许补几 dp，不能整屏吸回（2026-11-28 真机：上翻 349px 后 animateScrollBy(397)）。
            if (listState.isScrollInProgress) return@collectLatest
            if (userAwayFromBottom) return@collectLatest
            if (!wasAtBottom) return@collectLatest
            val heightTriggered = previous != null && previous.second != current.second
            if (heightTriggered && tailBottomDist > settleSlackPx) return@collectLatest
            val branch = settleToBottom(listState, followIndexState.value, listBottomInsetPx)
            FileLog.log(Lvl.DEBUG, "session") {
                "滚动诊断 settle 执行：" + branch + "，贴底判断=" + wasAtBottom
            }
        }
    }

                    // 消息区 + 挂载于其上方的面板：面板为浮层，不占用列表高度（列表不会重排）
                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    LazyColumn(
                        state = listState,
                        // 首次落位完成前不绘制消息：列表仍参与布局，最后一条可被量出并滚动到位，
                        // 但用户不会先看到会话顶部、再看到跳到底部。
                        modifier = Modifier
                            .fillMaxSize()
                            .alpha(if (anchoredInitialPosition || items.isEmpty()) 1f else 0f),
                        // 横屏高度紧凑时只收纵向内距：左右保持 16dp，气泡宽度不受影响
                        contentPadding = if (window.compactChrome) {
                            PaddingValues(
                                start = 16.dp,
                                top = listBottomInset + glassTopInset,
                                end = 16.dp,
                                bottom = listBottomInset
                            )
                        } else {
                            PaddingValues(
                                start = listBottomInset,
                                top = listBottomInset + glassTopInset,
                                end = listBottomInset,
                                bottom = listBottomInset
                            )
                        },
                        // 内容不足一屏时贴底（Bottom）：新消息应从底部向上增长，不悬于半空。
                        // 内容超过一屏后 Bottom 对齐无法生效，滚动行为与原先的 spacedBy 完全一致。
                        verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.Bottom)
                    ) {
                        // 启动读盘或切换会话的按需加载期间显示「载入历史…」，不显示空会话占位；
                        // 只有载入完成且确实没有消息时才显示「输入消息开始对话」。
                        val emptyHint = chatEmptyHint(viewModel.sessionLoading, viewModel.startupReady)
                        if (items.isEmpty() && emptyHint != null) {
                            item {
                                Box(Modifier.fillParentMaxSize(), contentAlignment = Alignment.Center) {
                                    Text(
                                        text = emptyHint,
                                        fontSize = 14.sp,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
                                    )
                                }
                            }
                        }
                        // 必须提供稳定 key：items(count = ...) 默认以索引作为 key，而流式输出时
                        // 消息条数持续变化，同一索引会指向「另一个回合」，LazyColumn 会将新内容
                        // 复用至旧槽位，槽位中残留的展开/点击状态随之错位。
                        // UserItem 使用消息索引；AssistantItem 使用该轮第一条消息的索引（轮内不变）。
                        items(
                            count = items.size,
                            key = { position ->
                                // key 用**绝对序号**，不能用窗口内下标：前插一页后所有下标都会平移，
                                // 用下标会让每个 key 都变，LazyColumn 无法保持锚点（滚动位置会跳）。
                                val base = viewModel.transcriptStart(viewModel.currentSessionId)
                                when (val item = items[position]) {
                                    is ChatItem.UserItem -> "u" + (base + item.index)
                                    is ChatItem.AssistantItem -> "a" + (base + item.indices.first())
                                    is ChatItem.LoadEarlier -> "earlier"
                                }
                            },
                            // 区分 contentType：用户气泡与助手回合结构不同，不区分会使列表
                            // 将两种行视为同一类型复用，重组时更易携带错误状态。
                            contentType = { position ->
                                when (items[position]) {
                                    is ChatItem.UserItem -> "user"
                                    is ChatItem.AssistantItem -> "assistant"
                                    is ChatItem.LoadEarlier -> "earlier"
                                }
                            }
                        ) { position ->
                            when (val item = items[position]) {
                                is ChatItem.LoadEarlier -> LoadEarlierRow(
                                    // 折叠行的五态见 EarlierState。这里不直接照搬状态值：
                                    // BUSY 是「点的时候本会话正在生成」留下的禁用态，而生成结束时
                                    // 没有任何地方把它复位，那一行会永久停在「正在处理」且不可点——
                                    // 补页机制就此失效（用户点了没反应、也看不出为什么）。
                                    // 因此按「此刻是否真的在生成」派生：生成一结束自动回到可点的「加载更早」。
                                    // 读 isStreaming 同时建立订阅，结束那一帧本行即重组。
                                    state = when {
                                        !viewModel.canLoadEarlier -> EarlierState.END
                                        viewModel.earlierState == EarlierState.BUSY &&
                                            !viewModel.isStreaming -> EarlierState.IDLE
                                        else -> viewModel.earlierState
                                    },
                                    onClick = {
                                        // 锚定：记下「此刻第一可见项」的**绝对序号**，插入后按序号找回那一条。
                                        // 不能按「插入的消息条数」补下标：一页消息进来会重新分组成若干回合，
                                        // 条目数少于消息数，按条数补会跳过头（2026-11-26 真机：首条 r2 msg 8
                                        // 被补到了「第二轮第二十条」）。插入是状态驱动的，返回时列表可能还没重组，
                                        // 所以等条目数真的变了再量。
                                        val position = listState.firstVisibleItemIndex
                                        val offset = listState.firstVisibleItemScrollOffset
                                        val base = viewModel.transcriptStart(viewModel.currentSessionId)
                                        val anchor = when (val item = items.getOrNull(position)) {
                                            is ChatItem.UserItem -> base + item.index
                                            is ChatItem.AssistantItem -> base + item.indices.first()
                                            else -> base
                                        }
                                        val before = viewModel.messages.size
                                        val added = viewModel.loadEarlier()
                                        if (added > 0) {
                                            scope.launch {
                                                // 等消息表真的变长（最多 800ms，等不到也照常量目标项），
                                                // 然后用**新条目表**按序号找回锚点——手上的旧 items 是
                                                // 重组前的快照，用它算出来的下标必然指错。
                                                withTimeoutOrNull(800) {
                                                    snapshotFlow { viewModel.messages.size }
                                                        .first { it > before }
                                                }
                                                val id = viewModel.currentSessionId
                                                val fresh = buildChatItems(
                                                    viewModel.messages,
                                                    viewModel.showEarlierRow
                                                )
                                                val starts = fresh.mapNotNull { item ->
                                                    when (item) {
                                                        is ChatItem.UserItem -> item.index
                                                        is ChatItem.AssistantItem -> item.indices.first()
                                                        is ChatItem.LoadEarlier -> null
                                                    }
                                                }
                                                val target = restoreItemIndex(
                                                    anchor,
                                                    viewModel.transcriptStart(id),
                                                    starts
                                                )
                                                if (target.index >= 0) {
                                                    // 折叠行占第 0 项，消息条目整体后移一位
                                                    val shift =
                                                        if (fresh.firstOrNull() is ChatItem.LoadEarlier) 1 else 0
                                                    listState.scrollToItem(target.index + shift, offset)
                                                }
                                                FileLog.log(Lvl.DEBUG, "session") {
                                                    "加载更早锚定：" + id + "，锚点序号=" + anchor +
                                                        " 插入消息=" + added + " 条目增=" + (fresh.size - items.size) +
                                                        " 目标项=" + target.index + " 夹取=" + target.clamped
                                                }
                                            }
                                        }
                                    }
                                )

                                is ChatItem.UserItem -> UserRow(
                                    message = item.message,
                                    roundsFromEnd = item.roundsFromEnd,
                                    imageRoot = imageRoot,
                                    onCopy = { text ->
                                        copyMarkdownToClipboard(context, text)
                                    },
                                    onSelectText = { text ->
                                        selectionTarget = SelectionTarget(
                                            text = text,
                                            reasoning = ""
                                        )
                                        selectionVisible = true
                                    },
                                    onRollback = { rollbackUserIndex = item.index },
                                    onImageClick = { paths, index, origin ->
                                        viewer = ViewerTarget(paths, index, origin)
                                    },
                                    onImageLongPress = { rel, anchor ->
                                        // 与 openMenu 相同：惯性尚未停止时的按住操作不视为长按
                                        if (longPressAllowed()) {
                                            imageMenuTarget = ImageMenuTarget(
                                                relPath = rel,
                                                userIndex = item.index,
                                                anchor = anchor
                                            )
                                            imageMenuVisible = true
                                        }
                                    },
                                    // 用户上传的非图片附件与助手产物共用同一预览链路
                                    onOpenFile = openPreview
                                )

                                is ChatItem.AssistantItem -> AssistantRow(
                                    all = viewModel.messages,
                                    indices = item.indices,
                                    // 后台任务结算通知触发的回合：只留一行来源说明，不画用户气泡
                                    trigger = item.trigger,
                                    // 「本轮尚未结束」= 正在流式（或本轮结束后已排入续跑），且本条就是最后一条助手消息，
                                    // 并且它之后没有出现新的用户提问。
                                    // 前两条照旧：若仅判断 isStreaming，收尾落盘的数百毫秒内过程区会先折叠、
                                    // 下一段内容到达后又展开，用户观察到的即为「偶发折叠」。
                                    // 第三条专为插话：插话另起一轮后，被截断的那一轮已经没有最终输出，
                                    // 立刻折叠，只留计数行（展开仍可查看整段过程）。
                                    streaming = (viewModel.isStreaming || viewModel.chainPending) &&
                                        item.indices.lastOrNull() == lastAssistantIndex &&
                                        (item.indices.lastOrNull() ?: -1) > lastUserIndex,
                                    toolOutcomes = viewModel.toolOutcomes,
                                    root = imageRoot,
                                    onOpenFile = openPreview,
                                    // 工具卡里的图片与用户上传的图片共用主页同一个查看器
                                    onOpenImage = { paths, index ->
                                        viewer = ViewerTarget(paths, index, null)
                                    },
                                    onCopy = { text ->
                                        copyMarkdownToClipboard(context, text)
                                    },
                                    speakEnabled = speakEnabled,
                                    sessionId = viewModel.currentSessionId,
                                    onSpeak = { script ->
                                        TtsRuntime.speak(context, script, viewModel.currentSessionId)
                                    },
                                    onSelectText = { text, reasoning ->
                                        selectionTarget = SelectionTarget(
                                            text = text,
                                            reasoning = reasoning
                                        )
                                        selectionVisible = true
                                    },
                                    onFork = { boundary -> forkWithReload { viewModel.forkSession(boundary) } },
                                    onUsage = { usage, anchor ->
                                        turnUsage = TurnUsageTarget(usage = usage, anchor = anchor)
                                    }
                                )
                            }
                        }
                        // 自动重试节点：独立一行挂在消息流末尾，不进入 ChatItem（它不属于任何回合的内容）
                        if (retryInfo != null) {
                            item(key = "retry") { ModelRetryRow(retryInfo) }
                        }
                    }

                    // 面板打开时铺设透明遮罩：点击或滑动「输入条以外的区域」即收起面板。
                    // 必须为消息区 Box 的最后一个子节点：输入条与面板浮层均位于其上层，点击面板不会进入此处。
                    // 此前误置于「待办条可见」的 if 分支中，无待办的会话完全没有遮罩：面板打开时仍可
                    // 滚动列表并点开折叠条，面板不会关闭。
                    ComposerScrim(
                        visible = composerPanel.open,
                        onDismiss = { composerPanel.dismiss() }
                    )

                    // 分叉时的「瞬灭再加载」：以页面底色覆盖消息区后淡出。
                    // 置于该层最后：需覆盖列表与上方透明遮罩；不挂载手势，闪烁结束后即透明。
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer { alpha = forkReloadAlpha }
                            .background(MaterialTheme.colorScheme.background)
                    )
                    }
}


/**
 * 消息流顶部的折叠行：单行、五态、无条数与时间（与 DSH 同构）。
 *
 * 为什么不做成摘要行：DSH 实测没有「已折叠 N 条」这种行；历史行一律保留，
 * 真正被摘要替代的只是「请求视图」那一段，界面上不体现为折叠。
 *
 * 状态含义：
 * - [EarlierState.IDLE] 加载更早（可点）
 * - [EarlierState.LOADING] 正在加载（禁用，防连点发出第二个请求）
 * - [EarlierState.BUSY] 正在处理（本轮生成中，禁用）
 * - [EarlierState.ERROR] 重新加载（可点重试）
 * - [EarlierState.END] 已到会话开头（禁用）
 */
@Composable
private fun LoadEarlierRow(state: EarlierState, onClick: () -> Unit) {
    val enabled = state == EarlierState.IDLE || state == EarlierState.ERROR
    val text = when (state) {
        EarlierState.IDLE -> "加载更早"
        EarlierState.LOADING -> "正在加载"
        EarlierState.BUSY -> "正在处理"
        EarlierState.ERROR -> "重新加载"
        EarlierState.END -> "已到会话开头"
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (enabled) Modifier.clickable { onClick() } else Modifier)
            .padding(vertical = 10.dp),
        horizontalArrangement = Arrangement.Center
    ) {
        Text(
            text = text,
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 0.55f else 0.3f)
        )
    }
}
