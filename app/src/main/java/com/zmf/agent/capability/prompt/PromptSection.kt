package com.zmf.agent.capability.prompt

/**
 * 系统提示词的一段。
 *
 * [order] 决定拼接顺序（小的在前）：system 是请求里最稳定的前缀，顺序固定才能命中 provider 的
 * prompt cache；新增的段应尽量置于末尾，避免插入已有段之前导致缓存整体失效。
 * [name] 只给日志和排查用（哪段太长、哪段这次没出），不会进提示词正文。
 */
data class PromptSection(val order: Int, val name: String, val text: String)

/**
 * 各段的固定次序（稳定在前、易变在后）。
 *
 * 取值预留间隔（10 / 100 / 1000），后续需要在两段之间插入新段时无需修改已有常量。
 *
 * **进 system 的（稳定层）**：契约是同一会话内一字不变，否则前缀缓存失效。
 * - 身份 → 环境 → 权限事实 → 边界 → 工具总则 → 沙箱与删除 → 沟通 → 记忆 → 计划确认 → Skill → 附加指令。
 * - 边界排在环境之后、工具总则之前：判定类要早于描述类（长上下文里中间位置最容易被忽略，
 *   硬约束必须靠前）。
 *
 * **只进尾部快照的（易变层）**：权限档、计划模式、工作区路径、当前时间、当前目标。
 * 若放入 system 段，任何时间变化都会导致整份缓存失效。
 */
object PromptOrders {
    // ---- 稳定层（进 system）----
    const val IDENTITY = -1000
    const val ENVIRONMENT = 0
    // 权限三档的能力事实：静态，进 system。当前生效哪一档由快照那一行决定
    const val PERMISSION_FACTS = 50
    const val BOUNDARIES = 100
    const val TOOL_RULES = 200
    // 沙箱与删除：讲清硬闸门的三档判据（紧贴工具总则，判定类要早于风格类）
    const val SANDBOX = 210
    const val COMMUNICATION = 300
    const val MEMORY = 400
    const val PLAN_RULES = 500
    const val SKILLS = 3100
    const val USER_EXTRA = 3200
}
