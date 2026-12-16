package com.zmf.agent.uikit.markdown

/**
 * LaTeX 数学公式子集：解析为语义树，并生成行内文本片段。
 *
 * 本文件是纯 Kotlin 层，不依赖 Android 与 Compose，可直接做 JVM 单元测试。
 *
 * 设计口径：
 *  - 只覆盖常用子集（分式、根号、上下标、希腊字母、积分与求和、矩阵与多行对齐、
 *    `\text`、`\mathrm`、`\checkmark`、常用运算符与关系符、`\left...\right` 定界符）；
 *  - 未知命令、缺括号、未知环境、空内容等一律返回 null，由调用方按原文显示：
 *    宁可少渲染，也不吞字符、不抛异常；
 *  - 行内公式降级为可读的线性文本（上下标带基线偏移），块级公式再由二维排版层绘制；
 *  - 解析输入上限与递归深度都有护栏，病态输入不会消耗过多内存或栈。
 */

/** 公式语义树节点。未知命令不会进入树中，解析失败时整体返回 null。 */
internal sealed interface MathNode {
    /** 横向排列的一组节点。 */
    data class Row(val children: List<MathNode>) : MathNode

    /**
     * 单个符号。
     *
     * [italic] 为 true 时按数学变量排成斜体（拉丁字母与小写希腊字母）；
     * 数字、运算符与函数名保持正体。
     */
    data class Sym(
        val text: String,
        val role: MathRole = MathRole.ORD,
        val italic: Boolean = false
    ) : MathNode

    /** 正体文本（`\text{...}` 的内容，原样保留空白）。 */
    data class TextLit(val text: String) : MathNode

    /** 分式：分子在上、分母在下，中间一条分数线。 */
    data class Frac(val num: MathNode, val den: MathNode) : MathNode

    /** 根号：`index` 为可选的开方次数。 */
    data class Sqrt(val index: MathNode?, val body: MathNode) : MathNode

    /** 带上标、下标的节点。 */
    data class Scripted(val base: MathNode, val sup: MathNode?, val sub: MathNode?) : MathNode

    /**
     * 大运算符（积分、求和、连乘、极限等）。
     *
     * [aboveBelow] 为 true 时，块级排版把上下限排在正上方与正下方；为 false 时排在右侧。
     * [scale] 是行内字号的放大倍率（求和、积分略大，极限函数名保持原大）。
     */
    data class BigOp(val text: String, val aboveBelow: Boolean, val scale: Float) : MathNode

    /** `\left...\right` 包裹的定界符；空串表示不显示的定界符（`.`）。 */
    data class Delim(val open: String, val close: String, val body: MathNode) : MathNode

    /** 矩阵或多行对齐环境，单元格与行均已补齐为等宽。 */
    data class Matrix(val kind: MathKind, val rows: List<List<MathNode>>) : MathNode

    /** 显式间距，`widthEm` 以当前字号的一倍为 1。 */
    data class Space(val widthEm: Float) : MathNode

    /** 强制正体（`\mathrm{...}`）。 */
    data class Upright(val body: MathNode) : MathNode

    /** 粗体（`\mathbf{...}`、`\textbf{...}`）。 */
    data class Bold(val body: MathNode) : MathNode
}

/** 符号在排版中的语义分类，用于保留关系符与运算符的区分。 */
internal enum class MathRole { ORD, BIN, REL, OPEN, CLOSE, PUNCT }

/** 矩阵与多行对齐环境的种类。 */
internal enum class MathKind {
    /** `matrix`：无外层括号。 */
    MATRIX,

    /** `pmatrix`：圆括号。 */
    PMATRIX,

    /** `bmatrix`：方括号。 */
    BMATRIX,

    /** `Bmatrix`：花括号。 */
    BBRACE,

    /** `vmatrix`：单竖线。 */
    VMATRIX,

    /** `Vmatrix`：双竖线。 */
    DOUBLEV,

