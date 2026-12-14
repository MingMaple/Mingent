package com.zmf.agent.feature.chat

import android.content.Context
import android.content.SharedPreferences
import android.webkit.CookieManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * web 管理页的自记清单：浏览记录、Cookie 站点、书签、自定义引擎与标签恢复。
 *
 * 下载记录已迁到 `core/store/DownloadRecords.kt`（与助手下载共用）；这里只留浏览器数据与偏好。
 * 各表都以 JSON 文本落 SharedPreferences：条目少、无查询需求，引入数据库得不偿失。
 * 编解码拆成 [HistoryCodec]、[BookmarkCodec]、[CustomEngineCodec] 与 [WebTabCodec]：纯 JSON 逻辑，单元测试直接覆盖。
 */

/** 一条浏览记录：地址、标题、访问时刻（epoch 毫秒）。 */
internal data class WebHistoryEntry(val url: String, val title: String, val time: Long)

/** 浏览记录的 JSON 编解码。 */
internal object HistoryCodec {
    fun encode(entries: List<WebHistoryEntry>): String {
        val array = JSONArray()
        entries.forEach {
            array.put(
                JSONObject()
                    .put("url", it.url)
                    .put("title", it.title)
                    .put("time", it.time)
            )
        }
        return array.toString()
    }

    fun decode(raw: String?): List<WebHistoryEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                val obj = array.optJSONObject(i) ?: return@mapNotNull null
                val url = obj.optString("url")
                if (url.isBlank()) return@mapNotNull null
                WebHistoryEntry(url, obj.optString("title"), obj.optLong("time"))
            }
        }.getOrDefault(emptyList())
    }
}

/** 浏览记录的落盘持有者：键为「会话 id」，新记录插在最前，界面按访问倒序展示。 */
internal object WebHistoryStore {
    private const val PREFS_NAME = "web_history"
    /** 单会话保留条数上限：超出时丢弃最旧的（表尾）。 */
    private const val MAX_ENTRIES = 300

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun entries(context: Context, sessionId: String): List<WebHistoryEntry> =
        HistoryCodec.decode(prefs(context).getString(sessionId, null))

    /** 追加一条记录；同地址紧邻重复不重复记（页面重刷一次只算一次访问）。 */
    fun add(sessionId: String, url: String, title: String?) {
        val context = appContext ?: return
        val prefs = prefs(context)
        val current = HistoryCodec.decode(prefs.getString(sessionId, null))
        val cleanTitle = title?.takeIf { it.isNotBlank() }.orEmpty()
        if (current.firstOrNull()?.url == url) return
        val next = listOf(WebHistoryEntry(url, cleanTitle, System.currentTimeMillis())) + current
        prefs.edit()
            .putString(sessionId, HistoryCodec.encode(next.take(MAX_ENTRIES)))
            .apply()
    }

    /** 删除单条：地址与时刻共同定位（同地址可能被多次访问）。 */
    fun remove(context: Context, sessionId: String, entry: WebHistoryEntry) {
        removeMany(context, sessionId, listOf(entry))
    }

    /** 删除多条：一次读写，供确认后的批量删除与撤销前取快照使用。 */
    fun removeMany(context: Context, sessionId: String, entries: List<WebHistoryEntry>) {
        if (entries.isEmpty()) return
        val removed = entries.map { it.url to it.time }.toSet()
        val prefs = prefs(context)
        val next = HistoryCodec.decode(prefs.getString(sessionId, null))
            .filterNot { (it.url to it.time) in removed }
        prefs.edit().putString(sessionId, HistoryCodec.encode(next)).apply()
    }

    /** 撤销删除：把记录写回并按访问时刻倒序重排（同地址同刻的重复项不重复写）。 */
    fun restore(context: Context, sessionId: String, entries: List<WebHistoryEntry>) {
        if (entries.isEmpty()) return
        val prefs = prefs(context)
        val current = HistoryCodec.decode(prefs.getString(sessionId, null))
        val merged = (current + entries)
            .distinctBy { it.url to it.time }
            .sortedByDescending { it.time }
            .take(MAX_ENTRIES)
        prefs.edit().putString(sessionId, HistoryCodec.encode(merged)).apply()
    }

    /** 清空一个会话的全部记录。 */
    fun clear(context: Context, sessionId: String) {
        prefs(context).edit().remove(sessionId).apply()
    }

    /** 清空全部会话的记录（退出时清除数据用）。 */
    fun clearAll(context: Context) {
        prefs(context).edit().clear().apply()
    }

