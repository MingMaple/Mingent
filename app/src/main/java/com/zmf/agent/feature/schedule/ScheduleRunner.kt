package com.zmf.agent.feature.schedule

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.zmf.agent.capability.config.ApiConfig
import com.zmf.agent.capability.loop.AgentLoop
import com.zmf.agent.capability.loop.AgentUi
import com.zmf.agent.capability.loop.ContextSummaryState
import com.zmf.agent.capability.loop.TurnOutcome
import com.zmf.agent.capability.permission.PermissionStore
import com.zmf.agent.capability.port.DeliveryResult
import com.zmf.agent.capability.port.DeliveryTarget
import com.zmf.agent.capability.port.SessionDelivery
import com.zmf.agent.capability.prompt.PromptInput
import com.zmf.agent.capability.prompt.TtsPromptInjection
import com.zmf.agent.infra.llm.UsageBuckets
import com.zmf.agent.capability.loop.OutputTiming
import com.zmf.agent.core.store.ScheduleStore
import com.zmf.agent.core.store.ScheduleTask
import com.zmf.agent.core.store.SessionComposition
import com.zmf.agent.core.store.SessionUsageDelta
import com.zmf.agent.core.store.foldUsage
import com.zmf.agent.core.store.ChatSession
import com.zmf.agent.core.store.SessionBusy
import com.zmf.agent.core.store.SessionLog
import com.zmf.agent.core.store.SessionStore
import com.zmf.agent.core.store.StorageStore
import com.zmf.agent.core.store.WorkSpaceStore
import com.zmf.agent.core.fs.PathGate
import com.zmf.agent.core.log.FileLog
import com.zmf.agent.core.model.ChatMessage
import com.zmf.agent.core.model.SessionPreference
import com.zmf.agent.core.model.ORIGIN_PEER
import com.zmf.agent.core.model.ORIGIN_SCHEDULE
import com.zmf.agent.core.model.ProducedArtifact
import com.zmf.agent.core.model.ToolCall
import com.zmf.agent.core.model.permissionLevelOfWire
import com.zmf.agent.core.model.wireName
import com.zmf.agent.capability.context.ContextCompactor
import com.zmf.agent.capability.context.contextSummarySystemText
import com.zmf.agent.capability.context.validSummaryUpTo
import com.zmf.agent.capability.prompt.PromptBuilder
import com.zmf.agent.core.llm.CostBook
import com.zmf.agent.core.store.LedgerComposition
import com.zmf.agent.core.store.UsageLedger
import com.zmf.agent.infra.llm.ProviderCatalog
import com.zmf.agent.infra.llm.ProviderStore
import kotlin.math.roundToInt
import com.zmf.agent.core.notify.Notifier
import com.zmf.agent.infra.system.AndroidPermissions
import com.zmf.agent.capability.runtime.AgentForegroundService
import com.zmf.agent.capability.runtime.PlatformAlarms
import com.zmf.agent.capability.tools.AuxUsage
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.ToolRegistry
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.capability.tools.file.present.PresentArtifacts
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import com.zmf.agent.capability.runtime.ChatBridge
import com.zmf.agent.capability.runtime.PeerCollab
import com.zmf.agent.capability.runtime.ScheduleBridge
import com.zmf.agent.capability.runtime.ScheduleInfo
import com.zmf.agent.capability.runtime.SchedulePatch
import com.zmf.agent.capability.runtime.ScheduleSpec
import com.zmf.agent.capability.runtime.ScheduleUpdate
import com.zmf.agent.capability.runtime.SessionDispatchBridge
import com.zmf.agent.infra.llm.ProviderFactory

/**
 * 定时任务的执行端：设置闹钟、到点执行一轮 Agent、将结果写回会话并发送通知。
 *
 * 职责划分：[ScheduleReceiver] 仅转发广播，实际工作在此完成；[ScheduleStore] 只负责数据。
 *
 * 执行一轮需启动常驻前台服务：广播唤醒的进程回到后台后可能被回收，
 * 而一轮 Agent（含工具调用）可能持续数分钟，仅靠 BroadcastReceiver 的 onReceive 执行预算无法维持。
 */
object ScheduleRunner : SessionDelivery, SessionDispatchBridge.Port {

    private const val TAG = "schedule"

    /**
     * peer 投递的最大跳数。
     *
     * 首跳为 1，因此最多允许三条会话依次转投；超过此值即拒绝，避免会话之间形成无需用户参与的循环。
     */
    private const val MAX_PEER_HOP = 2

    /** peer 投递与执行所需的进程级 Context；由组合根在启动时装配。 */
    @Volatile
    private var dispatchApp: Context? = null

    /**
     * 单次任务的工具轮数上限：后台无界面监管，避免无限循环。
     *
     * 单轮上限 48：检索类任务通常需要十余轮搜索与抓取。
     * 达到上限仍由 AgentLoop 的无人值守收尾保证有一段正文，不会整轮空手而归。
     */
    private const val MAX_ROUNDS = 48

    /** 失败重试次数（含首次）：一次网络波动不应导致任务等待整整一个周期。 */
    private const val MAX_ATTEMPTS = 2

    /** 通知正文仅保留开头此长度的文字，完整答复写入会话。 */
    private const val PREVIEW_CHARS = 400

    /** 会话标题取任务名的最大字数（保证侧边栏单行可显示）。 */
    private const val TITLE_CHARS = 20

    /** 已错过触发时刻的任务统一立即执行：若再等待一个周期，用户会认为任务丢失。 */
    private const val IMMEDIATE_DELAY_MS = 5_000L

    /**
     * 打开应用时补跑的时间窗。
     *
     * 闹钟可能被系统延后数分钟到数小时（待机批次、厂商省电策略），此时用户打开应用
     * 才会看到结果。只补最近这段时间内错过的一次：更早的错过说明用户长时间未使用，
     * 按周期继续重排即可，补跑只会推送已经过期的结果。
     */
    private const val CATCH_UP_MS = 6 * 60 * 60 * 1000L

    /**
     * 两次尝试之间的等待。
     *
     * 闹钟把设备从待机唤醒时，网络往往尚未就绪：立即重试会以同一原因再失败一次，
     * 因此留出一段重连时间。等待期间仍持有唤醒锁，不会因休眠而中断。
     */
    private const val RETRY_DELAY_MS = 15_000L

    /**
     * 执行期唤醒锁的持有上限。
     *
     * 正常情况下任务在数分钟内结束；超时用于异常路径兜底，避免协程阻塞时持续耗电。
     */
    private const val WAKE_LOCK_TIMEOUT_MS = 10 * 60 * 1000L

    /**
     * 正在执行的任务 id。
     *
     * 同一条任务可能被两条路径同时触发：闹钟到点与打开应用时的补跑。并发执行会各写一次会话、
     * 各发一条通知，因此同一 id 只允许一个执行体，后来的直接丢弃。
     */
    private val running = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    // ---- 排期 ----

    /**
     * 按任务当前配置计算下一次触发时刻，持久化并设置闹钟，返回持久化后的副本（界面可直接用于刷新列表）。
     *
     * 停用状态下仅取消闹钟；无法计算出未来时刻（once 的时刻已过）时安排为立即执行，
     * 静默不排期比延迟更糟：用户启用开关即期望任务执行。
     */
    fun arm(context: Context, task: ScheduleTask): ScheduleTask {
        val app = context.applicationContext
        if (!task.enabled) {
            cancel(app, task.id)
            return ScheduleStore.upsert(app, task.copy(nextAt = 0L))
        }
        val now = System.currentTimeMillis()
        // 新建、编辑或重新启用：以当前时刻为起点计算一次，不沿用既有的计划时刻（以旧 nextAt 为锚会使首次触发延续旧节奏）
        val computed = ScheduleStore.nextAfter(task.copy(nextAt = 0L), now)
        val nextAt = if (computed > now) computed else now + IMMEDIATE_DELAY_MS
        val stored = ScheduleStore.upsert(app, task.copy(nextAt = nextAt))
        schedule(app, stored)
        return stored
    }

    /** 设置下一次闹钟；停用或未排期时取消，确保数据与闹钟状态一致。 */
    fun schedule(context: Context, task: ScheduleTask) {
        val app = context.applicationContext
        if (!task.enabled || task.nextAt <= 0L) {
            cancel(app, task.id)
            return
        }
        // 平台排期由 capability 的窄口负责：此处只决定「用精确还是非精确」。
        // 一律用 setAlarmClock：本机实测 setExactAndAllowWhileIdle 会被标成 exactAllowReason=compat，
        // 窗口从 9 分钟涨到 1 小时，「精确」名不副实；闹钟式不受该降级影响，代价是状态栏闹钟图标。
        // Android 12 及以上先检查「闹钟与提醒」权限：未授权时只能用非精确闹钟。
        val pi = pendingIntent(app, task.id)
        // 记录实际走到哪条排期路径：事后区分「排上了但被系统丢弃」与「根本没排上」
        val path: String
        if (AndroidPermissions.exactAlarmAllowed(app)) {
            val exact = runCatching { PlatformAlarms.setExact(app, task.nextAt, pi) }
            // 个别机型即使自检通过也会抛出 SecurityException：退回非精确闹钟，
            // 可能延迟数分钟，但必须保证任务最终执行
            exact.exceptionOrNull()?.let { FileLog.log(TAG, "闹钟排不上（" + it + "），改用非精确") }
            if (exact.getOrNull() != true) {
                FileLog.log(TAG, "闹钟式排期未写入，改用非精确")
                runCatching { PlatformAlarms.setInexact(app, task.nextAt, pi) }
                    .onFailure { FileLog.log(TAG, "闹钟排不上：" + it) }
                path = "非精确"
            } else {
                path = "闹钟式"
            }
        } else {
            FileLog.log(TAG, "未获精确闹钟授权，改用非精确闹钟")
            runCatching { PlatformAlarms.setInexact(app, task.nextAt, pi) }
                .onFailure { FileLog.log(TAG, "闹钟排不上：" + it) }
            path = "非精确"
        }
        FileLog.log(TAG, "排期「" + task.title + "」at=" + timeText(task.nextAt) + "（" + path + "）")
    }