    /** `aligned` 等对齐环境：奇数列右对齐、偶数列左对齐。 */
    ALIGNED
}

/**
 * 行内公式的一个文本片段：文本加基线偏移、缩放等样式。
 *
 * [scale] 是相对公式基准字号的缩放倍率；[shiftEm] 是相对公式基准字号的基线偏移（向上为正），
 * 渲染层换算成 Compose 的基线偏移倍率时为 `shiftEm / scale`。
 */
internal data class InlineMathRun(
    val text: String,
    val italic: Boolean = false,
    val bold: Boolean = false,
    val scale: Float = 1f,
    val shiftEm: Float = 0f
)

/** 段落行内被拆出的片段：普通文本或块级公式。 */
internal sealed interface MathLinePiece {
    data class Text(val text: String) : MathLinePiece
    data class Display(val source: String) : MathLinePiece
}

/**
 * LaTeX 子集解析入口。
 *
 * [parse] 返回 null 表示无法解析（未知命令、括号不配对、空内容、超长输入等），
 * 调用方应完整回退为原文，不抛异常。
 */
internal object MathLatex {
    /** 小容量访问有序缓存：同一公式在流式刷新与列表回收后重复出现时不再重新解析。 */
    private val cache = object : LinkedHashMap<String, MathNode?>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MathNode?>?): Boolean =
            size > 32
    }

    /**
     * 解析一段 LaTeX 源码（不含外层分隔符）。
     *
     * 全程不抛异常：解析失败返回 null；缓存按原文命中，容量 32。
     */
    fun parse(source: String): MathNode? {
        if (source.isBlank() || source.length > MAX_INPUT) return null
        synchronized(cache) {
            if (cache.containsKey(source)) return cache[source]
        }
        val parsed = try {
            LatexParser(source).parseAll()
        } catch (e: RuntimeException) {
            null
        } catch (e: StackOverflowError) {
            null
        }
        synchronized(cache) { cache[source] = parsed }
        return parsed
    }
}

/** 公式源码长度上限、递归深度上限与节点数上限：防止病态输入消耗过多内存或栈。 */
private const val MAX_INPUT = 4000
private const val MAX_DEPTH = 32
private const val MAX_NODES = 1500

/* ------------------------------- 行内渲染 ------------------------------- */

private class InlineRuns {
    val list = ArrayList<InlineMathRun>()

    fun add(
        text: String,
        italic: Boolean = false,
        bold: Boolean = false,
        scale: Float = 1f,
        shift: Float = 0f
    ) {
        if (text.isEmpty()) return
        val last = list.lastOrNull()
        if (last != null && last.italic == italic && last.bold == bold &&
            last.scale == scale && last.shiftEm == shift
        ) {
            list[list.lastIndex] = last.copy(text = last.text + text)
        } else {
            list.add(InlineMathRun(text, italic, bold, scale, shift))
        }
    }
}

/** 把语法树降级为可读的行内文本片段（线性形式，保留上下标与斜体）。 */
internal fun renderInlineMath(node: MathNode): List<InlineMathRun> {
    val out = InlineRuns()
    appendInline(node, 1f, 0f, upright = false, bold = false, out = out)
    return out.list
}

