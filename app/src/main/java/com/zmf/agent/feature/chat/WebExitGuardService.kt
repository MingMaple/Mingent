package com.zmf.agent.feature.chat

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import com.zmf.agent.core.log.FileLog

/**
 * 退出清数据的任务移除监听服务。
 *
 * 只做一件事：应用从最近任务被划掉（`onTaskRemoved`）时，若用户开启「退出时清除数据」，
 * 执行清理（Cookie、网页存储、浏览记录、下载记录、标签恢复表与界面格局；书签与文件保留）。
 * 由 MainActivity.onCreate 与设置开关在开启时启动、关闭时停止；不做前台服务，也不常驻通知。
 */
class WebExitGuardService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!WebBrowserPrefs.clearOnExit(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        runCatching { WebExitCleanup.clearIfEnabled(applicationContext) }
            .onFailure { FileLog.log("browser", "任务移除清理失败：" + it.message) }
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    companion object {
        /** 按开关同步服务的启停：开启时启动监听，关闭时停止。 */
        fun sync(context: Context, on: Boolean) {
            val app = context.applicationContext
            val intent = Intent(app, WebExitGuardService::class.java)
            runCatching {
                if (on) app.startService(intent) else app.stopService(intent)
            }.onFailure { FileLog.log("browser", "退出清理服务同步失败：" + it.message) }
        }
    }
}
