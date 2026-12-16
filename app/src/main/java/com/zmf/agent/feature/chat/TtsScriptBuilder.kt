package com.zmf.agent.feature.chat

import com.zmf.agent.capability.tts.TtsScript
import com.zmf.agent.capability.tts.TtsSource
import com.zmf.agent.capability.tts.TtsUnit
import com.zmf.agent.core.text.MarkdownPlainText
import com.zmf.agent.uikit.markdown.MdBlock
import com.zmf.agent.uikit.markdown.MathLatex
import com.zmf.agent.uikit.markdown.findBracketMathEnd
import com.zmf.agent.uikit.markdown.findDollarMathEnd
import com.zmf.agent.uikit.markdown.findDoubleDollarInlineEnd
import com.zmf.agent.uikit.markdown.findParenMathEnd
import com.zmf.agent.uikit.markdown.parseMarkdown

/**
 * 朗读脚本的构建：把一轮的各条消息正文按「段落单元」切好，并给出块 → 单元的映射。
 *
 * 分段口径（委派件 §2.2）：以 `parseMarkdown(keepBlankLines = true)` 的块序列为准，
 * 空行块（MdBlock.Blank）为界分组——两个换行符之间为一段；围栏代码块、表格、引用、
 * 列表各自成块、不跨段，代码块内部的空行不产生空行块、因此不切段。
 * 消息边界一律断段：整轮文本在朗读入口以空行连接各条消息，与「空行分段」同一口径。
 * 公式不进入朗读文本：块级公式块跳过，行内可解析的公式整体移除；代码中的 `$` 与
 * 无法解析、未闭合的公式保留原文，避免误删正文或把 LaTeX 源码读出来。
 *
 * 为什么构建器在 feature 层：Markdown 解析器在 uikit，而 capability 不得依赖 uikit；
 * 本函数是唯一同时看得见解析器与 [TtsScript] 的地方，构建完把纯数据交给运行时。
 */
internal fun buildTtsScript(sources: List<TtsSource>): TtsScript {
    val units = ArrayList<TtsUnit>()
    val byMessage = HashMap<Int, IntRange>()
    var unitStart = -1
    var unitTexts = ArrayList<String>()
    var rendered = 0
    var firstUnitOfMessage = -1

    fun closeUnit(messageIndex: Int) {
        if (unitTexts.isNotEmpty() && unitStart >= 0) {
            val text = MarkdownPlainText.toPlainTextOrOriginal(
                unitTexts.joinToString("\n"),
                keepCodeFence = false,
                inlineUrlInLink = false
            ).trim()
            if (text.isNotEmpty()) {
                units.add(TtsUnit(text, unitStart, rendered))
                if (firstUnitOfMessage < 0) firstUnitOfMessage = units.size - 1
            }
        }
        unitTexts = ArrayList()
        unitStart = -1
    }

    for (source in sources) {
        val messageIndex = source.messageIndex
        firstUnitOfMessage = -1
        rendered = 0
        for (block in parseMarkdown(source.content, keepBlankLines = true)) {
            when (block) {
                // 空行是分段依据：收掉当前单元；连续空行在解析层已收成一个空行块
                is MdBlock.Blank -> closeUnit(messageIndex)
                // 分隔线没有可读文本，但它在渲染序列里占一个下标：并入当前单元的区间
                is MdBlock.Divider -> rendered++
                is MdBlock.Paragraph -> {
                    if (block.math) {
                        // 公式块不朗读，也不并入相邻单元，避免把公式块映射到朗读单元
                        closeUnit(messageIndex)
                    } else {
                        if (unitStart < 0) unitStart = rendered
                        unitTexts.add(stripInlineMath(block.content))
                    }
                    rendered++
                }
                is MdBlock.Heading -> {
                    if (unitStart < 0) unitStart = rendered
                    unitTexts.add(stripInlineMath(block.content))
                    rendered++
                }
                is MdBlock.ListItem -> {
                    if (unitStart < 0) unitStart = rendered
                    // 连续列表项之间没有空行块，因此它们天然落在同一单元
                    unitTexts.add(stripInlineMath(block.content))
                    rendered++
                }
                is MdBlock.Code -> {
                    if (unitStart < 0) unitStart = rendered
                    unitTexts.add(block.code)
                    rendered++
                }
                is MdBlock.Table -> {
                    if (unitStart < 0) unitStart = rendered
                    // 单元格逐行朗读：表头在前，数据行随后，每格一行
                    for (cell in block.header) unitTexts.add(stripInlineMath(cell))
                    for (row in block.rows) for (cell in row) unitTexts.add(stripInlineMath(cell))
                    rendered++
                }
                is MdBlock.Quote -> {
                    if (unitStart < 0) unitStart = rendered
                    unitTexts.add(stripInlineMath(block.content))
                    rendered++
                }
            }
        }
        closeUnit(messageIndex)
        if (firstUnitOfMessage >= 0) {
            byMessage[messageIndex] = firstUnitOfMessage..units.size - 1
        }
    }
    val fullText = sources.joinToString("\n\n") { it.content }
    val firstMessageIndex = sources.firstOrNull()?.messageIndex ?: -1
    return TtsScript(
        units = units,
        fullText = fullText,
        firstMessageIndex = firstMessageIndex,
        byMessage = byMessage
    )
}

