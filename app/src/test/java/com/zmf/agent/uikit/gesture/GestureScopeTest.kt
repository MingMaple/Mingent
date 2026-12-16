package com.zmf.agent.uikit.gesture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 横向手势登记处的归属判据。
 *
 * 轨迹概览的框选与拖动条在按下时登记本段手势，外层整窗容器与抽屉据此让位；
 * 新的一段手势开始后，上一段的登记必须失效。
 */
class GestureScopeTest {

    @Test
    fun `claimed segment yields to claimant and resets on next gesture`() {
        val claimant = Any()
        val outer = Any()
        val seq = GestureScope.open()
        assertFalse(GestureScope.isClaimedByOther(seq, outer))
        GestureScope.claim(seq, claimant)
        assertTrue(GestureScope.isClaimedByOther(seq, outer))
        assertFalse(GestureScope.isClaimedByOther(seq, claimant))
        val next = GestureScope.open()
        assertFalse(GestureScope.isClaimedByOther(next, outer))
    }
}
