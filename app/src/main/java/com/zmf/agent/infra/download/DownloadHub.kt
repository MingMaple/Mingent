package com.zmf.agent.infra.download

import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import com.zmf.agent.core.log.FileLog
import com.zmf.agent.core.store.DownloadRecord
import com.zmf.agent.core.store.DownloadStore
import java.io.File
import java.io.IOException

/**
 * 下载中心：下载记录 + 多连接引擎 + 落位（公共「下载」目录或指定文件）的统一入口。
 *
 * 浏览器（web 下载页）与助手（`browser_downloads`、`download_file`）共用这一份记录与引擎；
 * 旧版系统 `DownloadManager` 记录（`managed=false`）继续可读，可查看、可删除记录，但不能暂停、不能删除文件。
 * 记录按 `scope` 区分来源（`browser` / `assistant`），浏览器下载页只看 `browser`。
 */
object DownloadHub {

    const val SCOPE_BROWSER = "browser"
    const val SCOPE_ASSISTANT = "assistant"

    private const val TAG = "download"

    /** 任务完成回调（feature 注册，用于应用内提示条；infra 不依赖界面层）。 */
    @Volatile
    var onCompleted: ((String) -> Unit)? = null

    private sealed interface Dest {
        data class Public(val subDir: String) : Dest
        data class FilePath(val file: File) : Dest
    }

    private data class Job(
        val id: Long,
        val dest: Dest,
        val part: File,
        val meta: File,
        val connections: Int,
        val userAgent: String?
    )

    private val jobs = java.util.concurrent.ConcurrentHashMap<Long, Job>()

    private fun cacheRoot(context: Context): File = DownloadEngine.partDir(context.applicationContext.cacheDir)

    private fun partFile(context: Context, id: Long): File = File(cacheRoot(context), "$id.part")
    private fun metaFile(context: Context, id: Long): File = File(cacheRoot(context), "$id.meta")

    // ── 启动 ──

    /**
     * 下载到公共「下载」目录（Android 10+ 走 MediaStore，应用自建可删；低版本直写目录，失败退应用专属目录）。
     *
     * @param name 建议文件名（空则按地址猜测）；重名时追加序号不覆盖。
     */
    fun startPublic(
        context: Context,
        url: String,
        name: String?,
        mime: String?,
        subDir: String,
        scope: String = SCOPE_BROWSER,
        connections: Int = DownloadEngine.DEFAULT_CONNECTIONS,
        userAgent: String? = null
    ): DownloadRecord? {
        val app = context.applicationContext
        if (!isHttpUrl(url)) return null
        val rawName = name?.takeIf { it.isNotBlank() } ?: URLUtil.guessFileName(url, null, mime)
        val cleanName = uniqueNameAgainst(existingNames(app, subDir), rawName)
        val entry = DownloadRecord(
            id = DownloadStore.nextManagedId(app),
            name = cleanName,
            url = url,
            time = System.currentTimeMillis(),
            managed = true,
            subDir = subDir,
            mimeType = mime?.takeIf { it.isNotBlank() } ?: guessMimeOf(cleanName),
            scope = scope,
            connections = connections.coerceIn(1, DownloadEngine.MAX_CONNECTIONS)
        )
        DownloadStore.insert(app, entry)
        val job = Job(entry.id, Dest.Public(subDir), partFile(app, entry.id), metaFile(app, entry.id), entry.connections, userAgent)
        jobs[entry.id] = job
        launch(app, entry, job)
        FileLog.log(TAG, "下载已加入队列：" + cleanName + "（" + entry.connections + " 连接）来源 " + browserHostOfUrl(url))
        return entry
    }

    /**
     * 下载到指定文件（助手 `download_file` 用；路径由调用方校验）。
     *
     * @param target 目标文件；父目录不存在时自动创建，已存在时覆盖。
     */
    fun startToFile(
        context: Context,
        url: String,
        target: File,
        connections: Int = DownloadEngine.DEFAULT_CONNECTIONS,
        scope: String = SCOPE_ASSISTANT,
        mime: String? = null
    ): DownloadRecord? {
        val app = context.applicationContext
        if (!isHttpUrl(url)) return null
        val entry = DownloadRecord(
            id = DownloadStore.nextManagedId(app),
            name = target.name,
            url = url,
            time = System.currentTimeMillis(),
            managed = true,
            subDir = "",
            mimeType = mime?.takeIf { it.isNotBlank() } ?: guessMimeOf(target.name),
            scope = scope,
            connections = connections.coerceIn(1, DownloadEngine.MAX_CONNECTIONS),
            targetPath = target.absolutePath
        )
        DownloadStore.insert(app, entry)
        val job = Job(entry.id, Dest.FilePath(target), partFile(app, entry.id), metaFile(app, entry.id), entry.connections, null)
        jobs[entry.id] = job
        launch(app, entry, job)
        FileLog.log(TAG, "下载已加入队列：" + target.name + "（" + entry.connections + " 连接）来源 " + browserHostOfUrl(url))
        return entry
    }

