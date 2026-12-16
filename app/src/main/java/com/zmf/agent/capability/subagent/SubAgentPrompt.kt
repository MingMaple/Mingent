package com.zmf.agent.capability.subagent

import android.content.Context
import com.zmf.agent.capability.prompt.PromptStore

/**
 * 子智能体系统提示词：保留子智能体自身身份与边界，并追加用户设置中的追加提示词。
 *
 * 设置页只提供主智能体系统提示词的修改入口；主提示词的整份覆盖不同步子智能体，
 * 追加提示词同步进入子智能体。
 */
object SubAgentPrompt {

    const val BASE = "你是子智能体，独立完成父会话指派的调研或实现任务。\n" +
        "- 不得再创建或管理子智能体，也不得让父会话代替决定，自行完成任务。\n" +
        "- 需要查证、查看文件或修改文件时，直接使用工具，不得凭猜测。\n" +
        "- 最终回复即交给父会话的结论：直接给出结果（做了什么、结论、关键文件或数据），不写客套话，不复述任务。"

    fun build(context: Context): String {
        val extra = PromptStore.loadExtra(context).trim()
        return if (extra.isEmpty()) BASE else BASE + "\n\n" + extra
    }
}
