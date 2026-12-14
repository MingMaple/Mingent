package com.zmf.agent.feature.chat

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import com.zmf.agent.infra.download.DownloadHub
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import com.zmf.agent.core.log.FileLog
import com.zmf.agent.uikit.common.NoticeCenter
import com.zmf.agent.uikit.common.noticeName
import com.zmf.agent.uikit.theme.Palette
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference
import org.json.JSONTokener
import java.io.File
import java.util.concurrent.Executors

/**
 * 网页在顶栏收放时的排版策略。
 *
 * - [FIXED]：整屏排版，顶栏收放只平移；适合单屏、文档类内容。
 * - [ADAPTIVE]：动画期间只平移，端点上提交一次高度；适合长页面与带底部固定条的页面。
 */
internal enum class PageFitMode {
    /** 平铺型：网页始终按整屏排版，顶栏收放只平移，永不改高度。 */
    FIXED,

    /** 自适应型：动画期间只平移，端点上提交一次高度，让页面利用顶栏让出的空间。 */
    ADAPTIVE
}

internal class BrowserTab(
    val id: Long,
    val web: WebView,
    val frame: FrameLayout,
    /** 用户点击该标签时的地址（不会被站内跳转改写）：判断「同一网址」依据的即是它。 */
    val originUrl: String,
    /** web 管理标签页：正文是管理界面，不是网页；地址栏、刷新与转发对它没有意义。 */
    val manage: Boolean = false,
    /** 无痕标签：存储走独立命名 Profile（或补偿法），页面完成不写浏览记录。 */
    val incognito: Boolean = false,
    /** 由助手经 browser_open 创建：工具侧据此区分「用户打开的标签」与「助手自己开的标签」。 */
    val agentCreated: Boolean = false
) {
    var url by mutableStateOf("")
    var title by mutableStateOf("")
    var loading by mutableStateOf(false)
    /** 加载进度（0–100）：界面只在 1..99 时画进度条。 */
    var progress by mutableStateOf(0)

    /**
     * 页面适配模式：由 [BrowserHolder] 在页面完成时按内容探测，默认自适应。
     *
     * 单屏且没有 fixed 底部条的页面走 [PageFitMode.FIXED]；长页面与带底部固定条的页面走
     * [PageFitMode.ADAPTIVE]。探测结果只写标签状态，浏览器页据此选择收放路径。
     */
    var fitMode by mutableStateOf(PageFitMode.ADAPTIVE)

    /** 顶栏和标签上显示的名字：标题优先，拿不到就退回域名；管理页固定叫「管理」。 */
    val label: String
        get() = if (manage) BrowserHolder.MANAGE_LABEL else title.ifBlank { browserHostOf(url) }
}

/**
 * 内置浏览器（与「计划页」对齐）：一个地址一个标签，标签并列、可左右滑。
 *
 * 点击新链接即新建标签并与旧标签并列，可切回旧页面查看；标签并排超出屏幕时左右滑动切换；
 * 旧网页不删除（与计划页保持同一行为）。
 *
 * 所以：**一个标签 = 一份 WebView**。标签切走时不销毁、不重载，登录态与滚动位置都留在实例里；
 * 仅在用户点击 × 时才真正销毁。上限为 8 个（现代 Android 上所有 WebView 共用一个渲染器进程，
 * 但 8 个标签仍各自持有 JS 上下文、合成层与缓存，手机上 8 份已较多），
 * 超出上限时先关闭最旧且非当前的标签。
 *
 * 状态置于 object 而非 ViewModel：WebView 为进程级资源，与 ViewModel（随 Activity 销毁）具有两套
 * 生命周期，最终会出现「标签仍在、页面已销毁」。此处状态全部由 WebView 自身的回调写入，UI 只读。
 *
 * **网页随会话切换**：每个会话拥有各自的一套标签。切走时将当前会话的标签「挂起」至 [BrowserState.parked]，
 * 切回后原样挂回 [BrowserState.tabs]——WebView 实例不销毁、不重载，因此登录态与滚动位置均保留；
 * 进程被终止后该表自然清空，回到该会话时自然没有网页。
 */
internal object BrowserState {
    val tabs = mutableStateListOf<BrowserTab>()
    var activeId by mutableStateOf<Long?>(null)

    /**
     * 助手静默占用的标签：页面实例存活、可被脚本操作，但不进标签条、不点亮顶栏入口。
     *
     * 静默与前台只是「是否挂进界面」的差别（同一 WebView、同一租赁记录），因此这里只存 id 集合，
     * 标签本体仍在 [tabs] 里；接管转静默与静默转前台都只是增删这个集合。
     */
    private val silentIds = mutableStateOf<Set<Long>>(emptySet())

    /** 当前标签是否处于静默占用：标签条与顶栏入口据此把它当作不存在。 */
    fun isSilent(tabId: Long): Boolean = tabId in silentIds.value

    /**
     * 设置标签的静默占用状态。
     *
     * 转静默时若它正被显示，活动标签先落到其余可见标签；没有任何可见标签时活动位清空，
     * 浏览页据此退回主页、顶栏入口随之消失。
     */
    fun setSilent(tabId: Long, on: Boolean) {
        val next = if (on) silentIds.value + tabId else silentIds.value - tabId
        if (next == silentIds.value) return
        silentIds.value = next
        if (on && activeId == tabId) {
            activeId = tabs.firstOrNull { it.id !in next }?.id
        }
    }

    /** 界面上看得见的标签：过滤掉静默占用的那些。 */
    val visibleTabs: List<BrowserTab> get() = tabs.filter { it.id !in silentIds.value }

    /** 是否至少有一个标签：顶栏网页图标的显隐依据。 */
    val alive: Boolean get() = tabs.isNotEmpty()

    /**
     * 是否至少有一个**非静默**标签：顶栏网页图标的显隐判据（契约决定：静默占用不点亮图标）。
     *
     * 管理标签页是用户可见页，计入。
     */
    val visibleAlive: Boolean get() = tabs.any { it.id !in silentIds.value }

    /** 标签归属的会话 id。 */
    private var owner by mutableStateOf("")

    private class Parked(val tabs: MutableList<BrowserTab>, var activeId: Long?)

    /** 非当前会话的标签：会话 id → 那一套标签。只在切换会话时读写。 */
    private val parked = mutableMapOf<String, Parked>()

    /**
     * 取指定会话挂起的标签表，没有时建一份空表。
     *
     * 助手静默建标签写入非显示会话时用：写入的是它自己的表，显示会话的标签条不变。
     */
    fun parkedEntryFor(sessionId: String): MutableList<BrowserTab> =
        parked.getOrPut(sessionId) { Parked(mutableListOf(), null) }.tabs

    /** 当前标签：activeId 对应的那份；id 失效（刚被关掉）时退回第一份。 */
    val active: BrowserTab? get() = tabs.firstOrNull { it.id == activeId } ?: tabs.firstOrNull()

    /**
     * 长按菜单的待展示数据：由 WebView 的 `onLongClick` 写入，浏览页据此弹出菜单。
     *
     * [linkUrl] 为链接地址（图片链接经 `requestFocusNodeHref` 补取）；[imageUrl] 仅图片类命中
     * 时有值；[text] 是链接文字（复制文本用）。null 表示没有待展示的菜单。
     */
    var longPressMenu by mutableStateOf<WebLongPressMenu?>(null)
        private set

    /** 写入一条长按菜单数据；重复长按时后一次覆盖前一次。 */
    fun showLongPressMenu(menu: WebLongPressMenu?) {
        longPressMenu = menu
    }

    /** 全屏查看的图片地址：长按图片菜单的「全屏」写入，浏览页据此铺满展示。 */
    var imageFullscreenUrl by mutableStateOf<String?>(null)
        private set

    fun showImageFullscreen(url: String?) {
        imageFullscreenUrl = url
    }

    /** 当前持有 [tabs] 的会话 id：工具侧要按调用方会话取标签，不能跟着界面切换走。 */
    val ownerSessionId: String get() = owner

    /**
     * 指定会话的标签列表：当前会话直接给 [tabs]，其他会话给挂起的那一套。
     *
     * 工具侧（`browser_*`）用它按**调用方会话**取页面，而不是显示会话；
     * 界面仍然只读 [tabs]，两者互不干扰。
     */
    fun tabsFor(sessionId: String): List<BrowserTab> {
        if (sessionId.isEmpty() || sessionId == owner) return tabs
        return parked[sessionId]?.tabs.orEmpty()
    }

    /** 指定会话的活动标签；该会话没有打开浏览页时返回 null（不回落到显示会话）。 */
    fun activeFor(sessionId: String): BrowserTab? {
        if (sessionId.isEmpty() || sessionId == owner) return active
        val saved = parked[sessionId] ?: return null
        return saved.tabs.firstOrNull { it.id == saved.activeId } ?: saved.tabs.firstOrNull()
    }

    /** 指定会话的标签地址（持久化用）：当前会话取实时列表，其他会话取挂起的那一套。 */
    fun urlsFor(sessionId: String): List<String> =
        tabsFor(sessionId).mapNotNull { it.originUrl.takeIf { url -> url.isNotBlank() } }

