package com.zmf.agent.infra.download

import com.zmf.agent.core.log.FileLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 多连接分段下载引擎（参考 FDM / aria2 的区间切分做法）。
 *
 * 思路：用 `Range: bytes=0-0` 探测服务器是否支持字节区间并取得文件总长；支持且文件够大时把文件切成
 * 若干连续闭区间，多路并发各下各的区间，写入同一个临时文件的对应偏移（`RandomAccessFile.seek`）；
 * 服务器不支持区间（200 而不是 206）、返回的 Content-Range 起点对不上，或文件太小，则降级为单连接。
 * 暂停时保留临时文件与各段当前位置（写 meta JSON），继续时从各段当前位置续传（Range 从当前位置起）；
 * 进程被杀后再次继续时按 meta 与临时文件恢复。不依赖任何第三方下载库，只依赖 OkHttp（项目已有）。
 *
 * 引擎只负责把字节写进 `partFile` 并回调状态；完成后的落位（MediaStore / 工作区文件）、
 * 落盘记录与用户提示由 [DownloadHub] 负责。
 */
object DownloadEngine {

    /** 每段的最小字节数：小于此值不值得单开连接。 */
    const val MIN_SEGMENT_BYTES = 256L * 1024L

    /** 单任务连接数上限。 */
    const val MAX_CONNECTIONS = 8

    /** 默认连接数（多连接加速与对服务器压力之间的折中）。 */
    const val DEFAULT_CONNECTIONS = 4

    private const val TAG = "download"

    private const val PROGRESS_CALLBACK_STEP = 512L * 1024L

    private const val DEFAULT_UA =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Mobile Safari/537.36"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /** 回调：进度、暂停、完成、失败。均在引擎的后台线程上调用。 */
    data class Callbacks(
        val onProgress: (done: Long, total: Long) -> Unit,
        val onPaused: (done: Long, total: Long) -> Unit,
        val onCompleted: (done: Long, total: Long) -> Unit,
        val onFailed: (message: String, retryable: Boolean) -> Unit
    )

    private class Handle(
        val id: Long,
        val url: String,
        val part: File,
        val meta: File,
        val connections: Int,
        val userAgent: String?,
        val callbacks: Callbacks
    ) {
        @Volatile var phase = DownloadPhase.PENDING
        @Volatile var paused = false
        @Volatile var cancelled = false
        @Volatile var done = 0L
        @Volatile var total = -1L
        @Volatile var notifiedDone = 0L
        val calls = CopyOnWriteArraySet<okhttp3.Call>()
    }

    private val handles = ConcurrentHashMap<Long, Handle>()

    /** 运行中任务的即时状态；没有活动句柄返回 null。 */
    fun live(id: Long): EngineState? {
        val handle = handles[id] ?: return null
        val phase = when {
            handle.paused -> DownloadPhase.PAUSED
            handle.phase == DownloadPhase.PENDING -> DownloadPhase.PENDING
            else -> handle.phase
        }
        return EngineState(phase, handle.done, handle.total)
    }

    /** 该任务是否正在运行（未暂停、未取消）。 */
    fun isActive(id: Long): Boolean = handles[id]?.let { !it.paused && !it.cancelled && it.phase != DownloadPhase.FAILED } ?: false

    /**
     * 启动或继续一个任务。
     *
     * 有合法 meta 时按 meta 恢复（多段按各段位置续传，单段从临时文件长度续传）；
     * 否则先探测服务器再决定多连接或单连接。已在运行的任务不会重复启动。
     */
    fun start(
        id: Long,
        url: String,
        partFile: File,
        metaFile: File,
        connections: Int,
        userAgent: String?,
        callbacks: Callbacks
    ) {
        handles[id]?.let { if (!it.paused && !it.cancelled && it.phase != DownloadPhase.FAILED) return }
        val handle = Handle(id, url, partFile, metaFile, connections.coerceIn(1, MAX_CONNECTIONS), userAgent, callbacks)
        handles[id] = handle
        scope.launch {
            try {
                run(handle)
            } catch (e: Throwable) {
                when {
                    handle.cancelled -> {
                        partFile.delete()
                        metaFile.delete()
                    }
                    handle.paused -> {
                        handle.phase = DownloadPhase.PAUSED
                        callbacks.onPaused(handle.done, handle.total)
                    }
                    else -> {
                        handle.phase = DownloadPhase.FAILED
                        val (message, retryable) = describeDownloadError(e)
                        callbacks.onFailed(message, retryable)
                        FileLog.log(TAG, "下载失败：" + url + " / " + (e.message ?: e.javaClass.simpleName))
                    }
                }
            } finally {
                handles.remove(id, handle)
            }
        }
    }

