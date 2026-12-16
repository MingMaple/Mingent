package com.zmf.agent.feature.shell

import com.zmf.agent.core.store.ChatSession

/** 工作区展开后默认放出的已唤醒会话条数；「展开其余」每次也按这一档增加。 */
internal const val SESSION_PREVIEW = 5

/**
 * 一个工作区当前应显示的会话窗口。
 *
 * [baselineHiddenCount] 按默认水位计算，用于决定「展开其余」是否出现；用户展开后
 * [hiddenCount] 会下降，但按钮仍保留，直到隐藏会话全部显示并改为「收起」。
 */
internal data class SessionWindow(
    val visible: List<ChatSession>,
    val hiddenCount: Int,
    val baselineHiddenCount: Int
)

/**
 * 按 DSH 的水位口径挑选可见会话。
 *
 * 未唤醒会话始终显示且不占水位，其余会话只取前 [watermark] 条；冷启动回位目标只在
 * 已唤醒且被水位挡在外面时，替换当前窗口里最后一条已唤醒会话，不改变整体顺序。
 */
internal fun drawerSessionWindow(
    sessions: List<ChatSession>,
    watermark: Int,
    revealSessionId: String?
): SessionWindow {
    val baseline = watermarkRows(sessions, SESSION_PREVIEW)
    val limit = watermark.coerceIn(SESSION_PREVIEW, maxOf(sessions.size, SESSION_PREVIEW))
    val current = watermarkRows(sessions, limit)
    val visible = promoteReveal(current, sessions, revealSessionId)
    return SessionWindow(
        visible = visible,
        hiddenCount = sessions.size - visible.size,
        baselineHiddenCount = sessions.size - baseline.size
    )
}

private fun watermarkRows(sessions: List<ChatSession>, watermark: Int): List<ChatSession> {
    val visible = ArrayList<ChatSession>(sessions.size)
    var counted = 0
    for (session in sessions) {
        if (!session.awakened) {
            visible.add(session)
            continue
        }
        if (counted < watermark) {
            visible.add(session)
            counted += 1
        }
    }
    return visible
}

private fun promoteReveal(
    visible: List<ChatSession>,
    sessions: List<ChatSession>,
    revealSessionId: String?
): List<ChatSession> {
    if (revealSessionId == null) return visible
    val target = sessions.firstOrNull { it.id == revealSessionId && it.awakened } ?: return visible
    if (visible.any { it.id == target.id }) return visible
    val promoted = visible.toMutableList()
    val replaceAt = promoted.indexOfLast { it.awakened }
    if (replaceAt >= 0) promoted[replaceAt] = target else promoted.add(target)
    return promoted
}