    /** 哪个会话持有这份标签：界面终止横幅（`abort` 需要会话 id）按它定位；查不到返回 null。 */
    fun sessionOf(tabId: Long): String? {
        if (tabs.any { it.id == tabId }) return owner
        for ((id, parkedEntry) in parked) {
            if (parkedEntry.tabs.any { it.id == tabId }) return id
        }
        return null
    }

    /** 全部标签，含其他会话挂起的那些：深浅色切换必须作用到每一份 WebView。 */
    fun allTabs(): List<BrowserTab> = tabs + parked.values.flatMap { it.tabs }

    /** 从挂起会话的标签表里移除并返回一个标签；同时修正该会话的活动位，空表整条删掉。 */
    fun removeParkedTab(sessionId: String, tabId: Long): BrowserTab? {
        val entry = parked[sessionId] ?: return null
        val index = entry.tabs.indexOfFirst { it.id == tabId }
        if (index < 0) return null
        val tab = entry.tabs.removeAt(index)
        if (entry.activeId == tabId) {
            entry.activeId = entry.tabs.getOrNull(index)?.id ?: entry.tabs.lastOrNull()?.id
        }
        if (entry.tabs.isEmpty()) parked.remove(sessionId)
        return tab
    }

    /** 切到已经存在的标签；id 不在名单里时什么都不做。 */
    fun activate(id: Long) {
        if (tabs.any { it.id == id }) activeId = id
    }

    /** 切到指定会话的某个标签：当前会话直接改活动位，挂起会话改它自己那张表的活动位。 */
    fun activateFor(sessionId: String, tabId: Long) {
        if (sessionId.isEmpty() || sessionId == owner) {
            if (tabs.any { it.id == tabId }) activeId = tabId
            return
        }
        val entry = parked[sessionId] ?: return
        if (entry.tabs.any { it.id == tabId }) entry.activeId = tabId
    }

    /**
     * 会话切换：挂起旧会话的标签，挂回新会话的那一套（新会话没有就清空）。
     *
     * 仅在 id 确实变化时执行，因此界面每帧调用也不会打断当前页面。
     */
    fun switchTo(sessionId: String) {
        if (sessionId == owner) return
        // 切走前先把当前标签清单落盘（跨进程恢复用）
        BrowserHolder.persistTabs(immediate = true)
        if (owner.isNotEmpty()) parked[owner] = Parked(tabs.toList().toMutableList(), activeId)
        owner = sessionId
        val back = parked.remove(sessionId)
        tabs.clear()
        if (back == null) {
            activeId = null
            return
        }
        tabs.addAll(back.tabs)
        activeId = back.activeId?.takeIf { id -> back.tabs.any { it.id == id } }
            ?: back.tabs.firstOrNull()?.id
    }

    /**
     * 供跨进程恢复用的快照：会话 id → 可见普通网页标签的地址清单与活动项下标。
     *
     * 管理页、无痕标签与静默占用的标签不记（静默占用是助手会话的中间态，恢复时不该暴露给用户）；
     * 地址优先取当前页（站内跳转后的位置），空白或非 http/https 时退回打开时的地址。
     */
    fun snapshotForPersist(): Map<String, WebTabCodec.Saved> {
        val out = mutableMapOf<String, WebTabCodec.Saved>()
        fun add(sessionId: String, list: List<BrowserTab>, active: Long?) {
            if (sessionId.isBlank()) return
            val visible = list.filter { !it.manage && !it.incognito && !isSilent(it.id) }
            val urls = visible.map { tab ->
                val current = tab.url
                if (current.startsWith("http://") || current.startsWith("https://")) current else tab.originUrl
            }.filter { it.startsWith("http://") || it.startsWith("https://") }
            if (urls.isEmpty()) return
            val activeUrl = visible.firstOrNull { it.id == active }?.let { tab ->
                val current = tab.url
                if (current.startsWith("http://") || current.startsWith("https://")) current else tab.originUrl
            }
            val activeIndex = urls.indexOf(activeUrl).takeIf { it >= 0 } ?: 0
            out[sessionId] = WebTabCodec.Saved(urls, activeIndex)
        }
        if (owner.isNotEmpty()) add(owner, tabs, activeId)
        parked.forEach { (sessionId, entry) -> add(sessionId, entry.tabs, entry.activeId) }
        return out
    }

    /**
     * 删除会话时销毁它名下的全部标签：挂起的那一套直接销毁；
     * 若删的正是当前持有者（先删后切的场景），当前表也整表清空。
     */
    fun forgetSession(sessionId: String) {
        if (sessionId.isEmpty()) return
        parked.remove(sessionId)?.tabs?.forEach { BrowserHolder.destroyTab(it) }
        if (sessionId == owner) {
            tabs.toList().forEach { BrowserHolder.destroyTab(it) }
            tabs.clear()
            activeId = null
            owner = ""
        }
        // 被删会话名下若有静默占用的标签，其静默记录一并清掉：标签已销毁，集合不能留悬空 id
        silentIds.value = silentIds.value.filterNot { id ->
            parked.values.none { p -> p.tabs.any { it.id == id } } &&
                tabs.none { it.id == id }
        }.toSet()
    }
}

/**
 * 内置浏览器的进程级持有者：标签的新建 / 关闭 / 复用、WebView 的配置与回调都收在这里。
 *
 * 与 [BrowserState] 分工：状态放那边供界面订阅，这里只负责动作与 WebView 实例；
 * 两者都是 object，因为 WebView 的生命周期必须长于任何 Activity。
 */
internal object BrowserHolder {
    /** 同时最多保留几个标签：所有 WebView 共用一个渲染器进程，但每个标签仍有独立 JS 上下文与合成层。 */
    private const val MAX_TABS = 8

    /** web 管理标签页的保留地址：以真实网址不会出现的字符开头，与文件管理页的保留键同一套思路。 */
    internal const val MANAGE_URL = "\u0000webmanage"

    /** 标签页在标签条上的显示名：用户口径统一叫「新标签页」（委派件 §9.3 的「管理页」即此页）。 */
    internal const val MANAGE_LABEL = "新标签页"

    /** 无痕窗口的命名 Profile：与默认存储隔离，关掉最后一个无痕标签时删除。 */
    private const val INCOGNITO_PROFILE = "incognito"

    /** 电脑模式 UA：桌面 Chrome 形态，让站点不再返回移动版页面。 */
    private const val DESKTOP_UA =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"

    /** 设备默认 UA 尚未记录时的移动 UA 兜底（只在关掉电脑模式且尚无任何标签时用不到，防异常路径）。 */
    private const val FALLBACK_MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/122.0.0.0 Mobile Safari/537.36"

    private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT

    /**
     * 去掉页面自带的状态栏留白，并把文档底色钉成 App 的底色。
     *
     * 底色这一步是为了视口变化的瞬间：页面的 html/body 默认是白的，视口高度一变，
     * 新露出的那条在页面重排完成前就是白的——看上去就是底部的白条。
     */
    private fun gapFixJs(): String {
        val bg = String.format(
            "#%06X",
            0xFFFFFF and (if (dark) Palette.DarkBackground else Palette.LightBackground).toArgb()
        )
        return "(function(){try{var r=document.documentElement;" +
            "var id='mgt-no-top-gap';var s=document.getElementById(id);" +
            "if(!s){s=document.createElement('style');s.id=id;(document.head||r).appendChild(s);}" +
            "s.textContent=':root{--dsha-safe-area-inset-top:0px !important}" +
            "html[data-mobile-nav=\"frame\"]{padding-top:0 !important}" +
            "html,body{background-color:$bg !important}';" +
            "}catch(e){}})()"
    }
    private var nextTabId = 1L

    /** cookie 刷盘是磁盘 I/O，不放在页面完成回调的主线程上。 */
    private val cookieFlush = Executors.newSingleThreadExecutor()

    /**
     * 应用级 Context：助手静默建标签时浏览页可能从未装配（没有 Activity Context 可用），
     * 这里在任意一次拿到 Context 时缓存 applicationContext，供静默与无痕路径复用。
     */
    @Volatile
    private var appContext: Context? = null

    /** 记录一份应用级 Context：幂等，重复写入同一值；两张管理页清单的落盘也在这里接上。 */
    fun ensureContext(context: Context) {
        val app = context.applicationContext ?: return
        if (appContext !== app) {
            appContext = app
            // 前台 Activity 弱引用记录：WebView 以 appContext 创建，view.context／rootView.context
            // 都是包着 appContext 的 DecorContext，沿 ContextWrapper 链找不到 Activity；
            // 视频全屏容器必须挂到真实 Activity 的 decorView 上（见 onShowCustomView），
            // 与 AppScreenCapture 同一套 ActivityLifecycleCallbacks 记法。
            (app as? android.app.Application)?.registerActivityLifecycleCallbacks(
                object : android.app.Application.ActivityLifecycleCallbacks {
                    override fun onActivityResumed(activity: Activity) {
                        hostActivityRef = WeakReference(activity)
                    }

                    override fun onActivityDestroyed(activity: Activity) {
                        if (hostActivityRef.get() === activity) hostActivityRef = WeakReference(null)
                    }

                    override fun onActivityCreated(activity: Activity, savedInstanceState: android.os.Bundle?) = Unit
                    override fun onActivityStarted(activity: Activity) = Unit
                    override fun onActivityStopped(activity: Activity) = Unit
                    override fun onActivityPaused(activity: Activity) = Unit
                    override fun onActivitySaveInstanceState(activity: Activity, outState: android.os.Bundle) = Unit
                }
            )
        }
        // 种子：ensureContext 多在 Activity 已 RESUMED 后才被调，回调不会补发本次；
        // 调用点常持 Activity 上下文（Compose LocalContext），直接记录
        if (context is Activity) hostActivityRef = WeakReference(context)
        WebHistoryStore.attach(app)
    }

