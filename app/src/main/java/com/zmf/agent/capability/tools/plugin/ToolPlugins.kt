package com.zmf.agent.capability.tools.plugin

import com.zmf.agent.capability.port.DownloadControl
import com.zmf.agent.capability.port.FigureRender
import com.zmf.agent.capability.port.ScreenCapture
import com.zmf.agent.capability.port.SessionDelivery
import com.zmf.agent.capability.port.ToolEnv
import com.zmf.agent.capability.port.UserNotifier
import com.zmf.agent.capability.port.WebControl
import com.zmf.agent.capability.port.WebDataControl
import com.zmf.agent.capability.prompt.PromptSection
import com.zmf.agent.capability.tools.Tool
import com.zmf.agent.capability.tools.agent.list_agents.ListAgentsTool
import com.zmf.agent.capability.tools.agent.send_message.SendMessageTool
import com.zmf.agent.capability.tools.agent.subagent_archive.SubAgentArchiveTool
import com.zmf.agent.capability.tools.agent.subagent.TaskTool
import com.zmf.agent.capability.tools.browser.browser_click.BrowserClickTool
import com.zmf.agent.capability.tools.browser.browser_bookmarks.BrowserBookmarksTool
import com.zmf.agent.capability.tools.browser.browser_cookies.BrowserCookiesTool
import com.zmf.agent.capability.tools.browser.browser_downloads.BrowserDownloadsTool
import com.zmf.agent.capability.tools.browser.browser_extract.BrowserExtractTool
import com.zmf.agent.capability.tools.browser.browser_history.BrowserHistoryTool
import com.zmf.agent.capability.tools.browser.browser_open.BrowserOpenTool
import com.zmf.agent.capability.tools.browser.browser_present.BrowserPresentTool
import com.zmf.agent.capability.tools.browser.browser_scroll.BrowserScrollTool
import com.zmf.agent.capability.tools.browser.browser_search.BrowserSearchTool
import com.zmf.agent.capability.tools.browser.browser_settings.BrowserSettingsTool
import com.zmf.agent.capability.tools.browser.browser_snapshot.BrowserSnapshotTool
import com.zmf.agent.capability.tools.browser.browser_tabs.BrowserTabsTool
import com.zmf.agent.capability.tools.browser.browser_type.BrowserTypeTool
import com.zmf.agent.capability.tools.browser.browser_wait.BrowserWaitTool
import com.zmf.agent.capability.tools.capture.screenshot.ScreenshotTool
import com.zmf.agent.capability.tools.context.context_clear.ContextClearTool
import com.zmf.agent.capability.tools.context.context_compact.ContextCompactTool
import com.zmf.agent.capability.tools.context.context_recall.ContextRecallTool
import com.zmf.agent.capability.tools.context.context_status.ContextStatusTool
import com.zmf.agent.capability.tools.file.apply_patch.ApplyPatchTool
import com.zmf.agent.capability.tools.file.delete_file.DeleteFileTool
import com.zmf.agent.capability.tools.file.edit_file.EditFileTool
import com.zmf.agent.capability.tools.file.glob.GlobTool
import com.zmf.agent.capability.tools.file.grep.GrepTool
import com.zmf.agent.capability.tools.file.present.PresentTool
import com.zmf.agent.capability.tools.file.read_file.ReadFileTool
import com.zmf.agent.capability.tools.file.write_file.WriteFileTool
import com.zmf.agent.capability.tools.goal.goal.GoalTool
import com.zmf.agent.capability.tools.interaction.ask_user_question.AskUserQuestionTool
import com.zmf.agent.capability.tools.interaction.notify_user.NotifyUserTool
import com.zmf.agent.capability.tools.media.draw_figure.DrawFigureTool
import com.zmf.agent.capability.tools.media.generate_image.GenerateImageTool
import com.zmf.agent.capability.tools.media.read_image.ReadImageTool
import com.zmf.agent.capability.tools.memory.mem.MemTool
import com.zmf.agent.capability.tools.plan.write_plan.PlanTool
import com.zmf.agent.capability.tools.schedule.scheduled_task_manage.ScheduledTaskManageTool
import com.zmf.agent.capability.tools.schedule.scheduled_task_view.ScheduleViewTool
import com.zmf.agent.capability.tools.session.peer.PeerTool
import com.zmf.agent.capability.tools.session.session_list.SessionListTool
import com.zmf.agent.capability.tools.session.session_manage.SessionManageTool
import com.zmf.agent.capability.tools.session.session_search.SessionSearchTool
import com.zmf.agent.capability.tools.session.session_send.SessionSendTool
import com.zmf.agent.capability.tools.shell.job_kill.JobKillTool
import com.zmf.agent.capability.tools.shell.job_list.JobListTool
import com.zmf.agent.capability.tools.shell.job_output.JobOutputTool
import com.zmf.agent.capability.tools.shell.job_start.JobStartTool
import com.zmf.agent.capability.tools.shell.terminal.TerminalTool
import com.zmf.agent.capability.tools.skill.skill.SkillTool
import com.zmf.agent.capability.tools.skill.skill_save.SkillSaveTool
import com.zmf.agent.capability.tools.system.shizuku.ShizukuTool
import com.zmf.agent.capability.tools.task.todo_write.TodoTool
import com.zmf.agent.capability.tools.web.web_fetch.WebTool
import com.zmf.agent.capability.tools.web.web_search.WebSearchTool
import com.zmf.agent.capability.tools.web.download_file.DownloadFileTool
import com.zmf.agent.capability.tools.workspace.workspace_list.WorkspaceListTool
import com.zmf.agent.capability.tools.workspace.workspace_manage.WorkspaceManageTool
import com.zmf.agent.core.log.FileLog

