package com.zmf.agent.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 状态行读数：轮数与上下文已用。
 *
 * 两条都是「真机上看起来像坏了」的读数，因此用真机会话的数字做用例：
 * 新闻会话（1795302021436）正文里有 13 次提问，会话字段只记了 7 轮（定时任务回合在收尾前
 * 被 force-stop 杀掉），分页后窗口起点 169、窗口内只有 5 轮——旧实现显示 7 轮。
 */
class ContextReadoutTest {

    @Test
    fun `rounds keep the full session total when window starts beyond zero`() {
        assertEquals(13, resolveRounds(indexed = 13, field = 7, window = 5))
    }

    @Test
    fun `rounds fall back when index is unavailable`() {
        // 索引重建失败（indexed = 0）：字段与窗口里较大的那个顶上，不会掉到 0
        assertEquals(7, resolveRounds(indexed = 0, field = 7, window = 5))
        assertEquals(5, resolveRounds(indexed = 0, field = 0, window = 5))
        assertEquals(0, resolveRounds(indexed = 0, field = 0, window = 0))
    }

    @Test
    fun `rounds never shrink below any single source`() {
        // 字段比索引大（比如索引是旧格式重建前的值）：取字段，不许回落
        assertEquals(20, resolveRounds(indexed = 12, field = 20, window = 3))
        // 窗口内的实时提问比两者都大（刚发送、尚未收尾）：取窗口
        assertEquals(14, resolveRounds(indexed = 13, field = 13, window = 14))
    }

    @Test
    fun `context total equals the sum of every segment`() {
        // 「上下文已用」必须等于七段之和：面板上三段加起来对不上已用，就是这次的读数错误
        val breakdown = Breakdown(
            systemTokens = 7_900,
            skillTokens = 300,
            summaryTokens = 200,
            toolTokens = 21_800,
            userTokens = 900,
            assistantTokens = 800,
            toolResultTokens = 200
        )
        assertEquals(32_100, breakdown.totalTokens)
        // 面板把技能与摘要并进「系统提示词」一段：三段之和仍等于已用
        val panelSystem = breakdown.systemTokens + breakdown.skillTokens + breakdown.summaryTokens
        assertEquals(breakdown.totalTokens, panelSystem + breakdown.toolTokens + breakdown.messageTokens)
    }
}
