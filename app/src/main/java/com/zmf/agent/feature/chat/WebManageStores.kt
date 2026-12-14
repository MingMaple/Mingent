package com.zmf.agent.feature.chat

import android.app.DownloadManager
import android.content.Context
import android.content.SharedPreferences
import android.webkit.CookieManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * web 管理页的两张自记清单：下载与浏览记录。
 *
 * 下载记录存系统 `DownloadManager` 的请求 id：删除走 `DownloadManager.remove(id)` 并删表项；
 * 浏览记录按会话分键，写入点在页面完成回调（`BrowserHolder` 的 `onPageFinished`）。
 * 两张表都以 JSON 文本落 SharedPreferences：条目少、无查询需求，引入数据库得不偿失。
 *
 * 编解码拆成 [HistoryCodec] 与 [DownloadCodec]：纯 JSON 逻辑，单元测试直接覆盖。
 */

/** 一条浏览记录：地址、标题、访问时刻（epoch 毫秒）。 */
internal data class WebHistoryEntry(val url: String, val title: String, val time: Long)

/** 一条下载记录：系统下载 id、文件名、来源地址、入队时刻（epoch 毫秒）。 */
internal data class WebDownloadEntry(
    val id: Long,
    val name: String,
    val url: String,
    val time: Long
)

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

/** 下载记录的 JSON 编解码。 */
internal object DownloadCodec {
    fun encode(entries: List<WebDownloadEntry>): String {
        val array = JSONArray()
        entries.forEach {
            array.put(
                JSONObject()
                    .put("id", it.id)
                    .put("name", it.name)
                    .put("url", it.url)
                    .put("time", it.time)
            )
        }
        return array.toString()
    }

    fun decode(raw: String?): List<WebDownloadEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                val obj = array.optJSONObject(i) ?: return@mapNotNull null
                val id = obj.optLong("id")
                if (id <= 0L) return@mapNotNull null
                WebDownloadEntry(id, obj.optString("name"), obj.optString("url"), obj.optLong("time"))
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

    /** 应用级 Context：由 [attach] 在拿到 Context 的调用点注入；未注入前写入静默丢弃。 */
    @Volatile
    private var appContext: Context? = null

    fun attach(context: Context) {
        appContext = context.applicationContext
    }
}

/** 下载记录的落盘持有者：全局一张表（系统 DownloadManager 不分会话），新记录插在最前。 */
internal object WebDownloadStore {
    private const val PREFS_NAME = "web_downloads"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun entries(context: Context): List<WebDownloadEntry> =
        DownloadCodec.decode(prefs(context).getString("list", null))

    fun add(id: Long, name: String, url: String) {
        val context = appContext ?: return
        val prefs = prefs(context)
        val next = listOf(WebDownloadEntry(id, name, url, System.currentTimeMillis())) +
            DownloadCodec.decode(prefs.getString("list", null))
        prefs.edit().putString("list", DownloadCodec.encode(next)).apply()
    }

    /** 删除一条：同时移除系统下载与表项；系统侧删除失败只删表项，避免列表留下删不掉的行。 */
    fun remove(context: Context, entry: WebDownloadEntry) {
        val removed: Result<Int> = runCatching {
            val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            manager.remove(entry.id)
        }
        removed.onFailure {
            android.util.Log.w("browser", "系统下载删除失败 id=" + entry.id)
        }
        val prefs = prefs(context)
        val next = DownloadCodec.decode(prefs.getString("list", null))
            .filterNot { it.id == entry.id }
        prefs.edit().putString("list", DownloadCodec.encode(next)).apply()
    }

    /** 只删清单记录，不动系统下载任务与已下载的文件（可撤销）。 */
    fun removeRecord(context: Context, entries: List<WebDownloadEntry>) {
        if (entries.isEmpty()) return
        val ids = entries.map { it.id }.toSet()
        val prefs = prefs(context)
        val next = DownloadCodec.decode(prefs.getString("list", null)).filterNot { it.id in ids }
        prefs.edit().putString("list", DownloadCodec.encode(next)).apply()
    }

    /** 撤销删除记录：按入队时刻倒序写回。 */
    fun restoreRecords(context: Context, entries: List<WebDownloadEntry>) {
        if (entries.isEmpty()) return
        val prefs = prefs(context)
        val current = DownloadCodec.decode(prefs.getString("list", null))
        val merged = (current + entries)
            .distinctBy { it.id }
            .sortedByDescending { it.time }
        prefs.edit().putString("list", DownloadCodec.encode(merged)).apply()
    }

