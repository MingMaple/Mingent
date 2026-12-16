package com.zmf.agent.uikit.common

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 抽屉会话树的重排：唤醒旧会话使 updatedAt 提前后，目标顺序必须真正写回在场列表；
 * 没有顺序变化时不打扰正在退场的条目。
 */
class AnimatedPresenceColumnTest {

    private data class Row(val id: String)

    private val keyOf: (Row) -> String = { it.id }

    @Test
    fun `reorders active rows to the target order`() {
        val shown = mutableListOf(Row("a"), Row("b"), Row("c"))
        val items = listOf(Row("c"), Row("a"), Row("b"))
        reorderPresenceItems(shown, items, keyOf)
        assertEquals(listOf("c", "a", "b"), shown.map { it.id })
    }

    @Test
    fun `moves exiting rows behind active rows when order changes`() {
        val shown = mutableListOf(Row("a"), Row("x"), Row("b"))
        val items = listOf(Row("b"), Row("a"))
        // active 顺序是 a、b，与目标 b、a 不同，因此会重排；x 留在激活项之后
        reorderPresenceItems(shown, items, keyOf)
        assertEquals(listOf("b", "a", "x"), shown.map { it.id })
    }

    @Test
    fun `does not move anything when order matches`() {
        val shown = mutableListOf(Row("a"), Row("x"), Row("b"))
        val items = listOf(Row("a"), Row("b"))
        reorderPresenceItems(shown, items, keyOf)
        assertEquals(listOf("a", "x", "b"), shown.map { it.id })
    }
}
