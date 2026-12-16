package com.zmf.agent.feature.chat

import android.content.Context
import android.webkit.CookieManager
import com.zmf.agent.capability.port.DomResult
import com.zmf.agent.capability.port.WebDataControl
import com.zmf.agent.core.log.FileLog
import com.zmf.agent.core.store.DownloadStore
import com.zmf.agent.infra.download.DownloadHub
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** 把用户输入或模型给的值归一成站点名（去掉协议、路径与首尾空白，小写）。 */
internal fun normalizeSiteHost(input: String): String {
    val text = input.trim().lowercase()
    val withoutScheme = text.removePrefix("https://").removePrefix("http://")
    return withoutScheme.substringBefore('/').substringBefore('?').substringBefore('#').trim()
}

/** 站点名是否合法：非空、无空白、无路径分隔符。 */
internal fun isValidSiteHost(host: String): Boolean =
    host.isNotEmpty() && host.none { it.isWhitespace() || it == '/' || it == '?' || it == '#' } &&
        (host.contains('.') || host == "localhost" || host.startsWith("127.") || host.contains(':'))

/** Cookie 名是否合法：非空且不含分隔符与空白。 */
internal fun isValidCookieName(name: String): Boolean =
    name.isNotEmpty() && name.none { it == '=' || it == ';' || it == ',' || it.isWhitespace() }

/** Cookie 值是否合法：不含分号、换行与空字节。 */
internal fun isValidCookieValue(value: String): Boolean =
    value.none { it == ';' || it == '\n' || it == '\r' || it == '\u0000' }

/** 待处理页面下载请求的纯数据视图，供端口返回与单测复用。 */
internal data class PendingDownloadItem(
    val tabId: Long,
    val url: String,
    val name: String,
    val mime: String,
    val time: Long
)

/** 书签上移计划：[found] 表示地址存在；[moved] 表示实际移动；[order] 为上移后的 1 起顺序。 */
internal data class BookmarkMovePlan(
    val found: Boolean,
    val moved: Boolean,
    val order: Int
)

/** 书签在全局书签表中的 1 起顺序；找不到返回 0。 */
internal fun bookmarkOrderOf(entries: List<WebBookmarkEntry>, url: String): Int =
    entries.indexOfFirst { it.url == url } + 1

/** 按当前全局表计算书签上移结果，不写盘；首行成功但 moved=false。 */
internal fun planBookmarkMoveUp(entries: List<WebBookmarkEntry>, url: String): BookmarkMovePlan {
    val index = entries.indexOfFirst { it.url == url }
    if (index < 0) return BookmarkMovePlan(found = false, moved = false, order = 0)
    if (index == 0) return BookmarkMovePlan(found = true, moved = false, order = 1)
    return BookmarkMovePlan(found = true, moved = true, order = index)
}

/** 书签清单的端口载荷：order 取全局管理页顺序（1 起），home_visible 取主页显示开关。 */
internal fun bookmarkListJson(
    entries: List<WebBookmarkEntry>,
    query: String?,
    limit: Int
): JSONArray {
    val word = query?.trim().orEmpty()
    val shown = if (word.isEmpty()) entries else entries.filter {
        it.title.contains(word, ignoreCase = true) || it.url.contains(word, ignoreCase = true)
    }
    val array = JSONArray()
    shown.take(limit).forEach { entry ->
        array.put(
            JSONObject()
                .put("url", entry.url)
                .put("title", entry.title)
                .put("time", entry.time)
                .put("order", bookmarkOrderOf(entries, entry.url))
                .put("home_visible", entry.homeVisible)
        )
    }
    return array
}

/** 待处理页面下载请求的端口载荷。 */
internal fun pendingDownloadsJson(items: List<PendingDownloadItem>): JSONArray {
    val array = JSONArray()
    items.forEach { item ->
        array.put(
            JSONObject()
                .put("tab_id", item.tabId.toString())
                .put("url", item.url)
                .put("name", item.name)
                .put("mime", item.mime)
                .put("time", item.time)
        )
    }
    return array
}

/**
 * 浏览器数据与标签管理端口的实现：直接复用 web 管理页的同一批存储与浏览器状态。
 *
 * 读写均在应用进程内完成，不打开网页、不触发界面跳转；标签动作走 [BrowserState] 与
 * [BrowserHolder]，Cookie 与设置走系统 [CookieManager] 与 [WebBrowserPrefs]。
 */
