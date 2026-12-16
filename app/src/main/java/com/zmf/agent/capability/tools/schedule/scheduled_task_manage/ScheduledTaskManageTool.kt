package com.zmf.agent.capability.tools.schedule.scheduled_task_manage

import com.zmf.agent.capability.runtime.ScheduleBridge
import com.zmf.agent.capability.runtime.SchedulePatch
import com.zmf.agent.capability.runtime.ScheduleSpec
import com.zmf.agent.capability.runtime.ScheduleUpdate
import com.zmf.agent.capability.tools.Tool
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.capability.tools.schedule.support.MAX_EVERY_MINUTES
import com.zmf.agent.capability.tools.schedule.support.parseMinuteOfDay
import com.zmf.agent.capability.tools.schedule.support.ruleText
import com.zmf.agent.capability.tools.schedule.support.scheduleText
import com.zmf.agent.capability.tools.schedule.support.targetText
import com.zmf.agent.capability.tools.schedule.support.timeText
import com.zmf.agent.core.model.PermissionLevel
import com.zmf.agent.core.store.SessionStore
import com.zmf.agent.core.store.WorkSpaceStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * 定时任务管理：新建、修改或删除一条任务。
 *
 * `scheduled_task_view` 仍负责只读查看；本工具按 `action` 分流，删除与修改只接受 view 返回的 id。
 * 提示词原文、触发方式与投递目标须由用户逐项选定，任一项未定应先询问用户。
 */
class ScheduledTaskManageTool : Tool {

    override val name = "scheduled_task_manage"

    override val description =
        "在定时任务列表中新建、修改或删除一条任务，并维护对应闹钟。" +
            "修改与删除只接受 scheduled_task_view 返回的 id，不按标题匹配。" +
            "提示词原文、触发方式与投递目标须由用户逐项选定；修改带 expected_revision 时校验版本；间隔上限 10080 分钟；只读档可用。"

    override val parametersJson = """
        {
          "type": "object",
          "properties": {
            "action": {
              "type": "string",
              "enum": ["create", "edit", "delete"],
              "description": "动作，必填：create 新建并设置闹钟；edit 只修改给出的字段；delete 删除任务并取消闹钟"
            },
            "id": {"type": "string", "description": "任务 id，取自 scheduled_task_view；edit、delete 必填"},
            "expected_revision": {"type": "integer", "description": "edit 可选：期望版本号，取自 scheduled_task_view；不一致时拒绝写入"},
            "title": {"type": "string", "description": "任务名称；create 必填，edit 省略时不修改"},
            "prompt": {"type": "string", "description": "到点后发给助手的完整提示词原文；create 必填，edit 省略时不修改"},
            "kind": {
              "type": "string",
              "enum": ["once", "daily", "every"],
              "description": "触发方式，取 once、daily、every；create 必填，edit 省略时不修改"
            },
            "time": {"type": "string", "description": "触发时刻，格式 HH:mm；once 与 daily 使用"},
            "date": {"type": "string", "description": "触发日期，格式 yyyy-MM-dd；仅 once 使用"},
            "in_minutes": {"type": "integer", "description": "仅 once：从现在起多少分钟后触发，正整数，与 time 二选一"},
            "every_minutes": {"type": "integer", "description": "仅 every：间隔分钟数，范围 1–10080"},
            "target": {
              "type": "string",
              "enum": ["session", "workspace_new", "default_new"],
              "description": "投递目标，取 session（指定会话）、workspace_new（指定工作区的新会话）、default_new（默认工作区的新会话）；create 必填"
            },
            "session_id": {"type": "string", "description": "target=session 时必填，目标会话 id，取自 session_list"},
            "workspace_id": {"type": "string", "description": "target=workspace_new 时必填，目标工作区 id，取自 workspace_list"},
            "enabled": {"type": "boolean", "description": "edit 可选：为 true 时启用任务，为 false 时停用"}
          },
          "required": ["action"]
        }
    """.trimIndent()

    override val minPermission = PermissionLevel.READ_ONLY

    override val mutates = true

    override val sandboxSensitive = false

    override suspend fun invoke(args: JSONObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.IO) {
            when (val action = text(args, "action")) {
                "create" -> create(args, ctx)
                "edit" -> edit(args, ctx)
                "delete" -> delete(args, ctx)
                else -> ToolResult.Error(
                    "[E_INVALID_ARGUMENT] action 只接受 create、edit 或 delete，收到「" +
                        action + "」；按清单补齐后重试。"
                )
            }
        }

