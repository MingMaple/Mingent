package com.zmf.agent.feature.chat

import androidx.compose.ui.graphics.vector.ImageVector
import com.zmf.agent.capability.tools.toolHeadline
import com.zmf.agent.uikit.icons.DshIcons
import com.zmf.agent.uikit.icons.PlanIcon

/**
 * 工具卡与轨迹卡的视觉分配：按工具类别共用图标，不为每个工具单独绘制。
 *
 * 分类口径对齐 DSH 的 tool view：搜索统一用放大镜、读写文件统一用纸页与铅笔、
 * 命令统一用终端、网页统一用浏览器，未归类工具用星芒；提问单独用问号图标并在标题上写明。
 */
internal fun toolIconOf(name: String): ImageVector = when {
    name == ASK_TOOL_NAME -> DshIcons.Question
    name == "read_file" || name == "present" -> DshIcons.File
    name == "read_image" || name == "screenshot" -> DshIcons.Eye
    name == "write_file" || name == "edit_file" || name == "apply_patch" -> DshIcons.Edit
    name == "delete_file" -> DshIcons.Trash
    name == "glob" || name == "grep" || name == "web_search" -> DshIcons.Search
    name == "terminal" || name == "job_start" || name == "job_output" ||
        name == "job_list" || name == "job_kill" || name == "shizuku" -> DshIcons.Terminal
    name == "download_file" -> DshIcons.Download
    name == "web_fetch" || name.startsWith("browser_") -> DshIcons.Browser
    name.startsWith("session_") || name == "peer" || name == "subagent" ||
        name.startsWith("subagent_") || name == "send_message" || name == "list_agents" -> DshIcons.Share
    name == "workspace_list" || name == "workspace_manage" -> DshIcons.Folder
    name == "scheduled_task_view" || name == "scheduled_task_manage" -> DshIcons.History
    name == "notify_user" -> DshIcons.Speaker
    name == "mem" -> DshIcons.Bookmark
    name == "skill" || name == "skill_save" -> DshIcons.Package
    name == "context_status" || name == "context_recall" ||
        name == "context_compact" || name == "context_clear" -> DshIcons.Sliders
    name == "todo_write" || name == "write_plan" || name == "goal" -> PlanIcon
    else -> DshIcons.Sparkle
}

/**
 * 工具卡标题：提问条目用固定短标题「提问」，与 DSH 的提问行一致；
 * 其余工具仍取模型写的说明或按工具名与参数推断的句子。
 */
internal fun toolCardHeadline(toolName: String, arguments: String): String =
    if (toolName == ASK_TOOL_NAME) "提问" else toolHeadline(toolName, arguments)