    /** 暂停：中断连接，保留已下的部分与分段位置。 */
    fun pause(id: Long) {
        val handle = handles[id] ?: return
        handle.paused = true
        handle.calls.forEach { runCatching { it.cancel() } }
    }

    /** 取消：中断连接并丢弃未完成的部分（记录由调用方处理）。 */
    fun cancel(id: Long) {
        val handle = handles[id]
        if (handle != null) {
            handle.cancelled = true
            handle.calls.forEach { runCatching { it.cancel() } }
        }
    }

    /** 引擎自管临时文件的目录：应用缓存下 `downloads/`，取消或完成时清理。 */
    fun partDir(cacheDir: File): File = File(cacheDir, "downloads")

    // ── 执行 ──

    private enum class Outcome { COMPLETED, PAUSED, CANCELLED, FALLBACK }

    private suspend fun run(h: Handle) {
        val meta = readMeta(h.meta)
        if (meta != null && h.part.exists() && meta.total > 0 && (meta.mode == "single" || h.part.length() == meta.total)) {
            h.total = meta.total
            if (meta.mode == "multi" && meta.segments != null && meta.segments.size > 1) {
                h.phase = DownloadPhase.RUNNING
                h.done = meta.segments.sumOf { it.pos - it.start }
                when (downloadMulti(h, meta.segments)) {
                    Outcome.COMPLETED -> finish(h)
                    Outcome.PAUSED -> {
                        saveMeta(h, meta.segments)
                        h.phase = DownloadPhase.PAUSED
                        h.callbacks.onPaused(h.done, h.total)
                    }
                    Outcome.CANCELLED -> cancelExit(h)
                    Outcome.FALLBACK -> {
                        h.part.delete()
                        h.done = 0
                        runSingle(h, resume = false)
                    }
                }
                return
            }
            runSingle(h, resume = true)
            return
        }
        // 无可用 meta：先探测服务器
        val probe = probe(h)
        h.total = probe.total
        if (probe.rangeSupported && probe.total > 0 && h.connections > 1) {
            val segments = planSegments(probe.total, h.connections)
            if (segments.isNotEmpty()) {
                h.part.parentFile?.mkdirs()
                RandomAccessFile(h.part, "rw").use { it.setLength(probe.total) }
                h.phase = DownloadPhase.RUNNING
                h.done = 0
                when (downloadMulti(h, segments)) {
                    Outcome.COMPLETED -> finish(h)
                    Outcome.PAUSED -> {
                        saveMeta(h, segments)
                        h.phase = DownloadPhase.PAUSED
                        h.callbacks.onPaused(h.done, h.total)
                    }
                    Outcome.CANCELLED -> cancelExit(h)
                    Outcome.FALLBACK -> {
                        h.part.delete()
                        h.done = 0
                        runSingle(h, resume = false)
                    }
                }
                return
            }
        }
        runSingle(h, resume = probe.rangeSupported && h.part.exists())
    }

    private data class Probe(val rangeSupported: Boolean, val total: Long)

    private fun probe(h: Handle): Probe {
        val request = Request.Builder()
            .url(h.url)
            .header("User-Agent", h.userAgent ?: DEFAULT_UA)
            .header("Range", "bytes=0-0")
            .header("Accept-Encoding", "identity")
            .build()
        val call = client.newCall(request)
        h.calls.add(call)
        try {
            call.execute().use { response ->
                return when (response.code) {
                    206 -> Probe(true, parseRangeTotal(response.header("Content-Range")) ?: -1L)
                    200 -> Probe(false, response.body?.contentLength() ?: -1L)
                    416 -> Probe(false, -1L)
                    else -> throw IOException("服务器返回 " + response.code)
                }
            }
        } finally {
            h.calls.remove(call)
        }
    }

