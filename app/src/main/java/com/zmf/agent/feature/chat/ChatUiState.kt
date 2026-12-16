package com.zmf.agent.feature.chat

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.zmf.agent.capability.prompt.PromptStore
import com.zmf.agent.infra.api.BalanceResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 「本轮用量」伴随面板的入参：[anchor] 为用量按钮在窗口中的位置，[usage] 为本轮的用量记录。
 *
 * 两者必须一并传入：面板数字与「贴附哪一枚按钮」源自同一次点击，分开存储会错位。
 */
internal data class TurnUsageTarget(val usage: TurnUsageInfo, val anchor: Offset)

/**
 * 长按已发送图片时的小窗：仅两项功能：保存当前图片、回到这条提问。
 * 携带 relPath 是因为「长按哪张就保存哪张」，不可用整条消息的图片列表替代。
 */
internal data class ImageMenuTarget(
    val relPath: String,
    /** 这条用户消息在整个列表里的下标，回滚按它定位。 */
    val userIndex: Int,
    val anchor: Offset
)

/**
 * 图片详情的入参：这条消息的全部图片（缩略图顺序 = 选择/发送顺序）与被点开图片的下标。
 *
 * 一并传入而不是仅传一张：详情中需支持左右切换查看，仅给一张则无法切换。
 */
internal data class ViewerTarget(
    val paths: List<String>,
    val startIndex: Int,
    /** 被点开缩略图在根坐标系中的矩形；用于「缩略图 → 全屏」的起止动画，未知时为 null。 */
    val origin: Rect? = null,
    /**
     * [paths] 相对哪个根解析；null = 会话所在工作区。
     *
     * 分享面板里的图片还在中转目录，尚未落进工作区，因此必须显式给出中转批次的绝对路径；
     * 会话里的图片与待发图片都相对工作区，保持 null。
     */
    val rootPath: String? = null
)

/** 选择文本页要展示的内容。 */
internal data class SelectionTarget(
    val text: String,
    val reasoning: String
)

/**
 * 独立全屏页面：抽屉直接进的一级页（设置），以及设置首页下的各功能页。
 * 会话列表页已删除：搜索与归档筛选都在抽屉内完成。
 */
internal enum class AppPage {
    SETTINGS, SETTINGS_DATA,
    MODEL, PERMISSION, PACKAGE, LOGS, SCHEDULE, SUBAGENT, ARCHIVE, TRASH,
    // 设置首页（SETTINGS）→ 通用设置（GENERAL）/ 模型（MODEL）/ 长期记忆（MEMORY）/
    // 上下文洞察（CONTEXT_HUB）/ 上下文配置（CONTEXT_CONFIG）/ 包管理（PACKAGE）/ 数据（SETTINGS_DATA）；
    // 轨迹为由主页左滑进入的全屏页，不属于设置层。
    // 统计、提示词、思考三页已并入「上下文洞察」与「模型」：同一功能在两处入口易引起对真实来源的疑问。
    GENERAL, MEMORY, CONTEXT_HUB, CONTEXT_CONFIG, TRACE,
    // 语音朗读：设置首页 → 语音朗读。引擎、音色、语速与自动朗读均在这一页，返回回设置首页。
    TTS,
    // 关于为只读页（版本 / 开源地址 / 第三方组件），从设置首页最底部的卡片进入
    ABOUT,
    // 计划页由主页右上角按钮进入的独立页（不挂在设置层下），返回即回主页。
    // 目标没有预览页：/goal 走命令解析，状态仅显示为输入框右侧的只读图标
    PLAN,
    // 内置浏览器：回复中的链接点击后进入此页。返回（侧滑/返回键）仅回主页，**页面不关闭**：
    // 顶栏会多出一枚网页图标，点击可返回继续使用（页面实例保留在 BrowserHolder 中，登录态不丢失）。
    BROWSER,
    // 控制台：加号面板「控制台」入口的中转页，提供工作区文件 / 浏览器 / 新建终端三个键。
    // 点任一键即进入目标页，本页被替换销毁，返回不回到它。
    CONSOLE,
    // 产物预览：回复里的文件卡片、正文里的产物路径、顶栏的产物图标都进这一页。
    // 与计划、浏览同层次：整屏滑入、返回即回主页，页面内不响应抽屉手势。
    // 标签条含「管理」标签页（工作区逐级目录导航），由控制台或标签区加号打开。
    PREVIEW
}

