package com.zmf.agent.capability.tools.session.session_manage

import com.zmf.agent.capability.jobs.JobRegistry
import com.zmf.agent.capability.runtime.ChatBridge
import com.zmf.agent.capability.runtime.ScheduleBridge
import com.zmf.agent.capability.storage.StorageReclaimer
import com.zmf.agent.capability.tools.Tool
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.capability.tools.atLeast
import com.zmf.agent.capability.tools.displayName
import com.zmf.agent.capability.tools.session.support.SessionRecords
import com.zmf.agent.capability.tools.session.support.workspaceOf
import com.zmf.agent.core.model.PermissionLevel
import com.zmf.agent.core.model.SessionPreference
import com.zmf.agent.core.model.permissionLevelOfWire
import com.zmf.agent.core.model.wireName
import com.zmf.agent.core.store.SessionStore
import com.zmf.agent.core.store.WorkSpaceStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 会话管理：新建、改名、移动、归档、恢复、删除与修改权限设置。
 *
 * 一个动作对应一条既有行为，按 `action` 分流；`session_list` 与 `session_search` 仍是只读查询入口。
 * 归档会停用并解绑以该会话为目标的定时任务，恢复不自动重绑；删除仅限已归档会话。
 */
class SessionManageTool : Tool {

    override val name = "session_manage"

    override val description =
        "创建、改名、移动、归档、恢复、删除会话，或修改会话的权限档与思考强度。" +
            "只改会话记录与映射，不复制消息与设置；删除仅限已归档会话。" +
            "删除前应先说明后果；归档会停用并解绑以该会话为目标的定时任务；删除与移动会回收不再被引用的内置目录；只读档可用。"

    override val parametersJson = """
        {
          "type": "object",
          "properties": {
            "action": {
              "type": "string",
              "enum": ["create", "rename", "move", "archive", "restore", "delete", "update_settings"],
              "description": "动作，必填：create 新建并转为正式会话；rename 改标题；move 换工作区；archive 归档；restore 恢复；delete 永久删除；update_settings 修改权限档或思考强度"
            },
            "id": {"type": "string", "description": "目标会话 id，取自 session_list；rename、move、archive、restore、delete、update_settings 必填"},
            "title": {"type": "string", "description": "会话标题；rename 必填，create 可省略，去除首尾空白后不能为空"},
            "workspace_id": {"type": "string", "description": "工作区 id，取自 workspace_list；create 省略时用默认工作区，move 必填"},
            "permission": {
              "type": "string",
              "enum": ["read-only", "workspace-write", "danger-full-access"],
              "description": "权限档；create 省略时取 workspace-write 且不得高于当前档；update_settings 省略时不修改"
            },
            "reasoning_effort": {
              "type": "string",
              "enum": ["off", "low", "high", "max"],
              "description": "思考强度；create 省略时取全局默认 high；update_settings 省略时不修改"
            }
          },
          "required": ["action"]
        }
    """.trimIndent()

    override val minPermission = PermissionLevel.READ_ONLY

    override val mutates = true

    /** 控制类工具：不写文件、不执行命令，只读档与计划模式下照常可用。 */
    override val sandboxSensitive = false

    override suspend fun invoke(args: JSONObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.IO) {
            when (val action = args.optString("action", "").trim().lowercase()) {
                "create" -> create(args, ctx)
                "rename" -> rename(args, ctx)
                "move" -> move(args, ctx)
                "archive" -> archive(args, ctx)
                "restore" -> restore(args, ctx)
                "delete" -> delete(args, ctx)
                "update_settings" -> updateSettings(args, ctx)
                else -> ToolResult.Error(
                    "[E_INVALID_ARGUMENT] action 只接受 create、rename、move、archive、restore、delete 或 update_settings，收到「" +
                        action + "」；按清单补齐后重试。"
                )
            }
        }