    /** 应用级 Context：由 [attach] 在拿到 Context 的调用点注入；未注入前写入静默丢弃。 */
    @Volatile
    private var appContext: Context? = null

    fun attach(context: Context) {
        appContext = context.applicationContext
    }
}

/** 一条 Cookie 的名字与值（值已按界面宽度截断前的原文）。 */
internal data class CookiePair(val name: String, val value: String)

/** 解析 `CookieManager.getCookie(url)` 的返回串（`a=1; b=2`）。 */
internal fun parseCookiePairs(raw: String?): List<CookiePair> {
    if (raw.isNullOrBlank()) return emptyList()
    return raw.split(';').mapNotNull { part ->
        val text = part.trim()
        val eq = text.indexOf('=')
        if (eq <= 0) return@mapNotNull null
        val name = text.substring(0, eq).trim()
        if (name.isEmpty() || name.startsWith("$")) return@mapNotNull null
        CookiePair(name, text.substring(eq + 1).trim())
    }
}

/**
 * 有 Cookie 的站点记录：Android 的 [CookieManager] 没有按域枚举 API，
 * 站点集靠「浏览记录 host ∪ 这里记到的 host」拼出（口径见设计定稿 §3.3）。
 */
internal object WebCookieHostStore {
    private const val PREFS_NAME = "web_cookie_hosts"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun record(context: Context, host: String) {
        val clean = host.trim().lowercase()
        if (clean.isEmpty()) return
        val prefs = prefs(context)
        val current = prefs.getString("hosts", "").orEmpty()
        val set = current.split('\n').filter { it.isNotBlank() }.toMutableSet()
        if (set.add(clean)) prefs.edit().putString("hosts", set.joinToString("\n")).apply()
    }

    fun hosts(context: Context): List<String> =
        prefs(context).getString("hosts", "").orEmpty()
            .split('\n').filter { it.isNotBlank() }.sorted()

    fun clear(context: Context) {
        prefs(context).edit().remove("hosts").apply()
    }
}

/** 读取站点可见的 Cookie 名单（HttpOnly 项不在其中，这是 WebView 的限制）。 */
internal fun cookiePairsOf(host: String): List<CookiePair> {
    if (host.isBlank()) return emptyList()
    return runCatching { parseCookiePairs(CookieManager.getInstance().getCookie("https://" + host)) }
        .getOrDefault(emptyList())
}

/** 让单条 Cookie 过期（不可恢复）：按名字对本站两次置过期，覆盖 http/https 两个来源。 */
internal fun expireCookie(host: String, name: String) {
    if (host.isBlank() || name.isBlank()) return
    val manager = CookieManager.getInstance()
    listOf("https://", "http://").forEach { scheme ->
        runCatching { manager.setCookie(scheme + host, "$name=; Max-Age=0; path=/") }
    }
    runCatching { manager.flush() }
}

/** 站点当前可见 Cookie 的条数（入口摘要与站点行的计数都用这一口径）。 */
internal fun cookieCountOf(host: String): Int = cookiePairsOf(host).size

/** 一条书签：地址、标题与加入时刻（epoch 毫秒）。 */
internal data class WebBookmarkEntry(val url: String, val title: String, val time: Long)

/** 书签的 JSON 编解码。 */
internal object BookmarkCodec {
    fun encode(entries: List<WebBookmarkEntry>): String {
        val array = JSONArray()
        entries.forEach {
            array.put(
                JSONObject()
                    .put("url", it.url)
                    .put("title", it.title)
                    .put("time", it.time)
            )
        }
        return array.toString()
    }

    fun decode(raw: String?): List<WebBookmarkEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                val obj = array.optJSONObject(i) ?: return@mapNotNull null
                val url = obj.optString("url")
                if (url.isBlank()) return@mapNotNull null
                WebBookmarkEntry(url, obj.optString("title"), obj.optLong("time"))
            }
        }.getOrDefault(emptyList())
    }
}

/** 书签落盘：全局一张表，新加入的排在最前；同地址不重复加。 */
internal object WebBookmarkStore {
    private const val PREFS_NAME = "web_bookmarks"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun entries(context: Context): List<WebBookmarkEntry> =
        BookmarkCodec.decode(prefs(context).getString("list", null))