    private fun launch(app: Context, entry: DownloadRecord, job: Job) {
        val callbacks = DownloadEngine.Callbacks(
            onProgress = { done, total ->
                DownloadStore.update(app, entry.id) { it.copy(doneBytes = done, totalBytes = total) }
            },
            onPaused = { done, total ->
                DownloadStore.update(app, entry.id) { it.copy(doneBytes = done, totalBytes = total) }
            },
            onCompleted = { done, total ->
                finalize(app, entry.id, job, done, total)
            },
            onFailed = { message, retryable ->
                DownloadStore.update(app, entry.id) {
                    it.copy(error = message, retryable = retryable, doneBytes = it.doneBytes, totalBytes = it.totalBytes)
                }
            }
        )
        DownloadEngine.start(entry.id, entry.url, job.part, job.meta, job.connections, job.userAgent, callbacks)
    }

    /** 完成后落位：公共目录走 MediaStore / 直写目录，工作区文件直接搬到目标路径。 */
    private fun finalize(app: Context, id: Long, job: Job, done: Long, total: Long) {
        val record = DownloadStore.find(app, id) ?: return
        try {
            val (uri, mime) = when (val dest = job.dest) {
                is Dest.FilePath -> saveToFile(dest.file, job.part, record.mimeType)
                is Dest.Public -> saveToPublic(app, record, dest.subDir, job.part)
            }
            job.part.delete()
            job.meta.delete()
            DownloadStore.update(app, id) {
                it.copy(
                    localUri = uri,
                    doneBytes = done,
                    totalBytes = total,
                    mimeType = mime.ifBlank { it.mimeType },
                    error = "",
                    retryable = true
                )
            }
            jobs.remove(id)
            onCompleted?.let { listener -> runCatching { listener(record.name) } }
            FileLog.log(TAG, "下载完成：" + record.name + "（" + done + " 字节）")
        } catch (e: Exception) {
            val message = e.message ?: e.javaClass.simpleName
            DownloadStore.update(app, id) { it.copy(error = message.ifBlank { "无法保存下载文件" }, retryable = false) }
            jobs.remove(id)
            FileLog.log(TAG, "下载保存失败：" + record.name + " / " + message)
        }
    }

    // ── 任务操作 ──

    /** 暂停：中断连接，保留未完成部分与分段位置。 */
    fun pause(context: Context, id: Long) {
        val record = DownloadStore.find(context, id) ?: return
        if (!record.managed) return
        DownloadEngine.pause(id)
    }

    /** 继续或重试：从暂停位置续传（失败时清掉失败原因）。 */
    fun resume(context: Context, id: Long) {
        val app = context.applicationContext
        val record = DownloadStore.find(app, id) ?: return
        if (!record.managed || record.localUri.isNotBlank()) return
        val job = jobs[id] ?: Job(
            id = id,
            dest = destinationOf(record),
            part = partFile(app, id),
            meta = metaFile(app, id),
            connections = record.connections.coerceIn(1, DownloadEngine.MAX_CONNECTIONS),
            userAgent = null
        )
        jobs[id] = job
        if (record.error.isNotBlank()) {
            DownloadStore.update(app, id) { it.copy(error = "", retryable = true) }
        }
        val cleared = DownloadStore.find(app, id) ?: return
        launch(app, cleared, job)
    }

    /** 取消并删记录（未完成部分丢弃）：自管任务停引擎；旧系统记录同时移除系统任务。 */
    fun cancel(context: Context, id: Long) {
        val app = context.applicationContext
        val record = DownloadStore.find(app, id)
        if (record != null && !record.managed) removeLegacyTask(app, id)
        DownloadEngine.cancel(id)
        partFile(app, id).delete()
        metaFile(app, id).delete()
        jobs.remove(id)
        DownloadStore.removeRecord(app, listOf(id))
    }

    /** 只删清单记录（可撤销）：运行中的自管任务停止并丢弃未完成部分；旧系统记录不动系统任务。 */
    fun removeRecord(context: Context, records: List<DownloadRecord>) {
        if (records.isEmpty()) return
        val app = context.applicationContext
        records.filter { it.managed }.forEach { record ->
            DownloadEngine.cancel(record.id)
            partFile(app, record.id).delete()
            metaFile(app, record.id).delete()
            jobs.remove(record.id)
        }
        DownloadStore.removeRecord(app, records.map { it.id })
    }

