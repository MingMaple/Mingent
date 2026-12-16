package com.zmf.agent.capability.runtime

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 提问桥在界面尚未绑定时的行为：不限时的提问必须等待界面出现，
 * 不能因为 Activity 暂时在后台销毁就立刻失败并把提问吞掉。
 */
class AskBridgeTest {

    private fun request(session: String, timeoutMs: Long? = null, token: String = session + "-token") =
        AskRequest(
            token = token,
            sessionId = session,
            questions = listOf(
                AskQuestion(
                    id = "q1",
                    question = "继续吗？",
                    header = "确认",
                    options = listOf(AskOption("继续"), AskOption("停止"))
                )
            ),
            timeoutMs = timeoutMs
        )

    private fun portWith(response: AskResponse?) = object : AskBridge.Port {
        override suspend fun ask(request: AskRequest): AskResponse? = response
        override fun submit(token: String, answers: List<AskAnswer>) = Unit
        override fun cancel(sessionId: String, reason: String) = Unit
    }

    @Test
    fun `unlimited ask waits for the port and then completes`() = runBlocking {
        AskBridge.port = null
        val response = AskResponse(listOf(AskAnswer(id = "q1", selected = listOf("继续"))))
        val pending = async { AskBridge.ask(request("ask-wait-port")) }
        try {
            delay(80)
            assertFalse("界面未绑定时不应立即返回", pending.isCompleted)
            AskBridge.port = portWith(response)
            val result = withTimeout(2_000) { pending.await() }
            assertEquals(response, result)
        } finally {
            AskBridge.port = null
            pending.cancel()
        }
    }

    @Test
    fun `timed ask gives up when no port binds before the deadline`() = runBlocking {
        AskBridge.port = null
        val result = withTimeout(2_000) {
            AskBridge.ask(request("ask-port-timeout", timeoutMs = 60))
        }
        assertNull(result)
        assertTrue(AskBridge.port == null)
    }

    @Test
    fun `bound port is used immediately without waiting`() = runBlocking {
        val response = AskResponse(listOf(AskAnswer(id = "q1", custom = "继续")))
        AskBridge.port = portWith(response)
        try {
            val result = AskBridge.ask(request("ask-bound"))
            assertEquals(response, result)
        } finally {
            AskBridge.port = null
        }
    }
}
