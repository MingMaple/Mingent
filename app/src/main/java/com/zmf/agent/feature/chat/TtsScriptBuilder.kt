package com.zmf.agent.feature.chat

import com.zmf.agent.capability.tts.TtsScript
import com.zmf.agent.capability.tts.TtsSource
import com.zmf.agent.capability.tts.TtsUnit
import com.zmf.agent.core.text.MarkdownPlainText
import com.zmf.agent.uikit.markdown.MdBlock
import com.zmf.agent.uikit.markdown.parseMarkdown

/**
 * 朗读脚本的构建：把一轮的各条消息正文按「段落单元」切好，并给出块 → 单元的映射。
 *
 * 分段口径（委派件 §2.2）：以 `parseMarkdown(keepBlankLines = true)` 的块序列为准，
 * 空行块（MdBlock.Blank）为界分组——两个换行符之间为一段；围栏代码块、表格、引用、
 * 列表各自成块、不跨段，代码块内部的空行不产生空行块、因此不切段。
 * 消息边界一律断段：整轮文本在朗读入口以空行连接各条消息，与「空行分段」同一口径。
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
                    if (unitStart < 0) unitStart = rendered
                    unitTexts.add(block.content)
                    rendered++
                }
                is MdBlock.Heading -> {
                    if (unitStart < 0) unitStart = rendered
                    unitTexts.add(block.content)
                    rendered++
                }
                is MdBlock.ListItem -> {
                    if (unitStart < 0) unitStart = rendered
                    // 连续列表项之间没有空行块，因此它们天然落在同一单元
                    unitTexts.add(block.content)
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
                    for (cell in block.header) unitTexts.add(cell)
                    for (row in block.rows) for (cell in row) unitTexts.add(cell)
                    rendered++
                }
                is MdBlock.Quote -> {
                    if (unitStart < 0) unitStart = rendered
                    unitTexts.add(block.content)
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
