package com.zmf.agent.feature.shell

import com.zmf.agent.core.model.ChatMessage
import com.zmf.agent.core.store.ChatSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionWatermarkTest {

    private fun session(
        id: String,
        awakened: Boolean,
        updatedAt: Long = 1_700_000_000_000L
    ) = ChatSession(
        id = id,
        title = id,
        messages = if (awakened) {
            listOf(ChatMessage(role = "user", content = "问", createdAt = updatedAt))
        } else {
            emptyList()
        },
        updatedAt = updatedAt,
        blank = !awakened
    )

    @Test
    fun unawakenedSessionIsShownWithoutUsingWatermark() {
        val sessions = (0 until 5).map { session("awake-$it", awakened = true) } +
            session("new-blank", awakened = false)

        val window = drawerSessionWindow(sessions, SESSION_PREVIEW, revealSessionId = null)

        assertEquals(6, window.visible.size)
        assertEquals(0, window.hiddenCount)
        assertEquals("未唤醒会话不触发「展开其余」", 0, window.baselineHiddenCount)
    }

    @Test
    fun awakeningSixthSessionFoldsOneRowAndShowsOverflow() {
        val sessions = (0 until 6).map { session("s$it", awakened = true, updatedAt = 100L + it) }

        val window = drawerSessionWindow(sessions, SESSION_PREVIEW, revealSessionId = null)

        assertEquals(5, window.visible.size)
        assertEquals(1, window.hiddenCount)
        assertEquals("默认水位有隐藏会话，应出现「展开其余」", 1, window.baselineHiddenCount)
    }

    @Test
    fun expandingToAllSessionsHidesOnlyCountButKeepsOverflowRow() {
        val sessions = (0 until 7).map { session("s$it", awakened = true) }

        val window = drawerSessionWindow(sessions, Int.MAX_VALUE, revealSessionId = null)

        assertEquals(7, window.visible.size)
        assertEquals(0, window.hiddenCount)
        assertTrue("展开后仍按默认水位保留「收起」行", window.baselineHiddenCount > 0)
    }

    @Test
    fun revealPromotesAwakenedTargetAndLeavesUnawakenedTargetInPlace() {
        val sessions = (0 until 7).map { session("s$it", awakened = true) }

        val promoted = drawerSessionWindow(sessions, SESSION_PREVIEW, revealSessionId = "s6")
        assertEquals(listOf("s0", "s1", "s2", "s3", "s6"), promoted.visible.map { it.id })

        val withBlank = sessions + session("blank", awakened = false)
        val blankWindow = drawerSessionWindow(withBlank, SESSION_PREVIEW, revealSessionId = "blank")
        assertTrue(blankWindow.visible.any { it.id == "blank" })
        assertFalse(blankWindow.visible.any { it.id == "s6" })
    }
}
