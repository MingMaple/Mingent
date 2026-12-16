package com.zmf.agent.feature.chat

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.InputMethodManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.zmf.agent.uikit.common.AgentOpBanner
import com.zmf.agent.uikit.common.NoticeCenter
import com.zmf.agent.uikit.common.SaltMenuPopover
import com.zmf.agent.uikit.common.SaltMenuRow
import com.zmf.agent.uikit.common.TopIconButton
import com.zmf.agent.uikit.common.blockTapsOnly
import com.zmf.agent.uikit.common.noticeName
import com.zmf.agent.uikit.icons.DshIcons
import com.zmf.agent.uikit.theme.UiColors
import com.zmf.agent.uikit.theme.isDarkSurface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.conflate
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 全屏浏览页：真浏览器、多标签，逻辑与计划页对齐。
 *
 * 布局是一行顶栏加正文：
 *   ← 返回来路（**不关网页**；从预览页进来时回预览页，从主页进来时回主页）｜一个地址一枚标签，点击标签切换（已切走的页面不重载、登录态不丢失），
 *   点击 × 才真正关闭｜⟳ 刷新｜↗ 用系统默认浏览器打开当前页。
 *   选中标签的文本即当前页面标题，标签多时左右滑动，与计划页的计划条共用同一套手势（[blockHorizontalAtEdge]）。
 *
 * 为什么 AndroidView 的 onRelease 为空：Compose 将该页从窗口摘下时，默认行为会
 * 一并销毁 WebView；而约定是「返回不关闭网页」，因此此处禁止销毁，仅使壳与窗口脱钩。
 * 真正销毁仅在用户点击 × 关闭标签时发生。
 */