    /**
     * 多连接下载：每个分段一个协程，各自 `Range: bytes=pos-end` 写入临时文件的对应偏移。
     *
     * 任一连接发现服务器忽略 Range（200）或 Content-Range 起点不符时置 FALLBACK，全部停止后由调用方降级单连接。
     */
    private suspend fun downloadMulti(h: Handle, segments: List<DownloadSegment>): Outcome {
        val stopReason = AtomicReference<Outcome?>(null)
        kotlinx.coroutines.coroutineScope {
            val jobs = segments.map { seg ->
                launch(Dispatchers.IO) {
                    if (stopReason.get() != null) return@launch
                    try {
                        val outcome = downloadSegment(h, seg, segments, stopReason)
                        when (outcome) {
                            Outcome.PAUSED, Outcome.CANCELLED, Outcome.FALLBACK -> {
                                stopReason.compareAndSet(null, outcome)
                                h.calls.forEach { runCatching { it.cancel() } }
                            }
                            else -> {}
                        }
                    } catch (e: IOException) {
                        if (h.cancelled) {
                            stopReason.compareAndSet(null, Outcome.CANCELLED)
                        } else if (h.paused) {
                            stopReason.compareAndSet(null, Outcome.PAUSED)
                        } else {
                            // 单段彻底失败：整体按失败结束（暂停/取消已另行判断）
                            stopReason.compareAndSet(null, Outcome.PAUSED)
                            throw e
                        }
                    }
                }
            }
            jobs.forEach { it.join() }
        }
        return when {
            h.cancelled -> Outcome.CANCELLED
            h.paused -> Outcome.PAUSED
            stopReason.get() == Outcome.FALLBACK -> Outcome.FALLBACK
            stopReason.get() == Outcome.PAUSED -> Outcome.PAUSED
            else -> Outcome.COMPLETED
        }
    }

    private suspend fun downloadSegment(
        h: Handle,
        seg: DownloadSegment,
        segments: List<DownloadSegment>,
        stopReason: AtomicReference<Outcome?>
    ): Outcome {
        var attempts = 0
        while (seg.pos <= seg.end) {
            if (h.cancelled) return Outcome.CANCELLED
            if (h.paused) return Outcome.PAUSED
            if (stopReason.get() != null) return stopReason.get()!!
            val request = Request.Builder()
                .url(h.url)
                .header("User-Agent", h.userAgent ?: DEFAULT_UA)
                .header("Range", "bytes=" + seg.pos + "-" + seg.end)
                .header("Accept-Encoding", "identity")
                .build()
            val call = client.newCall(request)
            h.calls.add(call)
            try {
                call.execute().use { response ->
                    when (response.code) {
                        206 -> {
                            val start = parseRangeStart(response.header("Content-Range"))
                            if (start != null && start != seg.pos) {
                                // 返回的起始位置与请求不符：不能信任该区间，整体降级单连接
                                return Outcome.FALLBACK
                            }
                            val body = response.body ?: throw IOException("响应没有正文")
                            RandomAccessFile(h.part, "rw").use { raf ->
                                body.byteStream().use { input ->
                                    val buffer = ByteArray(64 * 1024)
                                    while (true) {
                                        if (h.cancelled) return Outcome.CANCELLED
                                        if (h.paused) return Outcome.PAUSED
                                        if (stopReason.get() != null) return stopReason.get()!!
                                        val read = input.read(buffer)
                                        if (read < 0) break
                                        raf.seek(seg.pos)
                                        raf.write(buffer, 0, read)
                                        seg.pos += read
                                        notifyProgress(h, segments)
                                    }
                                }
                            }
                            attempts = 0
                            if (seg.pos > seg.end) break
                        }
                        200 -> return Outcome.FALLBACK
                        416 -> if (seg.pos > seg.end) break else throw IOException("服务器返回 416")
                        else -> throw IOException("服务器返回 " + response.code)
                    }
                }
            } catch (e: IOException) {
                if (h.cancelled) return Outcome.CANCELLED
                if (h.paused) return Outcome.PAUSED
                if (stopReason.get() != null) return stopReason.get()!!
                attempts++
                if (attempts > 3) throw e
                delay(600L * attempts)
            } finally {
                h.calls.remove(call)
            }
        }
        return Outcome.COMPLETED
    }

