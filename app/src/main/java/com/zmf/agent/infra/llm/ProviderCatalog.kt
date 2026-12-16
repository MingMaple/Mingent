package com.zmf.agent.infra.llm

object ProviderCatalog {

    const val CATALOG_DEEPSEEK = "deepseek"
    const val CATALOG_CUSTOM = "custom-compat"
    const val CATALOG_OPENAI = "openai"
    const val CATALOG_ANTHROPIC = "anthropic"
    const val CATALOG_GOOGLE = "google"
    const val CATALOG_MOONSHOT = "moonshot"
    const val CATALOG_ZAI = "zai"
    const val CATALOG_MINIMAX = "minimax"
    const val CATALOG_XAI = "xai"
    const val CATALOG_GROQ = "groq"
    const val CATALOG_OPENROUTER = "openrouter"

    /**
     * 内联（base64）通道的图片预算，对齐 DSH：`maxInlineRequestImageBytes`（20MiB）、
     * `inlineImageOffloadByteQuantum`（10MiB）、`maxImagesPerRequest`（600）、
     * `imageOffloadCountQuantum`（20）。
     *
     * 未登记在目录里的模型一律走内联 base64，按这一档计；新增预设模型时在
     * [ModelCapability.inputLimits] 里填表即可改变限制，不必回发送逻辑改常量。
     */
    val DEFAULT_INLINE_IMAGE_LIMITS = ImageLimits(
        requestBytes = 20L * 1024 * 1024,
        offloadByteQuantum = 10L * 1024 * 1024,
        maxPerRequest = 600,
        offloadCountQuantum = 20
    )

    /**
     * Files 通道的图片预算，对齐 DSH：`maxRequestFilesBytes`（128MiB）、
     * `imageOffloadByteQuantum`（64MiB）与同一组数量高水位。
     */
    private val FILES_IMAGE_LIMITS = ImageLimits(
        requestBytes = 128L * 1024 * 1024,
        offloadByteQuantum = 64L * 1024 * 1024,
        maxPerRequest = 600,
        offloadCountQuantum = 20
    )

    private val DEEPSEEK_FLASH = ModelCapability(
        modelId = "deepseek-flash",
        displayName = "DeepSeek V4.1 Flash",
        protocol = "anthropic-messages",
        catalogId = CATALOG_DEEPSEEK,
        contextWindow = 1_048_576,
        maxOutput = 393_216,
        contextWaterFromUsage = true,
        supportsThinking = true,
        supportsImage = true,
        thinkingLevelMap = mapOf(
            "low" to "low", "medium" to null, "high" to "high", "max" to "max"
        ),
        costInputPerM = 2.0,
        costOutputPerM = 8.0,
        cacheReadPerM = 0.04,
        cacheWritePerM = null,
        inputLimits = InputLimits(
            images = FILES_IMAGE_LIMITS.copy(
                resize = ImageResize(
                    maxWidth = 2000, maxHeight = 2000,
                    maxBytes = 4_718_592, jpegQuality = 80
                )
            )
        ),
        compatFlags = CompatFlags(
            supportsMidConvoSystemMessages = true,
            thinkingFormat = "deepseek",
            supportsStrictMode = true,
            requiresReasoningContentOnAssistantMessages = true,
            supportsFilesApi = true
        )
    )

    private val DEEPSEEK_V4_PRO = ModelCapability(
        modelId = "deepseek-v4-pro",
        displayName = "DeepSeek V4 Pro",
        protocol = "anthropic-messages",
        catalogId = CATALOG_DEEPSEEK,
        contextWindow = 1_048_576,
        maxOutput = 393_216,
        contextWaterFromUsage = true,
        supportsThinking = true,
        supportsImage = false,
        thinkingLevelMap = mapOf(
            "high" to "high", "max" to "max"
        ),
        costInputPerM = 9.0,
        costOutputPerM = 27.0,
        cacheReadPerM = 0.30,
        cacheWritePerM = null,
        inputLimits = InputLimits(images = FILES_IMAGE_LIMITS),
        compatFlags = CompatFlags(
            supportsMidConvoSystemMessages = true,
            thinkingFormat = "deepseek",
            supportsStrictMode = true,
            requiresReasoningContentOnAssistantMessages = true,
            supportsFilesApi = true
        )
    )

