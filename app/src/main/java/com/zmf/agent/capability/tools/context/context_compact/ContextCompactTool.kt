package com.zmf.agent.capability.tools.context.context_compact

import com.zmf.agent.capability.context.bands.ContextGateRegistry
import com.zmf.agent.capability.subagent.SubAgentContextRuntimeRegistry
import com.zmf.agent.capability.tools.Tool
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.core.log.FileLog
import com.zmf.agent.core.model.PermissionLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 助手自主压缩：压一次上下文，并把助手写的胶囊落成交接件。
 *
 * 与闸门强制压缩的分工：闸门在强制线自己压、不等助手；本工具是「助手觉得自己该整理了」时主动压，
 * 粒度由助手给（[MODE_*]），胶囊正文由**助手自己写**——工具不代写，也不接受空胶囊。
 *
 * 为什么不代写：胶囊的价值在于「下一个回合能照着继续干」，这需要当前这轮的目标与下一步；
   * 由 App 用摘要正文凑一份，只会得到一份形态近似胶囊、实际缺少下一步的内容。
 *
 * 权限：只读档可用。它不碰工作区文件，写入的是 App 私有的 `appdata/context/`（胶囊与流水），
 * 与「改用户文件」不是一类动作。
 */
class ContextCompactTool : Tool {

    override val name = "context_compact"

    override val description =
        "压缩本会话的上下文，并写一份胶囊作为交接件。主会话调用时胶囊必填：写清目标、已完成、下一步（1–4000 字）；" +
            "工具不会替你写，缺胶囊直接拒绝。主会话默认压到当前步之前；keepTurns 在压缩成功后保留最近 N 轮用户与助手文本块，默认 0。" +
            "压缩后较早的对话只以检查点形式继续存在，原文仍可用 context_recall 检索。子智能体调用时压自身普通上下文，不需要胶囊；只读档可用。"

    override val parametersJson = """
        {
          "type": "object",
          "properties": {
            "capsule": {
              "type": "string",
              "description": "胶囊正文，主会话调用时必填，1–4000 字。写清：目标是什么、已完成什么、下一步做什么、有哪些硬约束与关键路径；子智能体调用不写胶囊"
            },
            "mode": {
              "type": "string",
              "enum": ["auto", "aggressive", "minimal", "full"],
              "description": "压缩粒度：auto（默认，按保留策略）、aggressive（压得更多，保留更少）、minimal（压得更少，保留更多）、full（压到保留下限 5%，保留最少）"
            },
            "reason": {"type": "string", "description": "为什么现在压，一句话；只写进日志与事件，不影响压缩"},
            "keepTurns": {
              "type": "integer",
              "minimum": 0,
              "description": "压缩成功后保留最近 N 轮用户与助手文本块，默认 0；强制线压缩不注入原文窗口"
            }
          },
            "required": []
        }
    """.trimIndent()

    override val minPermission = PermissionLevel.READ_ONLY

    /** 不改用户文件、不改会话正文：压缩只影响请求视图，胶囊落在 App 私有目录。 */
    override val mutates = false

    /** 调研阶段同样允许整理上下文：它本来就不产生工作区副作用。 */
    override fun planModeAllowed(args: JSONObject): Boolean = true

