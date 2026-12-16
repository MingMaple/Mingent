package com.zmf.agent.capability.tools.file.delete_file
import com.zmf.agent.capability.tools.PathAccess

import com.zmf.agent.core.store.WorkspaceIo
import com.zmf.agent.core.store.workspaceIoForRoot
import com.zmf.agent.core.log.FileLog
import com.zmf.agent.core.model.PermissionLevel
import com.zmf.agent.capability.tools.HighRiskGate
import com.zmf.agent.core.fs.PathGate
import com.zmf.agent.capability.tools.Tool
import com.zmf.agent.capability.tools.ToolContext
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.capability.tools.displayName
import com.zmf.agent.capability.tools.file.support.SafeDelete
import com.zmf.agent.capability.tools.file.support.TrashStore
import org.json.JSONObject
import java.io.File

/**
 * 删除文件或目录，并把删除规模与可恢复性如实回报给模型。
 *
 * 为什么单独做一个工具、而不是让模型用 terminal 里的 `rm`：
 * - `rm` 的判定只能看命令文本（变量、脚本、管道都能绕），而本工具拿到的就是**解析后的真实路径**，
 *   高危闸门可以对规范化后的落点做判定；
 * - 删除是最不可逆的操作，需要一处能返回「删了多少」的地方；
 * - 工作区档不该为了删一个文件去开终端。
 *
 * 分级（详见 [HighRiskGate]）：
 * - 工作区内的文件 / 目录：直接放行；
 * - 工作区外、Ubuntu 家目录下的一级目录等：返回一次性授权码，用户在下一条消息里发回才执行；
 * - 存储根 / 工作区根 / App 核心数据 / Ubuntu 根：永久拒绝。
 *
 * 可恢复性（见 [TrashStore]）：能进回收站的删除先做 rename（SAF 为复制），删除后仍可在
 * 「设置 → 数据 → 回收站」撤销。进不了回收站时按「该删除是否显然安全」分流：
 * 工作区内显然安全 → 直接删除、回执注明不可恢复，**不以授权码打扰用户**；
 * 工作区外 → 升为确认档（该处本就不可恢复，且范围常常不小）：用户发回授权码即继续执行，
 * 不再二次拦截；这是本次逻辑删除唯一的授权关口，令牌也只在这里被消费。
 */
class DeleteFileTool : Tool {

    override val name = "delete_file"

    /** 删除：只读档与计划模式都必须拒绝（由 ToolRegistry 按能力统一拦）。 */
    override val mutates = true

    override val description =
        "删除工作区内的一个文件或目录，能进回收站的删除先移入回收站。" +
            "删除前需要确认范围时先用 glob 查看目录内容；只删单个文件用它，不要用 terminal 的 rm。" +
            "删目录必须传 recursive=true；工作区外删除需要「完全」权限，无法进入回收站时还需一次授权码。"

    override val parametersJson = """
        {
          "type": "object",
          "properties": {
            "path": {"type": "string", "description": "要删除的文件或目录路径，相对工作区或绝对路径"},
            "recursive": {"type": "boolean", "description": "为 true 时删除整个目录，默认 false；删单个文件不用传"}
          },
          "required": ["path"]
        }
    """.trimIndent()

    override val minPermission = PermissionLevel.WORKSPACE

