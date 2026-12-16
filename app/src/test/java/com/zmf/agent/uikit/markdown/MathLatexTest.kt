package com.zmf.agent.uikit.markdown

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 数学公式解析与渲染的纯 JVM 单测。
 *
 * 覆盖：语义树（分式、根号、上下标、希腊字母、积分与求和、矩阵、多行对齐、文本与正体、
 * 定界符）、行内线性文本与基线偏移、未知命令与畸形输入的原文回退、货币 `$` 不误判、
 * 转义、代码块与行内代码排除、块级公式识别与流式未闭合不崩溃。
 */
class MathLatexTest {

    private fun inline(raw: String): AnnotatedString =
        inlineAnnotated(raw, 15.sp, Color(0x14000000), Color(0xFF4176E6))

    private fun inlineText(raw: String): String = inline(raw).text

    private fun runsText(source: String): String {
        val node = MathLatex.parse(source)
        assertNotNull("应能解析：$source", node)
        return renderInlineMath(node!!).joinToString("") { it.text }
    }

    @Test
    fun fractionParsesToTreeAndLinearText() {
        val node = MathLatex.parse("\\frac{a}{b}")
        assertTrue(node is MathNode.Frac)
        val frac = node as MathNode.Frac
        assertEquals("a", (frac.num as MathNode.Sym).text)
        assertEquals("b", (frac.den as MathNode.Sym).text)
        assertEquals("a/b", runsText("\\frac{a}{b}"))
        assertEquals("(a+b)/c", runsText("\\frac{a+b}{c}"))
        assertEquals("1/(x−1)", runsText("\\frac{1}{x-1}"))
        assertEquals("1/2", runsText("\\dfrac12"))
    }

    @Test
    fun sqrtParsesWithOptionalIndex() {
        val plain = MathLatex.parse("\\sqrt{x}") as MathNode.Sqrt
        assertNull(plain.index)
        assertEquals("√x", runsText("\\sqrt{x}"))
        assertEquals("√(x+1)", runsText("\\sqrt{x+1}"))

        val indexed = MathLatex.parse("\\sqrt[3]{x+1}") as MathNode.Sqrt
        assertNotNull(indexed.index)
        assertEquals("3", (indexed.index as MathNode.Sym).text)
        val runs = renderInlineMath(MathLatex.parse("\\sqrt[3]{x+1}")!!)
        assertEquals("3√(x+1)", runs.joinToString("") { it.text })
        val indexRun = runs.first()
        assertTrue(indexRun.scale < 1f)
        assertTrue(indexRun.shiftEm > 0f)
    }

    @Test
    fun scriptsCarryBaselineShift() {
        val squared = MathLatex.parse("x^2") as MathNode.Scripted
        assertNull(squared.sub)
        assertEquals("2", (squared.sup as MathNode.Sym).text)
        assertEquals("x2", runsText("x^2"))

        val subOnly = MathLatex.parse("x_i") as MathNode.Scripted
        assertNull(subOnly.sup)
        assertEquals("xi", runsText("x_i"))

        val both = MathLatex.parse("x_i^2") as MathNode.Scripted
        assertNotNull(both.sub)
        assertNotNull(both.sup)
        val runs = renderInlineMath(both)
        assertEquals("xi2", runs.joinToString("") { it.text })
        val subRun = runs.first { it.text == "i" }
        val supRun = runs.first { it.text == "2" }
        assertTrue(subRun.shiftEm < 0f)
        assertTrue(supRun.shiftEm > 0f)
        assertTrue(subRun.scale < 1f && supRun.scale < 1f)
    }

    @Test
    fun greekLettersAndSymbols() {
        assertEquals("αβπ", runsText("\\alpha\\beta\\pi"))
        val upper = MathLatex.parse("\\Gamma") as MathNode.Sym
        assertEquals("Γ", upper.text)
        assertFalse(upper.italic)

        val symbols = runsText("a\\times b\\cdot c\\pm d\\mp e")
        assertTrue(symbols.contains("×"))
        assertTrue(symbols.contains("·"))
        assertTrue(symbols.contains("±"))
        assertTrue(symbols.contains("∓"))

        val relations = runsText("a\\le b\\ge c\\ne d\\to e\\approx f\\equiv g")
        assertTrue(relations.contains("≤"))
        assertTrue(relations.contains("≥"))
        assertTrue(relations.contains("≠"))
        assertTrue(relations.contains("→"))
        assertTrue(relations.contains("≈"))
        assertTrue(relations.contains("≡"))

        val misc = runsText("\\infty\\partial\\nabla\\dots\\cdots\\checkmark")
        assertEquals("∞∂∇…⋯✓", misc)
    }

