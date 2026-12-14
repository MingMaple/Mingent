package com.zmf.agent.uikit.markdown

/*
 * 统一差异（unified diff）的行模型与推导。
 *
 * 供工具卡的两处共用：标题行的「+N -M」统计，与展开体的逐行差异。
 * 与 DSH 同构：输入只有原始的「旧文本 / 新文本」两段，计数与行都在渲染层现算
 * （对应 `DiffBlock.tsx` 的 `diffTotals` 与 `buildRows`），不读任何服务端统计字段，
 * 因此同一份数据在任何入口（主页流式、重进会话后的历史）都得出同一个数。
 */

/**
 * 一个文件的改动。
 *
 * [path] 原样作为展开体的路径头；[oldText] 为 null 表示没有原文（新建文件），
 * 此时整篇内容都计为新增。[newText] 为改动后的内容。
 */
data class DiffHunk(val path: String, val oldText: String?, val newText: String)

/** 展开体一行的类别。 */
enum class DiffRowKind {
    /** 文件路径头。 */
    PATH,

    /** 删除行（统计进 `-M`）。 */
    DEL,

    /** 新增行（统计进 `+N`）。 */
    ADD,

    /** 上下文行：两侧共有，不计入统计。 */
    CONTEXT,

    /** 空档：文件之间或同一文件不相邻的块之间的 `⋯`。 */
    GAP
}

/** 展开体的一行。[text] 不含 `+`／`-` 前缀，前缀由渲染层按 [kind] 补。 */
data class DiffRow(val kind: DiffRowKind, val text: String)

/** 增删统计：只含改动行，不含共享上下文行。 */
data class DiffTotals(val added: Int, val removed: Int)

/** 「+N」与「-M」两段文字，拆开是为了让两段各自上语义色。 */
data class DiffStatParts(val addedText: String, val removedText: String)

/** 折叠视图：上限内取头尾两段，中间省略；[hidden] 为被省略的行数。 */
data class DiffViewport(val head: List<DiffRow>, val hidden: Int, val tail: List<DiffRow>)

/**
 * 工具卡展开体的行数上限。
 *
 * 取 DSH 的 `CHAT_DIFF_MAX_LINES`：九行足以容纳路径头、一对删除与新增、两侧各三行上下文。
 */
const val CHAT_DIFF_MAX_LINES = 9

/** 统一差异两侧保留的上下文行数，与 DSH 的 `context: 3` 同值。 */
private const val DIFF_CONTEXT = 3

/**
 * 编辑图搜索上限：一次替换算两次编辑，超过即退化为整段替换，与 DSH 的 `maxEditLength` 同值。
 *
 * 退化只让统计变粗（整段算替换），不会给出比实际更小的数。
 */
private const val MAX_DIFF_EDIT_LENGTH = 256

/** 标题行的统计文字，形如 `+12 -3`（与 DSH 的 `+N`／`-M` 同形）。 */
fun diffStatLabel(added: Int, removed: Int): String {
    val parts = diffStatParts(added, removed)
    return parts.addedText + " " + parts.removedText
}

/** 标题行统计的两段文字；渲染层据此分别上语义色，拼接后即 [diffStatLabel]。 */
fun diffStatParts(added: Int, removed: Int): DiffStatParts =
    DiffStatParts(addedText = "+" + added, removedText = "-" + removed)

/**
 * 标题行要不要显示「+N -M」。
 *
 * 与 DSH 同口径：失败（ok=false）与用户中止一律省略；运行中（ok=null）照常显示；
 * 两值都是 0 时也没有可看的信息，一并省略。
 */
fun shouldShowDiffStat(totals: DiffTotals?, ok: Boolean?, aborted: Boolean): Boolean =
    totals != null && (totals.added > 0 || totals.removed > 0) && !aborted && ok != false

/**
 * 按内容切行：空文本为 0 行；结尾的单个换行是行终止符，不算多出一行空行。
 *
 * 与 DSH 的 `contentLines` 同一规则，保证统计与展开体逐行对得上。
 */
fun diffContentLines(text: String): List<String> {
    if (text.isEmpty()) return emptyList()
    val body = if (text.endsWith("\n")) text.dropLast(1) else text
    return body.split("\n")
}

/** 逐行统计增删：不含上下文行，也不含路径头与空档。 */
fun diffTotals(hunks: List<DiffHunk>): DiffTotals {
    var added = 0
    var removed = 0
    for (hunk in hunks) {
        for (rows in localHunks(hunk)) {
            for (row in rows) {
                when (row.kind) {
                    DiffRowKind.ADD -> added++
                    DiffRowKind.DEL -> removed++
                    else -> Unit
                }
            }
        }
    }
    return DiffTotals(added, removed)
}

/**
 * 展开体的完整行序列。
 *
 * 每个文件一行路径头；同一路径再次出现（同一文件的多块）与同一文件内不相邻的块之间
 * 都插一行 `⋯`。行不含行号，正文不带 `+`／`-` 前缀（由 [DiffBlock] 补）。
 */
fun diffRows(hunks: List<DiffHunk>): List<DiffRow> {
    val rows = ArrayList<DiffRow>()
    var prevPath: String? = null
    for (hunk in hunks) {
        if (hunk.path == prevPath) {
            rows.add(DiffRow(DiffRowKind.GAP, "⋯"))
        } else {
            rows.add(DiffRow(DiffRowKind.PATH, hunk.path))
        }
        prevPath = hunk.path
        localHunks(hunk).forEachIndexed { index, block ->
            if (index > 0) rows.add(DiffRow(DiffRowKind.GAP, "⋯"))
            rows.addAll(block)
        }
    }
    return rows
}

