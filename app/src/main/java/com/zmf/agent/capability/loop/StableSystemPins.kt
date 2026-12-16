package com.zmf.agent.capability.loop

import java.util.concurrent.ConcurrentHashMap

/**
 * 稳定层在请求视图里的落位状态（进程内存，按会话保存）。
 *
 * 位置 0 是 provider 前缀缓存的第一段，一经发出就固定为 [origin]，此后永不改写；
 * 稳定层文本变化时，把完整的新文本追加到请求末尾。追加文本**不写回 messages**，
 * 所以只要当前文本仍不同于 [origin]，后续每条请求都要在末尾重发同一份新文本，
 * 直到文本再次变化或回到 [origin]。
 *
 * `emitted` 只记录上一次发出的是哪份文本，用于在真正变化时写一行日志；
 * 不能拿它决定「是否追加」，否则新文本只在变化当轮出现一次，下一轮就丢失。
 *
 * messages 不保存 system 消息，稳定层无法从历史重建，故不落盘：
 * 进程重启后映射丢失，首个请求按当时文本重新定 origin（等价于替换一次），这是已知边界。
 */
internal object StableSystemPins {

    /**
     * 一次请求的落位结果。
     *
     * @param origin 位置 0 固定使用的文本
     * @param appended 需要追加到请求末尾的当前文本；null 表示当前文本与位置 0 相同
     * @param changed 当前文本相对上一次发出是否发生变化（只用于日志）
     */
    data class Resolution(val origin: String, val appended: String?, val changed: Boolean)

    private val origins = ConcurrentHashMap<String, String>()
    private val emitted = ConcurrentHashMap<String, String>()

    private fun keyOf(sessionId: String): String = sessionId.ifBlank { "default" }

    /** 已固定的位置 0 文本；尚未发出过该会话的任何请求时为 null。 */
    fun originOf(sessionId: String): String? = origins[keyOf(sessionId)]

    /**
     * 计算本次请求的稳定层落位。
     *
     * 首次见到的文本定为 [origin]；之后只要当前文本不同于 [origin]，
     * [appended] 就每轮都返回当前文本，不因「上次发过」而省略。
     */
    fun resolve(sessionId: String, current: String): Resolution {
        val key = keyOf(sessionId)
        val origin = origins.getOrPut(key) { current }
        val previous = emitted[key] ?: origin
        if (current == origin) {
            if (previous != origin) emitted[key] = origin
            return Resolution(origin, null, changed = previous != origin)
        }
        val changed = current != previous
        if (changed) emitted[key] = current
        return Resolution(origin, current, changed)
    }
}
