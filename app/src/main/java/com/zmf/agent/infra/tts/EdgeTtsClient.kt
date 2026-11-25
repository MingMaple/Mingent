package com.zmf.agent.infra.tts

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/** 日志标签，便于按同一关键字过滤朗读链路。 */
private const val TAG = "MingentTts"

private const val WS_URL =
    "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1"
private const val VOICES_URL =
    "https://speech.platform.bing.com/consumer/speech/synthesize/readaloud/voices/list"
private const val ORIGIN = "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold"
private const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
    "(KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36 Edg/143.0.0.0"

private const val CONNECT_TIMEOUT_SECONDS = 10L
private const val READ_TIMEOUT_SECONDS = 25L
private const val HANDSHAKE_TIMEOUT_MS = 12_000L

/** 单段总超时：手机网络下行有限，整段音频可能需数十秒；正常段落远低于此值。 */
private const val TOTAL_TIMEOUT_MS = 60_000L
private const val MAX_SSML_BYTES = 3500
private const val MIN_AUDIO_BYTES = 100L
private const val CACHE_TTL_MS = 24L * 60L * 60L * 1000L
private const val CONNECTION_ID_BYTES = 16
private const val NORMAL_CLOSE_CODE = 1000
private const val TURN_END_MARK = "Path:turn.end"

/** 缓存键含引擎标识：同一进程内不同引擎的列表互不覆盖。 */
private val CACHE_KEY = TtsEngineKind.EDGE.name + ":" + EdgeProof.CLIENT_ID

/**
 * 微软 Edge「大声朗读」在线端点的合成实现。
 *
 * 端点属非官方接口，校验规则已变更过一次；因此本类只把失败分类上报，
 * 由上层决定提示与降级，网络错误不在本类重试（仅握手被拒时校时重试一次）。
 *
 * 音色列表在内存缓存 24 小时；缓存失效由时间判断，不落盘。
 */
class EdgeTtsClient : TtsEngine {

    override val kind: TtsEngineKind = TtsEngineKind.EDGE

    /** 独立客户端：朗读与对话的读写超时不同，不复用其他层的实例。 */
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    private val random = SecureRandom()

    /** 服务端时间减本地时间的差值；握手证明按校正后的时间计算。 */
    @Volatile
    private var clockOffsetMs = 0L

    @Volatile
    private var cachedVoices: List<TtsVoice>? = null

    @Volatile
    private var cachedKey: String? = null

    @Volatile
    private var cachedAtMillis = 0L

    @Volatile
    private var activeSocket: WebSocket? = null

