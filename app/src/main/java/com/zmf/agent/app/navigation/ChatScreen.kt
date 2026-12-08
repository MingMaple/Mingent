package com.zmf.agent.app.navigation

import android.app.Activity
import android.content.Intent
import android.provider.DocumentsContract
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.zmf.agent.capability.subagent.SubAgentRegistry
import com.zmf.agent.core.model.SharePayload
import com.zmf.agent.core.model.TextMode
import com.zmf.agent.infra.backup.BackupOptions
import com.zmf.agent.core.prefs.ThemeMode
import com.zmf.agent.core.prefs.FontSizeStore
import kotlinx.coroutines.launch
import com.zmf.agent.feature.chat.ChatAppEffects
import com.zmf.agent.feature.chat.ChatBackHandlers
import com.zmf.agent.feature.chat.buildChatItems
import com.zmf.agent.feature.chat.pickerInitialDir
import com.zmf.agent.feature.chat.rememberPickerDir
import com.zmf.agent.feature.chat.AppPage
import com.zmf.agent.feature.chat.ChatUiState
import com.zmf.agent.feature.chat.ChatViewModel


/**
 * 主页：消息流 + 底部输入区，以及抽屉与各二级全屏页的唯一宿主。
 *
 * 页面状态全在内部：会话与模型状态来自自建的 [ChatViewModel]，页面层级由 [AppPage] 表达，
 * 二次确认、查看器、长按小窗等瞬时状态使用局部 remember。
 * 父层传入主题、字号、启动会话 id 与一次性分享载荷。
 *
 * @param themeMode 当前主题模式，由外部持有并持久化
 * @param onThemeModeChange 主题模式变更回调
 * @param baseFontSp 全局基准字号（sp，仅放大文字，不改变 dp），由 MainActivity 持有并持久化
 * @param onBaseFontSpChange 基准字号变更回调
 * @param initialSessionId 从通知进入时需要切换到的会话 id，消费一次后清空
 * @param initialShare 从系统分享进入时的待发内容，受理一次后清空
 * @param onShareConsumed 分享内容已被受理时回调，外部据此置空载荷
 *
 * 分享进来时本页进入**分享模式**：底部输入区临时换成分享面板（附件行浮在其上），
 * 发送或取消后分享面板整体下滑出屏，常规输入区随即露出。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ChatScreen(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    onThemeModeChange: (ThemeMode) -> Unit = {},
    baseFontSp: Int = FontSizeStore.DEFAULT_SP,
    onBaseFontSpChange: (Int) -> Unit = {},
    textMode: TextMode = TextMode.TXT,
    onTextModeChange: (TextMode) -> Unit = {},
    initialSessionId: String? = null,
    initialShare: SharePayload? = null,
    onShareConsumed: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // 所有瞬时界面状态集中于此：子组合通过 `var x by ui.x` 获取同一份状态。
    // 先建 ViewModel：界面状态里的「页面」按会话各一份，需要读当前会话 id
    val viewModel = remember { ChatViewModel(context) }
    val ui = remember { ChatUiState(context, sessionIdOf = { viewModel.currentSessionId }) }
    val listState = rememberLazyListState()
    val focusManager = LocalFocusManager.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val keyboard = LocalSoftwareKeyboardController.current

    // 子任务面板：Registry 为内存 object（子智能体在 IO 协程中写入）。
    // 此处采用订阅版本号的方式：没有子智能体运行时，该 Flow 不会发送任何事件，主线程不会被唤醒；
    // 相比 300ms 轮询，空闲时不会周期性分配快照。
    val versionTick by SubAgentRegistry.version.collectAsState()
    // 仅在版本实际变化时重新获取快照（首帧同样经过该 remember，相当于打开页面时先获取一次）。
    // P25：面板只显示当前会话发起的子智能体；切换会话同样重取快照。
    val subAgentEntries = remember(versionTick, viewModel.currentSessionId) {
        SubAgentRegistry.snapshot(viewModel.currentSessionId)
    }

    // 两条选择文件入口：OpenDocument 为系统文稿页，GetContent 进入设备自带的文件管理器
    // （部分机型的文稿页侧边栏没有「文件管理」入口，因此保留第二个入口作为兜底）。
    // 文稿页路径不使用契约类：ActivityResultContracts.OpenDocument 会自行构造 Intent，
    // 无法传入 EXTRA_INITIAL_URI，而「上次停留的目录」只能通过自行发送 Intent 指定。
    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
        if (uri != null) {
            // 这是系统唯一允许获取持久读权限的时机：之后重试导入或工作区文件被清除后再次读取，仍可读取
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            rememberPickerDir(context, uri, viewModel.currentSessionId)
            viewModel.attachFile(uri, scope)
        }
    }

    // 导出：由用户在系统中选择保存位置，不申请任何存储权限
    var includeTerminal by ui.includeTerminal
    var includeLogs by ui.includeLogs
    var includeMemory by ui.includeMemory
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) {
            viewModel.exportData(
                uri = uri,
                options = BackupOptions(
                    includeTerminal = includeTerminal,
                    includeLogs = includeLogs,
                    includeMemory = includeMemory
                ),
                scope = scope
            )
        }
    }

    // 下载日志：同样使用 SAF，由用户选择位置；文件名包含时间戳，多次下载不会相互覆盖
    val logLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) viewModel.downloadLogs(uri)
    }

    // 导入：先只读清单，在确认框中确认后再执行覆盖
    var importUri by ui.importUri
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            importUri = uri
            viewModel.loadBackupManifest(uri, scope)
        }
    }

    // 消息条数：本页从 messages 中唯一需要订阅的状态。
    //
    // SnapshotStateList 的 size 与 get() 记在同一份状态记录上：流式期间每次替换末条消息，
    // 所有读过这张表的组合都会失效。此前这里直接读 lastOrNull()，又把这条消息实例当作
    // statusSteps 的失效键，等于把「一条消息在变」放大成「整个 ChatScreen 每帧重组」。
    // 收口成 derivedStateOf 后，依赖仍随每次写入失效，但重算只是一次 O(1) 的 size；
    // 值不变就不通知下游，于是 ChatScreen 只在条数真的增减时重组。
    val messageCount by remember(viewModel) {
        derivedStateOf { viewModel.messages.size }
    }
    // 一个回合指一次提问到下一条提问之间的区间，含中间的工具结果消息。
    // ChatItem 只持有下标（UserItem 另持消息引用，不复制正文），条目结构因此只随「消息条数」变化：
    // 流式逐 token 改写末条内容时无需重建列表，正文由各行按索引读取最新消息自行刷新。
    // 原先以末条消息实例为键，流式每个 token 都会重扫全量消息并重建整个列表。
    val items = remember(viewModel.currentSessionId, messageCount, viewModel.showEarlierRow) {
        buildChatItems(viewModel.messages, viewModel.showEarlierRow)
    }

    // 状态行的轮数与步数在 ViewModel 中为计算属性：轮数需遍历全部消息，步数需遍历会话表。
    // 轮数只看每条消息的 role / programmatic / origin，三者都不会在流式途中改写，按条数缓存即可。
    val statusRounds = remember(viewModel.currentSessionId, messageCount) {
        viewModel.statusRounds
    }
    // 步数 = 会话累计 + 本次回复已跑步数，只随三件事变化：
    //   · 本次回复步数（stats.steps）：noteRound 每轮递增、beginTurn 归零；
    //   · 会话累计（commitSteps）：收尾是「累计 +Δ、本次清零」，两段之和恰好不变，
    //     所以它不需要自己的失效键——改前拿末条消息实例兜底，实际靠的也是
    //     writeTurnUsage 替换末条元素顺带触发的那一次重算，与步数本身无关；
    //   · 切换会话：由 currentSessionId 覆盖。
    // 条数仍保留为键：追加消息时重读一次可忽略，也让「回合结构变了」始终有一次兜底。
    val statusSteps = remember(
        viewModel.currentSessionId,
        messageCount,
        viewModel.stats.steps
    ) {
        viewModel.statusSteps
    }

    // 图片路径均相对于工作区：气泡图片网格与输入框缩略图均从该根目录解码，
    // 规则与发送时一致，未分类会话使用默认工作区。按工作区与选中状态缓存，避免逐帧读取目录。
    val imageRoot = remember(viewModel.workspaceList, viewModel.currentWorkspaceId, viewModel.currentSessionId) {
        // 与发送时完全同一口径：取当前会话所属存储单元的根，分组变化不会让解码目录漂移
        viewModel.currentWorkspaceRoot()
    }

    // 输入法占位不在这里算：`WindowInsets.ime` 是快照状态，键盘动画期间逐帧变化，
    // 在组合期取它的高度（getBottom）会让本页组合随动画逐帧失效——那是弹收键盘掉帧的主因。
    // 占位改由 ChatMainContent 在测量阶段施加（Modifier.windowInsetsPadding，见 imeBottomPlacement），
    // 值仍逐帧更新，但只触发重排。此处只保留一个布尔：它只在键盘真正显隐时翻转，不会逐帧失效。
    val imeVisible = WindowInsets.isImeVisible

    /**
     * 选择文件与图片使用同一入口：返回页面时输入法状态需与进入前一致。
     * 进入前已收起时仅依赖系统无法保持：输入框始终持有焦点，回到前台后系统会重新弹出键盘，
     * 因此先清除焦点并收起键盘；进入前已展开时不做处理，返回后仍附着于输入框。
     */
    fun launchPicker(pick: () -> Unit) {
        if (!imeVisible) {
            focusManager.clearFocus(force = true)
            keyboard?.hide()
        }
        pick()
    }

    /**
     * 打开系统文稿页。
     *
     * 初始目录仅在「同一会话且距上次不超过 30 分钟」时指定；其余情况不传 EXTRA_INITIAL_URI（回到顶层），
     * 否则上次（甚至十天前、其他会话中）选择过的目录会持续将用户限制在深层目录。
     */
    fun openFilePicker() {
        launchPicker {
            // 微信等应用用的是 GET_CONTENT：系统文稿页在这一动作下会把「文件管理、录音机、媒体」
            // 等来源一并列进侧边栏；OPEN_DOCUMENT 的挑选模式只显示声明了可长期访问的源，
            // 这些系统来源会缺席。取到 URI 后立即复制，不依赖长期授权，因此改用 GET_CONTENT。
            val intent = Intent(Intent.ACTION_GET_CONTENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                // 只给 */* 时，仅声明了具体类型的来源会被筛掉；补一份常见大类。
                .putExtra(
                    Intent.EXTRA_MIME_TYPES,
                    arrayOf(
                        "image/*", "video/*", "audio/*", "text/*", "font/*",
                        "application/*", "application/pdf", "application/zip",
                        "application/octet-stream"
                    )
                )
                // 部分系统来源被标记为「高级设备」，默认不进入侧边栏。
                // 该键未公开为 DocumentsContract 常量，文稿页内部按此字符串读取。
                .putExtra("android.provider.extra.SHOW_ADVANCED", true)
            pickerInitialDir(context, viewModel.currentSessionId)?.let { dir ->
                intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, dir)
            }
            filePicker.launch(intent)
        }
    }

    // 选文件回调按「键盘是否可见」记忆：不记忆时每次重组都会产生一个新的 lambda 实例，
    // 强跳过（Kotlin 2.0 起默认）会因「参数引用不同」判定 ChatComposerArea 不可跳过——
    // 即便其余参数一个都没变。lambda 里唯一随组合变化的捕获值就是 imeVisible，
    // 其余（ViewModel、Context、选择器）在整个页面生命周期内不变，故以它为键即可；
    // imeVisible 只在键盘真正显隐时翻转，因此这里最多每次开合重建一次，而不是每帧一次。
    val onPickFile: () -> Unit = remember(imeVisible) { { openFilePicker() } }
    // 同一条规则：这两个回调只转发给系统选择器，捕获值（launcher）在页面生命周期内不变，
    // 记忆下来后 ChatShell 子树在一次无参数变化的重组中可以被整体跳过。
    val onLogLaunch: (String) -> Unit = remember(logLauncher) { { name -> logLauncher.launch(name) } }
    val onImportLaunch: () -> Unit = remember(importLauncher) {
        { importLauncher.launch(arrayOf("application/zip", "application/octet-stream")) }
    }

    // 全部副作用：通知进入会话、分享受理、前后台持久化、小窗桥接、抽屉收起键盘、计划跳转与链接路由
    ChatAppEffects(
        viewModel = viewModel,
        ui = ui,
        context = context,
        scope = scope,
        lifecycleOwner = lifecycleOwner,
        focusManager = focusManager,
        keyboard = keyboard,
        initialSessionId = initialSessionId,
        initialShare = initialShare,
        onShareConsumed = onShareConsumed,
        subAgentEntries = subAgentEntries
    )

    // 返回键：注册顺序即优先级
    ChatBackHandlers(viewModel = viewModel, ui = ui, context = context)

    // 骨架：抽屉、轨迹页、顶栏、消息流、输入区、页面层与浮层
    ChatShell(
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
        themeMode = themeMode,
        onThemeModeChange = onThemeModeChange,
        baseFontSp = baseFontSp,
        onBaseFontSpChange = onBaseFontSpChange,
        textMode = textMode,
        onTextModeChange = onTextModeChange,
        onPickFile = onPickFile,
        onLogLaunch = onLogLaunch,
        onImportLaunch = onImportLaunch
    )

    // 六个模态框：新建工作区 / 导出选项 / 导入确认 / 导入结果 / 清单全表 / 回滚确认
    ChatDialogs(
        viewModel = viewModel,
        ui = ui,
        scope = scope,
        onExportLaunch = { name -> exportLauncher.launch(name) }
    )
}
