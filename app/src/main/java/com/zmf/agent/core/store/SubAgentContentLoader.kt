package com.zmf.agent.core.store

import android.content.Context
import com.zmf.agent.core.log.FileLog

/**
 * 子智能体正文懒加载与单槽缓存。
 *
 * 进入或切换主会话时不加载任何成员正文；只有用户打开某个成员时才按子会话 id 读取一次。
 * 进程内最多缓存 1 份完整正文；切换成员前释放旧槽，返回、切换主会话、归档、删除、
 * 后台回收与内存压力时调用 [release]。摘要索引与统计不占用正文缓存。
 */
object SubAgentContentLoader {

    private const val TAG = "subagent-content"

    @Volatile
    private var cachedId: String? = null

    @Volatile
    private var cached: ChatSession? = null

    /** 当前缓存槽的成员 id；空串或 null 表示没有缓存正文。 */
    fun currentId(): String? = cachedId

    /**
     * 按子会话 id 读取成员正文；已有其他成员缓存时先释放。
     * 读取失败或记录不存在返回 null，不回退到主会话正文。
     */
    @Synchronized
    fun load(context: Context, childSessionId: String): ChatSession? {
        if (childSessionId.isBlank()) return null
        if (cachedId == childSessionId) return cached
        releaseLocked()
        val loaded = runCatching { SessionStore.loadOne(context.applicationContext, childSessionId) }
            .getOrNull()
        if (loaded == null) {
            FileLog.log(TAG, "正文读取失败或记录不存在：" + childSessionId)
            return null
        }
        cachedId = childSessionId
        cached = loaded
        FileLog.log(TAG, "载入正文：" + childSessionId)
        return loaded
    }

    /** 释放当前正文缓存；[reason] 只用于日志。 */
    @Synchronized
    fun release(reason: String = "") {
        if (cachedId == null && cached == null) return
        releaseLocked()
        FileLog.log(TAG, "释放正文缓存" + if (reason.isBlank()) "" else "（" + reason + "）")
    }

    /** 只在缓存槽正是该成员时释放，避免释放别的成员。 */
    @Synchronized
    fun releaseIf(childSessionId: String, reason: String = "") {
        if (cachedId != childSessionId) return
        releaseLocked()
        FileLog.log(TAG, "释放正文缓存" + if (reason.isBlank()) "" else "（" + reason + "）：" + childSessionId)
    }

    private fun releaseLocked() {
        val id = cachedId
        cachedId = null
        cached = null
        // SessionStore 的折叠缓存也会保留完整消息；只清本槽不够，必须同批淘汰。
        if (id != null) SessionStore.evictFoldCache(id)
    }
}