/**
 * 聊天页的全部界面状态（瞬时态，不落盘）。
 *
 * 存在的理由：原 [ChatScreen] 是 1,800 行的单一函数，二十多个浮层各自 `remember` 于所在层级，
 * 抽成独立 composable 需将这几十个状态逐一从参数表传递。改为集中持有后，子组合仅需
 * 以 `var page by ui.page` 取一个委托，读写直接落到同一份状态上——拆分因此仅为迁移，不改变行为。
 *
 * 字段名与原局部变量**逐字一致**，这是有意为之：迁移过程中正文无需改动。
 * 需要按 key 复位的状态（`pendingSession` / `planIdsKnown` 等）不放在这里，它们跟着各自的
 * `remember(key)` 留在组合里。
 */
internal class ChatUiState(context: Context, private val sessionIdOf: () -> String) {
    /**
     * 「当前停在哪一页」按会话各一份（用户 2026-11-16，PLAN §2 第 4、5 条）。
     *
     * [page] 仍是 MutableState，但读写落在**当前显示会话**那一格上，因此各处
     * `var page by ui.page` 无需改动；切会话时界面读到的就是另一条会话的页。
     * 设置类页面同样按会话记，但它们不持久（见 `UiStateStore` 的白名单），重新进 App 一律回主页。
     */
    private val pages = mutableStateMapOf<String, AppPage>()

    val page: MutableState<AppPage?> = object : MutableState<AppPage?> {
        override var value: AppPage?
            get() = pages[sessionIdOf()]
            set(v) {
                val id = sessionIdOf()
                if (v == null) pages.remove(id) else pages[id] = v
            }

        override fun component1(): AppPage? = value

        override fun component2(): (AppPage?) -> Unit = { value = it }
    }

    /** 某条会话停在哪一页；页面持久化与可见性判定都读它。 */
    fun pageOf(sessionId: String): AppPage? = pages[sessionId]

    /** 直接写入某条会话的页；null 表示回主页。持久化恢复走这里。 */
    fun setPage(sessionId: String, page: AppPage?) {
        if (page == null) pages.remove(sessionId) else pages[sessionId] = page
    }

    /** 删除会话时丢弃它的页面记录，避免 id 复用时开到别人的页。 */
    fun forgetSession(sessionId: String) {
        pages.remove(sessionId)
    }

    /** 回收站页返回时自增：数据页始终挂在该层之下，不更换 key 则该行统计不会刷新。 */
    val trashRefreshKey: MutableState<Int> = mutableStateOf(0)

    val drawerOpen: MutableState<Boolean> = mutableStateOf(false)

    /** 上下文洞察页的来源：自主页输入框进入则返回主页，自设置首页进入则返回设置。 */
    val contextHubFromHome: MutableState<Boolean> = mutableStateOf(false)

    /** 抽屉里的「＋ 新建工作区」：抽屉没有输入框，弹一个极简输入框。 */
    val showCreateWorkspace: MutableState<Boolean> = mutableStateOf(false)

    /** 会话「⋯」→「更改工作区」：目标会话 id；null 表示弹窗关闭。 */
    val movingSessionId: MutableState<String?> = mutableStateOf(null)

    /** 工作区菜单 →「更改储存路径」：目标工作区 id；null 表示选择流程关闭。 */
    val storageWorkspaceId: MutableState<String?> = mutableStateOf(null)

    /** 归档命中特例时的待确认会话 id；null 表示没有待确认的归档。 */
    val pendingArchiveId: MutableState<String?> = mutableStateOf(null)

