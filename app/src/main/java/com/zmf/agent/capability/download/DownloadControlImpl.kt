package com.zmf.agent.capability.download

import android.content.Context
import com.zmf.agent.capability.port.DomResult
import com.zmf.agent.capability.port.DownloadControl
import com.zmf.agent.core.store.DownloadRecord
import com.zmf.agent.core.store.DownloadStore
import com.zmf.agent.infra.download.DownloadEngine
import com.zmf.agent.infra.download.DownloadHub
import com.zmf.agent.infra.download.DownloadPhase
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.io.File

/**
 * 下载控制端口实现：转接 [DownloadHub] 的任务操作与记录查询。
 *
 * 任务记录与浏览器下载共用一张表（`scope=assistant`）；本实现不含界面逻辑，
 * 等待完成只做有上限的状态轮询，不阻塞主线程。
 */
object DownloadControlImpl : DownloadControl {

    @Volatile
    private var app: Context? = null

    override fun bind(context: Context) {
        app = context.applicationContext
    }

    private fun appOrNull(): Context? = app

    private fun unavailable(): DomResult =
        DomResult.Failure("E_SERVICE_UNAVAILABLE", "下载服务尚未就绪：该错误不能通过调整参数解决，请重启应用后再试")

    override suspend fun start(
        sessionId: String,
        url: String,
        targetFile: File?,
        name: String?,
        connections: Int,
        waitSeconds: Int
    ): DomResult {
        val context = appOrNull() ?: return unavailable()
        val lower = url.trim().lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return DomResult.Failure("E_INVALID_ARGUMENT", "url 必须以 http:// 或 https:// 开头；其他协议不支持")
        }
        val count = connections.coerceIn(1, DownloadEngine.MAX_CONNECTIONS)
        val record = if (targetFile != null) {
            DownloadHub.startToFile(context, url, targetFile, count, DownloadHub.SCOPE_ASSISTANT, sessionId = sessionId)
        } else {
            DownloadHub.startPublic(
                context = context,
                url = url,
                name = name,
                mime = null,
                subDir = "",
                scope = DownloadHub.SCOPE_ASSISTANT,
                connections = count,
                sessionId = sessionId
            )
        } ?: return DomResult.Failure("E_DOWNLOAD_START_FAILED", "无法开始下载：请检查下载地址与应用运行状态后重试")
        // 有上限地等待完成或失败；超时仍返回任务 id 与当前状态，后续用 status 查询
        val deadline = System.currentTimeMillis() + waitSeconds.coerceAtLeast(0) * 1000L
        while (waitSeconds > 0 && System.currentTimeMillis() < deadline) {
            val latest = DownloadStore.find(context, record.id) ?: break
            val state = DownloadHub.stateOf(context, latest)
            if (state.phase == DownloadPhase.DONE || state.phase == DownloadPhase.FAILED) break
            delay(200L)
        }
        val latest = DownloadStore.find(context, record.id) ?: record
        return payloadOf(context, latest)
    }

    override suspend fun status(sessionId: String, id: Long): DomResult {
        val context = appOrNull() ?: return unavailable()
        val record = ownedRecord(context, sessionId, id) ?: return notFound(id)
        return payloadOf(context, record)
    }

    override suspend fun pause(sessionId: String, id: Long): DomResult {
        val context = appOrNull() ?: return unavailable()
        val record = ownedRecord(context, sessionId, id) ?: return notFound(id)
        if (!record.managed) {
            return DomResult.Failure("E_NOT_SUPPORTED", "旧版系统下载记录不支持暂停：请提示用户在系统下载管理中处理")
        }
        DownloadHub.pause(context, id)
        return payloadOf(context, record)
    }

    override suspend fun resume(sessionId: String, id: Long): DomResult {
        val context = appOrNull() ?: return unavailable()
        val record = ownedRecord(context, sessionId, id) ?: return notFound(id)
        if (!record.managed) {
            return DomResult.Failure("E_NOT_SUPPORTED", "旧版系统下载记录不支持继续或重试")
        }
        DownloadHub.resume(context, id)
        return payloadOf(context, record)
    }

    override suspend fun cancel(sessionId: String, id: Long): DomResult {
        val context = appOrNull() ?: return unavailable()
        ownedRecord(context, sessionId, id) ?: return notFound(id)
        DownloadHub.cancel(context, id)
        return DomResult.Ok(
            JSONObject()
                .put("ok", true)
                .put("id", id)
                .put("removed", true)
                .toString()
        )
    }

    private fun notFound(id: Long): DomResult =
        DomResult.Failure("E_NOT_FOUND", "下载记录里没有这个 id：" + id + "；请使用 start 返回的 id 查询")

    private fun ownedRecord(context: Context, sessionId: String, id: Long): DownloadRecord? {
        val record = DownloadStore.find(context, id) ?: return null
        if (record.scope != DownloadHub.SCOPE_ASSISTANT) return null
        if (record.sessionId.isNotBlank() && sessionId.isNotBlank() && record.sessionId != sessionId) return null
        return record
    }

    private fun payloadOf(context: Context, record: DownloadRecord): DomResult {
        val state = DownloadHub.stateOf(context, record)
        val obj = JSONObject()
            .put("ok", true)
            .put("id", record.id)
            .put("name", record.name)
            .put("url", record.url)
            .put("phase", state.phase.name.lowercase())
            .put("done", state.done)
            .put("total", state.total)
            .put("error", state.error)
            .put("local_uri", record.localUri)
            .put("target_path", record.targetPath)
            .put("connections", record.connections)
            .put("managed", record.managed)
        return DomResult.Ok(obj.toString())
    }
}