    // ── 标签清单落盘（跨进程恢复） ──

    /**
     * 落盘用的主线程 Handler：页面内连续跳转时延迟合并写入。
     *
     * 延迟创建：BrowserHolder 是 object，若在初始化时就取主线程 Looper，
     * 纯 JVM 单测里用到本对象的纯函数（如文件名去重）会因 Android 框架不可用而初始化失败。
     */
    private val persistHandler by lazy { Handler(Looper.getMainLooper()) }
    private var persistTask: Runnable? = null

    /**
     * 把各会话的可见标签清单写入 [WebTabStore]（会话切换、打开/关闭标签与退后台时调用）。
     *
     * [immediate] 为真时立刻写（会话切换、退后台），否则延迟 400ms 合并页面内的连续变化。
     */
    fun persistTabs(immediate: Boolean = false) {
        val app = appContext ?: return
        persistTask?.let { persistHandler.removeCallbacks(it) }
        val task = Runnable {
            runCatching { WebTabStore.replaceAll(app, BrowserState.snapshotForPersist()) }
                .onFailure { FileLog.log("browser", "标签落盘失败: " + it.message) }
        }
        persistTask = task
        if (immediate) persistHandler.post(task) else persistHandler.postDelayed(task, 400)
    }

    /** 恢复标签触发的下载抑制表：地址 → 恢复时刻。恢复「下载链接」标签时不能把文件再下一次。 */
    private val restoredDownloadGuard = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * 跨进程恢复标签：与 [openInSession] 相同，但该地址在 20 秒内由页面触发的首次下载会被忽略，
     * 避免恢复指向下载地址的标签时重复下载。
     */
    fun openRestored(sessionId: String, url: String, activate: Boolean = false): BrowserTab? {
        restoredDownloadGuard[url] = System.currentTimeMillis()
        persistHandler.postDelayed({ restoredDownloadGuard.remove(url) }, 20_000)
        return openInSession(sessionId, url, byAgent = false, activate = activate)
    }

    // ── 视频全屏 ──

    /** 最近 RESUMED 的宿主 Activity（弱引用）：全屏容器挂 decor 时的兜底取法（见 ensureContext）。 */
    @Volatile
    private var hostActivityRef = WeakReference<Activity?>(null)

    /** 全屏播放器容器与其内的 view：`onShowCustomView` 传入，宿主必须自己挂到窗口上。 */
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var fullscreenParent: ViewGroup? = null
    private var fullscreenSysUi: Int = 0

    /** 全屏归属的标签 id：离开浏览页与销毁标签时据此拆除全屏 view，不跨页存活。 */
    private var fullscreenTabId: Long? = null

    /** 全屏期间的宿主 Activity：横屏方向写在它身上，退出时复位。 */
    private var fullscreenActivity: Activity? = null

    /** 进入全屏前宿主是否竖屏：退出时依此决定「钉回竖屏再放开」还是直接恢复。 */
    private var fullscreenWasPortrait: Boolean = false

    /** 进入全屏前宿主 Activity 的 requestedOrientation（多为 UNSPECIFIED），退出时恢复。 */
    private var fullscreenPrevOrientation: Int = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED

    /**
     * 退出视频全屏：有全屏容器在挂时移除并回调隐藏，返回 true；没有则返回 false。
     *
     * 返回键路径先经这里（[goBack] 首行）：全屏 view 不在 WebView 内，网页历史后退对它无意义。
     * 退出时同步两件事：窗口方向复位为竖屏（进入全屏时转了横屏），宿主引用清空。
     */
    fun exitWebFullscreen(): Boolean {
        val view = customView ?: run {
            return false
        }
        val parent = fullscreenParent
        val callback = customViewCallback
        val activity = fullscreenActivity
        customView = null
        customViewCallback = null
        fullscreenParent = null
        fullscreenTabId = null
        fullscreenActivity = null
        runCatching {
            // 全屏结构是 decor → 黑底 container → 全屏 view。退出顺序关键：
            // 1) 先 callback.onCustomViewHidden()——Chromium 负责把全屏 view 接回 WebView 树；
            //    旧实现在回调前自行摘 view 且摘错层（decor.removeView(view) 对 container 里的
            //    view 是空操作），container 永远留在 decor 上：V4/V5「全屏态残留」与黑屏卡死根因；
            //    先摘后回调则与 Chromium 的接回竞态，DecorView measure 报 NPE 闪退。
            // 2) 再把（已空的）container 从 decor 摘下：post 到下一帧，避开进行中的 measure。
            val container = view.parent as? ViewGroup
            callback?.onCustomViewHidden()
            // 退出即回进入前的方向。直接写 UNSPECIFIED 在「机平放桌面」时传感器给不出方向，
            // 系统会停在横屏（实测退全屏后仍是 ROTATION_90）；因此进入前是竖屏时先钉回竖屏，
            // 再延迟恢复进入前的 requestedOrientation，避免把整个应用锁成竖屏。
            if (activity != null) {
                if (fullscreenWasPortrait) {
                    activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                    val prev = fullscreenPrevOrientation
                    activity.window?.decorView?.postDelayed({
                        runCatching { activity.requestedOrientation = prev }
                    }, 800L)
                } else {
                    activity.requestedOrientation = fullscreenPrevOrientation
                }
            }
            @Suppress("DEPRECATION")
            parent?.systemUiVisibility = fullscreenSysUi
            container?.let { c ->
                parent?.post { runCatching { parent?.removeView(c) } }
            }
        }.onFailure { FileLog.log("browser", "退出视频全屏失败: " + it.message) }
        return true
    }

    /** 全屏 view 是否归属指定标签：销毁标签时据此先拆全屏，避免全屏 view 跨标签页存活。 */
    private fun fullscreenOwnedBy(tabId: Long): Boolean = fullscreenTabId == tabId

    // ── 无痕窗口 ──

