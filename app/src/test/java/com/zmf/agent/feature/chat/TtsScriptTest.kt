package com.zmf.agent.feature.chat

import com.zmf.agent.capability.tts.TtsSegments
import com.zmf.agent.capability.tts.TtsSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 朗读脚本：段落单元切分与块映射。
 *
 * 覆盖委派件的四条口径用例：空行分段、代码块内空行不切段、列表连续项同段、
 * 块下标 → 单元的映射（含空行块的跳号与越界）。
 * 另覆盖单元纯文本与切片上限，防止构建器把标记或超长文本直接交给运行时。
 */
class TtsScriptTest {

    @Test
    fun `blank lines split units`() {
        val script = buildTtsScript(listOf(TtsSource(3, "第一段。\n\n第二段。")))
        assertEquals(2, script.units.size)
        assertEquals("第一段。", script.units[0].text)
        assertEquals("第二段。", script.units[1].text)
        // 渲染坐标跳过空行块：两个段落块的渲染下标是 0 与 1
        assertEquals(0, script.units[0].renderedStart)
        assertEquals(1, script.units[0].renderedEnd)
        assertEquals(1, script.units[1].renderedStart)
        assertEquals(2, script.units[1].renderedEnd)
    }

    @Test
    fun `blank lines inside code fence do not split`() {
        val script = buildTtsScript(
            listOf(TtsSource(0, "```text\n甲\n\n乙\n```\n\n后文。"))
        )
        assertEquals(2, script.units.size)
        // 代码块整体是一个单元：内部的空行不产生空行块，围栏内容原样进入朗读文本
        assertEquals("甲\n\n乙", script.units[0].text)
        assertEquals("后文。", script.units[1].text)
    }

    @Test
    fun `consecutive list items stay in one unit`() {
        val script = buildTtsScript(
            listOf(TtsSource(1, "- 甲项\n- 乙项\n- 丙项\n\n正文一段。"))
        )
        assertEquals(2, script.units.size)
        // 三个列表项之间没有空行块，因此与后续正文分属两个单元
        assertEquals("甲项\n乙项\n丙项", script.units[0].text)
        assertEquals("正文一段。", script.units[1].text)
        assertEquals(0, script.units[0].renderedStart)
        assertEquals(3, script.units[0].renderedEnd)
    }

    @Test
    fun `table and quote each read as cells and content`() {
        val script = buildTtsScript(
            listOf(TtsSource(2, "| 名 | 值 |\n| --- | --- |\n| 甲 | 一 |\n\n> 引述一句。"))
        )
        assertEquals(2, script.units.size)
        // 表格逐格一行：表头在前、数据行随后；引用读内容本身
        assertEquals("名\n值\n甲\n一", script.units[0].text)
        assertEquals("引述一句。", script.units[1].text)
    }

    @Test
    fun `inline markdown is stripped from unit text`() {
        val script = buildTtsScript(listOf(TtsSource(0, "**加粗**与`代码`以及[链接](https://example.com)。")))
        assertEquals(1, script.units.size)
        assertEquals("加粗与代码以及链接。", script.units[0].text)
    }

    @Test
    fun `inline math is skipped from unit text`() {
        val script = buildTtsScript(
            listOf(TtsSource(0, "前\$x^2\$中\\(a+b\\)后，以及\$\\frac{1}{2}\$结束。"))
        )
        assertEquals(1, script.units.size)
        assertEquals("前中后，以及结束。", script.units[0].text)
    }

    @Test
    fun `block math is skipped and not mapped to a unit`() {
        val script = buildTtsScript(
            listOf(TtsSource(0, "前文。\n\n\$\$\n\\frac{1}{2}\n\$\$\n\n后文。"))
        )
        assertEquals(2, script.units.size)
        assertEquals("前文。", script.units[0].text)
        assertEquals("后文。", script.units[1].text)
        // 公式块在渲染坐标中占一个下标，但不会映射到任何朗读单元
        assertNull(script.unitOf(0, 1))
        assertEquals(1, script.unitOf(0, 2))
    }

    @Test
    fun `math syntax inside code stays in unit text`() {
        val script = buildTtsScript(
            listOf(TtsSource(0, "行内`\$x^2\$`保留。\n\n```\n\$\$y\$\$\n```"))
        )
        assertEquals(2, script.units.size)
        assertEquals("行内\$x^2\$保留。", script.units[0].text)
        assertEquals("\$\$y\$\$", script.units[1].text)
    }

    @Test
    fun `escaped and plain currency signs are read literally`() {
        val escaped = buildTtsScript(listOf(TtsSource(0, "价格 \\$5 与 \\$200。")))
        assertEquals(1, escaped.units.size)
        assertEquals("价格 \$5 与 \$200。", escaped.units[0].text)

        val plain = buildTtsScript(listOf(TtsSource(1, "价格 \$5 与 \$200。")))
        assertEquals(1, plain.units.size)
        assertEquals("价格 \$5 与 \$200。", plain.units[0].text)
    }

    @Test
    fun `block index maps to unit with blank skip`() {
        val script = buildTtsScript(
            listOf(TtsSource(7, "甲。\n\n## 标题\n\n乙。"))
        )
        assertEquals(3, script.units.size)
        assertEquals(0, script.unitOf(7, 0))
        assertEquals(1, script.unitOf(7, 1))
        assertEquals(2, script.unitOf(7, 2))
        // 空行块没有渲染下标；越界块与不在脚本内的消息都返回 null
        assertNull(script.unitOf(7, 3))
        assertNull(script.unitOf(7, -1))
        assertNull(script.unitOf(8, 0))
    }

    @Test
    fun `message boundary always starts a new unit`() {
        val script = buildTtsScript(
            listOf(TtsSource(4, "旁白一句。"), TtsSource(5, "最终回复。"))
        )
        assertEquals(2, script.units.size)
        assertEquals(0, script.unitOf(4, 0))
        assertEquals(1, script.unitOf(5, 0))
        // 各消息独立映射：旁白消息的第 1 块不存在，不影响最终消息的映射
        assertNull(script.unitOf(4, 1))
    }

    @Test
    fun `every shard stays within edge byte limit`() {
        val longText = (1..80).joinToString("") { "这是第" + it + "句。" }
        val script = buildTtsScript(listOf(TtsSource(0, longText)))
        assertTrue(script.units.size >= 1)
        for (unit in script.units) {
            for (shard in TtsSegments.split(unit.text, TtsSegments.EDGE_SEGMENT_BYTES)) {
                assertTrue(
                    "切片超出 180 字节上限：" + TtsSegments.escapedBytes(shard),
                    TtsSegments.escapedBytes(shard) <= TtsSegments.EDGE_SEGMENT_BYTES
                )
            }
        }
    }
}
