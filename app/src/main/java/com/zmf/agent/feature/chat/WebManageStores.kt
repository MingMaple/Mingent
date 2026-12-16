package com.zmf.agent.feature.chat

import android.content.Context
import android.content.SharedPreferences
import android.webkit.CookieManager
import com.zmf.agent.capability.subagent.SubAgentRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** Web 作用域：子智能体的隐藏子会话归入所属主会话，其余原样。 */
internal fun webScopeOf(sessionId: String): String = SubAgentRegistry.webScopeOf(sessionId)

/**
 * 按作用域解析器取存储键（Cookie 站点记录、下载记录与电脑模式共用同一口径）。
 * 解析器可注入，便于单元测试脱离子智能体登记表验证映射方向。
 */
internal fun scopedSessionKey(
    sessionId: String,
    scopeOf: (String) -> String = ::webScopeOf
): String = scopeOf(sessionId)

/** 电脑模式偏好键：按 Web 作用域区分，主会话与所属子智能体读写同一个键。 */
internal fun desktopModePrefKey(
    sessionId: String,
    scopeOf: (String) -> String = ::webScopeOf
): String = "desktop_mode_" + scopedSessionKey(sessionId, scopeOf)

/** Cookie 站点记录键：按 Web 作用域区分。 */
internal fun cookieHostStoreKey(
    sessionId: String,
    scopeOf: (String) -> String = ::webScopeOf
): String = scopedSessionKey(sessionId, scopeOf)

/**
 * 会话删除时的 Web 清理决策。
 *
 * [isChild] 为真表示删除的是子智能体会话：只清理它自己的标签表与待处理下载，不碰共享 Profile 与作用域数据。
 * 为假表示删除主会话（或归属无法解析的会话）：[memberSessionIds] 列出作用域内全部会话 id，
 * 调用方据此销毁主会话与子会话的标签表，并清理作用域 Profile、Cookie 站点记录与登录名称表。
 */
internal data class WebScopeCleanup(
    val isChild: Boolean,
    val scopeId: String,
    val memberSessionIds: List<String>
)

/** 按会话 id 计算删除清理决策；[childSessionIdsOf] 可注入，便于单测脱离登记表。 */
internal fun webScopeCleanup(
    sessionId: String,
    scopeOf: (String) -> String = ::webScopeOf,
    childSessionIdsOf: (String) -> List<String> = { SubAgentRegistry.childSessionIdsOf(it) }
): WebScopeCleanup {
    if (sessionId.isEmpty()) return WebScopeCleanup(false, sessionId, emptyList())
    val scope = scopeOf(sessionId)
    if (scope != sessionId) return WebScopeCleanup(true, scope, listOf(sessionId))
    return WebScopeCleanup(
        isChild = false,
        scopeId = scope,
        memberSessionIds = (listOf(sessionId) + childSessionIdsOf(sessionId)).distinct()
    )
}

/**
 * web 管理页的自记清单：浏览记录、Cookie 站点、书签、自定义引擎与标签恢复。
 *
 * 下载记录已迁到 `core/store/DownloadRecords.kt`（与助手下载共用）；这里只留浏览器数据与偏好。
 * 各表都以 JSON 文本落 SharedPreferences：条目少、无查询需求，引入数据库得不偿失。
 * 编解码拆分为 [HistoryCodec]、[BookmarkCodec]、[CustomEngineCodec] 与 [WebTabCodec]：纯 JSON 逻辑，单元测试直接覆盖。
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

/**
 * 浏览记录的读取决策：全局键已存在时以全局表为准（清空后写空表，不再读取旧会话键）；
 * 首次迁移时合并旧会话键并按访问时刻去重倒序。
 *
 * @return 读取结果与是否需要把合并结果写回全局键
 */
internal fun resolveHistory(
    globalRaw: String?,
    legacyRaws: List<String>
): Pair<List<WebHistoryEntry>, Boolean> {
    if (globalRaw != null) return HistoryCodec.decode(globalRaw) to false
    val merged = legacyRaws
        .flatMap { HistoryCodec.decode(it) }
        .distinctBy { it.url to it.time }
        .sortedByDescending { it.time }
        .take(300)
    return merged to merged.isNotEmpty()
}