/**
 * 移除行内可解析的数学公式，保留代码与无法解析的原文。
 *
 * 扫描顺序与渲染层 `collectInline` 一致：行内代码整体保留，`\\`、`\$` 这类转义对不开启公式，
 * `$...$`、`$$...$$`、`\(...\)`、`\[...\]` 只有能被 [MathLatex.parse] 解析时才整体跳过；
 * 已配对但解析失败、以及未闭合的定界符都按原文保留，避免把正文中的货币符号误当公式。
 */
private fun stripInlineMath(source: String): String {
    if (source.indexOf('$') < 0 && source.indexOf("\\(") < 0 && source.indexOf("\\[") < 0) return source
    val out = StringBuilder(source.length)
    var i = 0
    while (i < source.length) {
        val ch = source[i]
        if (ch == '`') {
            val run = backtickRun(source, i)
            val close = findExactBacktickRun(source, i + run, run)
            if (close >= 0) {
                out.append(source, i, close + run)
                i = close + run
            } else {
                out.append(source, i, i + run)
                i += run
            }
            continue
        }
        if (ch == '\\' && i + 1 < source.length) {
            when (source[i + 1]) {
                '\\', '$' -> {
                    out.append(source, i, i + 2)
                    i += 2
                    continue
                }
                '(' -> {
                    val end = findParenMathEnd(source, i)
                    if (end > i) {
                        if (MathLatex.parse(source.substring(i + 2, end)) != null) {
                            i = end + 2
                        } else {
                            out.append(source, i, end + 2)
                            i = end + 2
                        }
                        continue
                    }
                }
                '[' -> {
                    val end = findBracketMathEnd(source, i)
                    if (end > i) {
                        if (MathLatex.parse(source.substring(i + 2, end)) != null) {
                            i = end + 2
                        } else {
                            out.append(source, i, end + 2)
                            i = end + 2
                        }
                        continue
                    }
                }
            }
        }
        if (ch == '$') {
            if (i + 1 < source.length && source[i + 1] == '$') {
                val end = findDoubleDollarInlineEnd(source, i)
                if (end > i) {
                    if (MathLatex.parse(source.substring(i + 2, end)) != null) {
                        i = end + 2
                    } else {
                        out.append(source, i, end + 2)
                        i = end + 2
                    }
                    continue
                }
                out.append("$$")
                i += 2
                continue
            }
            val end = findDollarMathEnd(source, i)
            if (end > i) {
                if (MathLatex.parse(source.substring(i + 1, end)) != null) {
                    i = end + 1
                } else {
                    out.append(source, i, end + 1)
                    i = end + 1
                }
                continue
            }
        }
        out.append(ch)
        i++
    }
    return out.toString()
}

/** 从 [start] 起连续反引号的数量。 */
private fun backtickRun(source: String, start: Int): Int {
    var i = start
    while (i < source.length && source[i] == '`') i++
    return i - start
}

/** 从 [from] 起找长度恰为 [length] 的连续反引号，找不到返回 -1。 */
private fun findExactBacktickRun(source: String, from: Int, length: Int): Int {
    var i = from
    while (i < source.length) {
        if (source[i] != '`') {
            i++
            continue
        }
        val run = backtickRun(source, i)
        if (run == length) return i
        i += run
    }
    return -1
}
