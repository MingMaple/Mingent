package com.zmf.agent.capability.port

/**
 * 浏览器标签快照。
 *
 * [owner] 区分「用户打开的标签」与「助手自己创建的标签」（user / agent），
 * 模型据此决定接管既有标签还是新建；[silent] 表示该标签处于静默占用（用户不可见）。
 */
data class WebTabInfo(
    val id: String,
    val title: String,
    val url: String,
    val loading: Boolean,
    val active: Boolean,
    val owner: String = "user",
    val silent: Boolean = false
)

/**
 * 待执行的页面动作。
 *
 * 参数原样下发给界面实现；能力层不解释 DOM，也不持有脚本文本。
 */
sealed interface DomAction {
    data class Snapshot(val mode: String, val maxNodes: Int) : DomAction
    data class Click(val ref: String?, val selector: String?, val waitMs: Int) : DomAction
    data class TypeText(
        val ref: String,
        val text: String,
        val clear: Boolean,
        val submit: Boolean
    ) : DomAction

    data class Scroll(val deltaY: Int?, val to: String?, val ref: String?) : DomAction
    data class Extract(
        val ref: String?,
        val selector: String?,
        val format: String,
        val maxChars: Int
    ) : DomAction

    data class Wait(
        val ms: Long?,
        val selector: String?,
        val text: String?,
        val timeoutMs: Long
    ) : DomAction
}

/** 页面动作结果；[payload] 为 JSON 文本，由界面实现生成。 */
sealed interface DomResult {
    data class Ok(val payload: String) : DomResult
    data class Failure(val code: String, val message: String) : DomResult
}

/**
 * 网页控制端口。
 *
 * 命令按标签串行执行，全程使用注入脚本，不使用触摸事件与屏幕坐标。
 * 用户终止只结束本次页面操作，不取消助手协程。
 *
 * **每个方法都带 [sessionId]**（用户 2026-11-16）：该参数是**标签归属会话 id**。
 * 主会话传主会话自身 id，子智能体传其隐藏子会话 id（由工具层 `webTagSessionId()` 解析）；
 * 标签表、活动标签、静默占用与关闭动作都按它原样定位，因此主会话与子智能体的标签互不互通，
 * 不同主会话之间也不互通。目标归属会话没有可用标签时明确失败，不回落到显示会话。
 *
 * Profile、Cookie、网页存储、下载记录与电脑模式不按标签归属隔离，而按 **Web 作用域**
 * （子智能体的隐藏子会话归入所属主会话）共享；作用域解析在实现层完成，调用方传原始 id。
 */
interface WebControl {

    /**
     * 打开地址；[newTab] 为真时新建标签。
     *
     * [appContext] 为工具侧传入的应用 Context：浏览页可能从未装配（静默态），
     * 建标签需要它创建 WebView 实例；已有页面实例时可传 null。
     */
    suspend fun open(
        sessionId: String,
        url: String,
        newTab: Boolean,
        appContext: android.content.Context? = null,
        incognito: Boolean = false,
        allowPublicDownload: Boolean = true
    ): DomResult

    /** 该标签归属会话的标签列表。 */
    fun tabs(sessionId: String): List<WebTabInfo>

    /** 在指定标签执行动作；[tabId] 为空表示该标签归属会话的活动标签。 */
    suspend fun act(
        sessionId: String,
        tabId: String?,
        action: DomAction,
        allowPublicDownload: Boolean = true
    ): DomResult

    /**
     * 静默与前台的双向切换：[foreground] 为真把标签挂回界面（用户可看到），
     * 为假转静默（页面实例与租赁保留，用户不可见）。转换不重建页面、不重载。
     */
    suspend fun present(sessionId: String, tabId: String?, foreground: Boolean): DomResult

    /** 终止该标签归属会话某个标签的本次页面操作。 */
    fun abort(sessionId: String, tabId: String?, reason: String)
}