/**
 * 浏览记录的落盘持有者：全局一份，新记录插在最前，界面按访问倒序展示。
 *
 * 旧版按会话 id 分键保存；首次读取时把旧记录合并为全局表，此后只读写全局键。
 */
internal object WebHistoryStore {
    private const val PREFS_NAME = "web_history"
    private const val KEY_GLOBAL = "all"
    /** 单会话保留条数上限：超出时丢弃最旧的（表尾）。 */
    private const val MAX_ENTRIES = 300

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun entries(context: Context): List<WebHistoryEntry> {
        val prefs = prefs(context)
        val (entries, persist) = resolveHistory(
            globalRaw = prefs.getString(KEY_GLOBAL, null),
            legacyRaws = prefs.all.values.filterIsInstance<String>()
        )
        if (persist) prefs.edit().putString(KEY_GLOBAL, HistoryCodec.encode(entries)).apply()
        return entries
    }

    /** 追加一条记录；同地址紧邻重复不重复记（页面重刷一次只算一次访问）。 */
    fun add(url: String, title: String?) {
        val context = appContext ?: return
        val prefs = prefs(context)
        val current = entries(context)
        val cleanTitle = title?.takeIf { it.isNotBlank() }.orEmpty()
        if (current.firstOrNull()?.url == url) return
        val next = listOf(WebHistoryEntry(url, cleanTitle, System.currentTimeMillis())) + current
        prefs.edit()
            .putString(KEY_GLOBAL, HistoryCodec.encode(next.take(MAX_ENTRIES)))
            .apply()
    }

    /** 删除单条：地址与时刻共同定位（同地址可能被多次访问）。 */
    fun remove(context: Context, entry: WebHistoryEntry) {
        removeMany(context, listOf(entry))
    }

    /** 删除多条：一次读写，供确认后的批量删除与撤销前取快照使用。 */
    fun removeMany(context: Context, entries: List<WebHistoryEntry>) {
        if (entries.isEmpty()) return
        val removed = entries.map { it.url to it.time }.toSet()
        val prefs = prefs(context)
        val next = entries(context).filterNot { (it.url to it.time) in removed }
        prefs.edit().putString(KEY_GLOBAL, HistoryCodec.encode(next)).apply()
    }

    /** 撤销删除：把记录写回并按访问时刻倒序重排（同地址同刻的重复项不重复写）。 */
    fun restore(context: Context, entries: List<WebHistoryEntry>) {
        if (entries.isEmpty()) return
        val prefs = prefs(context)
        val current = entries(context)
        val merged = (current + entries)
            .distinctBy { it.url to it.time }
            .sortedByDescending { it.time }
            .take(MAX_ENTRIES)
        prefs.edit().putString(KEY_GLOBAL, HistoryCodec.encode(merged)).apply()
    }