    /** 取消并删记录（旧系统记录也取消系统任务）。 */
    fun cancelAndRemove(context: Context, records: List<DownloadRecord>) {
        if (records.isEmpty()) return
        val app = context.applicationContext
        records.filterNot { it.managed }.forEach { removeLegacyTask(app, it.id) }
        removeRecord(app, records)
    }

    /** 清空全部记录：运行中的任务取消，已下载的文件保留。 */
    fun clearRecords(context: Context, records: List<DownloadRecord>) {
        if (records.isEmpty()) return
        val app = context.applicationContext
        records.filter { it.managed }.forEach { record ->
            DownloadEngine.cancel(record.id)
            partFile(app, record.id).delete()
            metaFile(app, record.id).delete()
            jobs.remove(record.id)
        }
        records.filterNot { it.managed }.forEach { removeLegacyTask(app, it.id) }
        DownloadStore.clearAll(app)
    }

    /** 退出清数据用：取消全部运行中任务并清空记录（已下载文件保留）。 */
    fun clearAllActive(context: Context) {
        clearRecords(context.applicationContext, DownloadStore.entries(context.applicationContext))
    }

    fun restoreRecords(context: Context, records: List<DownloadRecord>) {
        DownloadStore.restoreRecords(context.applicationContext, records)
    }

    /** 删除已完成任务的本地文件：自管任务的文件由本应用创建可删；旧系统下载文件无权限，返回 false。 */
    fun deleteFile(context: Context, record: DownloadRecord): Boolean {
        if (!record.managed || record.localUri.isBlank()) return false
        val uri = runCatching { Uri.parse(record.localUri) }.getOrNull() ?: return false
        return runCatching {
            if (uri.scheme == "file") {
                val path = uri.path ?: return@runCatching false
                File(path).delete()
            } else {
                context.applicationContext.contentResolver.delete(uri, null, null) > 0
            }
        }.getOrDefault(false)
    }

    /** 当前状态：自管任务看引擎与记录，旧系统记录查 DownloadManager。 */
    fun stateOf(context: Context, record: DownloadRecord): EngineState {
        if (!record.managed) {
            val status = queryLegacy(context, record.id) ?: return EngineState(DownloadPhase.MISSING)
            return when {
                status.first == DownloadManager.STATUS_SUCCESSFUL -> EngineState(DownloadPhase.DONE, status.second, status.third)
                status.first == DownloadManager.STATUS_FAILED -> EngineState(
                    DownloadPhase.FAILED, status.second, status.third, downloadFailReason(status.fourth), true
                )
                else -> EngineState(DownloadPhase.RUNNING, status.second, status.third)
            }
        }
        if (record.localUri.isNotBlank()) {
            return EngineState(DownloadPhase.DONE, record.doneBytes, record.totalBytes)
        }
        if (record.error.isNotBlank()) {
            return EngineState(DownloadPhase.FAILED, record.doneBytes, record.totalBytes, record.error, record.retryable)
        }
        val live = DownloadEngine.live(record.id)
        if (live != null) return live
        // 没有活动句柄且未失败：进程重启或暂停后读回为「已暂停」，可继续
        return EngineState(DownloadPhase.PAUSED, record.doneBytes, record.totalBytes)
    }

    /** 最近正在使用的连接数（界面或工具展示用）。 */
    fun connectionsOf(record: DownloadRecord): Int = record.connections

    // ── 旧系统下载（兼容） ──