private fun appendInline(
    node: MathNode,
    scale: Float,
    shift: Float,
    upright: Boolean,
    bold: Boolean,
    out: InlineRuns
) {
    when (node) {
        is MathNode.Row -> for (child in node.children) {
            appendInline(child, scale, shift, upright, bold, out)
        }
        is MathNode.Sym -> out.add(
            text = node.text,
            italic = node.italic && !upright,
            bold = bold,
            scale = scale,
            shift = shift
        )
        is MathNode.TextLit -> out.add(
            text = node.text,
            italic = false,
            bold = bold,
            scale = scale,
            shift = shift
        )
        is MathNode.Frac -> {
            val wrapNum = inlineCompound(node.num)
            val wrapDen = inlineCompound(node.den)
            if (wrapNum) out.add("(", bold = bold, scale = scale, shift = shift)
            appendInline(node.num, scale, shift, upright, bold, out)
            if (wrapNum) out.add(")", bold = bold, scale = scale, shift = shift)
            out.add("/", bold = bold, scale = scale, shift = shift)
            if (wrapDen) out.add("(", bold = bold, scale = scale, shift = shift)
            appendInline(node.den, scale, shift, upright, bold, out)
            if (wrapDen) out.add(")", bold = bold, scale = scale, shift = shift)
        }
        is MathNode.Sqrt -> {
            node.index?.let {
                appendInline(it, scale * 0.68f, shift + 0.38f * scale, upright, bold, out)
            }
            out.add("√", bold = bold, scale = scale, shift = shift)
            val wrap = inlineCompound(node.body)
            if (wrap) out.add("(", bold = bold, scale = scale, shift = shift)
            appendInline(node.body, scale, shift, upright, bold, out)
            if (wrap) out.add(")", bold = bold, scale = scale, shift = shift)
        }
        is MathNode.Scripted -> {
            appendInline(node.base, scale, shift, upright, bold, out)
            node.sub?.let {
                appendInline(it, scale * 0.70f, shift - 0.22f * scale, upright, bold, out)
            }
            node.sup?.let {
                appendInline(it, scale * 0.70f, shift + 0.38f * scale, upright, bold, out)
            }
        }
        is MathNode.BigOp -> out.add(
            text = node.text,
            italic = false,
            bold = bold,
            scale = scale * if (node.scale > 1f) 1.1f else 1f,
            shift = shift
        )
        is MathNode.Delim -> {
            if (node.open.isNotEmpty()) out.add(node.open, bold = bold, scale = scale, shift = shift)
            appendInline(node.body, scale, shift, upright, bold, out)
            if (node.close.isNotEmpty()) out.add(node.close, bold = bold, scale = scale, shift = shift)
        }
        is MathNode.Matrix -> appendMatrixInline(node, scale, shift, upright, bold, out)
        is MathNode.Space -> if (node.widthEm >= 0.5f) out.add(" ", scale = scale, shift = shift)
        is MathNode.Upright -> appendInline(node.body, scale, shift, upright = true, bold = bold, out = out)
        is MathNode.Bold -> appendInline(node.body, scale, shift, upright = upright, bold = true, out = out)
    }
}

private fun inlineCompound(node: MathNode): Boolean = when (node) {
    is MathNode.Row -> node.children.size > 1
    is MathNode.Frac -> true
    is MathNode.Scripted -> inlineCompound(node.base)
    else -> false
}

private fun appendMatrixInline(
    node: MathNode.Matrix,
    scale: Float,
    shift: Float,
    upright: Boolean,
    bold: Boolean,
    out: InlineRuns
) {
    val (open, close) = when (node.kind) {
        MathKind.MATRIX -> "" to ""
        MathKind.PMATRIX -> "(" to ")"
        MathKind.BMATRIX -> "[" to "]"
        MathKind.BBRACE -> "{" to "}"
        MathKind.VMATRIX -> "|" to "|"
        MathKind.DOUBLEV -> "‖" to "‖"
        MathKind.ALIGNED -> "" to ""
    }
    if (open.isNotEmpty()) out.add(open, bold = bold, scale = scale, shift = shift)
    node.rows.forEachIndexed { rowIndex, row ->
        if (rowIndex > 0) out.add("; ", scale = scale, shift = shift)
        row.forEachIndexed { cellIndex, cell ->
            if (cellIndex > 0) {
                out.add(
                    text = if (node.kind == MathKind.ALIGNED) " " else ", ",
                    scale = scale,
                    shift = shift
                )
            }
            appendInline(cell, scale, shift, upright, bold, out)
        }
    }
    if (close.isNotEmpty()) out.add(close, bold = bold, scale = scale, shift = shift)
}