    /** 清空全部浏览记录：写入空全局表，旧会话键不再回灌。 */
    fun clear(context: Context) {
        prefs(context).edit().putString(KEY_GLOBAL, HistoryCodec.encode(emptyList())).apply()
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

/** 内部管理页的地址不是真实站点，Cookie 统计与站点集都不应包含它。 */
internal fun isInternalCookieHost(host: String): Boolean =
    host.isBlank() || host.startsWith("\u0000") || host.equals("webmanage", ignoreCase = true)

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

    @Synchronized
    fun record(context: Context, sessionId: String, host: String) {
        val clean = host.trim().lowercase()
        if (isInternalCookieHost(clean)) return
        val key = cookieHostStoreKey(sessionId)
        if (key.isBlank()) return
        val prefs = prefs(context)
        val current = prefs.getString(key, "").orEmpty()
        val set = current.split('\n').filter { it.isNotBlank() }.toMutableSet()
        if (set.add(clean)) prefs.edit().putString(key, set.joinToString("\n")).apply()
    }

    fun hosts(context: Context, sessionId: String): List<String> =
        prefs(context).getString(cookieHostStoreKey(sessionId), "").orEmpty()
            .split('\n').filterNot { isInternalCookieHost(it) }.sorted()

    @Synchronized
    fun clear(context: Context, sessionId: String) {
        prefs(context).edit().remove(cookieHostStoreKey(sessionId)).apply()
    }

    /** 清空全部会话的站点记录（隐私设置的全局清理使用）。 */
    @Synchronized
    fun clearAll(context: Context) {
        prefs(context).edit().clear().apply()
    }
}

/** 读取站点可见的 Cookie 名单（HttpOnly 项不在其中，这是 WebView 的限制）。 */
internal fun cookiePairsOf(host: String, manager: CookieManager = CookieManager.getInstance()): List<CookiePair> {
    if (host.isBlank()) return emptyList()
    return runCatching { parseCookiePairs(manager.getCookie("https://" + host)) }
        .getOrDefault(emptyList())
}

/** 让单条 Cookie 过期（不可恢复）：按名字对本站两次置过期，覆盖 http/https 两个来源。 */
internal fun expireCookie(host: String, name: String, manager: CookieManager = CookieManager.getInstance()) {
    if (host.isBlank() || name.isBlank()) return
    listOf("https://", "http://").forEach { scheme ->
        runCatching { manager.setCookie(scheme + host, "$name=; Max-Age=0; path=/") }
    }
    runCatching { manager.flush() }
}

/**
 * 让一条登录（HttpOnly）Cookie 按候选路径过期：对 http 与 https，以及根路径和每个捕获到的请求目录各发一次过期指令。
 *
 * 只能按名称发送过期指令，无法读取原 Cookie 的域与路径属性；因此不保证命中非根路径项。
 * [CookieManager.flush] 会在全部指令发出后调用一次。
 */
internal fun expireLoginCookie(
    host: String,
    name: String,
    paths: List<String>,
    manager: CookieManager = CookieManager.getInstance()
) {
    if (host.isBlank() || name.isBlank()) return
    val candidates = cookiePathCandidates(paths)
    listOf("https://", "http://").forEach { scheme ->
        candidates.forEach { path ->
            val url = if (path == "/") scheme + host + "/" else scheme + host + path
            runCatching { manager.setCookie(url, "$name=; Max-Age=0; path=" + path) }
        }
    }
    runCatching { manager.flush() }
}

// ── 登录（HttpOnly）Cookie 名称记录 ──

/** 单站最多保留的登录 Cookie 名称条数。 */
internal const val MAX_LOGIN_COOKIES_PER_HOST = 40

/** 单个 Web 作用域最多保留的登录 Cookie 站点数。 */
internal const val MAX_LOGIN_COOKIE_HOSTS = 50

/** 登录 Cookie 名称长度上限；超长名称直接丢弃，避免截断后按错误名称发送过期指令。 */
internal const val MAX_LOGIN_COOKIE_NAME_LENGTH = 128

/**
 * 一条登录 Cookie 的名称记录（按页面脚本不可读识别）：只保存名称、捕获到的请求目录与最近捕获时刻，不保存值。
 *
 * [paths] 为捕获到该名称的请求目录（按 RFC 6265 默认路径口径，根目录记为 `/`），
 * 用于按项清理时对候选路径逐条发送过期指令。
 */
internal data class LoginCookieEntry(
    val name: String,
    val paths: List<String> = emptyList(),
    val capturedAt: Long = 0L
)

/** 从请求头中取 Cookie 请求头（名称大小写不敏感），没有时返回 null。 */
internal fun cookieHeaderOf(headers: Map<String, String>?): String? {
    if (headers == null) return null
    return headers.entries.firstOrNull { it.key.equals("Cookie", ignoreCase = true) }?.value
}

/** 解析请求头中的 Cookie 名称清单：去重并保持出现顺序；`$` 开头的属性项忽略。 */
internal fun cookieNamesInHeader(raw: String?): List<String> =
    parseCookiePairs(raw).map { it.name }.distinct()

/**
 * 不可读（HttpOnly）Cookie 名称：请求头带上的名称减去 CookieManager 可读名称。
 * 保持请求头顺序并去重；可读集合为空时全部请求名称都算不可读。
 *
 * 保留旧纯函数供调用方与测试使用；现行登录 Cookie 识别改用 [loginCookieNames]
 * （以页面脚本的 document.cookie 可读集合为基准）。
 */
internal fun unreadableCookieNames(
    requestNames: List<String>,
    readableNames: List<String>
): List<String> {
    val readable = readableNames.toSet()
    return requestNames.filter { it !in readable }.distinct()
}

/**
 * 解析 `evaluateJavascript("document.cookie")` 的回调原文。
 *
 * WebView 回传的是 JSON 字符串字面量（如 `"a=1; b=2"`），这里反转义为原始字符串；
 * `null`、`undefined` 与空白按空串处理，非引号开头的输入原样返回。
 */
internal fun decodeJavascriptString(raw: String?): String {
    if (raw.isNullOrBlank()) return ""
    val text = raw.trim()
    if (text == "null" || text == "undefined") return ""
    if (!text.startsWith("\"")) return text
    return runCatching {
        val value = JSONTokener(text).nextValue()
        if (value is String) value else ""
    }.getOrDefault("")
}

/** 页面脚本探针的结果：文档类型与脚本可读的 Cookie 名称。 */
internal data class ScriptCookieProbe(val contentType: String, val cookieNames: List<String>)

/**
 * 解析 `evaluateJavascript("JSON.stringify({c:document.cookie,t:document.contentType||''})")` 的回调原文。
 *
 * 只认 HTML/XHTML 文档；JSON、纯文本等非 HTML 文档与回调为空、解析失败时返回 null，
 * 此时不更新登录 Cookie 记录（这些文档可能无法执行脚本，`document.cookie` 为空并不代表 Cookie 不可读）。
 */
internal fun parseScriptCookieProbe(raw: String?): ScriptCookieProbe? {
    val decoded = decodeJavascriptString(raw)
    if (decoded.isBlank()) return null
    val obj = runCatching { JSONObject(decoded) }.getOrNull() ?: return null
    val contentType = obj.optString("t").lowercase()
    if (!contentType.contains("html")) return null
    return ScriptCookieProbe(contentType, cookieNamesInHeader(obj.optString("c")))
}

/**
 * 登录（HttpOnly）Cookie 名称：CookieManager 名称与主文档请求头名称的并集减去页面脚本可读名称。
 *
 * 页面脚本可读集合来自 `document.cookie`；不在其中的名称即脚本取不到的登录 Cookie。
 * 结果去重，并过滤 `$` 开头的属性项、格式错误的名称与超长名称。
 */
internal fun loginCookieNames(
    managerNames: List<String>,
    requestNames: List<String>,
    scriptReadableNames: List<String>
): List<String> {
    val readable = scriptReadableNames.toSet()
    return (managerNames + requestNames)
        .asSequence()
        .filter { it !in readable }
        .filter { !it.startsWith("$") && isValidCookieName(it) && it.length <= MAX_LOGIN_COOKIE_NAME_LENGTH }
        .distinct()
        .toList()
}

/**
 * 请求地址对应的 Cookie 默认路径（RFC 6265 §5.1.4）：`/a/b` 取 `/a`，`/a/` 取 `/a`，
 * `/a` 与无路径取 `/`。查询串与片段不参与计算。
 */
internal fun cookiePathDirectoryOf(rawUrl: String): String {
    val withoutScheme = rawUrl.substringAfter("://", rawUrl)
    val hostAndPath = withoutScheme.substringBefore('#').substringBefore('?')
    val slash = hostAndPath.indexOf('/')
    val path = if (slash >= 0) hostAndPath.substring(slash) else ""
    if (path.isEmpty() || path == "/") return "/"
    val lastSlash = path.lastIndexOf('/')
    return if (lastSlash <= 0) "/" else path.substring(0, lastSlash)
}

/** 规范化一个 Cookie 路径候选：空值与 `/` 归为根路径，其余补前导斜杠并去掉尾斜杠。 */
internal fun normalizeCookiePath(raw: String): String {
    val text = raw.trim()
    if (text.isEmpty() || text == "/") return "/"
    val withSlash = if (text.startsWith("/")) text else "/$text"
    val trimmed = withSlash.trimEnd('/')
    return if (trimmed.isEmpty()) "/" else trimmed
}

/** 过期尝试的路径候选：根路径 `/` 在前，再追加捕获到的请求目录（规范化、去重）。 */
internal fun cookiePathCandidates(capturedPaths: List<String>): List<String> {
    val out = linkedSetOf("/")
    capturedPaths.forEach { out.add(normalizeCookiePath(it)) }
    return out.toList()
}

/**
 * 把一次捕获合并进单站名称清单：同名项刷新最近捕获时刻并追加请求目录，
 * 新名称追加；结果按最近捕获时刻倒序，最多保留 [maxNames] 条。
 */
internal fun mergeLoginCookieEntries(
    existing: List<LoginCookieEntry>,
    names: List<String>,
    path: String,
    now: Long,
    maxNames: Int = MAX_LOGIN_COOKIES_PER_HOST
): List<LoginCookieEntry> {
    if (names.isEmpty()) return existing
    val cleanPath = normalizeCookiePath(path)
    val byName = linkedMapOf<String, LoginCookieEntry>()
    existing.forEach { byName[it.name] = it }
    names.forEach { raw ->
        val cleanName = raw.trim()
        if (!isValidCookieName(cleanName) || cleanName.length > MAX_LOGIN_COOKIE_NAME_LENGTH) return@forEach
        val prior = byName[cleanName]
        val paths = (prior?.paths.orEmpty() + cleanPath).distinct()
        byName[cleanName] = LoginCookieEntry(cleanName, paths, now)
    }
    return byName.values.sortedByDescending { it.capturedAt }.take(maxNames.coerceAtLeast(1))
}

/**
 * 把单站名称清单合并进作用域的站点表；站点数超过 [maxHosts] 时丢最近捕获时刻最早的站点。
 */
internal fun mergeLoginCookieHost(
    hosts: Map<String, List<LoginCookieEntry>>,
    host: String,
    entries: List<LoginCookieEntry>,
    maxHosts: Int = MAX_LOGIN_COOKIE_HOSTS
): Map<String, List<LoginCookieEntry>> {
    if (host.isBlank() || entries.isEmpty()) return hosts
    val next = LinkedHashMap(hosts)
    next[host] = entries
    if (next.size <= maxHosts) return next
    return next.entries
        .sortedByDescending { it.value.maxOfOrNull { entry -> entry.capturedAt } ?: 0L }
        .take(maxHosts.coerceAtLeast(1))
        .associate { it.key to it.value }
}

/**
 * 登录 Cookie 名称表的纯 JSON 编解码：作用域 → 站点 → 名称条目清单。
 *
 * 损坏条目逐条丢弃，不使整表读取失败。只含名称、路径与时刻，不含 Cookie 值。
 */
internal object LoginCookieCodec {
    fun encode(table: Map<String, Map<String, List<LoginCookieEntry>>>): String {
        val root = JSONObject()
        for ((scopeKey, hosts) in table) {
            if (scopeKey.isBlank() || hosts.isEmpty()) continue
            val hostObj = JSONObject()
            for ((host, entries) in hosts) {
                if (host.isBlank() || entries.isEmpty()) continue
                val array = JSONArray()
                for (entry in entries) {
                    array.put(
                        JSONObject()
                            .put("name", entry.name)
                            .put("paths", JSONArray(entry.paths))
                            .put("time", entry.capturedAt)
                    )
                }
                hostObj.put(host, array)
            }
            if (hostObj.length() > 0) root.put(scopeKey, hostObj)
        }
        return root.toString()
    }

