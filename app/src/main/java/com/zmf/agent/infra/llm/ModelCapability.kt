package com.zmf.agent.infra.llm

/**
 * 单个模型的能力元数据，严格对齐 DSH pi-ai 的 [model-schema.js]。
 *
 * 新增一个模型（不论哪家 provider）只需填这个 data class 的条目即可，
 * 上层所有对模型能力的查询（窗口分母、价格、是否支持图片/思考）都从此处读。
 */
data class ModelCapability(
    /** 接口上的 model id（如 "deepseek-flash"）。 */
    val modelId: String,
    /** 界面显示名（如 "DeepSeek V4.1 Flash"）。 */
    val displayName: String,

    // ---- 协议 & 路由 ----

    /** 协议类型：openai-chat / anthropic-messages / ... 预留未来扩展。 */
    val protocol: String = "openai-chat",
    /** 所属 provider 的 catalog id（与 ProviderStore 的 catalogId 对应）。 */
    val catalogId: String,

    // ---- 上下文 ----

    /** 上下文窗口（token 数）。设为 0 表示未知（界面显示 —）。 */
    val contextWindow: Int = 0,
    /** 单次请求最大输出 token。设为 0 表示未知。 */
    val maxOutput: Int = 0,
    /**
     * 是否用服务端返回的真实输入 tokens 校正上下文水位。
     * 目前只在 DeepSeek预设启用；其他模型没有该返回或口径不同，继续用分段估算。
     */
    val contextWaterFromUsage: Boolean = false,

    // ---- 模态 & 思考 ----

    /** 支持思考（reasoning / thinking）。 */
    val supportsThinking: Boolean = false,
    /** 支持图片输入。 */
    val supportsImage: Boolean = false,
    /**
     * 思考强度映射：key 是统一档位（off / minimal / low / medium / high / max），
     * value 是发送给 provider 的实际值，null 表示该档位不支持。
     * 例如 DeepSeek flash：{"off": null, "low": "low", "high": "high", "max": "max"}
     */
    val thinkingLevelMap: Map<String, String?> = emptyMap(),

    // ---- 价格（人民币 / 1M tokens） ----

    /** 输入价，0 表示未知。 */
    val costInputPerM: Double = 0.0,
    /** 输出价，0 表示未知。 */
    val costOutputPerM: Double = 0.0,
    /** 缓存读取价，null 表示这家 provider 不报缓存字段。 */
    val cacheReadPerM: Double? = null,
    /** 缓存写入价，null 表示不报。 */
    val cacheWritePerM: Double? = null,

    // ---- 输入限制 ----

    val inputLimits: InputLimits = InputLimits(),

    // ---- 兼容层能力位 ----

    val compatFlags: CompatFlags = CompatFlags()
)

/** 请求体大小与图片投影限制；全为 null 表示不强制。 */
data class InputLimits(
    /** 请求体最大字节数（序列化后）。 */
    val maxRequestBytes: Int? = null,
    val images: ImageLimits = ImageLimits()
)

data class ImageLimits(
    /** 图片投影上限；全部 null 表示不强制投影。 */
    val resize: ImageResize? = null,
    /** 单条 user 消息最大图片数；null = 不限。 */
    val maxPerMessage: Int? = null,
    /** 单次请求（整条 history）最大图片数；null = 不限。 */
    val maxPerRequest: Int? = null,
    /** 单次请求图片总量（投影后字节）；超出即从最旧前缀卸载。null = 不限。 */
    val requestBytes: Long? = null,
    /** 字节溢出时一次移除的字节量子（留下整块余量）；null = 不预留余量。 */
    val offloadByteQuantum: Long? = null,
    /** 数量溢出时一次移除的张数量子；null = 不预留余量。 */
    val offloadCountQuantum: Int? = null
)

data class ImageResize(
    val maxWidth: Int? = null,
    val maxHeight: Int? = null,
    /** base64 编码后的最大字节数。 */
    val maxBytes: Int? = null,
    val jpegQuality: Int? = null
)

/** 协议兼容层的细粒度能力位。 */
data class CompatFlags(
    /** 中间轮次插入 system 消息是否被协议支持（影响 PromptBuilder 的快照策略）。 */
    val supportsMidConvoSystemMessages: Boolean = false,
    /** 协议接受 developer 角色。 */
    val supportsDeveloperRole: Boolean = false,
    /** 思考格式：deepseek / openai / anthropic / null = 未知。 */
    val thinkingFormat: String? = null,
    /** 强制 JSON schema（strict mode）。 */
    val supportsStrictMode: Boolean = false,
    /** assistant 历史消息必须回传 reasoning_content 字段，否则服务端 400。 */
    val requiresReasoningContentOnAssistantMessages: Boolean = false,
    /** 该模型可走 Files API 引用图片（不走则一律内联 base64）。 */
    val supportsFilesApi: Boolean = false
)
