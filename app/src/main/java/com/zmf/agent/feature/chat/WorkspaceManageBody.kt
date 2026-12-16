package com.zmf.agent.feature.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zmf.agent.core.store.WorkspaceEntry
import com.zmf.agent.core.store.WorkspaceIo
import com.zmf.agent.core.store.FileWorkspaceIo
import com.zmf.agent.uikit.common.NoticeCenter
import com.zmf.agent.uikit.common.saltRowClickable
import com.zmf.agent.uikit.gesture.blockHorizontalSwipeInField
import com.zmf.agent.uikit.icons.DshIcons
import com.zmf.agent.uikit.icons.fileIconOf
import com.zmf.agent.uikit.theme.UiColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * 管理标签页的正文：「文件」。
 *
 * 结构为「内嵌路径条 + 逐级目录清单」：条目直接铺在页面底色上，不再各自套卡片条
 * （用户口径：条目间空距与卡片让整页显得拖沓）；路径条仿抽屉搜索框的细边框样式，
 * 与清单放进同一个 [LazyColumn]，随内容一起滚动、不吸顶。逐级导航替代表层树状展开，
 * 当前目录与跳转栈在 [DirNavState]；路径条点击跳级不换标签页，长按进编辑态。
 */
@Composable
internal fun WorkspaceManageBody(
    io: WorkspaceIo,
    nav: DirNavState,
    onOpenFile: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    // 工作区本身是外部地址（用户自选目录或 SAF 授权）：路径条首段直接显示真实地址，内部工作区仍写「工作区」
    val workspaceIsExternal = remember(io.displayRoot, io.isSaf) {
        io.isSaf || !isInternalWorkspacePath(context, io.displayRoot)
    }
    // 工作区以外的地址：路径条输入绝对路径后进入外部浏览，按普通文件系统 IO 列目录
    val externalRoot = nav.externalRoot
    val activeIo: WorkspaceIo = remember(io, externalRoot) {
        if (externalRoot == null) io else FileWorkspaceIo(File(externalRoot))
    }

    val entries = remember(nav.currentDir, nav.externalRoot, nav.reloadEpoch, activeIo) {
        mutableStateOf<List<WorkspaceEntry>?>(null)
    }
    val loadError = remember(nav.currentDir, nav.externalRoot, nav.reloadEpoch) { mutableStateOf<String?>(null) }
    LaunchedEffect(nav.currentDir, nav.externalRoot, nav.reloadEpoch, activeIo) {
        entries.value = null
        loadError.value = null
        val result = withContext(Dispatchers.IO) {
            runCatching { activeIo.list(nav.currentDir) }
        }
        result.onSuccess { entries.value = it }
        result.onFailure { loadError.value = it.message ?: "目录读取失败" }
    }

    // 进入新目录或切换外部根后回到列表顶部，避免沿用上一层的滚动位置
    val listState = rememberLazyListState()
    LaunchedEffect(nav.currentDir, nav.externalRoot) { listState.scrollToItem(0) }

    val shown = entries.value
        ?.sortedWith(
            compareByDescending<WorkspaceEntry> { it.isDirectory }
                .thenBy { it.name.lowercase(Locale.ROOT) }
        )
        ?.let { list ->
            val word = nav.filter
            if (word.isNullOrBlank()) list else list.filter { it.name.contains(word, ignoreCase = true) }
        }

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = 8.dp, bottom = 16.dp)
    ) {
        // 路径条是清单的第一项：不是独立条，随内容一起滚动
        item(key = "path") {
            PathBar(io = io, nav = nav, workspaceIsExternal = workspaceIsExternal)
        }

        // 编辑态路径留下的过滤词：单独一行说明，可一键取消
        val filter = nav.filter
        if (!filter.isNullOrBlank()) {
            item(key = "filter") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "按名称过滤：" + filter,
                        modifier = Modifier.weight(1f),
                        fontSize = 11.sp,
                        color = UiColors.subText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "取消",
                        modifier = Modifier
                            .saltRowClickable(RoundedCornerShape(8.dp)) { nav.filter = null }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        fontSize = 12.sp,
                        color = UiColors.accentFg
                    )
                }
            }
        }

        when {
            shown == null && loadError.value == null ->
                item(key = "hint") { ListHint(text = "正在读取目录") }
            loadError.value != null ->
                item(key = "hint") { ListHint(text = loadError.value.orEmpty()) }
            shown?.isEmpty() == true ->
                item(key = "hint") {
                    ListHint(text = if (nav.filter.isNullOrBlank()) "这个目录是空的" else "没有匹配这一名称的文件")
                }
            else -> items(shown.orEmpty(), key = { it.name }) { entry ->
                val rel = if (nav.currentDir.isEmpty()) entry.name else nav.currentDir + "/" + entry.name
                EntryRow(
                    entry = entry,
                    rel = rel,
                    onClick = {
                        if (entry.isDirectory) nav.enter(rel) else onOpenFile(activeIo.displayPath(rel))
                    }
                )
            }
        }
    }

    if (nav.searchOpen) {
        FileSearchPanel(
            io = activeIo,
            onDismiss = { nav.searchOpen = false },
            onOpen = { rel ->
                nav.searchOpen = false
                onOpenFile(activeIo.displayPath(rel))
            }
        )
    }
}

