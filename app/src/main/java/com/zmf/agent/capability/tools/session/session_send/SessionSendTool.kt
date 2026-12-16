package com.zmf.agent.capability.tools.session.session_send

import com.zmf.agent.capability.port.DeliveryResult
import com.zmf.agent.capability.runtime.PeerCollab
import com.zmf.agent.capability.runtime.SessionDispatchBridge
import com.zmf.agent.capability.tools.Tool
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.core.model.ORIGIN_PEER
import com.zmf.agent.core.model.PermissionLevel
import com.zmf.agent.core.store.ChatSession
import com.zmf.agent.core.store.SessionStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * 会话投递：向其他会话下发一条任务，只返回受理结果与节点。
 *
 * 子智能体续聊使用 `send_message`，本工具只处理会话目标；校验口径沿用原 `send_message` 的会话分支。
 * 协同组内的成员不得向统筹者或其他成员发送正文，组内结果由统筹者通过 `peer` 按节点取回。
 */
class SessionSendTool : Tool {

    override val name = "session_send"

    override val description =
        "向指定会话投递一条消息，返回受理结果与节点（node），不返回对方正文。" +
            "只接受会话 id 或标题的精确匹配；不向当前会话自身投递，不广播；组内成员不得向统筹者或组内成员发送正文。" +
            "同一目标 5 秒内限投 1 次、最多 2 跳；只读档可用。"

    override val parametersJson = """
        {
          "type": "object",
          "properties": {
            "session_id": {"type": "string", "description": "目标会话，取会话 id 或标题的精确匹配，必填"},
            "message": {"type": "string", "description": "要投递给会话的任务正文，必填且必须自包含"}
          },
          "required": ["session_id", "message"]
        }
    """.trimIndent()

    override val minPermission = PermissionLevel.READ_ONLY

    override suspend fun invoke(args: JSONObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.IO) {
            validationError(args)?.let { return@withContext ToolResult.Error(it) }
            val targetSession = text(args, "session_id")
            val message = text(args, "message")
            deliverToSession(targetSession, message, ctx)
        }

    /** 校验后投递，只回报受理结果与节点，不等待也不携带对方正文。 */
    private fun deliverToSession(targetRaw: String, message: String, ctx: ToolContext): ToolResult {
        PeerCollab.cleanupLegacy(ctx.context)
        val all = SessionStore.load(ctx.context)
        val target = resolve(all, targetRaw)
            ?: return ToolResult.Error("[E_TARGET_NOT_FOUND] 没有匹配的会话 id 或标题：" + targetRaw + "；请先用 session_list 核对")
        val source = ctx.sessionId.trim()
        if (source.isNotEmpty() && target.id == source) {
            return ToolResult.Error("[E_SELF] 不得向当前会话自身投递：" + target.id + "；改用其他目标会话")
        }
        if (target.archived) {
            return ToolResult.Error(
                "[E_TARGET_ARCHIVED] 目标会话已归档：" + target.id + "；先用 session_manage 的 restore 动作恢复后重试"
            )
        }
        PeerCollab.groupPrivateReason(source, target.id)?.let { return ToolResult.Error(it) }

        val hop = nextHop(all, source)
        if (hop > MAX_HOP) {
            return ToolResult.Error("[E_HOP_LIMIT] 会话投递最多 " + MAX_HOP + " 跳，本次为第 " + hop + " 跳：不再转发")
        }
        val now = System.currentTimeMillis()
        recent.entries.removeAll { now - it.value >= RATE_LIMIT_MS }
        val last = recent[target.id]
        if (last != null && now - last < RATE_LIMIT_MS) {
            return ToolResult.Error("[E_RATE_LIMITED] 同一目标 5 秒内不得重复投递：" + target.id + "；等待 5 秒后重试")
        }

        return when (val result = SessionDispatchBridge.deliver(
            sessionId = target.id,
            text = message,
            from = source.ifEmpty { UNKNOWN_SOURCE },
            hop = hop
        )) {
            is DeliveryResult.Accepted -> {
                recent[target.id] = System.currentTimeMillis()
                if (source.isNotEmpty()) PeerCollab.noteDelivered(source, target.id, result.at)
                ToolResult.Ok(
                    JSONObject()
                        .put("session_id", target.id)
                        .put("accepted", true)
                        .put(
                            "node",
                            JSONObject()
                                .put("session_id", target.id)
                                .put("at", result.at)
                        )
                        .toString()
                )
            }

            is DeliveryResult.Busy ->
                ToolResult.Error("[E_BUSY] 目标会话正在执行其他回合：" + target.id + "；等其当前回合结束后重试")

            is DeliveryResult.Failed -> ToolResult.Error(failureText(result.reason))
        }
    }

    private fun resolve(all: List<ChatSession>, raw: String): ChatSession? =
        all.firstOrNull { it.id == raw }
            ?: all.filter { it.title.isNotBlank() && it.title == raw }.maxByOrNull { it.updatedAt }

    /**
     * 本次投递的跳数。
     *
     * 仅当当前会话最近一条 user 消息是 peer 投递时才递增：用户手动发起的后续回合重新从首跳计。
     */
    private fun nextHop(all: List<ChatSession>, sessionId: String): Int {
        if (sessionId.isEmpty()) return 1
        val session = all.firstOrNull { it.id == sessionId } ?: return 1
        val lastUser = session.messages.lastOrNull { it.role == "user" } ?: return 1
        if (lastUser.origin != ORIGIN_PEER) return 1
        val inbound = HOP_PATTERN.find(lastUser.content)?.groupValues?.getOrNull(1)?.toIntOrNull()
        return (inbound ?: 0) + 1
    }

    private fun failureText(reason: String): String =
        if (reason == "E_NO_DISPATCH") {
            "[E_NO_DISPATCH] 会话投递端口尚未装配：该错误不能通过调整参数解决，请重启应用后重试"
        } else {
            reason
        }

    private fun text(args: JSONObject, key: String): String {
        if (!args.has(key) || args.isNull(key)) return ""
        val value = args.optString(key, "").trim()
        return if (value == "null") "" else value
    }

    companion object {
        private const val MAX_HOP = 2
        private const val RATE_LIMIT_MS = 5_000L
        private const val UNKNOWN_SOURCE = "unknown"

        private val HOP_PATTERN = Regex("hop=(\\d+)")

        /** 各目标最近一次成功受理的时刻：用于拒绝 5 秒内的重复投递。 */
        private val recent = ConcurrentHashMap<String, Long>()

        /** 参数校验：与 Android 无关，供工具入口与单测复用。 */
        fun validationError(args: JSONObject): String? {
            val target = if (!args.has("session_id") || args.isNull("session_id")) "" else args.optString("session_id", "").trim()
            if (target.isEmpty() || target == "null") {
                return "[E_INVALID] session_id 不得为空：写明目标会话后重试"
            }
            val message = if (!args.has("message") || args.isNull("message")) "" else args.optString("message", "").trim()
            if (message.isEmpty() || message == "null") {
                return "[E_INVALID] message 不得为空：写明要发送的内容后重试"
            }
            return null
        }
    }
}
