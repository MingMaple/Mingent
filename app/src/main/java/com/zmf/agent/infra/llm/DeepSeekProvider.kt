package com.zmf.agent.infra.llm

/**
 * 旧名：DeepSeek 协议实现。现已统一为 OpenAI 兼容端点，保留此类仅为编译期兼容。
 * 新代码请用 [OpenAiChatProvider]。
 */
@Deprecated(
    message = "Use OpenAiChatProvider instead",
    replaceWith = ReplaceWith("OpenAiChatProvider", "com.zmf.agent.infra.llm.OpenAiChatProvider")
)
class DeepSeekProvider(
    apiKey: String,
    baseUrl: String = "https://api.deepseek.com"
) : LlmProvider by OpenAiChatProvider(apiKey, baseUrl)
