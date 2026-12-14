package com.zmf.agent.feature.chat

import com.zmf.agent.capability.tools.file.support.PatchFileKind
import com.zmf.agent.capability.tools.file.support.PatchParser
import com.zmf.agent.uikit.markdown.DiffHunk
import org.json.JSONObject

/*
 * 编辑类工具 → 可渲染的差异段落。
 *
 * 为什么在渲染层现算、而不是让工具把增删行数带回来：
 * 一、口径要对齐 DSH——它的 `+N -M` 由 `diffTotals` 在渲染层调 jsdiff 现算，
 *     结果元数据只带原始的旧 / 新文本，不带统计字段（见调研 06 第 2.1 节）；
 * 二、工具层现在的数不可直接用：`ApplyPatchTool` 的 `added` / `removed` 取的是
 *     `Hunk.newLines` / `Hunk.oldLines` 的长度，而该解析器把上下文行同时放进两侧，
 *     这两数含上下文（且 `edit_file` 的 `replace_all` 命中次数不在结果里），
 *     直接显示会把「没改的行」算成改动；
 * 三、参数原文本来就在会话里逐字落盘（`ToolCall.arguments`），渲染层重算对**旧会话**同样成立，
 *     不需要新字段、不需要迁移落盘结构。
 *
 * 时机与 DSH 一致：参数 JSON 尚未拼完时解析失败 → 返回 null（等价 `preparing` 阶段不显示），
 * 完整 JSON 到齐（派发）后即给出统计。
 */

/** 整文件写入工具名。 */
internal const val WRITE_FILE_TOOL_NAME = "write_file"

/** 按原文片段替换的工具名。 */
internal const val EDIT_FILE_TOOL_NAME = "edit_file"

/** 按补丁批量改文件的工具名。 */
internal const val APPLY_PATCH_TOOL_NAME = "apply_patch"

/**
 * 从一次工具调用的参数原文推出差异段落。
 *
 * @param toolName 工具名；非编辑类工具一律返回 null。
 * @param arguments 参数原文（JSON）。拼接未完成或格式不合法时返回 null。
 * @return 至少一段改动；null 表示这次调用没有可画的差异。
 */
internal fun editDiffHunks(toolName: String, arguments: String): List<DiffHunk>? {
    val json = runCatching { JSONObject(arguments) }.getOrNull() ?: return null
    return when (toolName) {
        WRITE_FILE_TOOL_NAME -> writeFileDiff(json)
        EDIT_FILE_TOOL_NAME -> editFileDiff(json)
        APPLY_PATCH_TOOL_NAME -> patchDiff(json)
        else -> null
    }
}

/**
 * `write_file`：没有原文可比，整篇内容都计为新增，删除为 0（与 DSH 的 `write` 意图差异同口径）。
 *
 * 未带 `content` 的调用（参数还在流）不显示统计。
 */
private fun writeFileDiff(json: JSONObject): List<DiffHunk>? {
    if (!json.has("content") || json.isNull("content")) return null
    val path = filePathOf(json) ?: return null
    return listOf(DiffHunk(path = path, oldText = null, newText = json.optString("content", "")))
}

/**
 * `edit_file`：以 `old_string` / `new_string` 为两侧原文，只统计真正变化的行。
 *
 * `replace_all = true` 且命中多处时，这里按单处计：命中次数不在参数里，
 * 而文件在渲染时已被改写，回读原文既不可靠也会把渲染变成 IO。取单处是**下界**，
 * 与实际改动量的偏差只可能偏小，不会多报。
 */
private fun editFileDiff(json: JSONObject): List<DiffHunk>? {
    if (!json.has("old_string") || json.isNull("old_string")) return null
    if (!json.has("new_string") || json.isNull("new_string")) return null
    val path = filePathOf(json) ?: return null
    val oldText = json.optString("old_string", "")
    if (oldText.isEmpty()) return null
    return listOf(
        DiffHunk(path = path, oldText = oldText, newText = json.optString("new_string", ""))
    )
}

/**
 * `apply_patch`：用与执行同一个解析器（[PatchParser]）读出每个文件的块，再拼成差异段落。
 *
 * 新增文件：全部行计为新增；更新文件：每个 `@@` 块各成一段（同路径多段之间渲染为 `⋯`）；
 * 删除文件：段内没有内容可画，只给一行路径头——原文已被删除，参数里不携带被删内容。
 * 补丁不合法（含仍在流式拼接中的半截补丁）时返回 null，不显示统计。
 */
private fun patchDiff(json: JSONObject): List<DiffHunk>? {
    val patch = json.optString("input", "").ifEmpty { json.optString("patch", "") }
    if (patch.isBlank()) return null
    val plan = runCatching { PatchParser.parse(patch) }.getOrNull() ?: return null
    val hunks = ArrayList<DiffHunk>()
    for (file in plan.files) {
        when (file.kind) {
            PatchFileKind.ADD -> hunks.add(
                DiffHunk(path = file.path, oldText = null, newText = joinedLines(file.hunks.firstOrNull()?.newLines.orEmpty()))
            )

            PatchFileKind.UPDATE -> {
                if (file.hunks.isEmpty()) {
                    hunks.add(DiffHunk(path = file.path, oldText = null, newText = ""))
                } else {
                    for (hunk in file.hunks) {
                        hunks.add(DiffHunk(path = file.path, oldText = joinedLines(hunk.oldLines), newText = joinedLines(hunk.newLines)))
                    }
                }
            }

            PatchFileKind.DELETE -> hunks.add(DiffHunk(path = file.path, oldText = null, newText = ""))
        }
    }
    return hunks.ifEmpty { null }
}

/** 参数里的文件路径：新字段优先，旧会话回退 `path`；解析不出具体文件时不显示统计。 */
private fun filePathOf(json: JSONObject): String? {
    val path = json.optString("file_path", "").ifBlank { json.optString("path", "") }
    return path.ifBlank { null }
}

/** 段落内的行拼回文本；结尾不加换行（[diffContentLines] 以换行为终止符，不另算一行）。 */
private fun joinedLines(lines: List<String>): String = lines.joinToString("\n")
