package com.zmf.agent.capability.tools.browser.browser_history

import com.zmf.agent.capability.tools.Tool
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.capability.tools.browser.support.data
import com.zmf.agent.capability.tools.browser.support.textOrNull
import com.zmf.agent.capability.tools.browser.support.toToolResult
import com.zmf.agent.capability.tools.browser.support.unavailable
import com.zmf.agent.core.model.PermissionLevel
import org.json.JSONObject

/** 浏览记录：查看、按地址删除与清空（当前会话）。 */
class BrowserHistoryTool : Tool {

    override val name = "browser_history"

    override val description =
        "查看或删除本会话的浏览记录。action=list 列出（可按 query 过滤）；search 按关键词检索；" +
            "remove 删除地址为 url 的记录（带 time 时只删该时刻的一条）；clear 清空本会话记录（需 confirm=true）。" +
            "删除前如非用户明确要求，先向用户确认。只读档可用。"

    override val parametersJson = """
        {
          "type": "object",
          "properties": {
            "action": {"type": "string", "enum": ["list", "search", "remove", "clear"], "description": "动作，必填"},
            "query": {"type": "string", "description": "search 时的关键词；list 时可作过滤词"},
            "url": {"type": "string", "description": "remove 时必填：要删除的记录地址"},
            "time": {"type": "integer", "description": "remove 时的访问时刻（毫秒），缺省删除该地址的全部记录"},
            "limit": {"type": "integer", "description": "返回条数上限，1–100，默认 20"},
            "confirm": {"type": "boolean", "description": "clear 时必须为 true"},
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
        if (action !in setOf("list", "search", "remove", "clear")) {
            return ToolResult.Error("[E_INVALID_ARGUMENT] action 只接受 list、search、remove 或 clear：按清单补齐后重试")
        }
        val web = data() ?: return unavailable()
        web.bind(ctx.context)
        val result = when (action) {
            "list" -> web.historyList(ctx.sessionId, args.textOrNull("query"), args.optInt("limit", 20).coerceIn(1, 100))
            "search" -> {
                val query = args.textOrNull("query")
                    ?: return ToolResult.Error("[E_INVALID_ARGUMENT] search 需要 query：给出关键词后重试")
                web.historyList(ctx.sessionId, query, args.optInt("limit", 20).coerceIn(1, 100))
            }
            "remove" -> {
                val url = args.textOrNull("url")
                    ?: return ToolResult.Error("[E_INVALID_ARGUMENT] remove 需要 url：给出要删除的记录地址后重试")
                val time = if (args.has("time")) args.optLong("time") else null
                web.historyRemove(ctx.sessionId, url, time)
            }
            else -> web.historyClear(ctx.sessionId, args.optBoolean("confirm", false))
        }
        return result.toToolResult()
    }
}
