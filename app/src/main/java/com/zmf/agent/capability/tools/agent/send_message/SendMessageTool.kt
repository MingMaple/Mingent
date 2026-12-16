package com.zmf.agent.capability.tools.agent.send_message

import com.zmf.agent.capability.subagent.SubAgentDeps
import com.zmf.agent.capability.subagent.SubAgentRegistry
import com.zmf.agent.capability.subagent.SubAgentRunner
import com.zmf.agent.capability.tools.Tool
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.core.model.PermissionLevel
import org.json.JSONObject

/**
 * send_message：向已有子智能体追加一条消息并取回新结论。
 *
 * 新建子智能体用 `subagent`，继承父会话上下文传 `subagent` 的 `inherit`；会话投递用 `session_send`。
 * 已归档的子智能体不能续聊，需先用 `subagent_archive` 恢复。
 */
class SendMessageTool : Tool {

    override val name = "send_message"

    override val description =
        "向已有子智能体追加一条消息并取回新结论。" +
            "新建子智能体用 subagent，继承上下文用 subagent 的 inherit，组内取回结果用 peer；已归档的子智能体先恢复后再续聊。" +
            "agent_id 必填；只读档可用。"

    override val parametersJson = """
        {
          "type": "object",
          "properties": {
            "agent_id": {
              "type": "string",
              "description": "目标子智能体的 id，取自 subagent 结果中 agent_id= 那一行或 list_agents，必填"
            },
            "message": {
              "type": "string",
              "description": "要追加给子智能体的要求，必填且必须自包含"
            }
          },
          "required": ["agent_id", "message"]
        }
    """.trimIndent()

    override val minPermission = PermissionLevel.READ_ONLY

    override suspend fun invoke(args: JSONObject, ctx: ToolContext): ToolResult {
        val agentId = text(args, "agent_id")
        if (agentId.isEmpty()) {
            return ToolResult.Error("[E_INVALID] agent_id 不得为空：从 list_agents 取得子智能体 id 后重试")
        }
        val message = text(args, "message")
        if (message.isEmpty()) {
            return ToolResult.Error("[E_INVALID] message 不得为空：写明要发送的内容后重试")
        }
        val provider = SubAgentDeps.provider?.invoke()
        val registry = SubAgentDeps.registry?.invoke()
        if (provider == null || registry == null) {
            return ToolResult.Error(
                "[E_SERVICE_UNAVAILABLE] 子智能体服务未初始化：该错误不能通过调整参数解决，请重启应用后重试"
            )
        }
        // 归档拒绝由数据层统一判断；这里不重复实现归属与状态校验。
        SubAgentRegistry.ensureLoaded(ctx.context)
        if (SubAgentRegistry.find(agentId)?.archived == true) {
            return ToolResult.Error(
                "[E_TARGET_ARCHIVED] 该子智能体已归档：" + agentId + "；先用 subagent_archive 传 archived=false 恢复后再续聊"
            )
        }

        val outcome = SubAgentRunner.resume(
            context = ctx.context,
            id = agentId,
            text = message,
            provider = provider,
            tools = registry,
            permission = ctx.permission,
            workspaceRoot = ctx.workspaceRoot,
            sessionId = ctx.sessionId
        )
        return if (outcome.ok) ToolResult.Ok(outcome.answer) else ToolResult.Error(outcome.answer)
    }

    private fun text(args: JSONObject, key: String): String {
        if (!args.has(key) || args.isNull(key)) return ""
        val value = args.optString(key, "").trim()
        return if (value == "null") "" else value
    }
}
