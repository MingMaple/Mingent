package com.zmf.agent.feature.chat

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject

/** 管理标签页的保留键：以路径里不会出现的字符开头，落盘与文件打开逻辑都按它排除。 */
const val MANAGE_KEY = "\u0000manage"

/** 一条预览标签：地址即身份，同一个路径不会开出第二条；[manage] 标记管理标签页。 */
internal data class PreviewTab(val path: String, val manage: Boolean = false)

/**
 * 预览标签的进程级持有者：已打开的文件、当前选中项、各自的版本与已读文本。
 *
 * 与 [BrowserState] 同一套结构：标签按会话挂起与挂回，切换会话不串内容。差异在于
 * **标签清单会落盘**——用户把应用从后台划掉之后，顶栏入口与标签仍在，只是内容需要重读；
 * 已读出的文本只留在内存里，随进程一起消失。
 */
internal object PreviewTabs {

    private const val PREFS_NAME = "preview_tabs"
    private const val KEY_PREFIX = "tabs_"

    /** 同时最多保留几条：与浏览器标签同一取舍，超出时丢最早打开的一条。 */
    private const val MAX_TABS = 8

    val tabs = mutableStateListOf<PreviewTab>()

    /**
     * 从预览页内部打开文件的来路（如 md 里的产物链接）。
     *
     * 与标签清单分开：标签是「打开过什么」，这里只记录「从哪一层进来的」，
     * 系统返回据此逐层退回，直到第一层预览才回到主页。
     */
    private val trail = mutableListOf<String>()

    var activePath by mutableStateOf<String?>(null)
        private set

    /** 标签打开（或上次进入页面）时记录的文件版本，用于判断「文件被改写」；键带会话，切回不丢。 */
    private val versions = mutableStateMapOf<String, Long>()

    private class Parked(val tabs: List<PreviewTab>, val active: String?)

    /**
     * 当前持有标签的会话 id。
     *
     * 用 Compose 状态承载：会话首次绑定或切换时，顶栏入口的计数依赖它重新求值，
     * 否则 owner 变化而标签表未变时会漏掉一次重组。
     */
    private var owner by mutableStateOf("")
    private val parked = mutableMapOf<String, Parked>()
    private var appContext: Context? = null

    /** 当前持有标签的会话 id：正文缓存与版本表都以它作键的前缀。 */
    val ownerSessionId: String get() = owner

    /** 当前标签；选中项刚被关掉时退回最后一条。 */
    val active: PreviewTab? get() = tabs.firstOrNull { it.path == activePath } ?: tabs.lastOrNull()

    /** 顶栏入口的显隐依据：标签总数（文件标签页与管理页合计）为零就不占位。 */
    val count: Int get() = tabs.size

    /**
     * 指定会话的标签数（顶栏入口判据）。
     *
     * 当前会话读实时表；挂起会话读内存表；本进程尚未进入的会话才读磁盘恢复表。
     * 这样切换会话的首帧就能给出正确结果，不用等 [switchTo] 跑完再闪一下图标。
     */
    fun countFor(sessionId: String, context: Context): Int {
        if (sessionId.isEmpty()) return 0
        if (sessionId == owner) return tabs.size
        parked[sessionId]?.let { return it.tabs.size }
        return loadState(context, sessionId).tabs.size
    }

    /** 管理标签页是否在场；文件页关闭的连带规则以它为准。 */
    val manageOpen: Boolean get() = tabs.any { it.manage }

    /** 已记录的版本；没有记录时返回 -1，供界面做 `remember` 的键。 */
    fun versionOf(path: String?): Long = path?.let { versions[key(it)] } ?: -1L

    /** 会话内版本表的键：与正文缓存同一套「会话 + 路径」前缀。 */
    private fun key(path: String) = owner + "|" + path

    /**
     * 打开一个文件：已存在则只聚焦，不存在则新建一条并聚焦。
     *
     * 不按「轮次」或「来源」区分：同一个文件在多轮里被写过，仍指向它当前的内容，
     * 各轮的卡片各自指向同一标签，轮次语义由卡片所在的回合承担。
     */
    fun open(path: String) {
        if (tabs.none { it.path == path }) {
            if (tabs.size >= MAX_TABS) {
                // 淘汰最早打开的一条文件标签；管理页是控制页，不参与淘汰
                val dropped = tabs.first { !it.manage }
                tabs.remove(dropped)
                versions.remove(key(dropped.path))
                PreviewTextCache.drop(owner, dropped.path)
            }
            tabs.add(PreviewTab(path))
        }
        activePath = path
        save()
    }