internal object WebDataAutomation : WebDataControl {

    private const val TAG = "browser"

    @Volatile
    private var app: Context? = null

    override fun bind(context: Context) {
        val application = context.applicationContext
        app = application
        BrowserHolder.ensureContext(application)
    }

    private fun fail(code: String, message: String): DomResult = DomResult.Failure(code, message)

    private fun ok(build: JSONObject.() -> Unit): DomResult =
        DomResult.Ok(JSONObject().apply(build).toString())

    private val confirmRequired = DomResult.Failure(
        "E_CONFIRM_REQUIRED",
        "该操作不可恢复，请先向用户确认，再以 confirm=true 重试"
    )

    private fun requiredApp(): Context? = app ?: BrowserHolder.contextOrNull()

    // ── 标签 ──

    override suspend fun tabsList(sessionId: String): DomResult {
        val list = BrowserState.tabsFor(sessionId)
        val active = BrowserState.activeFor(sessionId)?.id
        val array = JSONArray()
        list.forEach { tab ->
            array.put(
                JSONObject()
                    .put("tab_id", tab.id.toString())
                    .put("title", tab.label)
                    .put("url", if (tab.manage) "" else tab.url)
                    .put("loading", tab.loading)
                    .put("active", tab.id == active)
                    .put("owner", if (tab.agentCreated) "agent" else "user")
                    .put("silent", BrowserState.isSilent(tab.id))
                    .put("incognito", tab.incognito)
                    .put("manage", tab.manage)
            )
        }
        return ok {
            put("session_id", sessionId)
            put("count", array.length())
            put("tabs", array)
        }
    }

    override suspend fun tabActivate(sessionId: String, tabId: String?): DomResult {
        val id = tabId?.trim().orEmpty().ifEmpty { return fail("E_INVALID_ARGUMENT", "缺少参数 tab_id") }
        val tab = BrowserState.tabsFor(sessionId).firstOrNull { it.id.toString() == id }
            ?: return fail("E_TAB_NOT_FOUND", "该会话没有这个标签：" + id + "；可用 browser_tabs 的 action=list 取当前清单")
        if (BrowserState.isSilent(tab.id)) {
            return fail("E_TAB_SILENT", "该标签处于静默占用，先用 browser_present 设为前台再切换")
        }
        BrowserState.activateFor(sessionId, tab.id)
        return ok {
            put("ok", true)
            put("active_tab_id", tab.id.toString())
            put("title", tab.label)
        }
    }

    override suspend fun tabClose(sessionId: String, tabId: String?): DomResult {
        val id = tabId?.trim()?.ifEmpty { null }
            ?: BrowserState.activeFor(sessionId)?.id?.toString()
            ?: return fail("E_BROWSER_NO_PAGE", "该会话没有可关闭的标签")
        val tab = BrowserState.tabsFor(sessionId).firstOrNull { it.id.toString() == id }
            ?: return fail("E_TAB_NOT_FOUND", "该会话没有这个标签：" + id)
        val closed = withContext(Dispatchers.Main) { BrowserHolder.closeInSession(sessionId, tab.id) }
        if (!closed) {
            return fail("E_TAB_NOT_FOUND", "关闭标签失败：该标签已不存在")
        }
        FileLog.log(TAG, "助手关闭标签 tab=" + id + " 会话=" + sessionId)
        return ok {
            put("ok", true)
            put("closed_tab_id", id)
            put("remaining", BrowserState.tabsFor(sessionId).size)
        }
    }

    override suspend fun tabNavigate(sessionId: String, tabId: String?, direction: String): DomResult {
        val tab = resolveTab(sessionId, tabId) ?: return fail("E_BROWSER_NO_PAGE", "该会话没有可操作的标签")
        val moved = withContext(Dispatchers.Main) {
            runCatching {
                when (direction.lowercase()) {
                    "back" -> if (tab.web.canGoBack()) {
                        tab.web.goBack()
                        true
                    } else {
                        false
                    }
                    "forward" -> if (tab.web.canGoForward()) {
                        tab.web.goForward()
                        true
                    } else {
                        false
                    }
                    "reload" -> {
                        tab.web.reload()
                        true
                    }
                    else -> false
                }
            }.getOrDefault(false)
        }
        if (direction.lowercase() !in setOf("back", "forward", "reload")) {
            return fail("E_INVALID_ARGUMENT", "direction 只接受 back、forward 或 reload")
        }
        return ok {
            put("ok", true)
            put("direction", direction.lowercase())
            put("moved", moved)
            put("tab_id", tab.id.toString())
            put("url", tab.url)
        }
    }

