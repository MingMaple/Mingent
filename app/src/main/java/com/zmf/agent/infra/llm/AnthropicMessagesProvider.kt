package com.zmf.agent.infra.llm

import android.content.Context
import android.util.Base64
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
import java.io.File
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

/**
 * Anthropic Messages 协议的流式实现（`POST {base}/v1/messages` + SSE）。
 *
 * 对齐 DSH 的 `dsh-llm-deepseek`：DeepSeek 的原生入口是 `https://api.deepseek.com/anthropic`，
 * 与 OpenAI 兼容端点相比能拿到「历史内 system 更新」「思考块签名回放」等原生能力。
 *
 * 与 OpenAI 兼容实现的差异（都由协议决定，不是实现选择）：
 * - system 是顶层字段，不是 messages 里的一条；中途 system 更新以 `role=system` 插在 messages 内（DeepSeek 扩展）
 * - assistant 的思考以 `thinking` 块回放，工具调用是 `tool_use` 块，工具结果是 user 消息里的 `tool_result` 块
 * - `max_tokens` 必填
 * - usage 的 `input_tokens` **不含缓存**，缓存读写单列
 */
class AnthropicMessagesProvider(
    private val apiKey: String,
    private val baseUrl: String,
    /** 协议相对根的路径后缀（DeepSeek 为 "/anthropic"），由 ProviderCatalog 提供。 */
    private val basePathSuffix: String = "",
    /** 该 provider 的 catalog id，用于查模型能力（max_tokens 上限等）。 */
    private val catalogId: String? = null,
    /** Files API 索引需要落盘目录；为 null 时一律走内联 base64。 */
    private val filesContext: Context? = null,
    /**
     * 模型的最大输出解析器：由工厂注入，能读到用户覆盖（ProviderConfig.modelCaps）。
     * 默认返回 0，保持既有构造调用无需改动。
     */
    private val maxOutputResolver: (String) -> Int = { 0 }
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

        val root = apiRoot(base)
        // Files API 只看能力位：内置 DeepSeek 置 true，自定义 Anthropic 端点未必实现 /files（默认 false）
        val useFiles = filesEnabled(request.model)
        // 路径直传：调用方给了图片根目录，provider 自己按路径读文件（请求期不产生 base64）
        val pathImages = useFiles && request.imageRoot != null
        var images = resolveImages(request, root, useFiles, pathImages)
        images.fileIds?.takeIf { it.isNotEmpty() }?.let {
            FileLog.log("llm", "图片改用 Files 引用：" + it.size + " 张")
        }
        var retried = false

        // 当前尝试的 Call：取消钩子只取消在跑的那一个，重试时换新 Call
        var activeCall: okhttp3.Call? = null
        val cancelHook = CoroutineScope(currentCoroutineContext()).launch {
            try { awaitCancellation() } finally { activeCall?.cancel() }
        }
        try {
            while (true) {
                val httpRequest = try {
                    Request.Builder()
                        .url(root + "/messages")
                        .header("x-api-key", apiKey)
                        .header("anthropic-version", ANTHROPIC_VERSION)
                        .apply { if (images.fileIds?.isNotEmpty() == true) header("anthropic-beta", FILES_BETA) }
                        .header("content-type", "application/json")
                        .header("Accept", "text/event-stream")
                        .post(buildBody(request, images).toString().toRequestBody(JSON))
                        .build()
                } catch (e: Exception) {
                    emit(LlmEvent.Failed(-1, "接口地址不正确，请在设置 → 模型里检查地址是否以 https:// 开头", LlmFailureCodes.CONFIG))
                    return@flow
                }

                val call = client.newCall(httpRequest)
                activeCall = call
                var retry = false
                call.execute().use { response ->
                    if (!response.isSuccessful) {
                        val text = response.body?.string().orEmpty()
                        val usedIds = images.fileIds?.values
                        // 服务端明确拒绝了这批 file_id（过期 / 被删 / 换账号）：清掉映射并整体重传一次
                        if (!retried && usedIds != null && usedIds.any { it.isNotEmpty() && text.contains(it) }) {
                            retried = true
                            usedIds.forEach { id ->
                                filesContext?.let { DeepSeekFiles.invalidate(it, root, apiKey, id) }
                            }
                            FileLog.log("llm", "Files 引用被拒绝，重新上传后重试一次")
                            images = resolveImages(request, root, useFiles, pathImages)
                            retry = true
                            return@use
                        }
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

                    var stopReason: String? = null
                    var inputTokens = 0
                    var outputTokens = 0
                    var cacheRead: Int? = null
                    var cacheWrite: Int? = null
                    // Anthropic 的 content block 下标含思考/正文块，工具调用下标可能稀疏；
                    // 这里维护「协议块下标 → 本轮工具调用序号」，保证 ToolCallDelta 的下标连续。
                    val toolOrdinal = HashMap<Int, Int>()
                    var errorEmitted = false

                    while (!source.exhausted()) {
                        val line = source.readUtf8Line() ?: break
                        if (line.isEmpty() || !line.startsWith("data:")) continue
                        val data = line.removePrefix("data:").trim()
                        if (data.isEmpty() || data == "[DONE]") continue

                        val event = runCatching { JSONObject(data) }.getOrNull() ?: continue
                        when (event.optString("type")) {
                            "message_start" -> {
                                usageOf(event.optJSONObject("message")?.optJSONObject("usage"))?.let { u ->
                                    inputTokens = u.first
                                    outputTokens = u.second
                                    cacheRead = u.third
                                    cacheWrite = u.fourth
                                }
                            }

                            "content_block_start" -> {
                                val block = event.optJSONObject("content_block") ?: continue
                                val wireIndex = event.optInt("index", 0)
                                when (block.optString("type")) {
                                    "text" -> block.optString("text", "").takeIf { it.isNotEmpty() }
                                        ?.let { emit(LlmEvent.ContentDelta(it)) }

                                    "thinking" -> block.optString("thinking", "").takeIf { it.isNotEmpty() }
                                        ?.let { emit(LlmEvent.ReasoningDelta(it)) }

                                    "tool_use" -> {
                                        val ordinal = toolOrdinal.size
                                        toolOrdinal[wireIndex] = ordinal
                                        val initial = block.optJSONObject("input")
                                        emit(
                                            LlmEvent.ToolCallDelta(
                                                index = ordinal,
                                                id = block.optString("id", "").takeIf { it.isNotEmpty() },
                                                name = block.optString("name", "").takeIf { it.isNotEmpty() },
                                                argumentsDelta = initial?.takeIf { it.length() > 0 }?.toString()
                                            )
                                        )
                                    }
                                    else -> Unit
                                }
                            }

                            "content_block_delta" -> {
                                val delta = event.optJSONObject("delta") ?: continue
                                val wireIndex = event.optInt("index", 0)
                                when (delta.optString("type")) {
                                    "text_delta" -> delta.optString("text", "").takeIf { it.isNotEmpty() }
                                        ?.let { emit(LlmEvent.ContentDelta(it)) }

                                    "thinking_delta" -> delta.optString("thinking", "").takeIf { it.isNotEmpty() }
                                        ?.let { emit(LlmEvent.ReasoningDelta(it)) }

                                    "signature_delta" -> delta.optString("signature", "").takeIf { it.isNotEmpty() }
                                        ?.let { emit(LlmEvent.ReasoningSignature(it)) }

                                    "input_json_delta" -> {
                                        val ordinal = toolOrdinal[wireIndex] ?: continue
                                        delta.optString("partial_json", "").takeIf { it.isNotEmpty() }?.let {
                                            emit(LlmEvent.ToolCallDelta(index = ordinal, argumentsDelta = it))
                                        }
                                    }
                                }
                            }

                            "message_delta" -> {
                                event.optJSONObject("delta")?.optString("stop_reason", "")
                                    ?.takeIf { it.isNotEmpty() }?.let { stopReason = it }
                                usageOf(event.optJSONObject("usage"))?.let { u ->
                                    outputTokens = u.second
                                    cacheRead = u.third ?: cacheRead
                                    cacheWrite = u.fourth ?: cacheWrite
                                }
                            }

                            "message_stop" -> {
                                emit(
                                    LlmEvent.Finished(
                                        finishReason = when (stopReason) {
                                            "tool_use" -> "tool_calls"
                                            "max_tokens" -> "length"
                                            "end_turn", "stop_sequence" -> "stop"
                                            else -> stopReason
                                        },
                                        promptTokens = inputTokens,
                                        completionTokens = outputTokens,
                                        cachedTokens = cacheRead ?: 0,
                                        cacheReported = cacheRead != null,
                                        cacheWriteTokens = cacheWrite,
                                        reasoningTokens = null,
                                        // Anthropic 口径：input_tokens 只是未缓存部分，缓存读写另计
                                        promptIncludesCache = false
                                    )
                                )
                            }

                            "error" -> {
                                errorEmitted = true
                                val message = event.optJSONObject("error")?.optString("message", "")
                                    .orEmpty().ifEmpty { "模型服务返回错误" }
                                emit(
                                    LlmEvent.Failed(
                                        -1,
                                        message,
                                        LlmFailureCodes.classify(0, message)
                                    )
                                )
                            }
                        }
                    }
                    if (!errorEmitted && stopReason == null) {
                        // 流被对端直接关闭且没有任何收尾事件：按空响应处理，交给上层重试
                        emit(LlmEvent.Failed(-1, "服务端提前结束了响应，请稍后重试", LlmFailureCodes.EMPTY_RESPONSE))
                    }
                }
                if (!retry) return@flow
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            when {
                e is SocketTimeoutException -> {
                    FileLog.log("llm", "Messages 请求超时：" + READ_TIMEOUT_SECONDS + " 秒内没有收到任何数据")
                    emit(LlmEvent.Failed(-1, "请求超时，请检查网络后重试", LlmFailureCodes.TIMEOUT))
                }
                e is InterruptedIOException -> {
                    FileLog.log("llm", "Messages 请求超时：" + e.javaClass.simpleName)
                    emit(LlmEvent.Failed(-1, "请求超时：网络连接未在限定时间内完成", LlmFailureCodes.TIMEOUT))
                }
                else -> {
                    FileLog.log("llm", "Messages 请求失败：" + e.javaClass.simpleName + " / " + (e.message ?: ""))
                    emit(LlmEvent.Failed(-1, "请求失败，请检查网络连接后重试", LlmFailureCodes.TRANSPORT))
                }
            }
        } finally {
            cancelHook.cancel()
        }
    }.flowOn(Dispatchers.IO)

    // ---- 请求体 ----

    /** Messages 资源根：显式 `/v1` 结尾直接使用，否则补协议后缀再补 `/v1`。 */
    private fun apiRoot(base: String): String {
        if (base.endsWith("/v1")) return base
        val withSuffix = if (basePathSuffix.isNotEmpty() && !base.endsWith(basePathSuffix)) {
            base + basePathSuffix
        } else base
        return withSuffix + "/v1"
    }

    /**
     * 该路由对指定模型是否支持「历史内 system 更新」（DeepSeek 内置目录为 true）。
     *
     * 判定与 [serializeMessages] 的历史内 system 分支同源：只看模型能力位，不因地址是否官方而放宽。
     * 供 AgentLoop 决定稳定层文本变化时是替换位置 0 还是在历史之后追加一条新 system。
     */
    fun supportsMidConvoSystemMessages(model: String): Boolean =
        ProviderCatalog.capabilityOf(catalogId, model).compatFlags.supportsMidConvoSystemMessages

    /**
     * 本路由是否走 Files 的「路径直传」：需要落盘目录 + 模型能力位。
     *
     * 与 [stream] 里的 `useFiles` 抽自同一判定，避免「循环那边挂 base64、这边却按路径读」的漂移；
     * AgentLoop 据此决定请求视图挂不挂 base64。
     */
    fun usesFileImages(model: String): Boolean = filesEnabled(model)

    /** Files 通道的单一判定：落盘目录存在且模型能力位为真。 */
    private fun filesEnabled(model: String): Boolean =
        filesContext != null &&
            ProviderCatalog.capabilityOf(catalogId, model).compatFlags.supportsFilesApi

    /**
     * 一次请求的图片解析结果。
     *
     * [byPath] 为真表示走「路径直传」：优先用 [fileIds]，回退时用 [inlineByPath]（按路径运行时编码）；
     * 为假表示内联通道，[fileIds] 是 dataUrl → file_id 的映射（可为 null = 内联 base64）。
     */
    private class ResolvedImages(
        val byPath: Boolean,
        val fileIds: Map<String, String>? = null,
        val inlineByPath: Map<String, String> = emptyMap()
    )

    /**
     * 解析本请求的图片引用：路径直传优先，失败整份回退内联。
     *
     * 路径直传时**没有预编码的 base64**，所以回退必须在 provider 内按 [ChatRequest.imageRoot] 重新读文件编码；
     * 这是异常路径，允许一次性峰值（正常路径的峰值只有单张图片）。
     */
    private fun resolveImages(
        request: ChatRequest,
        root: String,
        useFiles: Boolean,
        byPath: Boolean
    ): ResolvedImages {
        if (!useFiles) return ResolvedImages(byPath = false)
        if (!byPath) {
            return ResolvedImages(byPath = false, fileIds = resolveFileIdsFromDataUrls(request.messages, root))
        }
        val imageRoot = request.imageRoot ?: return ResolvedImages(byPath = false)
        val ids = resolveFileIdsByPaths(request.messages, imageRoot, root)
        if (ids != null) return ResolvedImages(byPath = true, fileIds = ids)
        // 上传失败：按路径重新读文件编码。读不到的图不入 map，序列化时跳过并记日志，不把整轮打断。
        val inline = encodeInlineByPaths(request.messages, imageRoot)
        FileLog.log(
            "files",
            "本份退回内联 base64（运行时编码 " + inline.size + "/" + imagePaths(request.messages).size + " 张）"
        )
        return ResolvedImages(byPath = true, fileIds = null, inlineByPath = inline)
    }

    /**
     * 内联通道：把历史里的 dataUrl 全部换成 Files 引用。
     *
     * 全有或全无：任意一张上传失败就整份回退内联 base64（与 DSH 的 FileResolutionFailure 一致），
     * 避免同一次请求里一半 file_id 一半 base64 的混合状态。回退时记一行 `[files]` 日志：
     * 这条路径此前完全静默，逐轮抖动时无法从日志判断「本轮前缀为什么在中间断了」。
     */
    private fun resolveFileIdsFromDataUrls(messages: List<ChatMessage>, root: String): Map<String, String>? {
        val context = filesContext ?: return null
        val urls = messages.flatMap { it.imageDataUrls }.distinct()
        if (urls.isEmpty()) return null
        val result = HashMap<String, String>()
        for ((index, url) in urls.withIndex()) {
            val parsed = parseDataUrl(url) ?: return fallbackToInline(urls.size, index, "图片数据无法解析")
            val bytes = runCatching { Base64.decode(parsed.second, Base64.DEFAULT) }.getOrNull()
                ?: return fallbackToInline(urls.size, index, "图片数据无法解析")
            val fileId = DeepSeekFiles.ensureUploaded(context, root, apiKey, bytes, parsed.first)
                ?: return fallbackToInline(urls.size, index, "未知（上传未成功，详见同轮 [files] 上传失败日志）")
            result[url] = fileId
        }
        return result
    }

    /**
     * Files 通道：按消息里的图片**相对路径**逐张读文件上传，只保留 `路径 → file_id`。
     *
     * 逐张读、上传后立即丢弃字节：内存峰值只有单张图片，不随历史图片数量增长。
     * 已卸载（`imageOffload`）的图片直接跳过——它们不再随请求传输，只留占位文本。
     * 任一张失败返回 null（全有或全无），由调用方改走运行时编码的内联回退。
     */
    private fun resolveFileIdsByPaths(
        messages: List<ChatMessage>,
        imageRoot: String,
        root: String
    ): Map<String, String>? {
        val context = filesContext ?: return null
        val paths = imagePaths(messages)
        if (paths.isEmpty()) return emptyMap()
        val result = HashMap<String, String>()
        for ((index, rel) in paths.withIndex()) {
            val bytes = runCatching { imageFile(imageRoot, rel).readBytes() }.getOrNull()
                ?: return fallbackToInline(paths.size, index, "读取图片文件失败", rel)
            val fileId = DeepSeekFiles.ensureUploaded(context, root, apiKey, bytes, mediaTypeOf(rel))
                ?: return fallbackToInline(
                    paths.size, index,
                    "未知（上传未成功，详见同轮 [files] 上传失败日志）", rel
                )
            result[rel] = fileId
        }
        return result
    }

    /** 回退路径：按路径重新读文件并编码成 data URL。读不到的图不入 map，序列化时跳过并记日志。 */
    private fun encodeInlineByPaths(messages: List<ChatMessage>, imageRoot: String): Map<String, String> {
        val out = HashMap<String, String>()
        for (rel in imagePaths(messages)) {
            val bytes = runCatching { imageFile(imageRoot, rel).readBytes() }.getOrNull()
            if (bytes == null || bytes.isEmpty()) {
                FileLog.log("files", "回退内联时读取图片失败，本轮跳过：" + rel)
                continue
            }
            out[rel] = "data:" + mediaTypeOf(rel) + ";base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
        }
        return out
    }

    /** 图片多为工作区相对路径；绝对路径（工具在区外产出时回退）直接使用，不能拿根目录再拼一次。 */
    private fun imageFile(imageRoot: String, rel: String): File {
        val direct = File(rel)
        return if (direct.isAbsolute) direct else File(imageRoot, rel)
    }

    /** 本请求真正要发送的图片：user 消息里未被卸载的路径，按首次出现顺序去重。 */
    private fun imagePaths(messages: List<ChatMessage>): List<String> {
        val paths = LinkedHashSet<String>()
        for (m in messages) {
            if (m.role != "user") continue
            for (rel in m.images) {
                if (rel in m.imageOffload) continue
                paths.add(rel)
            }
        }
        return paths.toList()
    }

    /**
     * 按扩展名推媒体类型，与工作区落盘规则（ChatParts.imageMimeOf）一致。
     *
     * 不复用那里的实现：infra 层不能反向依赖 feature 层；规则保持同文，漂移由编译期之外的约定承担。
     */
    private fun mediaTypeOf(rel: String): String =
        when (rel.substringAfterLast('.', "").lowercase()) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "heic", "heif" -> "image/heic"
            else -> "image/jpeg"
        }

    /**
     * Files 引用失败时的整份回退：返回 null 让调用方改走内联 base64，并记一行回退日志。
     *
     * 原因只分类本类能观察到的部分（数据无法解析 / 文件读不到 / 上传未成功）；上传失败的具体原因
     * （配额 / 网络 / 超时）由 [DeepSeekFiles] 自己记在 `[files]` 日志里，此处不重复猜测。
     */
    private fun fallbackToInline(
        total: Int,
        index: Int,
        reason: String,
        path: String? = null
    ): Map<String, String>? {
        FileLog.log(
            "files",
            "图片改用 Files 引用失败：第 " + (index + 1) + "/" + total + " 张" +
                (if (path != null) "（" + path + "）" else "") +
                "（原因：" + reason + "），本份请求 " + total + " 张图全部退回内联 base64"
        )
        return null
    }

    private fun buildBody(request: ChatRequest, images: ResolvedImages): JSONObject {
        val effort = when {
            !request.thinking -> "off"
            request.reasoningEffort.isNullOrBlank() -> "high"
            else -> request.reasoningEffort
        }
        // 取值顺序：调用方显式指定（如摘要）→ 用户覆盖/目录默认（工厂注入）→ 目录兜底 → 8192
        val maxTokens = request.maxTokens?.takeIf { it > 0 }
            ?: maxOutputResolver(request.model).takeIf { it > 0 }
            ?: ProviderCatalog.capabilityOf(catalogId, request.model).maxOutput.takeIf { it > 0 }
            ?: 8192

        val root = JSONObject()
        root.put("model", request.model)
        root.put("stream", true)
        root.put("max_tokens", maxTokens)
        root.put("thinking", JSONObject().put("type", if (effort == "off") "disabled" else "enabled"))
        if (effort != "off") root.put("output_config", JSONObject().put("effort", effort))

        val (messages, system) = serializeMessages(request.messages, images)
        if (system.isNotEmpty()) root.put("system", system)
        root.put("messages", messages)

        if (request.tools.isNotEmpty()) {
            val tools = JSONArray()
            for (t in request.tools) {
                tools.put(
                    JSONObject()
                        .put("name", t.name)
                        .put("description", t.description)
                        .put("input_schema", JSONObject(t.parametersJson))
                )
            }
            root.put("tools", tools)
        }
        return root
    }

    /**
     * ChatMessage 历史 → Messages 协议。
     *
     * 规则（与 DSH 的 serialize 同构）：
     * - 首条 system 提到顶层 `system`；其后的 system 以 in-history 形式插回原位
     * - tool 消息折成 user 消息里的 `tool_result` 块，且排在正文块之前
     * - 相邻同角色消息合并成一条，content 块按顺序拼接
     * - [images] 为路径直传时，按 `images` 路径输出 `{type:"file", file_id}`（失败回退时改内联 base64）；
     *   否则沿用 `imageDataUrls`，能换成 file_id 就换，换不了就内联 base64
     */
    private fun serializeMessages(
        history: List<ChatMessage>,
        images: ResolvedImages
    ): Pair<JSONArray, String> {
        val out = JSONArray()
        var historySystem: String? = null

        fun append(role: String, blocks: JSONArray) {
            if (blocks.length() == 0) return
            val last = if (out.length() > 0) out.optJSONObject(out.length() - 1) else null
            if (last != null && last.optString("role") == role) {
                val merged = last.optJSONArray("content") ?: JSONArray()
                for (i in 0 until blocks.length()) merged.put(blocks.opt(i))
                last.put("content", merged)
            } else {
                out.put(JSONObject().put("role", role).put("content", blocks))
            }
        }

        for (m in history) {
            when (m.role) {
                "system" -> {
                    val text = m.content.trim()
                    if (text.isEmpty()) continue
                    if (out.length() == 0) {
                        historySystem = if (historySystem == null) text else historySystem + "\n\n" + text
                    } else {
                        // DeepSeek 扩展：历史内的 system 更新，原样插在当前位置
                        out.put(
                            JSONObject().put("role", "system").put(
                                "content",
                                JSONArray().put(JSONObject().put("type", "text").put("text", text))
                            )
                        )
                    }
                }

                "assistant" -> {
                    val blocks = JSONArray()
                    val reasoning = m.reasoningContent
                    if (!reasoning.isNullOrEmpty()) {
                        val thinking = JSONObject().put("type", "thinking").put("thinking", reasoning)
                        m.reasoningSignature?.takeIf { it.isNotEmpty() }
                            ?.let { thinking.put("signature", it) }
                        blocks.put(thinking)
                    }
                    if (m.content.isNotEmpty()) {
                        blocks.put(JSONObject().put("type", "text").put("text", m.content))
                    }
                    for (call in m.toolCalls) {
                        val input = runCatching { JSONObject(call.arguments.ifBlank { "{}" }) }
                            .getOrElse { JSONObject() }
                        blocks.put(
                            JSONObject().put("type", "tool_use")
                                .put("id", call.id)
                                .put("name", call.name)
                                .put("input", input)
                        )
                    }
                    append("assistant", blocks)
                }

                "tool" -> {
                    val blocks = JSONArray()
                    blocks.put(
                        JSONObject().put("type", "tool_result")
                            .put("tool_use_id", m.toolCallId.orEmpty())
                            .put(
                                "content",
                                JSONArray().put(JSONObject().put("type", "text").put("text", m.content))
                            )
                            .put("is_error", m.toolOk == false)
                    )
                    append("user", blocks)
                }

                else -> {
                    val blocks = JSONArray()
                    if (m.content.isNotEmpty()) {
                        blocks.put(JSONObject().put("type", "text").put("text", m.content))
                    }
                    if (images.byPath) {
                        // 路径直传：按消息里的相对路径输出，顺序即用户附加顺序。
                        // 已卸载的图不发送（占位文本已在正文里）；没有 file_id 也没有回退数据的图
                        // 跳过并记日志——宁可少一张，也不能把整轮请求打断。
                        for (rel in m.images) {
                            if (rel in m.imageOffload) continue
                            val fileId = images.fileIds?.get(rel)
                            if (fileId != null) {
                                blocks.put(
                                    JSONObject().put("type", "image").put(
                                        "source",
                                        JSONObject().put("type", "file").put("file_id", fileId)
                                    )
                                )
                                continue
                            }
                            val dataUrl = images.inlineByPath[rel]
                            val parsed = dataUrl?.let { parseDataUrl(it) }
                            if (parsed == null) {
                                FileLog.log("files", "图片既无 file_id 也无回退数据，本轮跳过：" + rel)
                                continue
                            }
                            blocks.put(
                                JSONObject().put("type", "image").put(
                                    "source",
                                    JSONObject().put("type", "base64")
                                        .put("media_type", parsed.first)
                                        .put("data", parsed.second)
                                )
                            )
                        }
                    } else {
                        for (url in m.imageDataUrls) {
                            val fileId = images.fileIds?.get(url)
                            if (fileId != null) {
                                blocks.put(
                                    JSONObject().put("type", "image").put(
                                        "source",
                                        JSONObject().put("type", "file").put("file_id", fileId)
                                    )
                                )
                                continue
                            }
                            val parsed = parseDataUrl(url) ?: continue
                            blocks.put(
                                JSONObject().put("type", "image").put(
                                    "source",
                                    JSONObject().put("type", "base64")
                                        .put("media_type", parsed.first)
                                        .put("data", parsed.second)
                                )
                            )
                        }
                    }
                    append("user", blocks)
                }
            }
        }

        // tool_result 必须排在同一条 user 消息的最前（协议要求）
        for (i in 0 until out.length()) {
            val msg = out.optJSONObject(i) ?: continue
            if (msg.optString("role") != "user") continue
            val content = msg.optJSONArray("content") ?: continue
            val results = JSONArray()
            val others = JSONArray()
            for (j in 0 until content.length()) {
                val block = content.optJSONObject(j) ?: continue
                if (block.optString("type") == "tool_result") results.put(block) else others.put(block)
            }
            if (results.length() > 0) {
                for (j in 0 until others.length()) results.put(others.opt(j))
                msg.put("content", results)
            }
        }

        val system = historySystem.orEmpty()
        return out to system
    }

    /** `data:image/png;base64,xxxx` → (mediaType, base64)。解析不了返回 null（跳过该图）。 */
    private fun parseDataUrl(url: String): Pair<String, String>? {
        if (!url.startsWith("data:")) return null
        val comma = url.indexOf(',')
        if (comma <= 5) return null
        val header = url.substring(5, comma)
        val payload = url.substring(comma + 1)
        if (!header.endsWith(";base64")) return null
        val mediaType = header.removeSuffix(";base64").ifEmpty { "image/jpeg" }
        return mediaType to payload
    }

    /** usage（谁先到就用谁的值）→ (input, output, cacheRead, cacheWrite)。 */
    private fun usageOf(usage: JSONObject?): Quadruple? {
        if (usage == null) return null
        return Quadruple(
            usage.optInt("input_tokens", 0),
            usage.optInt("output_tokens", 0),
            usage.optIntOrNull("cache_read_input_tokens"),
            usage.optIntOrNull("cache_creation_input_tokens")
        )
    }

    private data class Quadruple(
        val first: Int,
        val second: Int,
        val third: Int?,
        val fourth: Int?
    )

    private companion object {
        val JSON = "application/json; charset=utf-8".toMediaType()
        const val READ_TIMEOUT_SECONDS = 90L
        const val ANTHROPIC_VERSION = "2023-06-01"

        /** DSH 的 `MESSAGES_FILES_BETA`：文件引用图片的必需开关。 */
        const val FILES_BETA = "files-api-2025-04-14"
    }
}

private fun JSONObject.optIntOrNull(key: String): Int? {
    if (!has(key) || isNull(key)) return null
    return optInt(key, 0)
}