    fun decode(raw: String?): Map<String, Map<String, List<LoginCookieEntry>>> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val root = JSONObject(raw)
            val out = mutableMapOf<String, Map<String, List<LoginCookieEntry>>>()
            val scopeKeys = root.keys()
            while (scopeKeys.hasNext()) {
                val scopeKey = scopeKeys.next()
                val hostObj = root.optJSONObject(scopeKey) ?: continue
                if (scopeKey.isBlank()) continue
                val hosts = mutableMapOf<String, List<LoginCookieEntry>>()
                val hostKeys = hostObj.keys()
                while (hostKeys.hasNext()) {
                    val host = hostKeys.next()
                    val array = hostObj.optJSONArray(host) ?: continue
                    val entries = (0 until array.length()).mapNotNull { i ->
                        val obj = array.optJSONObject(i) ?: return@mapNotNull null
                        val name = obj.optString("name").trim()
                        if (!isValidCookieName(name) || name.length > MAX_LOGIN_COOKIE_NAME_LENGTH) {
                            return@mapNotNull null
                        }
                        val pathsArray = obj.optJSONArray("paths")
                        val paths = if (pathsArray == null) emptyList() else (0 until pathsArray.length())
                            .mapNotNull { j ->
                                pathsArray.optString(j).takeIf { it.isNotBlank() }?.let { normalizeCookiePath(it) }
                            }
                            .distinct()
                        LoginCookieEntry(name, paths, obj.optLong("time"))
                    }
                    if (host.isNotBlank() && entries.isNotEmpty()) hosts[host] = entries
                }
                if (hosts.isNotEmpty()) out[scopeKey] = hosts
            }
            out
        }.getOrDefault(emptyMap())
    }
}

