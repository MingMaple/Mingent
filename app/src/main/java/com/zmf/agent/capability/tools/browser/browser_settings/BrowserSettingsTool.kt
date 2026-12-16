package com.zmf.agent.capability.tools.browser.browser_settings

import com.zmf.agent.capability.tools.Tool
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.capability.tools.browser.support.data
import com.zmf.agent.capability.tools.browser.support.parseKindsArg
import com.zmf.agent.capability.tools.browser.support.textOrNull
import com.zmf.agent.capability.tools.browser.support.toToolResult
import com.zmf.agent.capability.tools.browser.support.unavailable
import com.zmf.agent.capability.tools.browser.support.webTagSessionId
import com.zmf.agent.core.model.PermissionLevel
import org.json.JSONObject

/** 浏览器设置与数据清理：读取设置、修改设置、清除指定数据。 */
class BrowserSettingsTool : Tool {

    override val name = "browser_settings"

    override val description =
        "查看或修改内置浏览器的设置，或清除浏览器数据。action=get 读设置；" +
            "set 改一项（key 取 desktop_mode、search_engine、clear_on_exit，value 为对应值；desktop_mode 按 Web 作用域（子智能体与所属主会话共用），search_engine 与 clear_on_exit 全局）；" +
            "clear_data 清除数据（kinds 取 cookies、storage、history、downloads、bookmarks、all，需 confirm=true）。" +
            "清除数据不可恢复，非用户明确要求时先向用户确认。只读档可用。"

    override val parametersJson = """
        {
          "type": "object",
          "properties": {
            "action": {"type": "string", "enum": ["get", "set", "clear_data"], "description": "动作，必填"},
            "key": {"type": "string", "description": "set 时必填：desktop_mode、search_engine 或 clear_on_exit"},
            "value": {"type": "string", "description": "set 时必填：设置值（布尔写 true/false；search_engine 写引擎 id）"},
            "kinds": {"type": "string", "description": "clear_data 时的清除项，逗号分隔（如 cookies,history）；缺省为 all"},
            "confirm": {"type": "boolean", "description": "clear_data 时必须为 true"},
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
        if (action !in setOf("get", "set", "clear_data")) {
            return ToolResult.Error("[E_INVALID_ARGUMENT] action 只接受 get、set 或 clear_data：按清单补齐后重试")
        }
        val web = data() ?: return unavailable()
        web.bind(ctx.context)
        val tagSessionId = ctx.webTagSessionId()
        val result = when (action) {
            "get" -> web.settingsGet(tagSessionId)
            "set" -> {
                val key = args.textOrNull("key")
                    ?: return ToolResult.Error("[E_INVALID_ARGUMENT] set 需要 key：给出 desktop_mode、search_engine 或 clear_on_exit")
                if (!args.has("value")) {
                    return ToolResult.Error("[E_INVALID_ARGUMENT] set 需要 value：给出对应的设置值")
                }
                web.settingsSet(tagSessionId, key, args.optString("value", ""))
            }
            else -> {
                val kinds = parseKindsArg(args.textOrNull("kinds"))
                web.clearData(tagSessionId, kinds, args.optBoolean("confirm", false))
            }
        }
        return result.toToolResult()
    }
}
