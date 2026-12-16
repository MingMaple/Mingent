package com.zmf.agent.core.text

import com.zmf.agent.core.model.ChatMessage

/**
 * 消息 token 的粗估口径：正文与推理按字符宽窄折算，工具调用按名称与参数折算。
 *
 * 会话侧车索引与界面上下文估算共用这一份实现，保证索引里的总数与逐条估算一致；
 * 估算不精确，只用于水位、压缩与展示。
 */
object TokenEstimate {

    /** 估算一段文本的 token 数：中文与全角字符约 1 字 1 token，其余约 4 字 1 token。 */
    fun text(text: String): Int {
        if (text.isEmpty()) return 0
        var wide = 0
        var narrow = 0
        for (ch in text) {
            val code = ch.code
            if (code in 0x2E80..0x9FFF || code in 0xF900..0xFAFF || code in 0xFF00..0xFFEF) wide++
            else narrow++
        }
        return wide + narrow / 4
    }

    /** 估算一条消息的 token 数：固定开销加正文、推理与工具调用。 */
    fun message(message: ChatMessage): Int {
        var tokens = 8
        tokens += text(message.content)
        message.reasoningContent?.let { tokens += text(it) }
        for (call in message.toolCalls) {
            tokens += text(call.name) + text(call.arguments)
        }
        return tokens
    }

    /** 角色归并：思考与其他系统消息不进入三段消息估算。 */
    fun roleCode(role: String): Char = when (role) {
        "user" -> 'u'
        "assistant" -> 'a'
        "tool" -> 't'
        else -> 'o'
    }
}
