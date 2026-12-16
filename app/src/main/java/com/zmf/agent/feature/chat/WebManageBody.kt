package com.zmf.agent.feature.chat

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.zmf.agent.uikit.common.NoticeCenter
import com.zmf.agent.uikit.common.SaltConfirmDialog
import com.zmf.agent.uikit.common.SaltMenuPopover
import com.zmf.agent.uikit.common.SaltMenuRow
import com.zmf.agent.uikit.common.TopIconButton
import com.zmf.agent.uikit.common.noticeName
import com.zmf.agent.uikit.common.saltRowClickable
import com.zmf.agent.uikit.components.salt.SaltSwitch
import com.zmf.agent.uikit.icons.DshIcons
import com.zmf.agent.uikit.icons.ChevronDownIcon
import com.zmf.agent.uikit.theme.UiColors
import com.zmf.agent.core.store.DownloadRecord
import com.zmf.agent.core.store.DownloadStore
import com.zmf.agent.infra.download.DownloadHub
import com.zmf.agent.infra.download.DownloadPhase
import com.zmf.agent.infra.download.EngineState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** 新标签页的二级页面：浏览数据三类、书签与浏览器设置。 */
private enum class ManageSection { DOWNLOADS, HISTORY, DATA, BOOKMARKS, SETTINGS }

/** 待确认的不可逆动作（危险确认弹窗用统一一份状态）。 */
private data class PendingConfirm(
    val title: String,
    val message: String,
    val label: String,
    val action: () -> Unit
)

/**
 * web 新标签页（原「管理页」）的正文。
 *
 * 信息架构为两层：一级页放各分组的入口与真实计数（高频可见、低频清单不平铺），
 * 下载、浏览记录、站点数据、书签与浏览器设置各有二级页；无痕窗口在一级直接建标签。
 * 进入路径一级→二级 1 步，二级内不再有第三层（Cookie 站点展开是页内展开）。
 * 返回键先退二级页（选择态先退选择态），再走浏览页既有返回链。
 *
 * 设计依据：`_Temp/Mingent/Scratch/第四十一批/改造_文件/设计_定稿_文件页与新标签页.md`。
 */
@Composable
internal fun WebManageBody(
    onOpenIncognito: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var section by remember { mutableStateOf<ManageSection?>(null) }
    // 全局清单版本：删除、恢复、清除后自增，一级摘要与当前二级页都重读
    var epoch by remember { mutableIntStateOf(0) }
    val sessionId = BrowserState.ownerSessionId
    LaunchedEffect(Unit) { BrowserHolder.refreshProfileSupport() }

    val downloads = remember(epoch, sessionId) {
        adoptLegacyBrowserDownloads(context, sessionId)
        DownloadStore.entries(context).filter {
            it.scope == DownloadHub.SCOPE_BROWSER && belongsToWebScope(it.sessionId, sessionId)
        }
    }
    val history = remember(epoch) { WebHistoryStore.entries(context) }
    val bookmarks = remember(epoch) { WebBookmarkStore.entries(context) }
    val cookieSites = remember(epoch, sessionId) {
            (BrowserState.tabsInScope(sessionId).map { browserHostOf(it.url) } +
                WebCookieHostStore.hosts(context, sessionId))
            .filterNot { isInternalCookieHost(it) }
            .distinct()
    }

    // 二级页返回：先退回一级（选择态由二级页自己的 BackHandler 先行消费）
    BackHandler(enabled = section != null) { section = null }

    when (val current = section) {
        null -> LevelOne(
            modifier = modifier,
            downloadCount = downloads.size,
            historyCount = history.size,
            cookieSiteCount = cookieSites.size,
            bookmarkCount = bookmarks.size,
            bookmarks = bookmarks,
            sessionId = sessionId,
            incognitoActive = BrowserState.incognitoActiveFor(sessionId),
            onOpenIncognito = onOpenIncognito,
            onOpen = { section = it }
        )

        ManageSection.DOWNLOADS -> DownloadPage(
            modifier = modifier,
            context = context,
            sessionId = sessionId,
            entries = downloads,
            onChanged = { epoch++ },
            onBack = { section = null }
        )

        ManageSection.HISTORY -> HistoryPage(
            modifier = modifier,
            context = context,
            sessionId = sessionId,
            entries = history,
            onChanged = { epoch++ },
            onBack = { section = null }
        )

        ManageSection.DATA -> CookiePage(
            modifier = modifier,
            sessionId = sessionId,
            sites = cookieSites,
            version = epoch,
            onChanged = { epoch++ },
            onBack = { section = null }
        )

        ManageSection.BOOKMARKS -> BookmarkPage(
            modifier = modifier,
            context = context,
            entries = bookmarks,
            onChanged = { epoch++ },
            onBack = { section = null }
        )

        ManageSection.SETTINGS -> BrowserSettingsPage(
            modifier = modifier,
            context = context,
            sessionId = sessionId,
            onBack = { section = null }
        )
    }
}

// ── 一级页 ──

