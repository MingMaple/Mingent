package com.zmf.agent.feature.chat

import com.zmf.agent.core.model.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 窗口总量：**追加也要算进全量条数**。
 *
 * 这条口径决定「取全量正文」拿到什么：`total` 只由 `put` 写入，而新建会话没有任何 `put`
 * （文件还不存在）、已打开的会话继续追加时 `total` 也不动。只看 `total` 会有两种后果——
 * 新会话永远是 0 条（清空报「没有可清空的正文」），老会话漏掉尾部几条（摘要覆盖数偏小）。
 */
class SessionMessageStoreTest {

    private fun msg(text: String) = ChatMessage(role = "user", content = text)

    private fun messages(count: Int): MutableList<ChatMessage> =
        MutableList(count) { msg("m$it") }

    /** 新建会话：窗口是就地建的空表，从未 `put`，追加四条后全量条数应为 4。 */
    @Test
    fun `new session counts appended messages without any put`() {
        val store = SessionMessageStore()
        val list = store.of("s1")
        list.addAll(messages(4))

        assertEquals(4, store.total("s1"))
    }

    /** 已载入的会话：`put` 写下 45 条（含未载入的更早部分），再追加 1 条后应为 46。 */
    @Test
    fun `appending after put grows the total by the appended count`() {
        val store = SessionMessageStore()
        store.put("s1", messages(5), startOrdinal = 40, total = 45)

        store.of("s1").add(msg("tail"))

        assertEquals(46, store.total("s1"))
    }

    /** 窗口未到末尾时不得缩水：`total` 100、窗口只有尾部 5 条，全量仍是 100。 */
    @Test
    fun `a short window never shrinks the recorded total`() {
        val store = SessionMessageStore()
        store.put("s1", messages(5), startOrdinal = 40, total = 100)

        assertEquals(100, store.total("s1"))
    }
}
