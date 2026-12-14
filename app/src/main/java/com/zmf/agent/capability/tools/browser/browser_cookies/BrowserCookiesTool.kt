package com.zmf.agent.capability.tools.browser.browser_cookies

import com.zmf.agent.capability.tools.Tool
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.capability.tools.browser.support.data
import com.zmf.agent.capability.tools.browser.support.textOrNull
import com.zmf.agent.capability.tools.browser.support.toToolResult
import com.zmf.agent.capability.tools.browser.support.unavailable
import com.zmf.agent.core.model.PermissionLevel
import org.json.JSONObject

/** Cookie 与登录数据：查看、写入、删除与清空。 */
class BrowserCookiesTool : Tool {

    override val name = "browser_cookies"

    override val description =
        "查看或编辑内置浏览器的 Cookie。action=list 列出站点与条数（给 site 则列出该站点可读的 Cookie 名单）；" +
            "add 给站点写入一条（site、name、value 必填）；remove 删除（site 必填，给 name 只删一条，不给则清该站可读的全部）；" +
            "clear 清除全部 Cookie（需 confirm=true）。HttpOnly 项不在可读名单内。删除前如非用户明确要求，先向用户确认。" +
            "只读档可用。"

    override val parametersJson = """
        {
          "type": "object",
          "properties": {
            "action": {"type": "string", "enum": ["list", "add", "remove", "clear"], "description": "动作，必填"},
            "site": {"type": "string", "description": "站点名（如 example.com），add / remove 必填，list 可选"},
            "name": {"type": "string", "description": "Cookie 名：add 必填；remove 可选"},
            "value": {"type": "string", "description": "Cookie 值：add 必填"},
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
        if (action !in setOf("list", "add", "remove", "clear")) {
            return ToolResult.Error("[E_INVALID_ARGUMENT] action 只接受 list、add、remove 或 clear：按清单补齐后重试")
        }
        val web = data() ?: return unavailable()
        web.bind(ctx.context)
        val result = when (action) {
            "list" -> web.cookieList(ctx.sessionId, args.textOrNull("site"))
            "add" -> {
                val site = args.textOrNull("site")
                    ?: return ToolResult.Error("[E_INVALID_ARGUMENT] add 需要 site：给出站点名后重试")
                val name = args.textOrNull("name")
                    ?: return ToolResult.Error("[E_INVALID_ARGUMENT] add 需要 name：给出 Cookie 名后重试")
                val value = args.textOrNull("value")
                    ?: return ToolResult.Error("[E_INVALID_ARGUMENT] add 需要 value：给出 Cookie 值后重试")
                web.cookieAdd(site, name, value)
            }
            "remove" -> {
                val site = args.textOrNull("site")
                    ?: return ToolResult.Error("[E_INVALID_ARGUMENT] remove 需要 site：给出站点名后重试")
                web.cookieRemove(site, args.textOrNull("name"))
            }
            else -> web.cookieClear(args.optBoolean("confirm", false))
        }
        return result.toToolResult()
    }
}
