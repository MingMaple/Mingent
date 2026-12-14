package com.zmf.agent.capability.port

import android.content.Context

/**
 * 浏览器数据与标签管理端口：标签切换/关闭/导航、浏览记录、书签、Cookie、下载、设置与搜索。
 *
 * 与 [WebControl] 分工：[WebControl] 负责页面内容（打开、快照、点击、输入、静默与前台切换），
 * 本端口负责浏览器自身的数据与状态。方法一律带 `sessionId` 的与浏览记录、标签有关（按会话隔离），
 * 其余数据（书签、Cookie、下载、设置）是全局一份。
 *
 * 实现落 `feature/chat/WebDataAutomation.kt`，数据读写复用 web 管理页的同一批存储，
 * 因此助手对数据的增删会立即反映在浏览页界面上。
 *
 * 删除类动作带 `confirm` 参数：未确认时返回 `E_CONFIRM_REQUIRED`，模型应先向用户确认再重试。
 */
interface WebDataControl {

    /** 绑定应用 Context：浏览页从未打开时，数据工具也要读写清单。 */
    fun bind(context: Context)

    /** 该会话的标签清单（含静默占用与无痕标签）。 */
    suspend fun tabsList(sessionId: String): DomResult

    /** 切换活动标签；静默占用的标签需先用 `browser_present` 设为前台。 */
    suspend fun tabActivate(sessionId: String, tabId: String?): DomResult

    /** 关闭标签（缺省关闭活动标签）。 */
    suspend fun tabClose(sessionId: String, tabId: String?): DomResult

    /** 页内导航：[direction] 取 `back`、`forward`、`reload`。 */
    suspend fun tabNavigate(sessionId: String, tabId: String?, direction: String): DomResult

    /** 浏览记录清单（当前会话），可按标题或地址过滤。 */
    suspend fun historyList(sessionId: String, query: String?, limit: Int): DomResult

    /** 删除浏览记录：按地址匹配，[time] 非空时只删该时刻的一条。 */
    suspend fun historyRemove(sessionId: String, url: String, time: Long?): DomResult

    /** 清空当前会话浏览记录；[confirm] 必须为真。 */
    suspend fun historyClear(sessionId: String, confirm: Boolean): DomResult

    /** 书签清单，可按标题或地址过滤。 */
    suspend fun bookmarkList(query: String?, limit: Int): DomResult

    /** 加入书签；同地址已存在时失败。 */
    suspend fun bookmarkAdd(url: String, title: String?): DomResult

    /** 重命名书签标题。 */
    suspend fun bookmarkRename(url: String, title: String): DomResult

    /** 删除书签；[confirm] 必须为真。 */
    suspend fun bookmarkRemove(url: String, confirm: Boolean): DomResult

    /** Cookie 清单：指定 [site] 时列出该站点的条目，否则列出站点与条数。 */
    suspend fun cookieList(sessionId: String, site: String?): DomResult

    /** 给站点写入一条 Cookie（`name=value`，path=/）。 */
    suspend fun cookieAdd(site: String, name: String, value: String): DomResult

    /** 删除一条 Cookie（[name] 为空时清除该站点可读的全部 Cookie）。 */
    suspend fun cookieRemove(site: String, name: String?): DomResult

    /** 清除全部 Cookie；[confirm] 必须为真。 */
    suspend fun cookieClear(confirm: Boolean): DomResult

    /** 下载清单（含状态）。 */
    suspend fun downloadList(limit: Int): DomResult

    /**
     * 对一条下载记录执行动作：[action] 取 `pause`、`resume`、`retry`、`cancel`、`remove_record`、`delete_file`。
     */
    suspend fun downloadAction(id: Long, action: String, confirm: Boolean): DomResult

    /** 清空下载记录（进行中的任务取消，已下载的文件保留）；[confirm] 必须为真。 */
    suspend fun downloadClear(confirm: Boolean): DomResult

    /** 读取浏览器设置：电脑模式、当前搜索引擎、可用引擎、下载目录、退出时清除数据。 */
    suspend fun settingsGet(): DomResult

    /** 修改浏览器设置：`key` 取 `desktop_mode`、`search_engine`、`download_dir`、`clear_on_exit`。 */
    suspend fun settingsSet(key: String, value: String): DomResult

    /** 清除浏览器数据：`kinds` 取 `cookies`、`storage`、`history`、`downloads`、`bookmarks`、`all`。 */
    suspend fun clearData(kinds: List<String>, confirm: Boolean): DomResult

    /** 按引擎搜索或直接打开地址：按「像不像网址」分流后经浏览页打开或转静默。 */
    suspend fun search(
        sessionId: String,
        query: String,
        engineId: String?,
        newTab: Boolean,
        foreground: Boolean
    ): DomResult
}