/* ------------------------------- 解析器 ------------------------------- */

private enum class Stop { EOF, BRACE, BRACKET, RIGHT, CELL }

private class LatexParser(private val src: String) {
    private var pos = 0
    private var depth = 0
    private var nodes = 0

    fun parseAll(): MathNode? {
        val row = parseList(Stop.EOF) ?: return null
        skipSpaces()
        if (pos != src.length) return null
        return row
    }

    private fun skipSpaces() {
        while (pos < src.length && src[pos].isWhitespace()) pos++
    }

    private fun startsWithAt(text: String): Boolean = src.startsWith(text, pos)

    private fun startsWithCommand(name: String): Boolean {
        val command = "\\$name"
        if (!src.startsWith(command, pos)) return false
        val after = pos + command.length
        return after >= src.length || !isAsciiLetter(src[after])
    }

    private fun isAsciiLetter(ch: Char): Boolean = ch in 'a'..'z' || ch in 'A'..'Z'

    private fun parseList(stop: Stop): MathNode? {
        if (depth >= MAX_DEPTH) return null
        depth++
        val items = ArrayList<MathNode>()
        try {
            while (true) {
                skipSpaces()
                if (pos >= src.length) {
                    if (stop == Stop.EOF) break
                    return null
                }
                val ch = src[pos]
                if (stop == Stop.BRACE && ch == '}') {
                    pos++
                    break
                }
                if (stop == Stop.BRACKET && ch == ']') {
                    pos++
                    break
                }
                if (stop == Stop.RIGHT && startsWithCommand("right")) break
                if (stop == Stop.CELL) {
                    if (ch == '&') break
                    if (startsWithAt("\\\\")) break
                    if (startsWithCommand("end")) break
                }
                if (ch == '}' || ch == ']' || ch == '&') return null
                if (ch == '^' || ch == '_') return null
                if (startsWithAt("\\\\")) return null
                if (startsWithCommand("right") || startsWithCommand("end")) return null
                val atom = parseScriptedAtom() ?: return null
                items.add(atom)
                if (nodes > MAX_NODES) return null
            }
        } finally {
            depth--
        }
        return mergeRow(items)
    }

    private fun mergeRow(items: List<MathNode>): MathNode {
        val flat = ArrayList<MathNode>(items.size)
        fun flatten(node: MathNode) {
            if (node is MathNode.Row) {
                for (child in node.children) flatten(child)
            } else {
                flat.add(node)
            }
        }
        for (item in items) flatten(item)
        val merged = ArrayList<MathNode>(flat.size)
        for (node in flat) {
            val last = merged.lastOrNull()
            if (last is MathNode.Sym && node is MathNode.Sym &&
                last.role == MathRole.ORD && node.role == MathRole.ORD &&
                last.italic == node.italic && last.text.isNotEmpty() && node.text.isNotEmpty()
            ) {
                merged[merged.lastIndex] = MathNode.Sym(last.text + node.text, MathRole.ORD, last.italic)
            } else {
                merged.add(node)
            }
        }
        return when {
            merged.isEmpty() -> MathNode.Row(emptyList())
            merged.size == 1 -> merged[0]
            else -> MathNode.Row(merged)
        }
    }

    private fun parseScriptedAtom(): MathNode? {
        val base = parseAtom() ?: return null
        var sup: MathNode? = null
        var sub: MathNode? = null
        while (true) {
            skipSpaces()
            if (pos >= src.length) break
            // 大运算符后紧跟的 limits / nolimits 只影响上下限位置，吞掉后继续找上下标
            if (startsWithCommand("limits") || startsWithCommand("nolimits")) {
                pos += if (src.startsWith("\\limits", pos)) 7 else 9
                continue
            }
            when (src[pos]) {
                '^' -> {
                    if (sup != null) return null
                    pos++
                    sup = parseScriptArg() ?: return null
                }
                '_' -> {
                    if (sub != null) return null
                    pos++
                    sub = parseScriptArg() ?: return null
                }
                '\'' -> {
                    pos++
                    val prime = MathNode.Sym("′", MathRole.ORD)
                    sup = if (sup == null) prime else MathNode.Row(listOf(sup, prime))
                }
                else -> return if (sup == null && sub == null) {
                    base
                } else {
                    MathNode.Scripted(base, sup, sub)
                }
            }
        }
        return if (sup == null && sub == null) base else MathNode.Scripted(base, sup, sub)
    }