    private fun create(args: JSONObject, ctx: ToolContext): ToolResult {
        val title = text(args, "title")
        val prompt = text(args, "prompt")
        val kind = text(args, "kind").lowercase(Locale.US)
        if (title.isEmpty()) {
            return ToolResult.Error("[E_INVALID] title 不能为空，请填写任务名称后重试。")
        }
        if (prompt.isEmpty()) {
            return ToolResult.Error("[E_INVALID] prompt 不能为空，请填写到点提示词后重试。")
        }
        if (kind !in KIND_VALUES) {
            return ToolResult.Error("[E_INVALID] kind 只能取 once、daily 或 every，请重新选择触发方式。")
        }

        val timeOfDay = text(args, "time")
        val date = text(args, "date")
        val inMinutes = args.optInt("in_minutes", 0)
        val everyMinutes = args.optInt("every_minutes", 0)
        val onceAt = when {
            kind != "once" -> 0L
            inMinutes > 0 -> System.currentTimeMillis() + inMinutes * 60_000L
            timeOfDay.isNotEmpty() -> onceMillis(timeOfDay, date) ?: return ToolResult.Error(
                "[E_BAD_RULE] time 或 date 格式不正确：time 用 HH:mm，date 用 yyyy-MM-dd，且触发时刻必须在未来；请修正后重试。"
            )
            else -> return ToolResult.Error(
                "[E_BAD_RULE] once 任务需要提供 time 或 in_minutes，请补充其中一个。"
            )
        }
        if (kind == "once" && onceAt <= System.currentTimeMillis() + 30_000L) {
            return ToolResult.Error(
                "[E_PAST_TIME] 一次性任务的触发时刻至少要在 30 秒后，请调整触发时刻。"
            )
        }
        if (kind == "daily" && parseMinuteOfDay(timeOfDay) == null) {
            return ToolResult.Error("[E_BAD_RULE] daily 任务需要提供 HH:mm 格式的 time，请补充。")
        }
        if (kind == "every" && (everyMinutes < 1 || everyMinutes > MAX_EVERY_MINUTES)) {
            return ToolResult.Error("[E_BAD_RULE] every_minutes 需在 1–10080 之间，请调整间隔。")
        }

        val target = text(args, "target")
        val sessionArg = text(args, "session_id")
        val workspaceArg = text(args, "workspace_id")
        val spaces = WorkSpaceStore.load(ctx.context)
        val targetSessionId: String?
        val workspaceId: String?
        when (target) {
            "session" -> {
                if (sessionArg.isEmpty()) {
                    return ToolResult.Error(
                        "[E_TARGET_MISSING] target=session 需要 session_id，请先向用户确认发到哪条会话。"
                    )
                }
                val found = SessionStore.load(ctx.context).firstOrNull { it.id == sessionArg }
                    ?: return ToolResult.Error(
                        "[E_NOT_FOUND] session_id 不存在：" + sessionArg + "；请先用 session_list 核对。"
                    )
                targetSessionId = found.id
                workspaceId = found.workspaceId
            }
            "workspace_new" -> {
                if (workspaceArg.isEmpty()) {
                    return ToolResult.Error(
                        "[E_TARGET_MISSING] target=workspace_new 需要 workspace_id，请先向用户确认发到哪个工作区。"
                    )
                }
                if (spaces.none { it.id == workspaceArg }) {
                    return ToolResult.Error(
                        "[E_NOT_FOUND] workspace_id 不存在：" + workspaceArg + "；请先用 workspace_list 核对。"
                    )
                }
                targetSessionId = null
                workspaceId = workspaceArg
            }
            "default_new" -> {
                targetSessionId = null
                workspaceId = spaces.firstOrNull { it.isDefault }?.id
            }
            else -> return ToolResult.Error(
                "[E_BAD_RULE] target 必须取 session、workspace_new 或 default_new，请由用户选定投递目标。"
            )
        }

        val info = ScheduleBridge.create(
            ScheduleSpec(
                title = title,
                prompt = prompt,
                kind = kind,
                everyMinutes = everyMinutes,
                timeOfDay = if (kind == "every" || kind == "once" && inMinutes > 0) "" else timeOfDay,
                atMillis = onceAt,
                targetSessionId = targetSessionId,
                workspaceId = workspaceId
            )
        ) ?: return ToolResult.Error(
            "[E_SERVICE_UNAVAILABLE] 定时任务服务尚未初始化，无法创建任务；此项不能通过调整参数解决，请重启应用后再试。"
        )

        val targetText = when {
            info.targetSessionId != null -> "已有会话 " + info.targetSessionId
            target == "workspace_new" -> "工作区「" + workspaceArg + "」的新会话"
            else -> "默认工作区的新会话"
        }
        return ToolResult.Ok(
            "已创建定时任务「" + info.title + "」：" + scheduleText(info) +
                "；下次触发 " + timeText(info.nextAt) +
                "；结果写入" + targetText + "（id=" + info.id + "）。" +
                "可在「设置 → 通用 → 定时任务」中查看或关闭。"
        )
    }

