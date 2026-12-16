package com.zmf.agent.uikit.gesture

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import kotlin.math.abs

/**
 * 文本输入框内的横向手势守卫。
 *
 * 输入框自身可以横向滚动文字；滑到首尾后，余下的横向位移会漏到外层，把抽屉拉出。
 * 本守卫在输入框仍有余量时让内部滚动先处理，之后由 [InputSwipeGate] 接管整段横滑，
 * 登记到 [GestureScope] 并在 Main 阶段消费，抽屉因此不再接上尾段位移。
 * 纵向手势不受影响，仍由页面滚动处理；一段手势一旦判为横向，本段保持到手指抬起。
 *
 * 必须挂在输入框外层：nestedScroll 只能接收其内部滚动体的派发。
 */
internal fun Modifier.blockHorizontalSwipeInField(): Modifier = this
    .nestedScroll(HorizontalOverflowEater)
    .pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val gate = InputSwipeGate()
            val slop = viewConfiguration.touchSlop
            var dx = 0f
            var dy = 0f
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Main)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) break
                dx += change.position.x - change.previousPosition.x
                dy += change.position.y - change.previousPosition.y
                if (gate.onMove(dx, dy, slop)) {
                    GestureScope.claim(GestureScope.current(), GestureScope.rowToken)
                    change.consume()
                }
            }
        }
    }

/**
 * 输入框横向手势的判定状态：累计位移越过触摸阈值且以横向为主后保持认领，直到下一次按下。
 *
 * 位移由调用方累计传入；这里只保存认领标志，便于用纯逻辑单测覆盖「横向认领后不再改判」。
 */
internal class InputSwipeGate {
    private var claimed = false

    /** 传入自按下起累计的位移；返回本帧是否应认领并消费该手势。 */
    fun onMove(totalDx: Float, totalDy: Float, slop: Float): Boolean {
        if (!claimed && abs(totalDx) >= slop && abs(totalDx) >= abs(totalDy)) {
            claimed = true
        }
        return claimed
    }
}
