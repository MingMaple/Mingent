package com.zmf.agent.capability.tools.session.support

import android.content.Context
import com.zmf.agent.capability.context.ContextEventStore
import com.zmf.agent.capability.context.recall.ContextRecallIndex
import com.zmf.agent.capability.subagent.SubAgentRegistry
import com.zmf.agent.core.log.FileLog
import com.zmf.agent.core.prefs.UiStateStore
import com.zmf.agent.core.store.ContextArchiveStore
import com.zmf.agent.core.store.DraftStore
import com.zmf.agent.core.store.GoalStore
import com.zmf.agent.core.store.PlanStore
import com.zmf.agent.core.store.QueueStore
import com.zmf.agent.core.store.SessionStore
import com.zmf.agent.core.store.SubAgentContentLoader
import com.zmf.agent.core.store.TodoStore
import org.json.JSONArray

/**
 * 一条会话在磁盘上的全部记录，一处清光。
 *
 * 为什么单独抽出来：会话可能在三个地方消失——归档页删除、工具 `session_manage` 的 delete 动作、
 * 删工作区时被一并丢弃的空白会话。三条路径此前各写一遍清理，漏项各不相同
 * （待办清单三处都没清，空白会话的正文文件与人机界面格局键两处都没清），
 * 而漏掉的记录会一直随备份迁移。清单一处维护，路径只剩「谁调用」的差别。
 *
 * 不管的部分：正文的内存副本（由 `SessionMessageStore` 管）、界面切换、存储单元回收。
 * 这三样依赖调用方手里的运行时状态，留在线程内做。
 */
internal object SessionRecords {

    /**
     * 清除 [sessionId] 名下的落盘记录。
     *
     * 顺序按「先摘注册、后删文件」：先删正文会让界面在读到半截状态时找不到会话，
     * 先清旁路 JSON 则无副作用。
     */
    fun purge(context: Context, sessionId: String) {
        if (sessionId.isBlank()) return
        PlanStore.clearPlans(context, sessionId)
        GoalStore.clear(context, sessionId)
        TodoStore.clear(context, sessionId)
        // 主会话删除时隐藏子会话随父级联清理，不单独留在磁盘或恢复列表
        val children = runCatching { SessionStore.loadSubagentSessions(context, sessionId) }
            .getOrDefault(emptyList())
        for (child in children) {
            purge(context, child.id)
            SubAgentContentLoader.releaseIf(child.id, "删除父会话")
        }
        ContextEventStore.clear(context, sessionId)
        UiStateStore.forget(context, sessionId)
        DraftStore.remove(context, listOf(sessionId))
        SubAgentRegistry.clearSession(sessionId)
        dropQueuedEntries(context, sessionId)
        // 上下文产物与检索索引同批作废（论文 §4.2 的第 ⑩⑪ 项）：只删其一，
        // 会出现「会话已删、流水仍可检索」或「文件已删、内存索引仍能命中」两种残留。
        ContextArchiveStore.clear(context, sessionId)
        ContextRecallIndex.forget(sessionId)
        // 正文最后删：前面任何一步失败都只留下可再清的旁路数据，不会丢掉正文
        SessionStore.removeSession(context, sessionId)
    }

    /**
     * 从 `queues.json` 里摘掉该会话的待发条目（X10/P33）。
     *
     * 界面侧的内存队列由 ChatViewModel 接线在删除时一并丢弃；没有界面在手时
     * 直接对落盘文件做同键删除——core 层的 QueueStore 只认 JSON（core 不依赖 feature 的
     * QueuedMessage 类型），因此这里按 JSON 结构处理。
     */
    fun dropQueuedEntries(context: Context, sessionId: String) {
        runCatching {
            val root = QueueStore.load(context) ?: return
            val sessions = root.optJSONArray("sessions") ?: return
            var kept = 0
            val next = JSONArray()
            for (i in 0 until sessions.length()) {
                val obj = sessions.optJSONObject(i) ?: continue
                if (obj.optString("sessionId", "") == sessionId) continue
                next.put(obj)
                kept++
            }
            if (kept == sessions.length()) return // 没有该会话的条目，不必重写
            root.put("sessions", next)
            QueueStore.save(context, root)
            FileLog.log("queue", "会话删除，queues.json 摘除待发条目（" + sessionId + "）")
        }
    }
}
