package com.zmf.agent.uikit.markdown

/**
 * 行内与段落内数学公式的分隔符扫描。
 *
 * 采用 Pandoc / KaTeX 通行判据避免货币符号误判，并整体跳过反斜杠转义对；
 * 只做位置判定，是否渲染由调用方用 [MathLatex.parse] 再确认。
 */

/* ------------------------------- 行内分隔符扫描 ------------------------------- */

/**
 * 行内 `$...$` 的闭符位置：传入开符下标 [from]，返回闭符下标，找不到返回 -1。
 *
 * 采用 Pandoc / KaTeX 通行判据，避免把货币符号误判为公式：
 *  - 开符后不得是空白或 `$`；
 *  - 闭符前不得是空白；
 *  - 闭符后不得紧跟数字；
 *  - 行内公式不跨行；反斜杠转义对（如 `\$`）整体跳过。
 */
internal fun findDollarMathEnd(s: String, from: Int): Int {
    val n = s.length
    if (from + 1 >= n || s[from] != '$') return -1
    val first = s[from + 1]
    if (first == '$' || first.isWhitespace()) return -1
    var j = from + 1
    while (j < n) {
        val ch = s[j]
        if (ch == '\n' || ch == '\r') return -1
        if (ch == '\\') {
            j += 2
            continue
        }
        if (ch == '$') {
            val prev = s[j - 1]
            val nextOk = j + 1 >= n || s[j + 1] !in '0'..'9'
            if (!prev.isWhitespace() && nextOk) return j
        }
        j++
    }
    return -1
}

/**
 * 行内 `\(...\)` 的闭符 `\` 位置；找不到返回 -1。内容跨行时按不成立处理。
 */
internal fun findParenMathEnd(s: String, from: Int): Int {
    val n = s.length
    if (from + 1 >= n || s[from] != '\\' || s[from + 1] != '(') return -1
    var j = from + 2
    while (j < n) {
        val ch = s[j]
        if (ch == '\n' || ch == '\r') return -1
        if (ch == '\\') {
            if (j + 1 < n && s[j + 1] == ')') {
                return if (j > from + 2) j else -1
            }
            j += 2
            continue
        }
        j++
    }
    return -1
}

/**
 * 行内 `$$...$$`（作为段落内公式出现时）的闭符起始位置；找不到返回 -1。
 */
internal fun findDoubleDollarInlineEnd(s: String, from: Int): Int {
    val n = s.length
    if (from + 1 >= n || s[from] != '$' || s[from + 1] != '$') return -1
    var j = from + 2
    while (j <= n - 2) {
        val ch = s[j]
        if (ch == '\n' || ch == '\r') return -1
        if (ch == '\\') {
            j += 2
            continue
        }
        if (ch == '$' && s[j + 1] == '$') {
            if (j > from + 2 && !s.substring(from + 2, j).isBlank()) return j
        }
        j++
    }
    return -1
}

/**
 * 行内 `\[...\]` 的闭符 `\` 位置；找不到返回 -1。
 */
internal fun findBracketMathEnd(s: String, from: Int): Int {
    val n = s.length
    if (from + 1 >= n || s[from] != '\\' || s[from + 1] != '[') return -1
    var j = from + 2
    while (j < n) {
        val ch = s[j]
        if (ch == '\n' || ch == '\r') return -1
        if (ch == '\\') {
            if (j + 1 < n && s[j + 1] == ']') {
                return if (j > from + 2 && !s.substring(from + 2, j).isBlank()) j else -1
            }
            j += 2
            continue
        }
        j++
    }
    return -1
}

/**
 * 把一行正文按块级公式（`$$...$$` 与 `\[...\]`）拆为文本段与公式段。
 *
 * 只有能被 [MathLatex.parse] 解析的片段才拆为公式；否则整行原样返回单个文本段，
 * 由行内解析按原文显示。转义对（`\\$`、`\\[` 等）不开启公式。
 */
internal fun splitDisplayMathLine(line: String): List<MathLinePiece> {
    val pieces = ArrayList<MathLinePiece>()
    val n = line.length
    var textStart = 0
    var i = 0
    var found = false
    while (i < n) {
        val ch = line[i]
        if (ch == '\\') {
            if (i + 1 < n && line[i + 1] == '[') {
                val end = findBracketMathEnd(line, i)
                if (end > i) {
                    val source = line.substring(i + 2, end)
                    if (MathLatex.parse(source) != null) {
                        if (i > textStart) pieces.add(MathLinePiece.Text(line.substring(textStart, i)))
                        pieces.add(MathLinePiece.Display(source))
                        textStart = end + 2
                        found = true
                    }
                    // 已找到配对闭符但无法解析：整段按原文保留，跳过到闭符之后，避免与后续符号错配
                    i = end + 2
                    continue
                }
            }
            i += 2
            continue
        }
        if (ch == '$' && i + 1 < n && line[i + 1] == '$') {
            val end = findDoubleDollarInlineEnd(line, i)
            if (end > i) {
                val source = line.substring(i + 2, end)
                if (MathLatex.parse(source) != null) {
                    if (i > textStart) pieces.add(MathLinePiece.Text(line.substring(textStart, i)))
                    pieces.add(MathLinePiece.Display(source))
                    textStart = end + 2
                    found = true
                }
                i = end + 2
                continue
            }
            i += 2
            continue
        }
        i++
    }
    if (!found) return listOf(MathLinePiece.Text(line))
    if (textStart < n) pieces.add(MathLinePiece.Text(line.substring(textStart)))
    return pieces
}
