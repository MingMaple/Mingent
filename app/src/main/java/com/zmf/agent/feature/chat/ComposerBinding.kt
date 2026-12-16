package com.zmf.agent.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.TextFieldValue
import com.zmf.agent.core.model.PermissionLevel
import com.zmf.agent.core.model.BusySendMode
import com.zmf.agent.core.model.SessionPreference
import com.zmf.agent.feature.chat.ComposerCommand
import com.zmf.agent.infra.llm.ProviderCatalog

/**
 * 输入区绑定：主会话与子智能体页面共用同一个 [ChatComposer]，差异放在数据与动作的实现里。
 *
 * 只声明 ChatComposer 需要的展示数据与用户动作，不持有存储；主会话实现读 ChatViewModel，
 * 子智能体实现读成员自己的草稿与附件槽，并把模型、思考强度与上下文动作接到主会话底层设置。
 */
internal interface ComposerBinding {
    val value: TextFieldValue
    val turnPhase: TurnPhase
    val hasAttachment: Boolean
    val planMode: Boolean
    val activeGoal: Boolean
    val busyMode: BusySendMode
    val permissionLabel: String
    val permissionLevel: PermissionLevel
    val skills: List<String>
    val queue: List<QueuedMessage>
    val status: ComposerStatus
    val stats: ComposerStatsInfo
    val usage: ContextUsageInfo
    val modelLabel: String
    val effortLabel: String
    val quick: QuickSheetState
    val inputEnabled: Boolean
    val modelEnabled: Boolean
    val permissionEnabled: Boolean
    val allowedCommands: Set<ComposerCommand>?
    val placeholderOverride: String?
    val sendBlocked: Boolean

    fun onValueChange(value: TextFieldValue)
    fun onEditQueued(message: QueuedMessage)
    fun onDeleteQueued(message: QueuedMessage)
    fun onSendQueued(message: QueuedMessage)
    fun onPlus()
    fun onMention()
    fun onSend()
    fun onSteerAll()
    fun onStop()
    fun onPermissionPick(level: PermissionLevel)
    fun onComposerCommand(command: ComposerCommand)
    fun onSkillPick(name: String)
    fun onOpenContextPage()
}

/** 共用输入区装配：把绑定上的数据与动作传给 [ChatComposer]，两个页面不各写一套参数表。 */
@Composable
internal fun BoundComposer(
    binding: ComposerBinding,
    modifier: Modifier = Modifier,
    ask: QuestionCenter.ActiveAsk? = null,
    onAskAnswer: (List<String>, String?) -> Unit = { _, _ -> },
    onAskClose: () -> Unit = {},
    onAskGoto: (Int) -> Unit = {},
    panelHost: ComposerPanelHost = remember { ComposerPanelHost() }
) {
    ChatComposer(
        value = binding.value,
        onValueChange = binding::onValueChange,
        turnPhase = binding.turnPhase,
        hasAttachment = binding.hasAttachment,
        planMode = binding.planMode,
        activeGoal = binding.activeGoal,
        busyMode = binding.busyMode,
        permissionLabel = binding.permissionLabel,
        permissionLevel = binding.permissionLevel,
        skills = binding.skills,
        queue = binding.queue,
        onEditQueued = binding::onEditQueued,
        onDeleteQueued = binding::onDeleteQueued,
        onSendQueued = binding::onSendQueued,
        onPlus = binding::onPlus,
        onMention = binding::onMention,
        onSend = binding::onSend,
        onSteerAll = binding::onSteerAll,
        onStop = binding::onStop,
        onPermissionPick = binding::onPermissionPick,
        onComposerCommand = binding::onComposerCommand,
        onSkillPick = binding::onSkillPick,
        status = binding.status,
        stats = binding.stats,
        usage = binding.usage,
        onOpenContextPage = binding::onOpenContextPage,
        modelLabel = binding.modelLabel,
        effortLabel = binding.effortLabel,
        quick = binding.quick,
        ask = ask,
        onAskAnswer = onAskAnswer,
        onAskClose = onAskClose,
        onAskGoto = onAskGoto,
        sendBlocked = binding.sendBlocked,
        modifier = modifier,
        panelHost = panelHost,
        inputEnabled = binding.inputEnabled,
        modelEnabled = binding.modelEnabled,
        permissionEnabled = binding.permissionEnabled,
        allowedCommands = binding.allowedCommands,
        placeholderOverride = binding.placeholderOverride
    )
}

/**
 * 模型 / 推理等级二级窗的数据：主会话与子智能体页共用同一组回调，修改落到同一份底层设置。
 */
@Composable
internal fun rememberComposerQuickSheet(viewModel: ChatViewModel): QuickSheetState {
    val providers = viewModel.providers
    val quickProviders = remember(providers) {
        providers.filter { it.enabled }.map { QuickProvider(it.id, it.name, it.models) }
    }
    val hasThinkingLevels = remember(
        providers,
        viewModel.currentProviderId,
        viewModel.model
    ) {
        val provider = providers.firstOrNull { it.id == viewModel.currentProviderId }
        provider != null &&
            ProviderCatalog.thinkingLevelsOf(provider, viewModel.model).isNotEmpty()
    }
    return remember(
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
                if (providerId.isNotBlank() && providerId != viewModel.currentProviderId) {
                    viewModel.selectProvider(providerId)
                }
                viewModel.applyModel(modelId)
            },
            onPickEffort = { key ->
                if (key == SessionPreference.EFFORT_OFF) {
                    if (viewModel.thinkingEnabled) viewModel.toggleThinking()
                } else {
                    if (!viewModel.thinkingEnabled) viewModel.toggleThinking()
                    viewModel.chooseThinkingEffort(key)
                }
            }
        )
    }
}
