package com.zmf.agent.capability.tools.workspace.workspace_manage

import com.zmf.agent.capability.storage.StorageReclaimer
import com.zmf.agent.capability.tools.Tool
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.capability.tools.session.support.SessionRecords
import com.zmf.agent.core.model.PermissionLevel
import com.zmf.agent.core.store.SessionStore
import com.zmf.agent.core.store.StorageStore
import com.zmf.agent.core.store.WorkSpaceStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * 工作区管理：新建、改名、换根与删除映射。
 *
 * 只改应用内的工作区映射，不创建目录、不移动或删除用户文件；默认工作区不可删除、不可改路径。
 * 删除与换根前须在对话中说明目标与后果；需要工作区档或更高，只读档与计划模式下被拒绝。
 */
class WorkspaceManageTool : Tool {

    override val name = "workspace_manage"

    override val description =
        "新建、改名、换根或删除工作区。" +
            "只改工作区映射，不创建目录、不移动或删除用户文件；默认工作区不可删除，也不可改路径。" +
            "删除与换根前应说明目标与后果；需要工作区档或更高，只读档与计划模式拒绝。"

    override val parametersJson = """
        {
          "type": "object",
          "properties": {
            "action": {
              "type": "string",
              "enum": ["create", "rename", "set_root", "delete"],
              "description": "动作，必填：create 新建工作区；rename 改显示名；set_root 改映射目录；delete 删除映射"
            },
            "id": {"type": "string", "description": "工作区 id，取自 workspace_list；rename、set_root、delete 必填"},
            "name": {"type": "string", "description": "工作区名称；create、rename 必填，去除首尾空白后不能为空"},
            "path": {"type": "string", "description": "目录绝对路径；create 省略时使用内置目录，set_root 时与 tree_uri 至少给一个"},
            "tree_uri": {"type": "string", "description": "SAF 目录授权串；set_root 需要 SAF 目录时填写，非空时优先于 path"}
          },
          "required": ["action"]
        }
    """.trimIndent()

    override val minPermission = PermissionLevel.READ_ONLY

    override val mutates = true

    override suspend fun invoke(args: JSONObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.IO) {
            when (val action = args.optString("action", "").trim().lowercase()) {
                "create" -> create(args, ctx)
                "rename" -> rename(args, ctx)
                "set_root" -> setRoot(args, ctx)
                "delete" -> delete(args, ctx)
                else -> ToolResult.Error(
                    "[E_INVALID_ARGUMENT] action 只接受 create、rename、set_root 或 delete，收到「" +
                        action + "」；按清单补齐后重试。"
                )
            }
        }

    private fun create(args: JSONObject, ctx: ToolContext): ToolResult {
        val name = text(args, "name")
        if (name.isEmpty()) {
            return ToolResult.Error("[E_INVALID] name 不能为空，请填写工作区名称后重试。")
        }
        val path = text(args, "path").takeIf { it.isNotEmpty() }
        if (path != null) {
            val dir = File(path)
            if (!dir.isDirectory) {
                return ToolResult.Error(
                    "[E_NOT_FOUND] 目录不存在或不是目录：" + path + "；本工具不创建目录，请先建好目录。"
                )
            }
            if (!dir.canWrite()) {
                return ToolResult.Error("[E_WRITE] 目录不可写：" + path + "；请更换目录或调整系统授权。")
            }
            val storage = StorageStore.findByPath(ctx.context, dir)
            if (storage != null) {
                val owner = WorkSpaceStore.load(ctx.context).firstOrNull { it.storageId == storage.id }
                if (owner != null) {
                    return ToolResult.Error(
                        "[E_INVALID] 该目录已由工作区「" + owner.name + "」使用，请更换目录或改用现有工作区。"
                    )
                }
            }
        }
        val existing = WorkSpaceStore.load(ctx.context).map { it.name }.toSet()
        if (name in existing) {
            return ToolResult.Error("[E_INVALID] 已有同名工作区：「" + name + "」，请更换名称后重试。")
        }

        val storage = if (path == null) {
            StorageStore.createPrivate(ctx.context, name)
        } else {
            StorageStore.createExternal(ctx.context, path, null)
                ?: return ToolResult.Error(
                    "[E_NOT_FOUND] 目录不可用：" + path + "；请确认目录已存在且可读写。"
                )
        }
        val space = WorkSpaceStore.newRecord(name, storage.id)
        val storages = StorageStore.loadStorages(ctx.context)
        val next = if (storages.any { it.id == storage.id }) storages else storages + storage
        StorageStore.saveRegistry(
            ctx.context,
            StorageStore.Registry(WorkSpaceStore.load(ctx.context) + space, next)
        )
        return ToolResult.Ok("已新建工作区「" + space.name + "」（id=" + space.id + "）")
    }

