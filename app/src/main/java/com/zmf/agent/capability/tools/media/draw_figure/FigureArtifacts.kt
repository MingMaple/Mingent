package com.zmf.agent.capability.tools.media.draw_figure

import com.zmf.agent.core.fs.PathGate
import com.zmf.agent.core.model.ChatMessage
import com.zmf.agent.core.model.FigureRef
import org.json.JSONObject
import java.io.File

/** 图示输出路径的解析结果：成功时给出相对工作区的 PNG 与源 JSON 路径。 */
sealed interface FigurePathResult {

    /** 两个路径都不存在且合法；路径以 `/` 分隔，相对工作区根。 */
    data class Ok(val png: String, val source: String) : FigurePathResult

    /** 不可用：错误码与中文可修正说明。 */
    data class Failed(val code: String, val message: String) : FigurePathResult
}

/**
 * 图示路径规则：PNG 与源 JSON 的派生、存在性检查与工作区边界。
 *
 * 工具写入与回合挂载共用这一份纯文件逻辑，保证两边算出的相对路径一致。
 */
object FigurePaths {

    /** 工具名，同时是产图调用的识别标记。 */
    const val TOOL = "draw_figure"

    /** PNG 后缀。 */
    const val PNG_SUFFIX = ".png"

    /** 源 JSON 后缀（由 PNG 路径去掉 `.png` 后追加）。 */
    const val SOURCE_SUFFIX = ".figure.json"

    /**
     * 由 PNG 路径得到源 JSON 路径；不检查文件是否存在。
     *
     * 入参不是 `.png` 结尾时原样追加 [SOURCE_SUFFIX]，避免悄悄改掉调用方给的路径。
     */
    fun sourcePathOf(pngPath: String): String =
        if (pngPath.endsWith(PNG_SUFFIX)) {
            pngPath.dropLast(PNG_SUFFIX.length) + SOURCE_SUFFIX
        } else {
            pngPath + SOURCE_SUFFIX
        }

    /**
     * 校验新建路径：必须在当前工作区内、以 `.png` 结尾，且 PNG 与源 JSON 都不存在。
     *
     * 绝对路径若解析后仍落在工作区内也接受，并统一换算成相对路径；越界与格式错误的路径分别返回
     * `E_PATH_OUTSIDE` 与 `E_INVALID_ARGUMENT`。
     */
    fun resolveNew(root: File, rawPath: String): FigurePathResult {
        val raw = rawPath.trim()
        if (raw.isEmpty()) {
            return FigurePathResult.Failed(
                "E_INVALID_ARGUMENT",
                "缺少 output_path：请给出工作区内的 .png 文件路径后重试。"
            )
        }
        if (raw.endsWith("/") || raw.endsWith("\\")) {
            return FigurePathResult.Failed(
                "E_INVALID_ARGUMENT",
                "output_path 指向目录：请给出以 .png 结尾的文件路径后重试。"
            )
        }
        if (!raw.endsWith(PNG_SUFFIX)) {
            return FigurePathResult.Failed(
                "E_INVALID_ARGUMENT",
                "output_path 必须以 .png 结尾，收到的是「" + raw + "」；请修改文件名后重试。"
            )
        }
        val resolved = runCatching { PathGate.resolve(root, raw) }.getOrElse {
            return FigurePathResult.Failed(
                "E_PATH_OUTSIDE",
                "output_path 无法解析：" + raw + "；请改用工作区内的相对路径后重试。"
            )
        }
        if (!PathGate.isInside(root, resolved)) {
            return FigurePathResult.Failed(
                "E_PATH_OUTSIDE",
                "output_path 超出当前工作区：" + raw + "；请改用工作区内的 .png 路径后重试。"
            )
        }
        val rootCanonical = runCatching { root.canonicalFile }.getOrNull() ?: root.absoluteFile
        val targetCanonical = PathGate.canonicalOrNearestOrNull(resolved)
            ?: return FigurePathResult.Failed(
                "E_PATH_OUTSIDE",
                "output_path 无法规范化：" + raw + "；请改用工作区内的 .png 路径后重试。"
            )
        val png = targetCanonical.relativeTo(rootCanonical).path.replace(File.separatorChar, '/')
        val source = sourcePathOf(png)
        val pngExists = File(rootCanonical, png).exists()
        val sourceExists = File(rootCanonical, source).exists()
        if (pngExists || sourceExists) {
            val existing = if (pngExists) png else source
            return FigurePathResult.Failed(
                "E_INVALID_ARGUMENT",
                "目标文件已存在：" + existing + "；图示不覆盖已有文件，请换一个新的 output_path 重试。"
            )
        }
        return FigurePathResult.Ok(png, source)
    }