    /**
     * 打开（或聚焦）管理标签页：键为 [MANAGE_KEY]，从控制台进入文件管理与标签区加号共用这一个入口。
     * 已在名单里时只聚焦；落盘时跳过它，重新进 App 不自动恢复管理页。
     */
    fun openManage() {
        if (tabs.none { it.manage }) tabs.add(PreviewTab(MANAGE_KEY, manage = true))
        activePath = MANAGE_KEY
        save()
    }

    /** 切到已经打开的标签；不在名单里时什么都不做。 */
    fun activate(path: String) {
        if (tabs.any { it.path == path }) {
            activePath = path
            save()
        }
    }

    /**
     * 在预览页内部打开另一个文件（正文里的文件链接）：先记下来路，再切到目标。
     *
     * 与 [open] 分开是因为来源不同：从会话卡片打开的文件没有上一层，
     * 系统返回直接回主页；而正文链接是「从当前这一页进去的」，返回应退回当前页。
     */
    fun openChild(path: String) {
        val from = activePath
        if (from != null && from != path) trail.add(from)
        open(path)
    }

    /** 系统返回：先退管理页的目录栈（粒度最细），再退跨标签的来路；都没有时返回 false，由调用方回主页。 */
    fun back(): Boolean {
        if (active?.manage == true && FileBrowserState.back()) return true
        while (trail.isNotEmpty()) {
            val previous = trail.removeAt(trail.lastIndex)
            // 来路已被关闭时继续往上找，不停在一个不存在的标签上
            if (tabs.any { it.path == previous }) {
                activePath = previous
                save()
                return true
            }
        }
        return false
    }

    /**
     * 关掉一条标签；关掉当前项时落到原位置的下一项，没有则退回最后一条。
     *
     * 连带规则（用户口径，与 DSH 不同——DSH 靠浏览页与文件页并存实现同效）：
     * - 没有管理页时关掉**最后一个文件标签页**：直接打开管理标签页，不退回主页；
     * - 关掉管理页且再无文件标签页：标签清单变空，页面层据此退回主页，顶栏入口随之消失。
     */
    fun close(path: String) {
        val index = tabs.indexOfFirst { it.path == path }
        if (index < 0) return
        val closingManage = tabs[index].manage
        tabs.removeAt(index)
        versions.remove(key(path))
        PreviewTextCache.drop(owner, path)
        trail.removeAll { it == path }
        if (activePath == path) {
            activePath = tabs.getOrNull(index)?.path ?: tabs.lastOrNull()?.path
        }
        if (!closingManage && tabs.none { it.manage }) {
            openManage()
            return
        }
        save()
    }

    /**
     * 进入页面时对账一次文件版本。
     *
     * 返回 true 表示这份文件与上次记录相比已被改写（或替换），界面据此显示一行「文件已更新」；
     * 首次记录返回 false，不会把「刚打开」当成「刚被改」。
     */
    fun observe(path: String, version: Long): Boolean {
        val k = key(path)
        val known = versions[k]
        if (known == version) return false
        versions[k] = version
        return known != null
    }

    /** 重读一条文件标签：清版本记录与正文缓存，界面据此重建来源并重新读盘。管理页没有文件正文，不动。 */
    fun refresh(path: String) {
        if (path == MANAGE_KEY) return
        versions.remove(key(path))
        PreviewTextCache.drop(owner, path)
    }

    /** 重新读取：全部文件标签重读；管理页的目录清单重列由 [FileBrowserState.reload] 承担。 */
    fun refreshAll() {
        for (tab in tabs.toList()) refresh(tab.path)
    }