    /** 该会话的标签：tabId 为空白时取活动标签。 */
    private fun resolveTab(sessionId: String, tabId: String?): BrowserTab? {
        val id = tabId?.trim()?.ifEmpty { null }
        return if (id == null) BrowserState.activeFor(sessionId)
        else BrowserState.tabsFor(sessionId).firstOrNull { it.id.toString() == id }
    }

    // ── 浏览记录 ──

    override suspend fun historyList(query: String?, limit: Int): DomResult {
        val context = requiredApp() ?: return unavailable()
        val all = WebHistoryStore.entries(context)
        val word = query?.trim().orEmpty()
        val shown = if (word.isEmpty()) all else all.filter {
            it.title.contains(word, ignoreCase = true) || it.url.contains(word, ignoreCase = true)
        }
        val array = JSONArray()
        shown.take(limit).forEach { entry ->
            array.put(
                JSONObject()
                    .put("url", entry.url)
                    .put("title", entry.title)
                    .put("time", entry.time)
                    .put("host", browserHostOf(entry.url))
            )
        }
        return ok {
            put("total", all.size)
            put("count", array.length())
            put("entries", array)
        }
    }

    override suspend fun historyRemove(url: String, time: Long?): DomResult {
        val context = requiredApp() ?: return unavailable()
        val target = url.trim()
        if (target.isEmpty()) return fail("E_INVALID_ARGUMENT", "缺少参数 url")
        val matches = WebHistoryStore.entries(context)
            .filter { it.url == target && (time == null || it.time == time) }
        if (matches.isEmpty()) {
            return fail("E_NOT_FOUND", "浏览记录里没有这个地址：" + target)
        }
        WebHistoryStore.removeMany(context, matches)
        return ok {
            put("ok", true)
            put("removed", matches.size)
        }
    }

    override suspend fun historyClear(confirm: Boolean): DomResult {
        if (!confirm) return confirmRequired
        val context = requiredApp() ?: return unavailable()
        val count = WebHistoryStore.entries(context).size
        WebHistoryStore.clear(context)
        return ok {
            put("ok", true)
            put("cleared", count)
        }
    }

    // ── 书签 ──

    override suspend fun bookmarkList(query: String?, limit: Int): DomResult {
        val context = requiredApp() ?: return unavailable()
        val all = WebBookmarkStore.entries(context)
        val array = bookmarkListJson(all, query, limit)
        return ok {
            put("total", all.size)
            put("count", array.length())
            put("bookmarks", array)
        }
    }

    override suspend fun bookmarkAdd(url: String, title: String?): DomResult {
        val context = requiredApp() ?: return unavailable()
        val clean = url.trim()
        if (!BrowserHolder.isHttpUrl(clean)) {
            return fail("E_INVALID_ARGUMENT", "只支持 http 或 https 地址：" + clean)
        }
        if (WebBookmarkStore.contains(context, clean)) {
            return fail("E_ALREADY_EXISTS", "这个地址已在书签中：" + clean)
        }
        val label = title?.trim().orEmpty().ifEmpty { browserHostOf(clean) }
        val entry = WebBookmarkStore.add(context, clean, label)
            ?: return fail("E_ALREADY_EXISTS", "这个地址已在书签中：" + clean)
        return ok {
            put("ok", true)
            put("url", entry.url)
            put("title", entry.title)
        }
    }

    override suspend fun bookmarkRename(url: String, title: String): DomResult {
        val context = requiredApp() ?: return unavailable()
        val clean = url.trim()
        val label = title.trim()
        if (label.isEmpty()) return fail("E_INVALID_ARGUMENT", "标题不能为空；要用域名显示请直接传域名")
        val updated = WebBookmarkStore.rename(context, clean, label)
            ?: return fail("E_NOT_FOUND", "书签里没有这个地址：" + clean)
        return ok {
            put("ok", true)
            put("url", updated.url)
            put("title", updated.title)
        }
    }