    override suspend fun invoke(args: JSONObject, ctx: ToolContext): ToolResult {
        val rawPath = args.optString("path", "").trim()
        if (rawPath.isEmpty()) return ToolResult.Error("[E_INVALID] 缺少参数 path：请给出要删除的文件或目录路径")
        val recursive = args.optBoolean("recursive", false)

        val io = workspaceIoForRoot(ctx.context, ctx.workspaceRoot)
        io.problem?.let { return ToolResult.Error(it) }
        val file = runCatching { PathGate.resolve(ctx.workspaceRoot, rawPath) }
            .getOrElse { return ToolResult.Error("[E_INVALID] 路径不合法：" + (it.message ?: "未知原因") + "；请检查 path 后重试") }

        val rel = io.relativePathOf(file)
        if (rel == null && io.isSaf) {
            return ToolResult.Error("[E_PATH_OUTSIDE] 这个工作区是系统授权的目录（SAF），只能用相对路径删除它里面的条目：" + rawPath)
        }
        val inWorkspace = rel != null

        // 存在性与类型：SAF 走 DocumentsContract，File 走文件系统
        val exists = if (inWorkspace && io.isSaf) io.exists(rel) else file.exists()
        val display = if (inWorkspace && io.isSaf) io.displayPath(rel) else file.absolutePath
        if (!exists) return ToolResult.Ok("目标不存在，无需删除：" + display)
        val isDir = if (inWorkspace && io.isSaf) io.isDirectory(rel) else file.isDirectory
        if (isDir && !recursive) {
            return ToolResult.Error("[E_INVALID] 「" + display + "」是目录。整个删除请传 recursive=true；只想清理其中几个文件，就分别删具体文件。")
        }

        // 只读档：连判定都不必做，先挡掉
        if (ctx.permission == PermissionLevel.READ_ONLY) {
            return ToolResult.Error("当前是「只读」权限档，不能删除任何文件；切到「工作区」或「完全」权限档后可删除。")
        }

        // 高危闸门：**先于越界判定**。根级目标要报「设计上不提供、给码也没用」，
        // 而不是被「越界需要完全档」这条盖过去：两者都拒绝，但模型与用户看到的下一步完全不同。
        // 顺序反过来时，完全档以外的档位永远看不到 FORBIDDEN 文案。
        val decision = if (inWorkspace && io.isSaf) {
            HighRiskGate.checkWorkspaceDelete(ctx, rel)
        } else {
            HighRiskGate.checkDelete(ctx, file, isDir)
        }
        if (!decision.allowed) {
            return ToolResult.Error(decision.message ?: "[E_PROTECTED] 删除被安全闸门拒绝；请调整目标路径或改用更小的范围")
        }
        // 走到这里仍可能是「确认档」：那说明用户刚用授权码批准了本次操作
        val approved = decision.risk == HighRiskGate.Risk.CONFIRM

        // 越界：工作区外必须「完全」档
        if (!inWorkspace && !PathAccess.canWrite(ctx, file)) {
            return ToolResult.Error(
                "当前权限档是「" + ctx.permission.displayName() + "」，不能删除工作区外的路径：" + rawPath +
                    "。工作区内的文件用相对路径直接删；越界需要切到「完全」权限。"
            )
        }

        return if (inWorkspace && io.isSaf) {
            deleteInSaf(ctx, io, rel, display, isDir)
        } else {
            deleteOnDisk(ctx, file, display, isDir, approved, inWorkspace)
        }
    }

    /**
     * 普通目录：先尝试 rename 进同卷回收站；进不去再按「该删除是否显然安全」分流。
     *
     * [obviouslySafe]（工作区内）的含义是「显然安全的删除直接执行，不以授权码打扰用户」：
     * 回收站进不去就直接删除，回执如实写明「未进回收站、不可恢复」。
     * 工作区外没有这个豁免：该处的删除要么已确认，要么仍需确认。
     */
    private fun deleteOnDisk(
        ctx: ToolContext,
        file: File,
        display: String,
        isDir: Boolean,
        approved: Boolean,
        obviouslySafe: Boolean
    ): ToolResult {
        val entry = runCatching { TrashStore.moveInto(ctx.context, file, ctx.sessionId, name) }
            .onFailure { FileLog.log("delete_file", "移入回收站失败：" + it.message) }
            .getOrNull()
        if (entry != null) return ToolResult.Ok(trashedText(display, entry))

        // 回收站进不去（没有同卷池 / rename 失败，目标未被改动）。这是本次逻辑删除**最后一个**
        // 需要授权的关口：它一旦批准，就必须继续执行删除，不能把「已批准」当成拒绝返回。
        val fallback = trashFallbackAfter(
            alreadyApproved = approved,
            obviouslySafe = obviouslySafe,
            confirm = { HighRiskGate.checkDelete(ctx, file, isDir, forceConfirm = true) }
        )
        if (fallback is TrashFallback.Refuse) return ToolResult.Error(fallback.text)

        val result = SafeDelete.delete(file)
        if (!result.existed) return ToolResult.Ok("目标不存在，无需删除：" + display)
        val stats = result.stats
        val text = describe(display, SafCount(stats.files, stats.dirs, stats.bytes), isDir, result.complete)
        val note = "\n（这个位置没有可用的回收站，本次是直接删除、不可恢复）"
        return if (result.complete) {
            ToolResult.Ok(text + note)
        } else {
            ToolResult.Error(
                "[E_WRITE] " + text + note + "\n另有 " + stats.failed + " 项未能删除（权限不足或被占用）。可用 glob 查看剩余项。"
            )
        }
    }