    private fun create(args: JSONObject, ctx: ToolContext): ToolResult {
        val defaultSpace = WorkSpaceStore.defaultSpace()
        val workspaceId = text(args, "workspace_id").ifEmpty { defaultSpace.id }
        val space = workspaceOf(ctx.context, workspaceId)
            ?: return ToolResult.Error(
                "[E_WORKSPACE_NOT_FOUND] 没有这个工作区：" + workspaceId + "；请先用 workspace_list 核对。"
            )

        val rawPermission = text(args, "permission")
        val permission = rawPermission.takeIf { it.isNotEmpty() }?.let { raw ->
            permissionLevelOfWire(raw) ?: return ToolResult.Error(
                "[E_INVALID] permission 取值不对：" + raw + "；只能取 read-only、workspace-write、danger-full-access。"
            )
        } ?: PermissionLevel.WORKSPACE
        if (!ctx.permission.atLeast(permission)) {
            return ToolResult.Error(
                "[E_INVALID] 不能把新会话的权限设得比当前更高（当前「" + ctx.permission.displayName() + "」）；" +
                    "需要更高权限请让用户在会话设置里调整。"
            )
        }
        val rawEffort = text(args, "reasoning_effort")
        val effort = rawEffort.takeIf { it.isNotEmpty() }?.let { raw ->
            SessionPreference.effortOrNull(raw) ?: return ToolResult.Error(
                "[E_INVALID] reasoning_effort 取值不对：" + raw + "；只能取 off、low、high、max。"
            )
        } ?: SessionPreference.EFFORT_DEFAULT

        val all = SessionStore.load(ctx.context)
        val blank = all.firstOrNull { it.blank && !it.archived && it.workspaceId == space.id }
        if (blank != null) {
            val promoted = blank.copy(
                blank = false,
                listed = true,
                storageId = space.storageId,
                permissionPreset = permission.wireName(),
                reasoningEffort = effort,
                updatedAt = System.currentTimeMillis()
            )
            SessionStore.save(ctx.context, all.map { if (it.id == blank.id) promoted else it })
            ChatBridge.notifySessionsChanged()
            return ToolResult.Ok("已复用该工作区的空白会话（id=" + promoted.id + "）")
        }

        val created = SessionStore.newSession(
            storageId = space.storageId,
            listed = true,
            permissionPreset = permission.wireName(),
            reasoningEffort = effort
        ).copy(
            workspaceId = space.id,
            title = text(args, "title")
        )
        SessionStore.save(ctx.context, listOf(created) + all)
        ChatBridge.notifySessionsChanged()
        return ToolResult.Ok("已新建会话（id=" + created.id + "），归属工作区「" + space.name + "」")
    }

    private fun rename(args: JSONObject, ctx: ToolContext): ToolResult {
        val id = requireId(args) ?: return ToolResult.Error("[E_INVALID] id 不能为空，请先用 session_list 取得会话 id。")
        val title = text(args, "title")
        if (title.isEmpty()) {
            return ToolResult.Error("[E_INVALID] title 不能为空，请填写会话标题后重试。")
        }
        val all = SessionStore.load(ctx.context)
        if (all.none { it.id == id }) {
            return ToolResult.Error("[E_SESSION_NOT_FOUND] 没有这个会话：" + id + "；请先用 session_list 核对。")
        }
        SessionStore.save(ctx.context, all.map { if (it.id == id) it.copy(title = title) else it })
        ChatBridge.notifySessionsChanged()
        return ToolResult.Ok("已改名为「" + title + "」")
    }