    /** 加入一条书签；同地址已在表内即不重复。 */
    fun add(context: Context, url: String, title: String): WebBookmarkEntry? {
        if (url.isBlank()) return null
        val prefs = prefs(context)
        val current = BookmarkCodec.decode(prefs.getString("list", null))
        if (current.any { it.url == url }) return null
        val entry = WebBookmarkEntry(url, title.trim(), System.currentTimeMillis())
        prefs.edit().putString("list", BookmarkCodec.encode(listOf(entry) + current)).apply()
        return entry
    }

    fun contains(context: Context, url: String): Boolean =
        entries(context).any { it.url == url }

    /** 重命名书签标题（按地址定位，加入时刻不变）；找不到返回 null。空标题写空串，界面回落域名。 */
    fun rename(context: Context, url: String, title: String): WebBookmarkEntry? {
        val prefs = prefs(context)
        val current = BookmarkCodec.decode(prefs.getString("list", null))
        val hit = current.firstOrNull { it.url == url } ?: return null
        val updated = hit.copy(title = title.trim())
        prefs.edit()
            .putString("list", BookmarkCodec.encode(current.map { if (it.url == url) updated else it }))
            .apply()
        return updated
    }

    /** 删除一条并返回它，供调用方在提示条里撤销写回。 */
    fun remove(context: Context, url: String): WebBookmarkEntry? {
        val prefs = prefs(context)
        val current = BookmarkCodec.decode(prefs.getString("list", null))
        val hit = current.firstOrNull { it.url == url } ?: return null
        prefs.edit().putString("list", BookmarkCodec.encode(current.filterNot { it.url == url })).apply()
        return hit
    }

    fun removeAll(context: Context, entries: List<WebBookmarkEntry>): List<WebBookmarkEntry> {
        if (entries.isEmpty()) return emptyList()
        val urls = entries.map { it.url }.toSet()
        val prefs = prefs(context)
        val current = BookmarkCodec.decode(prefs.getString("list", null))
        val removed = current.filter { it.url in urls }
        prefs.edit().putString("list", BookmarkCodec.encode(current.filterNot { it.url in urls })).apply()
        return removed
    }

    fun restore(context: Context, entries: List<WebBookmarkEntry>) {
        if (entries.isEmpty()) return
        val prefs = prefs(context)
        val current = BookmarkCodec.decode(prefs.getString("list", null))
        val merged = (current + entries)
            .distinctBy { it.url }
            .sortedByDescending { it.time }
        prefs.edit().putString("list", BookmarkCodec.encode(merged)).apply()
    }
}

/** 浏览器级偏好：电脑模式、下载目录、搜索引擎与退出清数据（新标签页 → 浏览器设置里改）。 */
internal object WebBrowserPrefs {
    private const val PREFS_NAME = "web_browser_prefs"
    private const val KEY_DESKTOP = "desktop_mode"
    private const val KEY_DOWNLOAD_DIR = "download_subdir"
    private const val KEY_SEARCH_ENGINE = "search_engine"
    private const val KEY_CUSTOM_ENGINES = "custom_engines"
    private const val KEY_CLEAR_ON_EXIT = "clear_on_exit"

    /** 下载目录可选的两档：公共「下载」根，或其中的「Mingent」子目录。 */
    const val DOWNLOAD_DIR_ROOT = ""
    const val DOWNLOAD_DIR_MINGENT = "Mingent"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun desktopMode(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DESKTOP, false)