/**
 * 清单的一行：扁平铺在页面底色上，左类型图标、名称、行尾大小或进入提示。
 *
 * 不套卡片、不画分割线（用户口径：条目直接铺在页面上）；行热区为独立控件的 16dp 圆角。
 */
@Composable
private fun EntryRow(entry: WorkspaceEntry, rel: String, onClick: () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(shape)
            .saltRowClickable(shape, onClick = onClick)
            .heightIn(min = 44.dp)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (entry.isDirectory) DshIcons.Folder else fileIconOf(rel),
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = UiColors.subText
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = entry.name,
            modifier = Modifier.weight(1f),
            fontSize = 14.sp,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (entry.isDirectory) {
            Spacer(Modifier.width(8.dp))
            Text(
                text = "›",
                fontSize = 14.sp,
                color = UiColors.subText
            )
        } else if (entry.size >= 0) {
            Spacer(Modifier.width(8.dp))
            Text(
                text = exportSizeText(entry.size),
                fontSize = 11.sp,
                color = UiColors.subText
            )
        }
    }
}

/** 列表的中性提示行：加载中、读取失败与空目录共用。 */
@Composable
private fun ListHint(text: String) {
    Text(
        text = text,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 18.dp),
        fontSize = 13.sp,
        color = UiColors.subText
    )
}

/**
 * 内嵌路径条（不是独立卡片条，随清单滚动），两态：
 *
 * - 展示态：细边框圆角 8dp、无底色（与抽屉「搜索会话」同款）；内部工作区首段为「工作区」，
 *   外部工作区首段直接显示真实根路径。各段可点跳级，整条长按进编辑态；
 * - 编辑态：同一位置换成单行输入框，输入绝对路径提交，按「尾部是文件则只打开其所在文件夹」归一。
 */