    private fun firstAtom(node: MathNode): MathNode =
        if (node is MathNode.Row && node.children.isNotEmpty()) node.children[0] else node

    @Test
    fun integralsSumsAndProducts() {
        val integral = firstAtom(MathLatex.parse("\\int_0^1 x \\, dx")!!) as MathNode.Scripted
        val intBase = integral.base as MathNode.BigOp
        assertEquals("∫", intBase.text)
        assertFalse(intBase.aboveBelow)
        assertEquals("0", (integral.sub as MathNode.Sym).text)
        assertEquals("1", (integral.sup as MathNode.Sym).text)
        val runs = renderInlineMath(integral)
        assertTrue(runs.first().text.startsWith("∫"))

        val sum = firstAtom(MathLatex.parse("\\sum_{i=1}^{n} i")!!) as MathNode.Scripted
        val sumBase = sum.base as MathNode.BigOp
        assertEquals("∑", sumBase.text)
        assertTrue(sumBase.aboveBelow)
        assertEquals("∑", rendersFirstChar("\\sum_{i=1}^{n} i"))
        assertTrue(runsText("\\sum_{i=1}^{n} i").contains("n"))

        val prod = firstAtom(MathLatex.parse("\\prod_{k=1}^{m} k")!!) as MathNode.Scripted
        assertEquals("∏", (prod.base as MathNode.BigOp).text)
        assertEquals("∮", (MathLatex.parse("\\oint") as MathNode.BigOp).text)

        val sub = sum.sub as MathNode.Row
        assertNotNull(sub)
    }

    private fun rendersFirstChar(source: String): String =
        renderInlineMath(MathLatex.parse(source)!!).first().text

    @Test
    fun matricesAndAlignedEnvironments() {
        val pmatrix = MathLatex.parse("\\begin{pmatrix} a & b \\\\ c & d \\end{pmatrix}") as MathNode.Matrix
        assertEquals(MathKind.PMATRIX, pmatrix.kind)
        assertEquals(2, pmatrix.rows.size)
        assertEquals(2, pmatrix.rows[0].size)
        assertEquals("a", (pmatrix.rows[0][0] as MathNode.Sym).text)
        assertEquals("d", (pmatrix.rows[1][1] as MathNode.Sym).text)
        assertEquals("(a, b; c, d)", runsText("\\begin{pmatrix} a & b \\\\ c & d \\end{pmatrix}"))

        assertEquals(MathKind.BMATRIX, (MathLatex.parse("\\begin{bmatrix} 1 & 0 \\\\ 0 & 1 \\end{bmatrix}") as MathNode.Matrix).kind)
        assertEquals(MathKind.VMATRIX, (MathLatex.parse("\\begin{vmatrix} x \\\\ y \\end{vmatrix}") as MathNode.Matrix).kind)
        assertEquals(
            "|x; y|",
            runsText("\\begin{vmatrix} x \\\\ y \\end{vmatrix}")
        )

        val aligned = MathLatex.parse("\\begin{aligned} x &= 1 \\\\ y &= 2 \\end{aligned}") as MathNode.Matrix
        assertEquals(MathKind.ALIGNED, aligned.kind)
        assertEquals(2, aligned.rows.size)
        assertEquals(2, aligned.rows[0].size)
        assertTrue(runsText("\\begin{aligned} x &= 1 \\\\ y &= 2 \\end{aligned}").contains(";"))

        // 单行矩阵与末尾多余换行不产生空行
        val single = MathLatex.parse("\\begin{bmatrix} a & b \\end{bmatrix}") as MathNode.Matrix
        assertEquals(1, single.rows.size)
        val trailing = MathLatex.parse("\\begin{pmatrix} a \\\\ b \\\\ \\end{pmatrix}") as MathNode.Matrix
        assertEquals(2, trailing.rows.size)
    }