    /** 取消系统下载任务并删记录（进行中的确认取消用，不可撤销）。 */
    fun cancelAndRemove(context: Context, entries: List<WebDownloadEntry>) {
        if (entries.isEmpty()) return
        val manager = runCatching {
            context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        }.getOrNull()
        entries.forEach { entry ->
            runCatching { manager?.remove(entry.id) }
                .onFailure { android.util.Log.w("browser", "系统下载取消失败 id=" + entry.id) }
        }
        removeRecord(context, entries)
    }

    /** 清空下载记录：进行中的任务先取消，记录全部移除；已下载到设备上的文件不动。 */
    fun clearRecords(context: Context, entries: List<WebDownloadEntry>) {
        val manager = runCatching {
            context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        }.getOrNull()
        entries.forEach { entry ->
            runCatching { manager?.remove(entry.id) }
        }
        prefs(context).edit().remove("list").apply()
    }

    /** 清空：全部记录连同系统下载项一起移除。 */
    fun clear(context: Context) {
        val prefs = prefs(context)
        DownloadCodec.decode(prefs.getString("list", null)).forEach { remove(context, it) }
        prefs.edit().remove("list").apply()
    }

    /** 应用级 Context：由 [attach] 注入，语义与 [WebHistoryStore.attach] 相同。 */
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

/** 下载任务的状态快照：界面只读这一份，不直接碰系统列。 */
internal data class WebDownloadStatus(
    /** [DownloadManager.COLUMN_STATUS] 的值；null 表示系统里已没有这个任务。 */
    val status: Int?,
    val done: Long,
    val total: Long,
    val reason: Int
) {
    val isRunning: Boolean get() = status == DownloadManager.STATUS_RUNNING || status == DownloadManager.STATUS_PENDING || status == DownloadManager.STATUS_PAUSED
    val isDone: Boolean get() = status == DownloadManager.STATUS_SUCCESSFUL
    val isFailed: Boolean get() = status == DownloadManager.STATUS_FAILED
}

/** 查询系统下载任务的状态；任务已不在系统里返回 null。 */
internal fun queryDownloadStatus(context: Context, id: Long): WebDownloadStatus? {
    val manager = runCatching {
        context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
    }.getOrNull() ?: return null
    return runCatching {
        manager.query(DownloadManager.Query().setFilterById(id))?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            WebDownloadStatus(
                status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)),
                done = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)),
                total = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)),
                reason = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
            )
        }
    }.getOrNull()
}

/** 已完成下载的打开入口；返回是否成功发起。 */
internal fun openDownloadedFile(context: Context, id: Long): Boolean {
    val manager = runCatching {
        context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
    }.getOrNull() ?: return false
    val uri = runCatching { manager.getUriForDownloadedFile(id) }.getOrNull() ?: return false
    val mime = runCatching {
        manager.getMimeTypeForDownloadedFile(id)
    }.getOrNull()
    val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mime ?: "*/*")
        addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return runCatching { context.startActivity(intent); true }.getOrDefault(false)
}

/** 分享已完成的下载文件（文件副本由系统下载提供者授权）。 */
internal fun shareDownloadedFile(context: Context, entry: WebDownloadEntry): Boolean {
    val manager = runCatching {
        context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
    }.getOrNull() ?: return false
    val uri = runCatching { manager.getUriForDownloadedFile(entry.id) }.getOrNull() ?: return false
    val mime = runCatching { manager.getMimeTypeForDownloadedFile(entry.id) }.getOrNull() ?: "*/*"
    val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
        type = mime
        putExtra(android.content.Intent.EXTRA_STREAM, uri)
        putExtra(android.content.Intent.EXTRA_SUBJECT, entry.name)
        addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val chooser = android.content.Intent.createChooser(intent, "分享文件").apply {
        addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return runCatching { context.startActivity(chooser); true }.getOrDefault(false)
}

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

/** 浏览器级偏好：电脑模式与下载目录（新标签页 → 浏览器设置里改）。 */
internal object WebBrowserPrefs {
    private const val PREFS_NAME = "web_browser_prefs"
    private const val KEY_DESKTOP = "desktop_mode"
    private const val KEY_DOWNLOAD_DIR = "download_subdir"
    private const val KEY_SEARCH_ENGINE = "search_engine"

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

    /** 当前搜索引擎（未知/未设回落到默认 百度）。 */
    fun searchEngine(context: Context): WebSearchEngine =
        WebSearchEngines.byId(prefs(context).getString(KEY_SEARCH_ENGINE, null))

    fun setSearchEngine(context: Context, id: String) {
        prefs(context).edit().putString(KEY_SEARCH_ENGINE, id).apply()
    }
}