    // ---- 以下条目全部取自 pi-ai 目录文件（providers/data/*.json）----
    // 价格一律不登记：未登记价格的 provider 由 CostBook 自然返回 null，界面显示「—」。

    /** 目录里没有 thinkingLevelMap 的通用档位：按本批次口径至少公布 low / high。 */
    private val LOW_HIGH: Map<String, String?> = mapOf("low" to "low", "high" to "high")

    private fun entry(
        catalogId: String,
        modelId: String,
        displayName: String,
        protocol: String,
        contextWindow: Int,
        maxOutput: Int,
        supportsThinking: Boolean,
        supportsImage: Boolean,
        thinkingLevelMap: Map<String, String?> = emptyMap()
    ): ModelCapability = ModelCapability(
        modelId = modelId,
        displayName = displayName,
        protocol = protocol,
        catalogId = catalogId,
        contextWindow = contextWindow,
        maxOutput = maxOutput,
        supportsThinking = supportsThinking,
        supportsImage = supportsImage,
        thinkingLevelMap = thinkingLevelMap,
        inputLimits = if (supportsImage) {
            InputLimits(images = DEFAULT_INLINE_IMAGE_LIMITS)
        } else {
            InputLimits()
        }
    )

    // openai 目录的 api 是 openai-responses；本版本按 OpenAI 兼容 chat 接入。
    private val OPENAI_MODELS = listOf(
        entry(
            CATALOG_OPENAI, "gpt-5.4", "GPT-5.4", "openai-chat",
            contextWindow = 272_000, maxOutput = 128_000,
            supportsThinking = true, supportsImage = true,
            thinkingLevelMap = mapOf(
                "off" to "none", "low" to "low", "medium" to "medium", "high" to "high"
            )
        ),
        entry(
            CATALOG_OPENAI, "gpt-5.4-mini", "GPT-5.4 mini", "openai-chat",
            contextWindow = 400_000, maxOutput = 128_000,
            supportsThinking = true, supportsImage = true,
            thinkingLevelMap = mapOf(
                "off" to "none", "low" to "low", "medium" to "medium", "high" to "high"
            )
        ),
        entry(
            CATALOG_OPENAI, "gpt-4.1", "GPT-4.1", "openai-chat",
            contextWindow = 1_047_576, maxOutput = 32_768,
            supportsThinking = false, supportsImage = true
        )
    )

    private val ANTHROPIC_MODELS = listOf(
        entry(
            CATALOG_ANTHROPIC, "claude-sonnet-4-5", "Claude Sonnet 4.5", "anthropic-messages",
            contextWindow = 200_000, maxOutput = 64_000,
            supportsThinking = true, supportsImage = true, thinkingLevelMap = LOW_HIGH
        ),
        entry(
            CATALOG_ANTHROPIC, "claude-opus-4-5", "Claude Opus 4.5", "anthropic-messages",
            contextWindow = 200_000, maxOutput = 64_000,
            supportsThinking = true, supportsImage = true, thinkingLevelMap = LOW_HIGH
        ),
        entry(
            CATALOG_ANTHROPIC, "claude-haiku-4-5", "Claude Haiku 4.5", "anthropic-messages",
            contextWindow = 200_000, maxOutput = 64_000,
            supportsThinking = true, supportsImage = true, thinkingLevelMap = LOW_HIGH
        )
    )