    /**
     * 把一次调用参数中的 PNG 路径换算为可挂载的 [FigureRef]；不满足条件返回 null。
     *
     * 条件：路径在工作区内、PNG 与对应源 JSON 都是现有普通文件。路径越界或文件缺失时不挂载，
     * 由界面按缺件降级处理，不在这里抛错。
     */
    fun mountRef(root: File, rawPath: String, title: String?): FigureRef? {
        val raw = rawPath.trim()
        if (raw.isEmpty() || !raw.endsWith(PNG_SUFFIX)) return null
        val resolved = runCatching { PathGate.resolve(root, raw) }.getOrNull() ?: return null
        if (!PathGate.isInside(root, resolved)) return null
        val rootCanonical = runCatching { root.canonicalFile }.getOrNull() ?: return null
        val targetCanonical = PathGate.canonicalOrNearestOrNull(resolved) ?: return null
        if (!targetCanonical.isFile) return null
        val png = targetCanonical.relativeTo(rootCanonical).path.replace(File.separatorChar, '/')
        val source = sourcePathOf(png)
        if (!File(rootCanonical, source).isFile) return null
        return FigureRef(source = source, image = png, title = title?.trim()?.takeIf { it.isNotEmpty() })
    }
}

/**
 * 图示的回合收尾挂载。
 *
 * 只认本回合内**执行成功**的 `draw_figure` 调用，并按参数里的 output_path 重新校验文件存在；
 * 失败调用、文件缺失与被停止前未完成的调用都不挂载。子智能体在图示自己的回合消息上走同一路径，
 * 父会话不接收子智能体的图示。
 */
object FigureArtifacts {

    /**
     * 从本回合新增的消息里收集成功调用的图示，按 PNG 路径去重（先出现者优先）。
     *
     * [turnMessages] 必须是本回合新增的消息（含 assistant 与 tool），[root] 为工作区根。
     */
    fun collect(turnMessages: List<ChatMessage>, root: File): List<FigureRef> {
        val okCalls = HashSet<String>()
        for (message in turnMessages) {
            if (message.role == "tool" && message.toolOk == true) {
                message.toolCallId?.takeIf { it.isNotEmpty() }?.let { okCalls.add(it) }
            }
        }
        if (okCalls.isEmpty()) return emptyList()
        val out = LinkedHashMap<String, FigureRef>()
        for (message in turnMessages) {
            if (message.role != "assistant") continue
            for (call in message.toolCalls) {
                if (call.name != FigurePaths.TOOL || call.id !in okCalls) continue
                val args = runCatching { JSONObject(call.arguments) }.getOrNull() ?: continue
                val raw = args.optString("output_path", "").trim()
                val title = args.optString("title", "").trim().takeIf { it.isNotEmpty() }
                val ref = FigurePaths.mountRef(root, raw, title) ?: continue
                out.putIfAbsent(ref.image, ref)
            }
        }
        return out.values.toList()
    }

    /** 挂载目标：第 [index] 条消息与合并去重后的完整图示列表。 */
    data class Mount(val index: Int, val figures: List<FigureRef>)

    /**
     * 计算把 [figures] 合并到本轮末条 assistant 消息后的结果。
     *
     * 本轮没有 assistant 消息、[figures] 为空或没有新增条目时返回 null；
     * 已有图示按 PNG 路径保留在先，新增条目只补不在其中的路径。
     */
    fun mount(turnMessages: List<ChatMessage>, figures: List<FigureRef>, turnStart: Int): Mount? {
        if (figures.isEmpty()) return null
        val start = turnStart.coerceIn(0, turnMessages.size)
        val index = (turnMessages.lastIndex downTo start)
            .firstOrNull { turnMessages[it].role == "assistant" } ?: return null
        val target = turnMessages[index]
        val merged = LinkedHashMap<String, FigureRef>()
        for (item in target.figures) merged[item.image] = item
        val before = merged.size
        for (item in figures) merged.putIfAbsent(item.image, item)
        if (merged.size == before) return null
        return Mount(index, merged.values.toList())
    }
}
