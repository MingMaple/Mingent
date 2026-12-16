package com.zmf.agent.feature.chat

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zmf.agent.capability.subagent.SubAgentContextRuntime
import com.zmf.agent.capability.subagent.SubAgentRegistry
import com.zmf.agent.capability.subagent.SubAgentStats
import com.zmf.agent.capability.tools.displayName
import com.zmf.agent.core.model.BusySendMode
import com.zmf.agent.core.model.ChatMessage
import com.zmf.agent.core.model.SessionPreference
import com.zmf.agent.core.store.ChatSession
import com.zmf.agent.core.store.DraftStore
import com.zmf.agent.core.store.SubAgentContentLoader
import com.zmf.agent.uikit.common.stableStatusBarPadding
import com.zmf.agent.uikit.components.salt.SaltFullPane
import com.zmf.agent.uikit.layout.LocalUiWindow
import com.zmf.agent.uikit.markdown.MarkdownText
import com.zmf.agent.uikit.theme.Palette
import com.zmf.agent.uikit.theme.UiColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 子智能体详情页：复用主会话输入区，按成员自己的隐藏子会话懒加载正文。
 *
 * 正文只读 [SubAgentContentLoader] 单槽缓存；标题、状态、轮次与统计先读 [SubAgentRegistry] 摘要，
 * 正文加载失败只影响本页，不回退到主会话。输入区的模型、思考强度、权限与计划沿用主会话设置。
 */
