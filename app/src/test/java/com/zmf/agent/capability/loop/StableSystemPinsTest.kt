package com.zmf.agent.capability.loop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 稳定层变化后的追加语义：新文本不写回历史，所以只要仍不同于位置 0，
 * 之后每条请求都必须继续在末尾重发，不能只在变化当轮出现一次。
 */
class StableSystemPinsTest {

    @Test
    fun `changed stable layer is appended on every following request`() {
        val session = "stable-pin-repeat"
        val first = StableSystemPins.resolve(session, "旧稳定层")
        assertEquals("旧稳定层", first.origin)
        assertNull(first.appended)

        val changed = StableSystemPins.resolve(session, "新稳定层")
        assertEquals("旧稳定层", changed.origin)
        assertEquals("新稳定层", changed.appended)
        assertTrue(changed.changed)

        val second = StableSystemPins.resolve(session, "新稳定层")
        assertEquals("旧稳定层", second.origin)
        assertEquals("新稳定层", second.appended)
        assertFalse(second.changed)

        val third = StableSystemPins.resolve(session, "新稳定层")
        assertEquals("旧稳定层", third.origin)
        assertEquals("新稳定层", third.appended)
    }

    @Test
    fun `returning to origin stops appending and logs one change`() {
        val session = "stable-pin-return"
        StableSystemPins.resolve(session, "原始文本")
        StableSystemPins.resolve(session, "临时文本")

        val back = StableSystemPins.resolve(session, "原始文本")
        assertEquals("原始文本", back.origin)
        assertNull(back.appended)
        assertTrue(back.changed)

        val steady = StableSystemPins.resolve(session, "原始文本")
        assertNull(steady.appended)
        assertFalse(steady.changed)
    }

    @Test
    fun `origin is queryable without pinning a new session`() {
        val session = "stable-pin-origin"
        assertNull(StableSystemPins.originOf(session))
        StableSystemPins.resolve(session, "首份文本")
        assertEquals("首份文本", StableSystemPins.originOf(session))
    }
}
