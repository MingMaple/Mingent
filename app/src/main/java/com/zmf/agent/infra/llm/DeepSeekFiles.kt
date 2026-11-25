package com.zmf.agent.infra.llm

import android.content.Context
import com.zmf.agent.core.AppPaths
import com.zmf.agent.core.log.FileLog
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * DeepSeek Files API（`POST {root}/files`）：把请求图片先上传，再用 `file_id` 引用。
 *
 * 对齐 DSH 的 `DeepSeekFilesClient` + `DeepSeekFileStore`：
 * - 上传带显式有效期（`expires_after[anchor]=created_at`），本地索引按内容哈希复用，避免每轮重传
 * - 配额超限时删除最旧的自家文件后重试一次
 * - 任何一步失败都返回 null，由调用方整体回退到内联 base64（保证请求始终能发出去）
 *
 * 图片内容哈希对应 DSH 的 variantId：投影是确定性的，同一张图每轮得到同一个哈希，
 * 因此 fileId 可跨回合、跨进程复用；内容变化（重新压缩）自然产生新哈希并重新上传。
 *
 * 索引不落密钥，只是「内容哈希 → fileId」的映射，按端点 + 密钥的摘要分域：
 * 换 Key 或换端点后旧记录不会被误用（服务端也会拒绝不属于该账号的 file_id）。
 */
object DeepSeekFiles {

    private const val TAG = "files"
    private const val FILE_NAME = "deepseek-files.json"
    private const val KEY_RECORDS = "records"
    private const val KEY_SCOPE = "scope"
    private const val KEY_HASH = "hash"
    private const val KEY_FILE_ID = "fileId"
    private const val KEY_EXPIRES_AT = "expiresAt"

    /** DSH 的 `MESSAGES_FILES_BETA`：Messages 文件操作与文件引用图片的必需开关。 */
    private const val FILES_BETA = "files-api-2025-04-14"
    private const val ANTHROPIC_VERSION = "2023-06-01"

    /** DSH 默认有效期 10080 分钟（7 天）与提前刷新窗口 1 小时。 */
    private const val EXPIRY_SECONDS = 10080L * 60
    private const val REFRESH_MARGIN_MILLIS = 3600L * 1000

    /** DSH 的 `MAX_IMAGE_BYTES`：单张图 32MiB。 */
    private const val MAX_IMAGE_BYTES = 32 * 1024 * 1024

    /** 自家上传的文件名前缀，配额回收时只删这些，避免误删同账号其他用途的文件。 */
    private const val OWNER_PREFIX = "mingent-"

    /** DSH 的 `fileQuotaCleanupBatch`：配额回收一次最多删 100 个。 */
    private const val QUOTA_CLEANUP_BATCH = 100

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    /** 进程内索引缓存：null = 尚未读盘。 */
    @Volatile
    private var cache: MutableList<Record>? = null

    private data class Record(
        val scope: String,
        val hash: String,
        val fileId: String,
        val expiresAt: Long
    )

    /**
     * 取这张图的 file_id：命中未过期索引直接复用，否则上传。
     *
     * @param root Files API 的根（已含协议后缀与 `/v1`），如 `https://api.deepseek.com/anthropic/v1`
     * @return file_id；任何失败返回 null（调用方回退内联 base64）
     */
    fun ensureUploaded(
        context: Context,
        root: String,
        apiKey: String,
        bytes: ByteArray,
        mediaType: String
    ): String? {
        if (bytes.isEmpty() || bytes.size > MAX_IMAGE_BYTES) return null
        val scope = scopeOf(root, apiKey)
        val hash = hashOf(mediaType, bytes)
        val now = System.currentTimeMillis()

        loadIndex(context).firstOrNull {
            it.scope == scope && it.hash == hash && it.expiresAt - now > REFRESH_MARGIN_MILLIS
        }?.let { return it.fileId }

        val fileId = uploadOnce(context, root, apiKey, scope, hash, bytes, mediaType) ?: return null
        return fileId
    }

