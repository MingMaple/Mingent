package com.zmf.agent.capability.tools.browser.browser_bookmarks

import com.zmf.agent.capability.tools.Tool
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.capability.tools.browser.support.data
import com.zmf.agent.capability.tools.browser.support.textOrNull
import com.zmf.agent.capability.tools.browser.support.toToolResult
import com.zmf.agent.capability.tools.browser.support.unavailable
import com.zmf.agent.core.model.PermissionLevel
import org.json.JSONObject

/** 书签：查看、加入、重命名与删除。 */
class BrowserBookmarksTool : Tool {

    override val name = "browser_bookmarks"

    override val description =
        "查看或编辑内置浏览器的书签。action=list 列出全部书签（可按 query 过滤）；" +
            "add 加入书签（url 必填，title 可选，缺省用域名）；rename 重命名（url 与 title 必填）；" +
            "remove 删除（url 必填，需 confirm=true；非用户明确要求时先确认）。只读档可用。"

    override val parametersJson = """
        {
          "type": "object",
          "properties": {
            "action": {"type": "string", "enum": ["list", "add", "rename", "remove"], "description": "动作，必填"},
            "url": {"type": "string", "description": "书签地址（add / rename / remove 必填）"},
            "title": {"type": "string", "description": "书签标题（rename 必填；add 可选）"},
            "query": {"type": "string", "description": "list 时的过滤词"},
            "limit": {"type": "integer", "description": "list 返回条数上限，1–100，默认 50"},
            "confirm": {"type": "boolean", "description": "remove 时必须为 true"},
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
        if (action !in setOf("list", "add", "rename", "remove")) {
            return ToolResult.Error("[E_INVALID_ARGUMENT] action 只接受 list、add、rename 或 remove：按清单补齐后重试")
        }
        val web = data() ?: return unavailable()
        web.bind(ctx.context)
        val result = when (action) {
            "list" -> web.bookmarkList(args.textOrNull("query"), args.optInt("limit", 50).coerceIn(1, 100))
            "add" -> {
                val url = args.textOrNull("url")
                    ?: return ToolResult.Error("[E_INVALID_ARGUMENT] add 需要 url：给出 http 或 https 地址后重试")
                web.bookmarkAdd(url, args.textOrNull("title"))
            }
            "rename" -> {
                val url = args.textOrNull("url")
                    ?: return ToolResult.Error("[E_INVALID_ARGUMENT] rename 需要 url：给出要改名的书签地址后重试")
                val title = args.textOrNull("title")
                    ?: return ToolResult.Error("[E_INVALID_ARGUMENT] rename 需要 title：给出新标题后重试")
                web.bookmarkRename(url, title)
            }
            else -> {
                val url = args.textOrNull("url")
                    ?: return ToolResult.Error("[E_INVALID_ARGUMENT] remove 需要 url：给出要删除的书签地址后重试")
                web.bookmarkRemove(url, args.optBoolean("confirm", false))
            }
        }
        return result.toToolResult()
    }
}