    private fun queryLegacy(context: Context, id: Long): Quad? {
        val manager = runCatching { context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager }.getOrNull() ?: return null
        return runCatching {
            manager.query(DownloadManager.Query().setFilterById(id))?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                val done = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                val total = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                val reason = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                Quad(status, done, total, reason)
            }
        }.getOrNull()
    }

    private fun removeLegacyTask(context: Context, id: Long) {
        runCatching {
            val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            manager.remove(id)
        }.onFailure { FileLog.log(TAG, "系统下载删除失败 id=" + id) }
    }

    private data class Quad(val first: Int, val second: Long, val third: Long, val fourth: Int)

    /** 旧系统下载失败原因（DownloadManager.COLUMN_REASON）的中文说明。 */
    fun downloadFailReason(reason: Int): String = when (reason) {
        DownloadManager.ERROR_INSUFFICIENT_SPACE -> "设备空间不足"
        DownloadManager.ERROR_DEVICE_NOT_FOUND -> "存储设备不可用"
        DownloadManager.ERROR_HTTP_DATA_ERROR -> "网络数据错误"
        DownloadManager.ERROR_UNHANDLED_HTTP_CODE -> "服务器返回了异常状态"
        DownloadManager.ERROR_FILE_ALREADY_EXISTS -> "同名文件已存在"
        DownloadManager.ERROR_FILE_ERROR -> "文件读写失败"
        DownloadManager.ERROR_CANNOT_RESUME -> "无法续传"
        DownloadManager.ERROR_TOO_MANY_REDIRECTS -> "重定向过多"
        DownloadManager.ERROR_UNKNOWN -> "未知错误"
        else -> "网络不可用"
    }

    // ── 落位 ──

    private fun destinationOf(record: DownloadRecord): Dest {
        if (record.scope == SCOPE_ASSISTANT && record.targetPath.isNotBlank()) {
            return Dest.FilePath(File(record.targetPath))
        }
        return Dest.Public(record.subDir)
    }

    private fun saveToFile(target: File, part: File, mimeHint: String): Pair<String, String> {
        target.parentFile?.mkdirs()
        part.copyTo(target, overwrite = true)
        return Uri.fromFile(target).toString() to mimeHint.ifBlank { guessMimeOf(target.name) }
    }

    private fun saveToPublic(app: Context, record: DownloadRecord, subDir: String, part: File): Pair<String, String> {
        val mime = record.mimeType.ifBlank { guessMimeOf(record.name) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = app.contentResolver
            val relative = Environment.DIRECTORY_DOWNLOADS + if (subDir.isEmpty()) "" else "/" + subDir
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, record.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = resolver.insert(collection, values) ?: throw IOException("无法在下载目录创建文件")
            try {
                val output = resolver.openOutputStream(uri) ?: throw IOException("无法写入下载目录")
                output.use { out -> part.inputStream().use { it.copyTo(out, 64 * 1024) } }
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                return uri.toString() to mime
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
        }
        val candidates = listOfNotNull(
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), subDir),
            app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.let { if (subDir.isEmpty()) it else File(it, subDir) }
        )
        var lastError: Exception? = null
        for (dir in candidates) {
            try {
                if (!dir.exists() && !dir.mkdirs()) continue
                val target = File(dir, uniqueNameAgainst(dir.list()?.toSet().orEmpty(), record.name))
                part.copyTo(target, overwrite = false)
                return Uri.fromFile(target).toString() to mime
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw IOException("无法保存到下载目录", lastError)
    }

    private fun existingNames(app: Context, subDir: String): Set<String> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return runCatching {
                val relative = Environment.DIRECTORY_DOWNLOADS + if (subDir.isEmpty()) "" else "/" + subDir
                val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val names = mutableSetOf<String>()
                app.contentResolver.query(
                    collection,
                    arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                    MediaStore.MediaColumns.RELATIVE_PATH + " IN (?, ?)",
                    arrayOf(relative, relative + "/"),
                    null
                )?.use { cursor ->
                    while (cursor.moveToNext()) cursor.getString(0)?.let { names.add(it) }
                }
                names
            }.getOrDefault(emptySet())
        }
        val publicDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), subDir)
        val dirs = listOfNotNull(publicDir, app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS))
        return dirs.flatMap { it.list()?.toList().orEmpty() }.toSet()
    }
}

/** 按文件名推断 MIME 类型；推断不出时用通用二进制。 */
fun guessMimeOf(name: String): String {
    val ext = name.substringAfterLast('.', "").lowercase()
    if (ext.isEmpty()) return "application/octet-stream"
    return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
}

/** 在已存在的文件名集合里取一个不重名的名字：重名时按「名称 (序号).扩展名」递增。 */
fun uniqueNameAgainst(existing: Set<String>, rawName: String): String {
    val cleaned = rawName.replace('/', '_').replace('\\', '_').trim()
    val name = cleaned.ifBlank { "download" }
    if (name !in existing) return name
    val dot = name.lastIndexOf('.')
    val base = if (dot > 0) name.substring(0, dot) else name
    val ext = if (dot > 0) name.substring(dot) else ""
    var index = 1
    while (true) {
        val candidate = base + " (" + index + ")" + ext
        if (candidate !in existing) return candidate
        index++
    }
}

private fun isHttpUrl(url: String): Boolean {
    val lower = url.trim().lowercase()
    return lower.startsWith("http://") || lower.startsWith("https://")
}

/** 地址的 host 部分（取不到时返回原地址）；供日志用。 */
internal fun browserHostOfUrl(url: String): String = runCatching {
    val uri = Uri.parse(url)
    uri.host ?: url
}.getOrDefault(url)