/**
 * 内置工具插件清单。
 *
 * 注册单位是单个工具：一个工具即一个插件，`id` 与 [Tool.name] 相同。[group] 只用于文档
 * 与界面分组，不参与注册，也不产生组级依赖；[ToolPlugin.requires] 只约束本工具。
 *
 * [all] 按工具名排序，提示词片段按此顺序编号：请求前缀因此逐字节稳定。
 */
object ToolPlugins {

    private const val TAG = "tools"

    /** 全部内置工具插件，按工具名排序。 */
    val all: List<ToolPlugin> = listOf(
        ToolPlugin(
            ApplyPatchTool(),
            group = "file",
            prompt = "多文件或多块协同修改使用 apply_patch。"
        ),
        ToolPlugin(
            AskUserQuestionTool(),
            group = "interaction",
            prompt = "存在歧义且无法从工作区或历史中推断时，使用 ask_user_question 提出结构化问题；" +
                "回答到达后继续执行，不得重复提问。"
        ),
        ToolPlugin(
            BrowserBookmarksTool(),
            group = "browser",
            requires = setOf(WebDataControl::class),
            prompt = "查看、加入、改名或删除书签用 browser_bookmarks；删除需 confirm=true，" +
                "非用户明确要求时先向用户确认。书签保持全局一份，与浏览页书签页共用。"
        ),
        ToolPlugin(BrowserClickTool(), group = "browser", requires = setOf(WebControl::class)),
        ToolPlugin(
            BrowserCookiesTool(),
            group = "browser",
            requires = setOf(WebDataControl::class),
            prompt = "查看、写入或删除当前会话的 Cookie 用 browser_cookies；HttpOnly 项不在可读名单内。" +
                "清空与批量删除前先向用户确认（confirm=true）。"
        ),
        ToolPlugin(
            BrowserDownloadsTool(),
            group = "browser",
            requires = setOf(WebDataControl::class),
            prompt = "查看当前会话的浏览器下载并暂停、继续、重试、取消、删记录或删文件用 browser_downloads；" +
                "list 同时返回待助手处理的页面下载请求 pending_downloads；删除文件与清空记录需 confirm=true，先向用户确认。"
        ),
        ToolPlugin(BrowserExtractTool(), group = "browser", requires = setOf(WebControl::class)),
        ToolPlugin(
            BrowserHistoryTool(),
            group = "browser",
            requires = setOf(WebDataControl::class),
            prompt = "查看或删除浏览记录用 browser_history；浏览记录所有会话共用，不按会话隔离。清空与批量删除前先向用户确认（confirm=true）。"
        ),
        ToolPlugin(
            BrowserOpenTool(),
            group = "browser",
            requires = setOf(WebControl::class),
            prompt = "操作网页时先使用 browser_open 打开地址，再以 browser_snapshot 取得可交互节点与 ref；" +
                "点击与输入只使用 ref，页面导航后必须重新获取快照。助手操作期间该标签只读，" +
                "用户仍可上下滚动；用户终止后当次操作返回固定文案，不得立即重试同一操作。" +
                "需要无痕标签时传 incognito=true；未传时按普通标签处理，与用户当前无痕状态相互独立。"
        ),
        ToolPlugin(
            BrowserPresentTool(),
            group = "browser",
            requires = setOf(WebControl::class),
            prompt = "browser_present 切换标签的静默与前台：让用户看到你在操作的页面用 foreground=true，" +
                "页面不重建、进度保留；转静默用 foreground=false。静默期间标签对用户不可见。"
        ),
        ToolPlugin(
            BrowserSearchTool(),
            group = "browser",
            requires = setOf(WebDataControl::class, WebControl::class),
            prompt = "需要在浏览页里按搜索引擎搜索或打开输入时用 browser_search；" +
                "只做静态检索用 web_search。foreground=false 时结果标签转静默；需要无痕标签时传 incognito=true。"
        ),
        ToolPlugin(BrowserScrollTool(), group = "browser", requires = setOf(WebControl::class)),
        ToolPlugin(
            BrowserSettingsTool(),
            group = "browser",
            requires = setOf(WebDataControl::class),
            prompt = "查看或修改浏览器设置、清除浏览器数据用 browser_settings；清除类动作不可恢复，" +
                "先向用户确认再以 confirm=true 发送。电脑模式按会话独立，搜索引擎选择态全局共用。"
        ),
        ToolPlugin(BrowserSnapshotTool(), group = "browser", requires = setOf(WebControl::class)),
        ToolPlugin(
            BrowserTabsTool(),
            group = "browser",
            requires = setOf(WebDataControl::class),
            prompt = "管理标签用 browser_tabs：list 看 tab_id、active、silent、incognito 与 owner；activate 切换；close 关闭；" +
                "back / forward / reload 页内导航。静默占用的标签先用 browser_present 设为前台再切换。"
        ),
        ToolPlugin(BrowserTypeTool(), group = "browser", requires = setOf(WebControl::class)),
        ToolPlugin(BrowserWaitTool(), group = "browser", requires = setOf(WebControl::class)),
        ToolPlugin(ContextStatusTool(), group = "context"),
        // 不带 prompt：清空不是「该推荐的动作」，只在系统提示段给出授权行时才该被想起
        ToolPlugin(ContextClearTool(), group = "context"),
        ToolPlugin(
            ContextCompactTool(),
            group = "context",
            prompt = "上下文水位偏高、或一次大任务告一段落时，用 context_compact 压缩并写胶囊；" +
                "capsule 必须自己写清目标、已完成与下一步，工具不代写。主会话默认压到当前步之前；" +
                "keepTurns 在压缩成功后追加最近若干轮原文，胶囊重点写窗口之外的目标、结论、约束与下一步。" +
                "子智能体调用只压自身上下文，不写胶囊；压缩后按胶囊继续，不要复述历史。"
        ),
        ToolPlugin(
            ContextRecallTool(),
            group = "context",
            prompt = "需要确认本会话何时压缩过、压了哪一段、是否退过兜底或清空过摘要时，" +
                "使用 context_recall 查上下文流水；它不查对话正文，查说过什么用 session_search。"
        ),
        ToolPlugin(DeleteFileTool(), group = "file"),
        ToolPlugin(
            DrawFigureTool(),
            group = "media",
            requires = setOf(FigureRender::class),
            prompt = "需要图形辅助讲解时使用 draw_figure；只画讲解必需的结构，标签使用用户语言；" +
                "图示会自动显示在回复中，不要在正文写图片链接；函数表达式写显式乘号与括号；" +
                "输出路径已存在时换一个新路径。简单问答不必绘图。"
        ),
        ToolPlugin(
            EditFileTool(),
            group = "file",
            prompt = "修改已有文件前先读取。单处精确替换使用 edit_file。"
        ),
        ToolPlugin(
            GenerateImageTool(),
            group = "media",
            prompt = "生成图片使用 generate_image，调用前先确定 output_path；产出后必须调用 present 声明该文件。" +
                "未配置图像模型时应说明原因，不得反复重试。"
        ),
        ToolPlugin(
            GlobTool(),
            group = "file",
            prompt = "路径不确定时先用 glob 或 grep 定位，不得猜测。"
        ),
        ToolPlugin(GoalTool(), group = "goal"),
        ToolPlugin(GrepTool(), group = "file"),
        ToolPlugin(JobKillTool(), group = "shell"),
        ToolPlugin(JobListTool(), group = "shell"),
        ToolPlugin(JobOutputTool(), group = "shell"),
        ToolPlugin(
            JobStartTool(),
            group = "shell",
            prompt = "长命令使用 job_start 转为后台任务，再以 job_output 读取输出、以 job_kill 终止；" +
                "不得以轮询方式反复读取同一后台任务。"
        ),
        ToolPlugin(
            ListAgentsTool(),
            group = "agent",
            prompt = "查看子智能体与统计用 list_agents；需要明细时传 detail=true，历史记录默认包含归档项；本工具不返回消息正文。"
        ),
        ToolPlugin(MemTool(), group = "memory"),
        ToolPlugin(
            NotifyUserTool(),
            group = "interaction",
            requires = setOf(UserNotifier::class),
            prompt = "需要用户在稍后处理某事项时使用 notify_user，并在正文中说明事项与下一步。"
        ),
        ToolPlugin(PeerTool(), group = "session"),
        ToolPlugin(PresentTool(), group = "file"),
        ToolPlugin(ReadFileTool(), group = "file"),
        ToolPlugin(
            ReadImageTool(),
            group = "media",
            prompt = "查看图片使用 read_image，图片内容直接交给模型，不使用文字转述。"
        ),
        ToolPlugin(ScheduledTaskManageTool(), group = "schedule"),
        ToolPlugin(ScheduleViewTool(), group = "schedule"),
        ToolPlugin(SendMessageTool(), group = "agent"),
        ToolPlugin(
            SessionSendTool(),
            group = "session",
            requires = setOf(SessionDelivery::class),
            prompt = "向其他会话下发任务用 session_send；它只返回受理结果与节点，不返回对方正文，不得代替用户回复，也不得广播。" +
                "组内成员不得向统筹者或组内成员发送正文，组内结果由统筹者用 peer 按节点取回。"
        ),
        ToolPlugin(SessionManageTool(), group = "session"),
        ToolPlugin(SessionListTool(), group = "session"),
        ToolPlugin(SessionSearchTool(), group = "session"),
        ToolPlugin(ShizukuTool(), group = "system"),
        ToolPlugin(
            SkillTool(),
            group = "skill",
            prompt = "技能正文只在需要时加载；加载后按其步骤执行，不得自行改写技能内容。" +
                "技能脚本产出的文件与其他工具产出同等对待，交付前仍须用 present 声明。"
        ),
        ToolPlugin(SkillSaveTool(), group = "skill"),
        ToolPlugin(
            ScreenshotTool(),
            group = "capture",
            requires = setOf(ScreenCapture::class),
            prompt = "截屏使用 screenshot，调用前先确定 output_path；截取本应用窗口使用 source=self，不需要申请权限；" +
                "截取其他应用必须使用 source=foreground_app，并要求已启用无障碍服务且目标应用位于前台。" +
                "截屏产出后必须调用 present 声明该文件，不得用于屏幕点击。"
        ),
        ToolPlugin(
            TaskTool(),
            group = "agent",
            prompt = "子智能体拥有独立上下文，只回传结论。需要交叉验证或并行调查时使用 subagent；" +
                "需要承接父会话上下文时传 inherit（none/summary/recent）；" +
                "不得把同一任务重复派发给多个子智能体。"
        ),
        ToolPlugin(
            SubAgentArchiveTool(),
            group = "agent",
            prompt = "清除或恢复子智能体用 subagent_archive：archived=true 清除（等同于归档），archived=false 恢复；清除不删除记录，历史始终保留。"
        ),
        ToolPlugin(TerminalTool(), group = "shell"),
        ToolPlugin(TodoTool(), group = "task"),
        ToolPlugin(WebTool(), group = "web"),
        ToolPlugin(WebSearchTool(), group = "web"),
        ToolPlugin(
            DownloadFileTool(),
            group = "web",
            requires = setOf(DownloadControl::class),
            prompt = "把网址指向的文件下载到设备用 download_file：start 开始（url 必填，可给定 output_path 与 connections）；" +
                "status 查进度；pause / resume / cancel 控制任务。省略 output_path 时落到公共「下载」目录，当前档不能写公共目录时须指定工作区内 output_path。" +
                "返回的 phase 为 done 表示完成，failed 表示失败并带 error；超时未完成时按返回的 id 用 status 继续查。"
        ),
        ToolPlugin(WorkspaceManageTool(), group = "workspace"),
        ToolPlugin(WorkspaceListTool(), group = "workspace"),
        ToolPlugin(
            WriteFileTool(),
            group = "file",
            prompt = "新建文件或整文件重写使用 write_file。"
        ),
        ToolPlugin(PlanTool(), group = "plan")
    ).sortedBy { it.id }

