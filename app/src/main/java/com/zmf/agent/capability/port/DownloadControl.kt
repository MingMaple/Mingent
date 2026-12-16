package com.zmf.agent.capability.port

import android.content.Context
import java.io.File

/**
 * 下载控制端口：助手发起与操作多连接分段下载任务。
 *
 * 与浏览器的 `browser_downloads` 共用 [com.zmf.agent.infra.download.DownloadHub] 的同一份记录与引擎；
 * 本端口只服务 `download_file` 工具写入与管理的 `assistant` 域任务。
 * 返回值为 [DomResult]，成功时 payload 为 JSON 字符串（含 id、name、phase、done、total 等字段）。
 */
interface DownloadControl {

    /** 绑定应用 Context；下载任务与记录都需要它。 */
    fun bind(context: Context)

    /**
     * 开始一个下载任务。
     *
     * @param url 下载地址（http 或 https）。
     * @param targetFile 目标文件；为 null 时落到公共「下载」目录（由文件名推断）。
     * @param name 建议文件名（仅 public 目标使用；为空时按地址推断）。
     * @param connections 连接数（1–8）。
     * @param waitSeconds 等待完成的最长秒数（0 表示只入队不等待）。
     */
    suspend fun start(
        sessionId: String,
        url: String,
        targetFile: File?,
        name: String?,
        connections: Int,
        waitSeconds: Int
    ): DomResult

    /** 查询任务状态。 */
    suspend fun status(sessionId: String, id: Long): DomResult

    /** 暂停任务（保留已下载部分与分段位置）。 */
    suspend fun pause(sessionId: String, id: Long): DomResult

    /** 继续或重试任务（从暂停位置续传）。 */
    suspend fun resume(sessionId: String, id: Long): DomResult

    /** 取消任务并删除记录（未完成部分丢弃）。 */
    suspend fun cancel(sessionId: String, id: Long): DomResult
}