@Composable
internal fun SubAgentPage(
    viewModel: ChatViewModel,
    ui: ChatUiState,
    entry: SubAgentRegistry.Entry?,
    scope: CoroutineScope,
    onBack: () -> Unit,
    onOpenStats: (String) -> Unit
) {
    val context = LocalContext.current
    val window = LocalUiWindow.current
    val memberId = entry?.id
    val childSessionId = entry?.childSessionId.orEmpty()
    val imageRoot = remember(viewModel.workspaceList, viewModel.currentWorkspaceId, viewModel.currentSessionId) {
        viewModel.currentWorkspaceRoot()
    }
    var loaded by remember(memberId) { mutableStateOf<ChatSession?>(null) }
    var loading by remember(memberId) {
        mutableStateOf(entry != null && entry.childSessionId.isNotBlank())
    }
    var loadError by remember(memberId) { mutableStateOf<String?>(null) }
    var retryTick by remember(memberId) { mutableIntStateOf(0) }
    var traceOpen by ui.subAgentTraceOpen

    // 按成员 id 懒加载正文；运行中按轮次刷新，其余只在进入、重试与成员切换时读取。
    LaunchedEffect(memberId, childSessionId, entry?.state, entry?.rounds, retryTick) {
        if (memberId == null) {
            loaded = null
            loading = false
            loadError = null
            return@LaunchedEffect
        }
        if (childSessionId.isBlank()) {
            loaded = null
            loading = false
            loadError = "记录不存在"
            return@LaunchedEffect
        }
        loading = loaded == null
        val result = withContext(Dispatchers.IO) {
            if (entry?.state == SubAgentRegistry.RUNNING) {
                SubAgentContentLoader.releaseIf(childSessionId, "刷新运行中正文")
            }
            SubAgentContentLoader.load(context.applicationContext, childSessionId)
        }
        if (result == null) {
            loaded = null
            loadError = "读取失败，请重试"
        } else {
            loaded = result
            loadError = null
        }
        loading = false
    }
    DisposableEffect(memberId, childSessionId) {
        onDispose {
            if (childSessionId.isNotBlank()) {
                SubAgentContentLoader.releaseIf(childSessionId, "离开子智能体页")
            }
        }
    }

    // 输入区草稿与附件按成员 id 分槽；草稿进 DraftStore，附件走 ComposerState 的工作区相对路径槽。
    val slotKey = "sa:" + (memberId ?: "")
    val draftKey = "sa:" + (memberId ?: "")
    var subError by remember(memberId) { mutableStateOf<String?>(null) }
    val composer = remember(memberId, viewModel.currentSessionId) {
        ComposerState(
            appContext = context.applicationContext,
            workspaceRoot = { viewModel.currentWorkspaceRoot() },
            sessionsReferencingUploads = { null },
            scope = scope,
            reportError = { subError = it },
            sessionIdOf = { slotKey }
        )
    }
    var draft by remember(memberId) {
        mutableStateOf(TextFieldValue(if (memberId != null) DraftStore.text(context.applicationContext, draftKey) else ""))
    }
    LaunchedEffect(draft.text, memberId) {
        if (memberId == null) return@LaunchedEffect
        delay(350)
        withContext(Dispatchers.IO) {
            DraftStore.put(context.applicationContext, draftKey, draft.text)
        }
    }
    DisposableEffect(memberId) {
        onDispose {
            if (memberId != null) {
                val text = draft.text
                DraftStore.put(context.applicationContext, draftKey, text)
            }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) composer.attachFile(uri, scope)
    }

    val multi = entry?.multiTurn == true
    val running = entry?.state == SubAgentRegistry.RUNNING
    val archived = entry?.archived == true
    val inputEnabled = entry != null && multi && !archived
    val modelEnabled = entry != null && multi && !archived
    val allowedCommands: Set<ComposerCommand> = when {
        entry == null -> emptySet()
        inputEnabled && !running -> setOf(ComposerCommand.ADD_FILE, ComposerCommand.ADD_PLAN, ComposerCommand.CONTEXT)
        else -> setOf(ComposerCommand.CONTEXT)
    }
    val placeholder = when {
        entry == null -> "记录不存在"
        archived -> "已归档，请让助手恢复后继续对话"
        !multi -> "单轮子智能体没有下一轮"
        running -> "子智能体正在运行，结束后再发送"
        else -> "发送消息继续这个子智能体"
    }
    val stats = entry?.stats ?: SubAgentStats()
    val cacheTotal = stats.cacheHitTokens + stats.cacheMissTokens + stats.cacheWriteTokens
    val cachePercent = if (cacheTotal > 0) stats.cacheHitTokens * 100f / cacheTotal else null
    val contextUsage = remember(entry?.id, loaded, viewModel.model, viewModel.currentProviderId) {
        val currentLoaded = loaded
        if (entry == null || currentLoaded == null) {
            ContextUsageInfo()
        } else {
            runCatching {
                val runtime = SubAgentContextRuntime(
                    context = context.applicationContext,
                    agentId = entry.id,
                    parentSessionId = entry.sessionId,
                    childSessionId = entry.childSessionId,
                    messages = currentLoaded.messages.toMutableList(),
                    toolsProvider = { viewModel.toolRegistry }
                )
                val reading = runtime.reading()
                val b = reading.breakdown
                ContextUsageInfo(
                    used = reading.estimatedTokens,
                    window = reading.windowTokens.coerceAtLeast(1),
                    systemTokens = b.system + b.skills + b.summary,
                    toolTokens = b.tools,
                    messageTokens = b.user + b.assistant + b.toolResults
                )
            }.getOrNull() ?: ContextUsageInfo()
        }
    }
    val quick = rememberComposerQuickSheet(viewModel)
    val composerStatus = remember(entry?.rounds, stats) {
        ComposerStatus(
            rounds = if ((entry?.rounds ?: 0) > 0) entry?.rounds ?: 0 else stats.turns,
            steps = stats.steps,
            tokensPerSec = null,
            totalTokens = stats.promptTokens + stats.completionTokens,
            cacheHitPercent = cachePercent
        )
    }
    val composerStats = remember(stats, cachePercent) {
        ComposerStatsInfo(
            modelMillis = stats.modelMillis,
            toolMillis = stats.toolMillis,
            ttftAverageMillis = null,
            tokensPerSec = null,
            cacheHitTokens = stats.cacheHitTokens,
            cacheMissTokens = stats.cacheMissTokens,
            cacheHitPercent = cachePercent,
            outputTokens = stats.completionTokens
        )
    }
    val pending = mergePending(
        imageRoot,
        composer.attachments.toList(),
        composer.pendingImages.toList()
    )

    val binding = object : ComposerBinding {
        override val value = draft
        override val turnPhase = if (running) TurnPhase.RUNNING else TurnPhase.IDLE
        override val hasAttachment = pending.isNotEmpty()
        override val planMode = multi && !archived && viewModel.planMode
        override val activeGoal = false
        override val busyMode = BusySendMode.QUEUE
        override val permissionLabel = viewModel.permissionLevel.displayName()
        override val permissionLevel = viewModel.permissionLevel
        override val skills = emptyList<String>()
        override val queue = emptyList<QueuedMessage>()
        override val status = composerStatus
        override val stats = composerStats
        override val usage = contextUsage
        override val modelLabel = modelDisplayName(viewModel.model)
        override val effortLabel = effortDisplayName(
            if (viewModel.thinkingEnabled) viewModel.thinkingEffort else SessionPreference.EFFORT_OFF
        )
        override val quick = quick
        override val inputEnabled = inputEnabled
        override val modelEnabled = modelEnabled
        override val permissionEnabled = false
        override val allowedCommands = allowedCommands
        override val placeholderOverride = placeholder
        override val sendBlocked = running || !inputEnabled

        override fun onValueChange(value: TextFieldValue) {
            if (inputEnabled) draft = value
        }

        override fun onEditQueued(message: QueuedMessage) = Unit
        override fun onDeleteQueued(message: QueuedMessage) = Unit
        override fun onSendQueued(message: QueuedMessage) = Unit
        override fun onPlus() = Unit
        override fun onMention() {
            if (inputEnabled && !running) picker.launch("*/*")
        }

        override fun onSend() {
            if (memberId == null || !inputEnabled || running) return
            val files = composer.attachments.toList()
            val images = composer.pendingImages.toList()
            if (draft.text.isBlank() && files.isEmpty() && images.isEmpty()) return
            viewModel.continueSubAgent(memberId, draft.text, scope, files, images)
            draft = TextFieldValue("")
            composer.clearSlot(slotKey)
            DraftStore.put(context.applicationContext, draftKey, "")
        }

        override fun onSteerAll() = Unit
        override fun onStop() {
            if (memberId != null) viewModel.cancelSubAgent(memberId)
        }

        override fun onPermissionPick(level: com.zmf.agent.core.model.PermissionLevel) = Unit
        override fun onComposerCommand(command: ComposerCommand) {
            when (command) {
                ComposerCommand.ADD_FILE -> if (inputEnabled && !running) picker.launch("*/*")
                ComposerCommand.ADD_PLAN -> if (inputEnabled && !running) viewModel.togglePlanMode()
                ComposerCommand.CONTEXT -> if (memberId != null) onOpenStats(memberId)
                else -> Unit
            }
        }

        override fun onSkillPick(name: String) = Unit
        override fun onOpenContextPage() {
            if (memberId != null) onOpenStats(memberId)
        }
    }

    val chatColumn: @Composable (Modifier) -> Unit = { modifier ->
        Column(
            modifier = modifier
                .fillMaxSize()
                .stableStatusBarPadding()
                .imePadding()
        ) {
            SubAgentHeader(
                entry = entry,
                archived = archived,
                onBack = {
                    if (traceOpen) traceOpen = false else onBack()
                },
                splitTrace = window.traceSplitPane,
                onTraceClick = { traceOpen = !traceOpen }
            )
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when {
                    entry == null -> CenteredHint("记录不存在")
                    loading && loaded == null -> CenteredHint("正在加载子智能体对话…")
                    loadError != null && loaded == null -> Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = loadError.orEmpty(),
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "重试",
                            modifier = Modifier
                                .clickable { retryTick++ }
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                            fontSize = 12.sp,
                            color = UiColors.accentFg
                        )
                    }
                    else -> LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        val messages = loaded?.messages.orEmpty()
                        if (messages.isEmpty()) {
                            item { CenteredHint("暂无对话记录") }
                        }
                        items(messages.size, key = { index -> index }) { index ->
                            SubAgentMessageRow(messages[index])
                        }
                    }
                }
            }
            (viewModel.subAgentError ?: subError)?.let { error ->
                Text(
                    text = error,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .clickable {
                            viewModel.subAgentError = null
                            subError = null
                        }
                        .padding(vertical = 4.dp),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.error
                )
            }
            if (pending.isNotEmpty()) {
                val scroll = rememberScrollState()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(scroll)
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    pending.forEach { item ->
                        if (item.isImage) {
                            PendingImageThumb(
                                relPath = item.pending.relPath,
                                root = imageRoot,
                                onClick = {},
                                onRemove = { composer.detachImage(item.index) }
                            )
                        } else {
                            PendingFileChip(
                                name = item.pending.name,
                                onRemove = { composer.detachFile(item.index) }
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            BoundComposer(
                binding = binding,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
            )
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        if (window.traceSplitPane) {
            Row(modifier = Modifier.fillMaxSize()) {
                Box(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    contentAlignment = Alignment.TopCenter
                ) {
                    chatColumn(
                        Modifier
                            .widthIn(max = window.chatMaxWidth)
                            .fillMaxHeight()
                    )
                }
                if (traceOpen) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .width(1.dp)
                            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f))
                    )
                    Box(modifier = Modifier.width(window.tracePaneWidth).fillMaxHeight()) {
                        SubAgentTraceContent(
                            entry = entry,
                            messages = loaded?.messages.orEmpty(),
                            loading = loading,
                            imageRoot = imageRoot,
                            closeButton = true,
                            onBack = { traceOpen = false }
                        )
                    }
                }
            }
        } else {
            SaltFullPane(
                open = traceOpen,
                onOpenChange = { traceOpen = it },
                gestureEnabled = true,
                panel = {
                    SubAgentTraceContent(
                        entry = entry,
                        messages = loaded?.messages.orEmpty(),
                        loading = loading,
                        imageRoot = imageRoot,
                        closeButton = false,
                        onBack = { traceOpen = false }
                    )
                }
            ) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                    chatColumn(
                        Modifier
                            .widthIn(max = window.chatMaxWidth)
                            .fillMaxHeight()
                    )
                }
            }
        }
    }
}