    /** 取消一条任务的闹钟（任务删除或停用时调用）。 */
    fun cancel(context: Context, taskId: String) {
        val app = context.applicationContext
        PlatformAlarms.cancel(app, pendingIntent(app, taskId))
    }

    /**
     * 按表把已启用任务的闹钟再设一遍（幂等），用于补上丢失的闹钟。
     *
     * 只在两种时机调用：闹钟把进程唤醒时、用户打开界面时。本项目不设独立巡检闹钟：
     * 定时任务之外的唤醒不在用户预期内，也会额外占用手机性能。
     *
     * 没有公开接口能查询「某个 PendingIntent 的闹钟是否还在」，因此这里不查询、直接重设：
     * 同一 PendingIntent 再次设置会覆盖原闹钟，结果等价于刷新一次。
     * 已过期（nextAt 不在未来）的任务不在此处理，交由 [rescheduleAll] 的补跑与推进逻辑决定，
     * 否则会在唤醒后立刻再触发一轮。
     */
    fun selfCheck(context: Context, excludeId: String? = null) {
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        var armed = 0
        var stale = 0
        for (task in ScheduleStore.load(app)) {
            if (!task.enabled) continue
            if (excludeId != null && task.id == excludeId) continue
            if (task.nextAt <= now) {
                stale++
                continue
            }
            schedule(app, task)
            armed++
        }
        FileLog.log(
            TAG,
            "排期自检：重排 " + armed + " 条，跳过已过期 " + stale + " 条" +
                (if (excludeId != null) "，当前任务由执行体排期" else "")
        )
    }

    /**
     * 重排全部已启用任务的闹钟。
     *
     * 闹钟在重启、应用覆盖更新与被系统强制停止后都会丢失：开机与更新由 [ScheduleBootReceiver] 触发，
     * 每次打开应用时由 MainActivity 再调用一次作为兜底，两个入口均走此方法，避免逻辑分叉。
     *
     * 尚未到达触发时刻的任务保持原计划（每次向后顺延会使「每 60 分钟」的周期逐渐偏移）；
     * 刚错过不久的任务（见 [CATCH_UP_MS]）当场补跑一次，其余已错过的任务重新计算：
     * 周期任务只安排下一次，一次性任务立即执行。
     */
    fun rescheduleAll(context: Context) {
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        var armed = 0
        // 本该在最近几小时内触发、却没有触发的任务：这些是被系统延后的，先补跑再重排
        val overdue = mutableListOf<String>()
        for (task in ScheduleStore.load(app)) {
            if (!task.enabled) {
                cancel(app, task.id)
                continue
            }
            // 已执行过的计划时刻不再补跑：lastRunAt 不早于 nextAt 说明这一刻已经投递过，
            // 残留的旧闹钟或并发写入把 nextAt 写回过期值时不能因此重复执行一次。
            val alreadyRan = task.lastRunAt > 0L && task.lastRunAt >= task.nextAt
            if (task.nextAt in 1..now && now - task.nextAt <= CATCH_UP_MS && !alreadyRan) {
                // 交给 runOnce 推进排期：它先写入「已触发」再计算下一次，不会重复补跑
                overdue += task.id
                continue
            }
            var next = task.nextAt
            if (next <= now) {
                val computed = ScheduleStore.nextAfter(task, now)
                next = if (computed > now) computed else now + IMMEDIATE_DELAY_MS
            }
            val stored = if (next == task.nextAt) task else ScheduleStore.upsert(app, task.copy(nextAt = next))
            schedule(app, stored)
            armed++
        }
        FileLog.log(TAG, "重排 " + armed + " 条已启用任务")
        if (overdue.isNotEmpty()) {
            FileLog.log(TAG, "补跑 " + overdue.size + " 条被系统延后的任务")
            for (id in overdue) fire(app, id)
        }
    }

    // ---- 触发 ----

    /**
     * 闹钟到点：先启动前台服务维持进程存活，再交由应用级协程执行，广播本身立即返回。
     *
     * 前台服务仅保证进程优先级，不保证 CPU 保持唤醒；执行期间必须持有部分唤醒锁，
     * 否则设备进入 Doze 后网络与协程都会停止。唤醒锁设有超时，异常路径也不会永久持有。
     */
    fun fire(context: Context, taskId: String) {
        val app = context.applicationContext
        // 由闹钟冷启动的进程没有界面，ChatViewModel 不会初始化日志：
        // 此处先绑定，否则整轮执行不留任何痕迹，事后无法判断「没触发」还是「触发后失败」
        FileLog.init(app)
        FileLog.log(TAG, "闹钟到点：" + taskId)
        // 被闹钟唤醒是仅有的两个能检修排期的时机之一（另一个是用户打开界面）。
        // 这里按当前 nextAt 把其余已启用任务的闹钟幂等重排，顺带补上丢失的闹钟；
        // 本任务的下一次由 runOnce 认领时排，若这里先推进 nextAt，runOnce 会误判「未到触发时刻」。
        runCatching { selfCheck(app, excludeId = taskId) }
            .onFailure { FileLog.log(TAG, "排期自检异常：" + it) }
        // 前台服务只用于提高进程优先级：启动失败时仍要继续执行，否则整轮静默丢失
        runCatching { AgentForegroundService.start(app) }
            .onFailure { FileLog.log(TAG, "前台服务启动失败：" + it + "，改为普通后台执行") }
        val lock = PlatformAlarms.keepAwake(app, WAKE_LOCK_TIMEOUT_MS)
        if (lock == null) FileLog.log(TAG, "未取得唤醒锁，继续在后台执行")
        PlatformAlarms.scope.launch {
            if (!running.add(taskId)) {
                FileLog.log(TAG, "任务正在执行，忽略重复触发：" + taskId)
                lock?.release()
                return@launch
            }
            try {
                runCatching { runOnce(app, taskId) }
                    .onFailure { FileLog.log(TAG, "任务 " + taskId + " 执行异常：" + it) }
            } finally {
                running.remove(taskId)
                lock?.release()
            }
        }
    }

