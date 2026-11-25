package com.zmf.agent.uikit.markdown

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 增量解析等价性：以本文件底部冻结的旧实现（整串解析）为基准，
 * 对每个流式截断点逐字段核对块序列，两档 keepBlankLines 都覆盖。
 *
 * 覆盖点：未闭合围栏、表格续行与前半截分隔行、列表缩进、行内代码与链接、
 * 引用块续行、空行去重、行尾空白、CRLF、非前缀改写（状态重置）。
 */
class MarkdownParseEquivalenceTest {

    @Test
    fun baselineCorpusMatchesAtEveryPrefix() {
        assertEveryPrefix("baseline", BASELINE)
    }

    @Test
    fun unclosedFenceMatchesAtEveryPrefix() {
        assertEveryPrefix("fence", UNCLOSED_FENCE)
    }

    @Test
    fun tableStreamingMatchesAtEveryPrefix() {
        assertEveryPrefix("table", TABLE_STREAMING)
    }

    @Test
    fun nestedListMatchesAtEveryPrefix() {
        assertEveryPrefix("list", NESTED_LIST)
    }

    @Test
    fun inlineMarkersMatchAtEveryPrefix() {
        assertEveryPrefix("inline", INLINE)
    }

    @Test
    fun quoteMatchesAtEveryPrefix() {
        assertEveryPrefix("quote", QUOTE)
    }

    @Test
    fun blankLineDedupMatchesAtEveryPrefix() {
        assertEveryPrefix("blanks", BLANKS)
    }

    @Test
    fun crlfMatchesAtEveryPrefix() {
        assertEveryPrefix("crlf", CRLF)
    }

    @Test
    fun trailingWhitespaceMatchesAtEveryPrefix() {
        assertEveryPrefix("spaces", TRAILING_SPACES)
    }

    @Test
    fun nonPrefixRewriteFallsBackToFullParse() {
        val parser = MarkdownParser()
        parser.parse("第一段\n\n- 列表项", false)
        val replaced = "# 改写后的标题\n\n| a | b |\n| - | - |\n| 1 | 2 |"
        assertEquals(legacyParseMarkdown(replaced, false), parser.parse(replaced, false))
        val shortened = "第一段"
        assertEquals(legacyParseMarkdown(shortened, false), parser.parse(shortened, false))
    }

    @Test
    fun modesDoNotLeakIntoEachOther() {
        val parser = MarkdownParser()
        for (cut in 0..BLANKS.length) {
            val prefix = BLANKS.substring(0, cut)
            assertEquals(legacyParseMarkdown(prefix, false), parser.parse(prefix, false))
            assertEquals(legacyParseMarkdown(prefix, true), parser.parse(prefix, true))
        }
    }

    private fun assertEveryPrefix(name: String, text: String) {
        for (keepBlank in listOf(false, true)) {
            val parser = MarkdownParser()
            for (cut in 0..text.length) {
                val prefix = text.substring(0, cut)
                assertEquals(
                    "$name keepBlank=$keepBlank cut=$cut",
                    legacyParseMarkdown(prefix, keepBlank),
                    parser.parse(prefix, keepBlank)
                )
            }
        }
    }

