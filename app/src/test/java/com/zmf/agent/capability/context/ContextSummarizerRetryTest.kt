package com.zmf.agent.capability.context

import com.zmf.agent.core.model.ChatMessage
import com.zmf.agent.infra.llm.ChatRequest
import com.zmf.agent.infra.llm.LlmEvent
import com.zmf.agent.infra.llm.LlmProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** 摘要请求失败后重试一次，成功结果才返回；第二次成功时不把第一次的失败当终态。 */
class ContextSummarizerRetryTest {

    @Test
    fun `summary retries once after provider failure`() = runBlocking {
        val attempts = AtomicInteger(0)
        val provider = object : LlmProvider {
            override fun stream(request: ChatRequest): Flow<LlmEvent> {
                val n = attempts.incrementAndGet()
                return if (n == 1) {
                    flowOf(LlmEvent.Failed(code = 500, message = "server error"))
                } else {
                    flowOf(
                        LlmEvent.ContentDelta("摘要正文"),
                        LlmEvent.Finished(
                            finishReason = "stop",
                            promptTokens = 10,
                            completionTokens = 4,
                            cachedTokens = 0
                        )
                    )
                }
            }
        }
        val result = ContextSummarizer.summarize(
            provider = provider,
            model = "m",
            previous = "",
            prefix = listOf(ChatMessage(role = "user", content = "原文")),
            maxTokens = 100,
            maxAttempts = 2
        )
        assertEquals("摘要正文", result)
        assertEquals(2, attempts.get())
    }
}