@Composable
fun BrowserPage(entryToken: Any? = null, onBack: () -> Unit) {
    val tabs = BrowserState.visibleTabs
    val active = BrowserState.active
    val context = LocalContext.current

    // 网页控制端口的装配引用计数：离开本页只减计数，不再解除租赁与丢弃排队命令
    // （契约决定：端口生命周期脱离页面装配，静默占用不随页面进出销毁）。
    // 离开时同时拆除视频全屏 view：全屏容器挂在宿主 decorView 上，不随组合消失，
    // 不拆会在别的页面顶上留一块黑底播放器（全屏只属于浏览页）
    DisposableEffect(Unit) {
        BrowserAutomation.attach()
        onDispose {
            // 配置变化（旋转等）会让组合整体重建，这一次 onDispose 不是「离开浏览页」：
            // 照旧拆全屏会导致「点了全屏只转屏、画面回网页」。时间窗内跳过，
            // 全屏容器仍挂在 Activity 的 decor 上，旋转后继续可用。
            val sinceConfig = android.os.SystemClock.uptimeMillis() - com.zmf.agent.app.MainActivity.lastConfigChangeAt
            if (sinceConfig > 1500L) BrowserHolder.exitWebFullscreen()
            BrowserAutomation.detach()
        }
    }

    // 可见的最后一个标签被关闭：该页已无用户可见内容，直接返回主页（顶栏网页图标随之消失）。
    // 静默占用的标签不算：助手在后台操作时用户看不到它们；
    // 关掉普通 web 标签后自动补开管理页的连带在 BrowserHolder.close 内完成。
    LaunchedEffect(tabs.size) {
        if (tabs.isEmpty()) onBack()
    }

    // 顶栏随滑动收起／展开（与 via 同一套判定）：一次手势结束时看竖直位移，
    // 超过 36dp 且以竖直为主才切换——手指上移收起，下移展开。
    // 不读 WebView 的 scrollY（页面滚动由渲染进程完成），也不在滑动过程中连续跟手：
    // 手势只读取位移，页面滚动照旧交给 WebView。
    var headerVisible by remember(active?.id) { mutableStateOf(true) }

    // 只读只作用于被助手操作的标签：其余标签的点击、跳转与聚焦不受影响
    val readOnlyIds = BrowserHolder.agentReadOnlyIds
    val readOnly = active?.id?.let { it in readOnlyIds } == true

    DisposableEffect(active?.id, readOnly) {
        val web = active?.web ?: return@DisposableEffect onDispose { }
        installTouchGuard(web, readOnly) { hide -> headerVisible = !hide }
        onDispose { web.setOnTouchListener(null) }
    }

    // 进入只读：先让页面失焦并收起输入法，避免残留光标、选区与键盘
    LaunchedEffect(active?.id, readOnly) {
        val web = active?.web ?: return@LaunchedEffect
        if (!readOnly) return@LaunchedEffect
        web.evaluateJavascript(BLUR_SCRIPT, null)
        web.clearFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(web.windowToken, 0)
    }

    // 网页配色跟随 App 的深浅色：页内切换主题时即时生效，不必重开网页
    val dark = isDarkSurface()
    LaunchedEffect(dark) { BrowserHolder.setDark(dark) }

    // 网页文字随应用基准字号缩放：textZoom 只改文字，图片与元素尺寸不变。
    // snapshotFlow 观察当前倍率，conflate 合并连点期间的中间值，只让最后一次生效。
    val latestFontScale by rememberUpdatedState(LocalDensity.current.fontScale)
    LaunchedEffect(Unit) {
        snapshotFlow { latestFontScale }
            .conflate()
            .collectLatest { BrowserHolder.setTextZoom((it * 100f).roundToInt()) }
    }

    // 底部系统导航条：跟随主题底色。深色下不加这一句，重载时会露出一条白色
    val view = LocalView.current
    val bgArgb = MaterialTheme.colorScheme.background.toArgb()
    LaunchedEffect(view, bgArgb) {
        val window = view.context.findActivity()?.window ?: return@LaunchedEffect
        @Suppress("DEPRECATION")
        window.navigationBarColor = bgArgb
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        // 没有这个标记，setNavigationBarColor 对系统条不生效
        @Suppress("DEPRECATION")
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        window.decorView.setBackgroundColor(bgArgb)
    }

    // 顶栏高度：网页据此让位。高度变化只做无动画落位，绝不重启收放动画。
    var headerPx by remember { mutableIntStateOf(0) }
    // 唯一的收放进度：1 展开 / 0 收起。顶栏与网页都由它驱动，不再有第二条动画时钟。
    // 按标签 id 重建：切标签直接回到展开态，不播动画，也不需要额外重置。
    val barP = remember(active?.id) { Animatable(1f) }
    var lpShown by remember(active?.id) { mutableStateOf(true) }
    var animatingBar by remember(active?.id) { mutableStateOf(false) }
    val latestHeaderPx by rememberUpdatedState(headerPx)
    val activeWeb = active?.web
    val fitMode = active?.fitMode ?: PageFitMode.ADAPTIVE

    // 稳态落位：首次测量、headerPx 变化、fitMode 变化时执行；不动画、不提交多余高度
    LaunchedEffect(activeWeb, headerPx, fitMode) {
        val web = activeWeb ?: return@LaunchedEffect
        if (headerPx <= 0 || animatingBar) return@LaunchedEffect
        val target = if (headerVisible) 1f else 0f
        if (barP.value != target) barP.snapTo(target)
        lpShown = headerVisible
        BrowserHolder.applyBarState(web, headerPx, headerVisible, fitMode)
    }

    // 收放动画：headerPx 不在 key 中，所以高度变化不会打断；切标签时 barP 重建为 1，直接落位
    LaunchedEffect(activeWeb, headerVisible, fitMode) {
        val web = activeWeb ?: return@LaunchedEffect
        if (headerPx <= 0) return@LaunchedEffect
        val target = if (headerVisible) 1f else 0f
        if (barP.value == target) {
            lpShown = headerVisible
            BrowserHolder.applyBarState(web, headerPx, headerVisible, fitMode)
            return@LaunchedEffect
        }
        val lpAtStart = lpShown
        animatingBar = true
        try {
            barP.animateTo(
                targetValue = target,
                animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing)
            ) {
                BrowserHolder.applyBarTranslation(web, latestHeaderPx, value, fitMode, lpAtStart)
            }
        } finally {
            animatingBar = false
        }
        if (barP.value != target) return@LaunchedEffect
        // 自适应型只在端点提交一次高度；平铺型永远不提交
        if (fitMode == PageFitMode.ADAPTIVE) {
            if (!headerVisible && lpAtStart) {
                BrowserHolder.commitBarInset(web, latestHeaderPx, shown = false, mode = fitMode)
                lpShown = false
            } else if (headerVisible && !lpAtStart) {
                BrowserHolder.commitBarInset(web, latestHeaderPx, shown = true, mode = fitMode)
                lpShown = true
            }
        }
        web.translationY = if (fitMode == PageFitMode.FIXED) {
            latestHeaderPx * (if (headerVisible) 1f else 0f)
        } else {
            0f
        }
    }

    Surface(
        modifier = Modifier
            .fillMaxSize()
            // 覆盖在聊天页之上：点击不可穿透；横滑由本页消费，不交给抽屉
            .blockTapsOnly(),
        color = MaterialTheme.colorScheme.background
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.fillMaxSize()) {
                if (active == null) {
                    Box(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(text = "没有打开的网页", fontSize = 14.sp, color = UiColors.subText)
                    }
                } else {
                    // key(标签 id)：切换标签时整块替换正文，新标签的壳挂入，
                    // 旧标签的 WebView 保留在其壳中（不销毁、不重载）
                    key(active.id) {
                        if (active.manage) {
                            // web 管理标签页：正文是管理界面（下载 / 浏览记录 / Cookie / 无痕），
                            // 不是网页；AndroidView 与顶栏收放对它都不适用。
                            // 顶栏悬浮不占位（reserveSpace=false），网页侧由 applyBarState 让位；
                            // 管理页是 Compose 正文，用 padding 让出顶栏高度，否则二级页标题行
                            // 会被标签条盖住（V5 UI-5「二级页标题装机缺失」的根因：布局遮挡）
                            WebManageBody(
                                onOpenIncognito = {
                                    BrowserHolder.setUserIncognito(
                                        context,
                                        !BrowserState.incognitoActiveFor(BrowserState.ownerSessionId)
                                    )
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .padding(
                                        top = with(LocalDensity.current) {
                                            (latestHeaderPx * if (headerVisible) 1f else 0f).toDp()
                                        }
                                    )
                            )
                        } else {
                            AndroidView(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    // 网页底色：深色主题下重载、首帧未绘制时不再闪出白条
                                    .background(MaterialTheme.colorScheme.background),
                                factory = { BrowserHolder.frameFor(active) },
                                // 空实现是有意为之：页面离开窗口时保留 WebView 实例（返回不关闭网页）
                                onRelease = { }
                            )
                        }
                    }
                }
            }

    val onSurface = MaterialTheme.colorScheme.onSurface
    LaunchedEffect(Unit) {
        BrowserHolder.refreshProfileSupport()
        // 降级只在首次进入浏览器时用一条弹幕说明一次；页面内不再保留明文提示。
        if (!BrowserHolder.profileSupported && WebBrowserPrefs.claimIsolationNoticeOnce(context)) {
            NoticeCenter.info(BrowserHolder.ISOLATION_UNAVAILABLE_NOTICE)
        }
    }
            // 标签行右侧面板（右键菜单式弹层）的开关与锚点：锚点取按钮在窗口中的位置
            var panelOpen by remember { mutableStateOf(false) }
            var panelAnchor by remember { mutableStateOf<Rect?>(null) }
            // 浏览页**不做**玻璃：网页是 WebView（View 层），画不进 Compose 图层，没有可录制的
            // 模糊副本；只剩「页面底色 × α 渐变」一种画法，那就是洗色层，违背本项目「雾感只来自
            // 模糊 × α、没有洗色层」的口径（第三十六批椒盐连续帧规格）。所以顶栏继续自带底色、
            // 不占位整体平移，网页仍是 100vh，尺寸与排版一行都不变。
            //
            // 顶栏一行：返回、网页标签条、刷新、面板、加号。选中标签即当前页面标题，不再单起标题行。
            // 视觉上悬浮：收起时向上滑出屏幕、展开时滑回。占位由网页一侧的位移与高度提交完成
            // （见上方两个 LaunchedEffect），顶栏自身不占正文空间。
            HideableHeader(
                visible = headerVisible,
                modifier = Modifier.align(Alignment.TopCenter),
                reserveSpace = false,
                progress = barP.value,
                onHeight = { headerPx = it }
            ) {
                Column {
                    // 被助手前台占用的标签：关闭位换成终止按钮（方框字形，颜色另取一档），
                    // 点击只解除本次页面操作，不关闭标签
                    val leasedIds = BrowserAutomation.leasedIds
                    TabHeaderRow(
                        items = tabs.map { tab ->
                            TabStripItem(
                                key = tab.id.toString(),
                                label = tab.label.ifBlank { "新页面" },
                                stop = tab.id.toString() in leasedIds && !BrowserState.isSilent(tab.id)
                            )
                        },
                        selectedKey = active?.id?.toString(),
                        onSelect = { key -> key.toLongOrNull()?.let { BrowserState.activate(it) } },
                        onClose = { key ->
                            val id = key.toLongOrNull() ?: return@TabHeaderRow
                            if (id.toString() in leasedIds) {
                                // 终止键：只结束本次页面操作，标签保留
                                val holder = BrowserState.sessionOf(id) ?: BrowserState.ownerSessionId
                                BrowserAutomation.abort(holder, key, "用户手动终止")
                            } else {
                                BrowserHolder.close(id)
                            }
                        },
                        onBack = onBack,
                        entryToken = entryToken,
                        // 标签区加号：打开（或聚焦）web 管理标签页；已在新标签页时不再画（无处可去）
                        onAddTab = if (active?.manage == true) null else { { BrowserHolder.openManageTab(context) } }
                    ) {
                        // 右上角按钮按场景**显隐**（不是置灰）：新标签页没有网页，不画任何动作；
                        // 网页标签只留「刷新」与「更多」两枚紧凑图标（32dp），把宽度让给标签条。
                        if (active?.manage != true) {
                            // 刷新：与文件页同一枚矢量字形（字符图标的字重随系统字体漂移，统一样式用矢量）
                            TopIconButton(
                                icon = DshIcons.Refresh,
                                contentDescription = "刷新",
                                size = 32.dp,
                                onClick = { BrowserHolder.reload() }
                            )
                            // 更多面板：右键菜单式弹层（与抽屉条目菜单同一套组件），
                            // 放分享、收藏、电脑模式与两个打开方式
                            Box(
                                modifier = Modifier.onGloballyPositioned { coords ->
                                    panelAnchor = coords.boundsInRoot()
                                }
                            ) {
                                TopIconButton(
                                    icon = DshIcons.More,
                                    contentDescription = "更多操作",
                                    size = 32.dp,
                                    onClick = { panelOpen = true }
                                )
                            }
                            panelAnchor?.let { anchor ->
                                if (panelOpen) {
                                    SaltMenuPopover(anchor = anchor, onDismiss = { panelOpen = false }) {
                                        SaltMenuRow("分享网页") {
                                            panelOpen = false
                                            if (!BrowserHolder.shareCurrentPage(context)) {
                                                NoticeCenter.info("这个页面没有可分享的地址")
                                            }
                                        }
                                        SaltMenuRow("添加书签") {
                                            panelOpen = false
                                            if (BrowserHolder.bookmarkCurrentPage(context)) {
                                                NoticeCenter.success("已加入书签")
                                            }
                                        }
                                        SaltMenuRow(
                                            text = "电脑模式",
                                            trailing = {
                                                Text(
                                                    text = if (WebBrowserPrefs.desktopMode(context, BrowserState.ownerSessionId)) "开" else "关",
                                                    fontSize = 11.sp,
                                                    color = UiColors.subText
                                                )
                                            }
                                        ) {
                                            panelOpen = false
                                            val next = !WebBrowserPrefs.desktopMode(context, BrowserState.ownerSessionId)
                                            BrowserHolder.setDesktopMode(context, BrowserState.ownerSessionId, next)
                                            NoticeCenter.info(if (next) "已开启电脑模式，网页将重载" else "已关闭电脑模式，网页将重载")
                                        }
                                        SaltMenuRow("外部应用打开") {
                                            panelOpen = false
                                            BrowserHolder.openExternally(context)
                                        }
                                        SaltMenuRow("无痕窗口打开") {
                                            panelOpen = false
                                            BrowserHolder.openIncognito(context, active?.url)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 进度条仅在确实加载时显示（0–99）：完成后消失，不占版面
                    val loading = active?.loading == true
                    val progress = active?.progress ?: 0
                    if (loading && progress in 1..99) {
                        LinearProgressIndicator(
                            progress = { progress / 100f },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(2.dp),
                            color = UiColors.accentFg,
                            trackColor = onSurface.copy(alpha = 0.08f)
                        )
                    } else {
                        Spacer(Modifier.height(2.dp))
                    }
                }
            }

            // 助手控制提示（内部提示弹幕）：只对用户看得见的标签显示——静默占用的标签
            // 不进标签条、不点亮入口，提示也不该在别的页面冒出来。
            // 语义按 §9.1：助手正在控制该标签页，用户可滑动浏览，点击与长按不可用。
            val operatingId = BrowserAutomation.leasedTabId
            val operating = operatingId?.let { id ->
                BrowserState.allTabs().firstOrNull { it.id.toString() == id }
            }
            val operatingVisible = operating != null && !BrowserState.isSilent(operating.id)
            if (operatingVisible && operating != null) {
                val isCurrent = operating.id == active?.id
                val text = if (isCurrent) {
                    "助手正在控制此标签页：可上下滑动，点击与长按不可用"
                } else {
                    "助手正在控制「" + noticeName(operating.label, 6) + "」标签页，此处不可操作"
                }
                AgentOpBanner(
                    text = text,
                    onAbort = {
                        // 终止端口带会话 id：按标签反查持有它的会话，查不到落在当前会话上
                        val holder = operatingId
                            ?.toLongOrNull()
                            ?.let { BrowserState.sessionOf(it) }
                            ?: BrowserState.ownerSessionId
                        BrowserAutomation.abort(holder, operatingId, "用户手动终止")
                    },
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        // 让过顶栏一行（网页标签条），与提示条同一口径
                        .padding(top = 64.dp)
                        .padding(horizontal = 16.dp)
                )
            }

            // 长按菜单：链接类四项、图片类三项。菜单由 BrowserHolder 的命中解析写入，
            // 这里只负责弹层与动作；只读态在命中解析处已短路，不会写数据。
            BrowserState.longPressMenu?.let { menu ->
                WebLongPressSheet(menu = menu)
            }

            // 图片全屏查看：长按图片菜单的「全屏」写入地址，这里铺满展示
            BrowserState.imageFullscreenUrl?.let { url ->
                WebImageFullscreen(url = url)
            }
        }
    }
}

/**
 * Compose 拿到的 Context 常被包了一层主题或导航壳，逐层解开才拿得到宿主 Activity。
 * 底部系统导航条的颜色只能从 Window 上设，拿不到 Activity 就整段失效。
 */
private tailrec fun android.content.Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is android.content.ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * 顶栏收起／展开的手势判定，与 via 相同。
 *
 * 只在一次手势结束时按竖直总位移判定：超过 36dp 且竖直分量大于水平，方视为有效滑动；
 * 上移收起、下移展开。滑到一半不改变状态，因此不会在慢速阅读时来回跳。
 *
 * @param onSwipe true 表示应收起顶栏
 */
internal fun installHeaderSwipe(view: View, onSwipe: (hide: Boolean) -> Unit) {
    installTouchGuard(view, readOnly = false, onSwipe = onSwipe)
}

/**
 * 浏览页的触摸守卫：无操作时只做顶栏收放判定；助手操作期间同时使页面只读。
 *
 * 只读的边界是「不得触发点击、链接跳转与表单聚焦」，滚动与缩放必须保留：
 * - `ACTION_DOWN` 放行并记录起点，只读时按系统长按阈值投递守卫，避免长按选中文字或弹出菜单；
 * - `ACTION_MOVE` 超过触摸容差即视为滚动或缩放，撤销守卫并全部放行；
 * - `ACTION_UP` 未滚动时先向 WebView 注入一条 `ACTION_CANCEL` 再消费原事件，手势由此作废；
 * - 多指按下重新计时长按守卫（双指长按同样作废），但多指按下本身不算滚动：
 *   「已滚动」只由 MOVE 的实际位移决定，双指缩放照常有效，双指按下后抬起单指的点击不再穿透。
 *
 * 监听器在放行时返回 false，WebView 的滚动、缩放与顶栏手势均按既有行为工作。
 *
 * @param readOnly 当前标签是否处于助手只读状态
 * @param onSwipe true 表示应收起顶栏
 */
internal fun installTouchGuard(
    view: View,
    readOnly: Boolean,
    onSwipe: (hide: Boolean) -> Unit
) {
    val threshold = 36f * view.resources.displayMetrics.density
    val slop = ViewConfiguration.get(view.context).scaledTouchSlop.toFloat()
    val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
    val handler = Handler(Looper.getMainLooper())

    var downX = 0f
    var downY = 0f
    var tracking = false
    var scrolling = false
    var guard: Runnable? = null

    fun dropGuard() {
        guard?.let { handler.removeCallbacks(it) }
        guard = null
    }

    /** 向网页注入取消：网页内部手势随之作废，不产生点击与聚焦。 */
    fun injectCancel(source: MotionEvent) {
        val cancel = MotionEvent.obtain(source)
        cancel.action = MotionEvent.ACTION_CANCEL
        runCatching { view.onTouchEvent(cancel) }
        cancel.recycle()
    }

    view.setOnTouchListener { _, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX
                downY = event.rawY
                tracking = true
                scrolling = false
                dropGuard()
                if (readOnly) {
                    val pending = Runnable { injectCancel(event) }
                    guard = pending
                    handler.postDelayed(pending, longPressTimeout)
                }
            }
            // 多指（缩放）不当作收起手势：两指的竖直位移没有意义。
            // 撤旧守卫后按多指按下**重新计时**：双指长按同样注入取消；
            // 「已滚动」只由 MOVE 的实际位移决定，多指按下本身不算——
            // 否则双指按下撤守卫后抬起单指的点击会穿透只读（现成漏洞，判据 `__hits` 必须为 0）
            MotionEvent.ACTION_POINTER_DOWN -> {
                dropGuard()
                tracking = false
                if (readOnly) {
                    val pending = Runnable { injectCancel(event) }
                    guard = pending
                    handler.postDelayed(pending, longPressTimeout)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (readOnly && !scrolling) {
                    if (abs(event.rawX - downX) > slop || abs(event.rawY - downY) > slop) {
                        scrolling = true
                        dropGuard()
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                dropGuard()
                if (tracking) {
                    val dy = event.rawY - downY
                    val dx = event.rawX - downX
                    if (abs(dy) > threshold && abs(dy) > abs(dx)) onSwipe(dy < 0f)
                }
                val consume = readOnly && !scrolling
                tracking = false
                if (consume) {
                    injectCancel(event)
                    return@setOnTouchListener true
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                dropGuard()
                tracking = false
            }
        }
        false
    }
}

/** 进入只读时的页面清理：失焦并清空选区，不修改页面内容。 */
private const val BLUR_SCRIPT =
    "(function(){try{var a=document.activeElement;if(a&&a.blur){a.blur()}" +
        "var s=window.getSelection&&window.getSelection();if(s&&s.removeAllRanges){s.removeAllRanges()}}catch(e){}})()"
/**
 * 长按菜单的弹层：链接类四项、图片类三项，按命中类型分派。
 *
 * 长按发生在 View 层、没有现成锚点，这里给一个贴底的合成锚点：
 * 右缘对齐屏幕右、落在屏幕下部（SaltMenuPopover 在下方空间不足时自动翻到上方）。
 * 「复制」两键写系统剪贴板；「打开」在当前标签加载；「新标签页」与文件页加号同一套入口。
 */
@Composable
internal fun WebLongPressSheet(menu: WebLongPressMenu) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    // 合成锚点用像素：Popup 的落位窗口坐标是像素
    val anchor = remember(configuration, density) {
        with(density) {
            val w = configuration.screenWidthDp.dp.toPx()
            val h = configuration.screenHeightDp.dp.toPx()
            val bottom = h - 40.dp.toPx()
            Rect(w, bottom, w, bottom)
        }
    }
    fun copyToClipboard(label: String, text: String) {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        manager.setPrimaryClip(ClipData.newPlainText(label, text))
    }
    SaltMenuPopover(anchor = anchor, onDismiss = { BrowserState.showLongPressMenu(null) }) {
        if (menu.linkUrl != null) {
            SaltMenuRow("打开") {
                BrowserState.showLongPressMenu(null)
                // 「打开」＝当前标签页内导航（不新开页）；来源标签已关闭时回落为开新标签
                if (!BrowserHolder.navigateInTab(menu.tabId, menu.linkUrl)) {
                    BrowserHolder.open(context, menu.linkUrl, activate = true)
                }
            }
            SaltMenuRow("在新标签页打开") {
                BrowserState.showLongPressMenu(null)
                BrowserHolder.open(context, menu.linkUrl, activate = true)
            }
            SaltMenuRow("复制文本") {
                BrowserState.showLongPressMenu(null)
                copyToClipboard("链接文字", menu.text)
            }
            SaltMenuRow("复制链接") {
                BrowserState.showLongPressMenu(null)
                copyToClipboard("链接地址", menu.linkUrl)
            }
        } else if (menu.imageUrl != null) {
            SaltMenuRow("全屏查看") {
                BrowserState.showLongPressMenu(null)
                BrowserState.showImageFullscreen(menu.imageUrl)
            }
            SaltMenuRow("在新标签页查看") {
                BrowserState.showLongPressMenu(null)
                BrowserHolder.open(context, menu.imageUrl, activate = true)
            }
            SaltMenuRow("下载") {
                BrowserState.showLongPressMenu(null)
                BrowserHolder.downloadUrl(context, menu.imageUrl)
            }
        }
    }
}

/**
 * 图片全屏查看：黑底铺满，图片按 URL 经 OkHttp 取字节后解码。
 * 点击任意位置关闭。取图放在 IO 线程，解码失败显示一行说明。
 */
@Composable
internal fun WebImageFullscreen(url: String) {
    var bitmap by remember(url) { mutableStateOf<Bitmap?>(null) }
    var failed by remember(url) { mutableStateOf(false) }
    LaunchedEffect(url) {
        failed = false
        bitmap = null
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val request = okhttp3.Request.Builder().url(url).build()
                okhttp3.OkHttpClient().newCall(request).execute().use { response ->
                    if (!response.isSuccessful) error("HTTP " + response.code)
                    val bytes = response.body?.bytes() ?: error("空响应")
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                }
            }.getOrNull()
        }
        bitmap = result
        if (result == null) failed = true
    }
    Dialog(
        onDismissRequest = { BrowserState.showImageFullscreen(null) },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            color = Color.Black,
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) { BrowserState.showImageFullscreen(null) }
        ) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                val current = bitmap
                when {
                    current != null -> Image(
                        bitmap = current.asImageBitmap(),
                        contentDescription = "网页图片",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize()
                    )
                    failed -> Text(
                        text = "图片获取失败，点击任意位置关闭",
                        color = Color.White,
                        fontSize = 13.sp
                    )
                }
            }
        }
    }
}