@Composable
private fun PathBar(io: WorkspaceIo, nav: DirNavState, workspaceIsExternal: Boolean) {
    var editing by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }
    val shape = RoundedCornerShape(8.dp)
    val hairline = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f)

    // 编辑态优先消费返回键：先退出编辑态，再按一次才执行页面返回，两次返回之间不改变目录
    BackHandler(enabled = editing) { editing = false }

    fun draftPath(): String {
        return currentDisplayPath(io, nav)
    }

    // 长按路径条任意一段（含段文字本身）都进编辑态，而不是触发该段的跳转
    val enterEdit = { draft = draftPath(); editing = true }

    /**
     * 提交编辑内容：工作区内按工作区 IO 解析（兼容 SAF）；工作区以外的绝对路径进入外部浏览
     * （普通文件系统），由用户主动输入绝对地址触发；相对路径按当前根解析。
     */
    fun submit() {
        val raw = draft.trim().replace('\\', '/')
        editing = false
        if (raw.isEmpty()) return
        val absolute = raw.startsWith("/")
        val wsRoot = io.displayRoot
        val currentExt = nav.externalRoot
        val inWorkspace = absolute && wsRoot.isNotBlank() && isUnderAbsolute(raw, wsRoot)
        val inCurrentExt = absolute && currentExt != null && isUnderAbsolute(raw, currentExt)

        fun fileExists(root: String): (String) -> Boolean = { rel ->
            runCatching { File(root, rel).exists() }.getOrDefault(false)
        }
        fun fileIsDirectory(root: String): (String) -> Boolean = { rel ->
            runCatching { File(root, rel).isDirectory }.getOrDefault(false)
        }
        fun workspaceExists(rel: String): Boolean = runCatching { io.exists(rel) }.getOrDefault(false)
        fun workspaceIsDirectory(rel: String): Boolean = runCatching { io.isDirectory(rel) }.getOrDefault(false)

        val target: EnteredPath = when {
            // 1) 绝对路径落在工作区内：回工作区（兼容 SAF）
            inWorkspace -> resolveEnteredPath(wsRoot, raw, ::workspaceExists, ::workspaceIsDirectory)
            // 2) 绝对路径落在当前外部根内
            inCurrentExt -> resolveEnteredPath(currentExt!!, raw, fileExists(currentExt), fileIsDirectory(currentExt))
            // 3) 工作区以外的绝对路径：进入外部浏览
            absolute -> resolveExternalPath(
                input = raw,
                exists = { abs -> runCatching { File(abs).exists() }.getOrDefault(false) },
                isDirectory = { abs -> runCatching { File(abs).isDirectory }.getOrDefault(false) }
            )
            // 4) 外部根内的相对路径
            currentExt != null -> resolveEnteredPath(currentExt, raw, fileExists(currentExt), fileIsDirectory(currentExt))
            // 5) 工作区内的相对路径
            else -> resolveEnteredPath(wsRoot, raw, ::workspaceExists, ::workspaceIsDirectory)
        }
        if (!target.valid) {
            NoticeCenter.info("目录不存在，无法跳转")
            return
        }
        when {
            inWorkspace -> nav.jumpWorkspace(target.dirRel, target.filter)
            target.externalRoot != null -> nav.jumpExternal(target.externalRoot, target.filter)
            else -> nav.jump(target.dirRel, target.filter)
        }
    }

    if (editing) {
        val focusRequester = remember { FocusRequester() }
        LaunchedEffect(Unit) { focusRequester.requestFocus() }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 32.dp)
                    .clip(shape)
                    .border(0.5.dp, hairline, shape)
                    .padding(start = 10.dp, end = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                BasicTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    modifier = Modifier
                        .weight(1f)
                        .focusRequester(focusRequester),
                    singleLine = true,
                    textStyle = TextStyle(fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(UiColors.accentFg),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() })
                )
                // 确认与取消用抽屉里同款按钮：✕ 退出编辑，✓ 提交跳转
                Text(
                    text = "✕",
                    modifier = Modifier
                        .saltRowClickable(RoundedCornerShape(6.dp)) { editing = false }
                        .padding(horizontal = 7.dp, vertical = 6.dp),
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                )
                Text(
                    text = "✓",
                    modifier = Modifier
                        .saltRowClickable(RoundedCornerShape(6.dp)) { submit() }
                        .padding(horizontal = 7.dp, vertical = 6.dp),
                    fontSize = 18.sp,
                    color = UiColors.accentFg
                )
            }
        }
    } else {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 32.dp)
                    .clip(shape)
                    .border(0.5.dp, hairline, shape)
                    // 整条长按进编辑态；各段的点击由段自己消费，长按落在条上（抬起不触发段跳转）
                    .saltRowClickable(
                        shape,
                        onLongClick = {
                            draft = draftPath()
                            editing = true
                        }
                    ) {}
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 根段：外部浏览显示外部根；工作区是内部地址写「工作区」，是外部地址直接显示真实根路径
                val ext = nav.externalRoot
                val rootLabel = when {
                    ext != null -> ext.trimEnd('/').ifEmpty { "/" }
                    workspaceIsExternal -> io.displayRoot.trimEnd('/').ifEmpty { "工作区" }
                    else -> "工作区"
                }
                PathSegment(
                    label = rootLabel,
                    onClick = { if (ext != null) nav.jump("", null) else nav.jumpWorkspace("", null) },
                    onLongClick = enterEdit
                )
                val segments = nav.currentDir.split('/').filter { it.isNotEmpty() }
                var prefix = ""
                segments.forEachIndexed { index, segment ->
                    PathSegment(label = "/", onClick = {})
                    prefix = if (index == 0) segment else prefix + "/" + segment
                    val target = prefix
                    PathSegment(label = segment, onClick = { nav.jump(target, null) }, onLongClick = enterEdit)
                }
            }
        }
    }
}

/** 判断 [abs] 是否等于 [root] 或位于它之下（均按绝对路径归一，忽略尾部斜杠）。 */
private fun isUnderAbsolute(abs: String, root: String): Boolean {
    val a = abs.trim().replace('\\', '/').trimEnd('/').ifEmpty { "/" }
    val r = root.trim().replace('\\', '/').trimEnd('/').ifEmpty { "/" }
    if (r == "/") return a.startsWith("/")
    return a == r || a.startsWith("$r/")
}

/** 内部工作区：根落在 App 自己的私有目录（默认工作区与私有存储单元）之下。 */
private fun isInternalWorkspacePath(context: android.content.Context, displayRoot: String): Boolean {
    if (displayRoot.isBlank()) return false
    val root = displayRoot.replace('\\', '/').trimEnd('/')
    val candidates = listOfNotNull(
        context.filesDir?.absolutePath,
        context.getExternalFilesDir(null)?.absolutePath
    ).map { it.replace('\\', '/').trimEnd('/') }
    return candidates.any { root == it || root.startsWith(it + "/") }
}

