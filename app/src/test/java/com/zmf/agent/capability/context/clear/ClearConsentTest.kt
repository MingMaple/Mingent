package com.zmf.agent.capability.context.clear

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 清空授权的生命周期：5 分钟、一次性、用后即失效。
 *
 * 这几条是「授权只能由用户产生」的执行侧保障：本表只会被 `/clear` 写、被工具取走，
 * 一旦取值放宽（例如允许多次消费、允许过期后用），助手就能绕开用户反复清空。
 */
class ClearConsentTest {

    private val id = "session-1"

    @Before
    fun setUp() = ClearConsent.reset()

    @After
    fun tearDown() = ClearConsent.reset()

    @Test
    fun `grant opens a five minute window for exactly that session`() {
        val grant = ClearConsent.grant(id, "输入框 /clear", now = 1_000L)

        assertEquals(ClearConsent.TTL_MINUTES, grant.minutes)
        assertEquals(1_000L + ClearConsent.TTL_MINUTES * 60_000L, grant.until)
        assertTrue(ClearConsent.peek(id, now = 1_000L))
        // 别的会话不受影响：授权是会话级的，不是全局开关
        assertFalse(ClearConsent.peek("session-2", now = 1_000L))
    }

    @Test
    fun `consume is one shot`() {
        ClearConsent.grant(id, now = 1_000L)

        assertTrue("首次消费应成功", ClearConsent.consume(id, now = 2_000L))
        assertFalse("用后即失效", ClearConsent.peek(id, now = 2_000L))
        assertFalse("第二次消费必须失败", ClearConsent.consume(id, now = 2_000L))
    }

    @Test
    fun `expired grant is neither visible nor consumable`() {
        val grant = ClearConsent.grant(id, now = 1_000L)
        // 伪造过期：有效期终点之后再问一次
        assertFalse(ClearConsent.peek(id, now = grant.until))
        assertFalse(ClearConsent.consume(id, now = grant.until))
    }

    @Test
    fun `revoke drops the grant`() {
        ClearConsent.grant(id, now = 1_000L)
        ClearConsent.revoke(id)

        assertFalse(ClearConsent.peek(id, now = 1_000L))
        assertFalse(ClearConsent.consume(id, now = 1_000L))
    }

    @Test
    fun `authorization note is readable while the grant lives`() {
        ClearConsent.grant(id, "输入框 /clear", now = 1_000L)

        assertEquals("输入框 /clear", ClearConsent.noteOf(id, now = 1_000L))
        assertEquals("", ClearConsent.noteOf(id, now = 1_000L + ClearConsent.TTL_MINUTES * 60_000L))
    }
}