@Composable
private fun LevelOne(
    modifier: Modifier,
    downloadCount: Int,
    historyCount: Int,
    cookieSiteCount: Int,
    bookmarkCount: Int,
    bookmarks: List<WebBookmarkEntry>,
    sessionId: String,
    incognitoActive: Boolean,
    onOpenIncognito: () -> Unit,
    onOpen: (ManageSection) -> Unit
) {
    val context = LocalContext.current
    // 本页是浏览器启动时的默认页（起始页），不是设置清单：
    // 顶部搜索/地址框是主入口，下面依次是书签快捷格、浏览数据三格、浏览器两格。
    var engine by remember { mutableStateOf(WebBrowserPrefs.searchEngine(context)) }
    // 自定义引擎变更（增删）后本页重读引擎表；当前引擎若已被删则回落默认
    val engineVersion = WebSearchEngines.version
    val engines = remember(engineVersion) { WebSearchEngines.all(context) }
    val currentEngine = engines.firstOrNull { it.id == engine.id } ?: WebSearchEngines.builtins.first()
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item(key = "search") {
            WebSearchBar(
                engine = currentEngine,
                engines = engines,
                onPickEngine = {
                    engine = it
                    WebBrowserPrefs.setSearchEngine(context, it.id)
                },
                onSearch = { text -> openWebInput(context, text, currentEngine) }
            )
        }

        item(key = "bookmarkHeader") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                SectionHeader(
                    text = "书签",
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = if (bookmarkCount == 0) "管理" else "管理 · $bookmarkCount",
                    modifier = Modifier
                        .saltRowClickable(RoundedCornerShape(8.dp)) { onOpen(ManageSection.BOOKMARKS) }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    fontSize = 12.sp,
                    color = UiColors.accentFg
                )
            }
        }
        if (bookmarks.isEmpty()) {
            item(key = "bookmarkEmpty") { EmptyRow("还没有书签。打开网页后，从右上角菜单加入收藏。") }
        } else {
            item(key = "bookmarkRow") {
                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                    val capacity = bookmarkHomeCapacity(maxWidth.value)
                    val shown = bookmarks.take(capacity).filter { it.homeVisible }
                    if (shown.isNotEmpty()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            shown.forEach { entry ->
                                BookmarkTile(
                                    entry = entry,
                                    modifier = Modifier.weight(1f)
                                ) { BrowserHolder.open(context, entry.url, activate = true) }
                            }
                            repeat(capacity - shown.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
            }
        }

        item(key = "dataHeader") { SectionHeader("浏览数据") }
        item(key = "dataTiles") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                StartTile(
                    icon = DshIcons.Download,
                    title = "下载",
                    detail = if (downloadCount == 0) "还没有记录" else "$downloadCount 条记录",
                    modifier = Modifier.weight(1f)
                ) { onOpen(ManageSection.DOWNLOADS) }
                StartTile(
                    icon = DshIcons.History,
                    title = "浏览记录",
                    detail = if (historyCount == 0) "还没有记录" else "$historyCount 条记录",
                    modifier = Modifier.weight(1f)
                ) { onOpen(ManageSection.HISTORY) }
                StartTile(
                    icon = DshIcons.Cookie,
                    title = "站点数据",
                    detail = if (cookieSiteCount == 0) "还没有数据" else "$cookieSiteCount 个站点",
                    modifier = Modifier.weight(1f)
                ) { onOpen(ManageSection.DATA) }
            }
        }

        item(key = "browserHeader") { SectionHeader("浏览器") }
        item(key = "browserTiles") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                StartTile(
                    icon = DshIcons.Eye,
                    title = "无痕窗口",
                    detail = "不留浏览记录",
                    selected = incognitoActive,
                    modifier = Modifier.weight(1f)
                ) { onOpenIncognito() }
                StartTile(
                    icon = DshIcons.Gear,
                    title = "浏览器设置",
                    detail = if (WebBrowserPrefs.desktopMode(context, sessionId)) "电脑模式开" else "电脑模式关",
                    modifier = Modifier.weight(1f)
                ) { onOpen(ManageSection.SETTINGS) }
            }
        }
    }
}