    private fun edit(args: JSONObject, ctx: ToolContext): ToolResult {
        val id = text(args, "id")
        if (id.isEmpty()) {
            return ToolResult.Error("[E_NOT_FOUND] id 不能为空，请先用 scheduled_task_view 取得任务 id。")
        }

        val kind = stringArg(args, "kind")?.takeIf { it.isNotEmpty() }?.lowercase(Locale.US)
        if (kind != null && kind !in KIND_VALUES) {
            return ToolResult.Error("[E_BAD_RULE] kind 只能取 once、daily 或 every，请修正后重试。")
        }
        val time = stringArg(args, "time")?.takeIf { it.isNotEmpty() }
        if (time != null && !validTime(time)) {
            return ToolResult.Error("[E_BAD_RULE] time 格式不正确：应使用 24 小时制 HH:mm，请修正后重试。")
        }
        val date = stringArg(args, "date")?.takeIf { it.isNotEmpty() }
        if (date != null && !validDate(date)) {
            return ToolResult.Error("[E_BAD_RULE] date 格式不正确：应使用 yyyy-MM-dd，请修正后重试。")
        }
        val inMinutes = intArg(args, "in_minutes")
        if (inMinutes != null && inMinutes < 1) {
            return ToolResult.Error("[E_BAD_RULE] in_minutes 必须是大于 0 的整数，请修正后重试。")
        }
        val everyMinutes = intArg(args, "every_minutes")
        if (everyMinutes != null && (everyMinutes < 1 || everyMinutes > MAX_EVERY_MINUTES)) {
            return ToolResult.Error("[E_BAD_RULE] every_minutes 需在 1–10080 之间，请调整间隔后重试。")
        }
        val target = stringArg(args, "target")?.takeIf { it.isNotEmpty() }?.lowercase(Locale.US)
        if (target != null && target !in TARGET_VALUES) {
            return ToolResult.Error(
                "[E_BAD_RULE] target 只能取 session、workspace_new 或 default_new，请修正后重试。"
            )
        }

        val patch = SchedulePatch(
            title = stringArg(args, "title"),
            prompt = stringArg(args, "prompt"),
            kind = kind,
            time = time,
            date = date,
            inMinutes = inMinutes,
            everyMinutes = everyMinutes,
            target = target,
            sessionId = stringArg(args, "session_id")?.takeIf { it.isNotEmpty() },
            workspaceId = stringArg(args, "workspace_id")?.takeIf { it.isNotEmpty() },
            enabled = boolArg(args, "enabled")
        )
        if (patch.isEmpty()) {
            return ToolResult.Error("[E_BAD_RULE] 至少需要提供一个要修改的字段，请补充字段后重试。")
        }

        val expectedRevision = if (args.has("expected_revision") && !args.isNull("expected_revision")) {
            args.optLong("expected_revision", -1L)
        } else {
            null
        }
        val spaces = WorkSpaceStore.load(ctx.context)
        return when (val result = ScheduleBridge.update(id, patch, expectedRevision)) {
            is ScheduleUpdate.Ok -> {
                val info = result.info
                ToolResult.Ok(
                    "已更新定时任务「" + info.title + "」（id=" + info.id +
                        "，revision=" + info.revision + "）：" + ruleText(info) +
                        "；下次触发 " + timeText(info.nextAt) +
                        "；目标 " + targetText(info, spaces)
                )
            }
            ScheduleUpdate.NotFound -> ToolResult.Ok(
                JSONObject().put("id", id).put("code", "schedule_not_found").toString()
            )
            is ScheduleUpdate.Conflict -> ToolResult.Ok(
                JSONObject()
                    .put("id", id)
                    .put("code", "schedule_conflict")
                    .put("current_revision", result.current.revision)
                    .put("message", "任务已被其他入口修改，请重新读取后再修改")
                    .toString()
            )
            is ScheduleUpdate.BadRule -> ToolResult.Error(
                "[E_BAD_RULE] " + result.reason + "；请按参数说明修正后重试。"
            )
            is ScheduleUpdate.TargetMissing -> ToolResult.Error(
                "[E_TARGET_MISSING] " + result.reason + "；请先用 session_list 或 workspace_list 核对目标。"
            )
            ScheduleUpdate.PastTime -> ToolResult.Error(
                "[E_PAST_TIME] 一次性任务的触发时刻必须晚于当前时间，请调整触发时刻。"
            )
        }
    }

