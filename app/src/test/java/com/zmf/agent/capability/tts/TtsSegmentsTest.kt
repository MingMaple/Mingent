package com.zmf.agent.capability.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 朗读分段的切分口径。
 *
 * 回归目标：在线端点按「XML 转义后 UTF-8 字节」限长，系统引擎按字符限长；
 * 两者都必须先切在标点之后，找不到标点才硬切，且不得产空段、不得丢字。
 */
class TtsSegmentsTest {

    /** 标点齐全的长文应切在句末标点之后，而不是把一句话劈开。 */
    @Test
    fun longChineseTextIsSplitAtPunctuation() {
        val sentence = "朗读引擎按段落逐句合成，切点必须落在标点之后。"
        val text = sentence.repeat(40)
        val limit = 120
        val parts = TtsSegments.split(text, limit)
        assertTrue("长文应切成多段", parts.size > 1)
        parts.dropLast(1).forEach { part ->
            assertTrue("除末段外都应以句号收尾：$part", part.endsWith("。"))
        }
        parts.forEach { part ->
            assertTrue("每段不得超过 ${limit} 字节", TtsSegments.escapedBytes(part) <= limit)
        }
    }

    /** 超长文本按默认上限切分：每段 XML 转义后不超过 3500 字节，内容不丢。 */
    @Test
    fun everySegmentFitsXmlByteBudget() {
        val text = "这是一段用于校验字节上限的中文回复，其中包含实体符号：& < > \" '。".repeat(300)
        val parts = TtsSegments.split(text)
        assertTrue("应切成多段", parts.size > 1)
        parts.forEach { part ->
            assertTrue(
                "超限：${TtsSegments.escapedBytes(part)} 字节",
                TtsSegments.escapedBytes(part) <= TtsSegments.LIMIT_BYTES
            )
        }
        assertEquals(
            "切分只断开空白，不得丢字",
            text.replace(Regex("\\s"), ""),
            parts.joinToString("").replace(Regex("\\s"), "")
        )
    }

    /** 没有标点的长串只能硬切：不超上限，也不产生空段。 */
    @Test
    fun textWithoutPunctuationIsHardCut() {
        val text = "中".repeat(5000)
        val parts = TtsSegments.split(text)
        assertTrue("应切成多段", parts.size > 1)
        parts.forEach { part ->
            assertTrue("硬切后仍不得超限", TtsSegments.escapedBytes(part) <= TtsSegments.LIMIT_BYTES)
            assertTrue("不得产生空段", part.isNotEmpty())
        }
        assertEquals("硬切不得丢字", text, parts.joinToString(""))
    }

    /** 系统引擎按字符计量：4000 字切成 3500 + 500 两段。 */
    @Test
    fun plainSplitCountsCharacters() {
        val text = "中".repeat(4000)
        val parts = TtsSegments.splitPlain(text)
        assertEquals(2, parts.size)
        assertEquals(TtsSegments.LIMIT_CHARS, parts.first().length)
        assertEquals(500, parts.last().length)
    }

    /** 空白文本返回空列表：界面据此不启动朗读。 */
    @Test
    fun blankTextYieldsEmptyList() {
        assertTrue(TtsSegments.split("").isEmpty())
        assertTrue(TtsSegments.split("   \n\t ").isEmpty())
        assertTrue(TtsSegments.splitPlain("").isEmpty())
    }

    /** 单段不拆分：短文本原样返回，前后空白已去除。 */
    @Test
    fun singleParagraphIsNotSplit() {
        val text = "这一条回复只有一句。"
        assertEquals(listOf(text), TtsSegments.split(text))
        assertEquals(listOf(text), TtsSegments.splitPlain(text))
    }

    /** 转义长度口径：实体逐字符展开，其余按 UTF-8 编码长度计。 */
    @Test
    fun escapedBytesCountsEntitiesAndUtf8() {
        assertEquals(25, TtsSegments.escapedBytes("&<>\"'"))
        assertEquals(3, TtsSegments.escapedBytes("中"))
        assertEquals(4, TtsSegments.escapedBytes("😀"))
    }
}