    private fun parseScriptArg(): MathNode? {
        skipSpaces()
        if (pos >= src.length) return null
        return when (src[pos]) {
            '{' -> {
                pos++
                parseList(Stop.BRACE)
            }
            '^', '_', '}', '&' -> null
            else -> parseSingleTokenArg()
        }
    }

    /**
     * 解析未加花括号的单个参数：LaTeX 按单字符取数字（如 `\frac12` 是 1 与 2、`x^12` 是上标 1），
     * 其余交给普通原子解析。
     */
    private fun parseSingleTokenArg(): MathNode? {
        skipSpaces()
        if (pos >= src.length) return null
        if (nodes >= MAX_NODES) return null
        nodes++
        val ch = src[pos]
        if (ch in '0'..'9') {
            pos++
            return MathNode.Sym(ch.toString(), MathRole.ORD)
        }
        return parseAtom()
    }

    private fun parseArg(): MathNode? {
        skipSpaces()
        if (pos >= src.length) return null
        return parseSingleTokenArg()
    }

    private fun parseAtom(): MathNode? {
        skipSpaces()
        if (pos >= src.length) return null
        if (nodes >= MAX_NODES) return null
        nodes++
        val ch = src[pos]
        return when {
            ch == '{' -> {
                pos++
                parseList(Stop.BRACE)
            }
            ch == '\\' -> parseCommand()
            ch in '0'..'9' -> parseNumber()
            ch == '.' && pos + 1 < src.length && src[pos + 1] in '0'..'9' -> parseNumber()
            isAsciiLetter(ch) -> {
                pos++
                MathNode.Sym(ch.toString(), MathRole.ORD, italic = true)
            }
            ch == '+' -> symbol("+", MathRole.BIN)
            ch == '-' -> symbol("−", MathRole.BIN)
            ch == '*' -> symbol("∗", MathRole.BIN)
            ch == '/' -> symbol("/", MathRole.ORD)
            ch == '=' -> symbol("=", MathRole.REL)
            ch == '<' -> symbol("<", MathRole.REL)
            ch == '>' -> symbol(">", MathRole.REL)
            ch == '(' || ch == '[' -> symbol(ch.toString(), MathRole.OPEN)
            ch == ')' || ch == ']' -> symbol(ch.toString(), MathRole.CLOSE)
            ch == ',' || ch == ';' || ch == ':' -> symbol(ch.toString(), MathRole.PUNCT)
            ch == '!' || ch == '|' -> symbol(ch.toString(), MathRole.ORD)
            ch == '\'' -> symbol("′", MathRole.ORD)
            ch == '~' -> {
                pos++
                MathNode.Space(0.25f)
            }
            else -> null
        }
    }

    private fun symbol(text: String, role: MathRole): MathNode {
        pos++
        return MathNode.Sym(text, role)
    }

    private fun parseNumber(): MathNode {
        val start = pos
        var seenDot = false
        while (pos < src.length) {
            val ch = src[pos]
            if (ch in '0'..'9') {
                pos++
                continue
            }
            if (ch == '.' && !seenDot && pos + 1 < src.length && src[pos + 1] in '0'..'9') {
                seenDot = true
                pos++
                continue
            }
            break
        }
        return MathNode.Sym(src.substring(start, pos), MathRole.ORD)
    }

