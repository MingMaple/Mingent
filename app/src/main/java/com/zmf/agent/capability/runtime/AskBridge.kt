package com.zmf.agent.capability.runtime

import com.zmf.agent.core.log.FileLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** 一个可选项：标签用于展示与回传，说明用于补充该选项的后果或适用范围。 */
data class AskOption(
    val label: String,
    val description: String = ""
)

/**
 * 一道提问。
 *
 * [id] 由调用方生成并在一次请求内保持唯一，界面按它回传作答；
 * [header] 为界面上的短标题，[options] 至少两项；[multiSelect] 与 [allowCustom] 决定作答形式。
 */
data class AskQuestion(
    val id: String,
    val question: String,
    val header: String,
    val options: List<AskOption>,
    val multiSelect: Boolean = false,
    val allowCustom: Boolean = true
)

/**
 * 一道提问的作答。
 *
 * [selected] 存放被选中的选项标签；[custom] 为用户补充的自由文本，未填写时为 null；
 * [skipped] 表示用户明确跳过了该题，其含义不等同于「没有作答」。
 */
data class AskAnswer(
    val id: String,
    val selected: List<String> = emptyList(),
    val custom: String? = null,
    val skipped: Boolean = false
)

/** 界面返回的一组作答；题目与作答通过 [AskAnswer.id] 对应。 */
data class AskResponse(val answers: List<AskAnswer> = emptyList())

/**
 * 一次提问请求：令牌用于提交与撤销。
 *
 * [timeoutMs] 为等待上限；**null 表示不限制**（一直等到用户作答），
 * 界面据此不显示倒计时，也不做本地超时收尾。
 */
data class AskRequest(
    val token: String,
    val sessionId: String,
    val questions: List<AskQuestion>,
    val timeoutMs: Long?
)

/**
 * 提问通道：工具侧发起请求，界面侧展示并回传作答。
 *
 * 本对象只负责绑定与未决状态管理，不依赖聊天界面实现，避免 feature 之间互相引用。
 * 未绑定端口时 [ask] 返回 null，调用方据此回报「无界面」。
 */
object AskBridge {

    /** 界面侧实现的窄接口；[submit] 与 [cancel] 由界面或桥的持有者调用。 */
    interface Port {
        /** 展示提问并等待作答；界面无法展示时返回 null。 */
        suspend fun ask(request: AskRequest): AskResponse?

        /** 提交指定令牌的作答；令牌不存在或已结算时无副作用。 */
        fun submit(token: String, answers: List<AskAnswer>)

        /** 撤销指定会话的未决提问；[reason] 仅用于说明撤销原因。 */
        fun cancel(sessionId: String, reason: String)

        /**
         * 把指定会话的等待时限推后 [extraMs]（「延长 1 分钟」）。
         *
         * 时限由界面侧执行：界面持有时限的真相，工具只等待结算。返回 false 表示没有可延长的未决提问。
         */
        fun extend(sessionId: String, extraMs: Long): Boolean = false

        /** 上一次结算的原因；工具据此区分「超时」与「用户关闭」。 */
        fun settlementOf(sessionId: String): AskSettlement? = null
    }

    /** 未决提问的结算原因。 */
    enum class AskSettlement { TIMEOUT, CLOSED, STOPPED }

    private val lock = Any()

    /** 已占用的会话：同一会话同时只允许存在一个未决提问。 */
    private val pendingSessions = HashSet<String>()

    /** 已占用的令牌：用于识别重复请求并配合会话集合完成清理。 */
    private val pendingTokens = HashSet<String>()

    /** 等待界面绑定的发起方；界面绑定后一次性唤醒。 */
    private val portWaiters = ArrayList<CompletableDeferred<Port>>()

    /**
     * 当前绑定的界面实现；未绑定时为 null。
     *
     * 绑定或解绑都经同一份锁同步：拿到端口前若恰逢绑定，不能错过唤醒。
     */
    @Volatile
    var port: Port? = null
        set(value) {
            field = value
            if (value == null) return
            val waiting = synchronized(lock) {
                val copy = portWaiters.toList()
                portWaiters.clear()
                copy
            }
            waiting.forEach { it.complete(value) }
        }

    /**
     * 等待界面绑定；[timeoutMs] 为 null 表示一直等待（与提问本身「不限时」一致）。
     *
     * 后台运行时 Activity 可能在进程存活期间被销毁，组合尚未重建时 [port] 为空。
     * 此时不能直接返回「无界面」：调用方默认不限时，用户回到应用后界面重新绑定，
     * 提问仍应出现并等待作答。只有显式给了时限且时限内未等到界面才返回 null。
     */
    private suspend fun awaitPort(timeoutMs: Long?): Port? {
        port?.let { return it }
        val waiter = CompletableDeferred<Port>()
        val immediate = synchronized(lock) {
            val bound = port
            if (bound == null) portWaiters.add(waiter)
            bound
        }
        if (immediate != null) return immediate
        return try {
            if (timeoutMs == null) {
                waiter.await()
            } else {
                withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) { waiter.await() }
            }
        } finally {
            synchronized(lock) { portWaiters.remove(waiter) }
        }
    }

    /**
     * 发起一次提问并等待界面作答。
     *
     * 未绑定端口时先等待界面绑定；不限时的提问会一直等到界面可用，避免后台调用被立即判成无界面。
     * 只有显式时限届满仍未绑定，或界面实现返回 null 时，调用方才收到 null。
     * 同一会话已有未决提问时抛出 [IllegalStateException]，由调用方折算为明确的业务错误。
     * 无论正常返回、超时还是取消，占用状态都会在 finally 中释放。
     */
    suspend fun ask(request: AskRequest): AskResponse? {
        val waited = port == null
        if (waited) {
            FileLog.log(
                "ask",
                "界面尚未绑定，等待界面出现后再显示提问：会话=" + request.sessionId +
                    "，时限=" + (request.timeoutMs?.let { it.toString() + "ms" } ?: "不限")
            )
        }
        val target = awaitPort(request.timeoutMs)
        if (target == null) {
            if (waited) {
                FileLog.log("ask", "等待界面绑定超时，取消本次提问：会话=" + request.sessionId)
            }
            return null
        }
        if (waited) {
            FileLog.log("ask", "界面已绑定，继续显示提问：会话=" + request.sessionId)
        }
        synchronized(lock) {
            if (request.sessionId in pendingSessions || request.token in pendingTokens) {
                throw IllegalStateException("当前会话已有未决提问")
            }
            pendingSessions.add(request.sessionId)
            pendingTokens.add(request.token)
        }
        try {
            return target.ask(request)
        } finally {
            synchronized(lock) {
                pendingSessions.remove(request.sessionId)
                pendingTokens.remove(request.token)
            }
        }
    }

    /** 提交作答；未绑定端口时无副作用。 */
    fun submit(token: String, answers: List<AskAnswer>) {
        port?.submit(token, answers)
    }

    /** 撤销提问；未绑定端口时无副作用。 */
    fun cancel(sessionId: String, reason: String) {
        port?.cancel(sessionId, reason)
    }
}