@Composable
private fun SubAgentHeader(
    entry: SubAgentRegistry.Entry?,
    archived: Boolean,
    onBack: () -> Unit,
    splitTrace: Boolean,
    onTraceClick: () -> Unit
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "←",
            modifier = Modifier.clickable(onClick = onBack).padding(horizontal = 8.dp, vertical = 4.dp),
            fontSize = 20.sp,
            color = MaterialTheme.colorScheme.onBackground
        )
        Text(
            text = entry?.description?.ifBlank { null } ?: "子智能体",
            modifier = Modifier.weight(1f).padding(start = 8.dp),
            fontSize = 16.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onBackground
        )
        if (entry != null) {
            if (archived) {
                Text(
                    text = "已归档",
                    fontSize = 11.sp,
                    color = onSurface.copy(alpha = 0.45f),
                    maxLines = 1,
                    softWrap = false
                )
                Spacer(Modifier.width(8.dp))
            }
            if (splitTrace) {
                TraceGlyph(onClick = onTraceClick)
                Spacer(Modifier.width(8.dp))
            }
            // 状态点与主会话右上角同款：运行中蓝、完成绿、失败红。
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .background(subAgentHeaderStateColor(entry.state), CircleShape)
            )
            Spacer(Modifier.width(8.dp))
        }
    }
}