    // google 目录的 api 是 google-generative-ai；本版本经官方 OpenAI 兼容端点接入。
    private val GOOGLE_MODELS = listOf(
        entry(
            CATALOG_GOOGLE, "gemini-2.5-pro", "Gemini 2.5 Pro", "openai-chat",
            contextWindow = 1_048_576, maxOutput = 65_536,
            supportsThinking = true, supportsImage = true, thinkingLevelMap = LOW_HIGH
        ),
        entry(
            CATALOG_GOOGLE, "gemini-2.5-flash", "Gemini 2.5 Flash", "openai-chat",
            contextWindow = 1_048_576, maxOutput = 65_536,
            supportsThinking = true, supportsImage = true, thinkingLevelMap = LOW_HIGH
        ),
        entry(
            CATALOG_GOOGLE, "gemini-3.1-pro-preview", "Gemini 3.1 Pro Preview", "openai-chat",
            contextWindow = 1_048_576, maxOutput = 65_536,
            supportsThinking = true, supportsImage = true,
            thinkingLevelMap = mapOf("low" to "low", "medium" to "medium", "high" to "high")
        )
    )

    private val MOONSHOT_MODELS = listOf(
        entry(
            CATALOG_MOONSHOT, "kimi-k3", "Kimi K3", "openai-chat",
            contextWindow = 1_048_576, maxOutput = 1_048_576,
            supportsThinking = true, supportsImage = true,
            thinkingLevelMap = mapOf("low" to "low", "high" to "high", "max" to "max")
        ),
        entry(
            CATALOG_MOONSHOT, "kimi-k2.6", "Kimi K2.6", "openai-chat",
            contextWindow = 262_144, maxOutput = 262_144,
            supportsThinking = true, supportsImage = true, thinkingLevelMap = LOW_HIGH
        )
    )

    private val ZAI_MODELS = listOf(
        entry(
            CATALOG_ZAI, "glm-5.3", "GLM-5.3", "openai-chat",
            contextWindow = 1_000_000, maxOutput = 131_072,
            supportsThinking = true, supportsImage = false,
            thinkingLevelMap = mapOf("low" to "low", "high" to "high", "max" to "max")
        ),
        entry(
            CATALOG_ZAI, "glm-5.3-flash", "GLM-5.3-Flash", "openai-chat",
            contextWindow = 1_000_000, maxOutput = 131_072,
            supportsThinking = true, supportsImage = true,
            thinkingLevelMap = mapOf("low" to "low", "high" to "high", "max" to "max")
        )
    )

    private val MINIMAX_MODELS = listOf(
        entry(
            CATALOG_MINIMAX, "MiniMax-M2.7", "MiniMax-M2.7", "anthropic-messages",
            contextWindow = 204_800, maxOutput = 131_072,
            supportsThinking = true, supportsImage = false, thinkingLevelMap = LOW_HIGH
        ),
        entry(
            CATALOG_MINIMAX, "MiniMax-M3", "MiniMax-M3", "anthropic-messages",
            contextWindow = 1_000_000, maxOutput = 512_000,
            supportsThinking = true, supportsImage = true, thinkingLevelMap = LOW_HIGH
        )
    )

    private val XAI_MODELS = listOf(
        entry(
            CATALOG_XAI, "grok-4.6", "Grok 4.6", "openai-chat",
            contextWindow = 500_000, maxOutput = 500_000,
            supportsThinking = true, supportsImage = true,
            thinkingLevelMap = mapOf("low" to "low", "medium" to "medium", "high" to "high")
        ),
        entry(
            CATALOG_XAI, "grok-4.3", "Grok 4.3", "openai-chat",
            contextWindow = 1_000_000, maxOutput = 30_000,
            supportsThinking = true, supportsImage = true,
            thinkingLevelMap = mapOf(
                "off" to "none", "low" to "low", "medium" to "medium", "high" to "high"
            )
        )
    )

    private val GROQ_MODELS = listOf(
        entry(
            CATALOG_GROQ, "openai/gpt-oss-120b", "GPT OSS 120B", "openai-chat",
            contextWindow = 131_072, maxOutput = 65_536,
            supportsThinking = true, supportsImage = false,
            thinkingLevelMap = mapOf("low" to "low", "medium" to "medium", "high" to "high")
        ),
        entry(
            CATALOG_GROQ, "llama-3.3-70b-versatile", "Llama 3.3 70B", "openai-chat",
            contextWindow = 131_072, maxOutput = 32_768,
            supportsThinking = false, supportsImage = false
        )
    )

