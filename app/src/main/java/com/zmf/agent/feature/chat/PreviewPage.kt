package com.zmf.agent.feature.chat

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.zmf.agent.core.log.FileLog
import com.zmf.agent.core.model.FileKind
import com.zmf.agent.core.model.FileKinds
import com.zmf.agent.core.store.WorkspaceIo
import com.zmf.agent.uikit.common.NoticeCenter
import com.zmf.agent.uikit.common.SaltMenuPopover
import com.zmf.agent.uikit.common.SaltMenuRow
import com.zmf.agent.uikit.common.TopIconButton
import com.zmf.agent.uikit.common.blockTapsOnly
import com.zmf.agent.uikit.glass.GlassScaffold
import com.zmf.agent.uikit.glass.LocalGlassContentTopInset
import com.zmf.agent.uikit.icons.DshIcons
import com.zmf.agent.uikit.theme.UiColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import kotlin.math.abs

/**
 * 预览页：顶栏 + 标签条 + 正文，与「计划」「浏览」同一套交互与层级。
 *
 * 标签条装两类标签：用户点开过的文件标签，与承载工作区逐级目录导航的「管理」标签页
 * （由控制台或标签区加号打开），按打开顺序排列，可切换、可关闭。没有管理页时关掉最后一个
 * 文件标签页会自动打开管理页；关掉管理页且再无文件标签时才退回主页，顶栏入口随之消失。
 * 右上角动作随场景变化：管理页＝重新读取 / 搜索文件 / 转发，文件页＝刷新 / 转发。
 * 产物全集不在这里——它在每一轮的回复末尾。
 */