    private fun move(args: JSONObject, ctx: ToolContext): ToolResult {
        val id = requireId(args) ?: return ToolResult.Error("[E_INVALID] id 不能为空，请先用 session_list 取得会话 id。")
        val workspaceId = text(args, "workspace_id")
        if (workspaceId.isEmpty()) {
            return ToolResult.Error("[E_INVALID] move 需要 workspace_id，请先用 workspace_list 核对目标工作区。")
        }
        val space = workspaceOf(ctx.context, workspaceId)
            ?: return ToolResult.Error(
                "[E_WORKSPACE_NOT_FOUND] 没有这个工作区：" + workspaceId + "；请先用 workspace_list 核对。"
            )
        val spaces = WorkSpaceStore.load(ctx.context)
        val all = SessionStore.load(ctx.context)
        val target = all.firstOrNull { it.id == id }
            ?: return ToolResult.Error("[E_SESSION_NOT_FOUND] 没有这个会话：" + id + "；请先用 session_list 核对。")
        if (target.workspaceId == workspaceId && target.storageId == space.storageId) {
            return ToolResult.Ok("会话已在该工作区")
        }
        val oldStorage = target.storageId
        val moved = all.map {
            if (it.id == id) {
                it.copy(workspaceId = workspaceId, storageId = space.storageId, updatedAt = System.currentTimeMillis())
            } else {
                it
            }
        }
        SessionStore.save(ctx.context, moved)
        val outcome = StorageReclaimer.reclaim(ctx.context, oldStorage, space.name, spaces, moved)
        ChatBridge.notifySessionsChanged()
        val suffix = if (outcome.result == StorageReclaimer.Result.TRASHED) {
            "；原内置目录已无剩余引用，已移入回收站"
        } else {
            ""
        }
        return ToolResult.Ok("已移动到「" + space.name + "」" + suffix)
    }

    private fun archive(args: JSONObject, ctx: ToolContext): ToolResult {
        val id = requireId(args) ?: return ToolResult.Error("[E_INVALID] id 不能为空，请先用 session_list 取得会话 id。")
        val all = SessionStore.load(ctx.context)
        val target = all.firstOrNull { it.id == id }
            ?: return ToolResult.Error("[E_SESSION_NOT_FOUND] 没有这个会话：" + id + "；请先用 session_list 核对。")
        if (target.archived) return ToolResult.Ok("该会话已处于归档状态，无需重复归档。")
        JobRegistry.killSession(ctx.context, id, "会话已归档")
        val detached = ScheduleBridge.detachSession(id)
        SessionStore.save(
            ctx.context,
            all.map {
                if (it.id == id) it.copy(archived = true, updatedAt = System.currentTimeMillis()) else it
            }
        )
        ChatBridge.notifySessionsChanged()
        val suffix = if (detached > 0) "；" + detached + " 个定时任务已停用并解绑" else ""
        return ToolResult.Ok("已归档会话「" + target.title.ifBlank { "新会话" } + "」" + suffix)
    }

    private fun restore(args: JSONObject, ctx: ToolContext): ToolResult {
        val id = requireId(args) ?: return ToolResult.Error("[E_INVALID] id 不能为空，请先用 session_list 取得会话 id。")
        val spaces = WorkSpaceStore.load(ctx.context).map { it.id }.toSet()
        val all = SessionStore.load(ctx.context)
        val target = all.firstOrNull { it.id == id }
            ?: return ToolResult.Error("[E_SESSION_NOT_FOUND] 没有这个会话：" + id + "；请先用 session_list 核对。")
        if (!target.archived) return ToolResult.Ok("该会话未处于归档状态，无需恢复。")
        val exists = target.workspaceId != null && target.workspaceId in spaces
        val workspaceId = if (exists) target.workspaceId else null
        SessionStore.save(
            ctx.context,
            all.map {
                if (it.id == id) {
                    it.copy(archived = false, workspaceId = workspaceId, updatedAt = System.currentTimeMillis())
                } else {
                    it
                }
            }
        )
        ChatBridge.notifySessionsChanged()
        val suffix = if (!exists && target.workspaceId != null) "；原工作区已删除，已归入「未分类」" else ""
        return ToolResult.Ok("已恢复会话" + suffix)
    }

