package com.zmf.agent.capability.tools.context.context_recall

import com.zmf.agent.capability.context.recall.ContextRecall
import com.zmf.agent.capability.context.recall.ContextSessionGate
import com.zmf.agent.capability.context.recall.RecallFilter
import com.zmf.agent.capability.context.recall.RecallMode
import com.zmf.agent.capability.context.recall.RecallOutcome
import com.zmf.agent.capability.context.recall.RecallRequest
import com.zmf.agent.capability.subagent.SubAgentRegistry
import com.zmf.agent.capability.tools.Tool
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.core.model.PermissionLevel
import com.zmf.agent.core.store.SessionIndex
import com.zmf.agent.core.store.isSubagentSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * 检索本会话（或同工作区会话）的上下文事件流水。
 *
 * 只读工具：不改会话、不改流水、不触发压缩。流水只记录「压缩、清空、退兜底」这类动作，
 * 日常对话不进流水，因此查不到某句话是正常结果，不是工具故障。
 */
class ContextRecallTool : Tool {

    override val name = "context_recall"

    override val description =
        "检索上下文事件流水：按关键词或结构化条件查「何时压缩、压了哪一段、是否退兜底、清空过几次」。" +
            "只读，不触发压缩也不修改会话；子智能体调用时检索子智能体自身上下文流水；会话已删除时返回 E_SESSION_NOT_FOUND。" +
            "流水不含普通对话正文，查具体说过什么请用 session_search。只读档可用。"

    override val parametersJson = """
        {
          "type": "object",
          "properties": {
            "query": {"type": "string", "description": "检索词，最多 200 字；mode=keyword 时按空白分词、全部命中才算匹配；为空时必须给 filter"},
            "mode": {
              "type": "string",
              "enum": ["auto", "literal", "regex", "keyword"],
              "description": "检索方式：auto（默认，字面优先、未命中再按双字组／整词）、literal（整串字面）、regex（正则，最长 200 字，禁嵌套量词）、keyword（只按分词）"
            },
            "filter": {
              "type": "object",
              "description": "结构化过滤，逐项取交集；与 query 至少给一项，否则返回 E_EMPTY_QUERY",
              "properties": {
                "kind": {"type": "string", "enum": ["compress", "clear", "fallback", "offload"], "description": "事件类型"},
                "role": {"type": "string", "description": "定位锚点消息的角色：user、assistant、tool"},
                "tool": {"type": "string", "description": "锚点消息为工具结果时的工具名"},
                "ok": {"type": "boolean", "description": "只取成功或只取失败的事件"},
                "since": {"type": "integer", "description": "起始时刻（毫秒时间戳，含）"},
                "until": {"type": "integer", "description": "结束时刻（毫秒时间戳，含）"},
                "turn": {"type": "integer", "description": "轮次过滤；本版流水不记录轮次号，传入会返回 E_INVALID_ARGUMENT"}
              }
            },
            "session_id": {"type": "string", "description": "目标会话，默认当前会话；只允许本会话或同一工作区的会话"},
            "limit": {"type": "integer", "description": "返回条数，1–50，默认 8"},
            "order": {"type": "string", "enum": ["desc", "asc"], "description": "同分时的事件顺序，默认 desc（新事件在前）"},
            "around": {"type": "integer", "description": "给定事件号 seq，改取它前后各 3 条；此时 query 与 order 不参与"}
          },
          "required": ["query"]
        }
    """.trimIndent()

    override val minPermission = PermissionLevel.READ_ONLY

    override val mutates = false

    /**
     * 只读工具本不受计划模式的两道闸约束（见 `ToolRegistry.execute` 的 `sandboxed` 判定），
     * 这里显式声明为放行，表达「调研阶段允许查历史」的意图，避免将来把只读检索误拦。
     */
    override fun planModeAllowed(args: JSONObject): Boolean = true

