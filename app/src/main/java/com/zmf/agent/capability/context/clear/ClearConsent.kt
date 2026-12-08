package com.zmf.agent.capability.context.clear

import java.util.concurrent.ConcurrentHashMap

/**
 * 一次清空授权的回执。
 *
 * @param until 有效期终点（毫秒时间戳）：到这一刻之后授权自动作废
 * @param minutes 剩余分钟数，供提示条直接写进文案——文案不写死「5 分钟」，改有效期时不用同步改文案
 */
data class ClearGrant(val until: Long, val minutes: Int)

/**
 * 清空授权：用户在输入框发 `/clear` 产生，助手在其有效期内调用 `context_clear` 消费。
 *
 * 职责只有「记下谁在多长时间内被允许清空一次」，不执行清空、不写会话、不碰界面；
 * 清空本身在 [ContextClear]，执行时机在回合结束。
 *
 * 与 DSH `dsh-handover` 的对应关系：对应其 `lib/consent.mjs` 的 `grantConsent` / `checkConsent` /
 * `consumedConsent`——同样是「用户发一条指令 = 授予一次性授权，助手自己动手，工具侧校验并消费」。
 *
 * 差异及理由：DSH 把授权落盘到 `~/.dsh/storages/dsh-handover.consent.json`，我们用进程内 [Map]。
 * 清空授权的生命周期本就与进程内的回合绑定——授权存在的前提是「助手马上要在本进程里跑下一轮」，
 * 进程重启后既没有待执行的回合，也没有可续的提示段，落盘只会留下一条无人消费的过期授权。
 */
object ClearConsent {

    /** 有效期（分钟）：与提示条文案、工具回执同源。 */
    const val TTL_MINUTES = 5

    private const val TTL_MS = TTL_MINUTES * 60_000L

    /**
     * 授权表：会话 id → 授权条目。
     *
     * 用并发表而不是普通 [MutableMap]：`/clear` 在主线程写，提示段装配与工具调用在读。
     */
    private val grants = ConcurrentHashMap<String, Entry>()

    private data class Entry(val until: Long, val note: String)

    /**
     * 授予一次授权，覆盖该会话此前的授权。
     *
     * @param note 授权来源的说明（当前固定是输入框 `/clear`），只供日志与回执引用，不参与判定
     * @param now 当前时刻，测试用来伪造过期
     * @return 有效期终点与剩余分钟数
     */
    fun grant(sessionId: String, note: String = "", now: Long = System.currentTimeMillis()): ClearGrant {
        val until = now + TTL_MS
        if (sessionId.isNotBlank()) grants[sessionId] = Entry(until, note.trim())
        return ClearGrant(until, TTL_MINUTES)
    }

    /** 当前是否持有有效授权；过期条目顺手清掉，避免长驻会话堆着一张永不消费的表。 */
    fun peek(sessionId: String, now: Long = System.currentTimeMillis()): Boolean {
        val entry = grants[sessionId] ?: return false
        if (entry.until > now) return true
        grants.remove(sessionId, entry)
        return false
    }

    /**
     * 消费授权：成功返回 true，且此后 `peek` 必为 false。
     *
     * 一次性由这里保证——只有「取走」这一步是原子的，先 `peek` 再 `consume` 会让两次并发调用都通过。
     */
    fun consume(sessionId: String, now: Long = System.currentTimeMillis()): Boolean {
        val entry = grants[sessionId] ?: return false
        if (entry.until <= now) {
            grants.remove(sessionId, entry)
            return false
        }
        return grants.remove(sessionId, entry)
    }

    /** 撤销授权：清空执行完、会话被删、用户撤回时调用。 */
    fun revoke(sessionId: String) {
        grants.remove(sessionId)
    }

    /** 当前授权的说明文字；无授权或已过期时为空串。 */
    fun noteOf(sessionId: String, now: Long = System.currentTimeMillis()): String {
        val entry = grants[sessionId] ?: return ""
        return if (entry.until > now) entry.note else ""
    }

    /** 清空全部授权；仅测试使用。 */
    fun reset() {
        grants.clear()
    }
}