/** 起始页三格/两格里的一个功能格：图标、标题与一行摘要。 */
@Composable
private fun StartTile(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    detail: String,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (selected) UiColors.rowSelected else MaterialTheme.colorScheme.surface,
        modifier = modifier.saltRowClickable(RoundedCornerShape(16.dp), onClick = onClick)
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp)) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = UiColors.subText
            )
            Spacer(Modifier.size(8.dp))
            Text(
                text = title,
                fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = detail,
                fontSize = 11.sp,
                color = UiColors.subText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** 书签快捷格：16dp 圆角方块里放首字，下方一行标题。 */
@Composable
private fun BookmarkTile(
    entry: WebBookmarkEntry,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val title = entry.title.ifBlank { browserHostOf(entry.url) }
    val letter = title.trim().take(1).uppercase().ifEmpty { "?" }
    Column(
        modifier = modifier
            .saltRowClickable(RoundedCornerShape(12.dp), onClick = onClick)
            .padding(vertical = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier.size(52.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    text = letter,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = UiColors.accentFg
                )
            }
        }
        Spacer(Modifier.size(4.dp))
        Text(
            text = title,
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

// ── 二级页共用骨架 ──

/**
 * 二级页或选择态的页头。
 *
 * 常态：返回键＋标题；选择态：左侧关掉选择态的「✕」、标题改为「已选 n 项」，
 * 右侧「全选/取消全选」与「删除」。
 */
@Composable
private fun SubpageHeader(
    title: String,
    onBack: () -> Unit,
    selecting: Boolean = false,
    selectedCount: Int = 0,
    allSelected: Boolean = false,
    onSelectAll: () -> Unit = {},
    onDeleteSelected: () -> Unit = {}
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (selecting) {
            TopIconButton(glyph = "✕", size = 34.dp, fontSize = 15.sp, onClick = onBack)
            Text(
                text = "已选 $selectedCount 项",
                modifier = Modifier.weight(1f),
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = if (allSelected) "取消全选" else "全选",
                modifier = Modifier
                    .saltRowClickable(RoundedCornerShape(8.dp), onClick = onSelectAll)
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                fontSize = 12.sp,
                color = UiColors.accentFg
            )
            Text(
                text = "删除",
                modifier = Modifier
                    .saltRowClickable(RoundedCornerShape(8.dp), onClick = onDeleteSelected)
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.error
            )
        } else {
            TopIconButton(glyph = "←", size = 34.dp, fontSize = 17.sp, onClick = onBack)
            Text(
                text = title,
                modifier = Modifier.weight(1f),
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** 内嵌搜索框：与文件页路径条、抽屉搜索同款细边框，随清单滚动、不吸顶。 */
@Composable
private fun InlineSearch(value: String, placeholder: String, onChange: (String) -> Unit) {
    val shape = RoundedCornerShape(8.dp)
    val hairline = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .heightIn(min = 32.dp)
            .clip(shape)
            .border(0.5.dp, hairline, shape)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = DshIcons.Search,
            contentDescription = null,
            modifier = Modifier.size(14.dp),
            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
        )
        Spacer(Modifier.width(6.dp))
        BasicTextField(
            value = value,
            onValueChange = onChange,
            modifier = Modifier.weight(1f),
            singleLine = true,
            textStyle = TextStyle(fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(UiColors.accentFg),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = {}),
            decorationBox = { inner ->
                Box {
                    if (value.isEmpty()) {
                        Text(
                            text = placeholder,
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f)
                        )
                    }
                    inner()
                }
            }
        )
        if (value.isNotEmpty()) {
            Text(
                text = "✕",
                modifier = Modifier
                    .saltRowClickable(RoundedCornerShape(6.dp)) { onChange("") }
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
            )
        }
    }
}

/** 选择态的勾选标记：空心圆 / 强调色对勾。 */
@Composable
private fun SelectionMark(checked: Boolean) {
    Box(
        modifier = Modifier
            .size(16.dp)
            .clip(CircleShape)
            .border(1.5.dp, if (checked) UiColors.accentFg else UiColors.subText, CircleShape),
        contentAlignment = Alignment.Center
    ) {
        if (checked) {
            Icon(
                imageVector = DshIcons.Check,
                contentDescription = "已选中",
                modifier = Modifier.size(11.dp),
                tint = UiColors.accentFg
            )
        }
    }
}

/** 组标题（今天 / 昨天 / 更早）：11sp 中性灰。 */
@Composable
private fun GroupLabel(text: String) {
    Text(
        text = text,
        modifier = Modifier.padding(start = 4.dp, top = 10.dp, bottom = 2.dp),
        fontSize = 11.sp,
        color = UiColors.subText
    )
}

/** 空态：不超过 2 句；逐字文案见设计定稿。 */
@Composable
private fun EmptyRow(text: String) {
    Text(
        text = text,
        modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
        fontSize = 12.sp,
        color = UiColors.subText
    )
}

/** 一条清单行的共用外壳：左侧选择标记（选择态）、正文、右侧动作位。 */
@Composable
private fun ListRow(
    selecting: Boolean,
    checked: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    trailing: @Composable () -> Unit = {},
    content: @Composable () -> Unit
) {
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .saltRowClickable(shape, onLongClick = onLongClick, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (selecting) {
            SelectionMark(checked)
            Spacer(Modifier.width(10.dp))
        }
        Column(modifier = Modifier.weight(1f)) { content() }
        trailing()
    }
}

/** 行尾的单删键（历史、书签共用）：小号垃圾桶，色中性（删除可撤销）。 */
@Composable
private fun DeleteIconButton(onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(34.dp)
            .saltRowClickable(RoundedCornerShape(10.dp), onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = DshIcons.Trash,
            contentDescription = "删除",
            modifier = Modifier.size(16.dp),
            tint = UiColors.subText
        )
    }
}

/** 行尾文字动作（打开 / 重试 / 取消 / 清除此站）。 */
@Composable
private fun RowAction(text: String, color: Color, onClick: () -> Unit) {
    Text(
        text = text,
        modifier = Modifier
            .saltRowClickable(RoundedCornerShape(8.dp), onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        fontSize = 12.sp,
        color = color,
        maxLines = 1
    )
}

// ── 下载页 ──

@Composable
private fun DownloadPage(
    modifier: Modifier,
    context: Context,
    sessionId: String,
    entries: List<DownloadRecord>,
    onChanged: () -> Unit,
    onBack: () -> Unit
) {
    var selecting by remember { mutableStateOf(false) }
    val selected = remember { mutableStateListOf<Long>() }
    var query by remember { mutableStateOf("") }
    var tick by remember { mutableIntStateOf(0) }
    var statuses by remember { mutableStateOf<Map<Long, EngineState?>>(emptyMap()) }
    // 本页展示的记录：每秒随进度刷新重读（自管任务完成时记录里的本地地址会变，父层 epoch 不会自动变）
    var liveEntries by remember { mutableStateOf(entries) }
    var confirm by remember { mutableStateOf<PendingConfirm?>(null) }
    var menuEntry by remember { mutableStateOf<DownloadRecord?>(null) }
    var menuRect by remember { mutableStateOf<Rect?>(null) }

    LaunchedEffect(entries) { liveEntries = entries }

    // 页面可见期间每秒重读记录并算一次状态；离开本页协程即取消，不留后台开销
    LaunchedEffect(tick) {
        val (fresh, map) = withContext(Dispatchers.IO) {
            val list = DownloadStore.entries(context).filter {
                it.scope == DownloadHub.SCOPE_BROWSER && belongsToWebScope(it.sessionId, sessionId)
            }
            list to list.associate { it.id to downloadStateOf(context, it) }
        }
        liveEntries = fresh
        statuses = map
    }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            tick++
        }
    }
    BackHandler(enabled = selecting) {
        selecting = false
        selected.clear()
    }

    fun exitSelection() {
        selecting = false
        selected.clear()
    }

    fun deleteRecords(targets: List<DownloadRecord>) {
        if (targets.isEmpty()) return
        DownloadHub.removeRecord(context, targets)
        onChanged()
        val label = if (targets.size == 1) noticeName(targets.first().name) else "${targets.size} 项"
        NoticeCenter.undo("已删除下载记录 " + label) {
            DownloadHub.restoreRecords(context, targets)
            onChanged()
        }
    }

    fun resumeEntry(entry: DownloadRecord) {
        DownloadHub.resume(context, entry.id)
        onChanged()
    }

    fun retryEntry(entry: DownloadRecord) {
        if (entry.managed) {
            DownloadHub.resume(context, entry.id)
        } else {
            // 旧系统下载记录：用原地址与原名新建一个自管任务，再删掉旧记录
            BrowserHolder.downloadAgain(context, entry.url, entry.name, sessionId)
            DownloadHub.removeRecord(context, listOf(entry))
        }
        onChanged()
    }

    fun cancelEntry(entry: DownloadRecord) {
        confirm = PendingConfirm(
            title = "取消下载",
            message = "未完成的下载会被取消，已下载的部分不会保留；此操作无法撤销。",
            label = "取消下载"
        ) {
            DownloadHub.cancelAndRemove(context, listOf(entry))
            onChanged()
        }
    }

    fun deleteFile(entry: DownloadRecord) {
        confirm = PendingConfirm(
            title = "删除文件",
            message = "文件会从设备删除且不可恢复，下载记录不受影响。",
            label = "删除文件"
        ) {
            if (DownloadHub.deleteFile(context, entry)) {
                NoticeCenter.info("已删除文件 " + noticeName(entry.name))
                onChanged()
            } else {
                NoticeCenter.info("无法删除这个文件，请在系统「文件」中处理")
            }
        }
    }

    fun deleteSelected() {
        val targets = liveEntries.filter { it.id in selected }
        val hasRunning = targets.any { statuses[it.id]?.isRunning == true }
        if (hasRunning) {
            confirm = PendingConfirm(
                title = "删除所选下载",
                message = "其中有正在执行的下载，删除记录会同时取消任务；已下载到设备上的文件不受影响。",
                label = "删除"
            ) {
                DownloadHub.cancelAndRemove(context, targets)
                exitSelection()
                onChanged()
            }
        } else {
            deleteRecords(targets)
            exitSelection()
        }
    }

    val showSearch = liveEntries.size >= 20
    val shown = liveEntries.filter { e ->
        val word = query.trim()
        word.isEmpty() || e.name.contains(word, ignoreCase = true) || e.url.contains(word, ignoreCase = true)
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
    ) {
        item(key = "header") {
            SubpageHeader(
                title = "下载",
                onBack = { if (selecting) exitSelection() else onBack() },
                selecting = selecting,
                selectedCount = selected.size,
                allSelected = liveEntries.isNotEmpty() && liveEntries.all { it.id in selected },
                onSelectAll = {
                    if (liveEntries.all { it.id in selected }) selected.clear()
                    else {
                        selected.clear()
                        selected.addAll(liveEntries.map { it.id })
                    }
                },
                onDeleteSelected = { deleteSelected() }
            )
        }
        if (liveEntries.isEmpty()) {
            item(key = "empty") { EmptyRow("还没有下载记录。在网页上下载文件后会列在这里。") }
        } else {
            if (showSearch) {
                item(key = "search") { InlineSearch(query, "搜索文件名或来源", { query = it }) }
            }
            if (shown.isEmpty()) {
                item(key = "nomatch") { EmptyRow("没有匹配「" + query.trim() + "」的结果。换一个词再试。") }
            } else {
                val grouped = groupByDate(shown) { it.time }
                grouped.forEach { (label, list) ->
                    item(key = "g-$label") { GroupLabel(label) }
                    items(list, key = { it.id }) { entry ->
                        val status = statuses[entry.id]
                        DownloadRow(
                            entry = entry,
                            status = status,
                            timeLabel = formatTime(entry.time),
                            selecting = selecting,
                            checked = entry.id in selected,
                            onClick = {
                                if (selecting) {
                                    if (entry.id in selected) selected.remove(entry.id) else selected.add(entry.id)
                                } else if (status?.isDone == true) {
                                    if (!openDownloadedFile(context, entry)) {
                                        NoticeCenter.info("无法打开这个文件，可能已被移除")
                                    }
                                } else if (status?.isPaused == true || status?.isFailed == true) {
                                    retryEntry(entry)
                                }
                            },
                            onLongClick = {
                                if (selecting) {
                                    if (entry.id in selected) selected.remove(entry.id) else selected.add(entry.id)
                                } else {
                                    menuEntry = entry
                                }
                            },
                            onBounds = { menuRect = it },
                            onOpen = { if (!openDownloadedFile(context, entry)) NoticeCenter.info("无法打开这个文件，可能已被移除") },
                            onPause = { DownloadHub.pause(context, entry.id) },
                            onResume = { resumeEntry(entry) },
                            onRetry = { retryEntry(entry) }
                        )
                    }
                }
            }
        }
    }

    // 菜单打开期间记录可能已变化（如下载完成）：用最新一份，避免「订阅时」的状态过时
    val target = menuEntry?.let { m -> liveEntries.firstOrNull { it.id == m.id } ?: m }
    val anchor = menuRect
    if (target != null && anchor != null) {
        val status = statuses[target.id]
        SaltMenuPopover(anchor = anchor, onDismiss = { menuEntry = null }) {
            SaltMenuRow("多选") {
                menuEntry = null
                selecting = true
                selected.clear()
                selected.add(target.id)
            }
            if (status?.isDone == true) {
                SaltMenuRow("打开") { menuEntry = null; if (!openDownloadedFile(context, target)) NoticeCenter.info("无法打开这个文件，可能已被移除") }
                SaltMenuRow("复制链接") { menuEntry = null; copyToClipboard(context, target.url); NoticeCenter.info("已复制下载链接") }
                SaltMenuRow("分享文件") { menuEntry = null; if (!shareDownloadedFile(context, target)) NoticeCenter.info("无法分享这个文件") }
                SaltMenuRow("删除文件") { menuEntry = null; deleteFile(target) }
            } else if (status?.isFailed == true) {
                SaltMenuRow("重试") {
                    menuEntry = null
                    retryEntry(target)
                }
                SaltMenuRow("复制链接") { menuEntry = null; copyToClipboard(context, target.url); NoticeCenter.info("已复制下载链接") }
            } else if (status?.isRunning == true) {
                SaltMenuRow("暂停下载") {
                    menuEntry = null
                    DownloadHub.pause(context, target.id)
                }
                SaltMenuRow("取消下载") {
                    menuEntry = null
                    cancelEntry(target)
                }
                SaltMenuRow("复制链接") { menuEntry = null; copyToClipboard(context, target.url); NoticeCenter.info("已复制下载链接") }
            } else if (status?.isPaused == true) {
                SaltMenuRow("继续下载") {
                    menuEntry = null
                    resumeEntry(target)
                }
                SaltMenuRow("取消下载") {
                    menuEntry = null
                    cancelEntry(target)
                }
                SaltMenuRow("复制链接") { menuEntry = null; copyToClipboard(context, target.url); NoticeCenter.info("已复制下载链接") }
            }
            SaltMenuRow("删除记录") { menuEntry = null; deleteRecords(listOf(target)) }
        }
    }

    confirm?.let { pending ->
        SaltConfirmDialog(
            title = pending.title,
            message = pending.message,
            confirmLabel = pending.label,
            destructive = true,
            onConfirm = {
                confirm = null
                pending.action()
            },
            onDismiss = { confirm = null }
        )
    }
}

@Composable
private fun DownloadRow(
    entry: DownloadRecord,
    status: EngineState?,
    timeLabel: String,
    selecting: Boolean,
    checked: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onBounds: (Rect) -> Unit,
    onOpen: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onRetry: () -> Unit
) {
    val supporting = when (status?.phase) {
        null, DownloadPhase.MISSING -> "记录已失效，系统里没有这个下载任务"
        DownloadPhase.DONE -> "已完成" + (if (status.total > 0) " · " + exportSizeText(status.total) else "") + " · " + timeLabel
        DownloadPhase.FAILED -> "下载失败 · " + status.error.ifBlank { "未知错误" }
        DownloadPhase.PENDING -> "等待中"
        DownloadPhase.PAUSED -> progressText(status) + " · 已暂停"
        DownloadPhase.RUNNING -> progressText(status)
    }
    var bounds by remember { mutableStateOf<Rect?>(null) }
    ListRow(
        selecting = selecting,
        checked = checked,
        onClick = onClick,
        onLongClick = {
            bounds?.let(onBounds)
            onLongClick()
        },
        modifier = Modifier.onGloballyPositioned { bounds = it.boundsInRoot() },
        trailing = {
            if (!selecting) {
                when (status?.phase) {
                    DownloadPhase.DONE -> RowAction("打开", UiColors.accentFg, onOpen)
                    DownloadPhase.FAILED -> RowAction("重试", UiColors.accentFg, onRetry)
                    DownloadPhase.RUNNING, DownloadPhase.PENDING -> RowAction("暂停", UiColors.subText, onPause)
                    DownloadPhase.PAUSED -> RowAction("继续", UiColors.accentFg, onResume)
                    else -> {}
                }
            }
        }
    ) {
        Text(
            text = entry.name,
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = supporting,
            fontSize = 11.sp,
            color = if (status?.phase == DownloadPhase.FAILED) MaterialTheme.colorScheme.error else UiColors.subText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** 进度说明：百分比（已知总量时）＋已下载 / 总量。 */
private fun progressText(status: EngineState): String {
    val pct = if (status.total > 0) (status.done * 100 / status.total).coerceIn(0, 100) else null
    val amount = if (status.total > 0) {
        exportSizeText(status.done) + " / " + exportSizeText(status.total)
    } else {
        exportSizeText(status.done)
    }
    return (if (pct != null) "$pct% · " else "") + amount
}

// ── 浏览记录页 ──

@Composable
private fun HistoryPage(
    modifier: Modifier,
    context: Context,
    sessionId: String,
    entries: List<WebHistoryEntry>,
    onChanged: () -> Unit,
    onBack: () -> Unit
) {
    var selecting by remember { mutableStateOf(false) }
    val selected = remember { mutableStateListOf<String>() }
    var query by remember { mutableStateOf("") }
    val keyOf = { e: WebHistoryEntry -> e.url + "#" + e.time }

    BackHandler(enabled = selecting) {
        selecting = false
        selected.clear()
    }

    fun exitSelection() {
        selecting = false
        selected.clear()
    }

    fun delete(targets: List<WebHistoryEntry>) {
        if (targets.isEmpty()) return
        WebHistoryStore.removeMany(context, targets)
        onChanged()
        val label = if (targets.size == 1) {
            noticeName(targets.first().title.ifBlank { browserHostOf(targets.first().url) })
        } else {
            "${targets.size} 项"
        }
        NoticeCenter.undo("已删除浏览记录 " + label) {
            WebHistoryStore.restore(context, targets)
            onChanged()
        }
    }

    val showSearch = entries.size >= 20
    val shown = entries.filter { e ->
        val word = query.trim()
        word.isEmpty() || e.title.contains(word, ignoreCase = true) || e.url.contains(word, ignoreCase = true)
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
    ) {
        item(key = "header") {
            SubpageHeader(
                title = "浏览记录",
                onBack = { if (selecting) exitSelection() else onBack() },
                selecting = selecting,
                selectedCount = selected.size,
                allSelected = entries.isNotEmpty() && entries.all { keyOf(it) in selected },
                onSelectAll = {
                    if (entries.all { keyOf(it) in selected }) selected.clear()
                    else {
                        selected.clear()
                        selected.addAll(entries.map { keyOf(it) })
                    }
                },
                onDeleteSelected = {
                    delete(entries.filter { keyOf(it) in selected })
                    exitSelection()
                }
            )
        }
        if (entries.isEmpty()) {
            item(key = "empty") { EmptyRow("还没有浏览记录。打开网页后，访问过的页面会列在这里。") }
        } else {
            if (showSearch) {
                item(key = "search") { InlineSearch(query, "搜索标题或网址", { query = it }) }
            }
            if (shown.isEmpty()) {
                item(key = "nomatch") { EmptyRow("没有匹配「" + query.trim() + "」的结果。换一个词再试。") }
            } else {
                groupByDate(shown) { it.time }.forEach { (label, list) ->
                    item(key = "g-$label") { GroupLabel(label) }
                    items(list, key = { keyOf(it) }) { entry ->
                        val key = keyOf(entry)
                        ListRow(
                            selecting = selecting,
                            checked = key in selected,
                            onClick = {
                                if (selecting) {
                                    if (key in selected) selected.remove(key) else selected.add(key)
                                } else if (BrowserHolder.isHttpUrl(entry.url)) {
                                    BrowserHolder.open(context, entry.url, activate = true)
                                }
                            },
                            onLongClick = {
                                if (key in selected) selected.remove(key) else selected.add(key)
                                selecting = true
                            },
                            trailing = {
                                if (!selecting) DeleteIconButton { delete(listOf(entry)) }
                            }
                        ) {
                            Text(
                                text = entry.title.ifBlank { browserHostOf(entry.url) },
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = entry.url,
                                fontSize = 11.sp,
                                color = UiColors.subText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

// ── 站点数据页 ──

@Composable
private fun CookiePage(
    modifier: Modifier,
    sessionId: String,
    sites: List<String>,
    version: Int,
    onChanged: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val cookieManager = remember(sessionId, BrowserHolder.profileSupported) {
        BrowserHolder.cookieManagerFor(sessionId)
    }
    val webStorage = remember(sessionId, BrowserHolder.profileSupported) {
        BrowserHolder.webStorageFor(sessionId)
    }
    var expanded by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf<PendingConfirm?>(null) }
    // 每站点 Cookie 名单：随数据版本（onChanged 后的重组）重读
    val pairsBySite = remember(version, sites, cookieManager) {
        sites.associateWith { cookiePairsOf(it, cookieManager) }
    }
    // 每站点已识别的登录 Cookie 名称记录；值在能取得时从 CookieManager 当前条目里取
    val loginBySite = remember(version, sites, sessionId) {
        sites.associateWith { WebLoginCookieStore.entries(context, sessionId, it) }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
    ) {
        item(key = "header") { SubpageHeader(title = "站点数据", onBack = onBack) }
        if (sites.isEmpty()) {
            item(key = "empty") { EmptyRow("还没有可管理的站点数据。") }
        } else {
            item(key = "note") {
                Text(
                    text = "Cookie 列表来自系统 Cookie 管理器。",
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                    fontSize = 11.sp,
                    color = UiColors.subText
                )
            }
            items(sites, key = { it }) { host ->
                val pairs = pairsBySite[host].orEmpty()
                val logins = loginBySite[host].orEmpty()
                val open = expanded == host
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp)
                ) {
                    Column {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .saltRowClickable(RoundedCornerShape(16.dp)) {
                                    expanded = if (open) null else host
                                }
                                .heightIn(min = 52.dp)
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = host,
                                    fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = if (pairs.isEmpty() && logins.isEmpty()) {
                                        "没有 Cookie"
                                    } else {
                                        "Cookie ${pairs.size} 条 · 登录 ${logins.size} 条"
                                    },
                                    fontSize = 11.sp,
                                    color = UiColors.subText
                                )
                            }
                            RowAction("清除此站", UiColors.subText) {
                                confirm = PendingConfirm(
                                    title = "清除此站的 Cookie",
                                    message = "将对该站 Cookie 列表中的条目与已识别的登录 Cookie 发送过期指令；删除后可能需要重新登录，且无法撤销。",
                                    label = "清除"
                                ) {
                                    pairs.forEach { expireCookie(host, it.name, cookieManager) }
                                    logins.forEach { expireLoginCookie(host, it.name, it.paths, cookieManager) }
                                    WebLoginCookieStore.clearHost(context, sessionId, host)
                                    onChanged()
                                }
                            }
                        }
                        if (open) {
                            pairs.forEach { pair ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 12.dp, end = 4.dp, bottom = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = pair.name,
                                            fontSize = 12.sp,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = pair.value.ifBlank { "（空值）" },
                                            fontSize = 11.sp,
                                            color = UiColors.subText,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    RowAction("删除", MaterialTheme.colorScheme.error) {
                                        confirm = PendingConfirm(
                                            title = "删除这条 Cookie",
                                            message = "删除后可能需要重新登录，且无法撤销。",
                                            label = "删除"
                                        ) {
                                            expireCookie(host, pair.name, cookieManager)
                                            onChanged()
                                        }
                                    }
                                }
                            }
                            if (pairs.isEmpty()) {
                                Text(
                                    text = "系统 Cookie 管理器目前没有返回这个站点的 Cookie。",
                                    modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                                    fontSize = 11.sp,
                                    color = UiColors.subText
                                )
                            }
                            Text(
                                text = "登录 Cookie",
                                modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 2.dp),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "由页面脚本不可读的 Cookie 识别。",
                                modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 6.dp),
                                fontSize = 11.sp,
                                color = UiColors.subText
                            )
                            logins.forEach { entry ->
                                val value = pairs.firstOrNull { it.name == entry.name }?.value
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 12.dp, end = 4.dp, bottom = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = entry.name,
                                            fontSize = 12.sp,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = (if (value != null) "值：" + value.ifBlank { "（空值）" } else "未取得值") +
                                                " · 最近捕获 " + formatTime(entry.capturedAt),
                                            fontSize = 11.sp,
                                            color = UiColors.subText,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    RowAction("清除", MaterialTheme.colorScheme.error) {
                                        expireLoginCookie(host, entry.name, entry.paths, cookieManager)
                                        WebLoginCookieStore.remove(context, sessionId, host, entry.name)
                                        onChanged()
                                        NoticeCenter.info("已发送过期指令；若站点仍处于登录状态，请使用清除全部 Cookie")
                                    }
                                }
                            }
                            if (logins.isEmpty()) {
                                Text(
                                    text = "尚未识别出登录 Cookie。",
                                    modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                                    fontSize = 11.sp,
                                    color = UiColors.subText
                                )
                            }
                        }
                    }
                }
            }
        }
        item(key = "clearAll") {
            Column(modifier = Modifier.padding(top = 10.dp, bottom = 2.dp)) {
                ManageActionRow(
                    title = "清除全部 Cookie",
                    detail = "所有网站将退出登录，需要重新登录"
                ) {
                    confirm = PendingConfirm(
                        title = "清除全部 Cookie",
                        message = "所有网站将退出登录，需要重新登录；此操作无法撤销。",
                        label = "清除"
                    ) {
                        runCatching {
                            cookieManager.removeAllCookies(null)
                            cookieManager.flush()
                        }
                        WebCookieHostStore.clear(context, sessionId)
                        WebLoginCookieStore.clearScope(context, sessionId)
                        expanded = null
                        onChanged()
                        NoticeCenter.info("已清除全部 Cookie")
                    }
                }
            }
        }
        item(key = "clearStorage") {
            Column(modifier = Modifier.padding(top = 2.dp)) {
                ManageActionRow(
                    title = "清除网页存储",
                    detail = "清空网页本地数据，回到首次访问状态"
                ) {
                    confirm = PendingConfirm(
                        title = "清除网页存储",
                        message = "清空网页本地数据，回到首次访问状态；此操作无法撤销。",
                        label = "清除"
                    ) {
                        runCatching { webStorage.deleteAllData() }
                        onChanged()
                        NoticeCenter.info("已清除网页存储")
                    }
                }
            }
        }
    }

    confirm?.let { pending ->
        SaltConfirmDialog(
            title = pending.title,
            message = pending.message,
            confirmLabel = pending.label,
            destructive = true,
            onConfirm = {
                confirm = null
                pending.action()
            },
            onDismiss = { confirm = null }
        )
    }
}

// ── 书签页 ──

@Composable
private fun BookmarkPage(
    modifier: Modifier,
    context: Context,
    entries: List<WebBookmarkEntry>,
    onChanged: () -> Unit,
    onBack: () -> Unit
) {
    var selecting by remember { mutableStateOf(false) }
    val selected = remember { mutableStateListOf<String>() }
    var query by remember { mutableStateOf("") }
    var renameTarget by remember { mutableStateOf<WebBookmarkEntry?>(null) }

    BackHandler(enabled = selecting) {
        selecting = false
        selected.clear()
    }

    fun exitSelection() {
        selecting = false
        selected.clear()
    }

    fun delete(targets: List<WebBookmarkEntry>) {
        if (targets.isEmpty()) return
        val removed = WebBookmarkStore.removeAllWithPositions(context, targets)
        onChanged()
        val removedEntries = removed.map { it.second }
        val label = if (removedEntries.size == 1) noticeName(removedEntries.first().title.ifBlank { browserHostOf(removedEntries.first().url) })
        else "${removed.size} 项"
        NoticeCenter.undo("已删除书签 " + label) {
            WebBookmarkStore.restoreWithPositions(context, removed)
            onChanged()
        }
    }

    val showSearch = entries.size >= 20
    val shown = entries.filter { e ->
        val word = query.trim()
        word.isEmpty() || e.title.contains(word, ignoreCase = true) || e.url.contains(word, ignoreCase = true)
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val capacity = bookmarkHomeCapacity(maxWidth.value)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
        ) {
        item(key = "header") {
            SubpageHeader(
                title = "书签",
                onBack = { if (selecting) exitSelection() else onBack() },
                selecting = selecting,
                selectedCount = selected.size,
                allSelected = entries.isNotEmpty() && entries.all { it.url in selected },
                onSelectAll = {
                    if (entries.all { it.url in selected }) selected.clear()
                    else {
                        selected.clear()
                        selected.addAll(entries.map { it.url })
                    }
                },
                onDeleteSelected = {
                    delete(entries.filter { it.url in selected })
                    exitSelection()
                }
            )
        }
        if (entries.isEmpty()) {
            item(key = "empty") {
                EmptyRow("还没有书签。打开网页后，从右上角菜单加入收藏。")
            }
        } else {
            if (showSearch) {
                item(key = "search") { InlineSearch(query, "搜索标题或网址", { query = it }) }
            }
            if (shown.isEmpty()) {
                item(key = "nomatch") { EmptyRow("没有匹配「" + query.trim() + "」的结果。换一个词再试。") }
            } else {
                items(shown, key = { it.url }) { entry ->
                    ListRow(
                        selecting = selecting,
                        checked = entry.url in selected,
                        onClick = {
                            if (selecting) {
                                if (entry.url in selected) selected.remove(entry.url) else selected.add(entry.url)
                            } else if (BrowserHolder.isHttpUrl(entry.url)) {
                                BrowserHolder.open(context, entry.url, activate = true)
                            }
                        },
                        onLongClick = {
                            if (entry.url in selected) selected.remove(entry.url) else selected.add(entry.url)
                            selecting = true
                        },
                        trailing = {
                            if (selecting) {
                                val fullIndex = entries.indexOfFirst { it.url == entry.url }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (fullIndex in 0 until capacity) {
                                        BookmarkHomeDotButton(
                                            selected = entry.homeVisible,
                                            onClick = {
                                                WebBookmarkStore.setHomeVisible(context, entry.url, !entry.homeVisible)
                                                onChanged()
                                            }
                                        )
                                    }
                                    BookmarkMoveUpButton(enabled = fullIndex > 0) {
                                        if (WebBookmarkStore.moveUp(context, entry.url)) onChanged()
                                    }
                                }
                            } else {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    RowAction("编辑", UiColors.subText) { renameTarget = entry }
                                    DeleteIconButton { delete(listOf(entry)) }
                                }
                            }
                        }
                    ) {
                        Text(
                            text = entry.title.ifBlank { browserHostOf(entry.url) },
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = entry.url,
                            fontSize = 11.sp,
                            color = UiColors.subText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
    }

    renameTarget?.let { target ->
        BookmarkEditDialog(
            initialTitle = target.title,
            onDismiss = { renameTarget = null },
            onSave = { title ->
                WebBookmarkStore.rename(context, target.url, title)
                renameTarget = null
                onChanged()
            }
        )
    }
}

/** 书签主页显示圆点：仅在前 N 枚范围出现；选中态只改底色与描边，不染文字。 */
@Composable
private fun BookmarkHomeDotButton(selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(34.dp)
            .saltRowClickable(RoundedCornerShape(10.dp), onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(14.dp)
                .clip(CircleShape)
                .background(if (selected) UiColors.accentFg else Color.Transparent)
                .border(1.5.dp, if (selected) UiColors.accentFg else UiColors.subText, CircleShape)
        )
    }
}

/** 书签上移一格：首行禁用；箭头用现有下箭头图标旋转 180 度，避免引入字体字形。 */
@Composable
private fun BookmarkMoveUpButton(enabled: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(34.dp)
            .saltRowClickable(RoundedCornerShape(10.dp), enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = ChevronDownIcon,
            contentDescription = "上移一格",
            modifier = Modifier.size(16.dp).rotate(180f),
            tint = if (enabled) UiColors.subText else UiColors.subText.copy(alpha = 0.35f)
        )
    }
}

/** 书签标题编辑弹窗：留空时列表回落显示域名。 */
@Composable
private fun BookmarkEditDialog(
    initialTitle: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    var title by remember { mutableStateOf(initialTitle) }
    val focusRequester = remember { FocusRequester() }
    val onSurface = MaterialTheme.colorScheme.onSurface
    LaunchedEffect(Unit) { focusRequester.requestFocus() }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.88f),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            shadowElevation = 8.dp
        ) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                Text(
                    text = "编辑书签标题",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = onSurface
                )
                Spacer(Modifier.size(8.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(onSurface.copy(alpha = 0.06f))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    BasicTextField(
                        value = title,
                        onValueChange = { title = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester),
                        singleLine = true,
                        textStyle = TextStyle(fontSize = 14.sp, color = onSurface),
                        cursorBrush = SolidColor(UiColors.accentFg),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { onSave(title) }),
                        decorationBox = { inner ->
                            Box {
                                if (title.isEmpty()) {
                                    Text(
                                        text = "留空时显示域名",
                                        fontSize = 14.sp,
                                        color = onSurface.copy(alpha = 0.35f)
                                    )
                                }
                                inner()
                            }
                        }
                    )
                }
                Text(
                    text = "留空时列表显示域名",
                    modifier = Modifier.padding(start = 4.dp, top = 6.dp),
                    fontSize = 11.sp,
                    color = UiColors.subText,
                    maxLines = 1,
                    softWrap = false
                )
                Spacer(Modifier.size(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    Text(
                        text = "取消",
                        modifier = Modifier
                            .saltRowClickable(RoundedCornerShape(8.dp)) { onDismiss() }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        fontSize = 13.sp,
                        color = UiColors.subText
                    )
                    Spacer(Modifier.size(4.dp))
                    Text(
                        text = "保存",
                        modifier = Modifier
                            .saltRowClickable(RoundedCornerShape(8.dp)) { onSave(title) }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = UiColors.accentFg
                    )
                }
            }
        }
    }
}

