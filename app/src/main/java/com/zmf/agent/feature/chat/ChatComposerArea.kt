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
import com.zmf.agent.core.model.SessionPreference
import com.zmf.agent.core.store.GoalPhase
import com.zmf.agent.core.store.TodoStore
import com.zmf.agent.capability.tools.displayName
import com.zmf.agent.capability.tts.TtsRuntime
import com.zmf.agent.feature.chat.ChatComposer
import com.zmf.agent.feature.chat.ComposerCommand
import com.zmf.agent.feature.chat.ComposerStatus
import com.zmf.agent.feature.chat.ContextUsageInfo
import com.zmf.agent.infra.llm.ProviderCatalog
import com.zmf.agent.uikit.theme.Palette
import com.zmf.agent.uikit.theme.UiColors
import com.zmf.agent.uikit.gesture.blockHorizontalAtEdge
import com.zmf.agent.uikit.common.NoticeCenter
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
 * 均在 Column 中按顺序堆叠，均不使用 `weight`，因此为普通组合而非作用域扩展。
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
    // 服务商列表只在设置页改动后换实例（ProviderStore 每次返回新的不可变列表），据此缓存。
    // 关掉的 provider 不进面板：它们的端点与密钥已被用户停用
    val quickProviders = remember(viewModel.providers) {
        viewModel.providers.filter { it.enabled }.map { QuickProvider(it.id, it.name, it.models) }
    }
    // 当前模型是否公布思考档位：一级窗据此决定是否显示「推理等级」行
    val hasThinkingLevels = remember(
        viewModel.providers,
        viewModel.currentProviderId,
        viewModel.model
    ) {
        val provider = viewModel.providers.firstOrNull { it.id == viewModel.currentProviderId }
        provider != null &&
            ProviderCatalog.thinkingLevelsOf(provider, viewModel.model).isNotEmpty()
    }
    // 二级窗就地展开：选择后即生效并收起，无需离开对话进入设置页
    val quickSheet = remember(
        quickProviders,
        hasThinkingLevels,
        viewModel.currentProviderId,
        viewModel.model,
        viewModel.thinkingEffort,
        viewModel.thinkingEnabled
    ) {
        QuickSheetState(
            providers = quickProviders,
            currentProviderId = viewModel.currentProviderId,
            currentModelId = viewModel.model,
            effort = viewModel.thinkingEffort,
            thinkingEnabled = viewModel.thinkingEnabled,
            hasThinkingLevels = hasThinkingLevels,
            onPickModel = { providerId, modelId ->
                // 先切换服务商再切换模型：切换服务商会将模型重置为其上次使用项，
                // 顺序相反时该步骤会被覆盖，用户点击后看似未生效
                if (providerId.isNotBlank() && providerId != viewModel.currentProviderId) {
                    viewModel.selectProvider(providerId)
                }
                viewModel.applyModel(modelId)
            },
            onPickEffort = { key ->
                if (key == SessionPreference.EFFORT_OFF) {
                    if (viewModel.thinkingEnabled) viewModel.toggleThinking()
                } else {
                    // 选择具体档位本身即意味着「启用思考」：自「关」直接点「最高」应为启用 + 最高，
                    // 而非保存档位但仍处于关闭
                    if (!viewModel.thinkingEnabled) viewModel.toggleThinking()
                    viewModel.chooseThinkingEffort(key)
                }
            }
        )
    }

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
                    // 未决提问期间：输入框照常可输入，但发送/插话键禁用（停止键仍可点，用来结束本轮）
                    val pendingAsk = QuestionCenter.activeFor(viewModel.currentSessionId)
                    ChatComposer(
                        value = viewModel.inputText,
                        onValueChange = { viewModel.updateInput(it) },
                        // 回合状态机：运行 / 中止中 / 空闲（停止后的收尾期间停在「中止中」）
                        turnPhase = viewModel.turnPhase,
                        // 仅挂载图片/文件、未输入文字也视为可发送：发送键此前仅按文本判断可发送
                        hasAttachment = viewModel.attachments.isNotEmpty() ||
                            viewModel.pendingImages.isNotEmpty(),
                        planMode = viewModel.planMode,
                        // 目标激活时输入框右侧才显示图标；流程结束（complete/pause）后 ViewModel 会将 goal 置为非 ACTIVE，图标自动消失
                        activeGoal = viewModel.goal?.phase == GoalPhase.ACTIVE,
                        skills = viewModel.skillNames,
                        // 技能不走命令枚举：面板将技能名传入，此处仅补充为 /名字 交由用户继续填写
                        onSkillPick = { name -> viewModel.updateInput(TextFieldValue("/" + name)) },
                        busyMode = viewModel.busyMode,
                        permissionLabel = viewModel.permissionLevel.displayName(),
                        permissionLevel = viewModel.permissionLevel,
                        queue = viewModel.pendingQueue.toList(),
                        // 「编辑」= 从队列取出并回填输入框：正文与附件一起回来，避免同一内容被发送两次
                        onEditQueued = { queued ->
                            viewModel.takeBackQueued(queued.id)
                        },
                        onDeleteQueued = { queued -> viewModel.deleteQueued(queued.id) },
                        onSendQueued = { queued -> viewModel.sendQueuedNow(queued.id, scope) },
                        // 长按发送键：把队列整体插话发送（DSH 的 Ctrl/Cmd+Enter）
                        onSteerAll = { viewModel.steerAllQueued(scope) },
                        onPlus = {},
                        // 本项目未提供「@」会话/文件的补全列表，「@」当前等同「选择文件」
                        onMention = { onPickFile() },
                        onSend = {
                            // 用户主动发送 = 需回到对话底部；否则在向上翻阅时发送消息后仍停留在原位置
                            wasAtBottom = true
                            val text = viewModel.inputText.text
                            if (text.isNotBlank() || viewModel.attachments.isNotEmpty() ||
                                viewModel.pendingImages.isNotEmpty()
                            ) {
                                // 空闲 = 直接发送；流式中按「繁忙时发送行为」排队或插话（与停止不同）
                                viewModel.sendWhileBusy(text, scope)
                                viewModel.updateInput(TextFieldValue(""))
                            } else if (viewModel.pendingQueue.isNotEmpty()) {
                                // 草稿为空而队列非空：发送键此时就是「发送排队消息」，
                                // 与输入框的占位提示一致（此前此处不执行任何操作，点击后没有反馈）
                                viewModel.sendQueuedNow(viewModel.pendingQueue.first().id, scope)
                            }
                        },
                        onStop = { viewModel.stop() },
                        // 面板入口交由 Composer：仅用于让父层铺设遮罩，不承担其他职责
                        panelHost = composerPanel,
                        // 未决提问：与「＋」等面板同一槽位、挂在输入条上方；提问期间输入条照常可用，
                        // 输入区自己的面板让位（关闭只由超时或面板内动作结算）
                        ask = pendingAsk,
                        sendBlocked = pendingAsk != null,
                        onAskAnswer = { selected, custom ->
                            // 按提问自带的会话回传：期间用户若切走会话，作答仍须落到发起该提问的会话上
                            QuestionCenter.activeFor(viewModel.currentSessionId)?.let { active ->
                                QuestionCenter.answer(active.sessionId, selected, custom)
                            }
                        },
                        // 叉号 = 放弃作答：按超时同一口径结算（工具收到 pending），面板随即消失
                        onAskClose = {
                            QuestionCenter.activeFor(viewModel.currentSessionId)?.let { active ->
                                QuestionCenter.cancel(active.sessionId, "用户关闭提问面板")
                            }
                        },
                        // 翻页器：只换展示位置，不作答；按题保存的草稿在面板内自行保留
                        onAskGoto = { index ->
                            QuestionCenter.activeFor(viewModel.currentSessionId)?.let { active ->
                                QuestionCenter.goto(active.sessionId, index)
                            }
                        },
                        onPermissionPick = { level -> viewModel.setPermission(level) },
                        onComposerCommand = { command ->
                            when (command) {
                                ComposerCommand.ADD_FILE -> onPickFile()
                                // 目标已无对应页面：向输入框补充 /goal 模板，由用户继续填写内容后发送，
                                // 实际解析交由数据层的斜杠命令（与面板「命令」组插入的模板同一来源，带尾随空格）
                                ComposerCommand.ADD_GOAL -> viewModel.updateInput(
                                    TextFieldValue("/goal ", TextRange("/goal ".length))
                                )
                                ComposerCommand.ADD_PLAN -> viewModel.togglePlanMode()
                                ComposerCommand.COMPACT -> viewModel.summarizeNow()
                                ComposerCommand.DOWNLOAD_LOGS -> {
                                    val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
                                    onLogLaunch("mingent-logs-" + stamp + ".zip")
                                }
                                // 上下文仅保留「洞察」一个入口：从加号面板进入的同样为主页，返回时回主页
                                ComposerCommand.CONTEXT -> openContextHub(true)
                                // 控制台：进中转页（工作区文件 / 浏览器 / 新建终端，进入目标页后销毁中转页）
                                ComposerCommand.CONSOLE -> ui.page.value = AppPage.CONSOLE
                            }
                        },
                        status = composerStatus,
                        stats = composerStats,
                        usage = contextUsage,
                        onOpenContextPage = { openContextHub(true) },
                        // 当前模型显示名：除内置 DeepSeek 的两个别名外（自定义 provider）显示 id 本身
                        modelLabel = modelDisplayName(viewModel.model),
                        // 强度显示与设置-模型页共用一份标签（首字母大写），接口取值仅在数据层出现
                        effortLabel = effortDisplayName(
                            if (viewModel.thinkingEnabled) viewModel.thinkingEffort else SessionPreference.EFFORT_OFF
                        ),
                        quick = quickSheet
                    )
        }
    }
}