/**
 * 登录 Cookie 名称的落盘持有者：共享偏好 `web_login_cookies` 里一张 JSON 表。
 *
 * 键为 Web 作用域（子智能体与所属主会话共用）；只存名称、捕获目录与最近捕获时刻，绝不存 Cookie 值；
 * 值由界面或数据端口在读取时从 CookieManager 按名称现取，取不到时只显示名称。
 * 读取发生在主线程，写入来自 WebView 请求回调线程，因此整表改写由对象锁串行化；落盘用异步 apply。
 */
internal object WebLoginCookieStore {
    private const val PREFS_NAME = "web_login_cookies"
    private const val KEY_TABLE = "table"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun loadAll(prefs: SharedPreferences): MutableMap<String, Map<String, List<LoginCookieEntry>>> =
        LoginCookieCodec.decode(prefs.getString(KEY_TABLE, null)).toMutableMap()

    @Synchronized
    fun entries(context: Context, sessionId: String, host: String): List<LoginCookieEntry> {
        val scopeKey = scopedSessionKey(sessionId)
        val clean = host.trim().lowercase()
        if (scopeKey.isBlank() || isInternalCookieHost(clean)) return emptyList()
        return LoginCookieCodec.decode(prefs(context).getString(KEY_TABLE, null))[scopeKey]?.get(clean).orEmpty()
    }

