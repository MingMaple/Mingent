package com.zmf.agent.infra.llm

import com.zmf.agent.core.log.FileLog
import com.zmf.agent.core.model.ChatMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

/**
 * OpenAI 兼容端点的流式实现（/chat/completions + SSE）。
 *
 * 所有走 OpenAI chat completions 协议的 provider 共用这个类：
 * baseUrl / apiKey 由调用方按 ProviderConfig 传入，本类只负责协议本身。
 *
 * 关键约束：请求若带 tools，历史里每条 assistant 消息都必须回传 reasoning_content，
 * 否则服务端直接 400。见 https://api-docs.deepseek.com/zh-cn/guides/thinking_mode
 */
class OpenAiChatProvider(
    private val apiKey: String,
    private val baseUrl: String
) : LlmProvider {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    override fun stream(request: ChatRequest): Flow<LlmEvent> = flow {
        val base = baseUrl.trim().trimEnd('/')
        if (base.isEmpty()) {
            emit(LlmEvent.Failed(-1, "当前提供商还没有填写接口地址，请在设置 → 模型里补上", LlmFailureCodes.CONFIG))
            return@flow
        }
        if (apiKey.isBlank()) {
            emit(LlmEvent.Failed(-1, "当前提供商还没有配置 API 密钥，请到设置 → 模型里填写", LlmFailureCodes.CONFIG))
            return@flow
        }

        val httpRequest = try {
            Request.Builder()
                .url(base + "/chat/completions")
                .header("Authorization", "Bearer " + apiKey)
                .header("Accept", "text/event-stream")
                .post(buildRequestJson(request).toString().toRequestBody(JSON))
                .build()
        } catch (e: Exception) {
            emit(LlmEvent.Failed(-1, "接口地址不正确，请在设置 → 模型里检查地址是否以 https:// 开头", LlmFailureCodes.CONFIG))
            return@flow
        }

        val call = client.newCall(httpRequest)
        val cancelHook = CoroutineScope(currentCoroutineContext()).launch {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    val text = response.body?.string().orEmpty()
                    emit(
                        LlmEvent.Failed(
                            response.code,
                            text.take(2000),
                            LlmFailureCodes.classify(response.code, text),
                            LlmFailureCodes.retryAfterMillis(response.header("Retry-After"))
                        )
                    )
                    return@use
                }
                val source = response.body?.source()
                if (source == null) {
                    emit(LlmEvent.Failed(-1, "服务端没有返回内容，请稍后重试", LlmFailureCodes.EMPTY_RESPONSE))
                    return@use
                }
                var finishReason: String? = null
                var promptTokens = 0
                var completionTokens = 0
                var cachedTokens = 0
                var cacheReported = false
                var cacheWriteTokens: Int? = null
                var reasoningTokens: Int? = null
                var promptIncludesCache = true

                while (!source.exhausted()) {
                    val line = source.readUtf8Line() ?: break
                    if (line.isEmpty() || !line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data == "[DONE]") break

                    val chunk = runCatching { JSONObject(data) }.getOrNull() ?: continue

                    chunk.optJSONObject("usage")?.let { usage ->
                        promptTokens = usage.optInt("prompt_tokens", promptTokens)
                        completionTokens = usage.optInt("completion_tokens", completionTokens)

                        val anthropicRead = usage.optIntOrNull("cache_read_input_tokens")
                        val anthropicWrite = usage.optIntOrNull("cache_creation_input_tokens")
                        if (anthropicRead != null || anthropicWrite != null) {
                            cachedTokens = anthropicRead ?: 0
                            cacheReported = anthropicRead != null
                            cacheWriteTokens = anthropicWrite
                            promptIncludesCache = false
                        }
                        if (usage.has("prompt_cache_hit_tokens")) {
                            cachedTokens = usage.optInt("prompt_cache_hit_tokens", 0)
                            cacheReported = true
                            promptIncludesCache = true
                        }
                        val details = usage.optJSONObject("prompt_tokens_details")
                        if (details != null) {
                            if (!cacheReported && details.has("cached_tokens")) {
                                cachedTokens = details.optInt("cached_tokens", 0)
                                cacheReported = true
                                promptIncludesCache = true
                            }
                            if (cacheWriteTokens == null) cacheWriteTokens = details.optIntOrNull("cache_creation_tokens")
                        }
                        val completionDetails = usage.optJSONObject("completion_tokens_details")
                        reasoningTokens = completionDetails?.optIntOrNull("reasoning_tokens")
                            ?: usage.optIntOrNull("reasoning_tokens")
                    }

                    val choices = chunk.optJSONArray("choices") ?: continue
                    if (choices.length() == 0) continue
                    val choice = choices.getJSONObject(0)
                    if (!choice.isNull("finish_reason")) finishReason = choice.optString("finish_reason")
                    val delta = choice.optJSONObject("delta") ?: continue

                    if (!delta.isNull("reasoning_content")) {
                        val r = delta.optString("reasoning_content", "")
                        if (r.isNotEmpty()) emit(LlmEvent.ReasoningDelta(r))
                    }
                    if (!delta.isNull("content")) {
                        val c = delta.optString("content", "")
                        if (c.isNotEmpty()) emit(LlmEvent.ContentDelta(c))
                    }

                    delta.optJSONArray("tool_calls")?.let { calls ->
                        for (i in 0 until calls.length()) {
                            val callObj = calls.optJSONObject(i) ?: continue
                            val fn = callObj.optJSONObject("function")
                            emit(
                                LlmEvent.ToolCallDelta(
                                    index = callObj.optInt("index", i),
                                    id = callObj.optString("id", "").takeIf { it.isNotEmpty() },
                                    name = fn?.optString("name", "")?.takeIf { it.isNotEmpty() },
                                    argumentsDelta = fn?.optString("arguments", "")?.takeIf { it.isNotEmpty() }
                                )
                            )
                        }
                    }
                }
                emit(
                    LlmEvent.Finished(
                        finishReason = finishReason,
                        promptTokens = promptTokens,
                        completionTokens = completionTokens,
                        cachedTokens = cachedTokens,
                        cacheReported = cacheReported,
                        cacheWriteTokens = cacheWriteTokens,
                        reasoningTokens = reasoningTokens,
                        promptIncludesCache = promptIncludesCache
                    )
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            when {
                e is SocketTimeoutException -> {
                    FileLog.log("llm", "请求超时：" + READ_TIMEOUT_SECONDS + " 秒内没有收到任何数据")
                    emit(LlmEvent.Failed(-1, "请求超时，请检查网络后重试", LlmFailureCodes.TIMEOUT))
                }
                e is InterruptedIOException -> {
                    FileLog.log("llm", "请求超时：" + e.javaClass.simpleName)
                    emit(LlmEvent.Failed(-1, "请求超时：网络连接未在限定时间内完成", LlmFailureCodes.TIMEOUT))
                }
                else -> {
                    FileLog.log("llm", "请求失败：" + e.javaClass.simpleName + " / " + (e.message ?: ""))
                    emit(LlmEvent.Failed(-1, "请求失败，请检查网络连接后重试", LlmFailureCodes.TRANSPORT))
                }
            }
        } finally {
            cancelHook.cancel()
        }
    }.flowOn(Dispatchers.IO)

    private fun buildRequestJson(request: ChatRequest): JSONObject {
        val root = JSONObject()
        root.put("model", request.model)
        root.put("stream", true)
        root.put("stream_options", JSONObject().put("include_usage", true))
        root.put("thinking", JSONObject().put("type", if (request.thinking) "enabled" else "disabled"))
        if (request.thinking && !request.reasoningEffort.isNullOrBlank()) {
            root.put("reasoning_effort", request.reasoningEffort)
        }
        request.maxTokens?.takeIf { it > 0 }?.let { root.put("max_tokens", it) }

        val messages = JSONArray()
        for (m in request.messages) messages.put(toApiMessage(m))
        root.put("messages", messages)

        if (request.tools.isNotEmpty()) {
            val tools = JSONArray()
            for (t in request.tools) {
                tools.put(
                    JSONObject().put("type", "function").put(
                        "function",
                        JSONObject().put("name", t.name).put("description", t.description)
                            .put("parameters", JSONObject(t.parametersJson))
                    )
                )
            }
            root.put("tools", tools)
        }
        return root
    }

    private fun toApiMessage(m: ChatMessage): JSONObject {
        val obj = JSONObject().put("role", m.role)
        when (m.role) {
            "assistant" -> {
                obj.put("content", m.content)
                obj.put("reasoning_content", m.reasoningContent ?: "")
                if (m.toolCalls.isNotEmpty()) {
                    val calls = JSONArray()
                    for (call in m.toolCalls) {
                        calls.put(
                            JSONObject().put("id", call.id).put("type", "function").put(
                                "function",
                                JSONObject().put("name", call.name).put("arguments", call.arguments)
                            )
                        )
                    }
                    obj.put("tool_calls", calls)
                }
            }
            "tool" -> {
                obj.put("content", m.content)
                obj.put("tool_call_id", m.toolCallId ?: "")
            }
            else -> obj.put("content", contentOf(m))
        }
        return obj
    }

    private fun contentOf(m: ChatMessage): Any {
        if (m.imageDataUrls.isEmpty()) return m.content
        val parts = JSONArray()
        parts.put(JSONObject().put("type", "text").put("text", m.content))
        for (url in m.imageDataUrls) {
            parts.put(
                JSONObject().put("type", "image_url")
                    .put("image_url", JSONObject().put("url", url))
            )
        }
        return parts
    }

    private companion object {
        val JSON = "application/json; charset=utf-8".toMediaType()
        const val READ_TIMEOUT_SECONDS = 90L
    }
}

private fun JSONObject.optIntOrNull(key: String): Int? {
    if (!has(key) || isNull(key)) return null
    return optInt(key, 0)
}