@Composable
private fun SubAgentTraceContent(
    entry: SubAgentRegistry.Entry?,
    messages: List<ChatMessage>,
    loading: Boolean,
    imageRoot: File,
    closeButton: Boolean,
    onBack: () -> Unit
) {
    if (entry == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CenteredHint("记录不存在")
        }
        return
    }
    if (loading && messages.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CenteredHint("正在加载子智能体对话…")
        }
        return
    }
    TracePage(
        sessionTitle = entry.description.ifBlank { "子智能体" },
        messages = messages,
        imageRoot = imageRoot,
        onBack = onBack,
        closeButton = closeButton
    )
}

@Composable
private fun CenteredHint(text: String) {
    Text(
        text = text,
        modifier = Modifier.padding(24.dp),
        fontSize = 12.sp,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
        maxLines = 1,
        softWrap = false
    )
}

@Composable
private fun SubAgentMessageRow(message: ChatMessage) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    when (message.role) {
        "user" -> Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            Surface(
                color = onSurface.copy(alpha = 0.07f),
                shape = RoundedCornerShape(
                    topStart = 16.dp,
                    topEnd = 16.dp,
                    bottomStart = 16.dp,
                    bottomEnd = 6.dp
                ),
                modifier = Modifier.widthIn(max = 300.dp)
            ) {
                Text(
                    text = message.content,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    fontSize = 14.sp,
                    color = onSurface
                )
            }
        }
        "assistant" -> Column(modifier = Modifier.fillMaxWidth()) {
            val tools = message.toolCalls.map { it.name }
            if (tools.isNotEmpty()) {
                Text(
                    text = "工具 " + tools.joinToString("、"),
                    fontSize = 11.sp,
                    color = onSurface.copy(alpha = 0.45f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(4.dp))
            }
            if (message.content.isNotBlank()) {
                MarkdownText(text = message.content, fontSize = 14.sp, color = onSurface)
            }
        }
        "tool" -> {
            val preview = message.content.take(600)
            if (preview.isNotBlank()) {
                Text(
                    text = (message.toolName?.let { "工具 $it 结果：" } ?: "工具结果：") + preview,
                    fontSize = 12.sp,
                    color = onSurface.copy(alpha = 0.55f)
                )
            }
        }
        else -> Unit
    }
}

@Composable
private fun subAgentHeaderStateColor(state: String?): Color {
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    return when (state) {
        SubAgentRegistry.RUNNING -> if (dark) Palette.DarkAccentFg else Palette.LightAccentFg
        SubAgentRegistry.DONE -> if (dark) Palette.DarkSuccess else Palette.LightSuccess
        SubAgentRegistry.FAILED -> MaterialTheme.colorScheme.error
        else -> if (dark) Palette.DarkAccentFg else Palette.LightAccentFg
    }
}