    /** SAF 授权目录：能复制就先复制进回收站，再删原物；超预算就直接删（工作区内不索码）。 */
    private fun deleteInSaf(
        ctx: ToolContext,
        io: WorkspaceIo,
        rel: String,
        display: String,
        isDir: Boolean
    ): ToolResult {
        val stats = SafCount()
        if (isDir) countEntries(io, rel, stats, 0)

        val local = io.localRootFile
        // SAF 的「本地可读路径」是恢复的唯一依据：推得出来就记进 meta，推不出来只能看不能恢复
        val localTarget = local?.let { if (rel.isEmpty()) it else File(it, rel) }
        val copyable = localTarget != null &&
            stats.total <= TRASH_COPY_MAX_COUNT &&
            stats.bytes <= TRASH_COPY_MAX_BYTES
        if (copyable) {
            val entry = runCatching {
                TrashStore.copyInto(
                    context = ctx.context,
                    probe = localTarget,
                    originalPath = display,
                    localPath = localTarget.absolutePath,
                    sessionId = ctx.sessionId,
                    tool = name
                ) { dest ->
                    io.copyTo(dest, rel, TRASH_COPY_MAX_COUNT, TRASH_COPY_MAX_BYTES)?.let {
                        TrashStore.Stats(it.bytes, it.files, it.dirs)
                    }
                }
            }.onFailure { FileLog.log("delete_file", "复制到回收站失败：" + it.message) }.getOrNull()

            if (entry != null) {
                val ok = runCatching { io.delete(rel) }
                    .getOrElse {
                        return ToolResult.Error(
                            "[E_WRITE] 已复制到回收站，但原位置删除失败：" + (it.message ?: it.javaClass.simpleName) +
                                "。可在「设置 → 数据 → 回收站」恢复。"
                        )
                    }
                return if (ok) {
                    ToolResult.Ok(trashedText(display, entry))
                } else {
                    ToolResult.Error(
                        "[E_WRITE] 已复制到回收站（可在「设置 → 数据 → 回收站」恢复），但原位置有部分未能删除：" + display +
                            "。系统授权目录可能已失效，或目录非空。"
                    )
                }
            }
        }

        // SAF 工作区为用户亲自授权的目录：该删除属于「显然安全」的情形。
        // 复制进回收站超出预算（条目 / 体积）时直接删除，不再以授权码打扰用户
        // （授权码仅用于危险操作）。相关代价如实写入回执。
        val ok = runCatching { io.delete(rel) }
            .getOrElse { return ToolResult.Error("[E_WRITE] 删除失败：" + (it.message ?: it.javaClass.simpleName)) }
        if (!ok) return ToolResult.Error("[E_WRITE] 删除失败：" + display + "（系统授权目录可能已失效，或目录非空）")
        return ToolResult.Ok(
            describe(display, stats, isDir) + "\n（条目或体积超出回收站预算，没有复制进回收站，本次删除不可恢复）"
        )
    }

    private fun countEntries(io: WorkspaceIo, rel: String, stats: SafCount, depth: Int) {
        if (depth > MAX_DEPTH || stats.total >= MAX_COUNT) return
        for (entry in io.list(rel)) {
            if (stats.total >= MAX_COUNT) return
            if (entry.isDirectory) {
                stats.dirs++
                countEntries(io, if (rel.isEmpty()) entry.name else rel + "/" + entry.name, stats, depth + 1)
            } else {
                stats.files++
                if (entry.size > 0) stats.bytes += entry.size
            }
        }
    }