    @Test
    fun textAndUprightCommands() {
        val mixed = MathLatex.parse("\\text{if } x > 0")!!
        assertEquals("if x>0", renderInlineMath(mixed).joinToString("") { it.text })
        val runs = renderInlineMath(mixed)
        val textRun = runs.first { it.text.startsWith("if") }
        assertFalse(textRun.italic)

        val upright = MathLatex.parse("\\mathrm{dx}")!!
        val uprightRuns = renderInlineMath(upright)
        assertEquals("dx", uprightRuns.joinToString("") { it.text })
        assertTrue(uprightRuns.all { !it.italic })

        val variable = MathLatex.parse("dx")!!
        assertTrue(renderInlineMath(variable).all { it.italic })

        val check = MathLatex.parse("\\checkmark") as MathNode.Sym
        assertEquals("✓", check.text)
        assertFalse(check.italic)

        assertEquals("R", renderInlineMath(MathLatex.parse("\\mathbb{R}")!!).joinToString("") { it.text }
            .let { if (it == "ℝ") "R" else it })
    }

    @Test
    fun leftRightDelimitersPair() {
        val delim = MathLatex.parse("\\left( \\frac{a}{b} \\right)") as MathNode.Delim
        assertEquals("(", delim.open)
        assertEquals(")", delim.close)
        assertTrue(delim.body is MathNode.Frac)
        assertEquals("(a/b)", runsText("\\left( \\frac{a}{b} \\right)"))

        val brace = MathLatex.parse("\\left\\{ x \\right\\}") as MathNode.Delim
        assertEquals("{", brace.open)
        assertEquals("}", brace.close)

        val invisible = MathLatex.parse("\\left. x \\right|") as MathNode.Delim
        assertEquals("", invisible.open)
        assertEquals("|", invisible.close)

        // 未配对的 \left 回退为 null
        assertNull(MathLatex.parse("\\left( x"))
        assertNull(MathLatex.parse("\\left( x \\right"))
    }

    @Test
    fun malformedOrUnknownInputReturnsNullWithoutThrowing() {
        assertNull(MathLatex.parse(""))
        assertNull(MathLatex.parse("   "))
        assertNull(MathLatex.parse("\\unknowncommand{x}"))
        assertNull(MathLatex.parse("\\frac{1}"))
        assertNull(MathLatex.parse("\\frac"))
        assertNull(MathLatex.parse("{a"))
        assertNull(MathLatex.parse("a}"))
        assertNull(MathLatex.parse("x^"))
        assertNull(MathLatex.parse("x_"))
        assertNull(MathLatex.parse("^2"))
        assertNull(MathLatex.parse("}"))
        assertNull(MathLatex.parse("\\sqrt[3{x}"))
        assertNull(MathLatex.parse("\\begin{pmatrix} a & b"))
        assertNull(MathLatex.parse("\\begin{unknown} a \\end{unknown}"))
        assertNull(MathLatex.parse("\\begin{pmatrix} a \\end{bmatrix}"))
        assertNull(MathLatex.parse("\\end{pmatrix}"))
        assertNull(MathLatex.parse("a & b"))
        assertNull(MathLatex.parse("a \\\\ b"))
        // 病态输入不抛异常
        assertNull(MathLatex.parse("{".repeat(200) + "x" + "}".repeat(200)))
        assertNull(MathLatex.parse("\\frac{".repeat(80) + "x"))
        assertNull(MathLatex.parse("x".repeat(6000)))
        MathLatex.parse("\\sqrt{".repeat(40) + "x" + "}".repeat(40))
    }

    @Test
    fun inlineMathRendersWithinTextAndIsItalic() {
        val parsed = inline("能量 \$E=mc^2\$ 与 \$x_1\$")
        assertEquals("能量 E=mc2 与 x1", parsed.text)
        val italic = parsed.spanStyles.filter { it.item.fontStyle == FontStyle.Italic }
        assertTrue(italic.isNotEmpty())
        val shifted = parsed.spanStyles.filter { it.item.baselineShift != null }
        assertTrue(shifted.isNotEmpty())
        assertTrue(shifted.any { it.item.baselineShift!!.multiplier > 0f })
        assertTrue(shifted.any { it.item.baselineShift!!.multiplier < 0f })
    }

