package com.zmf.agent.feature.chat

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zmf.agent.core.model.PermissionLevel
import com.zmf.agent.core.model.SessionPreference
import com.zmf.agent.core.store.GoalPhase
import com.zmf.agent.core.store.TodoStore
import com.zmf.agent.capability.tools.displayName
import com.zmf.agent.capability.tts.TtsRuntime
import com.zmf.agent.feature.chat.ComposerCommand
import com.zmf.agent.feature.chat.ComposerStatus
import com.zmf.agent.feature.chat.ContextUsageInfo
import com.zmf.agent.uikit.theme.Palette
import com.zmf.agent.uikit.theme.UiColors
import com.zmf.agent.uikit.gesture.blockHorizontalAtEdge
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 输入区上方悬挂的一组提示条：进行中提示、错误条、待发附件、清单进度，下方为输入框本身。
 *
 * 提示条与输入容器是**同级**子项，中间留 8dp：提示条属于「输入框以外的状态」，
 * 不能画进输入容器的底色里，否则会被读成输入框的一部分（与 DSH 同构）。
 *
 * 均在 Column 中按顺序堆叠，均不使用 `weight`，因此为普通组合而不是作用域扩展。
 */
@Composable
internal fun ChatComposerArea(
    viewModel: ChatViewModel,
    ui: ChatUiState,
    context: Context,
    imageRoot: File,
    statusRounds: Int,
    statusSteps: Int,
    /** 「选文件」入口在 [ChatScreen] 手里（要跟输入法开合联动），这里只发一个请求。 */
    onPickFile: () -> Unit,
    /** 下载日志的落点由调用方选（SAF）。 */
    onLogLaunch: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    var viewer by ui.viewer
    var wasAtBottom by ui.wasAtBottom
    var todoDialogVisible by ui.todoDialogVisible
    var inputBarHeightPx by ui.inputBarHeightPx
    val composerPanel = ui.composerPanel
    val openContextHub: (Boolean) -> Unit = ui::openContextHub

    // 提示条的数据一次取齐：下方据「有没有提示条」决定是否留出与输入框的间距
    val activityNow = viewModel.activityText
    val errorNow = viewModel.lastError
    // 待发送附件：文件与图片合并为**同一行**，按添加顺序从左至右排列，超出屏幕时左右滑动。
    // 此前为上下两行（文件一行、图片一行），图片行将文件行顶起并相互遮挡。
    // 两条队列在 ViewModel 中分开存储（图片需单独压缩 JPEG），无法获得统一入队顺序，
    // 故按各自落盘时间戳还原实际先后（见 mergePending）。
    //
    // 合并结果按快照订阅缓存，而不是每次重组都重拼：此前每重组一次就要 toList() 复制两条队列
    // （两个新 ArrayList）、再让 remember 逐元素比较这两份副本。两条队列只会增删（元素本身不可变），
    // derivedStateOf 因此只在队列真变化或换会话时重拼一次；imageRoot 是普通参数，故挂在 remember 键上。
    val pendingEntries by remember(imageRoot) {
        derivedStateOf { mergePending(imageRoot, viewModel.attachments, viewModel.pendingImages) }
    }
    val todosNow = viewModel.todos

    // 朗读条只跟本会话走：切到别的会话时朗读仍在后台继续，条不跟过去。
    // 不在朗读中时只显示一句提示（降级或失败），点按后收起。
    val ttsStatus by TtsRuntime.status.collectAsState()
    val speaking = ttsStatus.active && ttsStatus.sessionId == viewModel.currentSessionId
    val showSpeakBar = speaking || (!ttsStatus.active && ttsStatus.notice != null)

    // 四个 info 对象都是不可变的展示数据，调用方只在下一次组合读一次；来源未变时重建它们没有意义。
    // 此前每重组一次就 new 四个对象、另加 providers 的一次 map，这里按各自的来源收口：
    // 来源全是 data class 或不可变列表，相等比较很便宜，且不改变任何读取时机（仍是快照读）。
    // 说明：这几个来源只在会话结束/切换或设置变更时变化，不在键盘开合、逐 token 流式的路径上。
    val timing = viewModel.sessionTiming
    val composerStatus = remember(statusRounds, statusSteps, timing) {
        ComposerStatus(
            // 轮数 / 步数仅采用 ViewModel 中的实时状态：stats 中的对应字段需进入统计页才刷新，
            // 用户会看到「发送下一句后数字才变化」
            rounds = statusRounds,
            steps = statusSteps,
            // 速度、累计 token、缓存命中均来自本会话的 timing 快照（会落盘，重启不丢失）；
            // 水位不在此行显示：「上下文」按钮的浮窗中已包含百分比
            tokensPerSec = timing.tokensPerSec,
            totalTokens = timing.promptTokens + timing.completionTokens,
            cacheHitPercent = timing.cacheHitPercent
        )
    }
    val composerStats = remember(timing) {
        ComposerStatsInfo(
            modelMillis = timing.modelMillis,
            toolMillis = timing.toolMillis,
            ttftAverageMillis = timing.ttftAverageMillis,
            tokensPerSec = timing.tokensPerSec,
            cacheHitTokens = timing.cacheHitTokens,
            cacheMissTokens = timing.cacheMissTokens,
            cacheHitPercent = timing.cacheHitPercent,
            outputTokens = timing.completionTokens
        )
    }
    val contextSnapshotNow = viewModel.contextSnapshot
    val contextBreakdownNow = viewModel.contextBreakdown
    val contextUsage = remember(contextSnapshotNow, contextBreakdownNow) {
        // 「已用」与三段构成必须自洽：三段之和就是已用，也就是闸门判定的那个水位。
        // 系统提示词一段并进技能目录与摘要抬头（它们同样是拼进 system 的内容），
        // 否则会话一旦有摘要或技能，「~29.7K」的三段加不到「~2.9K」的已用上（真机实测过）。
        val system = contextBreakdownNow.systemTokens +
            contextBreakdownNow.skillTokens +
            contextBreakdownNow.summaryTokens
        ContextUsageInfo(
            used = system + contextBreakdownNow.toolTokens + contextBreakdownNow.messageTokens,
            window = contextSnapshotNow.window,
            systemTokens = system,
            toolTokens = contextBreakdownNow.toolTokens,
            messageTokens = contextBreakdownNow.messageTokens
        )
    }
    // 模型 / 推理等级二级窗的数据与回调；主会话与子智能体页共用同一份实现。
    val quickSheet = rememberComposerQuickSheet(viewModel)
    val pendingAsk = QuestionCenter.activeFor(viewModel.currentSessionId)

    Column(modifier = Modifier.fillMaxWidth()) {
        if (activityNow != null || errorNow != null || pendingEntries.isNotEmpty() ||
            todosNow.isNotEmpty() || showSpeakBar
        ) {
            // 这一列整体悬挂在输入容器上方，与输入容器之间留 8dp。
            // 少了这层 Column 时，各条会与输入框叠画在同一位置——清单条看起来就像内嵌在输入框里。
            Column(
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                activityNow?.let { activity ->
                    Text(
                        text = activity,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                        fontSize = 11.sp,
                        textAlign = TextAlign.End,
                        // 提示条属于「状态文字」，非可点击强调项：与图标、次要文字使用同一中性灰
                        color = Palette.Neutral
                    )
                }

                // 错误条：与清单条同一套悬挂样式（14dp 圆角、浅底），文字仍用错误色
                errorNow?.let { error ->
                    Text(
                        text = error,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(MaterialTheme.colorScheme.error.copy(alpha = 0.08f))
                            .clickable { viewModel.clearError() }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        fontSize = 12.sp,
                        maxLines = 5,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                if (pendingEntries.isNotEmpty()) {
                    // 同一 state 提供给拦截器与横向行：判断「是否到达边界」与实际滑动必须基于同一份状态
                    val pendingScroll = rememberScrollState()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            // blockHorizontalAtEdge 必须先挂载（位于外层），否则边界余量无法接收
                            .blockHorizontalAtEdge(pendingScroll)
                            .horizontalScroll(pendingScroll)
                            .padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        pendingEntries.forEach { entry ->
                            // relPath 在本次入队中唯一：列表中途插入删除时，缩略图的滑动位置与
                            // 解码缓存不会被相邻项覆盖
                            key(entry.pending.relPath) {
                                if (entry.isImage) {
                                    PendingImageThumb(
                                        relPath = entry.pending.relPath,
                                        root = imageRoot,
                                        onClick = { viewer = ViewerTarget(listOf(entry.pending.relPath), 0) },
                                        onRemove = { viewModel.detachImage(entry.index) }
                                    )
                                } else {
                                    PendingFileChip(
                                        name = entry.pending.name,
                                        onRemove = { viewModel.detachFile(entry.index) }
                                    )
                                }
                            }
                        }
                    }
                }

                // 清单条：模型通过 todo_write 写入清单后显示一行进度，点击可查看全表（只读）。
                // 自带圆角底与内边距，是「悬挂在输入框上方」的独立条，不属于输入容器。
                // 叉号是**删除**（连同落盘一起清空）；只改界面状态的话，重启后清单会重新出现。
                if (todosNow.isNotEmpty()) {
                    val doneCount = todosNow.count { it.status == TodoStore.COMPLETED }
                    val currentTodo = todosNow.firstOrNull { it.status == TodoStore.IN_PROGRESS }
                        ?: todosNow.lastOrNull { it.status == TodoStore.PENDING }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
                            .height(40.dp)
                            .clickable { todoDialogVisible = true }
                            .padding(start = 12.dp, end = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = doneCount.toString() + "/" + todosNow.size + " 完成 · 当前: " +
                                (currentTodo?.content ?: "全部完成"),
                            modifier = Modifier.weight(1f),
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = if (doneCount == todosNow.size) UiColors.success else UiColors.warning
                        )
                        Text(
                            text = "›",
                            modifier = Modifier.padding(start = 6.dp),
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f)
                        )
                        // 内层可点击优先消费本次点击，整行的「打开全表」不会被误触发
                        Text(
                            text = "×",
                            modifier = Modifier
                                .clickable { viewModel.dismissTodos() }
                                .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
                            fontSize = 15.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f)
                        )
                    }
                }
            }

            // 朗读条：与其它提示条同级、排在最后，与输入容器之间的 8dp 由本列的下内距给出
            if (showSpeakBar) {
                SpeakBar(
                    status = ttsStatus,
                    onTogglePause = { TtsRuntime.togglePause(context) },
                    onStop = { TtsRuntime.stop() },
                    onDismissNotice = { TtsRuntime.clearNotice() }
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .onGloballyPositioned { inputBarHeightPx = it.size.height }
        ) {
                    val mainBinding = object : ComposerBinding {
                        override val value = viewModel.inputText
                        override val turnPhase = viewModel.turnPhase
                        override val hasAttachment =
                            viewModel.attachments.isNotEmpty() || viewModel.pendingImages.isNotEmpty()
                        override val planMode = viewModel.planMode
                        override val activeGoal = viewModel.goal?.phase == GoalPhase.ACTIVE
                        override val busyMode = viewModel.busyMode
                        override val permissionLabel = viewModel.permissionLevel.displayName()
                        override val permissionLevel = viewModel.permissionLevel
                        override val skills = viewModel.skillNames
                        override val queue = viewModel.pendingQueue.toList()
                        override val status = composerStatus
                        override val stats = composerStats
                        override val usage = contextUsage
                        override val modelLabel = modelDisplayName(viewModel.model)
                        override val effortLabel = effortDisplayName(
                            if (viewModel.thinkingEnabled) viewModel.thinkingEffort else SessionPreference.EFFORT_OFF
                        )
                        override val quick = quickSheet
                        override val inputEnabled = true
                        override val modelEnabled = true
                        override val permissionEnabled = true
                        override val allowedCommands: Set<ComposerCommand>? = null
                        override val placeholderOverride: String? = null
                        override val sendBlocked = pendingAsk != null

                        override fun onValueChange(value: TextFieldValue) = viewModel.updateInput(value)
                        override fun onEditQueued(message: QueuedMessage) = viewModel.takeBackQueued(message.id)
                        override fun onDeleteQueued(message: QueuedMessage) = viewModel.deleteQueued(message.id)
                        override fun onSendQueued(message: QueuedMessage) =
                            viewModel.sendQueuedNow(message.id, scope)

                        override fun onPlus() = Unit
                        override fun onMention() = onPickFile()
                        override fun onSend() {
                            wasAtBottom = true
                            val text = viewModel.inputText.text
                            if (text.isNotBlank() || viewModel.attachments.isNotEmpty() ||
                                viewModel.pendingImages.isNotEmpty()
                            ) {
                                viewModel.sendWhileBusy(text, scope)
                                viewModel.updateInput(TextFieldValue(""))
                            } else if (viewModel.pendingQueue.isNotEmpty()) {
                                viewModel.sendQueuedNow(viewModel.pendingQueue.first().id, scope)
                            }
                        }

                        override fun onSteerAll() = viewModel.steerAllQueued(scope)
                        override fun onStop() = viewModel.stop()
                        override fun onPermissionPick(level: PermissionLevel) = viewModel.setPermission(level)
                        override fun onComposerCommand(command: ComposerCommand) {
                            when (command) {
                                ComposerCommand.ADD_FILE -> onPickFile()
                                ComposerCommand.ADD_GOAL -> viewModel.updateInput(
                                    TextFieldValue("/goal ", TextRange("/goal ".length))
                                )
                                ComposerCommand.ADD_PLAN -> viewModel.togglePlanMode()
                                ComposerCommand.COMPACT -> viewModel.summarizeNow()
                                ComposerCommand.DOWNLOAD_LOGS -> {
                                    val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
                                    onLogLaunch("mingent-logs-" + stamp + ".zip")
                                }
                                ComposerCommand.CONTEXT -> openContextHub(true)
                                ComposerCommand.CONSOLE -> ui.page.value = AppPage.CONSOLE
                            }
                        }

                        override fun onSkillPick(name: String) {
                            viewModel.updateInput(TextFieldValue("/" + name))
                        }

                        override fun onOpenContextPage() = openContextHub(true)
                    }
                    BoundComposer(
                        binding = mainBinding,
                        modifier = Modifier,
                        ask = pendingAsk,
                        onAskAnswer = { selected, custom ->
                            QuestionCenter.activeFor(viewModel.currentSessionId)?.let { active ->
                                QuestionCenter.answer(active.sessionId, selected, custom)
                            }
                        },
                        onAskClose = {
                            QuestionCenter.activeFor(viewModel.currentSessionId)?.let { active ->
                                QuestionCenter.cancel(active.sessionId, "用户关闭提问面板")
                            }
                        },
                        onAskGoto = { index ->
                            QuestionCenter.activeFor(viewModel.currentSessionId)?.let { active ->
                                QuestionCenter.goto(active.sessionId, index)
                            }
                        },
                        panelHost = composerPanel
                    )
        }
    }
}