    /** 单连接下载（含降级路径）：从临时文件已有长度续传（Range），服务器忽略 Range 时从头开始。 */
    private suspend fun runSingle(h: Handle, resume: Boolean) {
        var pos = if (resume && h.part.exists()) h.part.length() else 0L
        if (pos > 0 && h.total in 1..pos) {
            pos = 0
        }
        if (pos == 0L) h.part.delete()
        h.part.parentFile?.mkdirs()
        h.phase = DownloadPhase.RUNNING
        h.done = pos
        var attempts = 0
        while (true) {
            if (h.cancelled) return cancelExit(h)
            if (h.paused) {
                saveMetaSingle(h)
                h.phase = DownloadPhase.PAUSED
                h.callbacks.onPaused(h.done, h.total)
                return
            }
            val builder = Request.Builder()
                .url(h.url)
                .header("User-Agent", h.userAgent ?: DEFAULT_UA)
                .header("Accept-Encoding", "identity")
            if (pos > 0) builder.header("Range", "bytes=" + pos + "-")
            val call = client.newCall(builder.build())
            h.calls.add(call)
            try {
                call.execute().use { response ->
                    when (response.code) {
                        200, 206 -> {
                            if (response.code == 200 && pos > 0) {
                                // 服务器忽略 Range：从头重下
                                pos = 0
                                h.part.delete()
                            }
                            val length = response.body?.contentLength() ?: -1L
                            h.total = when {
                                length >= 0 -> pos + length
                                response.code == 206 -> parseRangeTotal(response.header("Content-Range")) ?: -1L
                                else -> -1L
                            }
                            h.done = pos
                            val body = response.body ?: throw IOException("响应没有正文")
                            RandomAccessFile(h.part, "rw").use { raf ->
                                body.byteStream().use { input ->
                                    val buffer = ByteArray(64 * 1024)
                                    while (true) {
                                        if (h.cancelled) return cancelExit(h)
                                        if (h.paused) break
                                        val read = input.read(buffer)
                                        if (read < 0) break
                                        raf.seek(pos)
                                        raf.write(buffer, 0, read)
                                        pos += read
                                        h.done = pos
                                        notifySingleProgress(h)
                                    }
                                }
                            }
                            if (h.cancelled) return cancelExit(h)
                            if (h.paused) {
                                saveMetaSingle(h)
                                h.phase = DownloadPhase.PAUSED
                                h.callbacks.onPaused(h.done, h.total)
                                return
                            }
                            // 服务器提前断开：已收字节少于声明总长时按失败处理，不得当作完成
                            if (h.total > 0 && pos < h.total) {
                                throw IOException("Unexpected end of stream")
                            }
                            finish(h)
                            return
                        }
                        416 -> {
                            if (pos > 0) {
                                pos = 0
                                h.part.delete()
                                continue
                            }
                            throw IOException("服务器返回 416")
                        }
                        else -> throw IOException("服务器返回 " + response.code)
                    }
                }
            } catch (e: IOException) {
                if (h.cancelled) return cancelExit(h)
                if (h.paused) {
                    saveMetaSingle(h)
                    h.phase = DownloadPhase.PAUSED
                    h.callbacks.onPaused(h.done, h.total)
                    return
                }
                attempts++
                if (attempts > 3) throw e
                delay(600L * attempts)
            } finally {
                h.calls.remove(call)
            }
        }
    }

    private fun notifyProgress(h: Handle, segments: List<DownloadSegment>) {
        val done = segments.sumOf { it.pos - it.start }
        h.done = done
        if (done - h.notifiedDone >= PROGRESS_CALLBACK_STEP) {
            h.notifiedDone = done
            h.callbacks.onProgress(done, h.total)
        }
    }

    private fun notifySingleProgress(h: Handle) {
        if (h.done - h.notifiedDone >= PROGRESS_CALLBACK_STEP) {
            h.notifiedDone = h.done
            h.callbacks.onProgress(h.done, h.total)
        }
    }

    private fun finish(h: Handle) {
        if (h.cancelled) return cancelExit(h)
        val size = if (h.total > 0) h.total else h.part.length()
        h.done = size
        if (h.total <= 0) h.total = size
        h.phase = DownloadPhase.DONE
        h.callbacks.onCompleted(size, h.total)
    }

    private fun cancelExit(h: Handle) {
        h.phase = DownloadPhase.FAILED
        h.part.delete()
        h.meta.delete()
    }

    // ── meta 文件（分段位置，跨暂停/进程重启续传用） ──

    private fun saveMeta(h: Handle, segments: List<DownloadSegment>) {
        runCatching {
            val array = JSONArray()
            segments.forEach {
                array.put(JSONObject().put("start", it.start).put("end", it.end).put("pos", it.pos))
            }
            val obj = JSONObject()
                .put("total", h.total)
                .put("mode", "multi")
                .put("segments", array)
            h.meta.parentFile?.mkdirs()
            h.meta.writeText(obj.toString())
        }
    }

