package com.zmf.agent.infra.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 模型级能力的纯逻辑测试：窗口 / 输出上限 / 思考档位的「用户覆盖 → 目录 → 兜底」优先级。
 *
 * 只构造 [ProviderConfig]，不触碰 ProviderStore 的磁盘读写，因此不依赖 Android Context。
 */
class ProviderCatalogTest {

    private fun provider(
        id: String,
        catalogId: String? = null,
        models: List<String> = listOf("m"),
        modelCaps: Map<String, ModelOverride> = emptyMap()
    ): ProviderConfig = ProviderConfig(
        id = id,
        name = id,
        baseUrl = "https://example.invalid",
        apiKey = "k",
        models = models,
        modelCaps = modelCaps,
        catalogId = catalogId
    )

    @Test
    fun `context window prefers user override over catalog`() {
        val p = provider(
            id = "deepseek",
            catalogId = ProviderCatalog.CATALOG_DEEPSEEK,
            models = listOf("deepseek-flash"),
            modelCaps = mapOf("deepseek-flash" to ModelOverride(contextWindow = 200_000))
        )
        assertEquals(200_000, ProviderCatalog.contextWindowOf(p, "deepseek-flash"))
    }

    @Test
    fun `context window falls back to catalog value`() {
        val p = provider(
            id = "groq",
            catalogId = ProviderCatalog.CATALOG_GROQ,
            models = listOf("openai/gpt-oss-120b")
        )
        assertEquals(131_072, ProviderCatalog.contextWindowOf(p, "openai/gpt-oss-120b"))
    }

    @Test
    fun `non positive override is ignored`() {
        val p = provider(
            id = "groq",
            catalogId = ProviderCatalog.CATALOG_GROQ,
            models = listOf("openai/gpt-oss-120b"),
            modelCaps = mapOf("openai/gpt-oss-120b" to ModelOverride(contextWindow = 0))
        )
        assertEquals(131_072, ProviderCatalog.contextWindowOf(p, "openai/gpt-oss-120b"))
    }

    @Test
    fun `unregistered model falls back to default window`() {
        val p = provider(id = "custom-1", catalogId = "custom-compat", models = listOf("my-model"))
        assertEquals(
            ProviderCatalog.DEFAULT_CONTEXT_WINDOW,
            ProviderCatalog.contextWindowOf(p, "my-model")
        )
        assertEquals(
            ProviderCatalog.DEFAULT_CONTEXT_WINDOW,
            ProviderCatalog.contextWindowOf(null, "my-model")
        )
    }

    @Test
    fun `max output prefers user override`() {
        val p = provider(
            id = "groq",
            catalogId = ProviderCatalog.CATALOG_GROQ,
            models = listOf("openai/gpt-oss-120b"),
            modelCaps = mapOf("openai/gpt-oss-120b" to ModelOverride(maxOutput = 10_000))
        )
        assertEquals(10_000, ProviderCatalog.maxOutputOf(p, "openai/gpt-oss-120b"))
    }

    @Test
    fun `max output of unregistered model is zero`() {
        val p = provider(id = "custom-1", catalogId = "custom-compat", models = listOf("my-model"))
        assertEquals(0, ProviderCatalog.maxOutputOf(p, "my-model"))
    }

    @Test
    fun `thinking levels drop null entries and keep fixed order`() {
        val p = provider(
            id = "deepseek",
            catalogId = ProviderCatalog.CATALOG_DEEPSEEK,
            models = listOf("deepseek-flash")
        )
        // deepseek-flash 的映射里 medium 为 null：不公布，其余按 THINKING_LEVEL_ORDER 排列
        assertEquals(
            listOf("low", "high", "max"),
            ProviderCatalog.thinkingLevelsOf(p, "deepseek-flash")
        )
    }

    @Test
    fun `user thinking levels are reordered by fixed order`() {
        val p = provider(
            id = "custom-1",
            models = listOf("my-model"),
            modelCaps = mapOf(
                "my-model" to ModelOverride(thinkingLevels = listOf("max", "low"))
            )
        )
        assertEquals(listOf("low", "max"), ProviderCatalog.thinkingLevelsOf(p, "my-model"))
    }

    @Test
    fun `model without thinking support publishes no levels`() {
        val groq = provider(
            id = "groq",
            catalogId = ProviderCatalog.CATALOG_GROQ,
            models = listOf("llama-3.3-70b-versatile")
        )
        assertTrue(ProviderCatalog.thinkingLevelsOf(groq, "llama-3.3-70b-versatile").isEmpty())
        val openai = provider(
            id = "openai",
            catalogId = ProviderCatalog.CATALOG_OPENAI,
            models = listOf("gpt-4.1")
        )
        assertTrue(ProviderCatalog.thinkingLevelsOf(openai, "gpt-4.1").isEmpty())
    }

    @Test
    fun `only dsh presets use response usage for context water`() {
        assertTrue(
            ProviderCatalog.capabilityOf(ProviderCatalog.CATALOG_DEEPSEEK, "deepseek-flash")
                .contextWaterFromUsage
        )
        assertTrue(
            ProviderCatalog.capabilityOf(ProviderCatalog.CATALOG_DEEPSEEK, "deepseek-v4-pro")
                .contextWaterFromUsage
        )
        assertFalse(
            ProviderCatalog.capabilityOf(ProviderCatalog.CATALOG_GROQ, "openai/gpt-oss-120b")
                .contextWaterFromUsage
        )
        assertFalse(
            ProviderCatalog.capabilityOf(ProviderCatalog.CATALOG_OPENAI, "gpt-4.1")
                .contextWaterFromUsage
        )
    }
}