    private fun readCommandName(): String? {
        if (pos >= src.length || src[pos] != '\\') return null
        pos++
        if (pos >= src.length) return null
        val start = pos
        if (isAsciiLetter(src[pos])) {
            while (pos < src.length && isAsciiLetter(src[pos])) pos++
        } else {
            pos++
        }
        return src.substring(start, pos)
    }

    private fun parseCommand(): MathNode? {
        val name = readCommandName() ?: return null
        GREEK[name]?.let { symbol ->
            return MathNode.Sym(symbol, MathRole.ORD, italic = name[0] in 'a'..'z')
        }
        BINARY_OPERATORS[name]?.let { return MathNode.Sym(it, MathRole.BIN) }
        RELATIONS[name]?.let { return MathNode.Sym(it, MathRole.REL) }
        MISCELLANEOUS[name]?.let { return MathNode.Sym(it, MathRole.ORD) }
        if (name in FUNCTIONS) return MathNode.Sym(name, MathRole.ORD)
        BIG_OPERATORS[name]?.let { (text, aboveBelow, scale) ->
            return MathNode.BigOp(text, aboveBelow, scale)
        }
        SPACINGS[name]?.let { return MathNode.Space(it) }
        ESCAPED_SYMBOLS[name]?.let { return MathNode.Sym(it, MathRole.ORD) }
        if (name in NO_OPS) return MathNode.Space(0f)
        return when (name) {
            "frac", "dfrac", "tfrac" -> {
                val num = parseArg() ?: return null
                val den = parseArg() ?: return null
                MathNode.Frac(num, den)
            }
            "sqrt" -> {
                skipSpaces()
                val index = if (pos < src.length && src[pos] == '[') {
                    pos++
                    parseList(Stop.BRACKET) ?: return null
                } else {
                    null
                }
                val body = parseArg() ?: return null
                MathNode.Sqrt(index, body)
            }
            "text", "textrm", "mbox" -> {
                val text = parseTextGroup() ?: return null
                MathNode.TextLit(text)
            }
            "textbf" -> {
                val text = parseTextGroup() ?: return null
                MathNode.Bold(MathNode.TextLit(text))
            }
            "operatorname" -> {
                val text = parseTextGroup() ?: return null
                MathNode.TextLit(text)
            }
            "mathrm" -> {
                val body = parseArg() ?: return null
                MathNode.Upright(body)
            }
            "mathbf", "boldsymbol" -> {
                val body = parseArg() ?: return null
                MathNode.Bold(body)
            }
            "mathit" -> parseArg()
            "mathbb" -> {
                val body = parseArg() ?: return null
                doubleStruck(body) ?: return null
            }
            "left" -> parseLeftRight()
            "begin" -> {
                val envName = parseEnvName() ?: return null
                val kind = ENVIRONMENTS[envName] ?: return null
                parseEnvironment(envName, kind)
            }
            else -> null
        }
    }

    private fun parseTextGroup(): String? {
        skipSpaces()
        if (pos >= src.length || src[pos] != '{') return null
        pos++
        val sb = StringBuilder()
        var level = 1
        while (pos < src.length) {
            val ch = src[pos]
            when {
                ch == '\\' -> {
                    if (pos + 1 >= src.length) return null
                    val next = src[pos + 1]
                    when (next) {
                        '{', '}', '%', '$', '&', '_', '#', '\\' -> {
                            sb.append(next)
                            pos += 2
                        }
                        ' ' -> {
                            sb.append(' ')
                            pos += 2
                        }
                        else -> return null
                    }
                }
                ch == '{' -> {
                    level++
                    sb.append(ch)
                    pos++
                }
                ch == '}' -> {
                    level--
                    if (level == 0) {
                        pos++
                        return sb.toString()
                    }
                    sb.append(ch)
                    pos++
                }
                else -> {
                    sb.append(ch)
                    pos++
                }
            }
        }
        return null
    }