    private val OPENROUTER_MODELS = listOf(
        entry(
            CATALOG_OPENROUTER, "openai/gpt-5.4", "OpenAI: GPT-5.4", "openai-chat",
            contextWindow = 1_050_000, maxOutput = 128_000,
            supportsThinking = true, supportsImage = true,
            thinkingLevelMap = mapOf(
                "off" to "none", "low" to "low", "medium" to "medium", "high" to "high"
            )
        ),
        entry(
            CATALOG_OPENROUTER, "anthropic/claude-sonnet-4.5", "Anthropic: Claude Sonnet 4.5",
            "openai-chat",
            contextWindow = 1_000_000, maxOutput = 64_000,
            supportsThinking = true, supportsImage = true, thinkingLevelMap = LOW_HIGH
        ),
        entry(
            CATALOG_OPENROUTER, "deepseek/deepseek-chat", "DeepSeek: DeepSeek V3", "openai-chat",
            contextWindow = 163_840, maxOutput = 16_384,
            supportsThinking = false, supportsImage = false
        )
    )

    private val ALL = mapOf(
        CATALOG_DEEPSEEK to listOf(DEEPSEEK_FLASH, DEEPSEEK_V4_PRO),
        CATALOG_OPENAI to OPENAI_MODELS,
        CATALOG_ANTHROPIC to ANTHROPIC_MODELS,
        CATALOG_GOOGLE to GOOGLE_MODELS,
        CATALOG_MOONSHOT to MOONSHOT_MODELS,
        CATALOG_ZAI to ZAI_MODELS,
        CATALOG_MINIMAX to MINIMAX_MODELS,
        CATALOG_XAI to XAI_MODELS,
        CATALOG_GROQ to GROQ_MODELS,
        CATALOG_OPENROUTER to OPENROUTER_MODELS
    )

    fun capabilityOf(
        catalogId: String?,
        modelId: String?,
        fallback: ModelCapability? = null
    ): ModelCapability {
        if (catalogId.isNullOrEmpty() || modelId.isNullOrEmpty()) return fallback ?: unknown(modelId)
        val models = ALL[catalogId] ?: return fallback ?: unknown(modelId)
        return models.firstOrNull { it.modelId == modelId } ?: fallback ?: unknown(modelId)
    }

    fun capabilityOfProvider(providerId: String, modelId: String?): ModelCapability {
        return capabilityOf(providerId, modelId, fallback = null)
    }

    fun modelsOf(providerId: String): List<ModelCapability> {
        return ALL[providerId] ?: emptyList()
    }

    fun displayName(modelId: String): String {
        for ((_, models) in ALL) {
            models.firstOrNull { it.modelId == modelId }?.let { return it.displayName }
        }
        return modelId
    }

    /**
     * 未登记模型的兜底能力：协议按 OpenAI 兼容、图片按内联档计。
     *
     * 自定义通道一律走内联 base64，因此这里必须带上内联预算；否则「不加预算」会被
     * 发送侧读成「不限」，图片永远不卸载。
     */
    private fun unknown(modelId: String?): ModelCapability = ModelCapability(
        modelId = modelId.orEmpty(),
        displayName = modelId.orEmpty(),
        catalogId = "",
        inputLimits = InputLimits(images = DEFAULT_INLINE_IMAGE_LIMITS)
    )

    // ---- 便捷常量（供全局替换 ApiDefaults 用；未来从各 provider capability 驱动） ----

    /** 默认上下文窗口，兼容所有 Provider 未登记时的回退。 */
    const val DEFAULT_CONTEXT_WINDOW = 1_048_576

    /** DeepSeek 官方默认端点。 */
    const val DEFAULT_BASE_URL = "https://api.deepseek.com"

    /** DeepSeek 官方默认模型。 */
    const val DEFAULT_MODEL_ID = "deepseek-flash"

