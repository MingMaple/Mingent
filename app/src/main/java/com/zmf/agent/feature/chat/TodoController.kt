package com.zmf.agent.feature.chat

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.zmf.agent.core.log.FileLog
import com.zmf.agent.core.store.Todo
import com.zmf.agent.core.store.TodoStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 当前会话的待办清单：读取，以及新一轮提问前清空旧清单。
 *
 * 从 [ChatViewModel] 拆出，状态字段名与原成员逐字一致，方法体原样保留；
 * 会话 id 与协程域由构造参数注入。
 */
class TodoController(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val currentSessionId: () -> String
) {

    /** 当前会话的待办清单（模型通过 todo_write 写入、由 TodoStore 落盘）；切换会话与每轮结束后均重新读取。 */
    var todos by mutableStateOf<List<Todo>>(emptyList())
        private set

    /**
     * 重新读取当前会话的待办清单：在 IO 中读取、主线程赋值。
     *
     * 清单由模型通过 todo_write 写入，App 侧只读不计算，因此切换会话与每轮结束后各同步一次。
     * 读取期间若会话已切换，则丢弃本次结果，避免将上一会话的清单显示到当前会话。
     */
    fun reloadTodos() {
        val id = currentSessionId()
        if (id.isEmpty()) {
            todos = emptyList()
            return
        }
        scope.launch {
            val loaded = withContext(Dispatchers.IO) { TodoStore.load(appContext, id) }
            if (currentSessionId() == id) todos = loaded
        }
    }

    /** 切换会话或回滚时清空界面上的清单（写盘由会话控制器负责）。 */
    fun clearTodos() {
        todos = emptyList()
    }

    /**
     * 用户点清单条右侧「×」：删除当前会话的清单，并同步落盘。
     *
     * 必须真删：只把界面上的条收起时，重启后 [reloadTodos] 又会从磁盘读回同一份清单。
     * 落盘在调用线程同步完成，理由与 [clearTodosBeforeNewRound] 相同——
     * 若放到 IO 线程异步删，模型紧接着的 todo_write 可能先写、删除后到，把新清单也一起抹掉。
     */
    fun dismissTodos() {
        val id = currentSessionId()
        if (id.isEmpty()) return
        TodoStore.save(appContext, id, emptyList())
        todos = emptyList()
        FileLog.log("todo", "用户删除清单（会话 " + id + "）")
    }

    /**
     * 新一轮用户提问前清空指定会话的清单，不再判断上一轮是否全部完成。
     *
     * 清单是本轮的执行计划：新一轮提问意味着上一轮已收尾，无论是否全部打勾都应当作废，
     * 否则未完成项会跨轮常驻，提示条持续把末条 pending 当作「当前项」。
     * 落盘必须在这一轮开跑之前同步做完：模型的 todo_write 紧接着就会写同一份文件，
     * 若放入 IO 线程异步清除，可能反向覆盖刚写入的新清单。
     *
     * [sessionId] 是**发起回合的那条会话**：并行时在 B 发一句话不得清掉 A 的清单，
     * 界面上的清单只在被清的正是当前显示会话时才同步。
     */
    fun clearTodosBeforeNewRound(sessionId: String = currentSessionId()) {
        val id = sessionId
        if (id.isEmpty()) return
        // 以磁盘上的清单为准：reloadTodos 为异步操作，刚结束的一轮可能尚未读取完成。
        // 本来就是空的就不再写盘，避免每轮都产生一次无意义的落盘。
        val stored = TodoStore.load(appContext, id)
        if (stored.isEmpty()) return
        TodoStore.save(appContext, id, emptyList())
        if (id == currentSessionId()) todos = emptyList()
        FileLog.log("todo", "新一轮提问，清空上一轮清单（会话 " + id + "）")
    }
}