    override suspend fun invoke(args: JSONObject, ctx: ToolContext): ToolResult =
        withContext<ToolResult>(Dispatchers.IO) {
            val invalid = validationError(args, requireCapsule = !ctx.isSubAgent)
            if (invalid != null) return@withContext ToolResult.Error(invalid)
            val mode = args.optString("mode", MODE_AUTO).trim().lowercase()
            val capsule = args.optString("capsule", "").trim()
            val keepTurns = args.optInt("keepTurns", 0).coerceAtLeast(0)

            val gate = if (ctx.isSubAgent) {
                SubAgentContextRuntimeRegistry.find(ctx.agentId)
                    ?: return@withContext ToolResult.Error(
                        "[E_CONTEXT_UNAVAILABLE] 子智能体上下文运行时尚未绑定，无法压缩；" +
                            "此项不能通过调整参数解决，请继续当前任务，把情况写进最终回复。"
                    )
            } else {
                ContextGateRegistry.current
                    ?: return@withContext ToolResult.Error(
                        "[E_CONTEXT_UNAVAILABLE] 上下文服务未就绪：当前进程没有可用的压缩闸门，" +
                            "本次不压缩；请继续当前工作并把进度写进回复，不要反复调用本工具。"
                    )
            }

            // 原因只进日志：它解释「为什么现在压」，排查时按它就能对上那一轮在做什么
            args.optString("reason", "").trim().takeIf { it.isNotEmpty() }?.let {
                FileLog.log("context", "助手压缩原因：" + it.take(200), sessionId = ctx.sessionId)
            }

            val outcome = gate.compactByAssistant(ctx.sessionId, mode, capsule, keepTurns)
            if (!outcome.ok) {
                return@withContext ToolResult.Error("[" + outcome.code + "] " + outcome.message)
            }
            val receipt = if (ctx.isSubAgent) {
                "已压缩子智能体自身的上下文。较早的原文不再逐轮发送，需要细节时用 context_recall 检索；" +
                    "继续当前任务即可，不要复述历史。"
            } else {
                "已压缩本会话上下文，胶囊已写入。较早的原文不再逐轮发送，" +
                    "需要细节时用 context_recall 检索；接下来按胶囊里的「下一步」继续，不要复述历史。"
            }
            ToolResult.Ok(receipt)
        }

    companion object {
        const val MODE_AUTO = "auto"
        const val MODE_AGGRESSIVE = "aggressive"
        const val MODE_MINIMAL = "minimal"
        const val MODE_FULL = "full"

        val MODES = setOf(MODE_AUTO, MODE_AGGRESSIVE, MODE_MINIMAL, MODE_FULL)

        /** 与 [com.zmf.agent.capability.context.capsule.CapsuleWriter.MAX_BODY_CHARS] 同口径。 */
        const val MAX_CAPSULE_CHARS = 4000

        /**
         * 参数校验：返回错误正文，null 表示通过。
         *
         * 抽成纯函数是为了能脱离 Android 单测——这几条拒绝条件（缺胶囊、超长、未知档位）
         * 正是「工具替模型编胶囊」与「截断丢下一步」的防线，不能只靠人工点一遍。
         */
        fun validationError(args: JSONObject, requireCapsule: Boolean = true): String? {
            val mode = args.optString("mode", MODE_AUTO).trim().lowercase()
            if (mode !in MODES) {
                return "[E_INVALID_ARGUMENT] mode 只能是 auto、aggressive、minimal、full 之一，收到「" +
                    args.optString("mode", "") + "」。"
            }
            // 胶囊缺失、空白、超长一律拒绝：截断会丢「下一步」，代写会丢「这一步的意图」
            val capsule = args.optString("capsule", "").trim()
            if (requireCapsule && capsule.isEmpty()) {
                return "[E_INVALID_ARGUMENT] 缺少 capsule：必须自己写清目标、已完成与下一步（1–4000 字），" +
                    "工具不代写。"
            }
            if (requireCapsule && capsule.length > MAX_CAPSULE_CHARS) {
                return "[E_INVALID_ARGUMENT] capsule 超过 " + MAX_CAPSULE_CHARS + " 字（当前 " + capsule.length +
                    " 字）：请精简后重试。压缩请求不会因此被发出。"
            }
            if (args.has("keepTurns")) {
                val raw = args.opt("keepTurns")
                if (raw !is Number || raw.toInt() < 0) {
                    return "[E_INVALID_ARGUMENT] keepTurns 必须是非负整数，收到「" + raw + "」。"
                }
            }
            return null
        }
    }
}