    /** 包管理与会话列表两页的内容区为 HorizontalPager，仅停在第一页时抽屉方可拦截向右的位移。 */
    val pagerAtFirstPage: MutableState<Boolean> = mutableStateOf(true)

    val extraPrompt: MutableState<String> = mutableStateOf(PromptStore.loadExtra(context))
    val overridePrompt: MutableState<String> =
        mutableStateOf(PromptStore.loadOverride(context).orEmpty())

    /** 输入栏实测高度：附件面板需浮于其上，固定 dp 会与字号档位不一致。 */
    val inputBarHeightPx: MutableState<Int> = mutableStateOf(0)
    val topBarHeightPx: MutableState<Int> = mutableStateOf(0)

    /** 图片详情：这条消息的全部图片 + 起点下标。 */
    val viewer: MutableState<ViewerTarget?> = mutableStateOf(null)

    /**
     * 浏览页的来路：从预览页里的链接进入时记住预览页。
     *
     * 浏览页返回（含系统返回退到历史尽头）应回到离开的那一页，而不是直接回主页；
     * 从主页打开的网页没有来路，仍回主页。
     */
    val browserReturnPage: MutableState<AppPage?> = mutableStateOf(null)

    /** 离开浏览页的落点：来路仍有效则回去，否则回主页；读一次即清空。 */
    fun browserExitTarget(): AppPage? {
        val back = browserReturnPage.value
        browserReturnPage.value = null
        // 预览标签已全部关闭时没有可回去的页面，按主页处理
        return if (back == AppPage.PREVIEW && PreviewTabs.count > 0) back else null
    }

    /**
     * 图片查看器的入场／退场进度（0–1），由查看器自己写入。
     *
     * 聊天列不在查看器的组合内，却需要在同一节奏上虚化背景；把动画值集中到这里，
     * 两边读的是同一条曲线，不会出现「图片在动、背景已经到位」的脱节。
     */
    val viewerProgress: MutableFloatState = mutableFloatStateOf(0f)

    val subAgentPanelOpen: MutableState<Boolean> = mutableStateOf(false)
    val subAgentDetailId: MutableState<String?> = mutableStateOf(null)
    /** 子智能体页内的轨迹层是否打开；返回键与返回箭头按「轨迹 → 子智能体页 → 来路」处理。 */
    val subAgentTraceOpen: MutableState<Boolean> = mutableStateOf(false)
    /** 子智能体页的来路是否为上下文洞察页。 */
    val subAgentReturnToInsight: MutableState<Boolean> = mutableStateOf(false)
    /** 上下文洞察页当前查看的子智能体 id；null 表示查看主会话当前上下文。 */
    val insightSubAgentId: MutableState<String?> = mutableStateOf(null)

    // 数据备份：导出选项 / 导入确认 / 导入报告
    val showExportDialog: MutableState<Boolean> = mutableStateOf(false)
    val includeTerminal: MutableState<Boolean> = mutableStateOf(false)
    val includeLogs: MutableState<Boolean> = mutableStateOf(false)
    val includeMemory: MutableState<Boolean> = mutableStateOf(false)

    /** Ubuntu 环境段的真实体积（字节）：0 表示尚未测量。 */
    val terminalBytes: MutableState<Long> = mutableStateOf(0L)
    val importUri: MutableState<Uri?> = mutableStateOf(null)

    /** 「清理未引用附件」的结果：只在这一层显示，页面关掉就没了。 */
    val orphanStatus: MutableState<String?> = mutableStateOf(null)

    /** 余额为「查询后才有」的临时结果，不落盘：仅在模型页显示。 */
    val balance: MutableState<BalanceResult?> = mutableStateOf(null)
    val balanceBusy: MutableState<Boolean> = mutableStateOf(false)

    /** 分叉会话的「短暂空白后重新加载」：分叉完成后屏幕内容闪烁一次。 */
    val forkReloading: MutableState<Boolean> = mutableStateOf(false)

