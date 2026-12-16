package com.zmf.agent.capability.tools.web.download_file

import com.zmf.agent.capability.port.DomResult
import com.zmf.agent.capability.port.DownloadControl
import com.zmf.agent.capability.port.ToolEnv
import com.zmf.agent.capability.tools.HighRiskGate
import com.zmf.agent.capability.tools.PathAccess
import com.zmf.agent.capability.tools.Tool
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.core.fs.PathGate
import com.zmf.agent.core.model.PermissionLevel
import com.zmf.agent.core.store.workspaceIoForRoot
import org.json.JSONObject
import java.io.File

/**
 * 下载文件：把 http/https 地址的文件下载到设备，多连接分段下载，可暂停、继续与取消。
 *
 * 指定 output_path 时写到工作区内的目标文件（原文件同名会被覆盖）；省略时落到公共「下载」目录。
 * 工作区为系统授权目录（SAF）时不能指定 output_path，给出提示改用缺省目录。
 * 长任务最多等待 [MAX_WAIT_SECONDS] 秒，超时返回任务 id，可用 status 继续查询。
 */
class DownloadFileTool : Tool {

    override val name = "download_file"

    override val description =
        "从网址下载文件到设备，支持多连接分段下载、暂停、继续与取消。" +
            "action=start 开始（url 必填）；status 按 id 查询进度；pause 暂停；resume 继续或重试；cancel 取消并删除记录。" +
            "可指定 output_path（工作区相对或绝对路径，已存在会被覆盖）；省略时落到公共「下载」目录，当前档不能写公共目录时须指定工作区内路径。" +
            "系统授权目录（SAF）工作区不能指定 output_path。" +
            "connections 取 1–8（默认 4）；wait_seconds 取 0–600（默认 60，0 表示只入队不等待）；工作区档及以上可用。"

    override val parametersJson = """
        {
          "type": "object",
          "properties": {
            "action": {"type": "string", "enum": ["start", "status", "pause", "resume", "cancel"], "description": "动作，省略时按 start 处理"},
            "url": {"type": "string", "description": "下载地址，start 时必填，必须以 http:// 或 https:// 开头"},
            "output_path": {"type": "string", "description": "目标文件路径，相对工作区或绝对路径；省略时落到公共「下载」目录；SAF 工作区不能指定"},
            "id": {"type": "integer", "description": "下载任务 id（start 返回）；status、pause、resume、cancel 时必填"},
            "connections": {"type": "integer", "description": "连接数，1–8，默认 4"},
            "wait_seconds": {"type": "integer", "description": "等待完成的最长秒数，0–600，默认 60；0 表示只入队不等待"},
            "description": {"type": "string", "description": "这一步在做什么，5–10 个词"}
          }
        }
    """.trimIndent()

    override val minPermission = PermissionLevel.WORKSPACE

    override val mutates = true

    override val sandboxSensitive = true

    override suspend fun invoke(args: JSONObject, ctx: ToolContext): ToolResult {
        val action = args.optString("action", "").trim().lowercase().ifEmpty { "start" }
        if (action !in ALLOWED_ACTIONS) {
            return ToolResult.Error("[E_INVALID_ARGUMENT] action 只接受 start、status、pause、resume 或 cancel")
        }
        val control = ToolEnv.services().downloadControl
            ?: return ToolResult.Error("[E_SERVICE_UNAVAILABLE] 下载服务未装配：该错误不能通过调整参数解决，请重启应用后再试")
        control.bind(ctx.context)

        return when (action) {
            "start" -> start(args, ctx, control)
            else -> {
                if (!args.has("id")) {
                    return ToolResult.Error("[E_INVALID_ARGUMENT] " + action + " 需要 id：请先调用 action=start 取得任务 id")
                }
                val id = args.optLong("id", 0L)
                if (id <= 0L) return ToolResult.Error("[E_INVALID_ARGUMENT] id 必须是正整数：请使用 start 返回的任务 id")
                val result = when (action) {
                    "status" -> control.status(ctx.sessionId, id)
                    "pause" -> control.pause(ctx.sessionId, id)
                    "resume" -> control.resume(ctx.sessionId, id)
                    else -> control.cancel(ctx.sessionId, id)
                }
                result.toToolResult()
            }
        }
    }