// ── 浏览器设置页 ──

@Composable
private fun BrowserSettingsPage(
    modifier: Modifier,
    context: Context,
    sessionId: String,
    onBack: () -> Unit
) {
    var desktop by remember { mutableStateOf(WebBrowserPrefs.desktopMode(context, sessionId)) }
    var engine by remember { mutableStateOf(WebBrowserPrefs.searchEngine(context)) }
    var clearOnExit by remember { mutableStateOf(WebBrowserPrefs.clearOnExit(context)) }
    var addEngineOpen by remember { mutableStateOf(false) }
    // 自定义引擎增删后自增，引擎单选列表与自定义清单随之重读
    val engineVersion = WebSearchEngines.version
    val allEngines = remember(engineVersion) { WebSearchEngines.all(context) }
    val customEngines = remember(engineVersion) { WebBrowserPrefs.customEngines(context) }
    val currentEngine = allEngines.firstOrNull { it.id == engine.id } ?: WebSearchEngines.builtins.first()

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
    ) {
        item(key = "header") { SubpageHeader(title = "浏览器设置", onBack = onBack) }
        item(key = "s0") { SectionHeader("搜索") }
        item(key = "engine") {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                    Text(
                        text = "搜索引擎",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.size(2.dp))
                    Text(
                        text = "搜索框里输入的词用这个引擎搜索",
                        fontSize = 11.sp,
                        color = UiColors.subText
                    )
                    Spacer(Modifier.size(4.dp))
                    allEngines.forEach { item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .saltRowClickable(RoundedCornerShape(10.dp)) {
                                    engine = item
                                    WebBrowserPrefs.setSearchEngine(context, item.id)
                                }
                                .heightIn(min = 40.dp)
                                .padding(horizontal = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = DshIcons.Check,
                                contentDescription = if (currentEngine.id == item.id) "已选中" else null,
                                modifier = Modifier.size(14.dp),
                                tint = if (currentEngine.id == item.id) UiColors.accentFg else Color.Transparent
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = item.name,
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }
        }
        item(key = "customHeader") { SectionHeader("自定义搜索引擎") }
        item(key = "customEngines") {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                    if (customEngines.isEmpty()) {
                        Text(
                            text = "还没有自定义引擎。添加后可在同一份引擎列表里选用。",
                            modifier = Modifier.padding(horizontal = 2.dp, vertical = 4.dp),
                            fontSize = 11.sp,
                            color = UiColors.subText
                        )
                    }
                    customEngines.forEach { item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 44.dp)
                                .padding(horizontal = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.name,
                                    fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = item.template,
                                    fontSize = 11.sp,
                                    color = UiColors.subText,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Text(
                                text = "删除",
                                modifier = Modifier
                                    .saltRowClickable(RoundedCornerShape(8.dp)) {
                                        val snapshot = WebSearchEngines.removeCustom(context, item.id) ?: return@saltRowClickable
                                        engine = WebBrowserPrefs.searchEngine(context)
                                        NoticeCenter.undo("已删除引擎 " + noticeName(item.name)) {
                                            WebBrowserPrefs.setCustomEngines(context, snapshot)
                                        }
                                    }
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                fontSize = 12.sp,
                                color = UiColors.subText,
                                maxLines = 1
                            )
                        }
                    }
                    Spacer(Modifier.size(4.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .saltRowClickable(RoundedCornerShape(10.dp)) { addEngineOpen = true }
                            .heightIn(min = 40.dp)
                            .padding(horizontal = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "＋ 添加搜索引擎",
                            fontSize = 13.sp,
                            color = UiColors.accentFg
                        )
                    }
                }
            }
        }
        item(key = "s1") { SectionHeader("网页") }
        item(key = "desktop") {
            SettingSwitchCard(
                title = "电脑模式",
                detail = "以桌面版网页访问站点；切换后已打开的网页会重载",
                checked = desktop
            ) { on ->
                desktop = on
                BrowserHolder.setDesktopMode(context, sessionId, on)
            }
        }
        item(key = "s3") { SectionHeader("隐私") }
        item(key = "clearOnExit") {
            SettingSwitchCard(
                title = "退出时清除数据",
                detail = "清除浏览器数据；书签与文件保留",
                checked = clearOnExit
            ) { on ->
                clearOnExit = on
                WebBrowserPrefs.setClearOnExit(context, on)
                WebExitGuardService.sync(context, on)
            }
        }
    }

    if (addEngineOpen) {
        WebEngineEditDialog(
            onDismiss = { addEngineOpen = false },
            onSave = { name, template ->
                val added = WebSearchEngines.addCustom(context, name, template)
                if (added != null) NoticeCenter.info("已添加引擎 " + noticeName(added.name))
                added != null
            }
        )
    }
}