    /** 设备是否支持 MULTI_PROFILE：决定无痕走命名 Profile 还是补偿法。 */
    private val profileSupported: Boolean =
        runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }
            .getOrDefault(false)

    /** 无痕隔离方式的名字：管理页的说明行据此展示。 */
    internal val incognitoModeLabel: String
        get() = if (profileSupported) "独立存储（命名 Profile）" else "退出即清 Cookie 与存储（隔离级别较低）"

    /**
     * 当前是否深色：由界面在主题变化时告知，新建标签时也要用上。
     *
     * 网页的深浅色以 App 自己的主题为准，不读系统夜间模式——本应用的深浅色是独立设置项，
     * 可以与系统相反；若交给系统的 FORCE_DARK_AUTO，两者会不一致。
     */
    private var dark = false

    /**
     * 网页文字缩放百分比：只作用于文字，页面元素尺寸不变；默认 100。
     *
     * 由 [setTextZoom] 按应用基准字号写入，新建标签时直接沿用该值。
     */
    private var textZoomPercent = 100

    /**
     * 按应用基准字号设置网页文字缩放，作用到全部标签（含其他会话挂起的那一套）。
     *
     * 使用 WebView 级 `textZoom`，不注入字号 CSS：页面自身的 `px` 字号同样生效，
     * 且不会与页面样式叠加成双重缩放。
     */
    fun setTextZoom(percent: Int) {
        val value = percent.coerceIn(60, 200)
        if (textZoomPercent == value) return
        textZoomPercent = value
        BrowserState.allTabs().forEach { tab ->
            runCatching { tab.web.settings.textZoom = value }
        }
    }

    /** 首次建标签时记下的设备默认 UA（去掉 `; wv`），关掉电脑模式时用来还原。 */
    private var defaultUserAgent: String? = null

    /** 当前应使用的 UA：电脑模式用桌面 UA，否则用设备默认移动 UA。 */
    private fun userAgentFor(context: Context): String =
        if (WebBrowserPrefs.desktopMode(context)) DESKTOP_UA
        else defaultUserAgent ?: FALLBACK_MOBILE_UA

    /** 电脑模式（桌面 UA）：全局开关，已开的标签立即应用并重载，之后新建的标签沿用。 */
    fun setDesktopMode(context: Context, on: Boolean) {
        ensureContext(context)
        WebBrowserPrefs.setDesktopMode(context, on)
        BrowserState.allTabs().forEach { tab ->
            if (tab.manage) return@forEach
            runCatching { tab.web.settings.userAgentString = userAgentFor(context) }
            runCatching { tab.web.reload() }
        }
    }

    /** 添加当前网页为书签；已在书签里时提示一声。返回是否新加。 */
    fun bookmarkCurrentPage(context: Context): Boolean {
        val tab = BrowserState.active ?: return false
        if (tab.manage) return false
        val url = tab.url.ifBlank { tab.originUrl }
        if (!isHttpUrl(url)) return false
        val added = WebBookmarkStore.add(context, url, tab.title.ifBlank { browserHostOf(url) }) != null
        if (!added) NoticeCenter.info("已收藏过这个页面")
        return added
    }

    /** 分享当前网页地址（系统分享面板）。 */
    fun shareCurrentPage(context: Context): Boolean {
        val tab = BrowserState.active ?: return false
        if (tab.manage) return false
        val url = tab.url.ifBlank { tab.originUrl }
        if (url.isBlank()) return false
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, tab.title)
            putExtra(Intent.EXTRA_TEXT, url)
        }
        val chooser = Intent.createChooser(send, "分享网页").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(chooser); true }.getOrDefault(false)
    }

    /** 主题切换：作用到每一份已存在的 WebView，含其他会话挂起的标签。 */
    fun setDark(value: Boolean) {
        if (dark == value) return
        dark = value
        BrowserState.allTabs().forEach {
            applyDark(it.web)
            // 文档底色也随主题走：换主题时页面不必重载
            applyTopGapFix(it.web)
        }
    }

    /**
     * 链接 scheme 白名单：只放行 http/https（大小写不敏感）。
     *
     * 回复中的链接、页面内跳转与恢复的标签地址都经此判据：`javascript:`、`file:`、`intent:` 等
     * 一律不交给 WebView。与 BrowserAutomation 打开地址时的既有口径一致。
     */
    internal fun isHttpUrl(url: String): Boolean {
        val scheme = runCatching { Uri.parse(url.trim()).scheme?.lowercase() }.getOrNull()
        return scheme == "http" || scheme == "https"
    }

    /**
     * 打开一个新地址 = 新建一个标签，并切到它。
     *
     * 为什么不复用已有标签：新链接需打开新模块并保留旧网页，复用会覆盖上一个页面。
     * [activate] 为 false 时不改活动标签：助手静默建标签走这条路，用户界面不跳页。
     */
    fun open(context: Context, url: String, byAgent: Boolean = false, activate: Boolean = true) {
        ensureContext(context)
        val (tab, created) = resolveOrCreate(BrowserState.tabs, url, byAgent) ?: return
        if (created) {
            BrowserState.tabs.add(tab)
            loadTab(tab, url)
        }
        if (activate) BrowserState.activeId = tab.id
        persistTabs()
    }

    /**
     * 在指定会话名下打开地址：显示会话直接进 [BrowserState.tabs]；
     * 其他会话写进它挂起的标签表且**不激活显示**（静默路径）。
     *
     * 契约决定（调研汇总 §3.1）：助手建标签不再要求浏览页在前台；这里只写目标会话自己的表，
     * 显示会话的标签条与 activeId 不受影响（多标签隔离的建侧保证）。
     *
     * @return 新建或复用的标签；地址被 scheme 白名单拒绝或没有可用 Context 时返回 null。
     */
    fun openInSession(sessionId: String, url: String, byAgent: Boolean, activate: Boolean = true): BrowserTab? {
        if (!isHttpUrl(url)) {
            FileLog.log("browser", "忽略非 http/https 链接: " + url)
            return null
        }
        if (sessionId.isEmpty() || sessionId == BrowserState.ownerSessionId) {
            val (tab, created) = resolveOrCreate(BrowserState.tabs, url, byAgent) ?: return null
            if (created) {
                BrowserState.tabs.add(tab)
                loadTab(tab, url)
            }
            if (activate) BrowserState.activeId = tab.id
            persistTabs()
            return tab
        }
        val context = appContext ?: return null
        // 该会话挂起的标签表：没有就先建一份空表，标签追加进去，activeId 不动（不抢显示）
        val entry = BrowserState.parkedEntryFor(sessionId)
        val (tab, created) = resolveOrCreate(entry, url, byAgent) ?: return null
        if (created) {
            entry.add(tab)
            loadTab(tab, url)
        }
        persistTabs()
        return tab
    }

    /**
     * 在指定标签内导航：长按菜单「打开」的语义——当前标签页跳转，不开新页。
     *
     * 与 [open]（新开标签）互为对照；目标标签已关闭或地址被 scheme 白名单拒绝时返回 false，
     * 调用方可回退到 [open]。
     */
    fun navigateInTab(tabId: Long, url: String): Boolean {
        if (!isHttpUrl(url)) {
            FileLog.log("browser", "忽略非 http/https 链接: " + url)
            return false
        }
        val tab = BrowserState.tabs.firstOrNull { it.id == tabId && !it.manage } ?: return false
        BrowserState.activate(tab.id)
        loadTab(tab, url)
        return true
    }

    /** 落地址到一份新建的标签：创建已带首地址的 originUrl，loadUrl 交给这里统一执行。 */
    private fun loadTab(tab: BrowserTab, url: String) {
        runCatching { tab.web.loadUrl(url) }
            .onFailure { FileLog.log("browser", "loadUrl 失败: " + url + " / " + it.message) }
    }

    /**
     * 在一份标签清单里解析「打开地址」的去重与容量：同址复用返回已有标签，否则新建。
     *
     * 容量淘汰只挑非管理页的标签；淘汰动作对当前显示表走 [close]（带关闭连带），
     * 对挂起表就地移除并销毁。
     *
     * @return 标签与「是否新建」；地址被 scheme 白名单拒绝或没有可用 Context 时返回 null。
     */
    private fun resolveOrCreate(
        list: MutableList<BrowserTab>,
        url: String,
        byAgent: Boolean
    ): Pair<BrowserTab, Boolean>? {
        if (!isHttpUrl(url)) {
            FileLog.log("browser", "忽略非 http/https 链接: " + url)
            return null
        }
        // 同一地址不重复打开：先比较 originUrl（打开时的原始地址），
        // 再比较当前地址（允许「已在其他位置浏览到该页」时复用），比较前按 [urlKeyOf] 归一化
        val key = urlKeyOf(url)
        list.firstOrNull { urlKeyOf(it.originUrl) == key || urlKeyOf(it.url) == key }
            ?.let { return it to false }
        // 先腾出位置：达到上限时关闭「最旧」的非管理标签
        while (list.size >= MAX_TABS) {
            val victim = list.firstOrNull { !it.manage } ?: break
            if (list === BrowserState.tabs) close(victim.id, autoManage = false) else {
                list.remove(victim)
                destroyTab(victim)
            }
        }
        val context = appContext ?: return null
        val tab = createTab(context, url, incognito = false, agentCreated = byAgent) ?: return null
        return tab to true
    }

    /**
     * 打开（或聚焦）web 管理标签页：与文件管理的「管理」标签页同一套规则。
     *
     * 已在时只聚焦；正文是管理界面（[WebManageBody]），不 loadUrl。
     */
    fun openManageTab(context: Context) {
        ensureContext(context)
        if (BrowserState.tabs.any { it.manage }) {
            BrowserState.activate(BrowserState.tabs.first { it.manage }.id)
            return
        }
        val app = appContext ?: context
        // 管理页没有网页内容，但仍需要一份 WebView 满足 BrowserTab 的类型约束；不 loadUrl
        val tab = createTab(app, MANAGE_URL, manage = true) ?: return
        BrowserState.tabs.add(tab)
        BrowserState.activeId = tab.id
        persistTabs()
    }

    /**
     * 打开无痕标签页：[url] 为空时落空白页。
     *
     * 无痕标签的存储走命名 Profile（设备支持 MULTI_PROFILE 时），
     * 不支持时由 [closeIncognitoCleanup] 在退出时补偿清理。
     */
    fun openIncognito(context: Context, url: String?) {
        ensureContext(context)
        while (BrowserState.tabs.count { it.incognito } >= MAX_TABS) {
            val victim = BrowserState.tabs.firstOrNull { it.incognito && it.id != BrowserState.activeId } ?: break
            close(victim.id)
        }
        val app = appContext ?: context
        val target = url?.takeIf { isHttpUrl(it) } ?: "about:blank"
        val tab = createTab(app, target, incognito = true) ?: return
        BrowserState.tabs.add(tab)
        BrowserState.activeId = tab.id
        loadTab(tab, target)
        persistTabs()
    }

    /** 关闭最后一个无痕标签后的存储清理：命名 Profile 或补偿法，按设备能力走一条。 */
    private fun closeIncognitoCleanup() {
        if (BrowserState.tabs.any { it.incognito }) return
        if (profileSupported) {
            runCatching {
                ProfileStore.getInstance().deleteProfile(INCOGNITO_PROFILE)
            }.onFailure { FileLog.log("browser", "删除无痕 Profile 失败: " + it.message) }
        } else {
            // 补偿法：无痕退出即全量清 Cookie 与网页存储；代价是同期普通标签的登录态一并清除，
            // 管理页的说明行已写明「隔离级别较低」
            runCatching {
                CookieManager.getInstance().removeAllCookies(null)
                WebStorage.getInstance().deleteAllData()
            }.onFailure { FileLog.log("browser", "无痕补偿清理失败: " + it.message) }
        }
        FileLog.log("browser", "无痕标签已全部关闭，存储清理完成（Profile=" + profileSupported + "）")
    }

    /**
     * 关闭一个标签：真正销毁 WebView（仅在用户点击 × 或终止按钮时进入此路径）。
     *
     * [autoManage] 为 false 时不执行「关光普通标签自动补开管理页」的连带：
     * 容量淘汰等内部路径用 false，避免淘汰动作自己开出管理页。
     */
    fun close(id: Long, autoManage: Boolean = true) {
        val index = BrowserState.tabs.indexOfFirst { it.id == id }
        if (index < 0) return
        val closing = BrowserState.tabs[index]
        val tab = BrowserState.tabs.removeAt(index)
        BrowserState.setSilent(id, false)
        destroyTab(tab)
        if (BrowserState.activeId == id) {
            // 关闭的是当前标签：优先接续右侧标签，否则退回左侧，全部关闭则清空
            BrowserState.activeId = BrowserState.tabs.getOrNull(index)?.id
                ?: BrowserState.tabs.lastOrNull()?.id
        }
        // 关闭连带的对应口径（与文件管理线同规则）：
        // - 关掉最后一个无痕标签 → 存储清理（命名 Profile 或补偿法）；
        // - 关掉普通 web 标签后已无任何普通标签且没有管理页 → 自动打开管理页，
        //   不退回主页（静默占用的标签不算，用户看不到它们）；
        // - 关掉管理页本身不触发上面那条，标签清单变空时浏览页自行退回主页、入口消失。
        if (closing.incognito) closeIncognitoCleanup()
        // 用户关闭普通标签：提示条带「撤销」，把地址重新开回新标签（容量淘汰不提示）
        if (autoManage && !closing.manage && !closing.incognito) {
            val url = closing.url.ifBlank { closing.originUrl }
            if (isHttpUrl(url)) {
                val label = noticeName(closing.title.ifBlank { browserHostOf(url) })
                NoticeCenter.undo("已关闭「" + label + "」") {
                    appContext?.let { open(it, url, activate = true) }
                }
            }
        }
        if (autoManage && !closing.manage &&
            BrowserState.tabs.none { !it.manage && !BrowserState.isSilent(it.id) } &&
            BrowserState.tabs.none { it.manage }
        ) {
            appContext?.let { openManageTab(it) }
        }
        // 退出清数据：用户关闭最后一个网页标签（不含管理页/静默/无痕）后清理
        if (autoManage && !closing.incognito &&
            BrowserState.tabs.none { !it.manage && !BrowserState.isSilent(it.id) }
        ) {
            appContext?.let { WebExitCleanup.clearIfEnabled(it) }
        }
        // 登录态在内存里更新得比页面完成回调更晚：关标签时再刷一次盘，下一次启动仍登录
        flushCookies()
        persistTabs()
        FileLog.log("browser", "关闭标签 " + id + "，剩 " + BrowserState.tabs.size + " 个")
    }

    /**
     * 关闭指定会话的某个标签：显示会话走 [close]（含提示条与连带清理），
     * 挂起会话（不属于当前显示会话）就地移除并销毁其 WebView。
     *
     * @return 标签不存在时返回 false。
     */
    fun closeInSession(sessionId: String, tabId: Long): Boolean {
        if (sessionId.isEmpty() || sessionId == BrowserState.ownerSessionId) {
            if (BrowserState.tabs.none { it.id == tabId }) return false
            close(tabId)
            persistTabs(immediate = true)
            return true
        }
        val tab = BrowserState.removeParkedTab(sessionId, tabId) ?: return false
        BrowserState.setSilent(tabId, false)
        destroyTab(tab)
        persistTabs(immediate = true)
        return true
    }

    /** 当前记录的应用级 Context（浏览页从未打开、也未注入过时为 null）。 */
    fun contextOrNull(): Context? = appContext

    /**
     * 销毁一份标签的 WebView：与 [close] 的销毁段是同一套动作。
     *
     * 单独列出是因为它不要求标签仍在当前列表里——删除会话时挂起在其他会话名下的
     * 标签也要一并销毁，那些标签不在 [BrowserState.tabs] 中。
     */
    fun destroyTab(tab: BrowserTab) {
        // 全屏 view 不在 WebView 内：销毁持有它的标签前先拆掉，否则重进页面时全屏态仍在
        if (fullscreenOwnedBy(tab.id)) exitWebFullscreen()
        // 先移除父容器再销毁：直接 destroy 仍挂在窗口上的 WebView 会在部分机型上留下空壳
        (tab.frame.parent as? ViewGroup)?.removeView(tab.frame)
        tab.frame.removeAllViews()
        runCatching { tab.web.stopLoading() }
        runCatching { tab.web.destroy() }
    }

    /** 网页内部后退（只影响当前标签的浏览历史，不影响「回主页」）。 */
    fun goBack(): Boolean {
        // 视频全屏期间先退全屏：全屏 view 不在 WebView 内，网页历史后退对它无意义
        if (exitWebFullscreen()) return true
        val tab = BrowserState.active ?: return false
        if (!tab.web.canGoBack()) return false
        tab.web.goBack()
        return true
    }

    /** 重新加载当前标签；没有标签时是空操作。 */
    fun reload() {
        BrowserState.active?.let { runCatching { it.web.reload() } }
    }

    /**
     * 用系统默认浏览器打开当前网页（顶栏「↗」）。
     *
     * 只发 ACTION_VIEW，不手动挑包：让系统按用户设定的默认浏览器去接，才是「转发」的本意。
     * 无法打开（无可用浏览器）时不执行任何操作，绝不让一次分享覆盖内置页面。
     */
    fun openExternally(context: Context): Boolean {
        val active = BrowserState.active ?: return false
        // 管理页没有真实地址，保留地址是内部哨兵值，不能交给系统浏览器
        if (active.manage) return false
        val url = active.url.takeIf { it.isNotBlank() } ?: return false
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        return runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, uri))
            true
        }.getOrDefault(false)
    }

    /** 将 cookie 刷至磁盘：进程被终止后再次进入时，登录态仍保留（否则每次返回均需重新登录）。 */
    fun flushCookies() {
        val manager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        cookieFlush.execute { runCatching { manager.flush() } }
    }

    /**
     * 助手正在操作的标签：这些标签的页面只读。
     *
     * 状态置于此对象而非界面：租赁由 [BrowserAutomation] 建立与解除，界面只读此表决定
     * 是否安装触摸守卫；标签关闭或页面销毁时表随标签 id 自然失效。
     */
    private val agentReadOnly = mutableStateOf<Set<Long>>(emptySet())

    /** 只读标签集合；页面组合读取此值以决定触摸守卫与失焦处理。 */
    val agentReadOnlyIds: Set<Long> get() = agentReadOnly.value

    /**
     * 设置标签的助手只读状态。
     *
     * [tabId] 为标签 id 的字符串形式（端口层以字符串传递）；无法识别的 id 静默忽略，不抛异常。
     * 只读挂牌同时作用于三层：View 触摸层（浏览页按此集合装守卫）、DOM 纵深（此处注入/解除）、
     * 按键与无障碍层（[GuardedWebView] 读同一集合驱动，这里同步翻转其开关）。
     */
    fun setAgentReadOnly(tabId: String, on: Boolean) {
        val id = tabId.toLongOrNull() ?: return
        val current = agentReadOnly.value
        val next = if (on) current + id else current - id
        if (next != current) agentReadOnly.value = next
        // DOM 纵深与按键/无障碍层同步翻转；找不到标签（已关闭）时自然落空
        BrowserState.allTabs().firstOrNull { it.id == id }?.let { tab ->
            (tab.web as? GuardedWebView)?.readOnly = on
            applyDomGuard(tab, on)
        }
    }

    /**
     * 在指定标签执行一段固定脚本，并等待其返回。
     *
     * `evaluateJavascript` 必须在主线程调用，结果经 [CompletableDeferred] 交回调用协程。
     * 标签已关闭或超过 [timeoutMs] 时返回失败 JSON，**不得**抛出异常；
     * 调用方协程自身被取消时照常向上抛出取消，以免「停止」失效。
     */
    suspend fun runScript(tab: BrowserTab, script: String, timeoutMs: Long): String {
        if (BrowserState.allTabs().none { it.id == tab.id }) return FAILED_TAB_CLOSED
        val deferred = CompletableDeferred<String?>()
        val post = Runnable {
            runCatching {
                tab.web.evaluateJavascript(script) { raw -> deferred.complete(raw) }
            }.onFailure {
                FileLog.log("browser", "页面脚本执行失败: " + it.message)
                deferred.complete(null)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) post.run()
        else Handler(Looper.getMainLooper()).post(post)

        val raw = withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) { deferred.await() }
            ?: return if (deferred.isCompleted) FAILED_TAB_CLOSED else FAILED_TIMEOUT
        return decodeJsValue(raw)
    }

    /**
     * 还原 `evaluateJavascript` 的返回值：回调给出的是 JSON 字面量，字符串结果带外层引号。
     *
     * 脚本统一返回 JSON 文本，此处只剥掉字符串的外层编码；非字符串结果原样返回。
     */
    private fun decodeJsValue(raw: String?): String {
        if (raw.isNullOrEmpty() || raw == "null") return ""
        return runCatching {
            JSONTokener(raw).nextValue() as? String ?: raw
        }.getOrDefault(raw)
    }

    /** 脚本未执行时的固定失败回执：标签已关闭。 */
    private const val FAILED_TAB_CLOSED = "{\"ok\":false,\"code\":\"E_TAB_CLOSED\",\"message\":\"标签已关闭，未执行脚本\"}"

    /** 脚本未执行时的固定失败回执：执行超时。 */
    private const val FAILED_TIMEOUT = "{\"ok\":false,\"code\":\"E_TIMEOUT\",\"message\":\"页面脚本执行超时\"}"

    /**
     * 让一份 WebView 的网页配色跟随 App 的深浅色。
     *
     * 底色一并设置：网页首帧绘制前的那一瞬会露出 WebView 自身底色，深色下是刺眼的白。
     * Android 10 起用 FORCE_DARK 强制网页转为深色；更早的系统没有这项能力，网页保持原色。
     */
    private fun applyDark(web: WebView) {
        runCatching {
            web.setBackgroundColor(
                (if (dark) Palette.DarkBackground else Palette.LightBackground).toArgb()
            )
            // 外壳同色：网页滚动/重载时露出的那一层也不能是系统默认的白
            (web.parent as? android.view.View)?.setBackgroundColor(
                (if (dark) Palette.DarkBackground else Palette.LightBackground).toArgb()
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                @Suppress("DEPRECATION")
                web.settings.forceDark =
                    if (dark) WebSettings.FORCE_DARK_ON else WebSettings.FORCE_DARK_OFF
            }
        }.onFailure { FileLog.log("browser", "网页深浅色应用失败: " + it.message) }
    }

    /**
     * 去掉网页自带的「状态栏留白」。
     *
     * dsh-web-mobile 在 `html[data-mobile-nav="frame"]` 上用 `--dsha-safe-area-inset-top`
     * 预留了一块等于状态栏高度的顶部空白（1440x3200 设备上实测 36–38px）。
     * 本应用的浏览页按约定不再为系统状态栏预留区域，顶栏收起后整屏只剩网页，
     * 该空白即成为页面内多余的一条。此处将该变量与 frame 的内边距一并归零。
     *
     * 只作用于这个选择器与这个变量名，对其他站点无影响；样式挂在页面 head 上，
     * 页面内重新渲染也会保留。
     */
    private fun applyTopGapFix(web: WebView) {
        runCatching { web.evaluateJavascript(gapFixJs(), null) }
    }

    /**
     * 页面适配探测：只读、不修改 DOM，限制在样式表级别，跨域样式表读不到就退回自适应。
     *
     * 返回 `1` 表示平铺型：单屏，且没有 `position:fixed; bottom:0` 的底部固定条；
     * 其余（长页面、带底部固定条、读取失败）都返回 `0`，走自适应。
     */
    private fun probeFitModeJs(): String = """
        (function(){try{
          var d=document,r=d.documentElement;
          var vh=window.innerHeight||r.clientHeight||0;
          var sh=Math.max(r.scrollHeight,d.body?d.body.scrollHeight:0);
          if(!vh||sh>vh+2)return '0';
          var sheets=d.styleSheets||[];
          for(var i=0;i<sheets.length;i++){
            var rules;try{rules=sheets[i].cssRules}catch(e){continue}
            if(!rules)continue;
            var txt='';for(var j=0;j<rules.length;j++){txt+=rules[j].cssText||''}
            if(/position\s*:\s*fixed/.test(txt)&&/bottom\s*:\s*0/.test(txt))return '0';
          }
          // 跨域样式表读不到时，用计算样式兜底：单屏页最多扫 400 个元素
          var all=d.querySelectorAll('*'),n=Math.min(all.length,400);
          for(var k=0;k<n;k++){
            var cs=getComputedStyle(all[k]);
            if(cs&&cs.position==='fixed'&&cs.bottom!=='auto'&&parseFloat(cs.bottom)<=1)return '0';
          }
          return '1';
        }catch(e){return '0'}})()
    """.trimIndent()

    private fun probeFitMode(web: WebView, tab: BrowserTab) {
        runCatching {
            web.evaluateJavascript(probeFitModeJs()) { raw ->
                val fixed = raw?.trim()?.trim('"') == "1"
                val next = if (fixed) PageFitMode.FIXED else PageFitMode.ADAPTIVE
                if (tab.fitMode != next) tab.fitMode = next
            }
        }.onFailure { FileLog.log("browser", "页面适配探测失败: " + it.message) }
    }

    /**
     * 把 WebView 落到「稳态」：顶栏完全展开或完全收起，且没有动画。
     *
     * - [PageFitMode.FIXED]：WebView 永远是整屏高度，只靠 `translationY` 让位；
     * - [PageFitMode.ADAPTIVE]：展开时 `topMargin = barPx`、高度 `parent.height - barPx`，收起时整屏。
     *
     * 所有高度变更都集中在这里。动画期间不要调用它，否则就是逐帧重排。
     */
    fun applyBarState(web: WebView, barPx: Int, shown: Boolean, mode: PageFitMode) {
        val parent = web.parent as? ViewGroup ?: return
        if (parent.height <= 0 || barPx <= 0) return
        val inset = if (mode == PageFitMode.ADAPTIVE && shown) barPx else 0
        val height = if (mode == PageFitMode.ADAPTIVE && shown) {
            (parent.height - barPx).coerceAtLeast(0)
        } else {
            parent.height
        }
        applyInset(web, inset, height)
        web.translationY = if (mode == PageFitMode.FIXED && shown) barPx.toFloat() else 0f
    }

    /**
     * 动画帧位移：只写 `translationY`，绝不改 LayoutParams。
     *
     * [lpShown] 是当前已经提交的布局状态（自适应型）：展开态从 `barPx` 往回收，收起态从 0 往下推。
     * 这样即使动画中途反向，位移也始终连续，不会回到 0 重来。
     */
    fun applyBarTranslation(
        web: WebView,
        barPx: Int,
        progress: Float,
        mode: PageFitMode,
        lpShown: Boolean
    ) {
        if (barPx <= 0) return
        web.translationY = when {
            mode == PageFitMode.FIXED -> barPx * progress
            lpShown -> -barPx * (1f - progress)
            else -> barPx * progress
        }
    }

    /** 动画端点提交一次高度变化；平铺型不需要，直接返回。 */
    fun commitBarInset(web: WebView, barPx: Int, shown: Boolean, mode: PageFitMode) {
        if (mode == PageFitMode.FIXED || barPx <= 0) return
        val parent = web.parent as? ViewGroup ?: return
        if (parent.height <= 0) return
        val inset = if (shown) barPx else 0
        val height = if (shown) (parent.height - barPx).coerceAtLeast(0) else parent.height
        applyInset(web, inset, height)
    }

    private fun applyInset(web: WebView, insetPx: Int, height: Int) {
        val lp = web.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        if (lp.topMargin == insetPx && lp.height == height) return
        lp.topMargin = insetPx
        lp.height = height
        web.layoutParams = lp
    }

    /**
     * 交由 AndroidView 的壳。**先将自身从旧父容器上移除**再交出：
     * 离开浏览页时 Compose 只把壳从窗口移除，壳内 WebView 与壳的父子关系仍在，
     * 直接 addView 至新容器会抛出 "already has a parent"。
     */
    fun frameFor(tab: BrowserTab): FrameLayout {
        (tab.frame.parent as? ViewGroup)?.removeView(tab.frame)
        // 壳建立时 WebView 还没有父容器，applyDark 那时设不到它：在这里补上，
        // 否则网页尺寸变化的瞬间，壳露出的是系统默认白
        tab.frame.setBackgroundColor(
            (if (dark) Palette.DarkBackground else Palette.LightBackground).toArgb()
        )
        return tab.frame
    }

    // ── 只读纵深：DOM 注入与按键/无障碍层 ──

    /**
     * DOM 纵深注入：只读时压掉悬停态、右键菜单、拖拽与选区。
     *
     * View 触摸层是主闸、判据只取它；这一层拦的是 View 层之外的绕过面（页面脚本派发的
     * `contextmenu`、拖拽残影、文本选择）。`evaluateJavascript` 不跨导航保留，因此
     * 页面每次完成后按标签的只读状态重注（见 [createTab] 的 `onPageFinished`）。
     */
    private fun applyDomGuard(tab: BrowserTab, on: Boolean) {
        if (tab.manage) return
        val script = if (on) DOM_GUARD_ON_JS else DOM_GUARD_OFF_JS
        runCatching { tab.web.evaluateJavascript(script, null) }
            .onFailure { FileLog.log("browser", "只读纵深注入失败: " + it.message) }
    }

    /** 只读开启时注入：`pointer-events:none` 压掉命中，capture 阶段拦右键、选择与拖拽。 */
    private const val DOM_GUARD_ON_JS =
        "(function(){try{var r=document.documentElement;" +
            "var s=document.getElementById('mgt-ro-guard');" +
            "if(!s){s=document.createElement('style');s.id='mgt-ro-guard';(document.head||r).appendChild(s);}" +
            "s.textContent='html{pointer-events:none !important}';" +
            "['contextmenu','selectstart','dragstart'].forEach(function(n){" +
            "r.addEventListener(n,function(e){e.preventDefault()},true)});" +
            "var a=document.activeElement;if(a&&a.blur){a.blur()}" +
            "}catch(e){}})()"

    /** 只读解除时移除样式与监听：监听器无法按名摘除，整页刷新或导航后自然消失；样式即时摘除。 */
    private const val DOM_GUARD_OFF_JS =
        "(function(){try{var s=document.getElementById('mgt-ro-guard');" +
            "if(s&&s.parentNode){s.parentNode.removeChild(s)}}" +
            "catch(e){}})()"

    /**
     * 带只读开关的 WebView：补 View 触摸层之外的按键与无障碍绕过面。
     *
     * - 只读时吞掉 Tab、Enter 与方向键（保留返回键，返回键由页面层处理）；
     * - 只读时把 `importantForAccessibility` 置为 `NO_HIDE_DESCENDANTS`，
     *   阻断无障碍服务对页面发起的点击动作（它不经过 MotionEvent）；
     * - 长按由触摸守卫注入 `ACTION_CANCEL` 处理，这里不再重复挂监听。
     */
    internal class GuardedWebView(context: Context) : WebView(context) {
        /** 当前标签是否只读：由 [BrowserHolder.setAgentReadOnly] 翻转。 */
        var readOnly: Boolean = false
            set(value) {
                field = value
                importantForAccessibility = if (value) {
                    IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                } else {
                    IMPORTANT_FOR_ACCESSIBILITY_AUTO
                }
            }

        override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
            if (readOnly && event != null) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_TAB,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER,
                    KeyEvent.KEYCODE_DPAD_UP,
                    KeyEvent.KEYCODE_DPAD_DOWN,
                    KeyEvent.KEYCODE_DPAD_LEFT,
                    KeyEvent.KEYCODE_DPAD_RIGHT,
                    KeyEvent.KEYCODE_DPAD_CENTER -> return true
                }
            }
            return super.dispatchKeyEvent(event)
        }
    }

    /**
     * 供长按菜单「下载」复用的下载入口：与页面触发的下载**同一条路径**（自管下载引擎），
     * 且同样写入下载清单（此前只写 DownloadListener 路径，长按下载在清单里看不到）。
     *
     * @return 是否成功入队；失败只记日志，不打断界面。
     */
    internal fun downloadUrl(context: Context, url: String) {
        ensureContext(context)
        DownloadHub.startPublic(
            context = context,
            url = url,
            name = URLUtil.guessFileName(url, null, null),
            mime = null,
            subDir = WebBrowserPrefs.downloadDir(context)
        )
    }

    /** 重试失败下载：用原地址与原文件名重新入队，并写回清单。 */
    internal fun downloadAgain(context: Context, url: String, name: String) {
        ensureContext(context)
        DownloadHub.startPublic(
            context = context,
            url = url,
            name = name,
            mime = null,
            subDir = WebBrowserPrefs.downloadDir(context)
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createTab(
        context: Context,
        url: String,
        manage: Boolean = false,
        incognito: Boolean = false,
        agentCreated: Boolean = false
    ): BrowserTab? {
        return try {
            val web = GuardedWebView(context)
            if (incognito && profileSupported) {
                // 命名 Profile：与默认存储互不可见，是无痕的官方手段（androidx MULTI_PROFILE）
                runCatching {
                    ProfileStore.getInstance().getOrCreateProfile(INCOGNITO_PROFILE)
                    // androidx.webkit 1.11 的绑定入口按 Profile 名设置
                    WebViewCompat.setProfile(web, INCOGNITO_PROFILE)
                }.onFailure {
                    FileLog.log("browser", "无痕 Profile 绑定失败，回退补偿法: " + it.message)
                }
            }
            web.settings.apply {
                // 真实浏览器：需支持 JavaScript 与登录（静态预览不满足要求）
                javaScriptEnabled = true
                // localStorage / sessionStorage 均由此项控制，现代站点的登录态多数依赖此处
                domStorageEnabled = true
                // 页面按自身宽度排版后再整体缩放：新闻/文档类页面若不如此会被压缩为窄条
                useWideViewPort = true
                loadWithOverviewMode = true
                // 缩放交由双指手势，不启用系统的 +/- 按钮（影响观感且与长按菜单争用位置）
                builtInZoomControls = false
                displayZoomControls = false
                // 禁止网页自行弹出新窗口：链接一律在当前标签中打开，标签仅由用户点击链接决定
                setSupportMultipleWindows(false)
                javaScriptCanOpenWindowsAutomatically = false
                // 仅放行 http/https：网页无法读取 App 私有目录中的文件
                allowFileAccess = false
                allowContentAccess = false
                // 许多旧站点在 https 页面中混用 http 资源，直接拦截会导致白屏；使用兼容模式按提示混合加载
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                // 移除 UA 中的 "; wv" 标记：部分站点（含 GitHub 登录页）对 WebView UA 另行处理
                if (defaultUserAgent == null) {
                    defaultUserAgent = userAgentString.replace("; wv", "")
                }
                userAgentString = userAgentFor(context)
                cacheMode = WebSettings.LOAD_DEFAULT
                // 网页文字随应用基准字号缩放：textZoom 只放大文字，图片与布局尺寸不变
                textZoom = textZoomPercent
            }
            CookieManager.getInstance().apply {
                setAcceptCookie(true)
                // 第三方 cookie 同样放行：OAuth 登录常涉及跨站跳转，拦截会停留在「授权成功但无法跳回」
                runCatching { setAcceptThirdPartyCookies(web, true) }
            }
            // 下载交给自管下载引擎：落到公共下载目录，记录写进 web 管理页的下载清单（支持暂停与恢复）
            web.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                // 恢复标签引发的下载不算用户操作：忽略一次，避免重复下载
                val restoredAt = restoredDownloadGuard.remove(url)
                if (restoredAt != null && System.currentTimeMillis() - restoredAt < 20_000) {
                    FileLog.log("browser", "忽略恢复标签触发的下载：" + browserHostOf(url))
                    return@setDownloadListener
                }
                ensureContext(context)
                DownloadHub.startPublic(
                    context = context,
                    url = url,
                    name = URLUtil.guessFileName(url, contentDisposition, mimeType),
                    mime = mimeType,
                    subDir = WebBrowserPrefs.downloadDir(context),
                    userAgent = userAgent
                )
            }
            val frame = FrameLayout(context)
            frame.addView(web, FrameLayout.LayoutParams(MATCH, MATCH))
            // 新建标签同样按当前主题上色：主题切换发生在页面打开之前时，不能等到下一次切换
            applyDark(web)
            val tab = BrowserTab(nextTabId++, web, frame, url, manage, incognito, agentCreated)
            tab.url = url
            // 长按菜单：链接类四项、图片类三项；只读态不弹菜单、也不交回默认行为。
            // 命中测试在 View 层完成，页面脚本对长按事件 preventDefault 是否影响 HitTestResult
            // 填充未核（调研 05#5）；若真机出现命中失效，落点换到 DOM 层重试。
            web.setOnLongClickListener {
                if (web.readOnly || manage) return@setOnLongClickListener true
                resolveLongPress(tab.id, web)
                true
            }
            // 回调中写入的是**该标签自身**的状态：多个标签各自记录标题与历史
            web.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                    handleUrl(view, request.url?.toString())

                @Deprecated("API 24 以下的旧签名，26 起系统都走上面那条")
                override fun shouldOverrideUrlLoading(view: WebView, url: String?): Boolean =
                    handleUrl(view, url)

                override fun onPageStarted(view: WebView, pageUrl: String?, favicon: Bitmap?) {
                    tab.loading = true
                    tab.progress = 0
                    // 新地址先按自适应走；完成后再由探测决定是否切到平铺，避免长页面在加载期间被当成单屏
                    tab.fitMode = PageFitMode.ADAPTIVE
                    sync(tab, view, pageUrl)
                }

                override fun onPageFinished(view: WebView, pageUrl: String?) {
                    tab.loading = false
                    sync(tab, view, pageUrl)
                    // 页面自带的顶部安全区留白：归零，顶栏收起后网页直接贴到屏幕最顶
                    applyTopGapFix(view)
                    // 单屏且无底部固定条的页面走平铺型；只写标签状态，不在这里改布局
                    probeFitMode(view, tab)
                    // 只读纵深不跨导航：页面每次完成按当前只读状态重注
                    if (tab.id in agentReadOnlyIds) {
                        (view as? GuardedWebView)?.let { it.readOnly = true }
                        applyDomGuard(tab, true)
                    }
                    // 浏览记录：管理页的「浏览记录」清单来源；无痕标签不落记录
                    if (!incognito && !manage) {
                        val current = pageUrl ?: view.url ?: ""
                        if (isHttpUrl(current)) {
                            WebHistoryStore.add(
                                BrowserState.sessionOf(tab.id).orEmpty(),
                                current,
                                view.title
                            )
                        }
                    }
                    // 记下有 Cookie 的站点：CookieManager 不能按域枚举，站点集靠这里与历史 host 并集拼出
                    if (!incognito && !manage) {
                        val current = pageUrl ?: view.url ?: ""
                        if (isHttpUrl(current)) {
                            val hasCookie = runCatching {
                                CookieManager.getInstance().getCookie(current)
                            }.getOrNull()?.takeIf { it.isNotBlank() }
                            if (hasCookie != null) {
                                WebCookieHostStore.record(view.context, browserHostOf(current))
                            }
                        }
                    }
                    // 登录成功时 cookie 仅在内存中；此处刷盘一次，进程被终止后再次进入仍可复用
                    flushCookies()
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    FileLog.log("browser", "渲染进程终止: crash=" + (detail?.didCrash() ?: false))
                    // 失效的 WebView 不可复用：主线程上移除并销毁；返回 true 阻止系统连带杀掉应用
                    Handler(Looper.getMainLooper()).post { close(tab.id) }
                    return true
                }
            }
            web.webChromeClient = object : WebChromeClient() {
                override fun onReceivedTitle(view: WebView, title: String?) {
                    if (!title.isNullOrBlank()) tab.title = title
                }

                override fun onProgressChanged(view: WebView, newProgress: Int) {
                    tab.progress = newProgress
                    if (newProgress >= 100) tab.loading = false
                }

                /**
                 * 视频全屏：官方接口要求宿主把传入的 view 接到自己的窗口上。
                 *
                 * 只读态不进全屏（全屏 view 不在 WebView 内，触摸守卫覆盖不到），立即回调隐藏；
                 * 正常态挂一个黑底容器到宿主窗口最上层，`onHideCustomView` 时移除并复位。
                 */
                override fun onShowCustomView(
                    view: View,
                    callback: CustomViewCallback
                ) {
                    if (tab.id in agentReadOnlyIds) {
                        callback.onCustomViewHidden()
                        return
                    }
                    if (customView != null) {
                        callback.onCustomViewHidden()
                        return
                    }
                    val activity = run {
                        // WebView 由 appContext 创建（findHostActivity 沿其 ContextWrapper 链
                        // 找不到 Activity）；依次兜底：挂树后 rootView 的 context → 全链找不到时
                        // 用 ensureContext 里 ActivityLifecycleCallbacks 记录的前台 Activity
                        runCatching { findHostActivity(view.rootView.context) }.getOrNull()
                            ?: findHostActivity(view.context)
                            ?: hostActivityRef.get()
                    } ?: run {
                        callback.onCustomViewHidden()
                        return
                    }
                    val decor = activity.window.decorView as? ViewGroup ?: run {
                        callback.onCustomViewHidden()
                        return
                    }
                    val container = FrameLayout(activity)
                    container.setBackgroundColor(0xFF000000.toInt())
                    container.addView(
                        view,
                        FrameLayout.LayoutParams(MATCH, MATCH)
                    )
                    @Suppress("DEPRECATION")
                    fullscreenSysUi = decor.systemUiVisibility
                    customView = view
                    customViewCallback = callback
                    fullscreenParent = decor
                    fullscreenTabId = tab.id
                    fullscreenActivity = activity
                    fullscreenWasPortrait =
                        activity.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
                    fullscreenPrevOrientation = activity.requestedOrientation
                    decor.addView(
                        container,
                        ViewGroup.LayoutParams(MATCH, MATCH)
                    )
                    // 视频横屏：进入全屏即转横屏（随传感器），MainActivity 在 configChanges 里
                    // 声明了 orientation|screenSize，旋转不重建 Activity、组合状态不丢
                    activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                }

                /**
                 * Chromium 实际走的三参入口（view, requestedOrientation, callback）：
                 * 基类默认空实现会让全屏自定义视图与横屏请求全部落空（V5 UI-1 根因），
                 * 因此三参委托到上面的二参实现，旋转与退出逻辑只写一份。
                 */
                override fun onShowCustomView(
                    view: View,
                    requestedOrientation: Int,
                    callback: CustomViewCallback
                ) {
                    onShowCustomView(view, callback)
                }

                override fun onHideCustomView() {
                    exitWebFullscreen()
                }
            }
            tab
        } catch (e: Throwable) {
            // 系统 WebView 被停用或降级时 new WebView 会直接抛出异常，不可使整个界面随之崩溃
            FileLog.log("browser", "WebView 创建失败: " + e.message)
            null
        }
    }

    // ── 长按菜单 ──

    /**
     * 长按命中解析：链接类（纯链接与图片链接）与纯图片类分别写菜单数据。
     *
     * 图片链接场景里 `hitTestResult.extra` 只给图片地址，链接地址要用 `requestFocusNodeHref`
     * 补取（消息三键 `url` / `title` / `src`）；纯链接也经同一条消息取文字，两次都异步，
     * 菜单数据在消息回来后一次性写入 [BrowserState.showLongPressMenu]。
     */
    private fun resolveLongPress(tabId: Long, web: WebView) {
        val hit = web.hitTestResult ?: return
        val handler = Handler(Looper.getMainLooper())
        val msg = Message()
        runCatching { web.requestFocusNodeHref(msg) }
            .onFailure { FileLog.log("browser", "长按命中补取失败: " + it.message) }
        handler.post {
            val data = msg.data
            val hrefUrl = data?.getString("url")
            val title = data?.getString("title").orEmpty()
            val src = data?.getString("src")
            when (hit.type) {
                WebView.HitTestResult.SRC_ANCHOR_TYPE -> BrowserState.showLongPressMenu(
                    WebLongPressMenu(
                        tabId = tabId,
                        linkUrl = hit.extra ?: hrefUrl ?: return@post,
                        imageUrl = null,
                        text = title
                    )
                )
                WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> BrowserState.showLongPressMenu(
                    WebLongPressMenu(
                        tabId = tabId,
                        linkUrl = hrefUrl ?: hit.extra ?: return@post,
                        imageUrl = hit.extra ?: src,
                        text = title
                    )
                )
                WebView.HitTestResult.IMAGE_TYPE -> BrowserState.showLongPressMenu(
                    WebLongPressMenu(
                        tabId = tabId,
                        linkUrl = null,
                        imageUrl = hit.extra ?: src ?: return@post,
                        text = title
                    )
                )
            }
        }
    }

    /** 下载目录内的唯一文件名：重名时按「名称 (序号).扩展名」递增，不覆盖已有文件。 */
    internal fun uniqueDownloadName(dir: File, rawName: String): String {
        val cleaned = rawName.replace('/', '_').replace('\\', '_').trim()
        val name = cleaned.ifBlank { "download" }
        if (!File(dir, name).exists()) return name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var index = 1
        while (true) {
            val candidate = base + " (" + index + ")" + ext
            if (!File(dir, candidate).exists()) return candidate
            index++
        }
    }

    /** 将网页状态同步回标签：当前地址与标题。 */
    private fun sync(tab: BrowserTab, view: WebView, pageUrl: String?) {
        val current = pageUrl ?: view.url
        if (!current.isNullOrBlank()) tab.url = current
        // 无法获取标题时浏览页会回退显示域名（见 BrowserTab.label），此处不填入占位文字
        val title = view.title
        if (!title.isNullOrBlank()) tab.title = title
        // 地址变化后更新跨进程恢复用的清单（延迟合并，不阻塞页面回调）
        persistTabs()
    }

    /**
     * 仅放行 http/https 在浏览器内加载；mailto / tel / market 交由系统处理。
     * 其余 scheme（含 intent: / file: / content: / 自定义 scheme）一律丢弃并记日志，
     * 既不让未知 scheme 覆盖当前页面，也避免网页借本应用身份拉起任意组件。
     */
    private fun handleUrl(view: WebView, raw: String?): Boolean {
        if (raw.isNullOrBlank()) return true
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return true
        val scheme = uri.scheme?.lowercase() ?: return true
        if (scheme == "http" || scheme == "https") return false
        if (scheme !in EXTERNAL_SCHEMES) {
            FileLog.log("browser", "已忽略非白名单 scheme: " + scheme)
            return true
        }
        runCatching {
            view.context.startActivity(Intent(Intent.ACTION_VIEW, uri))
        }.onFailure { FileLog.log("browser", "外部 scheme 打不开: " + scheme) }
        return true
    }
}