    @Synchronized
    fun record(
        context: Context,
        sessionId: String,
        host: String,
        names: List<String>,
        path: String,
        now: Long = System.currentTimeMillis()
    ) {
        val scopeKey = scopedSessionKey(sessionId)
        val clean = host.trim().lowercase()
        if (scopeKey.isBlank() || isInternalCookieHost(clean) || names.isEmpty()) return
        val prefs = prefs(context)
        val table = loadAll(prefs)
        val hosts = table[scopeKey].orEmpty().toMutableMap()
        val merged = mergeLoginCookieEntries(hosts[clean].orEmpty(), names, path, now)
        if (merged.isEmpty()) return
        table[scopeKey] = mergeLoginCookieHost(hosts, clean, merged)
        prefs.edit().putString(KEY_TABLE, LoginCookieCodec.encode(table)).apply()
    }

    @Synchronized
    fun remove(context: Context, sessionId: String, host: String, name: String) {
        val scopeKey = scopedSessionKey(sessionId)
        val clean = host.trim().lowercase()
        if (scopeKey.isBlank() || isInternalCookieHost(clean) || name.isBlank()) return
        val prefs = prefs(context)
        val table = loadAll(prefs)
        val hosts = table[scopeKey].orEmpty().toMutableMap()
        val entries = hosts[clean].orEmpty().filterNot { it.name == name }
        if (entries.isEmpty()) hosts.remove(clean) else hosts[clean] = entries
        if (hosts.isEmpty()) table.remove(scopeKey) else table[scopeKey] = hosts
        prefs.edit().putString(KEY_TABLE, LoginCookieCodec.encode(table)).apply()
    }

    @Synchronized
    fun clearHost(context: Context, sessionId: String, host: String) {
        val scopeKey = scopedSessionKey(sessionId)
        val clean = host.trim().lowercase()
        if (scopeKey.isBlank() || isInternalCookieHost(clean)) return
        val prefs = prefs(context)
        val table = loadAll(prefs)
        val hosts = table[scopeKey].orEmpty().toMutableMap()
        if (hosts.remove(clean) == null) return
        if (hosts.isEmpty()) table.remove(scopeKey) else table[scopeKey] = hosts
        prefs.edit().putString(KEY_TABLE, LoginCookieCodec.encode(table)).apply()
    }

    @Synchronized
    fun clearScope(context: Context, sessionId: String) {
        val scopeKey = scopedSessionKey(sessionId)
        if (scopeKey.isBlank()) return
        val prefs = prefs(context)
        val table = loadAll(prefs)
        if (table.remove(scopeKey) == null) return
        prefs.edit().putString(KEY_TABLE, LoginCookieCodec.encode(table)).apply()
    }

