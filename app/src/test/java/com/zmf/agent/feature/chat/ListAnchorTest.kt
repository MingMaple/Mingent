package com.zmf.agent.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 滚动锚定：往前插入一页后，原来可见的那一条必须仍在原位。
 *
 * 这是「功能对了但手感崩了」最容易出问题的一处：插入 k 条，第一可见项的下标就要 +k，
 * 少加或多加一位，用户看到的就是视线被甩走。
 */
class ListAnchorTest {

    @Test
    fun `visible item keeps its place after prepending a page`() {
        // 用户正看着第 3 条，点了「加载更早」，前面插入 50 条
        assertEquals(53, anchorIndexAfterPrepend(3, 50))
    }

    @Test
    fun `no insertion means no shift`() {
        assertEquals(7, anchorIndexAfterPrepend(7, 0))
    }

    @Test
    fun `prepending to an empty window starts at the inserted count`() {
        assertEquals(50, anchorIndexAfterPrepend(0, 50))
    }

    @Test
    fun `saved anchor is read back unchanged`() {
        SessionScrollMemory.save("s1", 42, 17)
        val back = SessionScrollMemory.peek("s1")
        assertEquals(42, back!!.ordinal)
        assertEquals(17, back.offset)
        SessionScrollMemory.forget("s1")
    }

    @Test
    fun `target older than the window is clamped to the first item`() {
        // 窗口从第 950 条起；记录的序号 900 已经不在窗口里
        val target = restoreItemIndex(900, 950, listOf(0, 3, 7))
        assertEquals(0, target.index)
        assertTrue(target.clamped)
    }

    @Test
    fun `no record means falling back to the bottom`() {
        // 没有登记时 peek 返回 null，界面据此走「落到底部」分支
        assertNull(SessionScrollMemory.peek("never-opened"))
    }

    @Test
    fun `target inside the window maps to the containing item`() {
        // 窗口 950 起，项首条 0/3/7；序号 956 落在第 3 项（首条 7 → 957）
        val target = restoreItemIndex(956, 950, listOf(0, 3, 7))
        assertEquals(1, target.index)
        assertEquals(false, target.clamped)
    }
}
