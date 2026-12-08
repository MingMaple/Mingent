package com.zmf.agent.capability.prompt

import com.zmf.agent.core.model.PermissionLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 清空授权行在系统提示里的位置与稳定性。
 *
 * 三条断言对应三条硬约束：
 * 1. **只在授权有效时出现**：关掉时输出与稳定层逐字节相同（缓存前缀不动）；
 * 2. **追加在稳定层之后**：稳定层仍是输出的前缀，长提示词不会把它挤掉或裁掉；
 * 3. **状态不变时逐字节相同**：同一状态连拼两次必须完全一致，否则每一步请求都会重新计费。
 */
class PromptConsentLineTest {

    private fun input() = PromptInput(
        model = "deepseek/deepseek-flash",
        workspacePath = "/root/ws",
        permission = PermissionLevel.WORKSPACE,
        androidVersion = "12",
        nowText = "2026-11-26 02:00（周四，GMT+08:00）",
        skills = listOf("demo" to "演示用技能"),
        extraInstructions = "一律用中文回答"
    )

    @Test
    fun `without consent the stable layer is returned untouched`() {
        val stable = PromptBuilder.buildStable(input())

        assertEquals(stable, PromptBuilder.withConsentLine(stable, allowed = false))
    }

    @Test
    fun `consent line is appended after the whole stable layer`() {
        val stable = PromptBuilder.buildStable(input())!!

        val withLine = PromptBuilder.withConsentLine(stable, allowed = true)!!

        assertTrue("稳定层必须原样保留在前", withLine.startsWith(stable))
        assertEquals(stable + "\n\n" + PromptBuilder.consentLine(), withLine)
        assertTrue(withLine.endsWith(PromptBuilder.consentLine()))
    }

    @Test
    fun `same state produces byte identical text across steps`() {
        val stable = PromptBuilder.buildStable(input())

        val first = PromptBuilder.withConsentLine(stable, allowed = true)
        val second = PromptBuilder.withConsentLine(stable, allowed = true)

        assertEquals("相邻两步的 system 必须逐字节相同", first, second)
    }

    @Test
    fun `consent line tells the model to call the tool and not to recap`() {
        val line = PromptBuilder.consentLine()

        assertTrue(line.contains("context_clear"))
        assertTrue("要写清有效期与用后失效", line.contains("5 分钟") && line.contains("用后失效"))
        assertTrue("清空之后不得复述历史", line.contains("不要复述历史"))
    }

    @Test
    fun `null stable layer still yields a usable system text`() {
        assertNull(PromptBuilder.withConsentLine(null, allowed = false))
        assertEquals(PromptBuilder.consentLine(), PromptBuilder.withConsentLine(null, allowed = true))
    }
}
