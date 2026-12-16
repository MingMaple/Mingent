package com.zmf.agent.capability.tools.browser.browser_downloads

import com.zmf.agent.capability.tools.Tool
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.capability.port.DomResult
import com.zmf.agent.capability.tools.browser.support.data
import com.zmf.agent.capability.tools.browser.support.toToolResult
import com.zmf.agent.capability.tools.browser.support.unavailable
import com.zmf.agent.capability.tools.browser.support.webTagSessionId
import com.zmf.agent.core.model.PermissionLevel
import org.json.JSONObject

/** 下载清单：查看、暂停/继续/重试/取消/删除记录/删除文件/清空与待处理页面下载请求。 */
class BrowserDownloadsTool : Tool {

    override val name = "browser_downloads"

    override val description =
        "查看或操作内置浏览器当前 Web 作用域（子智能体与所属主会话共用）的下载。action=list 列出下载记录、状态与待助手处理的页面下载请求 pending_downloads；" +
            "pending 单独返回当前 Web 作用域的待处理页面下载请求（读取后保留；助手取地址后改用 download_file 写入工作区）；" +
            "对 id 指定的记录可执行 pause（暂停）、resume（继续）、retry（重试）、cancel（取消并删记录）、" +
            "remove_record（只删记录）、delete_file（删除已下载的文件，需 confirm=true；记录保留）；" +
            "clear 清空全部记录（需 confirm=true，已下载文件保留）。旧版系统下载记录不支持暂停，删除文件请提示用户去系统「文件」处理。" +
            "只读档可用。"

    override val parametersJson = """
        {
          "type": "object",
          "properties": {
            "action": {"type": "string", "enum": ["list", "pending", "pause", "resume", "retry", "cancel", "remove_record", "delete_file", "clear"], "description": "动作，必填"},
            "id": {"type": "integer", "description": "下载记录 id（list 返回）；除 list、pending 与 clear 外必填"},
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
        val web = data() ?: return unavailable()
        web.bind(ctx.context)
        return runDownloadAction(
            args = args,
            sessionId = ctx.webTagSessionId(),
            onList = { sid, limit -> web.downloadList(sid, limit) },
            onPending = { sid -> web.downloadPending(sid) },
            onClear = { sid, confirm -> web.downloadClear(sid, confirm) },
            onAction = { sid, id, action, confirm -> web.downloadAction(sid, id, action, confirm) }
        ).toToolResult()
    }
}

private val DOWNLOAD_ACTIONS = setOf(
    "list", "pending", "pause", "resume", "retry", "cancel", "remove_record", "delete_file", "clear"
)

/**
 * 下载工具的参数校验与端口分派；与 Android Context 解耦，供单测直接覆盖动作映射。
 */
internal suspend fun runDownloadAction(
    args: JSONObject,
    sessionId: String,
    onList: suspend (String, Int) -> DomResult,
    onPending: suspend (String) -> DomResult,
    onClear: suspend (String, Boolean) -> DomResult,
    onAction: suspend (String, Long, String, Boolean) -> DomResult
): DomResult {
    val action = args.optString("action", "").trim().lowercase()
    if (action !in DOWNLOAD_ACTIONS) {
        return invalid(
            "action 只接受 list、pending、pause、resume、retry、cancel、remove_record、delete_file 或 clear：按清单补齐后重试"
        )
    }
    return when (action) {
        "list" -> onList(sessionId, args.optInt("limit", 20).coerceIn(1, 50))
        "pending" -> onPending(sessionId)
        "clear" -> onClear(sessionId, args.optBoolean("confirm", false))
        else -> {
            if (!args.has("id")) {
                return invalid(action + " 需要 id：用 action=list 取下载记录 id 后重试")
            }
            onAction(sessionId, args.optLong("id", 0L), action, args.optBoolean("confirm", false))
        }
    }
}

private fun invalid(message: String): DomResult =
    DomResult.Failure("E_INVALID_ARGUMENT", message)
