package com.zmf.agent.capability.tools.browser.browser_downloads

import com.zmf.agent.capability.tools.Tool
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.capability.tools.browser.support.data
import com.zmf.agent.capability.tools.browser.support.toToolResult
import com.zmf.agent.capability.tools.browser.support.unavailable
import com.zmf.agent.core.model.PermissionLevel
import org.json.JSONObject

/** 下载清单：查看与暂停/继续/重试/取消/删除记录/删除文件/清空。 */
class BrowserDownloadsTool : Tool {

    override val name = "browser_downloads"

    override val description =
        "查看或操作内置浏览器的下载。action=list 列出下载记录与状态；" +
            "对 id 指定的记录可执行 pause（暂停）、resume（继续）、retry（重试）、cancel（取消并删记录）、" +
            "remove_record（只删记录）、delete_file（删除已下载的文件，需 confirm=true；记录保留）；" +
            "clear 清空全部记录（需 confirm=true，已下载文件保留）。旧版系统下载记录不支持暂停，删除文件请提示用户去系统「文件」处理。" +
            "只读档可用。"

    override val parametersJson = """
        {
          "type": "object",
          "properties": {
            "action": {"type": "string", "enum": ["list", "pause", "resume", "retry", "cancel", "remove_record", "delete_file", "clear"], "description": "动作，必填"},
            "id": {"type": "integer", "description": "下载记录 id（list 返回）；除 list 与 clear 外必填"},
            "limit": {"type": "integer", "description": "list 返回条数上限，1–50，默认 20"},
            "confirm": {"type": "boolean", "description": "delete_file 与 clear 时必须为 true"},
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
        if (action !in setOf("list", "pause", "resume", "retry", "cancel", "remove_record", "delete_file", "clear")) {
            return ToolResult.Error(
                "[E_INVALID_ARGUMENT] action 只接受 list、pause、resume、retry、cancel、remove_record、delete_file 或 clear：按清单补齐后重试"
            )
        }
        val web = data() ?: return unavailable()
        web.bind(ctx.context)
        val result = when (action) {
            "list" -> web.downloadList(args.optInt("limit", 20).coerceIn(1, 50))
            "clear" -> web.downloadClear(args.optBoolean("confirm", false))
            else -> {
                if (!args.has("id")) {
                    return ToolResult.Error("[E_INVALID_ARGUMENT] " + action + " 需要 id：用 action=list 取下载记录 id 后重试")
                }
                web.downloadAction(args.optLong("id", 0L), action, args.optBoolean("confirm", false))
            }
        }
        return result.toToolResult()
    }
}
