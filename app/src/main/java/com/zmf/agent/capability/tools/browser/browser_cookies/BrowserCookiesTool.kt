package com.zmf.agent.capability.tools.browser.browser_cookies

import com.zmf.agent.capability.tools.Tool
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.capability.tools.browser.support.data
import com.zmf.agent.capability.tools.browser.support.textOrNull
import com.zmf.agent.capability.tools.browser.support.toToolResult
import com.zmf.agent.capability.tools.browser.support.unavailable
import com.zmf.agent.capability.tools.browser.support.webTagSessionId
import com.zmf.agent.core.model.PermissionLevel
import org.json.JSONObject

/** Cookie 与登录数据：查看、写入、删除与清空。 */
class BrowserCookiesTool : Tool {

    override val name = "browser_cookies"

    override val description =
        "查看或编辑内置浏览器当前 Web 作用域的 Cookie（子智能体与所属主会话共用，标签仍各自独立）。" +
            "action=list 列出站点、Cookie 条数与登录 Cookie 名称数；给 site 则列出该站 Cookie（含值）与登录 Cookie（能取得值时含值，否则只列名称）。" +
            "add 给站点写入一条（site、name、value 必填）；" +
            "remove 删除（site 必填；给 name 时删除同名 Cookie，并对同名的登录 Cookie 发送过期指令；不给则清除该站全部 Cookie 与已识别的登录项）；" +
            "clear 清除全部 Cookie（需 confirm=true）。" +
            "登录 Cookie 按页面脚本不可读识别（HttpOnly）；只在能取得值时返回 value。按名称发送过期指令不保证清除全部非根路径项，清除全部 Cookie 作为兜底。" +
            "删除前如非用户明确要求，先向用户确认。" +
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
        val tagSessionId = ctx.webTagSessionId()
        val result = when (action) {
            "list" -> web.cookieList(tagSessionId, args.textOrNull("site"))
            "add" -> {
                val site = args.textOrNull("site")
                    ?: return ToolResult.Error("[E_INVALID_ARGUMENT] add 需要 site：给出站点名后重试")
                val name = args.textOrNull("name")
                    ?: return ToolResult.Error("[E_INVALID_ARGUMENT] add 需要 name：给出 Cookie 名后重试")
                val value = args.textOrNull("value")
                    ?: return ToolResult.Error("[E_INVALID_ARGUMENT] add 需要 value：给出 Cookie 值后重试")
                web.cookieAdd(tagSessionId, site, name, value)
            }
            "remove" -> {
                val site = args.textOrNull("site")
                    ?: return ToolResult.Error("[E_INVALID_ARGUMENT] remove 需要 site：给出站点名后重试")
                web.cookieRemove(tagSessionId, site, args.textOrNull("name"))
            }
            else -> web.cookieClear(tagSessionId, args.optBoolean("confirm", false))
        }
        return result.toToolResult()
    }
}
