package com.zmf.agent.capability.tts

/**
 * 朗读文本的分段规则。
 *
 * 两路引擎的上限单位不同：Edge 端点按「XML 转义后的 UTF-8 字节数」计量（协议上限 3500 字节），
 * 系统引擎按字符数接收。同一套切分按不同的度量执行，切点优先落在句末标点，其次落在句中标点，
 * 都没有时硬切——硬切只保证不超限，读起来会在词中断开，属于兜底。
 *
 * 纯函数、不依赖 Android：分段结果可被单元测试直接校验。
 */
object TtsSegments {

    /** Edge 单段上限：转义后 UTF-8 字节数（协议上限 3500）。 */
    const val LIMIT_BYTES = 3500

    /**
     * 在线朗读的实用分段上限：约 60 个汉字。
     *
     * 协议允许 3500 字节，但实测移动网络下长音频流会在数秒内被重置，首段越大
     * 「点喇叭到出声」的等待越久。约 60 字一段时首段合成加下载在 2–3 秒内完成，
     * 与参考应用的首响相当；段间由逐段预取抹平，握手开销按音频时长摊薄后不足 5%。
     */
    const val EDGE_SEGMENT_BYTES = 180

    /** 系统引擎的实用分段上限：约 200 字，与在线档一致，便于两路切换时进度对齐。 */
    const val SYSTEM_SEGMENT_CHARS = 200

    /** 系统引擎单段上限：字符数。 */
    const val LIMIT_CHARS = 3500

    /** 句末停顿：在这些字符之后切，朗读的换气最自然。 */
    private val STRONG = charArrayOf('。', '！', '？', '；', '…', '\n')

    /** 句中标点：找不到句末标点时退而在这些字符之后切。 */
    private val WEAK = charArrayOf('，', '、')

    /**
     * 按 XML 转义后的 UTF-8 字节数切分，供 Edge 引擎使用。
     *
     * 转义口径与端点要求一致：`&`、`<`、`>`、`"`、`'` 逐字符展开为实体，
     * 其余字符按 UTF-8 编码长度计。长度按字符上界估算，宁可早切也不会超过上限。
     */
    fun split(text: String, limit: Int = LIMIT_BYTES): List<String> =
        cut(text, limit) { codePoint -> escapedCost(codePoint) }

    /** 按字符数切分，供系统引擎使用；一个码点计一个字符。 */
    fun splitPlain(text: String, limit: Int = LIMIT_CHARS): List<String> =
        cut(text, limit) { 1 }

    /** 一段文本经 XML 转义后的 UTF-8 字节数；测试与分段共用同一把尺。 */
    fun escapedBytes(text: String): Int {
        var total = 0
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            total += escapedCost(codePoint)
            index += Character.charCount(codePoint)
        }
        return total
    }

    /**
     * 通用的贪心切分：逐码点累计 [costOf]，超限时回退到最近一个标点处切开。
     *
     * 段首空白一律丢弃，切出的每段都不为空；代理对不拆开，避免把一个字符截成两半。
     */
    private fun cut(text: String, limit: Int, costOf: (Int) -> Int): List<String> {
        if (text.isBlank() || limit <= 0) return emptyList()
        val out = ArrayList<String>()
        val length = text.length
        var start = 0
        while (start < length) {
            // 段首空白不入段：换行是切分依据，不应残留在下一段的开头
            while (start < length && text[start].isWhitespace()) start++
            if (start >= length) break
            var cost = 0
            var cursor = start
            var lastStrong = -1
            var lastWeak = -1
            while (cursor < length) {
                val codePoint = text.codePointAt(cursor)
                val step = costOf(codePoint)
                if (cost + step > limit) break
                cost += step
                when (text[cursor]) {
                    in STRONG -> lastStrong = cursor
                    in WEAK -> lastWeak = cursor
                }
                cursor += Character.charCount(codePoint)
            }
            val cutAt = when {
                // 整段剩余内容都在上限内：一次读完
                cursor >= length -> length
                lastStrong >= start -> lastStrong + 1
                lastWeak >= start -> lastWeak + 1
                // 没有任何标点可退：切在上限处；单个码点即超限时至少前进一个码点，循环必然收敛
                cursor > start -> cursor
                else -> start + Character.charCount(text.codePointAt(start))
            }
            val piece = text.substring(start, cutAt).trim()
            if (piece.isNotEmpty()) out.add(piece)
            start = cutAt
        }
        return out
    }

    /** 单个码点在 XML 转义后的 UTF-8 字节数。 */
    private fun escapedCost(codePoint: Int): Int = when (codePoint) {
        '&'.code -> 5      // &amp;
        '<'.code -> 4      // &lt;
        '>'.code -> 4      // &gt;
        '"'.code -> 6      // &quot;
        '\''.code -> 6     // &apos;
        else -> utf8Length(codePoint)
    }

    private fun utf8Length(codePoint: Int): Int = when {
        codePoint < 0x80 -> 1
        codePoint < 0x800 -> 2
        codePoint < 0x10000 -> 3
        else -> 4
    }
}
