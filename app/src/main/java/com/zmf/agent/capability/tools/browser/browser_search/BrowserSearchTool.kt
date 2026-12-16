package com.zmf.agent.capability.tools.browser.browser_search

import com.zmf.agent.capability.tools.Tool
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.capability.tools.PathAccess
import com.zmf.agent.capability.tools.browser.support.data
import com.zmf.agent.capability.tools.browser.support.textOrNull
import com.zmf.agent.capability.tools.browser.support.toToolResult
import com.zmf.agent.capability.tools.browser.support.unavailable
import com.zmf.agent.capability.tools.browser.support.webTagSessionId
import com.zmf.agent.core.model.PermissionLevel
import org.json.JSONObject

/**
 * 在浏览页里搜索或打开输入：按「像不像网址」分流，用当前或指定搜索引擎。
 *
 * 与 browser_open 的差别：browser_open 只收 http/https 地址；本工具收搜索词并做引擎解析。
 */
class BrowserSearchTool : Tool {

    override val name = "browser_search"

    override val description =
        "在浏览页里搜索关键词或打开输入：像网址的输入直接打开，其余按当前或指定搜索引擎搜索。" +
            "engine 可选，取 browser_settings 列出的引擎 id；new_tab 默认 true；" +
            "incognito 为 true 时结果标签按无痕打开，缺省为 false；" +
            "foreground=false 时结果标签转静默（用户看不到），需要用户看到时传 true。" +
            "只查资料不操作页面时优先用 web_search；只读档可用。"

    override val parametersJson = """
        {
          "type": "object",
          "properties": {
            "query": {"type": "string", "description": "搜索词或网址，必填"},
            "engine": {"type": "string", "description": "搜索引擎 id（如 baidu、bing）；缺省用当前引擎"},
            "new_tab": {"type": "boolean", "description": "为 true 时新建标签，默认 true"},
            "foreground": {"type": "boolean", "description": "true 时标签对用户可见（默认），false 转静默占用"},
            "incognito": {"type": "boolean", "description": "为 true 时按无痕打开标签，默认 false"},
            "description": {"type": "string", "description": "这一步在做什么，5–10 个词"}
          },
          "required": ["query"]
        }
    """.trimIndent()

    override val minPermission = PermissionLevel.READ_ONLY

    override val mutates = true

    override val sandboxSensitive = false

    override suspend fun invoke(args: JSONObject, ctx: ToolContext): ToolResult {
        val query = args.textOrNull("query")
            ?: return ToolResult.Error("[E_INVALID_ARGUMENT] 缺少参数 query：给出搜索词或网址后重试")
        val web = data() ?: return unavailable()
        web.bind(ctx.context)
        return web.search(
            sessionId = ctx.webTagSessionId(),
            query = query,
            engineId = args.textOrNull("engine"),
            newTab = args.optBoolean("new_tab", true),
            foreground = args.optBoolean("foreground", true),
            incognito = args.optBoolean("incognito", false),
            allowPublicDownload = PathAccess.canWritePublicDownload(ctx)
        ).toToolResult()
    }
}
