package com.zmf.agent.capability.tools.agent.subagent_archive

import com.zmf.agent.capability.subagent.SubAgentRegistry
import com.zmf.agent.capability.tools.Tool
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.core.model.PermissionLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * subagent_archive：清除或恢复子智能体。
 *
 * 清除等同于归档，只释放活跃名额，不删除正文、统计与上下文；运行中的成员不可归档。
 * 子智能体不能调用本工具；跨会话由归属校验拒绝。
 */
class SubAgentArchiveTool : Tool {

    override val name = "subagent_archive"

    override val description =
        "清除或恢复子智能体：archived 为 true 时清除，等同于归档；为 false 时恢复。" +
            "清除不删除对话记录与统计，历史记录始终保留；清除后腾出活跃名额供新子智能体使用。" +
            "只能由主会话调用；运行中的成员不可归档；只读档可用。"

    override val parametersJson = """
        {
          "type": "object",
          "properties": {
            "agent_id": {"type": "string", "description": "目标子智能体的 id，取自 list_agents，必填"},
            "archived": {"type": "boolean", "description": "为 true 时清除（归档），为 false 时恢复；必填"}
          },
          "required": ["agent_id", "archived"]
        }
    """.trimIndent()

    override val minPermission = PermissionLevel.READ_ONLY

    override val mutates = true

    override val sandboxSensitive = false

    override suspend fun invoke(args: JSONObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.IO) {
            if (ctx.isSubAgent) {
                return@withContext ToolResult.Error(
                    "[E_UNAUTHORIZED] 子智能体不能调用 subagent_archive：该工具只允许主会话管理本会话的成员。"
                )
            }
            validationError(args)?.let { return@withContext ToolResult.Error(it) }
            val agentId = text(args, "agent_id")
            val archived = args.optBoolean("archived", false)
            SubAgentRegistry.ensureLoaded(ctx.context)
            val entry = SubAgentRegistry.find(agentId)
                ?: return@withContext ToolResult.Error(
                    "[E_TARGET_NOT_FOUND] 没有这个子智能体：" + agentId + "；先用 list_agents 核对。"
                )
            if (entry.sessionId != ctx.sessionId) {
                return@withContext ToolResult.Error(
                    "[E_OWNER] 该子智能体不属于当前会话：" + agentId + "；只允许管理本会话的成员。"
                )
            }
            if (archived && entry.state == SubAgentRegistry.RUNNING) {
                return@withContext ToolResult.Error(
                    "[E_INVALID] 运行中的子智能体不可归档：" + agentId + "；等它结束后再归档。"
                )
            }
            val outcome = SubAgentRegistry.archive(agentId, archived, ctx.sessionId)
            if (outcome.ok) ToolResult.Ok(outcome.message) else ToolResult.Error(outcome.message)
        }

    private fun text(args: JSONObject, key: String): String {
        if (!args.has(key) || args.isNull(key)) return ""
        val value = args.optString(key, "").trim()
        return if (value == "null") "" else value
    }

    companion object {
        /** 参数校验：与 Android 无关，供工具入口与单测复用。 */
        fun validationError(args: JSONObject): String? {
            val agentId = if (!args.has("agent_id") || args.isNull("agent_id")) "" else args.optString("agent_id", "").trim()
            if (agentId.isEmpty() || agentId == "null") {
                return "[E_INVALID] agent_id 不得为空：先用 list_agents 取得子智能体 id 后重试。"
            }
            if (!args.has("archived") || args.isNull("archived") || args.opt("archived") !is Boolean) {
                return "[E_INVALID] archived 必须是布尔值且必填：true 清除，false 恢复。"
            }
            return null
        }
    }
}
