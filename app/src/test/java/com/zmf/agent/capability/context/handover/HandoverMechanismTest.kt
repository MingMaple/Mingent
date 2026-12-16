package com.zmf.agent.capability.context.handover

import com.zmf.agent.core.model.ChatMessage
import com.zmf.agent.core.model.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** dsh-handover 1.3.0 的文本、原文窗口与锚点/微快照口径。 */
class HandoverMechanismTest {

    private fun profile() = PressureProfile(
        used = 350_000,
        window = 1_000_000,
        headroom = 650_000,
        growthPerTurn = 12_000,
        soft = 350_000,
        advise = 500_000,
        hard = 650_000
    )

    @Test
    fun `pressure line includes water headroom growth and bands`() {
        val line = HandoverMechanism.pressureLine(profile())
        assertTrue(line.contains("350K/1000K"))
        assertTrue(line.contains("35%"))
        assertTrue(line.contains("余 650K"))
        assertTrue(line.contains("近3轮 +12K/轮"))
        assertTrue(line.contains("档线 350K/500K/650K"))
    }

    @Test
    fun `hard prompt carries actual usage`() {
        val text = HandoverMechanism.hardPrompt(profile())
        assertTrue(text.contains("已到强制线 650K"))
        assertTrue(text.contains("立即执行压缩"))
    }

    @Test
    fun `growth is average of recent deltas`() {
        assertEquals(0, HandoverMechanism.growthPerTurn(listOf(100)))
        assertEquals(15, HandoverMechanism.growthPerTurn(listOf(100, 110, 130)))
    }

    @Test
    fun `keep turns only text and excludes injected messages`() {
        val messages = listOf(
            ChatMessage(role = "user", content = "u1"),
            ChatMessage(
                role = "assistant",
                content = "a1",
                reasoningContent = "推理",
                toolCalls = listOf(ToolCall("c1", "terminal", "{}"))
            ),
            ChatMessage(role = "user", content = "宿主提醒", programmatic = true),
            ChatMessage(role = "assistant", content = "a2"),
            ChatMessage(role = "user", content = "u2"),
            ChatMessage(role = "assistant", content = "a3"),
            ChatMessage(role = "tool", content = "tool"),
            ChatMessage(role = "user", content = "u3")
        )
        val text = HandoverMechanism.keepTurnsText(messages, 2)
        assertFalse(text.contains("u1"))
        assertFalse(text.contains("a1"))
        assertFalse(text.contains("宿主提醒"))
        assertFalse(text.contains("推理"))
        assertFalse(text.contains("tool"))
        assertTrue(text.contains("用户：u2"))
        assertTrue(text.contains("助手：a3"))
        assertTrue(text.contains("用户：u3"))
        assertTrue(text.contains("最近 2 轮对话原文"))
    }

    @Test
    fun `keep turns default zero returns empty`() {
        val messages = listOf(ChatMessage(role = "user", content = "u1"))
        assertEquals("", HandoverMechanism.keepTurnsText(messages, 0))
    }

    @Test
    fun `keep turns respects char limit and drops oldest turns`() {
        val messages = listOf(
            ChatMessage(role = "user", content = "旧".repeat(200)),
            ChatMessage(role = "assistant", content = "旧答".repeat(200)),
            ChatMessage(role = "user", content = "新问题"),
            ChatMessage(role = "assistant", content = "新回答")
        )
        val text = HandoverMechanism.keepTurnsText(messages, 5, maxChars = 120)
        assertTrue(text.length <= 120)
        assertTrue(text.contains("新问题"))
        assertFalse(text.contains("旧答"))
    }

    @Test
    fun `anchor and snapshot fill missing items with pending marker`() {
        val anchor = HandoverMechanism.renderAnchor(
            goal = "完成上下文同构",
            constraints = listOf("不得改 Web 文件"),
            facts = emptyList(),
            decisions = emptyList(),
            pending = emptyList(),
            pointers = listOf("capability/context")
        )
        assertTrue(anchor.contains("# 会话锚点"))
        assertTrue(anchor.contains("不得改 Web 文件"))
        assertTrue(anchor.contains("未核，待确认"))
        val snapshot = HandoverMechanism.renderSnapshot(
            goal = "",
            facts = emptyList(),
            pending = emptyList(),
            nextStep = "",
            pointers = emptyList(),
            nowText = ""
        )
        assertTrue(snapshot.contains("- 目标：未核，待确认"))
        assertTrue(snapshot.contains("- 时刻：未核，待确认"))
    }

    @Test
    fun `mechanism capsule appends keyword excerpt`() {
        val messages = listOf(
            ChatMessage(role = "user", content = "下一步修复阈值"),
            ChatMessage(role = "assistant", content = "完成，等待确认")
        )
        val body = HandoverMechanism.mechanismCapsuleBody("# 会话锚点\n目标", messages)
        assertTrue(body.contains("最近 6 轮关键词摘录"))
        assertTrue(body.contains("下一步修复阈值"))
    }
}