    /**
     * 依赖齐备的插件。
     *
     * 逐条校验 [ToolPlugin.requires]：缺失服务时只跳过该工具，同组其他工具照常注册。
     */
    fun available(): List<ToolPlugin> =
        all.filter { ToolEnv.verify(it.id, it.requires).isEmpty() }

    /** 已装配的工具本体。 */
    fun tools(): List<Tool> = available().map { it.tool }

    /** 提示词片段；只输出已装配工具，序号仍按 [all] 下标分配。 */
    fun promptSections(): List<PromptSection> {
        val services = ToolEnv.services()
        return all.mapIndexedNotNull { index, plugin ->
            if (services.missing(plugin.requires).isEmpty()) plugin.promptSection(index) else null
        }
    }

    /** 启动日志：逐工具一行；依赖缺失时补记一条缺失详情。 */
    fun logSummary() {
        for (plugin in all) {
            val missing = ToolEnv.services().missing(plugin.requires)
            FileLog.log(
                TAG,
                "工具「" + plugin.id + "」（分组 " + plugin.group + "）：" +
                    (if (missing.isEmpty()) "已装配" else "未装配")
            )
            if (missing.isNotEmpty()) {
                FileLog.log(
                    TAG,
                    "工具「" + plugin.id + "」缺少服务：" + missing.joinToString(", ") + "，仅跳过该工具"
                )
            }
        }
    }
}