    /** 执行一次：先记录「已触发」并安排下一次，再请求模型，最后写入会话并发送通知。 */
    private suspend fun runOnce(app: Context, taskId: String) {
        val task = ScheduleStore.load(app).firstOrNull { it.id == taskId }
        if (task == null) {
            FileLog.log(TAG, "任务已不存在，忽略：" + taskId)
            return
        }
        if (!task.enabled) {
            FileLog.log(TAG, "任务已停用，忽略：" + task.title)
            return
        }
        // 残留闹钟：补跑已经把排期推进到未来，同一时刻的旧闹钟随后到达时不再执行第二次。
        // 留 2 秒余量：系统可能提前交付，这不是残留。
        if (task.nextAt > System.currentTimeMillis() + 2_000L) {
            FileLog.log(TAG, "「" + task.title + "」未到触发时刻，忽略（已排到 " + timeText(task.nextAt) + "）")
            schedule(app, task)
            return
        }

        // 目标会话已归档或已删除：直接关闭开关，等用户到设置里重新编辑该任务。
        // 不新建替代会话、也不静默跳过——跳过会让任务每轮空转到下一个周期，用户无从察觉。
        val bound = task.targetSessionId?.takeIf { it.isNotEmpty() }
        if (bound != null) {
            val target = SessionStore.load(app).firstOrNull { it.id == bound }
            if (target == null || target.archived) {
                val reason = if (target == null) "目标会话已删除" else "目标会话已归档"
                ScheduleStore.upsert(
                    app,
                    task.copy(enabled = false, nextAt = 0L, targetSessionId = null)
                )
                cancel(app, taskId)
                FileLog.log(TAG, "「" + task.title + "」" + reason + "，已停用并解绑")
                Notifier.notifySchedule(
                    app,
                    "定时任务已停用：" + task.title,
                    reason + "，请到设置中重新编辑该任务。",
                    bound
                )
                return
            }
        }

        val now = System.currentTimeMillis()
        // 迟到时长只用于记日志：本机闹钟式排期不会被窗口化，迟到说明设备在休眠或被执行阻塞
        val lateMillis = if (task.nextAt > 0L) now - task.nextAt else 0L
        val computed = ScheduleStore.nextAfter(task, now)
        // 目标会话先解析：首次触发会新建会话，新的 targetSessionId 必须与「已触发」一起写入。
        // 若先写触发、再用旧快照补写 targetSessionId，后一次写盘会把 nextAt / lastRunAt 一并退回旧值，
        // 任务在下次打开应用时被误判为「错过未跑」而重复投递一轮。
        val resolved = resolveSession(app, task)
        val session = resolved.session
        // 先记录「已触发」再实际执行：进程中途被终止时，下次开机重排不会将本次视为未执行而重复运行。
        // 一次性任务执行后即停用（nextAt 归零）；周期任务无法计算下一次（时刻格式错误）时同样停用，
        // 保留一条永远无法排期的任务比停用更易造成困惑。
        val keepRunning = task.kind != ScheduleStore.KIND_ONCE && computed > now
        val fired = task.copy(
            targetSessionId = resolved.createdTargetId ?: task.targetSessionId,
            lastRunAt = now,
            enabled = keepRunning,
            nextAt = if (keepRunning) computed else 0L,
            // 一律闹钟式排期，字段保留只为兼容旧数据与界面展示
            clockAlarm = true
        )
        ScheduleStore.upsert(app, fired)
        if (keepRunning) schedule(app, fired) else cancel(app, taskId)
        val startedAt = System.currentTimeMillis()
        // 闹钟式排期不会被窗口化，迟到说明设备休眠或上一轮执行过久；记一行以便区分这两种情况
        if (lateMillis >= 5_000L) {
            FileLog.log(TAG, "「" + task.title + "」比计划晚 " + (lateMillis / 1000) + " 秒触发")
        }
        // 每次触发记录一行：排期只说明闹钟设定的时刻，实际开始时间与耗时需依赖这一对起止日志
        FileLog.log(
            TAG,
            "开始执行「" + task.title + "」，开始于 " + timeText(startedAt) +
                "，下一次 " + (if (keepRunning) timeText(computed) else "不再执行")
        )

        // 会话级串行：与聊天页共用同一把锁。同一会话两侧同时跑，落盘时后写者会覆盖对方的整份消息
        if (!SessionBusy.tryAcquire(session.id)) {
            FileLog.log(TAG, "目标会话正在执行其他回合，本轮跳过：" + session.id)
            Notifier.notifySchedule(
                app,
                "定时任务跳过：" + task.title,
                "目标会话正在执行其他任务，本轮未执行；下次触发时会再次尝试。",
                session.id
            )
            return
        }
        var content = ""
        var reason = ""
        var usage = TurnUsage()
        var produced: List<ProducedArtifact> = emptyList()
        var added: List<ChatMessage> = emptyList()
        try {
            // 与聊天页同序：提问先落进历史，成功后再追加本轮答复。
            // 中途进程被杀时至少留下「问过什么」，不会连提问一起丢。
            // programmatic = true 表示 App 代发：高危操作不认它为授权；
            // origin = schedule 让统计仍把它当作一轮任务计入（唤醒来源不同而已）。
            //
            // 朗读口径：与聊天页同一个入口（TtsPromptInjection.resolve），判在追加**之前**——
            // 提示要随这条提问一起落盘，否则状态记成「已注入」而正文里没有，旧实现曾在此出错。
            val tts = TtsPromptInjection.resolve(app, session.id, session.messages.size)
            val opener = appendPrompt(app, session, task, tts.text, tts.kind)
            // 与普通回合同口径：开局置 turnOpen，进程被杀后启动修复能认出「这一轮没跑完」并补收尾。
            // 定时任务此前从不置这个标记，运行中被杀就是整轮静默消失。
            SessionStore.setTurnOpen(app, session.id, true)
            // 与普通任务同口径：提问落盘即记一轮（失败也记，和聊天页一样）
            UsageLedger.recordRound(app)
            ChatBridge.notifySessionsChanged()
            for (attempt in 1..MAX_ATTEMPTS) {
                val outcome = runCatching { runRound(app, session, task, tts, opener) }.getOrElse {
                    RoundResult("", "执行异常：" + (it.message ?: it.javaClass.simpleName))
                }
                content = outcome.content
                reason = outcome.error
                // 只保留成功那次尝试的用量：上一次失败的重试不该写进消息
                usage = outcome.usage
                produced = outcome.produced
                added = outcome.added
                if (content.isNotEmpty()) break
                // 失败的这次也花了 token 与时间：并入会话，但不写消息、不动排序
                // （与聊天页一致——那边每次请求拿到 usage 就直接记进会话，与整轮成败无关）
                SessionStore.addUsage(app, session.id, usageDelta(outcome.usage, includeSteps = false))
                FileLog.log(TAG, "第 " + attempt + " 次执行没拿到答复：" + reason)
                if (attempt < MAX_ATTEMPTS) {
                    FileLog.log(TAG, "等待 " + RETRY_DELAY_MS / 1000 + " 秒后重试")
                    delay(RETRY_DELAY_MS)
                }
            }
            if (content.isNotEmpty()) {
                // 过程消息与最终答复按普通对话同一格式落盘；产物只随最终答复写回同一条消息
                appendReply(
                    app,
                    session,
                    task.title.take(TITLE_CHARS),
                    content,
                    usage,
                    produced,
                    added,
                    windowStart = session.messages.size
                )
                // 轮次已在提问落盘时记过；这里只补本轮的步数（与聊天页 commitSteps 同口径）
                UsageLedger.addSteps(app, usage.steps)
                ChatBridge.notifySessionsChanged()
                Notifier.notifySchedule(app, "定时任务完成：" + task.title, preview(content), session.id)
            } else {
                Notifier.notifySchedule(app, "定时任务失败：" + task.title, failureText(reason), session.id)
            }
        } finally {
            // 与聊天页同序：先收尾回合标记，再释放占用（释放后界面/下一次定时可能立刻写同一会话）
            runCatching { SessionStore.setTurnOpen(app, session.id, false) }
            SessionBusy.release(session.id)
        }
        FileLog.log(
            TAG,
            "执行结束「" + task.title + "」，耗时 " + (System.currentTimeMillis() - startedAt) +
                " 毫秒，" + (if (content.isNotEmpty()) "成功 " + content.length + " 字" else "失败：" + reason)
        )
    }

    /**
     * 一轮最简 Agent 往返：新建 messages、以默认提示词输入、执行后取**本轮新增**的最后一条 assistant 正文。
     *
     * 有意不复用 ChatViewModel 的状态：定时任务在后台执行，界面中的同一会话可能正被用户编辑，
     * 共用消息列表会导致相互覆盖。
     *
     * [session] 必须为本轮提问落盘**之前**的快照：提问由 [runTurn] 交给 AgentLoop 追加，
     * 若快照已含该句，模型会看到同一句话出现两次。
     */
    private suspend fun runRound(
        app: Context,
        session: ChatSession,
        task: ScheduleTask,
        tts: TtsPromptInjection.Decision,
        opener: ChatMessage
    ): RoundResult =
        runTurn(app, session, null, task.workspaceId, tts, opener)

