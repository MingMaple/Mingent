package com.zmf.agent.app

import android.content.Intent
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.toArgb
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.zmf.agent.core.AppForeground
import com.zmf.agent.capability.runtime.MemoryMonitor
import com.zmf.agent.infra.system.ShizukuBridge
import com.zmf.agent.core.model.SharePayload
import com.zmf.agent.core.notify.Notifier
import com.zmf.agent.core.log.FileLog
import com.zmf.agent.feature.chat.ShareIntake
import com.zmf.agent.feature.schedule.ScheduleRunner
import com.zmf.agent.app.navigation.ChatScreen
import com.zmf.agent.uikit.common.NoticeHost
import com.zmf.agent.uikit.theme.AgentTheme
import com.zmf.agent.uikit.theme.Palette
import com.zmf.agent.core.prefs.ThemeMode
import com.zmf.agent.core.prefs.ThemeStore
import com.zmf.agent.core.prefs.FontSizeStore
import com.zmf.agent.core.prefs.GeneralPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 主界面：承载聊天页，并负责进程级初始化（通知会话跳转、崩溃日志写入、Shizuku 绑定、
 * 定时任务重排、窗口底色）与前台状态计数。
 */
class MainActivity : ComponentActivity() {

    companion object {
        /**
         * 最近一次配置变化（旋转、字号、深浅色等，见 manifest 的 configChanges）的时刻。
         *
         * 组合会因配置变化被拆除重建，浏览页的 `DisposableEffect` 随之触发 onDispose；
         * 那一次并不代表「用户离开浏览页」，据此不能拆视频全屏（否则旋转一发生全屏就被拆，
         * 表现为点了全屏只转了屏、画面回网页）。时间窗内视为配置变化引起，跳过拆除。
         */
        @Volatile
        var lastConfigChangeAt: Long = 0L
            private set
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        lastConfigChangeAt = android.os.SystemClock.uptimeMillis()
    }

    /** 从通知进入时需要切换到的会话；null 表示本次不是从通知进入。 */
    private var notificationSessionId by mutableStateOf<String?>(null)