    @Test
    fun inlineParenAndBracketDelimiters() {
        assertEquals("E=mc2", inlineText("能量 \\(E=mc^2\\) 结束").substringAfter("能量 ").substringBefore(" 结束"))
        assertEquals("公式 x2 结束", inlineText("公式 \\(x^2\\) 结束"))
        assertEquals("公式 a+b 结束", inlineText("公式 \\[a+b\\] 结束"))
        assertEquals("公式 x2 结束", inlineText("公式 \$x^2\$ 结束"))
    }

    @Test
    fun currencyDollarsAreNotTreatedAsMath() {
        assertEquals("价格 \$5 与 \$200", inlineText("价格 \$5 与 \$200"))
        assertEquals("\$100", inlineText("\$100"))
        assertEquals("\$100-\$200", inlineText("\$100-\$200"))
        assertEquals("付 \$5", inlineText("付 \\\$5"))
        assertEquals("\$x \$", inlineText("\$x \$"))
        assertEquals("\$ x\$", inlineText("\$ x\$"))
        assertEquals("\$x\$2", inlineText("\$x\$2"))
        assertEquals("costs \$5 and \$6 each", inlineText("costs \$5 and \$6 each"))
        assertEquals("范围 \$10~\$20", inlineText("范围 \$10~\$20"))
    }

    @Test
    fun escapedBackslashesStayLiteral() {
        assertEquals("\\(x", inlineText("\\\\(x"))
        assertEquals("\\[x]", inlineText("\\\\[x]"))
        assertEquals("\\)", inlineText("\\\\)"))
        assertEquals("\$x\$", inlineText("\\\$x\\\$"))
        // 不成对的 \( 与 \[ 保留原文
        assertEquals("\\(x", inlineText("\\(x"))
        assertEquals("\\[x", inlineText("\\[x"))
    }

    @Test
    fun invalidInlineMathFallsBackToLiteral() {
        assertEquals("\$\\unknowncmd\$", inlineText("\$\\unknowncmd\$"))
        assertEquals("\$x^", inlineText("\$x^"))
        assertEquals("\\(\\unknowncmd\\)", inlineText("\\(\\unknowncmd\\)"))
        assertEquals("\\(x^", inlineText("\\(x^"))
        assertEquals("前 \$\\frac{1}\$ 后", inlineText("前 \$\\frac{1}\$ 后"))
    }

    @Test
    fun codeDoesNotRenderMath() {
        // 围栏代码块（含未闭合）原样保留
        val fenced = parseMarkdown("```\n\$x^2\$ 与 \$\$\\frac{1}{2}\$\$\n```", false)
        assertEquals(1, fenced.size)
        val code = fenced[0] as MdBlock.Code
        assertEquals("\$x^2\$ 与 \$\$\\frac{1}{2}\$\$", code.code)

        val unclosed = parseMarkdown("~~~\n\$\$x\$\$", false)
        assertEquals(1, unclosed.size)
        assertEquals("\$\$x\$\$", (unclosed[0] as MdBlock.Code).code)

        // 行内代码原样保留且不出现公式样式
        val inlineCode = inline("代码 `\$x^2\$` 结束")
        assertEquals("代码 \$x^2\$ 结束", inlineCode.text)
        assertTrue(inlineCode.spanStyles.none { it.item.baselineShift != null })
        assertEquals("代码 \\(x\\) 结束", inlineText("代码 `\\(x\\)` 结束"))
    }

    @Test
    fun blockMathIsRecognized() {
        val single = parseMarkdown("\$\$\\frac{1}{2}\$\$", false)
        assertEquals(1, single.size)
        val singleBlock = single[0] as MdBlock.Paragraph
        assertTrue(singleBlock.math)
        assertEquals("\\frac{1}{2}", singleBlock.content)

        val multiline = parseMarkdown("前文\n\n\$\$\n\\begin{pmatrix} a & b \\\\ c & d \\end{pmatrix}\n\$\$\n\n后文", false)
        assertEquals(3, multiline.size)
        assertEquals(MdBlock.Paragraph("前文"), multiline[0])
        val mathBlock = multiline[1] as MdBlock.Paragraph
        assertTrue(mathBlock.math)
        assertTrue(mathBlock.content.contains("\\begin{pmatrix}"))
        assertEquals(MdBlock.Paragraph("后文"), multiline[2])

        val bracket = parseMarkdown("\\[ a^2 + b^2 = c^2 \\]", false)
        assertEquals(1, bracket.size)
        val bracketBlock = bracket[0] as MdBlock.Paragraph
        assertTrue(bracketBlock.math)
        assertEquals("a^2 + b^2 = c^2", bracketBlock.content)

        val bracketMulti = parseMarkdown("\\[\n\\sum_{i=1}^{n} i\n\\]", false)
        assertEquals(1, bracketMulti.size)
        assertTrue((bracketMulti[0] as MdBlock.Paragraph).math)
    }

