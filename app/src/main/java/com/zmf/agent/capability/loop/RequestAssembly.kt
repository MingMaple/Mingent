package com.zmf.agent.capability.loop

import com.zmf.agent.capability.prompt.AgentInstructions
import com.zmf.agent.capability.prompt.PromptBuilder
import com.zmf.agent.core.model.ChatMessage

/**
 * 请求消息序列的拼装：把「稳定层、工作区指令、压缩检查点、正文视图、尾部追加」按固定位序
 * 拼成一次请求的 `messages`。
 *
 * 为什么单列一个纯函数：[AgentLoop] 里这段拼装原本与读文件、写日志、挂载快照混在一起，
 * 无法对「相邻两轮历史段逐字节相同」这条缓存不变量做断言——`PromptStabilityTest` 只覆盖
 * `PromptBuilder` 的两个纯函数，验证不到真正发出去的序列。抽出之后，同一份历史配两份不同的
 * 尾部快照，可以逐字节比较「快照之前」的部分。
 *
 * 位序（改动前先看清，顺序即缓存前缀）：
 *
 * 1. `system`（稳定层，[PromptBuilder.buildStable] 的结果）；
 * 2. 工作区指令块（`AGENTS.md` 系列，以 `<system-reminder>` 包裹的 **user** 消息）；
 * 3. 压缩检查点（有摘要时的一条合成 **user** 消息，[PromptBuilder.checkpointText]）；
 * 4. 正文视图 `viewMessages`（已做过工具配对清洗与压力折叠）；
 * 5. 逐条展开：某条 user 若带 `ttsNotice`，紧随其后插一条 **system**（朗读口径，只在切换时写入一次，
 *    此后由历史携带）；若带新格式 `runtimeSnapshot`，紧随其后插一条 **user**。
 *    位置由所属消息决定，不写回 [ChatMessage]，因此跨轮前缀不动；
 * 6. 尾部追加：三线提示与压缩后注入的上下文消息（只进本次请求）；
 * 7. 尾部追加：本次请求的运行时快照（不落盘）；
 * 8. 尾部追加：稳定层变化时的新 system，插在末尾快照**之前**，让请求仍以 user 收尾。
 *
 * 本文件只做拼装：参数外的 I/O（读指令文件、写日志、判定快照该挂载还是追加）留在调用方。
 * 一旦这里出现「按水位」「按轮次」变化的输入，历史段就不再逐字节复用——那些输入只能走
 * 第 6、7 步的尾部追加。
 */
object RequestAssembly {

    /** 工作区指令块的外壳；抬头里的路径是给模型看的相对名。 */
    fun instructionsBlock(instructions: AgentInstructions.Payload): String =
        "<system-reminder>Instructions from: " + instructions.displayPath +
            "\n\n" + instructions.text + "</system-reminder>"

    /**
     * 拼一次请求的完整消息序列。
     *
     * @param system 稳定层正文；null = 本通道不占位置 0（用户整份覆盖且为空时）
     * @param instructions 工作区指令文件的内容；null = 没有指令文件
     * @param checkpointSummary 摘要正文；null = 本次不带检查点（未压缩过、或摘要分界失效）
     * @param viewMessages 检查点之后的正文视图
     * @param appendedSnapshot 本次请求临时追加的运行时快照（不写回会话）
     * @param appendedSystem 稳定层变化后追加的 system（不写回会话）
     * @param contextNotice 三线提示（阶段 2）：只进本次请求的尾部，位置固定在快照之前，
     *   不写历史、不改稳定层。同档只出现一次，去重由闸门负责
     * @param injectedMessages 压缩后的胶囊、原文窗口等上下文消息（用户角色），只进本次请求尾部
     */
    fun buildRequestMessages(
        system: String?,
        instructions: AgentInstructions.Payload?,
        checkpointSummary: String?,
        viewMessages: List<ChatMessage>,
        appendedSnapshot: String?,
        appendedSystem: String?,
        contextNotice: String? = null,
        injectedMessages: List<String> = emptyList()
    ): List<ChatMessage> {
        val request = ArrayList<ChatMessage>(viewMessages.size + 1)
        if (system != null) request.add(ChatMessage(role = "system", content = system))
        if (instructions != null) {
            request.add(ChatMessage(role = "user", content = instructionsBlock(instructions)))
        }
        if (checkpointSummary != null) {
            request.add(ChatMessage(role = "user", content = PromptBuilder.checkpointText(checkpointSummary)))
        }
        request.addAll(viewMessages)

        // 展开属于消息的两类文本：朗读口径与运行时快照。快照只认新格式抬头，旧文本一律跳过
        // （旧会话的快照带权限档与计划模式，拼回请求等于把过期状态重新喂给模型）。
        val withState = ArrayList<ChatMessage>(request.size + 4)
        for (message in request) {
            withState.add(message)
            if (message.role == "user" && message.ttsNotice.isNotEmpty()) {
                withState.add(ChatMessage(role = "system", content = message.ttsNotice))
            }
            if (message.role == "user" &&
                message.runtimeSnapshot.startsWith(PromptBuilder.SNAPSHOT_MARKER)
            ) {
                withState.add(ChatMessage(role = "user", content = message.runtimeSnapshot))
            }
        }

        // 三线提示：尾部一次，位置固定在快照之前。它不写历史，下一步请求不会再出现，
        // 因此历史段仍逐字节复用，变的只是「注入那一步」的尾部短段。
        contextNotice?.let { withState.add(ChatMessage(role = "system", content = it)) }
        for (message in injectedMessages) {
            if (message.isNotBlank()) withState.add(ChatMessage(role = "user", content = message))
        }
        appendedSnapshot?.let { withState.add(ChatMessage(role = "user", content = it)) }
        if (appendedSystem != null) {
            // 末尾是快照时把 system 插在它之前，请求保持「最后一条是 user」的形状
            val trailingSnapshot = withState.lastOrNull()?.let {
                it.role == "user" && it.content.startsWith(PromptBuilder.SNAPSHOT_MARKER)
            } == true
            withState.add(
                if (trailingSnapshot) withState.size - 1 else withState.size,
                ChatMessage(role = "system", content = appendedSystem)
            )
        }
        return withState
    }

    /**
     * 摘要请求的前缀：与主请求从 system 到待压区间末尾**逐字节一致**。
     *
     * 复用 [buildRequestMessages] 的展开规则（朗读口径、运行时快照、检查点位置），
     * 避免摘要前缀与主请求在 `ttsNotice` 或快照处悄悄分叉，导致摘要请求拿不到主请求的热缓存。
     * 摘要指令由 [ContextSummarizer] 另行追加在最后，因此这里不追加尾部快照与追加 system。
     *
     * @param previousSummary 已有的检查点正文；空串按无检查点处理
     * @param rangeView 待压区间的消息（已清洗并折叠过长工具输出）
     */
    fun buildSummaryPrefix(
        system: String?,
        instructions: AgentInstructions.Payload?,
        previousSummary: String?,
        rangeView: List<ChatMessage>
    ): List<ChatMessage> = buildRequestMessages(
        system = system,
        instructions = instructions,
        checkpointSummary = previousSummary?.takeIf { it.isNotBlank() },
        viewMessages = rangeView,
        appendedSnapshot = null,
        appendedSystem = null
    )
}