@Composable
internal fun PreviewPage(
    io: WorkspaceIo,
    entryToken: Any? = null,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val tabs = PreviewTabs.tabs
    val active = PreviewTabs.active
    val scope = rememberCoroutineScope()
    // 每个标签的正文状态（滚动位置、已展开的 PDF 页）各自保存：切回来仍在原处
    val holder = rememberSaveableStateHolder()

    // 管理标签页的目录导航状态按会话各一份：进入页面即对准当前会话，
    // 标签条、正文与顶栏动作都从这一份取当前目录与跳转栈
    FileBrowserState.switchTo(PreviewTabs.ownerSessionId)
    val nav = FileBrowserState.currentOrNew()

    // 顶栏随滑动收起（与 via 同一套判定）：一次手势结束时看竖直位移，
    // 超过 36dp 且以竖直为主才切换——上移收起，下移展开；轻触正文任意位置直接唤出。
    var headerVisible by remember { mutableStateOf(true) }
    val swipeThreshold = with(LocalDensity.current) { 36.dp.toPx() }
    val tapSlop = with(LocalDensity.current) { 8.dp.toPx() }
    // 切换标签回到展开：新标签的阅读位置与上一份无关
    LaunchedEffect(active?.path) { headerVisible = true }
    // 顶栏「更多」面板：按钮锚点（窗口坐标）与开关，按场景各一份菜单
    var moreOpen by remember { mutableStateOf(false) }
    var moreAnchor by remember { mutableStateOf<Rect?>(null) }

    /** docx 正文由 WebView 自己滚动，竖滑判定在它的 View 层完成；true 表示应收起顶栏。 */
    fun onWebHide(hide: Boolean) {
        headerVisible = !hide
    }

    // 最后一条标签被关掉：这一页已无内容，退回主页。
    // 关文件标签的连带（无管理页时自动开管理页）在 PreviewTabs.close 内完成，
    // 因此清单变空只剩「关掉管理页且再无文件标签」这一条路径
    LaunchedEffect(tabs.size) {
        if (tabs.isEmpty()) onBack()
    }

    Surface(
        modifier = Modifier
            .fillMaxSize()
            .blockTapsOnly(),
        color = MaterialTheme.colorScheme.background
    ) {
        val version = PreviewTabs.versionOf(active?.path)
        // 版本进键：文件被改写后重新取一次来源，正文随之重读；管理页没有文件正文，来源置空
        val source = remember(active?.path, version, io.displayRoot, io.isSaf) {
            active?.takeIf { !it.manage }?.let { previewSourceOf(io, it.path) }
        }
        // 本次进入页面后改过的文件：只留一行说明，不打断阅读
        var refreshed by remember { mutableStateOf(emptySet<String>()) }
        // PDF 的页码：按标签记，交叉淡化期间上一份正文仍能读到自己那一份
        val pdfPages = remember { mutableStateMapOf<String, Pair<Int, Int>>() }
        LaunchedEffect(active?.path, source?.version) {
            val path = active?.path ?: return@LaunchedEffect
            if (active?.manage == true) return@LaunchedEffect
            if (PreviewTabs.observe(path, source?.version ?: 0L)) refreshed = refreshed + path
        }

        // 与设置页同一套骨架：顶栏画在玻璃带上、正文铺满整页从带下开始。
        // 顶栏仍是可收起的那个（[HideableHeader]）：它的实测高就是带高，收起时带高随之归零。
        GlassScaffold(
            modifier = Modifier.fillMaxSize(),
            header = {
                // 自带底色关掉：带区要透出后面的玻璃面，否则玻璃被这层不透明底色盖掉
                HideableHeader(visible = headerVisible, opaque = false) {
                    TabHeaderRow(
                        items = tabs.map {
                            TabStripItem(
                                key = it.path,
                                // 文件侧的管理标签页用户口径叫「文件」（web 侧叫「新标签页」）
                                label = if (it.manage) "文件" else FileKinds.nameOf(it.path)
                            )
                        },
                        selectedKey = active?.path,
                        onSelect = { path -> PreviewTabs.activate(path) },
                        onClose = { path -> PreviewTabs.close(path) },
                        onBack = onBack,
                        entryToken = entryToken,
                        // 标签区加号：打开（或聚焦）管理标签页；已在「文件」页时不再画（无处可去）
                        onAddTab = if (active?.manage == true) null else { { PreviewTabs.openManage() } }
                    ) {
                        // 右上角按钮按场景显隐（不置灰）：紧凑 32dp 图标，给标签条让出宽度。
                        // 管理页＝搜索 + 更多（重新读取 / 转发当前目录）；文件页＝分享 + 更多（刷新）
                        if (active?.manage == true) {
                            TopIconButton(
                                icon = DshIcons.Search,
                                contentDescription = "搜索文件",
                                size = 32.dp,
                                onClick = { nav.searchOpen = true }
                            )
                            Box(
                                modifier = Modifier.onGloballyPositioned { coords ->
                                    moreAnchor = coords.boundsInRoot()
                                }
                            ) {
                                TopIconButton(
                                    icon = DshIcons.More,
                                    contentDescription = "更多操作",
                                    size = 32.dp,
                                    onClick = { moreOpen = true }
                                )
                            }
                            moreAnchor?.let { anchor ->
                                if (moreOpen) {
                                    SaltMenuPopover(anchor = anchor, onDismiss = { moreOpen = false }) {
                                        SaltMenuRow("重新读取") {
                                            moreOpen = false
                                            nav.reloadEpoch++
                                            PreviewTabs.refreshAll()
                                        }
                                        SaltMenuRow("转发当前目录") {
                                            moreOpen = false
                                            scope.launch {
                                                shareDirectoryPath(context, currentDisplayPath(io, nav))
                                            }
                                        }
                                    }
                                }
                            }
                        } else {
                            // 分享：md、pdf、docx、图片、打不开的格式一律同一位置；文件已不存在时不给这个入口
                            if (source != null && source.exists) {
                                TopIconButton(
                                    icon = DshIcons.Share,
                                    contentDescription = "分享",
                                    size = 32.dp,
                                    onClick = {
                                        // 缓存副本可能是几十兆，放到后台线程，避免点击时卡住界面
                                        scope.launch {
                                            when (shareExternally(context, source)) {
                                                ShareResult.SHARED -> Unit
                                                ShareResult.NO_RECEIVER ->
                                                    NoticeCenter.info("系统内没有可接收该文件的应用")
                                                ShareResult.FAILED ->
                                                    NoticeCenter.info("无法准备分享所需的文件副本，请重试")
                                            }
                                        }
                                    }
                                )
                            }
                            Box(
                                modifier = Modifier.onGloballyPositioned { coords ->
                                    moreAnchor = coords.boundsInRoot()
                                }
                            ) {
                                TopIconButton(
                                    icon = DshIcons.More,
                                    contentDescription = "更多操作",
                                    size = 32.dp,
                                    onClick = { moreOpen = true }
                                )
                            }
                            moreAnchor?.let { anchor ->
                                if (moreOpen) {
                                    SaltMenuPopover(anchor = anchor, onDismiss = { moreOpen = false }) {
                                        SaltMenuRow("刷新") {
                                            moreOpen = false
                                            active?.path?.let { PreviewTabs.refresh(it) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        ) {
            if (active == null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(top = LocalGlassContentTopInset.current),
                    contentAlignment = Alignment.Center
                ) {
                    Text(text = "没有打开的预览", fontSize = 14.sp, color = UiColors.subText)
                }
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        // 顶距让过玻璃带；手势只覆盖带下正文，与顶栏占位时一致
                        .padding(top = LocalGlassContentTopInset.current)
                        // 顶栏显隐与轻触唤出共用一次手势：只读位移、不消费事件，正文照常滚动与点击
                        .pointerInput(swipeThreshold, tapSlop) {
                            awaitEachGesture {
                                val down = awaitFirstDown(
                                    requireUnconsumed = false,
                                    pass = PointerEventPass.Initial
                                )
                                var lastX = down.position.x
                                var lastY = down.position.y
                                var dx = 0f
                                var dy = 0f
                                var multiTouch = false
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    if (event.changes.count { it.pressed } > 1) multiTouch = true
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    dx += change.position.x - lastX
                                    dy += change.position.y - lastY
                                    lastX = change.position.x
                                    lastY = change.position.y
                                    if (!change.pressed) break
                                }
                                if (multiTouch) return@awaitEachGesture
                                when {
                                    // 竖直且够长：上移收起、下移展开
                                    abs(dy) > swipeThreshold && abs(dy) > abs(dx) -> headerVisible = dy >= 0f
                                    // 轻触：收起状态下点正文即唤出顶栏
                                    abs(dx) < tapSlop && abs(dy) < tapSlop -> headerVisible = true
                                }
                            }
                        }
                ) {
                    // 正文区交叉淡化：与「计划」页同一套过渡，切标签时下方不再硬切
                    //
                    // 过渡目标取路径而不是标签对象：同一路径换新实例（文件被改写、标签刷新）时，
                    // 以对象为目标会同时组合新旧两份，而保存键同为该路径，SaveableStateProvider
                    // 会抛「Key … was used multiple times」。以路径为目标则原地更新、不触发过渡。
                    AnimatedContent(
                        targetState = active.path,
                        transitionSpec = { tabContentTransform() },
                        modifier = Modifier.fillMaxSize(),
                        label = "preview-body"
                    ) { path ->
                        val tab = tabs.firstOrNull { it.path == path } ?: return@AnimatedContent
                        // 标签身份即状态键：切换时各自的位置与展开情况跟着走，切回来接在原处
                        holder.SaveableStateProvider(tab.path) {
                            key(tab.path) {
                                if (tab.manage) {
                                    // 管理标签页：工作区逐级目录导航（路径条 + 目录列表 + 搜索）
                                    WorkspaceManageBody(
                                        io = io,
                                        nav = nav,
                                        onOpenFile = { absolute -> PreviewTabs.open(absolute) },
                                        modifier = Modifier.fillMaxSize()
                                    )
                                } else {
                                    val tabVersion = PreviewTabs.versionOf(tab.path)
                                    val tabSource = remember(tab.path, tabVersion, io.displayRoot, io.isSaf) {
                                        previewSourceOf(io, tab.path)
                                    }
                                    Column(modifier = Modifier.fillMaxSize()) {
                                        val pages = pdfPages[tab.path]
                                        val pageText = if (tabSource.kind == FileKind.PDF && pages != null && pages.second > 0) {
                                            " · 第 " + (pages.first + 1) + " / " + pages.second + " 页"
                                        } else {
                                            ""
                                        }
                                        PreviewFileHeader(tabSource, pageText)
                                        if (refreshed.contains(tab.path) && tabSource.exists) {
                                            Text(
                                                text = "文件已更新",
                                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 2.dp),
                                                fontSize = 11.sp,
                                                color = UiColors.subText
                                            )
                                        }
                                        PreviewBody(
                                            source = tabSource,
                                            modifier = Modifier.weight(1f).fillMaxWidth(),
                                            onPdfPage = { page, total -> pdfPages[tab.path] = page to total },
                                            onWebHide = { hide -> onWebHide(hide) }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 单个文件的正文：按类别派发，打不开或超限时落到统一空态。 */
@Composable
private fun PreviewBody(
    source: PreviewSource,
    modifier: Modifier = Modifier,
    onPdfPage: ((Int, Int) -> Unit)? = null,
    /** docx 由 WebView 滚动，方向由它上报给顶栏显隐。 */
    onWebHide: ((Boolean) -> Unit)? = null
) {
    when {
        !source.exists -> PreviewNotice(
            title = "文件已不存在",
            detail = "它可能已被删除或移动，请回到会话确认。",
            modifier = modifier
        )
        source.kind == FileKind.PDF -> PdfBody(source, modifier, onPdfPage)
        source.kind == FileKind.IMAGE -> ImageBody(source, modifier)
        source.kind == FileKind.VIDEO -> PreviewNotice(
            title = "本应用没有内置播放器",
            detail = "点击右上角的分享按钮，选择一个能播放它的应用。",
            modifier = modifier
        )
        source.kind == FileKind.DOCX -> DocxBody(source, modifier, onWebHide)
        source.kind == FileKind.MARKDOWN -> TextBody(source, markdown = true, modifier = modifier)
        source.kind == FileKind.CODE -> TextBody(source, markdown = false, modifier = modifier)
        source.kind == FileKind.TEXT -> TextBody(source, markdown = false, modifier = modifier)
        else -> PreviewNotice(
            title = "该格式暂不支持预览",
            detail = "点击右上角的分享按钮，交给能打开它的应用查看。",
            modifier = modifier
        )
    }
}

/** 文件信息 + 一行说明：空态只讲清是什么情况、下一步去哪里看，不引导用户在终端内操作。 */
@Composable
internal fun PreviewNotice(title: String, detail: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(horizontal = 24.dp, vertical = 28.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(text = title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onBackground)
        Text(text = detail, fontSize = 13.sp, color = UiColors.subText, lineHeight = 19.sp)
    }
}

/**
 * 正文顶部的文件说明：文件名 + 类型／大小／目录。
 */
@Composable
private fun PreviewFileHeader(source: PreviewSource, pageText: String) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp)) {
        Text(
            text = source.name,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (source.exists) {
            Text(
                text = fileSubtitle(source) + pageText,
                fontSize = 11.sp,
                color = UiColors.subText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** 顶栏副标题：类型 + 大小，路径过长时只留末段目录。 */
private fun fileSubtitle(source: PreviewSource): String {
    val size = if (source.size > 0) " · " + exportSizeText(source.size) else ""
    val parent = source.path.substringBeforeLast('/', "").substringAfterLast('/')
    val where = if (parent.isEmpty()) "" else " · " + parent
    return FileKinds.label(source.kind) + size + where
}

// ---- 文件来源与外部打开 ----

/** 预览所需的最小信息：怎么读、多大、能不能在本机按 File 打开。 */
internal class PreviewSource(
    val path: String,
    val name: String,
    val kind: FileKind,
    val size: Long,
    /** 长度与修改时间合成的版本；文件被改写后与上一次记录不一致。 */
    val version: Long,
    val exists: Boolean,
    val open: () -> InputStream,
    /** 可直接交给 PdfRenderer / Intent 的本地文件；SAF 目录下为 null。 */
    val localFile: File?
)

/** 把绝对路径映射成读取入口：工作区内的走 [io]（兼容 SAF），工作区外按普通文件读。 */
internal fun previewSourceOf(io: WorkspaceIo, path: String): PreviewSource {
    val file = File(path)
    val rel = runCatching { io.relativePathOf(file) }.getOrNull()
    val kind = FileKinds.of(path)
    val inWorkspace = rel != null
    val exists = if (rel != null) io.exists(rel) && !io.isDirectory(rel) else file.isFile
    val size = if (rel != null) io.size(rel) else runCatching { file.length() }.getOrDefault(-1L)
    // SAF 目录没有可靠的修改时间，退化为「长度」单一判据
    val modified = if (io.isSaf) 0L else runCatching { file.lastModified() }.getOrDefault(0L)
    val open: () -> InputStream = if (rel != null) {
        { io.openStream(rel) }
    } else {
        { file.inputStream() }
    }
    val local = when {
        !inWorkspace -> file.takeIf { it.isFile }
        io.isSaf -> null
        else -> file.takeIf { it.isFile }
    }
    return PreviewSource(
        path = path,
        name = FileKinds.nameOf(path),
        kind = kind,
        size = size,
        version = size * 31L + modified,
        exists = exists,
        open = open,
        localFile = local
    )
}

/**
 * 分享给其他应用：唤起系统分享面板，由用户自己选接收方。
 *
 * 为什么不再用 `ACTION_VIEW`：它把文件交给「该类型的默认打开方式」，用户想换一个应用只能去系统设置里
 * 改默认应用——而那会连带改掉所有同类型文件的打开方式。`.ps1`、`.json` 这类也没有现成的默认应用，
 * 点按后直接落到「无法打开」。分享面板只解决「这一次给谁」，不改系统的默认设置。
 *
 * 外发的永远是缓存副本，从不直接给外部应用原始文件：
 * - targetSdk 28 下 `file://` 会被系统直接拒掉，只能走 FileProvider；
 * - 副本与源文件解耦，外部应用改内容不会动到工作区里的原件；
 * - FileProvider 只授权 `cache/preview-out`（见 `res/xml/file_paths.xml`），
 *   工作区与 `filesDir` 不对任何应用开口子。
 */
internal suspend fun shareExternally(context: Context, source: PreviewSource): ShareResult {
    val file = withContext(Dispatchers.IO) { stageForExternalOpen(context, source) }
        ?: return ShareResult.FAILED
    val uri = runCatching {
        FileProvider.getUriForFile(context, context.packageName + ".files", file)
    }.getOrElse { e ->
        FileLog.log("preview", "分享失败：无法为副本取到授权地址（" + (e.message ?: e.javaClass.simpleName) + "）")
        return ShareResult.FAILED
    }
    val mime = mimeOf(source.kind, source.name)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = mime
        putExtra(Intent.EXTRA_STREAM, uri)
        // 部分 ROM 靠 ClipData 传播读授权：只写 EXTRA_STREAM 时接收方拿到地址却读不到内容
        clipData = ClipData.newUri(context.contentResolver, source.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    // 面板本身也带读授权：部分系统在 createChooser 外壳上重新组装 Intent，只在内层加旗标会丢
    val chooser = Intent.createChooser(send, "分享文件").apply {
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return try {
        context.startActivity(chooser)
        ShareResult.SHARED
    } catch (e: ActivityNotFoundException) {
        FileLog.log("preview", "分享失败：系统内没有可接收 " + mime + " 的应用（" + source.name + "）")
        ShareResult.NO_RECEIVER
    } catch (e: Exception) {
        FileLog.log("preview", "分享失败：" + source.name + "（" + (e.message ?: e.javaClass.simpleName) + "）")
        ShareResult.FAILED
    }
}

/** 一次外发的结果：只有失败的两类才需要告诉用户，且失败原因不同、下一步也不同。 */
internal enum class ShareResult {
    /** 已交给系统面板。 */
    SHARED,

    /** 系统里没有声明可接收该类型的应用。 */
    NO_RECEIVER,

    /** 副本没做出来，或取授权地址失败。 */
    FAILED
}

/**
 * 管理页的「转发」：目录没法作为文件交给外部应用，改为把当前目录的绝对路径以文本发出。
 *
 * 这是 DSH「在文件资源管理器中打开」的我方替代（调研汇总偏离项 #6——DSH 的桌面菜单族没有对应物），
 * 转发的对象由「文件」扩展到「目录位置」：接收方可以拿路径去文件管理器或会话里继续操作。
 */
internal fun shareDirectoryPath(context: Context, path: String) {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, path)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        context.startActivity(Intent.createChooser(send, "转发目录路径"))
    } catch (e: Exception) {
        FileLog.log("preview", "转发目录路径失败：" + (e.message ?: e.javaClass.simpleName))
        NoticeCenter.info("系统内没有可接收该路径的应用")
    }
}

/**
 * 把预览内容复制到 `cache/preview-out/`，返回副本。
 *
 * 文件名带序号：同一份文件反复外发时不覆盖上一次的副本，避免外部应用读到一半被截断。
 * 复制前清理一小时前的旧副本，缓存目录不会无限增长。
 */
private fun stageForExternalOpen(context: Context, source: PreviewSource): File? = runCatching {
    val dir = File(context.cacheDir, "preview-out").apply { mkdirs() }
    val cutoff = System.currentTimeMillis() - PREVIEW_OUT_KEEP_MS
    dir.listFiles()?.forEach { old -> if (old.lastModified() < cutoff) old.delete() }
    val target = uniqueOutFile(dir, source.name)
    source.open().use { input -> target.outputStream().use { output -> input.copyTo(output) } }
    target
}.getOrNull()

/** 目录内重名时加序号，保留扩展名：`报告-1.pdf`、`报告-2.pdf`…… */
private fun uniqueOutFile(dir: File, name: String): File {
    val safe = name.replace('/', '_').replace('\\', '_').ifEmpty { "preview" }
    if (!File(dir, safe).exists()) return File(dir, safe)
    val dot = safe.lastIndexOf('.')
    val base = if (dot > 0) safe.substring(0, dot) else safe
    val ext = if (dot > 0) safe.substring(dot) else ""
    var index = 1
    while (true) {
        val candidate = File(dir, base + "-" + index + ext)
        if (!candidate.exists()) return candidate
        index++
    }
}

/** 缓存副本保留一小时：够外部应用读完，又不至于把缓存堆成仓库。 */
private const val PREVIEW_OUT_KEEP_MS = 60L * 60L * 1000L

/**
 * 分享时声明的类型。
 *
 * 取「尽量宽」而不是「尽量准」：分享面板按类型筛选候选应用，声明一个过窄的类型会把本来能接的应用
 * 挡在面板外（只接收应用类通配的文件管理器不会出现在纯文本的候选里）。
 * 因此只在能确定、且该类型确实通行时给精确类型；脚本与源码、旧版 Office、压缩包与未知后缀
 * 一律回落 `application/octet-stream`：它按「二进制文件」匹配，文件管理器与通讯类应用都能收到。
 * 判据是 `.ps1`、`.json`、`.log` 这类在面板里至少能选到文件管理器与通讯类应用。
 */
private fun mimeOf(kind: FileKind, name: String): String {
    val suffix = FileKinds.suffixOf(name)
    return when (kind) {
        FileKind.PDF -> "application/pdf"
        FileKind.IMAGE -> when (suffix) {
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "bmp" -> "image/bmp"
            else -> "image/jpeg"
        }
        FileKind.MARKDOWN, FileKind.TEXT -> "text/plain"
        FileKind.VIDEO -> when (suffix) {
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            "mov" -> "video/quicktime"
            "3gp" -> "video/3gpp"
            "m4v" -> "video/x-m4v"
            "avi" -> "video/x-msvideo"
            else -> "video/mp4"
        }
        FileKind.DOCX -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        // 只对 zip 声明压缩包类型：rar、7z、apk 等没有通行到可以当公共类型的取值
        FileKind.ARCHIVE -> if (suffix == "zip") "application/zip" else MIME_OCTET_STREAM
        FileKind.CODE, FileKind.OFFICE_OTHER, FileKind.OTHER -> MIME_OCTET_STREAM
    }
}

/** 类型不确定时的统一声明：按二进制文件匹配，接收方范围最宽。 */
private const val MIME_OCTET_STREAM = "application/octet-stream"