    /**
     * 从系统分享进入时的待发内容；null 表示本次不是分享进入（或已被界面消费）。
     *
     * 与通知令牌同属一次性入口：解析后清空源 Intent，界面受理后再置空，
     * 因此配置变化与进程重建都不会二次进入分享模式。
     */
    private var sharePayload by mutableStateOf<SharePayload?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 实例与任务的可查证据：本包只允许一个 MainActivity（singleTask）。若仍出现第二个实例，
        // 该行会连续出现两次且 taskId 不同——那是「两个 ViewModel 各写一份会话」的现场，必须立刻修掉。
        FileLog.log("life", "onCreate 实例=" + Integer.toHexString(System.identityHashCode(this)) +
            " 任务=" + taskId + " 恢复=" + (savedInstanceState != null))
        // 冷启动：通知携带的是一次性令牌，兑换成功才切会话；伪造或已用过的令牌会得到 null
        notificationSessionId = sessionIdFrom(intent)
        // 读取后立即移除：Activity 因配置变化重建时会复用同一 Intent，残留 extra 会再次发起兑换
        // （令牌已作废，重建时兑换只会得到 null，但仍移除，避免无意义的沙箱读写）
        intent?.removeExtra(Notifier.EXTRA_SESSION_TOKEN)
        // 冷启动的分享：仅在「非重建」时受理。进程被回收后以 savedInstanceState 恢复时
        // 重新解析同一个 SEND Intent 会二次进入分享模式，那正是要避免的重复打扰
        if (savedInstanceState == null) sharePayload = takeShareIntent()
        installCrashHandler()
        enableEdgeToEdge()
        hideStatusBar()
        // Shizuku 必须在 setContent 之前初始化：权限页进入时即读取 state，
        // 且 binder 连接与丢失回调需先于界面挂载，否则首屏状态始终显示为「未安装」
        ShizukuBridge.init(this)
        // 定时任务：先注册到会话归档所需的窄口，再为所有已启用任务重排闹钟
        // （重排用于重装、重启或被系统清除后的兜底）
        // 日志须先于重排绑定：重排发生在界面之前，未绑定时它写的「重排 N 条」会被静默丢弃
        FileLog.init(this)
        // 冷启动清扫分享中转目录：上一次进程被回收时留下的批次在这里一次收掉（日志记清掉的批次与文件数）。
        // 必须排在 FileLog.init 之后；放在后台执行，不拖慢首帧，也不与本次分享的落盘抢目录
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { ShareIntake.sweepStale(this@MainActivity) }
        }
        // 工具跨层服务：产物登记、通知、上下文读数与生图；其余端口由界面绑定后补装
        runCatching { com.zmf.agent.app.graph.AppGraph.installTools(this) }
        // 退出清数据：开关打开时启动任务移除监听（划掉最近任务时触发清理）
        if (runCatching { com.zmf.agent.feature.chat.WebBrowserPrefs.clearOnExit(this) }.getOrDefault(false)) {
            runCatching { com.zmf.agent.feature.chat.WebExitGuardService.sync(this, true) }
        }
        // 下载完成提示：浏览器下载与助手下载共用同一回调
        runCatching { com.zmf.agent.feature.chat.registerDownloadNotice() }
        runCatching { ScheduleRunner.installBridge(this) }
        // 重排只读写任务表与闹钟，不参与首帧；放到后台执行，避免拖慢冷启动。
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { ScheduleRunner.rescheduleAll(this@MainActivity) }
        }
        // 必须早于 setContent：首帧显示的是窗口底色，未提前设置时深色主题冷启动会闪现系统浅色窗底
        applyWindowBackground()
        setContent {
            val context = applicationContext
            // 深浅色仅修改此处的 Compose 状态，不重建 Activity，会话状态不会丢失
            var mode by remember { mutableStateOf(ThemeStore.load(context)) }
            // 界面基准字号：合法性由 FontSizeStore 保证，读取结果已夹取到区间
            var baseFontSp by remember { mutableStateOf(FontSizeStore.load(context)) }
            // 消息正文展示模式：进程内唯一一份，切换即写盘，所有选择文本页读同一状态
            var textMode by remember { mutableStateOf(GeneralPrefs.loadTextMode(context)) }
            val dark = when (mode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            // 基准字号只放大文字（AgentTheme 内部仅换算 fontScale），修改不重建 Activity，会话不丢失
            AgentTheme(darkTheme = dark, baseFontSp = baseFontSp) {
                // 提示条挂在整棵界面的最外层：抽屉、设置各级页、全屏页都在它下面，
                // 任何位置发起的一次反馈都能以同一个形态出现在屏幕顶部
                Box(modifier = Modifier.fillMaxSize()) {
                    ChatScreen(
                        themeMode = mode,
                        onThemeModeChange = { picked ->
                            mode = picked
                            ThemeStore.save(context, picked)
                        },
                        baseFontSp = baseFontSp,
                        onBaseFontSpChange = { picked ->
                            baseFontSp = picked
                            FontSizeStore.save(context, picked)
                        },
                        textMode = textMode,
                        onTextModeChange = { picked ->
                            textMode = picked
                            GeneralPrefs.saveTextMode(context, picked)
                        },
                        initialSessionId = notificationSessionId,
                        initialShare = sharePayload,
                        // 载荷只交付一次：界面受理后立刻置空，重组不会再触发一次受理
                        onShareConsumed = { sharePayload = null }
                    )
                    NoticeHost(modifier = Modifier.align(Alignment.TopCenter))
                }
            }
        }
    }


    /**
     * 窗口底色取当前主题的页面背景色，避免启动与切页时露出系统默认底色。
     *
     * isSystemInDarkTheme() 只能在组合中读取；「跟随系统」档在此读取相同的夜间配置，
     * 判定结果与组合内一致。
     */
    private fun applyWindowBackground() {
        val systemNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val dark = when (ThemeStore.load(this)) {
            ThemeMode.SYSTEM -> systemNight
            ThemeMode.LIGHT -> false
            ThemeMode.DARK -> true
        }
        val color = if (dark) Palette.DarkBackground else Palette.LightBackground
        window.setBackgroundDrawable(ColorDrawable(color.toArgb()))
    }

    /** 点击通知（应用已在后台或前台）：兑换令牌后切换会话，不重建界面。 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        FileLog.log("life", "onNewIntent 实例=" + Integer.toHexString(System.identityHashCode(this)) +
            " 任务=" + taskId + " 动作=" + intent.action)
        // 必须刷新引用：不调 setIntent 时后续 getIntent() 仍返回首次启动的那一个
        setIntent(intent)
        sessionIdFrom(intent)?.let { notificationSessionId = it }
        // 同样移除令牌，避免重建时再次兑换
        intent.removeExtra(Notifier.EXTRA_SESSION_TOKEN)
        // 热启动的分享：singleTask 复用同一实例，按一次性语义解析并交给界面
        takeShareIntent()?.let { sharePayload = it }
    }

    /**
     * 状态栏沉浸：与 Salt 一致，默认完全隐藏，从屏幕顶部下滑时才临时伸出，
     * 约两秒后由系统自动收回（BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE）。
     *
     * 不隐藏导航栏：底部手势条是全面屏返回的唯一提示，隐藏后不便于操作。
     */
    private fun hideStatusBar() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.statusBars())
        }
    }

    /**
     * 回到前台、切回本应用或旋转屏幕后系统可能重新显示状态栏；重新申请隐藏，
     * 保证每次回到聊天页都恢复沉浸式，而不是等用户再下滑一次。
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideStatusBar()
    }

    /** 前台计数加 1：只有实际显示在屏幕上的 Activity 才算用户正在查看，通知据此决定是否弹出。 */
    override fun onResume() {
        super.onResume()
        AppForeground.active++
        // X09：界面在前台也参与内存采样；是否真正写行由采样前的活动判定决定
        MemoryMonitor.start(MemoryMonitor.OWNER_UI)
    }

    override fun onPause() {
        super.onPause()
        // 计数为正时才递减：个别机型或多窗口会重复回调，减为负数会导致前台判断持续错误，影响通知发送
        if (AppForeground.active > 0) AppForeground.active--
        // 仍有前台界面（分屏/多窗口）时不停；全部退到后台才注销这个触发方
        if (!AppForeground.isForeground) MemoryMonitor.stop(MemoryMonitor.OWNER_UI)
    }

    /**
     * 退至后台时强制刷新日志队列。
     *
     * 用户常直接从最近任务中划掉应用，该过程仅触发 onStop；日志为异步写入，
     * 不在此刷新则最近若干行（常包含问题线索）会随进程丢失。300ms 为写线程余量。
     */
    override fun onStop() {
        super.onStop()
        runCatching { com.zmf.agent.core.log.FileLog.flush(300L) }
    }

    /**
     * 退出时清除数据：Activity 真正结束（返回退出、非旋转重建）时兜底执行一次；
     * 关闭全部网页标签与从最近任务划掉由 [com.zmf.agent.feature.chat.WebExitGuardService]
     * 与 `BrowserHolder.close` 触发。切到后台再回来不清。
     */
    override fun onDestroy() {
        if (isFinishing && !isChangingConfigurations) {
            runCatching { com.zmf.agent.feature.chat.WebExitCleanup.clearIfEnabled(applicationContext) }
        }
        super.onDestroy()
    }

    /**
     * 解析并消费当前 Intent 里的分享内容。
     *
     * 解析成功即抹掉 extra 并换一个空 Intent：Activity 因配置变化重建时会复用同一 Intent，
     * 残留的正文与图片会被再受理一次。两秒内的重复投递由 [ShareIntake.accept] 拦下。
     */
    private fun takeShareIntent(): SharePayload? {
        val current = intent ?: return null
        // 相册多选分享走 SEND_MULTIPLE，单条与多条的内容都从 EXTRA_STREAM 取
        val action = current.action
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return null
        val accepted = ShareIntake.from(this, current) ?: return null
        current.removeExtra(Intent.EXTRA_TEXT)
        current.removeExtra(Intent.EXTRA_STREAM)
        current.clipData = null
        setIntent(Intent())
        if (!ShareIntake.accept(accepted)) {
            FileLog.log("share", "重复分享已丢弃")
            return null
        }
        return accepted
    }

    /** 用通知携带的一次性令牌换取会话 id；令牌缺失、伪造或已用过时返回 null。 */
    private fun sessionIdFrom(intent: Intent?): String? =
        Notifier.consumeSessionToken(this, intent?.getStringExtra(Notifier.EXTRA_SESSION_TOKEN))

    /**
     * 崩溃日志写入。
     *
     * 本机 vivo 设备没有可用的 logcat，崩溃后只能通过 adb 现场获取；将 crash.log 写入外部私有目录，
     * 用户可在「设置 → 日志」中直接查看，无需再描述现象。写入失败不得影响原有崩溃流程。
     */
    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            // 日志改为异步队列后，崩溃前必须先将队列刷出，否则最后数十行（通常包含线索）会随进程丢失
            runCatching { com.zmf.agent.core.log.FileLog.flush(2000L) }
            runCatching { appendCrashLog(thread, error) }
            // 崩溃现场保留 7 天（裁定 B）：写入后立即裁掉更旧的块并压回 256KB 以内
            runCatching { com.zmf.agent.core.log.FileLog.trimCrashLog(this) }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun appendCrashLog(thread: Thread, error: Throwable) {
        // 外部存储不可用时 getExternalFilesDir 返回 null，退回应用内部日志目录，避免写出相对路径导致静默丢失
        val dir = runCatching { com.zmf.agent.core.log.FileLog.logDir(this) }.getOrNull()
            ?: java.io.File(filesDir, "logs")
        if (!dir.exists()) dir.mkdirs()
        val version = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrDefault("?")
        val text = buildString {
            append(
                java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US)
                    .format(java.util.Date())
            )
            append(" [crash] v").append(version)
            append(" sdk=").append(Build.VERSION.SDK_INT)
            append(" model=").append(Build.MODEL)
            append(" thread=").append(thread.name)
            append('\n')
            append(Log.getStackTraceString(error))
            append('\n')
        }
        java.io.File(dir, "crash.log").appendText(text, Charsets.UTF_8)
    }
}