    private fun delete(args: JSONObject, ctx: ToolContext): ToolResult {
        val id = text(args, "id")
        if (id.isEmpty()) {
            return ToolResult.Error("[E_NOT_FOUND] id 不能为空，请先用 scheduled_task_view 取得任务 id。")
        }
        val title = ScheduleBridge.list().firstOrNull { it.id == id }?.title
        if (!ScheduleBridge.delete(id)) {
            return ToolResult.Ok(
                JSONObject().put("id", id).put("code", "schedule_not_found").toString()
            )
        }
        return ToolResult.Ok("已删除定时任务" + (title?.let { "「" + it + "」" } ?: "") + "（id=" + id + "）")
    }

    /** 把 HH:mm（可带日期）换算为绝对毫秒；格式错误或时刻已过时返回 null。 */
    private fun onceMillis(time: String, date: String): Long? {
        val minute = parseMinuteOfDay(time) ?: return null
        val hour = minute.first
        val minuteOfHour = minute.second
        val now = System.currentTimeMillis()
        if (date.isNotEmpty()) {
            val parsed = runCatching {
                SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { isLenient = false }
                    .parse(date + " " + String.format(Locale.US, "%02d:%02d", hour, minuteOfHour))
            }.getOrNull() ?: return null
            return parsed.time.takeIf { it > now + 30_000L }
        }
        val cal = Calendar.getInstance()
        cal.timeInMillis = now
        cal.set(Calendar.HOUR_OF_DAY, hour)
        cal.set(Calendar.MINUTE, minuteOfHour)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        if (cal.timeInMillis <= now) cal.add(Calendar.DAY_OF_YEAR, 1)
        return cal.timeInMillis
    }

    private fun text(args: JSONObject, key: String): String {
        if (!args.has(key) || args.isNull(key)) return ""
        val value = args.optString(key, "").trim()
        return if (value == "null") "" else value
    }

    /** 读取可空字符串参数：键不存在或值为 JSON null 时返回 null。 */
    private fun stringArg(args: JSONObject, key: String): String? {
        if (!args.has(key) || args.isNull(key)) return null
        return args.optString(key, "").trim()
    }

    /** 读取可空整数参数：键不存在或值为 JSON null 时返回 null。 */
    private fun intArg(args: JSONObject, key: String): Int? {
        if (!args.has(key) || args.isNull(key)) return null
        return args.optInt(key, 0)
    }

    /** 读取可空布尔参数：键不存在或值为 JSON null 时返回 null。 */
    private fun boolArg(args: JSONObject, key: String): Boolean? {
        if (!args.has(key) || args.isNull(key)) return null
        return args.optBoolean(key, false)
    }

    /** "HH:mm" 是否合法。 */
    private fun validTime(raw: String): Boolean {
        val parts = raw.trim().split(":")
        if (parts.size != 2) return false
        val hour = parts[0].trim().toIntOrNull() ?: return false
        val minute = parts[1].trim().toIntOrNull() ?: return false
        return hour in 0..23 && minute in 0..59
    }

    /** "yyyy-MM-dd" 是否合法。 */
    private fun validDate(raw: String): Boolean =
        runCatching { java.time.LocalDate.parse(raw.trim()) }.isSuccess

    /** 补丁是否为空：全部字段为 null 表示没有要修改的内容。 */
    private fun SchedulePatch.isEmpty(): Boolean =
        title == null && prompt == null && kind == null && time == null && date == null &&
            inMinutes == null && everyMinutes == null && target == null && sessionId == null &&
            workspaceId == null && enabled == null

    private companion object {
        val KIND_VALUES = setOf("once", "daily", "every")
        val TARGET_VALUES = setOf("session", "workspace_new", "default_new")
    }
}