    private fun parseEnvName(): String? {
        skipSpaces()
        if (pos >= src.length || src[pos] != '{') return null
        val close = src.indexOf('}', pos + 1)
        if (close <= pos + 1) return null
        val name = src.substring(pos + 1, close)
        if (name.isEmpty() || name.any { !(isAsciiLetter(it) || it == '*') }) return null
        pos = close + 1
        return name
    }

    private fun parseEnvironment(name: String, kind: MathKind): MathNode? {
        val rows = ArrayList<ArrayList<MathNode>>()
        var current = ArrayList<MathNode>()
        while (true) {
            val cell = parseList(Stop.CELL) ?: return null
            current.add(cell)
            skipSpaces()
            if (pos >= src.length) return null
            if (src[pos] == '&') {
                pos++
                continue
            }
            if (startsWithAt("\\\\")) {
                pos += 2
                rows.add(current)
                current = ArrayList()
                continue
            }
            if (startsWithCommand("end")) break
            return null
        }
        rows.add(current)
        pos += "\\end".length
        val endName = parseEnvName() ?: return null
        if (endName != name) return null
        // 末尾多余的 \\ 会带出一个空行，不计入矩阵
        while (rows.size > 1 && rows.last().all { isEmptyNode(it) }) {
            rows.removeAt(rows.size - 1)
        }
        if (rows.isEmpty() || rows.size > 32) return null
        var cols = 0
        for (row in rows) cols = maxOf(cols, row.size)
        if (cols == 0 || cols > 16) return null
        val normalized = rows.map { row ->
            List(cols) { index -> row.getOrElse(index) { MathNode.Row(emptyList()) } }
        }
        return MathNode.Matrix(kind, normalized)
    }

    private fun isEmptyNode(node: MathNode): Boolean =
        node is MathNode.Row && node.children.isEmpty()

    private fun parseLeftRight(): MathNode? {
        val open = parseDelimiter() ?: return null
        val body = parseList(Stop.RIGHT) ?: return null
        if (!startsWithCommand("right")) return null
        pos += "\\right".length
        val close = parseDelimiter() ?: return null
        return MathNode.Delim(open, close, body)
    }

    private fun parseDelimiter(): String? {
        skipSpaces()
        if (pos >= src.length) return null
        val ch = src[pos]
        if (ch != '\\') {
            if (ch == '(' || ch == ')' || ch == '[' || ch == ']' || ch == '|' || ch == '.') {
                pos++
                return if (ch == '.') "" else ch.toString()
            }
            return null
        }
        pos++
        if (pos >= src.length) return null
        val start = pos
        if (isAsciiLetter(src[pos])) {
            while (pos < src.length && isAsciiLetter(src[pos])) pos++
        } else {
            pos++
        }
        return when (val name = src.substring(start, pos)) {
            "{" -> "{"
            "}" -> "}"
            "|" -> "‖"
            "langle" -> "⟨"
            "rangle" -> "⟩"
            "lvert", "rvert" -> "|"
            "lVert", "rVert" -> "‖"
            "lfloor" -> "⌊"
            "rfloor" -> "⌋"
            "lceil" -> "⌈"
            "rceil" -> "⌉"
            else -> null
        }
    }

    private fun doubleStruck(body: MathNode): MathNode? {
        val letters = ArrayList<Char>()
        fun collect(node: MathNode): Boolean = when (node) {
            is MathNode.Sym -> {
                if (node.text.length != 1) return false
                letters.add(node.text[0])
                true
            }
            is MathNode.Row -> node.children.all { collect(it) }
            else -> false
        }
        if (!collect(body) || letters.isEmpty() || letters.size > 4) return null
        val mapped = StringBuilder()
        for (ch in letters) {
            val glyph = DOUBLE_STRUCK[ch] ?: return null
            mapped.append(glyph)
        }
        return MathNode.Sym(mapped.toString(), MathRole.ORD, italic = false)
    }
}

