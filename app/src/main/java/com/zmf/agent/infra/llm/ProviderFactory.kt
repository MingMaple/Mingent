package com.zmf.agent.infra.llm

import android.content.Context
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * ProviderConfig → LlmProvider 的路由工厂。按 protocol 字段分发到具体协议实现。
 *
 * 新增一家 provider 的协议支持，只需：
 * 1. 在 `protocol` 字段里登记新协议类型（如 "anthropic-messages"）
 * 2. 新增一个 Provider 实现类（AnthropicMessagesProvider）
 * 3. 在本工厂的 when 里加一个分支
 *
 * 目前只有 [PROTOCOL_OPENAI_CHAT] 与 [PROTOCOL_ANTHROPIC_MESSAGES] 两个引擎；
 * 其余协议一律返回明确失败的实现，不再静默回退成 OpenAI 兼容。
 */
object ProviderFactory {

    const val PROTOCOL_OPENAI_CHAT = "openai-chat"
    const val PROTOCOL_ANTHROPIC_MESSAGES = "anthropic-messages"

    /** 当前版本是否实现了该协议；模型页与工厂共用这一处判断。 */
    fun isProtocolSupported(protocol: String): Boolean =
        protocol == PROTOCOL_OPENAI_CHAT || protocol == PROTOCOL_ANTHROPIC_MESSAGES

    fun create(config: ProviderConfig, context: Context? = null): LlmProvider {
        // 仅内置 DeepSeek 允许回退至官方端点；其他厂商的空地址由 provider 明确报错
        val base = config.baseUrl.trim().trimEnd('/').ifBlank {
            if (config.id == ProviderStore.DEEPSEEK_ID) ProviderCatalog.DEFAULT_BASE_URL else ""
        }
        val key = config.apiKey.trim()
        val catalogId = config.catalogId ?: config.id
        return when (config.protocol) {
            PROTOCOL_ANTHROPIC_MESSAGES ->
                AnthropicMessagesProvider(
                    key, base, ProviderCatalog.messagesBaseSuffix(catalogId), catalogId, context,
                    // 让模型行里填写的「最大输出」生效；未覆盖时与目录值一致
                    maxOutputResolver = { modelId -> ProviderCatalog.maxOutputOf(config, modelId) }
                )

            PROTOCOL_OPENAI_CHAT -> OpenAiChatProvider(key, base)

            // 历史配置里可能存着尚未实现的协议：不发起任何请求，直接给出明确失败
            else -> UnsupportedProtocolProvider(config.protocol)
        }
    }

    /**
     * 便捷入口：从 Context 取当前 provider 配置，再创建 LlmProvider。
     * 供现有代码替换 `DeepSeekProvider(...)` 硬编码时使用。
     */
    fun current(context: Context): LlmProvider = create(ProviderStore.current(context), context)
}

/** 协议未实现时的占位实现：流一开就报错，不落任何网络请求。 */
private class UnsupportedProtocolProvider(private val protocol: String) : LlmProvider {
    override fun stream(request: ChatRequest): Flow<LlmEvent> = flow {
        emit(
            LlmEvent.Failed(
                code = -1,
                message = "当前模型提供商的协议不受支持：" + protocol,
                failureCode = LlmFailureCodes.CONFIG
            )
        )
    }
}
