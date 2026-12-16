package com.zmf.agent.capability.tools.agent.list_agents

import com.zmf.agent.capability.subagent.SubAgentRegistry
import com.zmf.agent.capability.tools.Tool
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.core.model.PermissionLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * list_agents：列出当前会话启动过的子智能体与统计摘要。
 *
 * 只读 [SubAgentRegistry] 的摘要，不触发执行，也不读取隐藏子会话正文。
 * 默认包含已归档成员；`detail=true` 返回 token、缓存、费用、请求数、步数、工具调用与耗时摘要。
 */
class ListAgentsTool : Tool {

    override val name = "list_agents"

    override val description =
        "列出当前会话启动过的子智能体，含 id、标题、状态与归档标记。" +
            "只做查看，不触发执行；需要续聊时用 send_message 并带上子智能体 id；统计明细用 detail=true。" +
            "单次最多 50 条，只读档可用；摘要持久化，重启后仍可查看；本工具不返回消息正文。"

    override val parametersJson = """
        {
          "type": "object",
          "properties": {
            "agent_id": {"type": "string", "description": "只查看指定子智能体；省略时列出当前会话全部成员"},
            "detail": {"type": "boolean", "description": "为 true 时返回统计摘要，默认 false"},
            "include_archived": {"type": "boolean", "description": "是否包含已归档成员，默认 true"}
          },
          "required": []
        }
    """.trimIndent()

    override val minPermission = PermissionLevel.READ_ONLY

    override val mutates = false

    override suspend fun invoke(args: JSONObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.IO) {
            SubAgentRegistry.ensureLoaded(ctx.context)
            val agentId = args.optString("agent_id", "").trim()
            val detail = args.optBoolean("detail", false)
            val includeArchived = args.optBoolean("include_archived", true)
            val matched = SubAgentRegistry.snapshot().filter {
                it.sessionId == ctx.sessionId &&
                    (includeArchived || !it.archived) &&
                    (agentId.isEmpty() || it.id == agentId)
            }.sortedByDescending { it.startedAt }.take(MAX_LIMIT)
            if (matched.isEmpty()) {
                if (agentId.isNotEmpty()) {
                    return@withContext ToolResult.Error(
                        "[E_TARGET_NOT_FOUND] 当前会话没有这个子智能体：" + agentId + "；可用 list_agents 查看成员清单。"
                    )
                }
                return@withContext ToolResult.Ok("(no subagents)")
            }

            if (detail) return@withContext ToolResult.Ok(detailJson(matched))
            val text = matched.joinToString("\n") { entry ->
                entry.id + " [" + (if (entry.state == SubAgentRegistry.RUNNING) "running" else "inactive") +
                    (if (entry.archived) " · archived" else "") + "] — " +
                    oneLine(entry.description).ifBlank { "subagent" }
            }
            ToolResult.Ok(text)
        }

    /** 详情只含摘要字段；正文与工具记录不进入本工具回执。 */
    private fun detailJson(entries: List<SubAgentRegistry.Entry>): String {
        val array = JSONArray()
        for (entry in entries) {
            val s = entry.stats
            array.put(
                JSONObject()
                    .put("agent_id", entry.id)
                    .put("title", oneLine(entry.description))
                    .put("state", entry.state)
                    .put("archived", entry.archived)
                    .put("multi_turn", entry.multiTurn)
                    .put("model", entry.model)
                    .put("started_at", entry.startedAt)
                    .put("finished_at", entry.finishedAt)
                    .put("requests", s.requests)
                    .put("prompt_tokens", s.promptTokens)
                    .put("completion_tokens", s.completionTokens)
                    .put("cache_hit_tokens", s.cacheHitTokens)
                    .put("cache_miss_tokens", s.cacheMissTokens)
                    .put("cache_write_tokens", s.cacheWriteTokens)
                    .put("priced_requests", s.pricedRequests)
                    .put("unpriced_requests", s.unpricedRequests)
                    .put("cost_cny", s.costCny)
                    .put("tool_calls", s.toolCalls)
                    .put("steps", s.steps)
                    .put("model_ms", s.modelMillis)
                    .put("tool_ms", s.toolMillis)
                    .put("active_ms", s.modelMillis + s.toolMillis)
                    .put("wall_ms", s.wallMs)
                    .put("turns", s.turns)
            )
        }
        return JSONObject().put("count", entries.size).put("agents", array).toString()
    }

    private companion object {
        const val MAX_LIMIT = 50
    }
}

/** 把多行文本压成一行：工具结果中每条记录只占一行。 */
private fun oneLine(text: String): String = text.replace(Regex("\\s+"), " ").trim()
