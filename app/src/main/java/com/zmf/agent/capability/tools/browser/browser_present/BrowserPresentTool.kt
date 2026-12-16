package com.zmf.agent.capability.tools.browser.browser_present

import com.zmf.agent.capability.tools.Tool
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.capability.tools.browser.support.control
import com.zmf.agent.capability.tools.browser.support.tabId
import com.zmf.agent.capability.tools.browser.support.toToolResult
import com.zmf.agent.capability.tools.browser.support.unavailable
import com.zmf.agent.capability.tools.browser.support.webTagSessionId
import com.zmf.agent.core.model.PermissionLevel
import org.json.JSONObject

/**
 * 静默与前台的双向切换：把一个标签挂回界面或转回静默。
 *
 * 静默转前台不重建页面、不重载：用户点进去看到的就是助手正在操作的那一页，
 * 滚动位置与登录态都在。前台转静默则让标签从界面消失，页面实例保留。
 */
class BrowserPresentTool : Tool {

    override val name = "browser_present"

    override val description =
        "切换浏览器标签的静默与前台状态。" +
            "foreground=true 把标签挂回界面让用户看到（静默转前台，页面不重建）；" +
            "foreground=false 转静默，标签从界面消失但页面与操作进度保留。" +
            "tab_id 缺省取该会话的活动标签。只读档可用。"

    override val parametersJson = """
        {
          "type": "object",
          "properties": {
            "tab_id": {"type": "string", "description": "目标标签 id，缺省取该会话的活动标签"},
            "foreground": {"type": "boolean", "description": "true 转前台（用户可见），false 转静默（用户不可见），默认 true"}
          },
          "required": []
        }
    """.trimIndent()

    override val minPermission = PermissionLevel.READ_ONLY

    override val mutates = true

    override val sandboxSensitive = false

    override suspend fun invoke(args: JSONObject, ctx: ToolContext): ToolResult {
        val web = control() ?: return unavailable()
        val foreground = if (args.has("foreground")) args.optBoolean("foreground", true) else true
        return web.present(ctx.webTagSessionId(), args.tabId(), foreground).toToolResult()
    }
}
