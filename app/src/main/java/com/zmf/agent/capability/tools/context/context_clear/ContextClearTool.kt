package com.zmf.agent.capability.tools.context.context_clear

import com.zmf.agent.capability.context.clear.ClearConsent
import com.zmf.agent.capability.context.clear.PendingClear
import com.zmf.agent.capability.tools.Tool
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.core.log.FileLog
import com.zmf.agent.core.model.PermissionLevel
import org.json.JSONObject

/**
 * 清空本会话的助手侧上下文（正文保留）。
 *
 * 与用户指令的分工：授权只由用户在输入框发 `/clear` 产生（[ClearConsent]），`/clear` 本身不清空；
 * 本工具是**唯一执行入口**——助手从系统提示段看到授权行后自己调用它。
 * 机制对齐 DSH `dsh-handover` 的 `ho_handover rotate`：工具侧 `checkConsent` → `consumedConsent`，
 * 未授权时拒绝并指向「在聊天框发送 /allow-reset」（我们对应 `/clear`）。
 *
 * 差异及理由：DSH 在工具里直接换容器，我们在工具里只**登记**，清空落在回合结束（[PendingClear]）——
 * 本 App 的请求视图按历史段拼装，回合中途清空会让已派发的工具调用与其结果不再配对。
 *
 * 权限：至少「工作区」档。它不改工作区文件，改变的是 App 私有的会话上下文，属破坏性动作，
 * 只读档一律拒绝；计划模式（只调研）同样不放行。
 */
class ContextClearTool : Tool {

    override val name = "context_clear"

    override val description =
        "清空本会话的助手侧上下文，正文一条不删，用户仍可翻阅历史。需要用户先在输入框发送 /clear 授权：" +
            "授权 5 分钟内有效、一次性、用后即失效，未授权调用会被拒绝；子智能体不接受清空授权。受理后清空在本回合结束执行，" +
            "交接件与一条 CLEAR 事件留给事后查证。至少需要工作区权限档。"

    override val parametersJson = """
        {
          "type": "object",
          "properties": {
            "reason": {
              "type": "string",
              "description": "为什么现在清空，一句话（1–200 字）。写进 CLEAR 事件与交接件抬头，供事后查证"
            }
          },
          "required": ["reason"]
        }
    """.trimIndent()

    override val minPermission = PermissionLevel.WORKSPACE

    /** 改的是 App 自己的会话状态（摘要、分界、检索产物），属于持久副作用。 */
    override val mutates = true

    /** 计划模式只做调研，不允许清空历史：清空不可撤销，且会抹掉本轮调研所依赖的背景。 */
    override fun planModeAllowed(args: JSONObject): Boolean = false

    override suspend fun invoke(args: JSONObject, ctx: ToolContext): ToolResult {
        validationError(args)?.let { return ToolResult.Error(it) }
        val reason = args.optString("reason", "").trim()
        // 子智能体不接收主会话的清空授权：拒绝，避免误清父会话或自身上下文
        if (ctx.isSubAgent) {
            return ToolResult.Error(
                "[E_UNAUTHORIZED] 现象：子智能体不能清空上下文。原因：清空只对本会话有效，" +
                    "子智能体不接收主会话的清空授权。处置：把「需要清空」这一结论回给父会话，" +
                    "由父会话自行处理。"
            )
        }
        authorize(ctx.sessionId)?.let { return ToolResult.Error(it) }
        val request = PendingClear.register(ctx.sessionId, reason)
        FileLog.log(
            "context",
            "已受理清空请求（助手执行）：" + ctx.sessionId + "，理由：" + reason +
                "，登记于 " + request.at,
            sessionId = ctx.sessionId
        )
        return ToolResult.Ok(
            "已受理，本回合结束后清空本会话的助手侧上下文（正文保留，可继续翻阅）。" +
                "不要重复调用本工具，也不要在本轮复述历史；照常把本回合的事情做完。"
        )
    }

    companion object {

        /** 理由长度上限：事件 note 与交接件抬头各占一行，再长就淹没了事件本身。 */
        const val MAX_REASON_CHARS = 200

        /**
         * 参数校验：返回拒绝正文，null 表示通过。
         *
         * 抽成纯函数是为了能脱离 Android 单测：缺理由与超长是两条硬拒绝——
         * 理由为空时事件与交接件都无法回答「为什么清」，超长则会把事件正文挤掉。
         */
        fun validationError(args: JSONObject): String? {
            val reason = args.optString("reason", "").trim()
            if (reason.isEmpty()) {
                return "[E_INVALID_ARGUMENT] 现象：缺少 reason。原因：理由要写进 CLEAR 事件与交接件抬头，" +
                    "缺了就答不出「为什么清」。处置：用一句话写清为什么现在清空（1–200 字）后重试。"
            }
            if (reason.length > MAX_REASON_CHARS) {
                return "[E_INVALID_ARGUMENT] 现象：reason 超过 " + MAX_REASON_CHARS + " 字（当前 " +
                    reason.length + " 字）。原因：过长会把事件正文挤掉。处置：精简到 " +
                    MAX_REASON_CHARS + " 字以内后重试。"
            }
            return null
        }

        /**
         * 授权校验并消费：通过返回 null，不通过返回拒绝正文。
         *
         * 校验与消费在同一处完成（[ClearConsent.consume] 原子取走），先判后取会让并发两次调用都通过。
         * 拒绝文案与 DSH `consent.mjs` 的 succeed 分支同形（现象 / 原因 / 处置）：
         * 模型需要知道这不是参数问题，也无从自行取得授权。
         *
         * @param now 当前时刻，测试用来伪造过期
         */
        fun authorize(sessionId: String, now: Long = System.currentTimeMillis()): String? {
            if (sessionId.isBlank()) {
                return "[E_UNAUTHORIZED] 现象：未提供会话 id。原因：清空授权按会话绑定，" +
                    "没有会话 id 无法判定。处置：确认所在会话后再调用。"
            }
            if (ClearConsent.consume(sessionId, now)) return null
            return "[E_UNAUTHORIZED] 现象：当前会话未获清空授权。原因：清空授权一次性有效（" +
                ClearConsent.TTL_MINUTES + " 分钟），只能由用户在输入框发送 /clear 产生，过期或从未授权时不可用。" +
                "处置：请用户发送 /clear 后重试；本工具无法自行授权，也不要改用其他工具绕过。"
        }
    }
}