/** 路径条的一段：目录名可点跳级、可长按进编辑态；分隔符只作展示，不占热区。 */
@Composable
private fun PathSegment(label: String, onClick: () -> Unit, onLongClick: (() -> Unit)? = null) {
    if (label.isEmpty()) return
    if (label == "/") {
        Text(
            text = "/",
            modifier = Modifier.padding(horizontal = 2.dp),
            fontSize = 12.sp,
            color = UiColors.subText,
            maxLines = 1,
            softWrap = false
        )
        return
    }
    Text(
        text = label,
        modifier = Modifier
            .saltRowClickable(RoundedCornerShape(6.dp), onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 4.dp, vertical = 2.dp),
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        color = UiColors.accentFg,
        maxLines = 1,
        softWrap = false
    )
}

/**
 * 「搜索文件」面板：按名称在工作区内递归匹配（忽略大小写），点结果即打开文件预览标签页。
 *
 * DSH 的搜索在导航搜索框里（`FileNavigator.tsx:474-516`），按口径放到管理页顶栏；
 * 扫描有层数、条目与命中数三重上限，避免大工作区把 IO 线程占满。
 */
@Composable
private fun FileSearchPanel(
    io: WorkspaceIo,
    onDismiss: () -> Unit,
    onOpen: (String) -> Unit
) {
    var query by remember { mutableStateOf("") }
    var hits by remember { mutableStateOf<List<String>?>(null) }
    var searching by remember { mutableStateOf(false) }

    LaunchedEffect(query) {
        val word = query.trim()
        if (word.isEmpty()) {
            hits = null
            searching = false
            return@LaunchedEffect
        }
        searching = true
        hits = searchWorkspaceByName(io, word)
        searching = false
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.40f))
            .saltRowClickable(RoundedCornerShape(1.dp), onClick = onDismiss),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "搜索文件",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.size(10.dp))
                TextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth().blockHorizontalSwipeInField(),
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodySmall.copy(color = MaterialTheme.colorScheme.onSurface),
                    placeholder = { Text(text = "输入名称的一部分", fontSize = 13.sp, color = UiColors.subText) }
                )
                Spacer(Modifier.size(8.dp))
                val result = hits
                when {
                    query.trim().isEmpty() -> Unit
                    searching -> SearchHint("正在搜索")
                    result != null && result.isEmpty() -> SearchHint("没有匹配的文件")
                    result != null -> {
                        LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                            items(result, key = { it }) { rel ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .saltRowClickable(RoundedCornerShape(8.dp)) { onOpen(rel) }
                                        .padding(horizontal = 8.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = fileIconOf(rel),
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = UiColors.subText
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = rel,
                                        modifier = Modifier.weight(1f),
                                        fontSize = 13.sp,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                        if (result.size >= SEARCH_HIT_LIMIT) {
                            Text(
                                text = "命中已达上限，请缩小关键词后重试",
                                fontSize = 11.sp,
                                color = UiColors.subText,
                                modifier = Modifier.padding(top = 6.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchHint(text: String) {
    Text(
        text = text,
        fontSize = 12.sp,
        color = UiColors.subText,
        modifier = Modifier.padding(vertical = 8.dp)
    )
}

/** 递归按名称匹配；宽度优先，层数、访问条目数与命中数都封顶。 */
private suspend fun searchWorkspaceByName(io: WorkspaceIo, word: String): List<String> =
    withContext(Dispatchers.IO) {
        val hits = mutableListOf<String>()
        val queue = ArrayDeque<Pair<String, Int>>()
        queue.add("" to 0)
        var visited = 0
        while (queue.isNotEmpty() && hits.size < SEARCH_HIT_LIMIT && visited < SEARCH_VISIT_LIMIT) {
            val (rel, depth) = queue.removeFirst()
            visited++
            val children = runCatching { io.list(rel) }.getOrDefault(emptyList())
            for (entry in children) {
                val childRel = if (rel.isEmpty()) entry.name else rel + "/" + entry.name
                if (entry.isDirectory) {
                    if (depth < SEARCH_DEPTH_LIMIT) queue.add(childRel to depth + 1)
                } else if (entry.name.contains(word, ignoreCase = true)) {
                    hits.add(childRel)
                    if (hits.size >= SEARCH_HIT_LIMIT) break
                }
            }
        }
        hits
    }

/** 搜索命中上限：与 DSH 的截断口径同向，够用且不会拖慢界面。 */
private const val SEARCH_HIT_LIMIT = 100

/** 单次搜索访问的目录数上限。 */
private const val SEARCH_VISIT_LIMIT = 3000

/** 递归层数上限。 */
private const val SEARCH_DEPTH_LIMIT = 10
