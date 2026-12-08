package com.zmf.agent.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 条数闸门起点（[CountGateFloor]）的口径：
 * 兜底之后不再回头数同一段原文，多出 triggerCount 条 user 才恢复触发；
 * 成功摘要与清空都把起点交还给「已覆盖条数」。
 */
class CountGateFloorTest {

    private val triggerCount = 3

    /** 与 `shouldSummarize` 同口径：从 [from] 数到末尾，user 条数是否达到阈值。 */
    private fun hits(messages: List<String>, from: Int): Boolean =
        messages.drop(from).count { it == "user" } >= triggerCount

    /** 10 条已覆盖的 user，其后又来了 3 轮问答：修复前这 3 条就足以再次命中。 */
    private fun base(): List<String> =
        List(10) { "user" } + listOf("assistant", "user", "assistant", "user", "assistant", "user")

    @Test
    fun `兜底后新增不足阈值不再触发`() {
        val gate = CountGateFloor()
        val messages = base()
        gate.mark("s1", messages.size)
        val start = gate.start(covered = 10, "s1")
        assertEquals(16, start)
        assertFalse(hits(messages, start))
        // 同一个位置，按修复前的起点（已覆盖条数）就会命中——这正是每轮白烧的那一次
        assertTrue(hits(messages, 10))
    }

    @Test
    fun `累计到阈值后恢复触发`() {
        val gate = CountGateFloor()
        val messages = base()
        gate.mark("s2", messages.size)
        val more = messages + listOf("assistant", "user", "assistant", "user", "assistant", "user")
        assertEquals(22, more.size)
        assertTrue(hits(more, gate.start(covered = 10, "s2")))
    }

    @Test
    fun `成功摘要后起点回到已覆盖条数`() {
        val gate = CountGateFloor()
        gate.mark("s3", 16)
        assertEquals(16, gate.start(covered = 10, "s3"))
        // 摘要成功：summaryUpTo 推进到 16，兜底起点清除
        gate.clear("s3")
        assertEquals(16, gate.start(covered = 16, "s3"))
        assertEquals(0, gate.floorOf("s3"))
        // 起点不会被已覆盖条数反向拉低
        gate.mark("s3", 12)
        assertEquals(16, gate.start(covered = 16, "s3"))
    }

    @Test
    fun `清空后起点归零`() {
        val gate = CountGateFloor()
        gate.mark("s4", 40)
        assertEquals(40, gate.start(covered = 20, "s4"))
        // 清空成功：summaryUpTo 归零，兜底起点一并清除，计数从 0 重新开始
        gate.clear("s4")
        assertEquals(0, gate.start(covered = 0, "s4"))
    }
}
