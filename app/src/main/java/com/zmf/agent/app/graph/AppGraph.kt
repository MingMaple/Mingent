package com.zmf.agent.app.graph

import android.content.Context
import com.zmf.agent.capability.download.DownloadControlImpl
import com.zmf.agent.capability.notify.NotifierAdapter
import com.zmf.agent.capability.port.FigureRender
import com.zmf.agent.capability.port.ToolEnv
import com.zmf.agent.capability.port.ToolServices
import com.zmf.agent.capability.runtime.ContextStatusBridge
import com.zmf.agent.core.model.FigureRendered
import com.zmf.agent.core.model.FigureScene
import com.zmf.agent.feature.chat.BrowserAutomation
import com.zmf.agent.feature.chat.WebDataAutomation
import com.zmf.agent.feature.schedule.ScheduleRunner
import com.zmf.agent.infra.figure.AndroidFigureRenderer
import com.zmf.agent.app.llm.ProviderImageGenerator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 组合根：装配工具可用的跨层服务。
 *
 * 进程启动时调用一次；会话相关端口（投递、网页控制）由各自的持有者在界面绑定后补充。
 * 本对象是全工程唯一允许同时引用 `capability`、`infra` 与 `feature` 的装配点。
 */
object AppGraph {

    /** 安装进程级服务；重复调用以最后一次为准。 */
    fun installTools(context: Context) {
        val app = context.applicationContext
        ToolEnv.install(
            ToolServices(
                notifier = NotifierAdapter(app),
                screenCapture = AppScreenCapture(app),
                contextMetrics = ContextStatusBridge,
                imageGenerator = ProviderImageGenerator(app),
                figureRender = AndroidFigureRenderAdapter
            )
        )
        // 网页控制端口：浏览页在组合时建立租赁，此处只装配端口引用
        ToolEnv.attach { it.copy(webControl = BrowserAutomation) }
        // 浏览器数据与标签管理端口：复用 web 管理页的存储与浏览器状态
        ToolEnv.attach { it.copy(webData = WebDataAutomation) }
        // 下载控制端口：助手 download_file 与浏览器下载共用同一份记录与多连接下载引擎
        ToolEnv.attach { it.copy(downloadControl = DownloadControlImpl) }
        // 会话间投递端口：session_send 经此向其他会话投递消息并取得节点
        ScheduleRunner.installDelivery(app)
        ToolEnv.attach { it.copy(delivery = ScheduleRunner) }
    }
}

/**
 * 图示渲染端口的实现转接：把渲染调用交给 infra 的 Android Canvas 渲染器。
 *
 * 端口声明在 capability，实现在 infra，只有 app 层能把两者接起来；
 * 渲染固定放在 IO 线程执行，避免读取模板与 PNG 编码占用主线程。
 */
private object AndroidFigureRenderAdapter : FigureRender {
    override suspend fun render(scene: FigureScene): FigureRendered =
        withContext(Dispatchers.IO) { AndroidFigureRenderer.render(scene) }
}