    override suspend fun bookmarkRemove(url: String, confirm: Boolean): DomResult {
        if (!confirm) return confirmRequired
        val context = requiredApp() ?: return unavailable()
        val removed = WebBookmarkStore.remove(context, url.trim())
            ?: return fail("E_NOT_FOUND", "书签里没有这个地址：" + url.trim())
        return ok {
            put("ok", true)
            put("url", removed.url)
            put("title", removed.title)
        }
    }

    override suspend fun bookmarkSetHomeVisible(url: String, visible: Boolean): DomResult {
        val context = requiredApp() ?: return unavailable()
        val clean = url.trim()
        val all = WebBookmarkStore.entries(context)
        val order = bookmarkOrderOf(all, clean)
        if (order == 0) return fail("E_NOT_FOUND", "书签里没有这个地址：" + clean)
        WebBookmarkStore.setHomeVisible(context, clean, visible)
        return ok {
            put("ok", true)
            put("url", clean)
            put("home_visible", visible)
            put("order", order)
        }
    }

    override suspend fun bookmarkMoveUp(url: String): DomResult {
        val context = requiredApp() ?: return unavailable()
        val clean = url.trim()
        val all = WebBookmarkStore.entries(context)
        val plan = planBookmarkMoveUp(all, clean)
        if (!plan.found) return fail("E_NOT_FOUND", "书签里没有这个地址：" + clean)
        if (plan.moved) WebBookmarkStore.moveUp(context, clean)
        return ok {
            put("ok", true)
            put("url", clean)
            put("moved", plan.moved)
            put("order", plan.order)
        }
    }

    // ── Cookie ──

    override suspend fun cookieList(sessionId: String, site: String?): DomResult {
        val context = requiredApp() ?: return unavailable()
        val host = site?.trim()?.ifEmpty { null }?.let { normalizeSiteHost(it) }
        if (host != null) {
            if (!isValidSiteHost(host)) return fail("E_INVALID_ARGUMENT", "站点名不合法：" + site)
            val pairs = withContext(Dispatchers.Main) {
                cookiePairsOf(host, BrowserHolder.cookieManagerFor(sessionId))
            }
            val login = WebLoginCookieStore.entries(context, sessionId, host)
            val array = JSONArray()
            pairs.forEach { pair -> array.put(JSONObject().put("name", pair.name).put("value", pair.value)) }
            val loginArray = JSONArray()
            login.forEach { entry ->
                val value = pairs.firstOrNull { it.name == entry.name }?.value
                val item = JSONObject()
                    .put("name", entry.name)
                    .put("captured_at", entry.capturedAt)
                    .put("paths", JSONArray(entry.paths))
                    .put("value_available", value != null)
                if (value != null) item.put("value", value)
                loginArray.put(item)
            }
            return ok {
                put("site", host)
                put("count", pairs.size)
                put("cookies", array)
                put("login_count", login.size)
                put("login_cookies", loginArray)
                put(
                    "login_note",
                    "登录 Cookie 按页面脚本不可读识别（document.cookie 取不到）；能取得值时同时返回 value；" +
                        "按名称发送过期指令不保证清除全部非根路径项"
                )
            }
        }
        val sites = cookieSites(sessionId)
        val array = JSONArray()
        sites.forEach { item ->
            val count = withContext(Dispatchers.Main) {
                cookiePairsOf(item, BrowserHolder.cookieManagerFor(sessionId)).size
            }
            val loginCount = WebLoginCookieStore.entries(context, sessionId, item).size
            array.put(
                JSONObject()
                    .put("site", item)
                    .put("count", count)
                    .put("login_count", loginCount)
            )
        }
        return ok {
            put("count", array.length())
            put("sites", array)
            put("note", "站点来自当前 Web 作用域的记录与标签；count 为 CookieManager 返回条目数，login_count 为识别出的登录 Cookie 名称条数")
        }
    }