    /**
     * 会话切换：挂起旧会话的标签，挂回新会话的那一套。
     *
     * 新会话第一次进入时从磁盘读回上次留下的清单——这是「从后台划掉再打开」仍能看见入口的来源。
     * 版本与已读文本都以「会话 + 路径」为键：切换会话不再整表清空，切回原会话时
     * 已读出的正文与版本记录仍然有效，不必重读。
     */
    fun switchTo(context: Context, sessionId: String) {
        appContext = context.applicationContext
        if (sessionId == owner) return
        if (owner.isEmpty()) {
            // 首次挂载：没有旧会话可挂起。内存里若已有标签（打开预览早于这次切换），它们属于本会话，
            // 不能清；只有确实为空时才从磁盘读回上次留下的清单
            owner = sessionId
            if (tabs.isEmpty()) {
                val saved = loadState(context, sessionId)
                tabs.addAll(saved.tabs)
                activePath = saved.active?.takeIf { path -> tabs.any { it.path == path } }
                    ?: tabs.firstOrNull()?.path
            }
            activePath = activePath ?: tabs.firstOrNull()?.path
            // 绑定前若已通过 open/openManage 打开过标签，此前因 owner 为空未能落盘，这里补写一次
            if (tabs.isNotEmpty()) save()
            return
        }
        parked[owner] = Parked(tabs.toList(), activePath)
        owner = sessionId
        trail.clear()
        val back = parked.remove(sessionId)
        tabs.clear()
        if (back != null) {
            tabs.addAll(back.tabs)
            activePath = back.active?.takeIf { path -> tabs.any { it.path == path } }
                ?: tabs.firstOrNull()?.path
        } else {
            val saved = loadState(context, sessionId)
            tabs.addAll(saved.tabs)
            activePath = saved.active?.takeIf { path -> tabs.any { it.path == path } }
                ?: tabs.firstOrNull()?.path
        }
    }

    /** 删除会话：它挂起的标签清单、磁盘上的清单键与正文缓存一并清掉；
     * 若删的正是当前持有者（先删后切的场景），当前表也整表清空。 */
    fun forgetSession(context: Context, sessionId: String) {
        if (sessionId.isEmpty()) return
        parked.remove(sessionId)
        val ctx = appContext ?: context.applicationContext
        prefs(ctx).edit().remove(KEY_PREFIX + sessionId).apply()
        PreviewTextCache.clearSession(sessionId)
        FileBrowserState.forget(sessionId)
        if (sessionId == owner) {
            tabs.clear()
            trail.clear()
            activePath = null
            versions.clear()
            owner = ""
        }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun save() {
        val context = appContext ?: return
        if (owner.isEmpty()) return
        if (tabs.isEmpty()) {
            prefs(context).edit().remove(KEY_PREFIX + owner).apply()
            return
        }
        val array = JSONArray()
        tabs.forEach { tab ->
            array.put(JSONObject().put("path", tab.path).put("manage", tab.manage))
        }
        val root = JSONObject()
            .put("tabs", array)
            .put("active", activePath ?: JSONObject.NULL)
        prefs(context).edit().putString(KEY_PREFIX + owner, root.toString()).apply()
    }

    private class SavedState(val tabs: List<PreviewTab>, val active: String?)

    /** 读回某会话的标签清单与活动项；旧版按行保存的路径列表仍可读回。 */
    private fun loadState(context: Context, sessionId: String): SavedState {
        val raw = prefs(context).getString(KEY_PREFIX + sessionId, null) ?: return SavedState(emptyList(), null)
        val parsed = runCatching {
            val root = JSONObject(raw)
            val array = root.optJSONArray("tabs") ?: return@runCatching null
            val list = (0 until array.length()).mapNotNull { i ->
                val item = array.optJSONObject(i) ?: return@mapNotNull null
                val path = item.optString("path", "")
                if (path.isEmpty()) null else PreviewTab(path, manage = item.optBoolean("manage", false))
            }
            val active = if (root.isNull("active")) null else root.optString("active", "").takeIf { it.isNotEmpty() }
            SavedState(list, active)
        }.getOrNull()
        if (parsed != null) return parsed
        val list = raw.split('\n').filter { it.isNotBlank() }.map {
            PreviewTab(it, manage = it == MANAGE_KEY)
        }
        return SavedState(list, null)
    }
}

/** 一份已经读出的文本：切标签回来时直接显示，不必重读。 */
internal class PreviewText(
    val version: Long,
    var text: String,
    var nextLine: Int,
    var eof: Boolean,
    var binary: Boolean
)

/** 已读文本的内存缓存：键为「会话 + 路径」，版本不一致即作废；关标签或清会话时释放。 */
internal object PreviewTextCache {

    private val entries = HashMap<String, PreviewText>()

    private fun key(sessionId: String, path: String) = sessionId + "|" + path

    fun get(sessionId: String, path: String, version: Long): PreviewText? =
        entries[key(sessionId, path)]?.takeIf { it.version == version }

    fun put(sessionId: String, path: String, entry: PreviewText) {
        entries[key(sessionId, path)] = entry
    }

    fun drop(sessionId: String, path: String) {
        entries.remove(key(sessionId, path))
    }

    /** 删除某个会话的全部正文缓存（删会话时用）。 */
    fun clearSession(sessionId: String) {
        val prefix = sessionId + "|"
        entries.keys.removeAll { it.startsWith(prefix) }
    }
}