    private fun rename(args: JSONObject, ctx: ToolContext): ToolResult {
        val id = text(args, "id")
        val name = text(args, "name")
        if (id.isEmpty()) return ToolResult.Error("[E_INVALID] id 不能为空，请先用 workspace_list 取得工作区 id。")
        if (name.isEmpty()) {
            return ToolResult.Error("[E_INVALID] name 不能为空，请填写工作区名称后重试。")
        }
        val spaces = WorkSpaceStore.load(ctx.context)
        val target = spaces.firstOrNull { it.id == id }
            ?: return ToolResult.Error(
                "[E_WORKSPACE_NOT_FOUND] 没有这个工作区：" + id + "；请先用 workspace_list 核对。"
            )
        if (target.isDefault) {
            return ToolResult.Error("[E_INVALID] 默认工作区的名称固定，不可修改，请改选其他工作区。")
        }
        val renamed = WorkSpaceStore.rename(ctx.context, id, name)
            ?: return ToolResult.Error("[E_WRITE] 改名失败：" + id + "；请重新读取工作区列表后重试。")
        return ToolResult.Ok("已改名为「" + renamed.name + "」")
    }

    private fun setRoot(args: JSONObject, ctx: ToolContext): ToolResult {
        val id = text(args, "id")
        if (id.isEmpty()) return ToolResult.Error("[E_INVALID] id 不能为空，请先用 workspace_list 取得工作区 id。")
        val path = text(args, "path").takeIf { it.isNotEmpty() }
        val tree = text(args, "tree_uri").takeIf { it.isNotEmpty() }
        if (path == null && tree == null) {
            return ToolResult.Error("[E_INVALID] path 与 tree_uri 至少要给一个，请补充其中一个。")
        }
        val spaces = WorkSpaceStore.load(ctx.context)
        val space = spaces.firstOrNull { it.id == id }
            ?: return ToolResult.Error(
                "[E_WORKSPACE_NOT_FOUND] 没有这个工作区：" + id + "；请先用 workspace_list 核对。"
            )
        if (space.isDefault) {
            return ToolResult.Error("[E_INVALID] 默认工作区不可更改储存路径，请改选其他工作区。")
        }
        val old = space.storageId
        val storage = StorageStore.createExternal(ctx.context, path, tree)
            ?: return ToolResult.Error(
                "[E_NOT_FOUND] 目录不可用：需要已存在、是目录、可写，SAF 目录需持有持久授权；请检查后重试。"
            )
        if (storage.id == old) return ToolResult.Ok("目录未变化")

        val storages = StorageStore.loadStorages(ctx.context)
        val next = if (storages.any { it.id == storage.id }) storages else storages + storage
        val nextSpaces = spaces.map { if (it.id == id) it.copy(storageId = storage.id) else it }
        StorageStore.saveRegistry(ctx.context, StorageStore.Registry(nextSpaces, next))

        // 会话的运行根随分组一起改，否则工具的相对路径会解析到旧目录
        val sessions = SessionStore.load(ctx.context)
        val moved = sessions.map { if (it.workspaceId == id) it.copy(storageId = storage.id) else it }
        SessionStore.save(ctx.context, moved)

        val outcome = StorageReclaimer.reclaim(ctx.context, old, space.name, nextSpaces, moved)
        val suffix = when (outcome.result) {
            StorageReclaimer.Result.TRASHED -> "；原内置目录已移入回收站"
            StorageReclaimer.Result.DELETED_EMPTY -> "；原内置目录为空，已直接移除"
            else -> ""
        }
        return ToolResult.Ok("已更改「" + space.name + "」的储存路径" + suffix)
    }

    private fun delete(args: JSONObject, ctx: ToolContext): ToolResult {
        val id = text(args, "id")
        if (id.isEmpty()) return ToolResult.Error("[E_INVALID] id 不能为空，请先用 workspace_list 取得工作区 id。")
        val spaces = WorkSpaceStore.load(ctx.context)
        val space = spaces.firstOrNull { it.id == id }
            ?: return ToolResult.Error(
                "[E_WORKSPACE_NOT_FOUND] 没有这个工作区：" + id + "；请先用 workspace_list 核对。"
            )
        if (space.isDefault) {
            return ToolResult.Error("[E_INVALID] 默认工作区不可删除，请改选其他工作区。")
        }

        val remaining = spaces.filter { it.id != id }
        WorkSpaceStore.save(ctx.context, remaining)
        // 其下空白会话直接删除：它从未转正，留在未分类只会成为不可见的残留
        val sessions = SessionStore.load(ctx.context)
        val blanks = sessions.filter { it.workspaceId == id && it.blank }
        val keep = sessions.filterNot { it.workspaceId == id && it.blank }
        val released = keep.map { if (it.workspaceId == id) it.copy(workspaceId = null) else it }
        // 有变化才写盘：无变化时避免整表重写会话文件
        if (released != sessions) SessionStore.save(ctx.context, released)
        blanks.forEach { SessionRecords.purge(ctx.context, it.id) }
        val outcome = StorageReclaimer.reclaim(ctx.context, space.storageId, space.name, remaining, released)
        val suffix = when (outcome.result) {
            StorageReclaimer.Result.TRASHED -> "；内置目录已移入回收站，保留 30 天"
            StorageReclaimer.Result.DELETED_EMPTY -> "；内置目录为空，已直接移除"
            else -> ""
        }
        return ToolResult.Ok("已删除工作区「" + space.name + "」的映射" + suffix)
    }

    private fun text(args: JSONObject, key: String): String {
        if (!args.has(key) || args.isNull(key)) return ""
        val value = args.optString(key, "").trim()
        return if (value == "null") "" else value
    }
}