    fun setDesktopMode(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_DESKTOP, on).apply()
    }

    /** 下载目的子目录（相对公共「下载」目录）；空串表示根。 */
    fun downloadDir(context: Context): String {
        val raw = prefs(context).getString(KEY_DOWNLOAD_DIR, DOWNLOAD_DIR_ROOT) ?: DOWNLOAD_DIR_ROOT
        return if (raw == DOWNLOAD_DIR_MINGENT) DOWNLOAD_DIR_MINGENT else DOWNLOAD_DIR_ROOT
    }

    fun setDownloadDir(context: Context, dir: String) {
        prefs(context).edit().putString(KEY_DOWNLOAD_DIR, dir).apply()
    }

    /** 当前搜索引擎（未知/未设回落到默认 百度；含自定义引擎）。 */
    fun searchEngine(context: Context): WebSearchEngine =
        WebSearchEngines.byId(context, prefs(context).getString(KEY_SEARCH_ENGINE, null))

    fun setSearchEngine(context: Context, id: String) {
        prefs(context).edit().putString(KEY_SEARCH_ENGINE, id).apply()
    }

    /** 自定义搜索引擎表（按添加顺序）；读写都经 [WebSearchEngines.bump] 通知界面重读。 */
    fun customEngines(context: Context): List<WebSearchEngine> =
        CustomEngineCodec.decode(prefs(context).getString(KEY_CUSTOM_ENGINES, null))

    fun setCustomEngines(context: Context, engines: List<WebSearchEngine>) {
        prefs(context).edit().putString(KEY_CUSTOM_ENGINES, CustomEngineCodec.encode(engines)).apply()
        // 若当前选中的引擎已被删除，回落到默认引擎，避免搜索框停在失效项上
        val selected = prefs(context).getString(KEY_SEARCH_ENGINE, null)
        val valid = engines.any { it.id == selected } || WebSearchEngines.builtins.any { it.id == selected }
        if (!valid) prefs(context).edit().putString(KEY_SEARCH_ENGINE, WebSearchEngines.builtins.first().id).apply()
        WebSearchEngines.bump()
    }

    /** 关闭全部网页标签 / 从最近任务划掉应用（退出）时是否清除 Cookie、网页存储、浏览记录与下载记录。 */
    fun clearOnExit(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CLEAR_ON_EXIT, false)

    fun setClearOnExit(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_CLEAR_ON_EXIT, on).apply()
    }
}

/**
 * 标签恢复表的纯 JSON 编解码：会话 id → 地址清单与活动项下标。
 *
 * 只记可见的普通网页标签（管理页、无痕、静默占用不记）；旧地址不是 http/https 的丢弃。
 */
internal object WebTabCodec {
    data class Saved(val urls: List<String>, val active: Int)

    fun encode(table: Map<String, Saved>): String {
        val root = JSONObject()
        table.forEach { (sessionId, saved) ->
            if (sessionId.isBlank() || saved.urls.isEmpty()) return@forEach
            root.put(
                sessionId,
                JSONObject()
                    .put("urls", JSONArray(saved.urls))
                    .put("active", saved.active)
            )
        }
        return root.toString()
    }

    fun decode(raw: String?): Map<String, Saved> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val root = JSONObject(raw)
            val out = mutableMapOf<String, Saved>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val sessionId = keys.next()
                val obj = root.optJSONObject(sessionId) ?: continue
                val array = obj.optJSONArray("urls") ?: continue
                val urls = (0 until array.length()).mapNotNull { i ->
                    array.optString(i).takeIf { it.startsWith("http://") || it.startsWith("https://") }
                }
                if (urls.isEmpty()) continue
                out[sessionId] = Saved(urls, obj.optInt("active", 0).coerceIn(0, urls.lastIndex))
            }
            out
        }.getOrDefault(emptyMap())
    }
}

/** 标签恢复表的落盘持有者：按会话 id 分条存，跨进程启动后恢复。 */
internal object WebTabStore {
    private const val PREFS_NAME = "web_tabs"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(context: Context, sessionId: String): WebTabCodec.Saved? {
        if (sessionId.isBlank()) return null
        return WebTabCodec.decode(prefs(context).getString(sessionId, null))[sessionId]
    }

    fun save(context: Context, sessionId: String, saved: WebTabCodec.Saved) {
        if (sessionId.isBlank()) return
        if (saved.urls.isEmpty()) {
            prefs(context).edit().remove(sessionId).apply()
            return
        }
        prefs(context).edit().putString(sessionId, WebTabCodec.encode(mapOf(sessionId to saved))).apply()
    }

    fun remove(context: Context, sessionId: String) {
        if (sessionId.isBlank()) return
        prefs(context).edit().remove(sessionId).apply()
    }

    /** 全表读取（调试与测试用）。 */
    fun all(context: Context): Map<String, WebTabCodec.Saved> =
        prefs(context).all.mapNotNull { (key, value) ->
            val saved = WebTabCodec.decode(value as? String ?: return@mapNotNull null)[key]
            saved?.let { key to it }
        }.toMap()

    /** 全表替换：清掉已不存在的会话，再写入当前快照（会话退出或标签清空时自然收缩）。 */
    fun replaceAll(context: Context, table: Map<String, WebTabCodec.Saved>) {
        val edit = prefs(context).edit().clear()
        table.forEach { (sessionId, saved) ->
            if (sessionId.isNotBlank() && saved.urls.isNotEmpty()) {
                edit.putString(sessionId, WebTabCodec.encode(mapOf(sessionId to saved)))
            }
        }
        edit.apply()
    }
}