    /** 服务端明确拒绝某个 file_id 时删掉本地映射，下一轮会重新上传。 */
    fun invalidate(context: Context, root: String, apiKey: String, fileId: String) {
        val scope = scopeOf(root, apiKey)
        val list = loadIndex(context)
        val removed = list.removeAll { it.scope == scope && it.fileId == fileId }
        if (removed) saveIndex(context, list)
    }

    // ---- 上传 ----

    private fun uploadOnce(
        context: Context,
        root: String,
        apiKey: String,
        scope: String,
        hash: String,
        bytes: ByteArray,
        mediaType: String
    ): String? {
        val first = upload(root, apiKey, bytes, mediaType)
        val remote = if (first.fileId == null) {
            // 配额类失败：删掉最旧的自家文件再试一次（与 DSH 的 quota recovery 同构）
            if (!first.quota) return null
            val deleted = reclaimOldestOwned(root, apiKey)
            FileLog.log(TAG, "配额已满，回收旧文件 " + deleted + " 个后重试")
            if (deleted == 0) return null
            upload(root, apiKey, bytes, mediaType).fileId
        } else first.fileId

        if (remote == null) return null
        val list = loadIndex(context)
        list.removeAll { it.scope == scope && it.hash == hash }
        list.add(
            Record(
                scope = scope,
                hash = hash,
                fileId = remote,
                expiresAt = System.currentTimeMillis() + EXPIRY_SECONDS * 1000
            )
        )
        // 顺手清掉已过期记录，防止索引无限增长
        val now = System.currentTimeMillis()
        list.removeAll { it.expiresAt <= now }
        saveIndex(context, list)
        FileLog.log(TAG, "图片已上传：" + remote + "（" + (bytes.size / 1024) + "KB）")
        return remote
    }

    /** 上传结果：fileId 为空时 [quota] 表示是否属于配额错误（决定要不要回收后重试）。 */
    private data class UploadResult(val fileId: String?, val quota: Boolean = false)

