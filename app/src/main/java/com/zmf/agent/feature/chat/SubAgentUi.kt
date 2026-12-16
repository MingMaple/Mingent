package com.zmf.agent.feature.chat

import com.zmf.agent.capability.subagent.SubAgentRegistry
import com.zmf.agent.uikit.components.SubAgentRowState
import com.zmf.agent.uikit.components.SubAgentRowUi

/** 把运行态登记记录转成面板行；归档与时间字段原样带出，面板只读这份摘要。 */
internal fun SubAgentRegistry.Entry.toPanelRow(): SubAgentRowUi = SubAgentRowUi(
    id = id,
    title = description,
    state = when (state) {
        SubAgentRegistry.RUNNING -> SubAgentRowState.RUNNING
        SubAgentRegistry.DONE -> SubAgentRowState.DONE
        else -> SubAgentRowState.FAILED
    },
    startedAt = startedAt,
    finishedAt = finishedAt,
    archived = archived,
    updatedAt = updatedAt
)
