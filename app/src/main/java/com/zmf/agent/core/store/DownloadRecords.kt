package com.zmf.agent.core.store

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * 下载记录的落盘结构：web 浏览器下载与助手下载共用一张表（按 [DownloadRecord.scope] 区分）。
 *
 * 旧版记录（`managed=false`）来自系统 `DownloadManager`，只有 id、文件名、来源地址与入队时刻；
 * 自管下载引擎的任务（`managed=true`）另记本地地址、进度、子目录、类型、失败原因与连接数。
 * 新字段全部带默认值，旧 JSON 可直接读回；落盘文件名沿用 `web_downloads` 以兼容旧数据。
 */
data class DownloadRecord(
    val id: Long,
    val name: String,
    val url: String,
    val time: Long,
    /** 自管引擎任务：true；旧版系统 DownloadManager 记录：false。 */
    val managed: Boolean = false,
    /** 完成后的本地地址（content:// 或 file://）；未完成或失败为空串。 */
    val localUri: String = "",
    /** 已下载字节数。 */
    val doneBytes: Long = 0,
    /** 文件总字节数；未知为 -1。 */
    val totalBytes: Long = -1,
    /** 保存的子目录（相对公共「下载」目录）；空串为根。 */
    val subDir: String = "",
    /** 文件类型；空串时按文件名推断。 */
    val mimeType: String = "",
    /** 失败原因（给用户看的一句话）；空串表示没有失败。 */
    val error: String = "",
    /** 失败是否可重试。 */
    val retryable: Boolean = true,
    /** 来源域：`browser`（浏览器下载页）或 `assistant`（助手 download_file 工具）。 */
    val scope: String = "browser",
    /** 实际使用的连接数（自管任务；单连接或旧记录为 1）。 */
    val connections: Int = 1,
    /** 助手指定的目标文件绝对路径（仅 assistant 域使用；空串表示落在公共「下载」目录）。 */
    val targetPath: String = "",
    /** 归属会话 id；旧记录为空串，首次访问时归入当前会话一次。 */
    val sessionId: String = ""
)

/** 下载记录的 JSON 编解码；旧版条目缺的字段按默认值补齐。 */
object DownloadCodec {
    fun encode(entries: List<DownloadRecord>): String {
        val array = JSONArray()
        entries.forEach {
            array.put(
                JSONObject()
                    .put("id", it.id)
                    .put("name", it.name)
                    .put("url", it.url)
                    .put("time", it.time)
                    .put("managed", it.managed)
                    .put("localUri", it.localUri)
                    .put("doneBytes", it.doneBytes)
                    .put("totalBytes", it.totalBytes)
                    .put("subDir", it.subDir)
                    .put("mimeType", it.mimeType)
                    .put("error", it.error)
                    .put("retryable", it.retryable)
                    .put("scope", it.scope)
                    .put("connections", it.connections)
                    .put("targetPath", it.targetPath)
                    .put("sessionId", it.sessionId)
            )
        }
        return array.toString()
    }

    fun decode(raw: String?): List<DownloadRecord> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                val obj = array.optJSONObject(i) ?: return@mapNotNull null
                val id = obj.optLong("id")
                if (id <= 0L) return@mapNotNull null
                DownloadRecord(
                    id = id,
                    name = obj.optString("name"),
                    url = obj.optString("url"),
                    time = obj.optLong("time"),
                    managed = obj.optBoolean("managed", false),
                    localUri = obj.optString("localUri"),
                    doneBytes = obj.optLong("doneBytes"),
                    totalBytes = obj.optLong("totalBytes", -1L),
                    subDir = obj.optString("subDir"),
                    mimeType = obj.optString("mimeType"),
                    error = obj.optString("error"),
                    retryable = obj.optBoolean("retryable", true),
                    scope = obj.optString("scope", "browser").ifBlank { "browser" },
                    connections = obj.optInt("connections", 1).coerceAtLeast(1),
                    targetPath = obj.optString("targetPath"),
                    sessionId = obj.optString("sessionId")
                )
            }
        }.getOrDefault(emptyList())
    }
}

/** 下载记录的落盘持有者：全局一张表，新记录插在最前；纯 CRUD，不做任务调度。 */
object DownloadStore {
    private const val PREFS_NAME = "web_downloads"

    /** 自管任务 id 的起点：远大于系统 DownloadManager 的自增 id，两者不混用。 */
    private const val MANAGED_ID_BASE = 1_000_000_000_000L

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun entries(context: Context): List<DownloadRecord> =
        DownloadCodec.decode(prefs(context).getString("list", null))

    fun find(context: Context, id: Long): DownloadRecord? =
        entries(context).firstOrNull { it.id == id }

    /** 自管任务的新 id：基准值加当前毫秒，与现存记录不重号。 */
    fun nextManagedId(context: Context): Long {
        val existing = entries(context).map { it.id }.toSet()
        var id = MANAGED_ID_BASE + System.currentTimeMillis()
        while (id in existing) id++
        return id
    }

    /** 旧版系统下载记录入队（文件名、地址与入队时刻）。 */
    fun addLegacy(context: Context, id: Long, name: String, url: String) {
        val prefs = prefs(context)
        val next = listOf(DownloadRecord(id, name, url, System.currentTimeMillis())) +
            DownloadCodec.decode(prefs.getString("list", null))
        prefs.edit().putString("list", DownloadCodec.encode(next)).apply()
    }

    /** 写入一条自管任务记录（插在最前）。 */
    fun insert(context: Context, entry: DownloadRecord) {
        val prefs = prefs(context)
        val next = listOf(entry) + DownloadCodec.decode(prefs.getString("list", null)).filterNot { it.id == entry.id }
        prefs.edit().putString("list", DownloadCodec.encode(next)).apply()
    }

    /** 按 id 就地改写一条记录；记录已被删除时不动（不复活）。 */
    fun update(context: Context, id: Long, transform: (DownloadRecord) -> DownloadRecord) {
        val prefs = prefs(context)
        val current = DownloadCodec.decode(prefs.getString("list", null))
        if (current.none { it.id == id }) return
        val next = current.map { if (it.id == id) transform(it) else it }
        prefs.edit().putString("list", DownloadCodec.encode(next)).apply()
    }

    /** 只删清单记录（不动文件与任务）。 */
    fun removeRecord(context: Context, ids: Collection<Long>) {
        if (ids.isEmpty()) return
        val set = ids.toSet()
        val prefs = prefs(context)
        val next = DownloadCodec.decode(prefs.getString("list", null)).filterNot { it.id in set }
        prefs.edit().putString("list", DownloadCodec.encode(next)).apply()
    }

    /** 撤销删除记录：按入队时刻倒序写回。 */
    fun restoreRecords(context: Context, entries: List<DownloadRecord>) {
        if (entries.isEmpty()) return
        val prefs = prefs(context)
        val current = DownloadCodec.decode(prefs.getString("list", null))
        val merged = (current + entries)
            .distinctBy { it.id }
            .sortedByDescending { it.time }
        prefs.edit().putString("list", DownloadCodec.encode(merged)).apply()
    }

    /** 清空全部记录。 */
    fun clearAll(context: Context) {
        prefs(context).edit().remove("list").apply()
    }
}
