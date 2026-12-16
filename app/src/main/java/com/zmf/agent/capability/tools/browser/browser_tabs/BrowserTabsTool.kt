package com.zmf.agent.capability.tools.browser.browser_tabs

import com.zmf.agent.capability.tools.Tool
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.capability.tools.browser.support.data
import com.zmf.agent.capability.tools.browser.support.tabId
import com.zmf.agent.capability.tools.browser.support.toToolResult
import com.zmf.agent.capability.tools.browser.support.unavailable
import com.zmf.agent.capability.tools.browser.support.webTagSessionId
import com.zmf.agent.core.model.PermissionLevel
import org.json.JSONObject

/**
 * 浏览器标签管理：列出、切换、关闭与页内导航。
 *
 * 与 browser_open（打开/新建标签）互补；静默与前后台的转换仍归 browser_present。
 * 只操作调用方会话的标签（会话隔离与 browser_* 一致）。
 */
class BrowserTabsTool : Tool {

    override val name = "browser_tabs"

    override val description =
        "管理内置浏览页的标签：action=list 列出标签（含 tab_id、title、url、active、silent、incognito、owner）；" +
            "activate 切换活动标签；close 关闭标签；back / forward / reload 在当前标签内后退、前进或刷新。" +
            "只操作本调用归属的标签；子智能体使用独立的标签表，与主会话不互通。" +
            "静默占用的标签需先用 browser_present 设为前台再切换。" +
            "关闭标签前如非用户明确要求，先向用户确认。只读档可用。"

    override val parametersJson = """
        {
          "type": "object",
          "properties": {
            "action": {"type": "string", "enum": ["list", "activate", "close", "back", "forward", "reload"], "description": "要执行的动作，必填"},
            "tab_id": {"type": "string", "description": "目标标签 id；缺省时 close / back / forward / reload 作用于该会话的活动标签"},
            "description": {"type": "string", "description": "这一步在做什么，5–10 个词"}
          },
          "required": ["action"]
        }
    """.trimIndent()

    override val minPermission = PermissionLevel.READ_ONLY

    override val mutates = true

    override val sandboxSensitive = false

    override suspend fun invoke(args: JSONObject, ctx: ToolContext): ToolResult {
        val action = args.optString("action", "").trim().lowercase()
        if (action !in setOf("list", "activate", "close", "back", "forward", "reload")) {
            return ToolResult.Error(
                "[E_INVALID_ARGUMENT] action 只接受 list、activate、close、back、forward 或 reload：按清单补齐后重试"
            )
        }
        val web = data() ?: return unavailable()
        web.bind(ctx.context)
        val id = args.tabId()
        val result = when (action) {
            "list" -> web.tabsList(ctx.webTagSessionId())
            "activate" -> web.tabActivate(ctx.webTagSessionId(), id)
            "close" -> web.tabClose(ctx.webTagSessionId(), id)
            else -> web.tabNavigate(ctx.webTagSessionId(), id, action)
        }
        return result.toToolResult()
    }
}
