package com.zmf.agent.capability.tts

/**
 * 一次朗读的脚本：把「按段落单元朗读 + 双击跳段」需要的全部静态信息一次算好。
 *
 * 两级概念在这里定形：**单元 = 段落**（进度与跳转的单位，一次读完一整段），
 * 单元内的合成切片由 [TtsSegments] 在运行时按当前引擎现切，切片之间连续播放。
 * 脚本只装数据：Markdown 解析在界面层完成（capability 不得依赖 uikit），
 * 本类不持有任何解析结果，只有各单元的纯文本与渲染块区间。
 *
 * 渲染块坐标说明：气泡渲染时不含空行块，因此单元记录的是「非空块下标」区间，
 * 双击回调报出的块下标即此坐标；空行块没有下标，也不属于任何单元。
 */
data class TtsScript(
    /** 全部朗读单元，顺序与正文阅读顺序一致。 */
    val units: List<TtsUnit>,
    /** 整轮可朗读文本（与气泡的「朗读」按钮读到的内容一致），用于同条再点即停的判定。 */
    val fullText: String,
    /** 首条消息的下标：运行时用它拼「会话 + 消息」的消息键；没有产出单元时为 -1。 */
    val firstMessageIndex: Int,
    /** 消息首条下标 → 该消息贡献的单元下标区间（含两端）；没有产出单元的消息不在表内。 */
    private val byMessage: Map<Int, IntRange>
) {
    /** 双击命中：返回该消息中被双击的渲染块所属的单元下标；块不属于任何单元（空行、孤立分隔线）或消息不在此脚本内时为 null。 */
    fun unitOf(messageIndex: Int, renderedBlock: Int): Int? {
        val range = byMessage[messageIndex] ?: return null
        for (index in range) {
            val unit = units.getOrNull(index) ?: return null
            if (renderedBlock >= unit.renderedStart && renderedBlock < unit.renderedEnd) return index
        }
        return null
    }
}

/** 一个朗读单元：一段的朗读文本与它在所属消息渲染块序列中的下标区间（含头不含尾）。 */
data class TtsUnit(
    val text: String,
    val renderedStart: Int,
    val renderedEnd: Int
)

/** 一条参与朗读的消息：其首条消息下标与正文内容。 */
data class TtsSource(
    val messageIndex: Int,
    val content: String
)