    private suspend fun start(args: JSONObject, ctx: ToolContext, control: DownloadControl): ToolResult {
        val url = args.optString("url", "").trim()
        if (url.isEmpty()) return ToolResult.Error("[E_INVALID_ARGUMENT] start 需要 url：请给出以 http:// 或 https:// 开头的下载地址")
        val connections = args.optInt("connections", DEFAULT_CONNECTIONS)
        if (connections !in 1..MAX_CONNECTIONS) {
            return ToolResult.Error("[E_INVALID_ARGUMENT] connections 只接受 1–8，收到的是：" + connections)
        }
        val waitSeconds = args.optInt("wait_seconds", DEFAULT_WAIT_SECONDS)
        if (waitSeconds !in 0..MAX_WAIT_SECONDS) {
            return ToolResult.Error("[E_INVALID_ARGUMENT] wait_seconds 只接受 0–600，收到的是：" + waitSeconds)
        }

        val rawPath = args.optString("output_path", "").trim()
        if (rawPath.isEmpty() && !PathAccess.canWritePublicDownload(ctx)) {
            return ToolResult.Error(
                "[E_PATH_OUTSIDE] 当前权限档不能写入公共「下载」目录：请在 output_path 指定工作区内路径后重试"
            )
        }
        var targetFile: File? = null
        if (rawPath.isNotEmpty()) {
            val io = workspaceIoForRoot(ctx.context, ctx.workspaceRoot)
            io.problem?.let { return ToolResult.Error("[E_WORKSPACE_UNAVAILABLE] " + it) }
            if (io.isSaf) {
                return ToolResult.Error(
                    "[E_NOT_SUPPORTED] 当前工作区是系统授权目录（SAF），不能指定 output_path；" +
                        "请省略 output_path 让文件落到公共「下载」目录，或在应用内工作区中重试"
                )
            }
            val file = runCatching { PathGate.resolve(ctx.workspaceRoot, rawPath) }
                .getOrElse {
                    return ToolResult.Error("[E_INVALID] output_path 不合法：" + rawPath + "；请检查路径后重试")
                }
            if (rawPath.endsWith("/") || rawPath.endsWith("\\") || file.isDirectory) {
                return ToolResult.Error("[E_PATH_NOT_FILE] output_path 指向目录：请给出文件路径")
            }
            if (!PathGate.isInsideWorkspaceOrTemp(ctx.workspaceRoot, file)) {
                HighRiskGate.protectedWriteReason(file)?.let { reason ->
                    return ToolResult.Error("[E_INVALID] " + reason + "；请改用工作区内其他路径。")
                }
            }
            if (!PathAccess.canWrite(ctx, file)) {
                return ToolResult.Error(
                    "[E_PATH_OUTSIDE] 当前权限档不能写入该路径：" + rawPath + "；工作区外写入需要「完全」权限"
                )
            }
            targetFile = file
        }
        return control.start(ctx.sessionId, url, targetFile, null, connections, waitSeconds).toToolResult()
    }

    private fun DomResult.toToolResult(): ToolResult = when (this) {
        is DomResult.Ok -> ToolResult.Ok(payload)
        is DomResult.Failure -> ToolResult.Error("[" + code + "] " + message)
    }

    private companion object {
        const val DEFAULT_CONNECTIONS = 4
        const val MAX_CONNECTIONS = 8
        const val DEFAULT_WAIT_SECONDS = 60
        const val MAX_WAIT_SECONDS = 600
        val ALLOWED_ACTIONS = setOf("start", "status", "pause", "resume", "cancel")
    }
}