    private fun trashedText(display: String, entry: TrashStore.Entry): String =
        "已移入回收站：" + display + "\n共 " + entry.files + " 个文件 / " + entry.dirs + " 个目录 / " +
            entry.bytes + " 字节 · 可在「设置 → 数据 → 回收站」恢复（保留 7 天，超期自动清理）"

    /**
     * 回执文案。
     *
     * [done] 区分「完整删除」与「部分删除」：删除未完成时仍可返回「已删除：<路径>」，
     * 模型会将首行作为结论转述给用户，使用户误以为已删除（真机测试曾出现该问题）。
     */
    private fun describe(display: String, stats: SafCount, isDir: Boolean, done: Boolean = true): String {
        val head = if (done) "已删除：" else "删除未完成："
        if (!isDir) return head + display
        val more = if (stats.total >= MAX_COUNT) "（达到统计上限 " + MAX_COUNT + "，实际可能更多）" else ""
        return head + display + "\n共 " + stats.files + " 个文件 / " + stats.dirs + " 个目录 / " +
            stats.bytes + " 字节" + more
    }

    private data class SafCount(
        var files: Int = 0,
        var dirs: Int = 0,
        var bytes: Long = 0L
    ) {
        val total: Int get() = files + dirs
    }

    private companion object {
        /** 统计上限与递归深度上限：仅为取得一个回执数字，不宜对完整目录树遍历两遍。 */
        const val MAX_COUNT = 20_000
        const val MAX_DEPTH = 64

        /**
         * SAF 复制进回收站的预算：SAF 不支持 rename，只能「复制后删除」。
         * 超出预算时跳过回收站复制、直接删除；回执注明本次删除不可恢复。
         */
        const val TRASH_COPY_MAX_COUNT = 3_000
        const val TRASH_COPY_MAX_BYTES = 128L * 1024 * 1024
    }
}

/** 回收站失败之后的走向：只有「继续执行」与「拒绝」两种，没有第三种。 */
internal sealed class TrashFallback {

    /** 直接删除。该位置没有可用的回收站，回执须注明「未进回收站、不可恢复」。 */
    internal object Delete : TrashFallback()

    /** 拒绝。[text] 原样交给模型，必须带可执行的下一步（需要授权时带当次新码）。 */
    internal data class Refuse(val text: String) : TrashFallback()
}

/** 闸门拒绝却没给出文案时的兜底：不写「需要授权码」这种没有下一步的话。 */
private const val REFUSE_FALLBACK =
    "[E_PROTECTED] 删除被安全闸门拒绝，但没有给出原因；请缩小删除范围后重试，或让用户检查权限档。"

/**
 * 回收站失败后的处置。
 *
 * 抽成纯函数的原因：这一段决定「用户发码之后能不能删成」，而它此前藏在执行分支里，
 * 只能靠真机复现。判定只需三个事实——首轮是否已批准、是否工作区内显然安全、闸门这一次的结论。
 *
 * [confirm] 是闸门的调用点：只有前两种情形都不成立时才真正去问，避免多发一个无用的授权码。
 *
 * 关键一条：闸门说「已批准」时必须继续执行。此前把这一支当成拒绝返回，用户发码后原样重试
 * 永远删不掉，而单次令牌已被消费，同一个码再发只会显示「已用过」——这正是第十五批的缺陷。
 */
internal fun trashFallbackAfter(
    alreadyApproved: Boolean,
    obviouslySafe: Boolean,
    confirm: () -> HighRiskGate.Decision
): TrashFallback {
    if (alreadyApproved || obviouslySafe) return TrashFallback.Delete
    val ask = confirm()
    if (!ask.allowed) return TrashFallback.Refuse(ask.message ?: REFUSE_FALLBACK)
    return TrashFallback.Delete
}
