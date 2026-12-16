package com.zmf.agent.capability.port

import android.content.Context

/**
 * 浏览器数据与标签管理端口：标签切换/关闭/导航、浏览记录、书签、Cookie、下载、设置与搜索。
 *
 * 与 [WebControl] 分工：[WebControl] 负责页面内容（打开、快照、点击、输入、静默与前台切换），
 * 本端口负责浏览器自身的数据与状态。
 *
 * `sessionId` 是标签归属会话 id：主会话传主会话自身 id，子智能体传其隐藏子会话 id。
 * 标签清单、标签切换/关闭/导航与无痕选择态按该 id 原样隔离，主会话与子智能体的标签互不互通。
 * Cookie、网页存储、下载记录、电脑模式、Cookie 站点记录与登录 Cookie 名称表按 **Web 作用域**
 * （子智能体与所属主会话共用一套 Web）定位；浏览记录、书签、搜索引擎与自定义引擎、隐私设置保持全局一份。
 *
 * 实现落 `feature/chat/WebDataAutomation.kt`，数据读写复用 web 管理页的同一批存储，
 * 因此助手对数据的增删会立即反映在浏览页界面上。
 *
 * 删除类动作带 `confirm` 参数：未确认时返回 `E_CONFIRM_REQUIRED`，模型应先向用户确认再重试。
 */
interface WebDataControl {

    /** 绑定应用 Context：浏览页从未打开时，数据工具也要读写清单。 */
    fun bind(context: Context)

    /** 该标签归属会话的标签清单（含静默占用与无痕标签）。 */
    suspend fun tabsList(sessionId: String): DomResult

    /** 切换活动标签；静默占用的标签需先用 `browser_present` 设为前台。 */
    suspend fun tabActivate(sessionId: String, tabId: String?): DomResult

    /** 关闭标签（缺省关闭活动标签）。 */
    suspend fun tabClose(sessionId: String, tabId: String?): DomResult

    /** 页内导航：[direction] 取 `back`、`forward`、`reload`。 */
    suspend fun tabNavigate(sessionId: String, tabId: String?, direction: String): DomResult

    /** 全局浏览记录清单，可按标题或地址过滤。 */
    suspend fun historyList(query: String?, limit: Int): DomResult

    /** 删除浏览记录：按地址匹配，[time] 非空时只删该时刻的一条。 */
    suspend fun historyRemove(url: String, time: Long?): DomResult

    /** 清空全部浏览记录（全局）；[confirm] 必须为真。 */
    suspend fun historyClear(confirm: Boolean): DomResult

    /**
     * 书签清单，可按标题或地址过滤。每条包含全局管理页顺序 `order`（从 1 起）、
     * 标题、地址、加入时刻与主页显示状态 `home_visible`。
     */
    suspend fun bookmarkList(query: String?, limit: Int): DomResult

    /** 加入书签；同地址已存在时失败。 */
    suspend fun bookmarkAdd(url: String, title: String?): DomResult

    /** 重命名书签标题。 */
    suspend fun bookmarkRename(url: String, title: String): DomResult

    /** 删除书签；[confirm] 必须为真。 */
    suspend fun bookmarkRemove(url: String, confirm: Boolean): DomResult

    /** 按地址设置主页显示；地址不存在返回 `E_NOT_FOUND`。按全局书签表操作。 */
    suspend fun bookmarkSetHomeVisible(url: String, visible: Boolean): DomResult

    /**
     * 按地址把书签上移一格。首行返回成功且 `moved=false`，不报错；
     * 地址不存在返回 `E_NOT_FOUND`。按全局书签表操作。
     */
    suspend fun bookmarkMoveUp(url: String): DomResult

    /**
     * Cookie 清单：指定 [site] 时列出该站点的 Cookie 条目与登录 Cookie（能取得值时含值，否则只列名称）；
     * 否则列出站点、Cookie 条数与登录 Cookie 名称数。登录 Cookie 按页面脚本不可读识别。
     */
    suspend fun cookieList(sessionId: String, site: String?): DomResult

    /** 给站点写入一条可读 Cookie（`name=value`，path=/）；同名登录名称会从名称表移除。 */
    suspend fun cookieAdd(sessionId: String, site: String, name: String, value: String): DomResult

    /**
     * 删除 Cookie：给 [name] 时删除同名可读项，并对已捕获的同名登录项发送过期指令；
     * [name] 为空时清除该站可读项与已捕获的登录项。登录项按名称发送过期指令，不保证清除全部非根路径项。
     */
    suspend fun cookieRemove(sessionId: String, site: String, name: String?): DomResult

    /** 清除该 Web 作用域的全部 Cookie 与登录 Cookie 名称表；[confirm] 必须为真。 */
    suspend fun cookieClear(sessionId: String, confirm: Boolean): DomResult

    /** 当前 Web 作用域的浏览器下载清单（含状态；主会话与所属子智能体共用）。 */
    suspend fun downloadList(sessionId: String, limit: Int): DomResult

    /**
     * 当前 Web 作用域的待处理页面下载请求：返回 url、建议文件名、MIME、触发标签与触发时间。
     * 读取后保留，不清除；请求由助手据地址改用 `download_file` 写入工作区。
     */
    suspend fun downloadPending(sessionId: String): DomResult

    /**
     * 对一条下载记录执行动作：[action] 取 `pause`、`resume`、`retry`、`cancel`、`remove_record`、`delete_file`。
     */
    suspend fun downloadAction(sessionId: String, id: Long, action: String, confirm: Boolean): DomResult

    /** 清空当前 Web 作用域的浏览器下载记录（进行中的任务取消，已下载的文件保留）；[confirm] 必须为真。 */
    suspend fun downloadClear(sessionId: String, confirm: Boolean): DomResult

    /** 读取浏览器设置：当前 Web 作用域的电脑模式、当前搜索引擎、可用引擎与退出时清除数据。 */
    suspend fun settingsGet(sessionId: String): DomResult

    /**
     * 修改浏览器设置：`key` 取 `desktop_mode`、`search_engine`、`clear_on_exit`。
     * `desktop_mode` 作用于当前 Web 作用域；`search_engine` 与 `clear_on_exit` 作用于全局。
     */
    suspend fun settingsSet(sessionId: String, key: String, value: String): DomResult

    /**
     * 清除浏览器数据：`kinds` 取 `cookies`、`storage`、`history`、`downloads`、`bookmarks`、`all`。
     * Cookie、网页存储、登录 Cookie 名称表与下载记录作用于当前 Web 作用域；浏览记录与书签作用于全局。
     */
    suspend fun clearData(sessionId: String, kinds: List<String>, confirm: Boolean): DomResult

    /** 按引擎搜索或直接打开地址：按「像不像网址」分流后经浏览页打开或转静默。 */
    suspend fun search(
        sessionId: String,
        query: String,
        engineId: String?,
        newTab: Boolean,
        foreground: Boolean,
        incognito: Boolean = false,
        allowPublicDownload: Boolean = true
    ): DomResult
}
