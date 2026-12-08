package com.zmf.agent.capability.runtime

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.zmf.agent.capability.tts.TtsRuntime

/**
 * 朗读前台服务：朗读期间保持一条常驻通知，使 App 退到后台或锁屏后音频与进度不被系统回收。
 *
 * 与 [AgentForegroundService] 相互独立：渠道、通知 id 与启停时机都分开，
 * 两者的通知不会互相顶掉。本服务只在朗读开始时启动、朗读结束时停止，
 * 不参与「后台运行」的开关，也不负责音频解码与分句（那是朗读运行时的事）。
 *
 * 通知上的两个按钮通过 [PendingIntent.getService] 回到本服务，再转交
 * [TtsRuntime.onServiceAction]：页面、通知与锁屏三处因此共用同一套暂停 / 继续 / 停止语义。
 */
class TtsPlaybackService : Service() {

    companion object {
        private const val CHANNEL_ID = "tts_playback"
        private const val CHANNEL_NAME = "语音朗读"

        /** 与 [AgentForegroundService] 的 1001 分开，两个前台服务并存时各持一条通知。 */
        private const val NOTIFICATION_ID = 1002

        /** 通知按钮的动作：暂停 / 继续同一按钮，语义由运行时按当前状态判定。 */
        private const val ACTION_TOGGLE = "tts.toggle"

        /** 通知按钮的动作：停止朗读并撤下通知。 */
        private const val ACTION_STOP = "tts.stop"

        /** 通知标题的缺省值：运行时尚未来得及上报时使用。 */
        private const val DEFAULT_TITLE = "语音朗读"

        /** 唤醒锁标签，出现在电池统计里；带类名便于定位是谁在耗电。 */
        private const val WAKE_LOCK_TAG = "Mingent:TtsPlaybackService"

        /** 当前通知标题与按钮状态；由 [update] 写入，供实例重建后沿用。 */
        @Volatile
        private var title: String = DEFAULT_TITLE

        @Volatile
        private var playing: Boolean = false

        /** 正在运行的实例；为 null 表示服务未启动，此时 [update] 只记录状态。 */
        @Volatile
        private var instance: TtsPlaybackService? = null

        /**
         * 启动前台服务；重复调用幂等。
         *
         * 系统拒绝前台启动时退回普通 startService，不向上抛出异常：朗读本身不应因此中断。
         */
        fun start(context: Context) {
            val intent = Intent(context, TtsPlaybackService::class.java)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (t: Throwable) {
                runCatching { context.startService(intent) }
            }
        }

        /**
         * 更新通知标题与按钮文案。
         *
         * 服务未启动时只记录状态，由随后的 [start] 在首帧通知里带上，不额外拉起后台服务。
         */
        fun update(context: Context, title: String, playing: Boolean) {
            this.title = title
            this.playing = playing
            instance?.refreshNotification()
        }

        /** 停止朗读服务：撤下通知并结束服务，失败时静默处理。 */
        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, TtsPlaybackService::class.java)) }
        }
    }

    /** 朗读期间的唤醒锁；只在服务存活期内持有，退出路径必须释放。 */
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        // 锁与前台服务同生命周期：锁屏后段边界的合成与播放不再被 Doze 掐停
        acquireWakeLock()
        // minSdk 26，通知渠道 API 可直接使用
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "朗读期间保持常驻，并提供暂停与停止"
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 先进入前台再分发动作：startForegroundService 之后未及时进入前台会由系统抛出异常，
        // 「停止」动作会立刻结束服务，也不能省掉这一步
        startForeground(NOTIFICATION_ID, buildNotification())
        when (intent?.action) {
            ACTION_TOGGLE -> TtsRuntime.onServiceAction("toggle")
            ACTION_STOP -> {
                // 停止动作会立刻结束服务，先撤锁，不依赖 onDestroy 的调用时序
                releaseWakeLock()
                TtsRuntime.onServiceAction("stop")
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        instance = null
        // 通知随服务一并撤下，避免朗读结束后残留一条不可用的控制条
        stopForeground(STOP_FOREGROUND_REMOVE)
        // 任何退出路径（正常读完、用户停止、系统回收）都必须撤锁
        releaseWakeLock()
        super.onDestroy()
    }

    /**
     * 申请唤醒锁；重复调用幂等，申请失败只影响锁屏保活，不影响朗读本身。
     *
     * 不设超时：朗读时长由用户决定，短超时会在长文中间悄悄断掉保活；
     * 锁的生命周期由服务边界兜底，服务结束即释放。
     */
    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        if (wakeLock != null) return
        val power = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
        // 非计数模式：重复释放不会抛异常，也不会因计数残留导致锁永不释放
        lock.setReferenceCounted(false)
        runCatching { lock.acquire() }
        wakeLock = lock
    }

    /** 释放唤醒锁；先判 isHeld 避免非计数模式下对未持有的锁调用 release。 */
    private fun releaseWakeLock() {
        wakeLock?.let { runCatching { if (it.isHeld) it.release() } }
        wakeLock = null
    }

    /** 服务运行期间刷新同一条通知，不重复 startForeground。 */
    private fun refreshNotification() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { manager.notify(NOTIFICATION_ID, buildNotification()) }
    }

    private fun buildNotification(): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText("点此返回")
            .setContentIntent(contentIntent())
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        if (playing) {
            builder.addAction(
                android.R.drawable.ic_media_pause,
                "暂停",
                serviceIntent(ACTION_TOGGLE, 1)
            )
        } else {
            builder.addAction(
                android.R.drawable.ic_media_play,
                "继续",
                serviceIntent(ACTION_TOGGLE, 1)
            )
        }
        builder.addAction(
            android.R.drawable.ic_menu_close_clear_cancel,
            "停止",
            serviceIntent(ACTION_STOP, 2)
        )
        return builder.build()
    }

    /** 点击通知返回 App：NEW_TASK 复用已有任务，不重建 MainActivity。 */
    private fun contentIntent(): PendingIntent {
        val intent = Intent().setClassName(this, com.zmf.agent.core.AppEntry.ACTIVITY)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    /** 通知按钮回到本服务；请求码分开，两个 PendingIntent 不会互相覆盖。 */
    private fun serviceIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, TtsPlaybackService::class.java).setAction(action)
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }
}
