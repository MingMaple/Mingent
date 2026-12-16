package com.zmf.agent.capability.tools

import android.os.Environment
import com.zmf.agent.core.fs.PathGate
import com.zmf.agent.core.model.PermissionLevel
import java.io.File

/**
 * 三档权限在文件路径上的判定规则。
 *
 * 为什么不在 [PathGate] 里：那是 core 的纯路径工具（解析、越界、规范化），
 * 不认识权限档，也不该认识 [ToolContext] 与 [HighRiskGate]——那是工具层的业务规则。
 * 放在这里，依赖方向保持 tools → core 单向。
 */
object PathAccess {

    /** 能否读：回收站永不放行；工作区（含 tmp）内放行；其余只有「完全」档。 */
    fun canRead(ctx: ToolContext, file: File): Boolean {
        // 回收站属于 Agent 的禁入区域（主体分离）：读取同样禁止，否则删除后仍可读取回收站内容，使删除保护失效
        if (HighRiskGate.isTrashPathDeep(file, ctx.context.packageName)) return false
        if (PathGate.isInsideWorkspaceOrTemp(ctx.workspaceRoot, file)) return true
        return ctx.permission == PermissionLevel.FULL
    }

    /** 能否写：回收站与只读档永不放行；工作区（含 tmp）内放行；其余只有「完全」档。 */
    fun canWrite(ctx: ToolContext, file: File): Boolean {
        if (HighRiskGate.isTrashPathDeep(file, ctx.context.packageName)) return false
        if (ctx.permission == PermissionLevel.READ_ONLY) return false
        if (PathGate.isInsideWorkspaceOrTemp(ctx.workspaceRoot, file)) return true
        return ctx.permission == PermissionLevel.FULL
    }

    /** 当前权限档是否允许写入公共下载目录（工作区权限要求公共目录位于工作区内）。 */
    fun canWritePublicDownload(ctx: ToolContext): Boolean {
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        return canWrite(ctx, dir)
    }
}
