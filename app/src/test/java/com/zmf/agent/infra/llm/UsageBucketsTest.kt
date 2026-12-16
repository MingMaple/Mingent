package com.zmf.agent.infra.llm

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 用量归一化口径：Anthropic 系 input_tokens 只是未缓存部分，缓存读取另计。
 *
 * 回归背景：摘要请求直接拿原始 input_tokens 当输入总量，出现「缓存命中 > 输入」，
 * 并把总账少记一整段缓存。
 */
class UsageBucketsTest {

    @Test
    fun anthropicInputExcludesCacheRead() {
        val buckets = UsageBuckets.of(
            promptTokens = 217,
            completionTokens = 701,
            cachedTokens = 28_544,
            cacheReported = true,
            cacheWriteTokens = null,
            reasoningTokens = null,
            promptIncludesCache = false
        )
        assertEquals(28_761, buckets.promptTokens)
        assertEquals(217, buckets.uncachedInputTokens)
        assertEquals(28_544, buckets.cacheReadTokens)
    }

    @Test
    fun openAiPromptIncludesCacheRead() {
        val buckets = UsageBuckets.of(
            promptTokens = 28_851,
            completionTokens = 12,
            cachedTokens = 28_544,
            cacheReported = true,
            cacheWriteTokens = null,
            reasoningTokens = null,
            promptIncludesCache = true
        )
        assertEquals(28_851, buckets.promptTokens)
        assertEquals(307, buckets.uncachedInputTokens)
        assertEquals(28_544, buckets.cacheReadTokens)
    }
}