    /**
     * 拉取在线音色列表。
     *
     * 成功时替换缓存并顺带用响应时间校正时钟；失败只抛异常，保留上一次缓存，
     * 避免一次网络抖动让界面上的音色全部消失。
     */
    override suspend fun voices(context: Context): List<TtsVoice> = withContext(Dispatchers.IO) {
        usableCache()?.let { return@withContext it }
        val connectionId = randomHex(CONNECTION_ID_BYTES)
        val request = Request.Builder()
            .url(VOICES_URL + "?trustedclienttoken=" + EdgeProof.CLIENT_ID)
            .applyEdgeHeaders(connectionId)
            .get()
            .build()
        val sentAt = System.currentTimeMillis()
        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw TtsException(TtsFailure.NETWORK, "语音列表请求失败：HTTP " + response.code)
                }
                applyServerDate(response.header("Date"), sentAt, System.currentTimeMillis())
                val parsed = parseVoices(response.body?.string().orEmpty())
                if (parsed.isEmpty()) {
                    throw TtsException(TtsFailure.NETWORK, "语音列表为空")
                }
                cachedVoices = parsed
                cachedKey = CACHE_KEY
                cachedAtMillis = System.currentTimeMillis()
                parsed
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: TtsException) {
            Log.w(TAG, "语音列表不可用：" + (e.message ?: e.javaClass.simpleName))
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "语音列表请求失败：" + e.javaClass.simpleName)
            throw TtsException(TtsFailure.NETWORK, "语音列表请求失败", e)
        }
    }

    /**
     * 把一段文本合成为 MP3 文件。
     *
     * 握手被拒时先拉一次语音列表校正时钟，再重试一次。
     * 仍被拒归为 [TtsFailure.REJECTED]；其余失败归为网络或内容错误。
     */
    override suspend fun synthesize(
        context: Context,
        text: String,
        voice: TtsVoice,
        rate: Float,
        target: File
    ): File = withContext(Dispatchers.IO) {
        if (text.isBlank()) {
            throw TtsException(TtsFailure.CONTENT, "没有可朗读的文本")
        }
        val ssml = buildSsml(text, voice, rate)
        var retried = false
        while (true) {
            try {
                stream(ssml, target)
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: RejectedEdge) {
                if (retried) {
                    throw TtsException(
                        TtsFailure.REJECTED,
                        "在线朗读端点拒绝了请求（HTTP " + e.status + "）",
                        e
                    )
                }
                Log.w(TAG, "握手被拒（HTTP " + e.status + "），校时后重试一次")
                calibrateClock()
                retried = true
            } catch (e: TtsException) {
                // 连接被重置多由中间网络造成，换一条连接重试一次，仍失败才交给上层降级
                if (retried || e.failure != TtsFailure.NETWORK) throw e
                Log.w(TAG, "连接中断，重试一次：" + (e.message ?: "无说明"))
                retried = true
            } catch (e: Exception) {
                if (retried) throw TtsException(TtsFailure.NETWORK, "在线朗读合成失败", e)
                Log.w(TAG, "在线合成失败，重试一次：" + e.javaClass.simpleName)
                retried = true
            }
        }
        target
    }

    /** 释放会话与缓存；再次使用需新建实例。 */
    override fun release() {
        activeSocket?.cancel()
        activeSocket = null
        cachedVoices = null
        cachedKey = null
        cachedAtMillis = 0L
    }

    /** 命中缓存时返回列表；键或时限不符一律视为失效。 */
    private fun usableCache(): List<TtsVoice>? {
        val voices = cachedVoices ?: return null
        if (cachedKey != CACHE_KEY) return null
        if (System.currentTimeMillis() - cachedAtMillis > CACHE_TTL_MS) return null
        return voices
    }

    private fun parseVoices(body: String): List<TtsVoice> {
        val array = try {
            JSONArray(body)
        } catch (e: Exception) {
            throw TtsException(TtsFailure.NETWORK, "语音列表无法解析", e)
        }
        val voices = ArrayList<TtsVoice>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val id = item.optString("ShortName").trim()
            val locale = item.optString("Locale").trim()
            if (id.isEmpty() || locale.isEmpty() || id == "null") continue
            val gender = item.optString("Gender").trim().let { if (it == "null") "" else it }
            // 显示名改用短名表：接口名带「Online (Natural)」一类尾巴，单行放不下
            val label = displayName(id, gender)
            voices.add(TtsVoice(TtsEngineKind.EDGE, id, label, locale, gender))
        }
        return voices
    }

    /** 用 `Date` 响应头估算时钟偏差，按请求中点计算以免把往返耗时当成偏差。 */
    private fun applyServerDate(header: String?, sentAt: Long, receivedAt: Long) {
        if (header.isNullOrBlank()) return
        val serverTime = try {
            val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
            format.timeZone = TimeZone.getTimeZone("UTC")
            format.isLenient = false
            format.parse(header)?.time
        } catch (e: Exception) {
            null
        } ?: return
        val offset = serverTime - (sentAt + (receivedAt - sentAt) / 2)
        if (offset == 0L) return
        clockOffsetMs = offset
        Log.i(TAG, "按服务端时间校正时钟：偏移 " + offset + " 毫秒")
    }

    /** 借语音列表接口的响应头校时；失败不影响随后的重试。 */
    private fun calibrateClock() {
        val connectionId = randomHex(CONNECTION_ID_BYTES)
        val request = Request.Builder()
            .url(VOICES_URL + "?trustedclienttoken=" + EdgeProof.CLIENT_ID)
            .applyEdgeHeaders(connectionId)
            .get()
            .build()
        val sentAt = System.currentTimeMillis()
        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "校时请求失败：HTTP " + response.code)
                    return
                }
                applyServerDate(response.header("Date"), sentAt, System.currentTimeMillis())
            }
        } catch (e: Exception) {
            Log.w(TAG, "校时请求异常：" + e.javaClass.simpleName)
        }
    }

    private fun Request.Builder.applyEdgeHeaders(connectionId: String): Request.Builder =
        header("User-Agent", USER_AGENT)
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .header("Origin", ORIGIN)
            .header("Cookie", "muid=" + connectionId.uppercase(Locale.US) + ";")

    /**
     * 建立一次握手并按帧收音频。
     *
     * 音频随帧直写 [target]，不整段驻留内存。
     * 取消、超时与失败都会删除半成品文件。
     */
    private suspend fun stream(ssml: String, target: File) {
        target.parentFile?.mkdirs()
        val connectionId = randomHex(CONNECTION_ID_BYTES)
        val url = WS_URL +
            "?TrustedClientToken=" + EdgeProof.CLIENT_ID +
            "&ConnectionId=" + connectionId +
            "&Sec-MS-GEC=" + EdgeProof.timeProof(nowUtcMillis()) +
            "&Sec-MS-GEC-Version=" + EdgeProof.VERSION
        val request = Request.Builder()
            .url(url)
            .applyEdgeHeaders(connectionId)
            .build()

        val handshake = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val lock = Any()
        var written = 0L
        var closed = false
        val output = BufferedOutputStream(FileOutputStream(target, false))

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(TAG, "握手成功：" + response.code)
                handshake.complete(Unit)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.contains(TURN_END_MARK)) {
                    Log.i(TAG, "收到对话结束帧")
                    finished.complete(Unit)
                } else if (!text.contains("audio.metadata")) {
                    // 逐句元数据帧数量大且无诊断价值，只记其余控制帧
                    Log.i(TAG, "文本帧：" + text.take(60).replace("\r\n", " "))
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val data = bytes.toByteArray()
                if (data.size < 2) return
                val headerLength = ((data[0].toInt() and 0xFF) shl 8) or
                    (data[1].toInt() and 0xFF)
                if (headerLength <= 0 || 2 + headerLength > data.size) return
                val header = String(data, 2, headerLength, Charsets.UTF_8)
                if (headerValue(header, "Path") != "audio") return
                val chunk = data.copyOfRange(2 + headerLength, data.size)
                synchronized(lock) {
                    if (closed) return
                    if (written == 0L) Log.i(TAG, "首个音频帧：" + chunk.size + " 字节")
                    try {
                        output.write(chunk)
                        written += chunk.size
                    } catch (e: Exception) {
                        Log.w(TAG, "音频写入失败：" + e.javaClass.simpleName)
                        finished.completeExceptionally(
                            TtsException(TtsFailure.NETWORK, "音频写入失败", e)
                        )
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val status = response?.code ?: 0
                Log.w(TAG, "连接失败：HTTP " + status + " / " + t.javaClass.simpleName + " / " +
                    (t.message ?: "无说明"))
                val error: Throwable = if (status in 400..499) RejectedEdge(status) else t
                handshake.completeExceptionally(error)
                finished.completeExceptionally(error)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                finished.completeExceptionally(
                    TtsException(TtsFailure.NETWORK, "连接在合成结束前关闭（" + code + "）")
                )
            }
        }

        val socket = client.newWebSocket(request, listener)
        activeSocket = socket

        fun closeOutput() {
            synchronized(lock) {
                if (closed) return
                closed = true
                try {
                    output.close()
                } catch (e: Exception) {
                    Log.w(TAG, "音频文件关闭失败：" + e.javaClass.simpleName)
                }
            }
        }

        val startedAt = System.currentTimeMillis()
        try {
            withTimeout(HANDSHAKE_TIMEOUT_MS) { handshake.await() }
            val configQueued = socket.send(buildConfigFrame(timestamp()))
            val ssmlQueued = socket.send(buildSsmlFrame(ssml, timestamp()))
            if (!configQueued || !ssmlQueued) {
                Log.w(TAG, "帧未入队：" + configQueued + "/" + ssmlQueued)
            }
            val spent = System.currentTimeMillis() - startedAt
            withTimeout((TOTAL_TIMEOUT_MS - spent).coerceAtLeast(1L)) { finished.await() }
            closeOutput()
            val audioBytes = synchronized(lock) { written }
            if (audioBytes < MIN_AUDIO_BYTES) {
                throw TtsException(TtsFailure.CONTENT, "在线朗读没有返回有效音频")
            }
            socket.close(NORMAL_CLOSE_CODE, null)
        } catch (e: Exception) {
            socket.cancel()
            closeOutput()
            target.delete()
            throw when (e) {
                is TimeoutCancellationException ->
                    TtsException(TtsFailure.NETWORK, "在线朗读超时", e)
                is TtsException, is RejectedEdge -> e
                is CancellationException -> e
                else -> TtsException(TtsFailure.NETWORK, "在线朗读连接失败", e)
            }
        } finally {
            activeSocket = null
        }
    }

    /** 两帧文本之一：先声明输出格式与边界开关，再发 SSML。 */
    private fun buildConfigFrame(stamp: String): String =
        "X-Timestamp:" + stamp + "\r\n" +
            "Content-Type:application/json; charset=utf-8\r\n" +
            "Path:speech.config\r\n\r\n" +
            "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":" +
            "{\"sentenceBoundaryEnabled\":\"true\",\"wordBoundaryEnabled\":\"false\"}," +
            "\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}\r\n"

    private fun buildSsmlFrame(ssml: String, stamp: String): String =
        "X-RequestId:" + randomHex(CONNECTION_ID_BYTES) + "\r\n" +
            "Content-Type:application/ssml+xml\r\n" +
            "X-Timestamp:" + stamp + "Z\r\n" +
            "Path:ssml\r\n\r\n" +
            ssml

    /** 组装 SSML；转义后超出单段上限即拒发，由上层重新分句。 */
    private fun buildSsml(text: String, voice: TtsVoice, rate: Float): String {
        val escaped = escapeXml(text.trim())
        if (escaped.toByteArray(Charsets.UTF_8).size > MAX_SSML_BYTES) {
            throw TtsException(TtsFailure.CONTENT, "单段文本超出在线朗读上限")
        }
        val locale = voice.locale.ifBlank { "zh-CN" }
        val percent = Math.round((rate - 1f) * 100f)
        val rateText = (if (percent >= 0) "+" else "") + percent + "%"
        return "<speak version=\"1.0\" xmlns=\"http://www.w3.org/2001/10/synthesis\" " +
            "xml:lang=\"" + escapeXml(locale) + "\">" +
            "<voice name=\"" + escapeXml(voice.id) + "\">" +
            "<prosody pitch=\"+0Hz\" rate=\"" + rateText + "\" volume=\"+0%\">" +
            escaped + "</prosody></voice></speak>"
    }

    private fun timestamp(): String {
        val format = SimpleDateFormat(
            "EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'",
            Locale.US
        )
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.format(Date(nowUtcMillis()))
    }

    private fun nowUtcMillis(): Long = System.currentTimeMillis() + clockOffsetMs

    private fun headerValue(header: String, key: String): String {
        for (line in header.split("\r\n")) {
            if (line.startsWith(key + ":")) return line.substring(key.length + 1).trim()
        }
        return ""
    }

    private fun escapeXml(text: String): String {
        val builder = StringBuilder(text.length + 16)
        for (ch in text) {
            when (ch) {
                '&' -> builder.append("&amp;")
                '<' -> builder.append("&lt;")
                '>' -> builder.append("&gt;")
                '"' -> builder.append("&quot;")
                '\'' -> builder.append("&apos;")
                else -> builder.append(ch)
            }
        }
        return builder.toString()
    }

    private fun randomHex(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        random.nextBytes(bytes)
        val digits = "0123456789abcdef"
        val builder = StringBuilder(byteCount * 2)
        for (b in bytes) {
            val value = b.toInt() and 0xFF
            builder.append(digits[value ushr 4]).append(digits[value and 0x0F])
        }
        return builder.toString()
    }
}

/** 握手阶段被端点拒绝；与网络错误分开，只有它能触发校时重试。 */
private class RejectedEdge(val status: Int) : Exception("握手被拒绝（HTTP " + status + "）")
