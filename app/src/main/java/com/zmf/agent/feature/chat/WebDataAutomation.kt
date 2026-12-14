package com.zmf.agent.feature.chat

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebStorage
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

    override suspend fun historyList(sessionId: String, query: String?, limit: Int): DomResult {
        val context = requiredApp() ?: return unavailable()
        val all = WebHistoryStore.entries(context, sessionId)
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
            put("session_id", sessionId)
            put("total", all.size)
            put("count", array.length())
            put("entries", array)
        }
    }

    override suspend fun historyRemove(sessionId: String, url: String, time: Long?): DomResult {
        val context = requiredApp() ?: return unavailable()
        val target = url.trim()
        if (target.isEmpty()) return fail("E_INVALID_ARGUMENT", "缺少参数 url")
        val matches = WebHistoryStore.entries(context, sessionId)
            .filter { it.url == target && (time == null || it.time == time) }
        if (matches.isEmpty()) {
            return fail("E_NOT_FOUND", "该会话的浏览记录里没有这个地址：" + target)
        }
        WebHistoryStore.removeMany(context, sessionId, matches)
        return ok {
            put("ok", true)
            put("removed", matches.size)
        }
    }

    override suspend fun historyClear(sessionId: String, confirm: Boolean): DomResult {
        if (!confirm) return confirmRequired
        val context = requiredApp() ?: return unavailable()
        val count = WebHistoryStore.entries(context, sessionId).size
        WebHistoryStore.clear(context, sessionId)
        return ok {
            put("ok", true)
            put("cleared", count)
        }
    }

    // ── 书签 ──

    override suspend fun bookmarkList(query: String?, limit: Int): DomResult {
        val context = requiredApp() ?: return unavailable()
        val all = WebBookmarkStore.entries(context)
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
            )
        }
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

    // ── Cookie ──

    override suspend fun cookieList(sessionId: String, site: String?): DomResult {
        val context = requiredApp() ?: return unavailable()
        val host = site?.trim()?.ifEmpty { null }?.let { normalizeSiteHost(it) }
        if (host != null) {
            if (!isValidSiteHost(host)) return fail("E_INVALID_ARGUMENT", "站点名不合法：" + site)
            val pairs = withContext(Dispatchers.Main) { cookiePairsOf(host) }
            val array = JSONArray()
            pairs.forEach { pair -> array.put(JSONObject().put("name", pair.name).put("value", pair.value)) }
            return ok {
                put("site", host)
                put("count", pairs.size)
                put("cookies", array)
            }
        }
        val sites = cookieSites(context, sessionId)
        val array = JSONArray()
        sites.forEach { item ->
            val count = withContext(Dispatchers.Main) { cookiePairsOf(item).size }
            array.put(JSONObject().put("site", item).put("count", count))
        }
        return ok {
            put("count", array.length())
            put("sites", array)
            put("note", "站点集由浏览记录与运行期记录到的站点并集得出；HttpOnly 项不在可读名单内")
        }
    }

    /** 可管理的站点集：当前会话浏览记录 host ∪ 运行期记录到的 host。 */
    private fun cookieSites(context: Context, sessionId: String): List<String> {
        val hosts = WebHistoryStore.entries(context, sessionId).map { browserHostOf(it.url) } +
            WebCookieHostStore.hosts(context)
        return hosts.filter { it.isNotBlank() }.distinct()
    }

    override suspend fun cookieAdd(site: String, name: String, value: String): DomResult {
        val context = requiredApp() ?: return unavailable()
        val host = normalizeSiteHost(site)
        if (!isValidSiteHost(host)) return fail("E_INVALID_ARGUMENT", "站点名不合法：" + site)
        val cleanName = name.trim()
        if (!isValidCookieName(cleanName)) return fail("E_INVALID_ARGUMENT", "Cookie 名不合法：" + name)
        if (!isValidCookieValue(value) || value.isEmpty()) return fail("E_INVALID_ARGUMENT", "Cookie 值不合法：" + value)
        val written = withContext(Dispatchers.Main) {
            runCatching {
                val manager = CookieManager.getInstance()
                manager.setCookie("https://" + host, cleanName + "=" + value + "; path=/")
                manager.flush()
                // setCookie 没有返回值，回读确认写入成功
                parseCookiePairs(manager.getCookie("https://" + host))
                    .any { it.name == cleanName && it.value == value }
            }.getOrDefault(false)
        }
        if (!written) return fail("E_BROWSER_UNAVAILABLE", "系统 Cookie 服务未就绪，无法写入")
        WebCookieHostStore.record(context, host)
        return ok {
            put("ok", true)
            put("site", host)
            put("name", cleanName)
        }
    }

    override suspend fun cookieRemove(site: String, name: String?): DomResult {
        val context = requiredApp() ?: return unavailable()
        val host = normalizeSiteHost(site)
        if (!isValidSiteHost(host)) return fail("E_INVALID_ARGUMENT", "站点名不合法：" + site)
        val cleanName = name?.trim()?.ifEmpty { null }
        val removed = withContext(Dispatchers.Main) {
            if (cleanName != null) {
                val exists = cookiePairsOf(host).any { it.name == cleanName }
                if (exists) expireCookie(host, cleanName)
                if (exists) 1 else 0
            } else {
                val pairs = cookiePairsOf(host)
                pairs.forEach { expireCookie(host, it.name) }
                pairs.size
            }
        }
        if (removed == 0) {
            return fail("E_NOT_FOUND", "该站点没有可读的同名 Cookie（HttpOnly 项不在可读名单内）")
        }
        if (cleanName == null) WebCookieHostStore.clear(context)
        FileLog.log(TAG, "助手删除 Cookie host=" + host + " name=" + (cleanName ?: "*") + " 数量=" + removed)
        return ok {
            put("ok", true)
            put("site", host)
            put("removed", removed)
        }
    }

    override suspend fun cookieClear(confirm: Boolean): DomResult {
        if (!confirm) return confirmRequired
        val context = requiredApp() ?: return unavailable()
        withContext(Dispatchers.Main) {
            runCatching {
                val manager = CookieManager.getInstance()
                manager.removeAllCookies(null)
                manager.flush()
            }
        }
        WebCookieHostStore.clear(context)
        return ok { put("ok", true) }
    }

    // ── 下载 ──

    override suspend fun downloadList(limit: Int): DomResult {
        val context = requiredApp() ?: return unavailable()
        val all = DownloadStore.entries(context)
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
        }
    }

    override suspend fun downloadAction(id: Long, action: String, confirm: Boolean): DomResult {
        val context = requiredApp() ?: return unavailable()
        val entry = DownloadStore.find(context, id)
            ?: return fail("E_NOT_FOUND", "下载清单里没有这个 id：" + id + "；用 browser_downloads 的 action=list 取当前清单")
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
                        subDir = WebBrowserPrefs.downloadDir(context),
                        scope = DownloadHub.SCOPE_BROWSER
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

    override suspend fun downloadClear(confirm: Boolean): DomResult {
        if (!confirm) return confirmRequired
        val context = requiredApp() ?: return unavailable()
        val entries = DownloadStore.entries(context)
        DownloadHub.clearRecords(context, entries)
        return ok {
            put("ok", true)
            put("cleared", entries.size)
        }
    }

    // ── 设置与数据 ──

    override suspend fun settingsGet(): DomResult {
        val context = requiredApp() ?: return unavailable()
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
            put("desktop_mode", WebBrowserPrefs.desktopMode(context))
            put("search_engine", JSONObject().put("id", engine.id).put("name", engine.name))
            put("search_engines", engines)
            put("download_dir", WebBrowserPrefs.downloadDir(context))
            put("clear_on_exit", WebBrowserPrefs.clearOnExit(context))
        }
    }

    override suspend fun settingsSet(key: String, value: String): DomResult {
        val context = requiredApp() ?: return unavailable()
        val raw = value.trim()
        when (key.lowercase()) {
            "desktop_mode" -> {
                val on = parseBool(raw) ?: return fail("E_INVALID_ARGUMENT", "value 只接受 true 或 false")
                withContext(Dispatchers.Main) { BrowserHolder.setDesktopMode(context, on) }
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
            "download_dir" -> {
                val dir = when (raw.lowercase()) {
                    "", "root", "download", "下载" -> WebBrowserPrefs.DOWNLOAD_DIR_ROOT
                    "mingent", "download/mingent", "下载/mingent" -> WebBrowserPrefs.DOWNLOAD_DIR_MINGENT
                    else -> return fail("E_INVALID_ARGUMENT", "download_dir 只接受空串（下载根）或 Mingent")
                }
                WebBrowserPrefs.setDownloadDir(context, dir)
                return ok {
                    put("ok", true)
                    put("download_dir", dir)
                }
            }
            else -> return fail(
                "E_INVALID_ARGUMENT",
                "key 只接受 desktop_mode、search_engine、download_dir 或 clear_on_exit"
            )
        }
    }

    override suspend fun clearData(kinds: List<String>, confirm: Boolean): DomResult {
        if (!confirm) return confirmRequired
        val context = requiredApp() ?: return unavailable()
        val wanted = kinds.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet().ifEmpty { setOf("all") }
        val known = setOf("cookies", "storage", "history", "downloads", "bookmarks", "all")
        val unknown = wanted - known
        if (unknown.isNotEmpty()) {
            return fail("E_INVALID_ARGUMENT", "不支持的清除项：" + unknown.joinToString("、") + "；可用 cookies、storage、history、downloads、bookmarks、all")
        }
        val doAll = "all" in wanted
        val cleared = mutableListOf<String>()
        if (doAll || "cookies" in wanted) {
            withContext(Dispatchers.Main) {
                runCatching {
                    val manager = CookieManager.getInstance()
                    manager.removeAllCookies(null)
                    manager.flush()
                }
            }
            WebCookieHostStore.clear(context)
            cleared.add("cookies")
        }
        if (doAll || "storage" in wanted) {
            withContext(Dispatchers.Main) { runCatching { WebStorage.getInstance().deleteAllData() } }
            cleared.add("storage")
        }
        if (doAll || "history" in wanted) {
            WebHistoryStore.clearAll(context)
            cleared.add("history")
        }
        if (doAll || "downloads" in wanted) {
            val entries = DownloadStore.entries(context)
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
        foreground: Boolean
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
        val opened = BrowserAutomation.open(sessionId, url, newTab, context)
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
        DomResult.Failure("E_BROWSER_UNAVAILABLE", "浏览器服务尚未就绪：无法通过调整参数解决，请稍后重试")
}