    private fun delete(args: JSONObject, ctx: ToolContext): ToolResult {
        val id = requireId(args) ?: return ToolResult.Error("[E_INVALID] id 不能为空，请先用 session_list 取得会话 id。")
        val spaces = WorkSpaceStore.load(ctx.context)
        val all = SessionStore.load(ctx.context)
        val target = all.firstOrNull { it.id == id }
            ?: return ToolResult.Error("[E_SESSION_NOT_FOUND] 没有这个会话：" + id + "；请先用 session_list 核对。")
        if (!target.archived) {
            return ToolResult.Error(
                "[E_INVALID] 只能删除已归档会话：" + id + "；请先调用 session_manage 的 archive 动作后重试。"
            )
        }
        val remaining = all.filterNot { it.id == id }
        JobRegistry.killSession(ctx.context, id, "会话已删除")
        SessionRecords.purge(ctx.context, id)
        val outcome = StorageReclaimer.reclaim(ctx.context, target.storageId, null, spaces, remaining)
        ChatBridge.notifySessionsChanged()
        val suffix = when (outcome.result) {
            StorageReclaimer.Result.TRASHED -> "；关联的内置目录已移入回收站，保留 30 天"
            StorageReclaimer.Result.DELETED_EMPTY -> "；关联的内置目录为空，已直接移除"
            else -> ""
        }
        return ToolResult.Ok("已永久删除会话「" + target.title.ifBlank { "新会话" } + "」" + suffix)
    }

    private fun updateSettings(args: JSONObject, ctx: ToolContext): ToolResult {
        val id = requireId(args) ?: return ToolResult.Error("[E_INVALID] id 不能为空，请先用 session_list 取得会话 id。")
        val rawPermission = text(args, "permission")
        val rawEffort = text(args, "reasoning_effort")
        if (rawPermission.isEmpty() && rawEffort.isEmpty()) {
            return ToolResult.Error(
                "[E_INVALID] permission 与 reasoning_effort 至少要给一个，请补充其中一个后重试。"
            )
        }
        val permission = rawPermission.takeIf { it.isNotEmpty() }?.let {
            permissionLevelOfWire(it) ?: return ToolResult.Error(
                "[E_INVALID] permission 取值不对：" + it + "；只能取 read-only、workspace-write、danger-full-access。"
            )
        }
        if (permission != null && !ctx.permission.atLeast(permission)) {
            return ToolResult.Error(
                "[E_INVALID] 不能把会话权限提到当前档位之上（当前「" + ctx.permission.displayName() + "」）；" +
                    "需要更高权限请让用户在会话设置里调整。"
            )
        }
        val effort = rawEffort.takeIf { it.isNotEmpty() }?.let {
            SessionPreference.effortOrNull(it) ?: return ToolResult.Error(
                "[E_INVALID] reasoning_effort 取值不对：" + it + "；只能取 off、low、high、max。"
            )
        }
        val all = SessionStore.load(ctx.context)
        if (all.none { it.id == id }) {
            return ToolResult.Error("[E_SESSION_NOT_FOUND] 没有这个会话：" + id + "；请先用 session_list 核对。")
        }
        SessionStore.save(
            ctx.context,
            all.map {
                if (it.id != id) it
                else it.copy(
                    permissionPreset = permission?.wireName() ?: it.permissionPreset,
                    reasoningEffort = effort ?: it.reasoningEffort
                )
            }
        )
        ChatBridge.notifySessionsChanged()
        val parts = ArrayList<String>(2)
        permission?.let { parts += "权限=" + it.wireName() }
        effort?.let { parts += "思考=" + it }
        return ToolResult.Ok("会话设置已更新：" + parts.joinToString("，") + "；后续调用按新值生效。")
    }

    private fun requireId(args: JSONObject): String? = text(args, "id").takeIf { it.isNotEmpty() }

    private fun text(args: JSONObject, key: String): String {
        if (!args.has(key) || args.isNull(key)) return ""
        val value = args.optString(key, "").trim()
        return if (value == "null") "" else value
    }
}
