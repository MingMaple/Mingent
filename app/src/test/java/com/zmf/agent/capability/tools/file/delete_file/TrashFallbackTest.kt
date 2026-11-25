package com.zmf.agent.capability.tools.file.delete_file

import com.zmf.agent.capability.tools.HighRiskGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回收站失败后的处置（第十五批删除缺陷的回归用例）。
 *
 * 缺陷现象（真机 2026-11-24 07:36）：共享存储里的文件被拦截，用户发回授权码后原样重试，
 * 仍被拒、且不再返回新码；单次令牌已被消费，此后同一个码永远显示「已用过」。
 * 根因是闸门的「已批准」结论（`Decision.allowed == true`）被当成拒绝返回。
 *
 * 用例只盯住这一条：闸门说已批准时，必须继续执行删除。
 */
class TrashFallbackTest {

    /** 闸门放行：确认档已由用户发码批准。 */
    private fun allowed() = HighRiskGate.Decision(true, HighRiskGate.Risk.CONFIRM)

    /** 闸门拒绝：带上可直接交给模型的文案。 */
    private fun refused(text: String?) = HighRiskGate.Decision(false, HighRiskGate.Risk.CONFIRM, text)

    /** 发码后原样重试：批准通过必须继续执行，而不是再返回一次拒绝。 */
    @Test
    fun approvedDeletesInsteadOfRefusing() {
        val step = trashFallbackAfter(alreadyApproved = false, obviouslySafe = false) { allowed() }
        assertTrue("批准通过后必须继续执行删除", step is TrashFallback.Delete)
    }

    /** 未批准时，闸门文案原样交给模型。 */
    @Test
    fun refusedKeepsGateText() {
        val step = trashFallbackAfter(alreadyApproved = false, obviouslySafe = false) {
            refused("高危操作已被拦截：请用户发送授权码 AUTH-000000000001 后原样重试")
        }
        assertEquals(
            "高危操作已被拦截：请用户发送授权码 AUTH-000000000001 后原样重试",
            (step as TrashFallback.Refuse).text
        )
    }

    /** 首轮就已批准（目录这类首判即确认档）：不再问第二次，避免多签发一个码。 */
    @Test
    fun alreadyApprovedSkipsGate() {
        var asked = false
        val step = trashFallbackAfter(alreadyApproved = true, obviouslySafe = false) {
            asked = true
            allowed()
        }
        assertTrue(step is TrashFallback.Delete)
        assertFalse("已批准时不应再走一次闸门", asked)
    }

    /** 工作区内显然安全的删除：不以授权码打扰用户，也不问闸门。 */
    @Test
    fun workspaceSafeSkipsGate() {
        var asked = false
        val step = trashFallbackAfter(alreadyApproved = false, obviouslySafe = true) {
            asked = true
            allowed()
        }
        assertTrue(step is TrashFallback.Delete)
        assertFalse(asked)
    }

    /** 闸门拒绝但没给文案：兜底也必须带可执行的下一步。 */
    @Test
    fun refusalWithoutTextStillHasNextStep() {
        val step = trashFallbackAfter(alreadyApproved = false, obviouslySafe = false) { refused(null) }
        val text = (step as TrashFallback.Refuse).text
        assertTrue("兜底文案必须给出下一步", text.contains("重试"))
    }
}