private val EXTERNAL_SCHEMES = setOf("mailto", "tel", "market")

/** 长按菜单的待展示数据：链接类四项、图片类三项，浏览页按 [linkUrl] 与 [imageUrl] 分派。 */
internal data class WebLongPressMenu(
    val tabId: Long,
    /** 链接地址；纯图片命中时为 null。 */
    val linkUrl: String?,
    /** 图片地址；纯链接命中时为 null。 */
    val imageUrl: String?,
    /** 链接文字（复制文本用），可能为空串。 */
    val text: String
)

/** Compose 拿到的 Context 常被包一层主题壳，逐层解开才拿得到宿主 Activity（全屏容器要挂窗口）。 */
private tailrec fun findHostActivity(context: Context?): android.app.Activity? = when (context) {
    null -> null
    is android.app.Activity -> context
    is android.content.ContextWrapper -> findHostActivity(context.baseContext)
    else -> null
}

/**
 * 判断「是否为同一网址」所用的键：忽略首尾空白、末尾斜杠与大小写。
 *
 * 仅执行此层归一化：查询串与锚点必须原样保留（同页面的不同分页、不同小节属于不同地址），
 * 继续剥离（去除 www、补默认端口等）会将本就不同的地址视为同一个。
 */
internal fun urlKeyOf(url: String?): String {
    if (url.isNullOrBlank()) return ""
    return url.trim().trimEnd('/').lowercase()
}

/** 标签上显示的地址：长地址仅保留域名，完整 URL 在页面内查看。 */
internal fun browserHostOf(url: String?): String {
    if (url.isNullOrBlank()) return ""
    return runCatching {
        val uri = Uri.parse(url)
        uri.host ?: url
    }.getOrDefault(url)
}