    private companion object {
        val BASELINE = """
# 第九批解析基线语料

这是一段用于衡量流式 Markdown 解析开销的正文，长度超过一千二百字。段落中包含 **加粗**、*斜体*、`行内代码` 与 [链接](https://example.com/docs?page=9&tab=parse)，用来覆盖行内解析与链接识别的分支。为了贴近真实回复，这里还会出现裸链接 https://example.com/bare/path?x=1 以及句末标点，验证链接尾巴的截断规则。段落继续补充说明：流式输出每一帧都会追加若干字符，若解析以整串文本为键，则每次追加都会导致整段重新切分，长回复越到后面越慢。

## 列表与嵌套

- 第一层条目，包含 `code` 与 **强调**，还有 *斜体* 和 [行内链接](https://example.com/item/1)
- 第一层条目之二，文字略长，用来模拟真实列表项的宽度
  - 第二层条目，用来验证缩进折算
    - 第三层条目，缩进最多折算到三层
- 回到第一层，确认层级回退正常

1. 有序列表第一项
2. 有序列表第二项，包含 [链接](https://example.com/ordered)
3. 有序列表第三项，包含 `行内代码`
4. 有序列表第四项

## 表格

| 阶段 | 输入 | 判据 | 备注 |
| :--- | :---: | ---: | --- |
| 基线 | 全长文本 | 耗时中位 | 旧实现每帧全量重解析 |
| 实现 | 稳定块边界 | 块序列相等 | 未闭合块只解析尾部 |
| 验收 | 每个截断点 | 逐字段相等 | 两档 keepBlankLines |
| 回归 | 真实回复 | 帧耗时 | 长回复不再随长度线性变慢 |

## 代码块

```kotlin
/**
 * 增量解析需要复用已闭合块。
 */
fun parseIncrementally(source: String, keepBlankLines: Boolean): List<MdBlock> {
    val blocks = parseMarkdown(source, keepBlankLines)
    return blocks.filterNot { it is MdBlock.Blank }
}
```

> 引用块：连续的行会合并成一段，左侧加一条竖线。
> 第二行引用，用来验证多行合并。

---

结尾段落：流式输出会在任意字符处截断，因此每一个前缀都必须能独立解析，不允许依赖后续文本。截断点可能落在标记内部，例如半个加粗标记或单个反引号，此时一律按字面输出，不抛异常也不吞字符。这一段继续补充长度，使整篇语料超过一千二百字，便于比较不同实现的总耗时与单帧耗时分布。再补一句：表格行结束、围栏代码闭合、空行分段，这三类都是稳定块边界，可作复用点。最后再写几句：同一段文本在 keepBlankLines 关闭与开启两档下块序列不同，量测与等价性核对都必须分别覆盖，不能只测默认档。
        """.trimIndent()

        val UNCLOSED_FENCE = """
说明段落。

```python
def f(x):
    return x + 1

## 这行还在代码块里

| 表格 | 也吞进去 |
""".trimIndent()

        val TABLE_STREAMING = """
| 左 | 中 | 右 |
| :-- | :-: | --: |
| 1 | 2 | 3 |
| 4 | 5 | 6 |

表后段落。

| 单列表 |
|---|
| 只有一列 |
| 第二行 |
""".trimIndent()

        val NESTED_LIST = """
- 一级
  - 二级
    - 三级
      - 四级（折算到三层）
- 回到一级

1. 有序一
   1. 有序二
      - 混合
2. 有序三
""".trimIndent()

        val INLINE = """
行内 `code` 与 **粗体**、*斜体*、__双下划线__ 混排，另有 [链接](https://example.com/a?b=1&c=2) 与裸址 https://example.com/x。句末标点不并入地址：见 https://example.com/y。还有未配对的 ** 与单个 ` 与 ~~~ 字面。
""".trimIndent()

        val QUOTE = """
正文。

> 第一行引用
> 第二行引用
> 第三行

> 新的引用

结束。
""".trimIndent()

        val BLANKS = """
标题

正文一


正文二



- 列表

""".trimIndent()

        val CRLF = "# 标题\r\n\r\n正文 **粗**\r\n\r\n| a | b |\r\n| - | - |\r\n| 1 | 2 |\r\n"

        val TRAILING_SPACES = "标题行   \n\n正文后带空格   \n| a | b |   \n| --- | --- |   \n| 1 | 2 |   \n"
    }
}

/* ------------------------- 旧实现（冻结基准，勿改） ------------------------- */

private val BULLET_REGEX = Regex("^(\\s*)[-*+]\\s+(.*)${'$'}")
private val ORDERED_REGEX = Regex("^(\\s*)(\\d{1,3})[.)]\\s+(.*)${'$'}")
private val HEADING_REGEX = Regex("^(#{1,3})\\s+(.*)${'$'}")
private val DIVIDER_REGEX = Regex("^([-*_])\\1{2,}${'$'}")

private const val MAX_TABLE_ROWS = 200