    @Test
    fun displayMathInsideParagraphSplitsIntoBlocks() {
        val split = parseMarkdown("前 \$\$x^2\$\$ 后", false)
        assertEquals(3, split.size)
        assertEquals(MdBlock.Paragraph("前"), split[0])
        val math = split[1] as MdBlock.Paragraph
        assertTrue(math.math)
        assertEquals("x^2", math.content)
        assertEquals(MdBlock.Paragraph("后"), split[2])

        val splitBracket = parseMarkdown("前 \\[x+1\\] 后", false)
        assertEquals(3, splitBracket.size)
        assertTrue((splitBracket[1] as MdBlock.Paragraph).math)
        assertEquals("x+1", (splitBracket[1] as MdBlock.Paragraph).content)

        // 不可解析的行内块级公式保留原文，不拆分
        val invalid = parseMarkdown("前 \$\$\\unknowncmd\$\$ 后", false)
        assertEquals(1, invalid.size)
        assertEquals("前 \$\$\\unknowncmd\$\$ 后", (invalid[0] as MdBlock.Paragraph).content)
    }

    @Test
    fun unclosedAndInvalidBlockMathFallsBackToVerbatim() {
        val unclosed = parseMarkdown("\$\$\n\\frac{1}{2}", false)
        assertEquals(1, unclosed.size)
        val block = unclosed[0] as MdBlock.Paragraph
        assertFalse(block.math)
        assertEquals("\$\$\n\\frac{1}{2}", block.content)

        val unclosedLine = parseMarkdown("\$\$\\frac{1}{2}", false)
        assertEquals(1, unclosedLine.size)
        assertFalse((unclosedLine[0] as MdBlock.Paragraph).math)
        assertEquals("\$\$\\frac{1}{2}", (unclosedLine[0] as MdBlock.Paragraph).content)

        val invalid = parseMarkdown("\$\$\\unknowncmd\$\$", false)
        assertEquals(1, invalid.size)
        val invalidBlock = invalid[0] as MdBlock.Paragraph
        assertFalse(invalidBlock.math)
        assertEquals("\$\$\\unknowncmd\$\$", invalidBlock.content)

        val emptyWarning = parseMarkdown("\$\$\$\$", false)
        assertEquals(1, emptyWarning.size)
        assertFalse((emptyWarning[0] as MdBlock.Paragraph).math)
        assertEquals("\$\$\$\$", (emptyWarning[0] as MdBlock.Paragraph).content)

        val unclosedBracket = parseMarkdown("\\[\nx+1", false)
        assertEquals(1, unclosedBracket.size)
        assertFalse((unclosedBracket[0] as MdBlock.Paragraph).math)
        assertEquals("\\[\nx+1", (unclosedBracket[0] as MdBlock.Paragraph).content)
    }

    @Test
    fun streamingMathPrefixesNeverThrowAndMatchFreshParse() {
        val sample = "开头 \$x^2\$ 文本\n\n\$\$\n\\frac{a}{b} + \\sqrt{x}\n\$\$\n\n\\[ \\sum_{i=1}^{n} i \\]\n\n```\n\$\$x\$\$\n```\n\n前 \$\$y_1\$\$ 后\n\n结尾 \$100 与 \$200"
        for (keepBlank in listOf(false, true)) {
            val parser = MarkdownParser()
            for (cut in 0..sample.length) {
                val prefix = sample.substring(0, cut)
                val incremental = parser.parse(prefix, keepBlank)
                assertEquals("keepBlank=\$keepBlank cut=\$cut", parseMarkdown(prefix, keepBlank), incremental)
            }
        }
    }
}