    /** 思考强度的合法取值（DeepSeek 官方支持 low / high / max）。 */
    val VALID_EFFORTS: List<String> = listOf("low", "high", "max")

    /** 默认思考强度（high）。 */
    const val DEFAULT_EFFORT = "high"

    /** Web 检索端点（走 DeepSeek 官方 Anthropic 兼容）。 */
    const val SEARCH_BASE_URL = "https://api.deepseek.com/anthropic/v1"
    const val SEARCH_MODEL = "deepseek-v4-flash"

    /**
     * 统一思考档位的固定显示顺序（不单独存在 xhigh）。
     *
     * 模型页的「推理等级多选」与目录解析共用这一份顺序，避免两处各写一套。
     */
    val THINKING_LEVEL_ORDER: List<String> =
        listOf("off", "minimal", "low", "medium", "high", "max")

    /** 目录公开的思考档位：`thinkingLevelMap` 里值为非 null 的键，按固定顺序。 */
    fun catalogThinkingLevels(capability: ModelCapability): List<String> {
        if (!capability.supportsThinking) return emptyList()
        return THINKING_LEVEL_ORDER.filter { capability.thinkingLevelMap[it] != null }
    }

    // ---- 模型级能力查询（目录默认值 + 用户覆盖） ----

    /**
     * 上下文窗口：用户覆盖（>0）优先，其次目录，最后回落 [DEFAULT_CONTEXT_WINDOW]。
     */
    fun contextWindowOf(provider: ProviderConfig?, modelId: String?): Int {
        val userWindow = if (provider != null && modelId != null) {
            provider.modelCaps[modelId]?.contextWindow
        } else null
        if (userWindow != null && userWindow > 0) return userWindow
        val catalogId = provider?.catalogId ?: provider?.id
        val fromCatalog = capabilityOf(catalogId, modelId).contextWindow
        return if (fromCatalog > 0) fromCatalog else DEFAULT_CONTEXT_WINDOW
    }

    /**
     * 单次最大输出：用户覆盖（>0）优先，其次目录；0 表示未知（界面显示「—」）。
     */
    fun maxOutputOf(provider: ProviderConfig?, modelId: String?): Int {
        val userMax = if (provider != null && modelId != null) {
            provider.modelCaps[modelId]?.maxOutput
        } else null
        if (userMax != null && userMax > 0) return userMax
        val catalogId = provider?.catalogId ?: provider?.id
        return capabilityOf(catalogId, modelId).maxOutput
    }

    /**
     * 该模型公布的思考档位：用户覆盖非空即用；否则取目录映射。
     * 模型不声明思考能力（或无映射）时返回空。
     */
    fun thinkingLevelsOf(provider: ProviderConfig?, modelId: String?): List<String> {
        val userLevels = if (provider != null && modelId != null) {
            provider.modelCaps[modelId]?.thinkingLevels
        } else null
        if (userLevels != null && userLevels.isNotEmpty()) {
            return THINKING_LEVEL_ORDER.filter { it in userLevels } +
                userLevels.filter { it !in THINKING_LEVEL_ORDER }.distinct()
        }
        val catalogId = provider?.catalogId ?: provider?.id
        return catalogThinkingLevels(capabilityOf(catalogId, modelId))
    }

    // ---- 协议与端点 ----

    /** Messages 协议相对根地址的路径后缀。 */
    fun messagesBaseSuffix(catalogId: String?): String = when (catalogId) {
        CATALOG_DEEPSEEK -> "/anthropic"
        else -> ""
    }

    // ---- 余额接口 ----

    /**
     * 该 provider 的余额查询路径（相对 baseUrl）；null = 本版本还不支持余额查询。
     *
     * 对齐 DSH 的分工：pi-ai 只做目录与协议，余额属于各 provider 的附加能力，
     * 需要按 provider 单独登记。新增 provider 余额支持时，在此加一行并实现解析。
     */
    fun balancePath(providerId: String): String? = when (providerId) {
        CATALOG_DEEPSEEK -> "/user/balance"   // DeepSeek: GET {baseUrl}/user/balance
        else -> null
    }
}