// ── 一级页与设置页的小组件 ──

/** 分区标题：名词短语，不带句末标点。 */
@Composable
private fun SectionHeader(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        modifier = modifier.padding(top = 8.dp, start = 4.dp),
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface
    )
}

/** 一个全局操作行：标题 + 说明 + 点击执行（清除类入口）。 */
@Composable
private fun ManageActionRow(title: String, detail: String, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .saltRowClickable(RoundedCornerShape(16.dp), onClick = onClick)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = detail,
                fontSize = 11.sp,
                color = UiColors.subText,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** 设置页的开关卡片：标题 + 说明 + 右侧开关。 */
@Composable
private fun SettingSwitchCard(
    title: String,
    detail: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = detail,
                    fontSize = 11.sp,
                    color = UiColors.subText,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            SaltSwitch(checked = checked, onCheckedChange = onCheckedChange)
        }
    }
}

// ── 工具函数 ──

/** 时刻显示：清单用「年-月-日 时:分」，与台账口径一致。 */
private fun formatTime(time: Long): String =
    runCatching {
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(time))
    }.getOrDefault("")

/** 日期分组桶：2 今天、1 昨天、0 更早。 */
private fun dateBucket(time: Long): Int {
    val dayMs = 24L * 60 * 60 * 1000
    val now = Calendar.getInstance()
    val startOfToday = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis
    return when {
        time >= startOfToday -> 2
        time >= startOfToday - dayMs -> 1
        else -> 0
    }
}

/** 按「今天 / 昨天 / 更早」分组，保持输入顺序（输入已按时间倒序）。 */
private fun <T> groupByDate(list: List<T>, timeOf: (T) -> Long): List<Pair<String, List<T>>> {
    val labels = listOf("今天", "昨天", "更早")
    val grouped = LinkedHashMap<String, MutableList<T>>()
    list.forEach { item ->
        val label = labels[2 - dateBucket(timeOf(item))]
        grouped.getOrPut(label) { mutableListOf() }.add(item)
    }
    return grouped.map { it.key to it.value }
}
