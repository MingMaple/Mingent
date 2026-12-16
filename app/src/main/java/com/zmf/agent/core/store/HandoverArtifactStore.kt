package com.zmf.agent.core.store

import android.content.Context
import com.zmf.agent.core.log.FileLog
import java.io.File

/**
 * 会话锚点与微快照的落盘：`context/anchor/<会话 id>.md` 与 `context/snapshot/<会话 id>.md`。
 *
 * 两者都是压缩前写入的派生产物；旧份归档到各自目录的 `archive/<会话 id>/`，
 * 锚点保留最近 3 代，微快照保留最近 8 份。写失败只记日志，不阻断主请求。
 */
object HandoverArtifactStore {

    private const val TAG = "handover-artifact"
    const val ANCHOR_DIR = "anchor"
    const val SNAPSHOT_DIR = "snapshot"
    const val ANCHOR_GENERATIONS = 3
    const val SNAPSHOT_GENERATIONS = 8

    fun writeAnchor(context: Context, sessionId: String, content: String, at: Long = System.currentTimeMillis()): Boolean =
        writeArtifact(ContextArchiveStore.rootDir(context), ANCHOR_DIR, sessionId, content, at, ANCHOR_GENERATIONS)

    fun writeSnapshot(context: Context, sessionId: String, content: String, at: Long = System.currentTimeMillis()): Boolean =
        writeArtifact(ContextArchiveStore.rootDir(context), SNAPSHOT_DIR, sessionId, content, at, SNAPSHOT_GENERATIONS)

    fun anchorFile(context: Context, sessionId: String): File? =
        liveFile(ContextArchiveStore.rootDir(context), ANCHOR_DIR, sessionId)

    fun snapshotFile(context: Context, sessionId: String): File? =
        liveFile(ContextArchiveStore.rootDir(context), SNAPSHOT_DIR, sessionId)

    fun clear(context: Context, sessionId: String) {
        val root = ContextArchiveStore.rootDir(context)
        for (dir in listOf(ANCHOR_DIR, SNAPSHOT_DIR)) {
            File(File(root, dir), sessionId + ".md").delete()
            File(File(File(root, dir), "archive"), sessionId).deleteRecursively()
        }
    }

    private fun liveFile(root: File, dirName: String, sessionId: String): File? {
        if (sessionId.isBlank()) return null
        val file = File(File(root, dirName), sessionId + ".md")
        return if (file.isFile) file else null
    }

    @Synchronized
    private fun writeArtifact(
        root: File,
        dirName: String,
        sessionId: String,
        content: String,
        at: Long,
        maxGenerations: Int
    ): Boolean {
        if (sessionId.isBlank() || content.isBlank()) return false
        val dir = File(root, dirName)
        val file = File(dir, sessionId + ".md")
        val tmp = File(dir, sessionId + ".md.tmp")
        return try {
            if (!dir.exists()) dir.mkdirs()
            if (tmp.isFile) tmp.delete()
            tmp.writeText(content, Charsets.UTF_8)
            if (file.isFile) archive(root, dirName, sessionId, file, at, maxGenerations)
            if (!tmp.renameTo(file)) {
                if (file.isFile) file.delete()
                if (!tmp.renameTo(file)) {
                    tmp.delete()
                    FileLog.log(TAG, "写入失败，已撤回半份：" + dirName + "/" + sessionId)
                    return false
                }
            }
            true
        } catch (e: Exception) {
            if (tmp.isFile) tmp.delete()
            FileLog.log(TAG, "写入失败（" + dirName + "/" + sessionId + "）：" + (e.message ?: e.javaClass.simpleName))
            false
        }
    }

    private fun archive(
        root: File,
        dirName: String,
        sessionId: String,
        file: File,
        at: Long,
        maxGenerations: Int
    ) {
        try {
            val archiveDir = File(File(File(root, dirName), "archive"), sessionId)
            if (!archiveDir.exists()) archiveDir.mkdirs()
            var stamp = at
            var target = File(archiveDir, stamp.toString() + ".md")
            while (target.exists()) {
                stamp++
                target = File(archiveDir, stamp.toString() + ".md")
            }
            file.copyTo(target, overwrite = false)
            val ordered = archiveDir.listFiles { f -> f.isFile && f.name.endsWith(".md") }
                ?.sortedByDescending { it.name.substringBefore('.').toLongOrNull() ?: 0L }
                ?: return
            ordered.drop(maxGenerations).forEach { it.delete() }
        } catch (e: Exception) {
            FileLog.log(TAG, "归档失败（" + dirName + "/" + sessionId + "）：" + (e.message ?: e.javaClass.simpleName))
        }
    }
}
