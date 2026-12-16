package com.zmf.agent.capability.tools.browser.support

import com.zmf.agent.capability.subagent.SubAgentRegistry
import com.zmf.agent.capability.tools.ToolContext

/**
 * 按调用方身份解析传给网页端口的标签归属会话 id。
 *
 * 子智能体取隐藏子会话 id（标签表按它隔离，与主会话互不互通）；主会话原样返回。
 * 子智能体尚未绑定子会话或查不到登记时回退到传入的会话 id。
 */
internal fun resolveWebTagSessionId(
    sessionId: String,
    isSubAgent: Boolean,
    agentId: String,
    childSessionOf: (String) -> String = { SubAgentRegistry.find(it)?.childSessionId.orEmpty() }
): String {
    if (!isSubAgent) return sessionId
    val child = childSessionOf(agentId)
    return child.ifBlank { sessionId }
}

/**
 * 传给 [com.zmf.agent.capability.port.WebControl] 与
 * [com.zmf.agent.capability.port.WebDataControl] 的标签归属会话 id。
 *
 * 标签的查找、切换与关闭按该 id 原样定位；Profile、Cookie、网页存储、下载记录、
 * 电脑模式等由实现层映射到所属 Web 作用域，因此子智能体与主会话共用一套 Web 数据。
 */
internal fun ToolContext.webTagSessionId(): String =
    resolveWebTagSessionId(sessionId, isSubAgent, agentId)