    override suspend fun invoke(args: JSONObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.IO) {
            val mode = RecallMode.of(args.optString("mode", "auto"))
                ?: return@withContext ToolResult.Error(
                    "[E_INVALID_ARGUMENT] mode 只能是 auto、literal、regex、keyword 之一。"
                )
            val limit = if (args.has("limit")) args.optInt("limit", ContextRecall.DEFAULT_LIMIT) else ContextRecall.DEFAULT_LIMIT
            val around = if (args.has("around")) args.optLong("around", -1L) else null
            val descending = when (args.optString("order", "desc").trim().lowercase()) {
                "", "desc" -> true
                "asc" -> false
                else -> return@withContext ToolResult.Error(
                    "[E_INVALID_ARGUMENT] order 只能是 desc 或 asc。"
                )
            }
            val filterObject = args.optJSONObject("filter")
            val childSessionId = if (ctx.isSubAgent) {
                SubAgentRegistry.find(ctx.agentId)?.childSessionId
                    ?: return@withContext ToolResult.Error(
                        "[E_CONTEXT_UNAVAILABLE] 子智能体会话尚未绑定，无法检索自身上下文流水。"
                    )
            } else {
                ""
            }
            val currentId = if (ctx.isSubAgent) childSessionId else ctx.sessionId
            val request = RecallRequest(
                query = args.optString("query", "").trim(),
                mode = mode,
                filter = filterOf(filterObject),
                sessionId = if (ctx.isSubAgent) {
                    childSessionId
                } else {
                    args.optString("session_id", "").trim().takeIf { it.isNotEmpty() }
                },
                limit = limit,
                orderDescending = descending,
                around = around
            )

            val gate = try {
                SessionIndexGate(
                    SessionIndex.summaries(ctx.context).filter { entry ->
                        if (ctx.isSubAgent) entry.session.id == childSessionId
                        else !entry.session.isSubagentSession()
                    }
                )
            } catch (e: Exception) {
                return@withContext ToolResult.Error(
                    "[E_CONTEXT_UNAVAILABLE] 无法读取会话索引：" + (e.message ?: e.javaClass.simpleName) +
                        "；请先打开会话列表让其重建索引后重试。"
                )
            }

            when (val outcome = ContextRecall.recall(ctx.context, currentId, request, gate)) {
                is RecallOutcome.Failure -> ToolResult.Error("[" + outcome.code + "] " + outcome.message)
                is RecallOutcome.Hits -> ToolResult.Ok(render(outcome, request))
            }
        }

    /** 读过滤对象；缺字段一律为 null（不写默认值，避免把「没给」当成「给了 false」）。 */
    private fun filterOf(obj: JSONObject?): RecallFilter {
        if (obj == null) return RecallFilter()
        fun text(key: String): String? =
            obj.optString(key, "").trim().takeIf { it.isNotEmpty() }
        fun number(key: String): Long? = if (obj.has(key)) obj.optLong(key, 0L) else null
        fun integer(key: String): Int? = if (obj.has(key)) obj.optInt(key, 0) else null
        return RecallFilter(
            kind = text("kind"),
            role = text("role"),
            tool = text("tool"),
            ok = if (obj.has("ok")) obj.optBoolean("ok", true) else null,
            since = number("since"),
            until = number("until"),
            turn = integer("turn")
        )
    }

    /** 回执：结构固定，`next` 只在被截断时出现。 */
    private fun render(outcome: RecallOutcome.Hits, request: RecallRequest): String {
        val root = JSONObject()
        root.put("session_id", outcome.sessionId)
        root.put("total", outcome.total)
        val array = JSONArray()
        for (hit in outcome.hits) {
            val event = hit.event
            val obj = JSONObject()
                .put("seq", event.seq)
                .put("at", event.at)
                .put("kind", event.kind)
            if (event.role.isNotEmpty()) obj.put("role", event.role)
            if (event.tool.isNotEmpty()) obj.put("tool", event.tool)
            obj.put("ok", event.ok)
                .put("from", event.from)
                .put("to", event.to)
                .put("chars", event.chars)
                .put("preview", event.preview)
            if (event.ref >= 0) obj.put("ref", event.ref)
            obj.put("score", (hit.score * 100.0).roundToInt() / 100.0)
            array.put(obj)
        }
        root.put("hits", array)
        val last = outcome.hits.lastOrNull()
        if (outcome.truncated && last != null) {
            root.put(
                "next",
                JSONObject()
                    .put("seq", last.event.seq)
                    .put("order", if (request.orderDescending) "desc" else "asc")
            )
        }
        val note = outcome.note ?: if (outcome.total == 0) {
            "没有匹配的上下文事件。流水只记录压缩、清空与退兜底；会话尚未发生这三类动作时为空属正常。"
        } else {
            null
        }
        if (note != null) root.put("note", note)
        return root.toString()
    }

    /**
     * 用会话索引实现可达性判定。
     *
     * 索引条目只含会话记录（无正文），因此这一步不会解压任何会话文件；
     * 索引缺失或过期时 `summaries` 自行重建，重建失败抛异常，由调用方报 `E_CONTEXT_UNAVAILABLE`。
     */
    private class SessionIndexGate(private val entries: List<SessionIndex.Entry>) : ContextSessionGate {
        override fun exists(sessionId: String): Boolean = entries.any { it.session.id == sessionId }

        override fun workspaceOf(sessionId: String): String? =
            entries.firstOrNull { it.session.id == sessionId }?.session?.workspaceId
    }
}