private fun legacyParseMarkdown(source: String, keepBlankLines: Boolean): List<MdBlock> {
    if (source.isEmpty()) return emptyList()
    val lines = source.replace("\r\n", "\n").replace('\r', '\n').split('\n')
    val blocks = ArrayList<MdBlock>(lines.size)
    var i = 0
    while (i < lines.size) {
        val raw = lines[i]
        val trimmed = raw.trim()

        val fence = when {
            trimmed.startsWith("```") -> "```"
            trimmed.startsWith("~~~") -> "~~~"
            else -> null
        }
        if (fence != null) {
            val lang = trimmed.removePrefix(fence).trim()
            val body = StringBuilder()
            var closed = false
            var j = i + 1
            while (j < lines.size) {
                val candidate = lines[j].trim()
                if (candidate.startsWith(fence) && candidate.removePrefix(fence).trim().isEmpty()) {
                    closed = true
                    break
                }
                if (body.isNotEmpty()) body.append('\n')
                body.append(lines[j].replace("\t", "    ").trimEnd())
                j++
            }
            blocks.add(MdBlock.Code(trimBlankEdges(body.toString()), lang))
            i = if (closed) j + 1 else lines.size
            continue
        }

        if (trimmed.isEmpty()) {
            if (keepBlankLines && blocks.isNotEmpty() && blocks.last() !is MdBlock.Blank) {
                blocks.add(MdBlock.Blank)
            }
            i++
            continue
        }

        val heading = HEADING_REGEX.matchEntire(trimmed)
        if (heading != null) {
            blocks.add(MdBlock.Heading(heading.groupValues[1].length, heading.groupValues[2].trim()))
            i++
            continue
        }

        if (DIVIDER_REGEX.matches(trimmed)) {
            blocks.add(MdBlock.Divider)
            i++
            continue
        }

        if (isTableRow(raw)) {
            val header = splitTableRow(raw)
            val aligns = if (i + 1 < lines.size) parseTableAligns(splitTableRow(lines[i + 1])) else null
            if (aligns != null && aligns.size == header.size) {
                val rows = ArrayList<List<String>>(8)
                var j = i + 2
                while (j < lines.size && rows.size < MAX_TABLE_ROWS &&
                    isTableRow(lines[j]) && !isFenceLine(lines[j])
                ) {
                    val cells = splitTableRow(lines[j])
                    rows.add(List(header.size) { index -> cells.getOrElse(index) { "" } })
                    j++
                }
                blocks.add(MdBlock.Table(header, aligns, rows))
                i = j
                continue
            }
        }

        val bullet = BULLET_REGEX.matchEntire(raw)
        if (bullet != null) {
            blocks.add(
                MdBlock.ListItem(
                    marker = "• ",
                    content = bullet.groupValues[2].trim(),
                    indent = indentLevelOf(bullet.groupValues[1])
                )
            )
            i++
            continue
        }

        val ordered = ORDERED_REGEX.matchEntire(raw)
        if (ordered != null) {
            blocks.add(
                MdBlock.ListItem(
                    marker = ordered.groupValues[2] + ". ",
                    content = ordered.groupValues[3].trim(),
                    indent = indentLevelOf(ordered.groupValues[1])
                )
            )
            i++
            continue
        }

        if (trimmed.startsWith(">")) {
            val body = StringBuilder()
            var j = i
            while (j < lines.size && lines[j].trim().startsWith(">")) {
                if (body.isNotEmpty()) body.append('\n')
                body.append(lines[j].trim().removePrefix(">").removePrefix(" ").trimEnd())
                j++
            }
            blocks.add(MdBlock.Quote(body.toString().trim()))
            i = j
            continue
        }

        blocks.add(MdBlock.Paragraph(trimmed))
        i++
    }
    return blocks
}

private fun isTableRow(line: String): Boolean {
    val text = line.trim()
    if (text.isEmpty()) return false
    var index = 0
    while (index < text.length) {
        val ch = text[index]
        if (ch == '\\') {
            index += 2
            continue
        }
        if (ch == '|') return true
        index++
    }
    return false
}

private fun isFenceLine(line: String): Boolean {
    val text = line.trim()
    return text.startsWith("```") || text.startsWith("~~~")
}

private fun splitTableRow(line: String): List<String> {
    var text = line.trim()
    if (text.startsWith("|")) text = text.substring(1)
    if (text.endsWith("|") && !text.endsWith("\\|")) text = text.dropLast(1)
    val cells = ArrayList<String>(4)
    val cell = StringBuilder()
    var index = 0
    while (index < text.length) {
        val ch = text[index]
        if (ch == '\\' && index + 1 < text.length && text[index + 1] == '|') {
            cell.append('|')
            index += 2
            continue
        }
        if (ch == '|') {
            cells.add(cell.toString().trim())
            cell.setLength(0)
            index++
            continue
        }
        cell.append(ch)
        index++
    }
    cells.add(cell.toString().trim())
    return cells
}

private fun parseTableAligns(cells: List<String>): List<MdAlign>? {
    if (cells.isEmpty()) return null
    val aligns = ArrayList<MdAlign>(cells.size)
    for (raw in cells) {
        var text = raw.trim()
        val left = text.startsWith(":")
        val right = text.endsWith(":") && text.length > 1
        if (left) text = text.substring(1)
        if (right) text = text.dropLast(1)
        if (text.isEmpty() || text.any { it != '-' }) return null
        aligns.add(
            when {
                left && right -> MdAlign.CENTER
                right -> MdAlign.END
                else -> MdAlign.START
            }
        )
    }
    return aligns
}

private fun indentLevelOf(leading: String): Int {
    val spaces = leading.length
    if (spaces <= 0) return 0
    return (spaces / 2).coerceIn(0, 3)
}

private fun trimBlankEdges(code: String): String {
    if (code.isEmpty()) return code
    val lines = code.split('\n')
    var start = 0
    var end = lines.lastIndex
    while (start <= end && lines[start].isBlank()) start++
    while (end >= start && lines[end].isBlank()) end--
    if (start > end) return ""
    return lines.subList(start, end + 1).joinToString("\n")
}
