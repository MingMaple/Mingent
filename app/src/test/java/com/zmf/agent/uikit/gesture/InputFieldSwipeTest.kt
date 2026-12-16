package com.zmf.agent.uikit.gesture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 输入框横向手势判定：横向越过阈值后认领，纵向不认领，认领后本段不再改判。 */
class InputFieldSwipeTest {

    @Test
    fun ignoresMovementBeforeSlop() {
        val gate = InputSwipeGate()
        assertFalse(gate.onMove(6f, 1f, 10f))
    }

    @Test
    fun claimsHorizontalMovementPastSlop() {
        val gate = InputSwipeGate()
        assertTrue(gate.onMove(-12f, 2f, 10f))
    }

    @Test
    fun doesNotClaimVerticalMovement() {
        val gate = InputSwipeGate()
        assertFalse(gate.onMove(8f, 30f, 10f))
    }

    @Test
    fun keepsClaimOnceHorizontal() {
        val gate = InputSwipeGate()
        assertTrue(gate.onMove(12f, 1f, 10f))
        assertTrue(gate.onMove(30f, 40f, 10f))
    }

    @Test
    fun nextGestureStartsFresh() {
        val first = InputSwipeGate()
        assertTrue(first.onMove(12f, 1f, 10f))
        val second = InputSwipeGate()
        assertFalse(second.onMove(2f, 1f, 10f))
    }
}