/**
 * 行数上限内的可见切片。
 *
 * [expanded] 为 true 时返回全部行；否则头段取 `ceil(maxLines / 2)`、尾段取其余，
 * 中间省略，交由渲染层插一行「展开其余 N 行」。
 */
fun diffViewport(
    rows: List<DiffRow>,
    maxLines: Int = CHAT_DIFF_MAX_LINES,
    expanded: Boolean = false
): DiffViewport {
    if (expanded) return DiffViewport(rows, 0, emptyList())
    val hidden = rows.size - maxLines
    if (hidden <= 0) return DiffViewport(rows, 0, emptyList())
    val headLines = (maxLines + 1) / 2
    val tailLines = maxLines - headLines
    return DiffViewport(rows.take(headLines), hidden, rows.takeLast(tailLines))
}

/** 一个文件按上下文行切成若干个块（对应 structuredPatch 的 hunks）。 */
private fun localHunks(hunk: DiffHunk): List<List<DiffRow>> =
    contextHunks(lineOps(diffContentLines(hunk.oldText ?: ""), diffContentLines(hunk.newText)))

/**
 * 全文逐行比对，返回不含空档的完整行序列（上下文 / 删除 / 新增）。
 *
 * 先剥掉公共首尾再比对中段：中段合计超过 [MAX_DIFF_EDIT_LENGTH] 时退化为整段替换，
 * 与 DSH「改动图超限按粗粒度替换统计」一致。
 */
private fun lineOps(old: List<String>, new: List<String>): List<DiffRow> {
    var head = 0
    while (head < old.size && head < new.size && old[head] == new[head]) head++
    var tailOld = old.size
    var tailNew = new.size
    while (tailOld > head && tailNew > head && old[tailOld - 1] == new[tailNew - 1]) {
        tailOld--
        tailNew--
    }
    val out = ArrayList<DiffRow>()
    for (index in 0 until head) out.add(DiffRow(DiffRowKind.CONTEXT, old[index]))
    val oldMid = old.subList(head, tailOld)
    val newMid = new.subList(head, tailNew)
    when {
        oldMid.isEmpty() -> for (line in newMid) out.add(DiffRow(DiffRowKind.ADD, line))
        newMid.isEmpty() -> for (line in oldMid) out.add(DiffRow(DiffRowKind.DEL, line))
        oldMid.size + newMid.size > MAX_DIFF_EDIT_LENGTH -> {
            for (line in oldMid) out.add(DiffRow(DiffRowKind.DEL, line))
            for (line in newMid) out.add(DiffRow(DiffRowKind.ADD, line))
        }

        else -> lcsOps(oldMid, newMid, out)
    }
    for (index in tailOld until old.size) out.add(DiffRow(DiffRowKind.CONTEXT, old[index]))
    return out
}

/** 中段的最长公共子序列比对；中段已被 [MAX_DIFF_EDIT_LENGTH] 限住，二维表规模可控。 */
private fun lcsOps(old: List<String>, new: List<String>, out: MutableList<DiffRow>) {
    val n = old.size
    val m = new.size
    val dp = Array(n + 1) { IntArray(m + 1) }
    for (i in n - 1 downTo 0) {
        for (j in m - 1 downTo 0) {
            dp[i][j] = if (old[i] == new[j]) {
                dp[i + 1][j + 1] + 1
            } else {
                maxOf(dp[i + 1][j], dp[i][j + 1])
            }
        }
    }
    var i = 0
    var j = 0
    while (i < n && j < m) {
        when {
            old[i] == new[j] -> {
                out.add(DiffRow(DiffRowKind.CONTEXT, old[i]))
                i++
                j++
            }

            dp[i + 1][j] >= dp[i][j + 1] -> {
                out.add(DiffRow(DiffRowKind.DEL, old[i]))
                i++
            }

            else -> {
                out.add(DiffRow(DiffRowKind.ADD, new[j]))
                j++
            }
        }
    }
    while (i < n) {
        out.add(DiffRow(DiffRowKind.DEL, old[i]))
        i++
    }
    while (j < m) {
        out.add(DiffRow(DiffRowKind.ADD, new[j]))
        j++
    }
}

/**
 * 按 [DIFF_CONTEXT] 行上下文切块：改动块两侧各取三行，相距不超过六行未改动行时并成一块。
 *
 * 并块判据与 jsdiff 的 `context` 语义一致：分隔处的未改动行超过六行才断开、插 `⋯`。
 */
private fun contextHunks(ops: List<DiffRow>): List<List<DiffRow>> {
    val changes = ops.indices.filter { ops[it].kind != DiffRowKind.CONTEXT }
    if (changes.isEmpty()) return emptyList()
    val hunks = ArrayList<List<DiffRow>>()
    var start = maxOf(0, changes.first() - DIFF_CONTEXT)
    var end = minOf(ops.lastIndex, changes.first() + DIFF_CONTEXT)
    for (index in changes.drop(1)) {
        val nextStart = maxOf(0, index - DIFF_CONTEXT)
        val nextEnd = minOf(ops.lastIndex, index + DIFF_CONTEXT)
        if (nextStart <= end + 1) {
            end = nextEnd
        } else {
            hunks.add(ops.subList(start, end + 1).toList())
            start = nextStart
            end = nextEnd
        }
    }
    hunks.add(ops.subList(start, end + 1).toList())
    return hunks
}