    /** 可管理的站点集：当前 Web 作用域记录的站点 ∪ 该作用域全部标签（主会话与子智能体）的站点。 */
    private fun cookieSites(sessionId: String): List<String> {
        val context = requiredApp() ?: return emptyList()
        val scope = webScopeOf(sessionId)
        val hosts = BrowserState.tabsInScope(scope).map { browserHostOf(it.url) } +
            WebCookieHostStore.hosts(context, scope)
        return hosts.filterNot { isInternalCookieHost(it) }.distinct()
    }

    override suspend fun cookieAdd(sessionId: String, site: String, name: String, value: String): DomResult {
        val context = requiredApp() ?: return unavailable()
        val host = normalizeSiteHost(site)
        if (!isValidSiteHost(host)) return fail("E_INVALID_ARGUMENT", "站点名不合法：" + site)
        val cleanName = name.trim()
        if (!isValidCookieName(cleanName)) return fail("E_INVALID_ARGUMENT", "Cookie 名不合法：" + name)
        if (!isValidCookieValue(value) || value.isEmpty()) return fail("E_INVALID_ARGUMENT", "Cookie 值不合法：" + value)
        val written = withContext(Dispatchers.Main) {
            runCatching {
                val manager = BrowserHolder.cookieManagerFor(sessionId)
                manager.setCookie("https://" + host, cleanName + "=" + value + "; path=/")
                manager.flush()
                // setCookie 没有返回值，回读确认写入成功
                parseCookiePairs(manager.getCookie("https://" + host))
                    .any { it.name == cleanName && it.value == value }
            }.getOrDefault(false)
        }
        if (!written) return fail("E_BROWSER_UNAVAILABLE", "系统 Cookie 服务未就绪，无法写入")
        WebCookieHostStore.record(context, sessionId, host)
        // 同名项已可读，登录名称记录里不再保留旧条目
        WebLoginCookieStore.remove(context, sessionId, host, cleanName)
        return ok {
            put("ok", true)
            put("site", host)
            put("name", cleanName)
        }
    }

    override suspend fun cookieRemove(sessionId: String, site: String, name: String?): DomResult {
        val context = requiredApp() ?: return unavailable()
        val host = normalizeSiteHost(site)
        if (!isValidSiteHost(host)) return fail("E_INVALID_ARGUMENT", "站点名不合法：" + site)
        val cleanName = name?.trim()?.ifEmpty { null }
        val loginEntries = WebLoginCookieStore.entries(context, sessionId, host)
        var readableRemoved = 0
        var loginRemoved = 0
        withContext(Dispatchers.Main) {
            val manager = BrowserHolder.cookieManagerFor(sessionId)
            if (cleanName != null) {
                if (cookiePairsOf(host, manager).any { it.name == cleanName }) {
                    expireCookie(host, cleanName, manager)
                    readableRemoved = 1
                }
                loginEntries.firstOrNull { it.name == cleanName }?.let { entry ->
                    expireLoginCookie(host, cleanName, entry.paths, manager)
                    loginRemoved = 1
                }
            } else {
                val pairs = cookiePairsOf(host, manager)
                pairs.forEach { expireCookie(host, it.name, manager) }
                readableRemoved = pairs.size
                loginEntries.forEach { expireLoginCookie(host, it.name, it.paths, manager) }
                loginRemoved = loginEntries.size
            }
        }
        if (readableRemoved == 0 && loginRemoved == 0) {
            return fail(
                "E_NOT_FOUND",
                "该站点没有这个 Cookie 名称：可读项与已捕获的登录项里都没有；先用 action=list 核对名称"
            )
        }
        if (cleanName == null) {
            WebLoginCookieStore.clearHost(context, sessionId, host)
            WebCookieHostStore.clear(context, sessionId)
        } else if (loginRemoved > 0) {
            WebLoginCookieStore.remove(context, sessionId, host, cleanName)
        }
        FileLog.log(
            TAG,
            "助手删除 Cookie host=" + host + " name=" + (cleanName ?: "*") +
                " 可读=" + readableRemoved + " 登录=" + loginRemoved
        )
        return ok {
            put("ok", true)
            put("site", host)
            put("removed", readableRemoved)
            put("login_removed", loginRemoved)
        }
    }

