package com.zmf.agent.feature.schedule

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.zmf.agent.core.log.FileLog

/**
 * 闹钟到点后的入口。
 *
 * 仅负责转发：广播的 onReceive 执行预算只有数秒，而一轮 Agent 可能持续数分钟，
 * 实际工作交给 [ScheduleRunner]（由它启动常驻前台服务保持进程存活，再开启应用级协程）。
 *
 * 在 Manifest 中以 exported=false 注册，并使用自定义 action，其他应用无法发送该广播，也不会与系统广播冲突。
 */
class ScheduleReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_FIRE) return
        val taskId = intent.getStringExtra(EXTRA_TASK_ID).orEmpty()
        if (taskId.isEmpty()) return
        // 先记一行：这一行证明广播确实送达。日志里只剩这一行而没有后续，
        // 说明进程在转发后被杀；整行缺失则说明闹钟没送达或被系统清掉。
        FileLog.init(context.applicationContext)
        FileLog.log(TAG, "收到触发广播：" + taskId)
        ScheduleRunner.fire(context, taskId)
    }

    companion object {
        private const val TAG = "schedule"
        /** 自定义 action：与系统闹钟广播区分，仅本应用的 PendingIntent 会携带。 */
        const val ACTION_FIRE = "com.zmf.agent.feature.schedule.FIRE"

        /** 待执行任务的 id。 */
        const val EXTRA_TASK_ID = "task_id"
    }
}