    private fun upload(root: String, apiKey: String, bytes: ByteArray, mediaType: String): UploadResult {
        val form = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("expires_after[anchor]", "created_at")
            .addFormDataPart("expires_after[seconds]", EXPIRY_SECONDS.toString())
            .addFormDataPart(
                "file",
                OWNER_PREFIX + System.currentTimeMillis() + "." + extensionOf(mediaType),
                bytes.toRequestBody(mediaType.toMediaType())
            )
            .build()
        val request = Request.Builder()
            .url(root + "/files")
            .header("x-api-key", apiKey)
            .header("anthropic-version", ANTHROPIC_VERSION)
            .header("anthropic-beta", FILES_BETA)
            .post(form)
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val quota = response.code == 400 &&
                        Regex("quota|storage|too many files|file count", RegexOption.IGNORE_CASE)
                            .containsMatchIn(text)
                    FileLog.log(TAG, "上传失败 HTTP " + response.code + "：" + text.take(300))
                    return UploadResult(null, quota)
                }
                val obj = runCatching { JSONObject(text) }.getOrNull()
                val id = obj?.optString("id").orEmpty()
                val size = obj?.optInt("size_bytes", -1) ?: -1
                when {
                    id.isEmpty() -> {
                        FileLog.log(TAG, "上传响应缺少 id：" + text.take(300))
                        UploadResult(null)
                    }
                    size >= 0 && size != bytes.size -> {
                        FileLog.log(TAG, "上传响应大小不符：期望 " + bytes.size + "，实际 " + size)
                        UploadResult(null)
                    }
                    else -> UploadResult(id)
                }
            }
        } catch (e: Exception) {
            FileLog.log(TAG, "上传失败：" + e.javaClass.simpleName + " / " + (e.message ?: ""))
            UploadResult(null)
        }
    }

    // ---- 配额回收 ----

    private fun reclaimOldestOwned(root: String, apiKey: String): Int {
        val request = Request.Builder()
            .url(root + "/files?limit=1000")
            .header("x-api-key", apiKey)
            .header("anthropic-version", ANTHROPIC_VERSION)
            .header("anthropic-beta", FILES_BETA)
            .get()
            .build()
        val owned = try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return 0
                val text = response.body?.string().orEmpty()
                val data = runCatching { JSONObject(text).optJSONArray("data") }.getOrNull()
                    ?: return 0
                val items = ArrayList<Pair<String, String>>()
                for (i in 0 until data.length()) {
                    val item = data.optJSONObject(i) ?: continue
                    val name = item.optString("filename")
                    if (!name.startsWith(OWNER_PREFIX)) continue
                    val id = item.optString("id")
                    if (id.isNotEmpty()) items.add(id to name)
                }
                items
            }
        } catch (e: Exception) {
            FileLog.log(TAG, "列举文件失败：" + e.javaClass.simpleName)
            return 0
        }
        var deleted = 0
        for ((id, _) in owned.take(QUOTA_CLEANUP_BATCH)) {
            val del = Request.Builder()
                .url(root + "/files/" + id)
                .header("x-api-key", apiKey)
                .header("anthropic-version", ANTHROPIC_VERSION)
                .header("anthropic-beta", FILES_BETA)
                .delete()
                .build()
            runCatching {
                client.newCall(del).execute().use { if (it.isSuccessful) deleted += 1 }
            }
        }
        return deleted
    }

    // ---- 索引落盘 ----

    private fun indexFile(context: Context): File = AppPaths.dataFile(context, FILE_NAME)

    private fun scopeOf(root: String, apiKey: String): String =
        digest((root.trim().trimEnd('/') + "\u0000" + apiKey).toByteArray(Charsets.UTF_8))

    private fun hashOf(mediaType: String, bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(mediaType.toByteArray(Charsets.UTF_8))
        digest.update(byteArrayOf(0))
        digest.update(bytes)
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun digest(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Synchronized
    private fun loadIndex(context: Context): MutableList<Record> {
        cache?.let { return it }
        val file = indexFile(context)
        if (!file.exists()) return ArrayList<Record>().also { cache = it }
        val text = runCatching { file.readText() }.getOrNull()
        if (text.isNullOrBlank()) return ArrayList<Record>().also { cache = it }
        val list = ArrayList<Record>()
        runCatching {
            val array = JSONObject(text).optJSONArray(KEY_RECORDS) ?: JSONArray()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                list.add(
                    Record(
                        scope = obj.optString(KEY_SCOPE),
                        hash = obj.optString(KEY_HASH),
                        fileId = obj.optString(KEY_FILE_ID),
                        expiresAt = obj.optLong(KEY_EXPIRES_AT, 0)
                    )
                )
            }
        }.onFailure { FileLog.log(TAG, "索引解析失败：" + it) }
        cache = list
        return list
    }

    @Synchronized
    private fun saveIndex(context: Context, list: MutableList<Record>) {
        cache = list
        runCatching {
            val array = JSONArray()
            for (r in list) {
                array.put(
                    JSONObject()
                        .put(KEY_SCOPE, r.scope)
                        .put(KEY_HASH, r.hash)
                        .put(KEY_FILE_ID, r.fileId)
                        .put(KEY_EXPIRES_AT, r.expiresAt)
                )
            }
            val json = JSONObject().put(KEY_RECORDS, array).toString()
            val file = indexFile(context)
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(json)
            if (!tmp.renameTo(file)) {
                file.writeText(json)
                tmp.delete()
            }
        }.onFailure { FileLog.log(TAG, "索引保存失败：" + it) }
    }

    private fun extensionOf(mediaType: String): String = when (mediaType.lowercase()) {
        "image/png" -> "png"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        else -> "jpeg"
    }
}