    override suspend fun cookieClear(sessionId: String, confirm: Boolean): DomResult {
        if (!confirm) return confirmRequired
        val context = requiredApp() ?: return unavailable()
        withContext(Dispatchers.Main) {
            runCatching {
                val manager = BrowserHolder.cookieManagerFor(sessionId)
                manager.removeAllCookies(null)
                manager.flush()
            }
        }
        WebCookieHostStore.clear(context, sessionId)
        WebLoginCookieStore.clearScope(context, sessionId)
        return ok {
            put("ok", true)
            put("login_cleared", true)
        }
    }

    // ── 下载 ──

    override suspend fun downloadList(sessionId: String, limit: Int): DomResult {
        val context = requiredApp() ?: return unavailable()
        adoptLegacyBrowserDownloads(context, sessionId)
        val scope = webScopeOf(sessionId)
        val all = DownloadStore.entries(context).filter {
            it.scope == DownloadHub.SCOPE_BROWSER && belongsToWebScope(it.sessionId, scope)
        }
        val array = JSONArray()
        all.take(limit).forEach { entry ->
            val state = downloadStateOf(context, entry)
            array.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("name", entry.name)
                    .put("url", entry.url)
                    .put("time", entry.time)
                    .put("managed", entry.managed)
                    .put("phase", state.phase.name.lowercase())
                    .put("done", state.done)
                    .put("total", state.total)
                    .put("error", state.error)
                    .put("local_uri", entry.localUri)
            )
        }
        return ok {
            put("total", all.size)
            put("count", array.length())
            put("downloads", array)
            put("pending_downloads", pendingDownloadsJson(pendingDownloadItems(sessionId)))
        }
    }

    private fun pendingDownloadItems(sessionId: String): List<PendingDownloadItem> =
        BrowserHolder.pendingDownloads(sessionId).map { item ->
            PendingDownloadItem(
                tabId = item.tabId,
                url = item.url,
                name = item.name,
                mime = item.mime,
                time = item.time
            )
        }

    override suspend fun downloadPending(sessionId: String): DomResult {
        val array = pendingDownloadsJson(pendingDownloadItems(sessionId))
        return ok {
            put("session_id", sessionId)
            put("count", array.length())
            put("pending", array)
            put("consumed", false)
        }
    }

    override suspend fun downloadAction(
        sessionId: String,
        id: Long,
        action: String,
        confirm: Boolean
    ): DomResult {
        val context = requiredApp() ?: return unavailable()
        adoptLegacyBrowserDownloads(context, sessionId)
        val scope = webScopeOf(sessionId)
        val entry = DownloadStore.find(context, id)
            ?: return fail("E_NOT_FOUND", "下载清单里没有这个 id：" + id + "；用 browser_downloads 的 action=list 取当前清单")
        if (entry.scope != DownloadHub.SCOPE_BROWSER ||
            !belongsToWebScope(entry.sessionId, scope)
        ) {
            return fail("E_NOT_FOUND", "当前 Web 作用域的下载清单里没有这个 id：" + id)
        }
        when (action.lowercase()) {
            "pause" -> {
                if (!entry.managed) return fail("E_NOT_SUPPORTED", "旧版系统下载记录不支持暂停")
                DownloadHub.pause(context, id)
                return ok {
                    put("ok", true)
                    put("id", id)
                    put("phase", "paused")
                }
            }
            "resume", "retry" -> {
                if (!entry.managed) {
                    // 旧系统记录：用原地址与原名新建自管任务，再删旧记录
                    val created = DownloadHub.startPublic(
                        context = context,
                        url = entry.url,
                        name = entry.name,
                        mime = entry.mimeType.takeIf { it.isNotBlank() },
                        subDir = "",
                        scope = DownloadHub.SCOPE_BROWSER,
                        sessionId = scope
                    )
                        ?: return fail("E_BROWSER_UNAVAILABLE", "无法重新开始下载：应用上下文尚未就绪")
                    DownloadHub.removeRecord(context, listOf(entry))
                    return ok {
                        put("ok", true)
                        put("id", created.id)
                        put("name", created.name)
                        put("phase", "pending")
                    }
                }
                DownloadHub.resume(context, id)
                return ok {
                    put("ok", true)
                    put("id", id)
                    put("phase", "running")
                }
            }
            "cancel" -> {
                DownloadHub.cancelAndRemove(context, listOf(entry))
                return ok {
                    put("ok", true)
                    put("removed", id)
                }
            }
            "remove_record" -> {
                DownloadHub.removeRecord(context, listOf(entry))
                return ok {
                    put("ok", true)
                    put("removed", id)
                }
            }
            "delete_file" -> {
                if (!confirm) return confirmRequired
                if (!entry.managed) {
                    return fail(
                        "E_NOT_SUPPORTED",
                        "该文件由旧版系统下载器创建，本应用没有删除权限；请提示用户在系统「文件」中删除"
                    )
                }
                if (!DownloadHub.deleteFile(context, entry)) {
                    return fail("E_DELETE_FAILED", "删除文件失败：文件可能已被移除")
                }
                return ok {
                    put("ok", true)
                    put("id", id)
                    put("record_kept", true)
                }
            }
            else -> return fail("E_INVALID_ARGUMENT", "action 只接受 pause、resume、retry、cancel、remove_record 或 delete_file")
        }
    }

    override suspend fun downloadClear(sessionId: String, confirm: Boolean): DomResult {
        if (!confirm) return confirmRequired
        val context = requiredApp() ?: return unavailable()
        adoptLegacyBrowserDownloads(context, sessionId)
        val scope = webScopeOf(sessionId)
        val entries = DownloadStore.entries(context).filter {
            it.scope == DownloadHub.SCOPE_BROWSER && belongsToWebScope(it.sessionId, scope)
        }
        DownloadHub.clearRecords(context, entries)
        return ok {
            put("ok", true)
            put("cleared", entries.size)
        }
    }

    // ── 设置与数据 ──

    override suspend fun settingsGet(sessionId: String): DomResult {
        val context = requiredApp() ?: return unavailable()
        val scope = webScopeOf(sessionId)
        val engine = WebBrowserPrefs.searchEngine(context)
        val engines = JSONArray()
        WebSearchEngines.all(context).forEach { item ->
            engines.put(
                JSONObject()
                    .put("id", item.id)
                    .put("name", item.name)
                    .put("builtin", WebSearchEngines.builtins.any { it.id == item.id })
            )
        }
        return ok {
            put("desktop_mode", WebBrowserPrefs.desktopMode(context, scope))
            put("search_engine", JSONObject().put("id", engine.id).put("name", engine.name))
            put("search_engines", engines)
            put("clear_on_exit", WebBrowserPrefs.clearOnExit(context))
            put("isolation_supported", BrowserHolder.profileSupported)
        }
    }

    override suspend fun settingsSet(sessionId: String, key: String, value: String): DomResult {
        val context = requiredApp() ?: return unavailable()
        val raw = value.trim()
        when (key.lowercase()) {
            "desktop_mode" -> {
                val on = parseBool(raw) ?: return fail("E_INVALID_ARGUMENT", "value 只接受 true 或 false")
                withContext(Dispatchers.Main) { BrowserHolder.setDesktopMode(context, webScopeOf(sessionId), on) }
                return ok {
                    put("ok", true)
                    put("desktop_mode", on)
                }
            }
            "clear_on_exit" -> {
                val on = parseBool(raw) ?: return fail("E_INVALID_ARGUMENT", "value 只接受 true 或 false")
                WebBrowserPrefs.setClearOnExit(context, on)
                WebExitGuardService.sync(context, on)
                return ok {
                    put("ok", true)
                    put("clear_on_exit", on)
                }
            }
            "search_engine" -> {
                val engine = WebSearchEngines.all(context).firstOrNull { it.id == raw }
                    ?: return fail(
                        "E_INVALID_ARGUMENT",
                        "没有这个搜索引擎：" + raw + "；可用 " + WebSearchEngines.all(context).joinToString("、") { it.id }
                    )
                WebBrowserPrefs.setSearchEngine(context, engine.id)
                return ok {
                    put("ok", true)
                    put("search_engine", JSONObject().put("id", engine.id).put("name", engine.name))
                }
            }
            else -> return fail(
                "E_INVALID_ARGUMENT",
                "key 只接受 desktop_mode、search_engine 或 clear_on_exit"
            )
        }
    }

    override suspend fun clearData(sessionId: String, kinds: List<String>, confirm: Boolean): DomResult {
        if (!confirm) return confirmRequired
        val context = requiredApp() ?: return unavailable()
        val wanted = kinds.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet().ifEmpty { setOf("all") }
        val known = setOf("cookies", "storage", "history", "downloads", "bookmarks", "all")
        val unknown = wanted - known
        if (unknown.isNotEmpty()) {
            return fail("E_INVALID_ARGUMENT", "不支持的清除项：" + unknown.joinToString("、") + "；可用 cookies、storage、history、downloads、bookmarks、all")
        }
        val scope = webScopeOf(sessionId)
        val doAll = "all" in wanted
        val cleared = mutableListOf<String>()
        if (doAll || "cookies" in wanted) {
            withContext(Dispatchers.Main) {
                runCatching {
                    val manager = BrowserHolder.cookieManagerFor(scope)
                    manager.removeAllCookies(null)
                    manager.flush()
                }
            }
            WebCookieHostStore.clear(context, scope)
            WebLoginCookieStore.clearScope(context, scope)
            cleared.add("cookies")
        }
        if (doAll || "storage" in wanted) {
            withContext(Dispatchers.Main) {
                runCatching { BrowserHolder.webStorageFor(scope).deleteAllData() }
            }
            cleared.add("storage")
        }
        if (doAll || "history" in wanted) {
            WebHistoryStore.clearAll(context)
            cleared.add("history")
        }
        if (doAll || "downloads" in wanted) {
            adoptLegacyBrowserDownloads(context, sessionId)
            val entries = DownloadStore.entries(context).filter {
                it.scope == DownloadHub.SCOPE_BROWSER && belongsToWebScope(it.sessionId, scope)
            }
            DownloadHub.clearRecords(context, entries)
            cleared.add("downloads")
        }
        if ("bookmarks" in wanted) {
            val entries = WebBookmarkStore.entries(context)
            WebBookmarkStore.removeAll(context, entries)
            cleared.add("bookmarks")
        }
        FileLog.log(TAG, "助手清除浏览器数据：" + cleared.joinToString(","))
        return ok {
            put("ok", true)
            put("cleared", JSONArray(cleared))
        }
    }

    private fun parseBool(raw: String): Boolean? = when (raw.lowercase()) {
        "true", "1", "on", "开", "是" -> true
        "false", "0", "off", "关", "否" -> false
        else -> null
    }

    // ── 搜索 ──

    override suspend fun search(
        sessionId: String,
        query: String,
        engineId: String?,
        newTab: Boolean,
        foreground: Boolean,
        incognito: Boolean,
        allowPublicDownload: Boolean
    ): DomResult {
        val context = requiredApp() ?: return unavailable()
        val text = query.trim()
        if (text.isEmpty()) return fail("E_INVALID_ARGUMENT", "缺少参数 query")
        val engine = engineId?.trim()?.ifEmpty { null }?.let { id ->
            WebSearchEngines.all(context).firstOrNull { it.id == id }
                ?: return fail(
                    "E_INVALID_ARGUMENT",
                    "没有这个搜索引擎：" + id + "；可用 " + WebSearchEngines.all(context).joinToString("、") { it.id }
                )
        } ?: WebBrowserPrefs.searchEngine(context)
        val url = WebSearchEngines.resolve(text, engine)
            ?: return fail("E_INVALID_ARGUMENT", "无法解析输入：" + text)
        val opened = BrowserAutomation.open(
            sessionId,
            url,
            newTab,
            context,
            incognito = incognito,
            allowPublicDownload = allowPublicDownload
        )
        if (opened !is DomResult.Ok) return opened
        val payload = runCatching { JSONObject(opened.payload) }.getOrNull() ?: JSONObject()
        val tabId = payload.optString("tab_id", "")
        if (!foreground && tabId.isNotEmpty()) {
            val presented = BrowserAutomation.present(sessionId, tabId, false)
            if (presented !is DomResult.Ok) return presented
        }
        return ok {
            put("ok", true)
            put("url", url)
            put("engine", engine.name)
            put("tab_id", tabId)
            put("silent", !foreground || payload.optBoolean("silent", false))
        }
    }

    private fun unavailable(): DomResult =
        DomResult.Failure("E_BROWSER_UNAVAILABLE", "浏览器服务尚未就绪：无法通过调整参数解决，待服务就绪后重试")
}
