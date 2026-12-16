package com.zmf.agent.uikit.gesture

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 横向手势与纵向滚动在同一段触屏内只执行一方。 */
class HorizontalSwipeAxisLockTest {

    private fun binder(): SwipeBinder = SwipeBinder().bind(
        SwipeSpec(pull = { true }, xOwner = { XOwner.FREE })
    )

    @Test
    fun `vertical scroll first blocks horizontal for the rest of the gesture`() {
        val binder = binder()
        binder.open()
        val window = DeltaWindow(SwipeTuning.WINDOW_MS)
        val machine = SwipeMachine()

        // 子滚动体在 UserInput 下真实消费 y：本段已触发纵向滚动
        binder.connection.onPostScroll(
            consumed = Offset(0f, 12f),
            available = Offset.Zero,
            source = NestedScrollSource.UserInput
        )
        assertTrue(binder.verticalLocked)

        // 随后同段手势改为横向拖动，不再进入横向
        var step: Float? = null
        repeat(4) { index ->
            window.add(index * 16L, 40f, 0f)
            step = machine.frame(binder, window, 40f, 0f, 0f, 0f, 8f)
        }
        assertNull(step)
        assertFalse(binder.engaged)
    }

    @Test
    fun `horizontal claim locks vertical until finger lifts`() {
        val binder = binder()
        binder.open()
        val window = DeltaWindow(SwipeTuning.WINDOW_MS)
        val machine = SwipeMachine()

        var step: Float? = null
        repeat(2) { index ->
            window.add(index * 16L, 40f, 0f)
            step = machine.frame(binder, window, 40f, 0f, 0f, 0f, 8f)
        }
        assertNotNull(step)
        assertTrue(binder.engaged)
        assertTrue(binder.freezeY)

        // 横向认领后，子滚动链派发的 y 被冻结，不再交给内容区
        assertEquals(
            Offset(0f, 30f),
            binder.connection.onPreScroll(Offset(0f, 30f), NestedScrollSource.UserInput)
        )
        repeat(4) { index ->
            window.add(index * 16L + 32L, 0f, 40f)
            machine.frame(binder, window, 0f, 40f, 0f, 0f, 8f)
        }
        assertTrue(binder.engaged)
        assertTrue(binder.freezeY)
    }

    @Test
    fun `vertical direction blocks horizontal even without nested scroll consumption`() {
        val binder = binder()
        binder.open()
        val window = DeltaWindow(SwipeTuning.WINDOW_MS)
        val machine = SwipeMachine()

        // 贴边时内容区可能不消费 y，但连续两帧的纵向方向证据已足以锁定本段
        repeat(2) { index ->
            window.add(index * 16L, 0f, 40f)
            machine.frame(binder, window, 0f, 40f, 0f, 0f, 8f)
        }
        assertTrue(binder.verticalLocked)

        var step: Float? = null
        repeat(4) { index ->
            window.add(index * 16L + 32L, 40f, 0f)
            step = machine.frame(binder, window, 40f, 0f, 0f, 0f, 8f)
        }
        assertNull(step)
        assertFalse(binder.engaged)
    }

    @Test
    fun `vertical lock resets on next gesture`() {
        val binder = binder()
        binder.open()
        binder.connection.onPostScroll(
            consumed = Offset(0f, 12f),
            available = Offset.Zero,
            source = NestedScrollSource.UserInput
        )
        assertTrue(binder.verticalLocked)

        binder.open()
        assertFalse(binder.verticalLocked)

        val window = DeltaWindow(SwipeTuning.WINDOW_MS)
        val machine = SwipeMachine()
        var step: Float? = null
        repeat(2) { index ->
            window.add(index * 16L, 40f, 0f)
            step = machine.frame(binder, window, 40f, 0f, 0f, 0f, 8f)
        }
        assertNotNull(step)
        assertTrue(binder.engaged)
    }
}