    /** 「本轮用量」伴随面板。 */
    val turnUsage: MutableState<TurnUsageTarget?> = mutableStateOf(null)
    val selectionTarget: MutableState<SelectionTarget?> = mutableStateOf(null)
    val selectionVisible: MutableState<Boolean> = mutableStateOf(false)

    /** 图片长按小窗：内容与可见性分开存储，收起后的 140ms 内内容仍需保留以播放淡出。 */
    val imageMenuTarget: MutableState<ImageMenuTarget?> = mutableStateOf(null)
    val imageMenuVisible: MutableState<Boolean> = mutableStateOf(false)
    val rollbackUserIndex: MutableState<Int?> = mutableStateOf(null)

    /** 清单条点开后的全表弹窗（只读）。 */
    val todoDialogVisible: MutableState<Boolean> = mutableStateOf(false)

    /** 列表当前是否贴底：仅在此处记录，键盘弹起时再查询已过晚。 */
    val wasAtBottom: MutableState<Boolean> = mutableStateOf(true)

    /**
     * 贴底手势锁：用户往回翻过历史就不再自动吸底，直到他自己滑回末尾。
     *
     * 必须放在这里（共享状态）而不是消息列表的本地 remember：玻璃带的带内模糊副本会把
     * 消息列表整份再组合一次，两份实例各自 remember 的锁会互不相认——副本那份看到的
     * 始终是「未锁」，于是用户上翻时它的吸底协程把列表拽回底部，手势与吸底来回对抗，
     * 表现为「列表根本滑不动」（2026-12-10 真机：手势偏移 2105→1529→2105）。
     * 列表状态本体（LazyListState）本来就是共享单例，锁跟着它走才能保证判定只有一份。
     */
    val bottomLocked: MutableState<Boolean> = mutableStateOf(false)

    /**
     * 系统分享的待发内容；null 表示还没导入完成（此时由 [sharePreparing] 标记「正在导入」）。
     *
     * 与 [shareVisible] 分开存储：面板退场期间内容仍需保留，退场结束才清空。
     * 退场后的处理分两种：已发出的整批删除（附件已复制进目标工作区）；
     * 未发出的把附件移交到输入区待发项，再删除中转批次。
     */
    val shareDraft: MutableState<ShareDraft?> = mutableStateOf(null)
    val shareVisible: MutableState<Boolean> = mutableStateOf(false)

    /**
     * 本次分享是否已经由发送链路受理（含进队列的情况）。
     *
     * 面板退场后据此决定中转批次的去向：已受理则直接删除，未受理才移交到输入区待发项。
     * 每次受理新的分享与每次面板退场处理完毕后都复位。
     */
    val shareSent: MutableState<Boolean> = mutableStateOf(false)

    /**
     * 分享内容正在导入（解析图片、写中转文件）：此时分享输入框已经占位，但发送键不可用。
     *
     * 先切会话再导入的原因见 `ChatEffects` 的分享段：落盘要解码压缩多张图，不能让它挡住会话切换。
     */
    val sharePreparing: MutableState<Boolean> = mutableStateOf(false)

    /** 输入框弹出面板的开关入口。面板状态仍归 Composer，父层仅借此铺设遮罩。 */
    val composerPanel = ComposerPanelHost()

    /** 进上下文洞察页；[fromHome] 决定返回落到哪一层（主页 / 设置首页）。 */
    fun openContextHub(fromHome: Boolean) {
        contextHubFromHome.value = fromHome
        drawerOpen.value = false
        insightSubAgentId.value = null
        page.value = AppPage.CONTEXT_HUB
    }

    /**
     * 所有「分叉」入口均走此路径：遮罩覆盖 → 实际切换会话 → 淡出，露出重新加载后的内容。
     */
    fun forkWithReload(scope: CoroutineScope, action: () -> Unit) {
        scope.launch {
            forkReloading.value = true
            // 等待遮罩完全覆盖后再替换数据，避免显示中间状态
            delay(80)
            action()
            delay(110)
            forkReloading.value = false
        }
    }
}