    /** 清空全部作用域的登录 Cookie 名称记录（退出时清除数据与全局清理使用）。 */
    @Synchronized
    fun clearAll(context: Context) {
        prefs(context).edit().clear().apply()
    }
}

/** 一条书签：地址、标题与加入时刻（epoch 毫秒）。 */
internal data class WebBookmarkEntry(
    val url: String,
    val title: String,
    val time: Long,
    /** 主页一行是否显示（管理页圆点按钮控制）；旧数据缺省显示。 */
    val homeVisible: Boolean = true
)

/** 新标签页书签一行的容量：按内容宽度在 4 至 6 枚之间取值（单格目标 52dp、间距 8dp）。 */
internal fun bookmarkHomeCapacity(availableWidthDp: Float): Int {
    val fit = kotlin.math.floor(((availableWidthDp + 8f) / 60f).toDouble()).toInt()
    return fit.coerceIn(4, 6)
}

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
                .put("homeVisible", it.homeVisible)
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
                WebBookmarkEntry(
                    url,
                    obj.optString("title"),
                    obj.optLong("time"),
                    obj.optBoolean("homeVisible", true)
                )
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
        val entry = WebBookmarkEntry(url, title.trim(), System.currentTimeMillis(), homeVisible = true)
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

    /** 上移一格；已在首位或地址不存在时返回 false。 */
    fun moveUp(context: Context, url: String): Boolean {
        val prefs = prefs(context)
        val current = BookmarkCodec.decode(prefs.getString("list", null))
        val index = current.indexOfFirst { it.url == url }
        if (index <= 0) return false
        val next = current.toMutableList()
        val item = next.removeAt(index)
        next.add(index - 1, item)
        prefs.edit().putString("list", BookmarkCodec.encode(next)).apply()
        return true
    }

    /** 设置主页显示开关；地址不存在时返回 false。 */
    fun setHomeVisible(context: Context, url: String, visible: Boolean): Boolean {
        val prefs = prefs(context)
        val current = BookmarkCodec.decode(prefs.getString("list", null))
        val index = current.indexOfFirst { it.url == url }
        if (index < 0) return false
        val next = current.toMutableList()
        next[index] = next[index].copy(homeVisible = visible)
        prefs.edit().putString("list", BookmarkCodec.encode(next)).apply()
        return true
    }

    /** 删除多条并保留原位置，供撤销时按原顺序插回。 */
    fun removeAllWithPositions(context: Context, entries: List<WebBookmarkEntry>): List<Pair<Int, WebBookmarkEntry>> {
        if (entries.isEmpty()) return emptyList()
        val urls = entries.map { it.url }.toSet()
        val prefs = prefs(context)
        val current = BookmarkCodec.decode(prefs.getString("list", null))
        val removed = current.mapIndexedNotNull { index, entry ->
            if (entry.url in urls) index to entry else null
        }
        prefs.edit().putString("list", BookmarkCodec.encode(current.filterNot { it.url in urls })).apply()
        return removed
    }

    /** 按删除前位置插回；位置超出当前长度时追加到末尾。 */
    fun restoreWithPositions(context: Context, removed: List<Pair<Int, WebBookmarkEntry>>) {
        if (removed.isEmpty()) return
        val prefs = prefs(context)
        val current = BookmarkCodec.decode(prefs.getString("list", null)).toMutableList()
        removed.sortedBy { it.first }.forEach { (position, entry) ->
            if (current.none { it.url == entry.url }) {
                current.add(position.coerceIn(0, current.size), entry)
            }
        }
        prefs.edit().putString("list", BookmarkCodec.encode(current)).apply()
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

/** 浏览器级偏好：会话级电脑模式、全局搜索引擎与退出清数据（新标签页 → 浏览器设置里改）。 */
internal object WebBrowserPrefs {
    private const val PREFS_NAME = "web_browser_prefs"
    private const val KEY_SEARCH_ENGINE = "search_engine"
    private const val KEY_CUSTOM_ENGINES = "custom_engines"
    private const val KEY_CLEAR_ON_EXIT = "clear_on_exit"
    private const val KEY_ISOLATION_NOTICE = "isolation_notice_shown"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 电脑模式开关：按 Web 作用域读写，子智能体与所属主会话共用同一设置。 */
    fun desktopMode(context: Context, sessionId: String): Boolean =
        prefs(context).getBoolean(desktopModePrefKey(sessionId), false)

    fun setDesktopMode(context: Context, sessionId: String, on: Boolean) {
        prefs(context).edit().putBoolean(desktopModePrefKey(sessionId), on).apply()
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

    /** 安装后首次进入浏览器时领取一次降级提示；领取后写入偏好，后续不再提示。 */
    fun claimIsolationNoticeOnce(context: Context): Boolean {
        val prefs = prefs(context)
        if (prefs.getBoolean(KEY_ISOLATION_NOTICE, false)) return false
        prefs.edit().putBoolean(KEY_ISOLATION_NOTICE, true).apply()
        return true
    }
}

/**
 * 标签恢复表的纯 JSON 编解码：会话 id → 标签清单与活动项下标。
 *
 * 只记用户可见的非静默标签（普通网页、管理页与无痕页）；旧地址不是 http/https 的丢弃。
 * 活动下标用于完整标签顺序，旧格式（只有 `urls` 与 `active`）仍可读回。
 */
internal object WebTabCodec {
    /** 一条可恢复的标签：管理页没有地址，无痕页保留其无痕属性。 */
    data class SavedTab(
        val url: String,
        val manage: Boolean = false,
        val incognito: Boolean = false
    )

    data class Saved(
        val urls: List<String>,
        val active: Int,
        val tabs: List<SavedTab> = urls.map { SavedTab(it) }
    )

    fun encode(table: Map<String, Saved>): String {
        val root = JSONObject()
        table.forEach { (sessionId, saved) ->
            if (sessionId.isBlank() || saved.tabs.isEmpty()) return@forEach
            val array = JSONArray()
            for (tab in saved.tabs) {
                array.put(
                    JSONObject()
                        .put("url", tab.url)
                        .put("manage", tab.manage)
                        .put("incognito", tab.incognito)
                )
            }
            root.put(
                sessionId,
                JSONObject()
                    .put("tabs", array)
                    .put("active", saved.active.coerceIn(0, saved.tabs.lastIndex))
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
                val tabsArray = obj.optJSONArray("tabs")
                val tabs = if (tabsArray != null) {
                    (0 until tabsArray.length()).mapNotNull { i ->
                        val tab = tabsArray.optJSONObject(i) ?: return@mapNotNull null
                        val manage = tab.optBoolean("manage", false)
                        val incognito = tab.optBoolean("incognito", false)
                        val url = tab.optString("url", "")
                        when {
                            manage -> SavedTab("", manage = true, incognito = false)
                            url.startsWith("http://") || url.startsWith("https://") ->
                                SavedTab(url, false, incognito)
                            else -> null
                        }
                    }
                } else {
                    val array = obj.optJSONArray("urls") ?: continue
                    (0 until array.length()).mapNotNull { i ->
                        array.optString(i)
                            .takeIf { it.startsWith("http://") || it.startsWith("https://") }
                            ?.let { SavedTab(it) }
                    }
                }
                if (tabs.isEmpty()) continue
                val active = obj.optInt("active", 0).coerceIn(0, tabs.lastIndex)
                val urls = tabs.filterNot { it.manage }.map { it.url }
                out[sessionId] = Saved(urls, active, tabs)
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

    /** 指定会话是否留有可恢复的标签；只读偏好，不创建 WebView。 */
    fun has(context: Context, sessionId: String): Boolean =
        load(context, sessionId)?.tabs?.isNotEmpty() == true

    fun save(context: Context, sessionId: String, saved: WebTabCodec.Saved) {
        if (sessionId.isBlank()) return
        if (!saved.hasTabs()) {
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
            if (sessionId.isNotBlank() && saved.hasTabs()) {
                edit.putString(sessionId, WebTabCodec.encode(mapOf(sessionId to saved)))
            }
        }
        edit.apply()
    }
}

/** 只要清单里还有标签就保留，管理页（新标签页）没有 URL 也算一条可见标签。 */
internal fun WebTabCodec.Saved.hasTabs(): Boolean = tabs.isNotEmpty()