    private fun saveMetaSingle(h: Handle) {
        runCatching {
            val obj = JSONObject()
                .put("total", h.total)
                .put("mode", "single")
            h.meta.parentFile?.mkdirs()
            h.meta.writeText(obj.toString())
        }
    }

    private data class Meta(val total: Long, val mode: String, val segments: List<DownloadSegment>?)

    private fun readMeta(file: File): Meta? {
        if (!file.exists()) return null
        return runCatching {
            val obj = JSONObject(file.readText())
            val mode = obj.optString("mode", "single")
            val total = obj.optLong("total", -1L)
            val segments = if (mode == "multi") {
                val array = obj.optJSONArray("segments") ?: return@runCatching null
                (0 until array.length()).mapNotNull { i ->
                    val item = array.optJSONObject(i) ?: return@mapNotNull null
                    DownloadSegment(item.optLong("start"), item.optLong("end"), item.optLong("pos"))
                }
            } else null
            Meta(total, mode, segments)
        }.getOrNull()
    }
}

/** 下载阶段（引擎与界面共用）。 */
enum class DownloadPhase { PENDING, RUNNING, PAUSED, DONE, FAILED, MISSING }

/** 一次下载的即时状态；[error] 与 [retryable] 只在失败时有意义。 */
data class EngineState(
    val phase: DownloadPhase,
    val done: Long = 0,
    val total: Long = -1,
    val error: String = "",
    val retryable: Boolean = true
)

/** 分段计划中的一段：闭区间 [start, end] 与当前位置 pos。 */
data class DownloadSegment(val start: Long, val end: Long, var pos: Long = start)

/**
 * 把 [total] 字节按 [connections] 切成连续闭区间；文件太小或连接数为 1 时返回空表（走单连接）。
 */
fun planSegments(total: Long, connections: Int, minSegment: Long = DownloadEngine.MIN_SEGMENT_BYTES): List<DownloadSegment> {
    if (total <= 0 || connections <= 1) return emptyList()
    val count = minOf(connections, maxOf(1, (total / minSegment).toInt()))
    if (count <= 1) return emptyList()
    val size = total / count
    return (0 until count).map { i ->
        val start = i * size
        val end = if (i == count - 1) total - 1 else (i + 1) * size - 1
        DownloadSegment(start, end)
    }
}

/** 解析 `Content-Range: bytes 0-0/12345` 的总长；总长为星号（未知）时返回 -1；不认识返回 null。 */
fun parseRangeTotal(header: String?): Long? {
    val match = Regex("bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)").find(header ?: return null) ?: return null
    val total = match.groupValues[3]
    if (total == "*") return -1L
    return total.toLongOrNull()
}

/** 解析 `Content-Range` 的起始字节；不认识返回 null。 */
fun parseRangeStart(header: String?): Long? =
    Regex("bytes\\s+(\\d+)-").find(header ?: return null)?.groupValues?.getOrNull(1)?.toLongOrNull()

/** 把下载异常折算成给用户看的一句话与是否可重试。已是我方中文说明的原样保留。 */
fun describeDownloadError(e: Throwable): Pair<String, Boolean> {
    val raw = e.message.orEmpty().trim()
    if (raw.startsWith("服务器返回")) {
        val code = Regex("\\d{3}").find(raw)?.value?.toIntOrNull()
        // 4xx 多属地址或权限问题，重试无益；408 超时与 429 限流仍可重试
        val retryable = code == null || code >= 500 || code == 408 || code == 429
        return raw to retryable
    }
    if (raw.startsWith("无法")) return raw to true
    val lower = raw.lowercase()
    val type = e.javaClass.simpleName.lowercase()
    return when {
        "unexpected end of stream" in lower || "protocol" in type || "eof" in lower -> "连接中断，文件未接收完整" to true
        "timeout" in lower || "timed out" in lower -> "网络超时" to true
        "failed to connect" in lower || "connection refused" in lower || "connectexception" in type -> "无法连接服务器" to true
        "unable to resolve host" in lower || "unknownhost" in type -> "无法解析域名" to true
        "reset" in lower || "broken pipe" in lower || "closed" in lower || "streamclosed" in type -> "连接被中断" to true
        "no space" in lower || "enospc" in lower -> "设备空间不足" to false
        "cleartext" in lower -> "该站点未使用 HTTPS，系统禁止明文连接" to false
        else -> (raw.ifBlank { "网络异常" }) to true
    }
}