    /**
     * 后台回合的公共执行体：定时任务与 peer 投递共用，避免两处各写一份 AgentLoop 调用。
     *
     * [userText] 为本轮提问正文，由 AgentLoop 追加到 [session] 的消息之后；[workspaceId] 为运行根
     * 所属工作区，null 表示默认工作区。
     */
    private suspend fun runTurn(
        app: Context,
        session: ChatSession,
        userText: String?,
        workspaceId: String?,
        tts: TtsPromptInjection.Decision,
        opener: ChatMessage? = null
    ): RoundResult {
        // 权限取目标会话的快照，缺失时退回全局默认：任务在后台执行，用户无法当场切档
        val permission = permissionLevelOfWire(session.permissionPreset) ?: PermissionStore.load(app)
        // 运行根取归属工作区映射的存储单元：会话被移到别的工作区后，任务目录不应随之漂移
        val workspace = rootOf(workspaceId, app)
        val registry = ToolRegistry()
        // 提示词输入只构造一次：既是请求来源，也是用量构成的估算依据，两者必须同源。
        // 当前时间与聊天页同一口径写进尾部快照：后台由闹钟冷启动，用户无法在提问里补日期，
        // 缺少这一行时模型只能依据历史推断日期，会把上一轮的答复（如昨天的早报）再产出一次。
        val promptInput = PromptInput(
            workspacePath = workspace.absolutePath,
            permission = permission,
            nowText = PromptBuilder.nowText()
        )
        // 携带目标会话已有的上下文：与聊天页同一口径，不做「本任务历次投递」的删减。
        // 否则周期任务看不到自己上一轮说了什么，「与上次相比」「累计」这类要求无法完成。
        val messages = historyOf(session)
        // 请求视图与聊天页同一套裁剪：会话有摘要时只发摘要与分界之后的原文。
        // 后台不生成摘要，只沿用聊天页生成的那份，因此这里唯一的输入是会话记录上的两个字段。
        val summary = scheduledSummaryState(messages, session.contextSummary, session.summaryUpTo)
        FileLog.log(
            TAG,
            "历史携带 " + messages.size + " 条，摘要 " +
                (if (summary.text.isEmpty()) "无" else "分界 " + summary.upTo)
        )
        val model = ApiConfig.loadModel(app)
        // 窗口口径与聊天页一致：当前 provider × 当前模型，用户覆盖优先
        val windowTokens = ProviderCatalog.contextWindowOf(ProviderStore.current(app), model)
        val loop = AgentLoop(
            provider = ProviderFactory.current(app),
            registry = registry,
            model = model,
            maxRounds = MAX_ROUNDS,
            // 系统提示词其余项均使用 PromptInput 的默认值，仅补充实际权限级别与工作区路径
            promptProvider = { promptInput },
            windowTokens = { windowTokens },
            // 摘要状态交给 AgentLoop 裁剪请求视图；压缩策略不传：后台没有「摘要失败」这一运行时标记，
            // 策略在请求侧的唯一用途是兜底裁轮，传进去也不会生效。
            contextState = { summary }
        )
        // 本轮边界与答复提取走 [TurnOutcome]：与聊天页同一口径，历史消息不参与，
        // 请求失败、本轮没有产出正文时答复为空串，不会把上一轮的答复当成本轮结果写回。
        val turnStart = messages.size
        // 后台任务同样计入用量账本：每次请求一到就记（与聊天页同一口径），
        // 否则定时任务的消耗在「上下文洞察」里完全看不到
        val turn = TurnUsage()
        val startedAt = System.currentTimeMillis()
        val ui = SilentUi(
            usageSink = { buckets ->
                val modelName = usageModel(app)
                // 构成估算与真实 prompt 同源：先算一次，账本与消息共用同一份
                val composition = estimateComposition(
                    input = promptInput,
                    registry = registry,
                    messages = messages,
                    summary = summary,
                    promptTokens = buckets.promptTokens,
                    completionTokens = buckets.completionTokens,
                    windowTokens = windowTokens
                )
                recordUsage(app, buckets, modelName, composition)
                turn.add(buckets, modelName, composition)
            },
            timingSink = { modelMillis, toolMillis -> turn.addTiming(modelMillis, toolMillis) },
            outputSink = { timing -> turn.addOutput(timing) },
            roundSink = { round -> turn.noteRound(round) }
        )
        // 思考档与会话同口径：折叠后的过程组要和正常会话一致，不能只剩工具调用。
        // 会话没存档位时取全局默认；显式关闭（off）才真正不请思考。
        val effort = session.reasoningEffort.takeIf { it.isNotBlank() }
            ?: ApiConfig.loadThinkingEffort(app)
        val thinking = effort != SessionPreference.EFFORT_OFF
        val rounds = loop.run(
            messages = messages,
            // 提问已由 appendPrompt 落盘：这里交出同一条消息对象，循环不再自造副本——
            // 副本的 createdAt/origin 与盘上那条不同，检查点差分就会把它当成新消息重复追加。
            // peer 投递仍走自造副本（opener 为空），与改动前一致。
            opener = opener,
            userText = userText,
            // messages 是本轮开始前的快照（不含提问）：循环把 opener 接在末尾
            userTextProgrammatic = true,
            thinking = thinking,
            thinkingEffort = if (thinking) effort else null,
            // 与聊天页同一条落盘线路：三个屏障各写一次，进程被杀时只丢正在生成的那一条。
            // 只写消息、不写会话字段（手里的会话是开跑前快照，补 meta 会把本轮用量退回旧值）。
            // 仅定时任务（有已落盘的 opener）启用：peer 的提问由内存自造，落盘口径另有一套。
            onCheckpoint = if (opener == null) null else {
                {
                    runCatching {
                        SessionStore.saveMessages(
                            app,
                            session.id,
                            SessionLog.durableMessages(messages.drop(turnStart)),
                            windowStart = turnStart
                        )
                    }
                }
            },
            toolContext = ToolContext(
                context = app,
                permission = permission,
                workspaceRoot = workspace,
                sessionId = session.id,
                // 检索等工具自行发起的请求同样计费：与聊天页同一口径，只并入会话与总账
                onAuxUsage = { aux -> recordAuxUsage(app, session.id, aux) }
            ),
            ui = ui,
            // 后台无人值守：达到工具轮数上限时以空工具表收尾，保证本轮仍有正文
            unattended = true,
            // 语音朗读提示：与聊天页同一份文案与状态机，随 opener 持久化
            // 朗读口径：与本轮提问一起落盘，请求里紧随该条展开成 system
            ttsNoticeOnUserText = tts.text,
            ttsNoticeKindOnUserText = tts.kind
        )
        // 时间账按「这次执行」记一次：与聊天页一样，失败的那一轮也要留下已消耗的等待与生成时间
        UsageLedger.recordTiming(
            context = app,
            modelMs = turn.modelMillis,
            toolMs = turn.toolMillis,
            activeMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L),
            ttftMs = turn.ttftMillis,
            genMs = turn.genMillis,
            reasoningMs = turn.reasoningMillis,
            textMs = turn.textMillis,
            toolArgMs = turn.toolArgMillis,
            genTokens = turn.genTokens,
            toolCalls = turn.toolCalls
        )
        // 与聊天页同一口径：答复只来自本轮新增消息，历史里的上一轮答复不参与
        val outcome = TurnOutcome(rounds, messages.drop(turnStart))
        val content = outcome.reply
        FileLog.log(
            TAG,
            "本轮新增 " + outcome.added.size + " 条消息，取到答复 " + content.length +
                " 字（开跑前 " + turnStart + " 条）"
        )
        if (content.isEmpty()) {
            // 通知正文要能区分「没产出正文」与「请求失败 / 上下文溢出」：
            // ui.errors 里已带提供方原文（如「请求失败（HTTP 400）：…」），为空说明本轮确实没有正文
            val detail = ui.errors.toString().ifEmpty { "模型未返回任何内容" }
            return RoundResult("", "未产出答复：" + detail, added = outcome.added)
        }
        return RoundResult(
            content,
            "",
            turn,
            PresentArtifacts.collect(messages.drop(turnStart)),
            outcome.added
        )
    }

    /**
     * 取目标会话的全部消息，原样交出。
     *
     * 定时任务与普通对话的差别只在触发方式：一端由用户输入，一端由闹钟投递，上下文口径不另立规则。
     * 周期性任务常需要「与上次相比」「本周累计」这类延续信息，任何按时间或条数切出的窗口都会
     * 让任务看不到自己上一轮做了什么；而且逐轮移动的窗口会使请求前缀每轮都不同，前缀缓存无法命中。
     *
     * 请求视图不在这里裁剪：与聊天页一样由 AgentLoop 按会话摘要生成（摘要 + 分界之后的原文），
     * 没有被摘要覆盖的部分才全文发送。工具消息的配对（孤立 tool、结果不完整的轮次）由 sanitized() 清洗。
     */
    private fun historyOf(session: ChatSession): MutableList<ChatMessage> =
        scheduledHistoryOf(session.messages)

    /**
     * [historyOf] 的实现，抽成纯函数以便单测：保持原顺序原样返回。
     *
     * 摘要分界不在这里处理：它属于「请求视图」而不是「消息列表」，见 [scheduledSummaryState]。
     */
    internal fun scheduledHistoryOf(messages: List<ChatMessage>): MutableList<ChatMessage> =
        ArrayList(messages)

    /**
     * 本轮请求视图的摘要状态，抽成纯函数以便单测。
     *
     * 与聊天页同一规则（[validSummaryUpTo]）：分界落在 user 消息上才生效，失效按没有摘要处理，
     * 此时请求视图为全部原文。后台不产生摘要，也不存在「摘要失败」的兜底标记，故不使用 fallback。
     */
    internal fun scheduledSummaryState(
        messages: List<ChatMessage>,
        summary: String,
        savedUpTo: Int
    ): ContextSummaryState {
        if (summary.isEmpty()) return ContextSummaryState()
        val upTo = validSummaryUpTo(messages, savedUpTo)
        if (upTo <= 0) return ContextSummaryState()
        return ContextSummaryState(text = summary, upTo = upTo)
    }

    /**
     * 目标会话：存在 id 则续用该会话（已被删除或已归档由调用方提前关闭开关，不会走到这里）。
     *
     * 选择「新会话」时仅在首次触发时创建一条，并把新 id 交给调用方与触发记录一起写回任务：
     * 若每次都新建，同一任务每轮的上下文都会从零开始，用户测试「第二次回复二」时始终只回复一，
     * 侧边栏也会不断累积一次性会话。新建的会话归任务自身的工作区（未指定即默认工作区）。
     */
    private fun resolveSession(app: Context, task: ScheduleTask): ResolvedSession {
        val targetId = task.targetSessionId?.takeIf { it.isNotEmpty() }
        if (targetId != null) {
            val existing = SessionStore.load(app).firstOrNull { it.id == targetId }
            if (existing != null) return ResolvedSession(promoteIfHidden(app, existing), null)
            FileLog.log(TAG, "目标会话已不存在，改为新建：" + targetId)
        }
        val workspaceId = task.workspaceId?.takeIf { it.isNotEmpty() } ?: WorkSpaceStore.DEFAULT_ID
        val space = WorkSpaceStore.load(app).firstOrNull { it.id == workspaceId }
            ?: WorkSpaceStore.defaultSpace()
        // 标题先使用任务名：便于在侧边栏识别该会话来自哪个定时任务（已有标题后聊天不会覆盖）
        val created = SessionStore.newSession(
            storageId = space.storageId,
            listed = true,
            permissionPreset = PermissionStore.load(app).wireName(),
            reasoningEffort = effortWire(app)
        ).copy(
            title = task.title.take(TITLE_CHARS),
            workspaceId = space.id
        )
        // 立即持久化；任务表的 targetSessionId 由调用方与「已触发」一并写入，避免二次写盘覆盖排期
        SessionStore.save(app, listOf(created) + SessionStore.load(app))
        ChatBridge.notifySessionsChanged()
        FileLog.log(TAG, "为任务「" + task.title + "」建立结果会话：" + created.id)
        return ResolvedSession(created, created.id)
    }

    /** [resolveSession] 的结果：会话本体，以及本次新建时的目标会话 id（未新建时为 null）。 */
    private data class ResolvedSession(val session: ChatSession, val createdTargetId: String?)

    /**
     * 目标会话若是空白会话（进入工作区时预建、默认不进侧边栏），写入前先按聊天页
     * 「发出第一条消息」的同一口径转正。
     *
     * 否则定时结果与通知都在，侧边栏却没有这条会话，用户根本找不到：
     * 空白或未列出的会话在侧边栏不可见，须先转正。
     */
    private fun promoteIfHidden(app: Context, session: ChatSession): ChatSession {
        if (!session.blank && session.listed) return session
        val promoted = session.copy(blank = false, listed = true)
        SessionStore.saveMerged(app, listOf(promoted))
        ChatBridge.notifySessionsChanged()
        FileLog.log(TAG, "目标会话原为空白或未列出，已转正：" + session.id)
        return promoted
    }

    /**
     * 任务归属工作区的运行根。
     *
     * 按任务自身记录的工作区解析，而不是按目标会话的 `workspaceId`：
     * 会话被移到别的工作区或转为未分类后，任务目录不应随之漂移。
     */
    private fun rootOf(workspaceId: String?, app: Context): File {
        val space = WorkSpaceStore.load(app).firstOrNull { it.id == workspaceId }
            ?: WorkSpaceStore.defaultSpace()
        val storage = StorageStore.find(app, space.storageId)
        val root = storage?.let { StorageStore.ensureRoot(app, it) }
        if (root != null) return root
        FileLog.log(TAG, "任务归属工作区的目录不可用，退回默认目录")
        return PathGate.workspaceRoot(app)
    }

    /** 全局思考强度的落盘名，供新建的结果会话做快照。 */
    private fun effortWire(app: Context): String =
        if (!ApiConfig.loadThinkingEnabled(app)) {
            SessionPreference.EFFORT_OFF
        } else {
            SessionPreference.effortOrNull(ApiConfig.loadThinkingEffort(app))
                ?: SessionPreference.EFFORT_DEFAULT
        }

    /**
     * 注册到 [ScheduleBridge]：归档会话时由聊天域与助手工具调用，
     * 把以该会话为目标的任务停用并解绑（单向，恢复会话不会自动重绑）。
     */
    fun installBridge(context: Context) {
        val app = context.applicationContext
        ScheduleBridge.install(object : ScheduleBridge.Port {
            override fun affectsSession(sessionId: String): Boolean =
                ScheduleStore.load(app).any { it.targetSessionId == sessionId }

            override fun detachSession(sessionId: String): Int {
                val tasks = ScheduleStore.load(app).filter { it.targetSessionId == sessionId }
                if (tasks.isEmpty()) return 0
                for (task in tasks) {
                    ScheduleStore.upsert(
                        app,
                        task.copy(enabled = false, nextAt = 0L, targetSessionId = null)
                    )
                    cancel(app, task.id)
                }
                FileLog.log(TAG, tasks.size.toString() + " 个任务因目标会话被归档而停用并解绑")
                return tasks.size
            }

            override fun create(spec: ScheduleSpec): ScheduleInfo {
                val task = ScheduleTask(
                    title = spec.title,
                    // 未知类型按一次性处理：宁可少触发一次，也不把用户的意图变成周期任务
                    kind = when (spec.kind) {
                        ScheduleStore.KIND_DAILY -> ScheduleStore.KIND_DAILY
                        ScheduleStore.KIND_EVERY -> ScheduleStore.KIND_EVERY
                        else -> ScheduleStore.KIND_ONCE
                    },
                    everyMinutes = spec.everyMinutes,
                    timeOfDay = spec.timeOfDay.ifEmpty { ScheduleStore.DEFAULT_TIME_OF_DAY },
                    atMillis = spec.atMillis,
                    prompt = spec.prompt,
                    targetSessionId = spec.targetSessionId,
                    workspaceId = spec.workspaceId,
                    enabled = true
                )
                val stored = arm(app, task)
                FileLog.log(TAG, "助手创建定时任务「" + stored.title + "」at=" + timeText(stored.nextAt))
                return infoOf(stored)
            }

            override fun list(): List<ScheduleInfo> =
                ScheduleStore.load(app).map { infoOf(it) }

            override fun delete(id: String): Boolean {
                val exists = ScheduleStore.load(app).any { it.id == id }
                if (!exists) return false
                ScheduleStore.remove(app, id)
                cancel(app, id)
                FileLog.log(TAG, "助手删除定时任务 id=" + id)
                return true
            }

            override fun update(
                id: String,
                patch: SchedulePatch,
                expectedRevision: Long?
            ): ScheduleUpdate {
                val current = ScheduleStore.load(app).firstOrNull { it.id == id }
                    ?: return ScheduleUpdate.NotFound
                // 版本不一致说明期间已有其他入口写入：返回当前快照，由调用方决定是否重读后再改
                if (expectedRevision != null && expectedRevision != current.revision) {
                    return ScheduleUpdate.Conflict(infoOf(current))
                }
                val now = System.currentTimeMillis()
                val kind = patch.kind?.trim()?.lowercase(Locale.US) ?: current.kind
                if (kind != ScheduleStore.KIND_EVERY &&
                    kind != ScheduleStore.KIND_DAILY &&
                    kind != ScheduleStore.KIND_ONCE
                ) {
                    return ScheduleUpdate.BadRule("kind 只能是 once、daily 或 every")
                }

                val timeArg = patch.time?.trim()
                val dateArg = patch.date?.trim()
                var timeOfDay = current.timeOfDay
                if (!timeArg.isNullOrEmpty()) {
                    val parsed = parseMinuteOfDay(timeArg)
                        ?: return ScheduleUpdate.BadRule("time 格式不正确：应使用 24 小时制 HH:mm")
                    timeOfDay = String.format(Locale.US, "%02d:%02d", parsed.first, parsed.second)
                }
                if (kind == ScheduleStore.KIND_ONCE && !dateArg.isNullOrEmpty() &&
                    !validDate(dateArg)
                ) {
                    return ScheduleUpdate.BadRule("date 格式不正确：应使用 yyyy-MM-dd")
                }

                var everyMinutes = current.everyMinutes
                if (kind == ScheduleStore.KIND_EVERY) {
                    everyMinutes = patch.everyMinutes ?: current.everyMinutes
                    if (everyMinutes < ScheduleStore.MIN_EVERY_MINUTES ||
                        everyMinutes > ScheduleStore.MAX_EVERY_MINUTES
                    ) {
                        return ScheduleUpdate.BadRule("every_minutes 需在 1–10080 之间")
                    }
                }

                var atMillis = current.atMillis
                var timeReset = false
                if (kind == ScheduleStore.KIND_ONCE) {
                    val inMinutes = patch.inMinutes
                    when {
                        inMinutes != null -> {
                            if (inMinutes < 1) {
                                return ScheduleUpdate.BadRule("in_minutes 必须是大于 0 的整数")
                            }
                            atMillis = now + inMinutes * 60_000L
                            timeReset = true
                        }
                        !timeArg.isNullOrEmpty() -> {
                            atMillis = onceMillis(timeOfDay, dateArg.orEmpty(), now)
                                ?: return ScheduleUpdate.PastTime
                            timeReset = true
                        }
                        kind != current.kind -> {
                            return ScheduleUpdate.BadRule("once 任务需要提供 time 或 in_minutes")
                        }
                    }
                    if (timeReset && atMillis <= now + 30_000L) return ScheduleUpdate.PastTime
                } else {
                    // 非一次性任务不保留绝对时刻：留旧值会让下一次切换回 once 时沿用过期时间
                    atMillis = 0L
                    if (kind == ScheduleStore.KIND_EVERY) timeOfDay = ""
                }

                val spaces = WorkSpaceStore.load(app)
                val targetArg = patch.target?.trim()?.lowercase(Locale.US)
                val sessionArg = patch.sessionId?.trim()?.takeIf { it.isNotEmpty() }
                val workspaceArg = patch.workspaceId?.trim()?.takeIf { it.isNotEmpty() }
                var targetSessionId = current.targetSessionId
                var workspaceId = current.workspaceId
                when (targetArg) {
                    "session" -> {
                        val sid = sessionArg ?: targetSessionId?.takeIf { it.isNotEmpty() }
                        if (sid.isNullOrEmpty()) {
                            return ScheduleUpdate.TargetMissing("target=session 需要 session_id")
                        }
                        val found = SessionStore.load(app).firstOrNull { it.id == sid }
                            ?: return ScheduleUpdate.TargetMissing("session_id 不存在：" + sid)
                        targetSessionId = found.id
                        workspaceId = found.workspaceId
                    }
                    "workspace_new" -> {
                        val wid = workspaceArg ?: workspaceId
                        if (wid.isNullOrEmpty()) {
                            return ScheduleUpdate.TargetMissing("target=workspace_new 需要 workspace_id")
                        }
                        if (spaces.none { it.id == wid }) {
                            return ScheduleUpdate.TargetMissing("workspace_id 不存在：" + wid)
                        }
                        targetSessionId = null
                        workspaceId = wid
                    }
                    "default_new" -> {
                        targetSessionId = null
                        workspaceId = spaces.firstOrNull { it.isDefault }?.id
                            ?: WorkSpaceStore.DEFAULT_ID
                    }
                    null -> {
                        if (sessionArg != null) {
                            val found = SessionStore.load(app).firstOrNull { it.id == sessionArg }
                                ?: return ScheduleUpdate.TargetMissing("session_id 不存在：" + sessionArg)
                            targetSessionId = found.id
                            workspaceId = found.workspaceId
                        }
                        if (workspaceArg != null) {
                            if (spaces.none { it.id == workspaceArg }) {
                                return ScheduleUpdate.TargetMissing("workspace_id 不存在：" + workspaceArg)
                            }
                            workspaceId = workspaceArg
                        }
                    }
                    else -> return ScheduleUpdate.BadRule(
                        "target 只能是 session、workspace_new 或 default_new"
                    )
                }

                val title = patch.title?.trim() ?: current.title
                if (patch.title != null && title.isEmpty()) {
                    return ScheduleUpdate.BadRule("title 不能为空")
                }
                val prompt = patch.prompt?.trim() ?: current.prompt
                if (patch.prompt != null && prompt.isEmpty()) {
                    return ScheduleUpdate.BadRule("prompt 不能为空")
                }

                val updated = current.copy(
                    title = title,
                    prompt = prompt,
                    kind = kind,
                    everyMinutes = everyMinutes,
                    timeOfDay = timeOfDay,
                    atMillis = atMillis,
                    targetSessionId = targetSessionId,
                    workspaceId = workspaceId,
                    enabled = patch.enabled ?: current.enabled
                )
                // 只有规则或启用状态变化才重排闹钟：仅改标题、提示词或目标时保留既有 nextAt
                val ruleChanged = updated.kind != current.kind ||
                    updated.timeOfDay != current.timeOfDay ||
                    updated.atMillis != current.atMillis ||
                    updated.everyMinutes != current.everyMinutes ||
                    updated.enabled != current.enabled
                val stored = if (ruleChanged) {
                    arm(app, updated)
                } else {
                    ScheduleStore.upsert(app, updated)
                }
                FileLog.log(
                    TAG,
                    "助手更新定时任务「" + stored.title + "」id=" + stored.id +
                        " revision=" + stored.revision
                )
                return ScheduleUpdate.Ok(infoOf(stored))
            }
        })
    }

    // ---- 会话间投递（peer） ----

    /**
     * 装配 peer 投递：保存进程级 Context，并把本对象注册为 [SessionDispatchBridge] 的实现。
     *
     * 重复装配以最后一次为准；工具服务集合由组合根另行装配。
     * 旧版按统筹者→目标持久化的游标文件不再使用，装配时直接删除。
     */
    fun installDelivery(context: Context) {
        dispatchApp = context.applicationContext
        SessionDispatchBridge.port = this
        PeerCollab.cleanupLegacy(context.applicationContext)
    }

    /**
     * [SessionDelivery] 入口：按统一投递端口受理，供工具服务集合调用。
     *
     * 来源取 [origin]，跳数按首跳处理。
     */
    override fun deliver(target: DeliveryTarget, text: String, origin: String): DeliveryResult =
        deliver(sessionId = target.sessionId, text = text, from = origin, hop = 1)

    /**
     * peer 投递：把消息写入目标会话并触发一轮后台执行。
     *
     * 顺序固定为「校验 → 占用 → 写消息 → 起执行」：占用先于写入，避免消息已落盘却没有回合运行；
     * 写入失败时立即释放占用。返回 [DeliveryResult.Accepted] 只表示已受理，不代表回合已经完成；
     * 其中的时间戳就是刚落盘那条 user 消息的 `createdAt`，作为统一步骤回执的节点。
     *
     * 目标会话由界面持有时同样走后台回合：提问已按 peer 来源落盘，若再经 [ChatBridge.send] 代发，
     * 界面会追加一条同文消息，且来源不是 [ORIGIN_PEER]；回合结束后由 [ChatBridge.notifySessionsChanged]
     * 通知界面重读即可。
     */
    override fun deliver(
        sessionId: String,
        text: String,
        from: String,
        hop: Int
    ): DeliveryResult {
        val app = dispatchApp
            ?: return DeliveryResult.Failed("[E_NO_DISPATCH] 会话投递端口尚未装配")
        if (hop > MAX_PEER_HOP) {
            return DeliveryResult.Failed(
                "[E_HOP_LIMIT] peer 投递最多 " + MAX_PEER_HOP + " 跳，本次为第 " + hop + " 跳"
            )
        }
        if (sessionId == from) {
            return DeliveryResult.Failed("[E_SELF] 不得向来源会话自身投递")
        }
        val target = SessionStore.load(app).firstOrNull { it.id == sessionId }
            ?: return DeliveryResult.Failed("[E_TARGET_NOT_FOUND] 没有这个会话：" + sessionId)
        if (target.archived) {
            return DeliveryResult.Failed("[E_TARGET_ARCHIVED] 目标会话已归档：" + sessionId)
        }
        if (!SessionBusy.tryAcquire(sessionId)) return DeliveryResult.Busy
        val now = System.currentTimeMillis()
        val body = peerBody(from, hop, text)
        val prompt = ChatMessage(
            role = "user",
            content = body,
            programmatic = true,
            origin = ORIGIN_PEER,
            createdAt = now
        )
        val fallbackTitle = SessionStore.fallbackTitle(text)
        val written = SessionStore.appendMessages(
            app,
            sessionId,
            listOf(prompt),
            titleIfBlank = fallbackTitle
        )
        if (!written) {
            SessionBusy.release(sessionId)
            return DeliveryResult.Failed("[E_TARGET_NOT_FOUND] 没有这个会话：" + sessionId)
        }
        // 界面持有的是内存快照：通知其重读，否则投递的消息与答复要等到重启才可见
        ChatBridge.notifySessionsChanged()
        launchPeerRound(app, target, body, fallbackTitle)
        return DeliveryResult.Accepted(now)
    }

    /** peer 消息正文：前缀携带来源会话与跳数，供目标会话与其转投方识别。 */
    private fun peerBody(from: String, hop: Int, text: String): String =
        "[peer from=" + from + " hop=" + hop + "] " + text

    /**
     * 在后台执行 peer 回合，把工具轨迹与最终答复写回目标会话。
     *
     * [session] 为投递前的会话快照，不含刚落盘的提问：该句由 [runTurn] 交给 AgentLoop 追加。
     * 轮次的完成与否不在这里登记：统筹者按节点读取落盘消息判定，进程内只有 [SessionBusy]。
     */
    private fun launchPeerRound(
        app: Context,
        session: ChatSession,
        prompt: String,
        fallbackTitle: String
    ) {
        PlatformAlarms.scope.launch {
            var steps = 0
            try {
                // 冷启动的进程没有界面：先申请常驻前台服务，避免回合执行中被系统回收
                runCatching { AgentForegroundService.start(app) }
                    .onFailure { FileLog.log(TAG, "peer 回合启动前台服务失败：" + it) }
                if (SessionStore.load(app).none { it.id == session.id }) {
                    FileLog.log(TAG, "peer 回合未执行：目标会话已删除：" + session.id)
                } else {
                    val outcome = runCatching {
                        runTurn(
                            app,
                            session,
                            prompt,
                            session.workspaceId,
                            TtsPromptInjection.Decision(null, "", session.ttsPromptState, session.ttsPromptAt)
                        )
                    }.getOrElse {
                        RoundResult("", "执行异常：" + (it.message ?: it.javaClass.simpleName))
                    }
                    steps = outcome.usage.steps
                    // 先写工具轨迹：peer 按节点读取这一轮的步骤标题与成败，中断时也要留下已执行的步骤
                    appendTrace(app, session.id, outcome.added)
                    if (outcome.content.isNotEmpty()) {
                        // 产物只认本回合内执行成功的 present 调用，随答复写回同一条消息
                        // 轨迹已由 appendTrace 写入，这里只补最终答复
                        appendReply(
                            app,
                            session,
                            fallbackTitle,
                            outcome.content,
                            outcome.usage,
                            outcome.produced,
                            added = emptyList()
                        )
                        UsageLedger.addSteps(app, outcome.usage.steps)
                        ChatBridge.notifySessionsChanged()
                    } else {
                        FileLog.log(TAG, "peer 回合没有答复：" + outcome.error)
                    }
                }
            } catch (e: Exception) {
                FileLog.log(TAG, "peer 回合异常：" + e)
            } finally {
                SessionBusy.release(session.id)
                FileLog.log(TAG, "peer 回合结束：" + session.id + "，" + steps + " 步")
            }
        }
    }

    /**
     * 把本轮的工具调用与工具结果写入目标会话。
     *
     * peer 的步骤回执按节点读取落盘消息，因此这一层轨迹必须保留；
     * 只写 assistant(tool_calls) 与 tool 结果，不写占位消息、图片 follow-up 等其他中间态。
     * 最终答复由 [appendReply] 单独写入（含用量与产物）。
     */
    private fun appendTrace(app: Context, sessionId: String, added: List<ChatMessage>) {
        val trace = added.filter {
            it.role == "tool" || (it.role == "assistant" && it.toolCalls.isNotEmpty())
        }
        if (trace.isEmpty()) return
        if (!SessionStore.appendMessages(app, sessionId, trace)) {
            FileLog.log(TAG, "peer 回合的工具轨迹写入失败：" + sessionId)
        }
    }

    /** 把持久化记录转换为窄口快照；字段一一对应，不额外计算。 */
    private fun infoOf(task: ScheduleTask): ScheduleInfo = ScheduleInfo(
        id = task.id,
        revision = task.revision,
        title = task.title,
        prompt = task.prompt,
        kind = task.kind,
        everyMinutes = task.everyMinutes,
        timeOfDay = task.timeOfDay,
        atMillis = task.atMillis,
        targetSessionId = task.targetSessionId,
        workspaceId = task.workspaceId,
        enabled = task.enabled,
        nextAt = task.nextAt,
        lastRunAt = task.lastRunAt
    )

    /**
     * 先把本轮提问落进会话（与聊天页「先有用户消息，再有回复」同序）。
     *
     * programmatic = true：这句是定时系统代发的，高危操作的一次性授权只认非代发消息，
     * 因此定时任务在无人值守时不会获得高危授权。
     * origin = schedule：统计口径仍按「正常任务」计一轮，唤醒来源不影响轮次。
     */
    private fun appendPrompt(
        app: Context,
        session: ChatSession,
        task: ScheduleTask,
        ttsNotice: String?,
        ttsNoticeKind: String
    ): ChatMessage {
        val prompt = ChatMessage(
            role = "user",
            content = task.prompt,
            programmatic = true,
            origin = ORIGIN_SCHEDULE,
            ttsNotice = ttsNotice.orEmpty(),
            ttsNoticeKind = if (ttsNotice.isNullOrEmpty()) "" else ttsNoticeKind
        )
        if (SessionStore.appendMessages(app, session.id, listOf(prompt))) return prompt
        // 开跑前目标会话被删除：把提问写进新会话，后续答复才有地方落
        val all = SessionStore.load(app)
        val revived = session.copy(
            title = session.title.ifEmpty { task.title.take(TITLE_CHARS) },
            messages = session.messages + prompt,
            updatedAt = System.currentTimeMillis()
        )
        SessionStore.save(app, listOf(revived) + all.filterNot { it.id == revived.id })
        FileLog.log(TAG, "目标会话已不存在，提问写入新会话：" + revived.id)
        return prompt
    }

    /**
     * 把本轮过程消息与最终答复一并写进会话。
     *
     * 过程消息（思考、工具调用与结果）按普通对话同一格式落盘，界面复用现有分组逻辑折叠展示；
     * 只剔除未填字的 assistant 占位。定时的运行逻辑与普通对话一致，差别仅在唤醒方式，
     * 因此过程内容不应在后台丢失。
     *
     * 走**窗口差分**而不是盲追加：三个屏障已经在运行中写过一部分过程消息，
     * 收尾若再整批 append 就会把同一批消息写第二遍。窗口起点是 [windowStart]（开跑前条数），
     * 差分后只剩「盘上还没有的尾部」与用量回填那条 `msg.upd`。
     *
     * 用量与产物写在最终答复上：会话级「Token 统计」与两处用量面板都按消息读取。
     */
    private fun appendReply(
        app: Context,
        session: ChatSession,
        fallbackTitle: String,
        content: String,
        usage: TurnUsage,
        produced: List<ProducedArtifact>,
        added: List<ChatMessage>,
        windowStart: Int = -1
    ) {
        val now = System.currentTimeMillis()
        // 最终答复取本轮最后一条有正文的 assistant（与 TurnOutcome.reply 同判据）；
        // 用副本原位替换，保留它的思考与工具调用，避免打乱 assistant(tool_calls) 与 tool 的配对
        val answerIndex = added.indexOfLast { it.role == "assistant" && it.content.isNotBlank() }
        val reply = if (answerIndex >= 0) {
            added[answerIndex].copy(
                produced = produced,
                promptTokens = usage.promptTokens,
                completionTokens = usage.completionTokens,
                cachedTokens = usage.cachedTokens,
                uncachedInputTokens = usage.uncachedTokens,
                usageCacheReported = usage.cacheReported,
                cacheWriteTokens = usage.cacheWriteTokens,
                usageModel = usage.model
            )
        } else {
            ChatMessage(
                role = "assistant",
                content = content,
                produced = produced,
                promptTokens = usage.promptTokens,
                completionTokens = usage.completionTokens,
                cachedTokens = usage.cachedTokens,
                uncachedInputTokens = usage.uncachedTokens,
                usageCacheReported = usage.cacheReported,
                cacheWriteTokens = usage.cacheWriteTokens,
                usageModel = usage.model
            )
        }
        // 会话累计：用量、步数、时间账一并写入，洞察页的会话卡片才有数
        val delta = usageDelta(usage, includeSteps = true)
        if (windowStart < 0) {
            // peer 投递：轨迹已由 appendTrace 先写过，这里只补最终答复（盲追加，口径不动）
            if (SessionStore.appendMessages(app, session.id, listOf(reply), delta)) return
            val all = SessionStore.load(app)
            SessionStore.save(
                app,
                listOf(
                    session.copy(
                        title = session.title.ifEmpty { fallbackTitle },
                        messages = session.messages + reply,
                        updatedAt = now
                    ).foldUsage(delta)
                ) + all
            )
            return
        }
        // 目标窗口：本轮新增的全部消息，位置与盘上一致（首条是已落盘的提问）。
        // 答复那条换成本轮产物与用量；未填字的占位按落盘口径剔除。
        val target = ArrayList<ChatMessage>(added.size + 1)
        for ((index, message) in added.withIndex()) {
            if (index == answerIndex) target.add(reply) else target.add(message)
        }
        if (answerIndex < 0) target.add(reply)
        val durable = SessionLog.durableMessages(target)
        // 仅修改目标会话：整表读改写会与界面争夺快照，覆盖刚追加的问答
        if (SessionStore.saveMessages(app, session.id, durable, windowStart)) {
            SessionStore.updateSession(app, session.id) { disk ->
                disk.foldUsage(delta).copy(
                    updatedAt = now,
                    // 补充后台生成的标题（用户手动设置的标题不会被覆盖）
                    title = if (disk.title.isBlank()) fallbackTitle else disk.title
                )
            }
            return
        }
        // 目标会话恰好被删除：答复写入新会话，避免内容丢失
        val all = SessionStore.load(app)
        SessionStore.save(
            app,
            listOf(
                session.copy(
                    title = session.title.ifEmpty { fallbackTitle },
                    messages = session.messages + durable,
                    updatedAt = now
                ).foldUsage(delta)
            ) + all
        )
    }

    // ---- 小工具 ----

    /**
     * 每条任务使用独立的 PendingIntent。
     *
     * requestCode 取 id 的哈希值：不同任务互不覆盖；FLAG_UPDATE_CURRENT 使修改时间后的请求更新同一个闹钟；
     * FLAG_IMMUTABLE 是 Android 12 及以上的强制要求（在 minSdk 26 上附加无副作用）。
     */
    private fun pendingIntent(app: Context, taskId: String): PendingIntent {
        val intent = Intent(app, ScheduleReceiver::class.java)
            .setAction(ScheduleReceiver.ACTION_FIRE)
            .putExtra(ScheduleReceiver.EXTRA_TASK_ID, taskId)
        return PendingIntent.getBroadcast(
            app,
            taskId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** 通知正文仅包含开头一段：完整答复已写入会话，点击通知即可查看。 */
    private fun preview(content: String): String =
        if (content.length <= PREVIEW_CHARS) content else content.take(PREVIEW_CHARS) + "…"

    /**
     * 通知里的失败原因：只给用户可执行的说明，原始错误（异常类名、服务端错误码）
     * 留在日志中，避免把技术细节直接推到通知栏。
     */
    private fun failureText(raw: String): String =
        if (raw.startsWith("未产出答复")) {
            "模型未返回内容，可能是请求被拒绝或上下文过长；请检查模型设置后重试。"
        } else {
            "本轮执行中断，请检查网络连接后重试。"
        }

    private fun timeText(millis: Long): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(millis))

    /** 解析 "HH:mm"；格式或取值范围不合法时返回 null。 */
    private fun parseMinuteOfDay(raw: String): Pair<Int, Int>? {
        val parts = raw.trim().split(":")
        if (parts.size != 2) return null
        val hour = parts[0].trim().toIntOrNull() ?: return null
        val minute = parts[1].trim().toIntOrNull() ?: return null
        if (hour !in 0..23 || minute !in 0..59) return null
        return hour to minute
    }

    /** 日期是否为合法的 yyyy-MM-dd；空串视为未指定。 */
    private fun validDate(raw: String): Boolean {
        if (raw.isEmpty()) return true
        return runCatching { java.time.LocalDate.parse(raw) }.isSuccess
    }

    /**
     * 把 "HH:mm"（可带日期）换算为绝对毫秒；格式错误或时刻已过时返回 null。
     *
     * 与创建路径同一口径：未给日期时取最近一次该时刻，已过则顺延至次日。
     */
    private fun onceMillis(time: String, date: String, now: Long): Long? {
        val minute = parseMinuteOfDay(time) ?: return null
        if (date.isNotEmpty()) {
            val parsed = runCatching {
                SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { isLenient = false }
                    .parse(date + " " + String.format(Locale.US, "%02d:%02d", minute.first, minute.second))
            }.getOrNull() ?: return null
            return parsed.time.takeIf { it > now + 30_000L }
        }
        val cal = Calendar.getInstance()
        cal.timeInMillis = now
        cal.set(Calendar.HOUR_OF_DAY, minute.first)
        cal.set(Calendar.MINUTE, minute.second)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        if (cal.timeInMillis <= now) cal.add(Calendar.DAY_OF_YEAR, 1)
        return cal.timeInMillis
    }

    /** 单次执行结果：content 非空表示获得答复；error 为原始失败原因，仅用于日志与排障。 */
    private data class RoundResult(
        val content: String,
        val error: String,
        val usage: TurnUsage = TurnUsage(),
        /** 本回合由 present 声明并通过校验的产物。 */
        val produced: List<ProducedArtifact> = emptyList(),
        /** 本轮新增的全部消息（含工具调用与结果）：peer 回合据此把步骤轨迹落盘。 */
        val added: List<ChatMessage> = emptyList()
    )

    /**
     * 一轮的用量累计。
     *
     * 与聊天页的口径一致：缓存命中/未命中只累加服务端确实上报过的那几次；
     * 没有上报时不写 0，消息上的 `usageCacheReported` 为 false，面板显示「—」而不是 0%。
     */
    private class TurnUsage {
        var promptTokens = 0
        var completionTokens = 0
        var cachedTokens = 0
        var uncachedTokens = 0
        var cacheReported = false
        /** 写入缓存的 tokens；null = 服务商未上报。 */
        var cacheWriteTokens: Int? = null
        var model = ""
        /** 成功的模型请求次数（主会话与子会话各自累加）。 */
        var requests = 0
        /** 本次回复跑过的最大轮次，即会话累计的「步数」。 */
        var steps = 0
        var composition = SessionComposition()
        var modelMillis = 0L
        var toolMillis = 0L
        var ttftMillis = 0L
        var ttftCount = 0
        var genMillis = 0L
        var genTokens = 0
        var reasoningMillis = 0L
        var textMillis = 0L
        var toolArgMillis = 0L
        var toolCalls = 0

        fun add(buckets: UsageBuckets, modelName: String, parts: SessionComposition) {
            promptTokens += buckets.promptTokens
            completionTokens += buckets.completionTokens
            requests++
            if (buckets.cacheReadReported) {
                cachedTokens += buckets.cacheReadTokens
                uncachedTokens += buckets.uncachedInputTokens
                cacheReported = true
            }
            buckets.cacheWriteTokens?.let { cacheWriteTokens = (cacheWriteTokens ?: 0) + it }
            composition += parts
            if (modelName.isNotEmpty()) model = modelName
        }

        fun addTiming(modelMillis: Long, toolMillis: Long) {
            this.modelMillis += modelMillis
            this.toolMillis += toolMillis
        }

        fun addOutput(timing: OutputTiming) {
            ttftMillis += timing.ttftMillis
            ttftCount += timing.ttftCount
            genMillis += timing.genMillis
            genTokens += timing.genTokens
            reasoningMillis += timing.reasoningMillis
            textMillis += timing.textMillis
            toolArgMillis += timing.toolArgMillis
            toolCalls += timing.toolCalls
        }

        fun noteRound(round: Int) {
            if (round > steps) steps = round
        }
    }

    /** 后台执行没有界面：收集错误供通知使用，用量与耗时交给调用方记账。 */
    private class SilentUi(
        private val usageSink: (UsageBuckets) -> Unit,
        private val timingSink: (Long, Long) -> Unit,
        private val outputSink: (OutputTiming) -> Unit,
        private val roundSink: (Int) -> Unit
    ) : AgentUi {
        val errors: StringBuilder = StringBuilder()

        override fun onRound(round: Int) = roundSink(round)

        override fun onToolStarted(call: ToolCall) = Unit

        override fun onToolFinished(call: ToolCall, result: ToolResult) = Unit

        override fun onUsage(usage: UsageBuckets) = usageSink(usage)

        override fun onTiming(modelMillis: Long, toolMillis: Long) =
            timingSink(modelMillis, toolMillis)

        override fun onOutputTiming(timing: OutputTiming) = outputSink(timing)

        override fun onError(message: String) {
            errors.append(if (errors.isEmpty()) "" else "；").append(message)
        }
    }

    /**
     * 把本轮累计换算成会话可用的增量。
     *
     * [includeSteps] 为 false 时不计步数：失败的那次没有产出，只记花掉的钱与时间。
     */
    private fun usageDelta(usage: TurnUsage, includeSteps: Boolean): SessionUsageDelta =
        SessionUsageDelta(
            promptTokens = usage.promptTokens,
            completionTokens = usage.completionTokens,
            requests = usage.requests,
            steps = if (includeSteps) usage.steps else 0,
            toolCalls = if (includeSteps) usage.toolCalls else 0,
            cacheHitTokens = if (usage.cacheReported) usage.cachedTokens else 0,
            cacheMissTokens = if (usage.cacheReported) usage.uncachedTokens else 0,
            cacheWriteTokens = usage.cacheWriteTokens ?: 0,
            composition = usage.composition,
            modelMillis = usage.modelMillis,
            toolMillis = usage.toolMillis,
            lastTurnModelMillis = usage.modelMillis,
            lastTurnCompletionTokens = usage.completionTokens,
            ttftMillis = usage.ttftMillis,
            ttftCount = usage.ttftCount,
            genMillis = usage.genMillis,
            genTokens = usage.genTokens,
            reasoningMillis = usage.reasoningMillis,
            textMillis = usage.textMillis,
            toolArgMillis = usage.toolArgMillis
        )

    /** 用量面板显示的服务商/模型，与聊天页 currentUsageModel 同一拼法。 */
    private fun usageModel(app: Context): String {
        val provider = runCatching { ProviderStore.current(app).id }.getOrNull().orEmpty()
        return (provider.ifEmpty { "内置" }) + "/" + ApiConfig.loadModel(app)
    }

    /**
     * 把一次请求的用量写进全局账本。
     *
     * 为什么要在这里写：账本原本只有聊天页在记，定时任务的请求同样计费，
     * 不写就会出现「消耗了 token，但上下文洞察里查不到」。
     */
    private fun recordUsage(
        app: Context,
        usage: UsageBuckets,
        model: String,
        composition: SessionComposition
    ) {
        val hit = if (usage.cacheReadReported) usage.cacheReadTokens else 0
        val miss = if (usage.cacheReadReported) usage.uncachedInputTokens else 0
        val cost = CostBook.costOf(
            usageModel = model,
            promptTokens = usage.promptTokens,
            completionTokens = usage.completionTokens,
            cachedTokens = hit,
            uncachedTokens = miss,
            cacheWriteTokens = usage.cacheWriteTokens ?: 0,
            atMillis = System.currentTimeMillis()
        )
        UsageLedger.record(
            context = app,
            promptTokens = usage.promptTokens,
            completionTokens = usage.completionTokens,
            cacheHitTokens = hit,
            cacheMissTokens = miss,
            cacheWriteTokens = usage.cacheWriteTokens ?: 0,
            composition = LedgerComposition(
                system = composition.system,
                skills = composition.skills,
                tools = composition.tools,
                user = composition.user,
                inject = composition.inject,
                assistant = composition.assistant,
                toolResults = composition.toolResults,
                output = composition.output
            ),
            costCny = cost ?: 0.0
        )
    }

    /**
     * 记一次工具旁路请求的用量（联网检索）。
     *
     * 与聊天页同一口径：只并入会话累计与总账，不改本轮消息的用量；
     * 检索结果作为工具结果进入请求，输入构成记在「工具结果」一段。
     */
    private fun recordAuxUsage(app: Context, sessionId: String, aux: AuxUsage) {
        if (aux.promptTokens <= 0 && aux.completionTokens <= 0 && aux.searchRequests <= 0) return
        val hit = if (aux.cacheReadReported) aux.cachedTokens.coerceAtLeast(0) else 0
        // 与主对话一致：服务商没上报缓存字段时不计未命中；费用仍按整份输入计价
        val miss = if (aux.cacheReadReported) aux.uncachedInputTokens.coerceAtLeast(0) else 0
        val uncachedForCost = if (aux.cacheReadReported) miss else aux.promptTokens
        val cost = (CostBook.costOf(
            usageModel = aux.model,
            promptTokens = aux.promptTokens,
            completionTokens = aux.completionTokens,
            cachedTokens = hit,
            uncachedTokens = uncachedForCost,
            cacheWriteTokens = aux.cacheWriteTokens,
            atMillis = System.currentTimeMillis()
        ) ?: 0.0) + CostBook.searchCostCny(aux.searchRequests)
        SessionStore.addUsage(
            app,
            sessionId,
            SessionUsageDelta(
                promptTokens = aux.promptTokens,
                completionTokens = aux.completionTokens,
                requests = aux.modelRequests,
                auxCacheHitTokens = hit,
                auxCacheMissTokens = miss,
                composition = SessionComposition(toolResults = aux.promptTokens)
            )
        )
        UsageLedger.record(
            context = app,
            promptTokens = aux.promptTokens,
            completionTokens = aux.completionTokens,
            cacheHitTokens = hit,
            cacheMissTokens = miss,
            composition = LedgerComposition(toolResults = aux.promptTokens),
            costCny = cost,
            requests = aux.modelRequests,
            searches = aux.searchRequests,
            // 旁路命中 / 未命中另记 aux 字段，全局命中率只取对话侧
            aux = true,
            cacheWriteTokens = aux.cacheWriteTokens
        )
    }

    /**
     * 计费构成估算：与聊天页的 scaledComposition 同一口径，按真实 prompt tokens 等比折算。
     *
     * 消息取「真正发出去的那份请求视图」：有摘要时从分界起算，摘要本身计入「注入内容」。
     * 提示词与工具表都取自同一次请求的输入，估算才与真实请求一致。
     */
    private fun estimateComposition(
        input: PromptInput,
        registry: ToolRegistry,
        messages: List<ChatMessage>,
        summary: ContextSummaryState,
        promptTokens: Int,
        completionTokens: Int,
        windowTokens: Int = ProviderCatalog.DEFAULT_CONTEXT_WINDOW
    ): SessionComposition {
        // AgentLoop 只在分界合法时使用摘要，这里与之同源：分界为 0 即发送全部原文
        val start = if (summary.text.isEmpty()) 0 else summary.upTo.coerceIn(0, messages.size)
        val promptText = PromptBuilder.build(input, windowTokens)
        val skills = PromptBuilder.skillSectionTokens(input)
        val system = ((promptText?.let { ContextCompactor.estimateText(it) } ?: 0) - skills)
            .coerceAtLeast(0)
        val inject = if (start > 0) {
            ContextCompactor.estimateText(contextSummarySystemText(summary.text))
        } else {
            0
        }
        val specs = registry.specs()
        val tools = if (specs.isEmpty()) {
            0
        } else {
            ContextCompactor.estimateText(
                specs.joinToString("\n") { it.name + "\n" + it.description + "\n" + it.parametersJson }
            )
        }
        var user = 0
        var assistant = 0
        var toolResults = 0
        for (i in start until messages.size) {
            when (messages[i].role) {
                "user" -> user += ContextCompactor.estimate(messages[i])
                "assistant" -> assistant += ContextCompactor.estimate(messages[i])
                "tool" -> toolResults += ContextCompactor.estimate(messages[i])
                else -> Unit
            }
        }
        val total = system + skills + tools + inject + user + assistant + toolResults
        if (total <= 0) return SessionComposition(output = completionTokens)
        fun part(value: Int): Int =
            (value.toDouble() * promptTokens / total).roundToInt().coerceAtLeast(0)
        return SessionComposition(
            system = part(system),
            skills = part(skills),
            tools = part(tools),
            user = part(user),
            inject = part(inject),
            assistant = part(assistant),
            toolResults = part(toolResults),
            output = completionTokens
        )
    }
}

