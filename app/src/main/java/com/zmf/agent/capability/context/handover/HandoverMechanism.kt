package com.zmf.agent.capability.context.handover

import com.zmf.agent.core.model.ChatMessage

/**
 * 压力画像：供「由模型自主压缩」的每轮水位行与到线提示使用。
 *
 * 数值都来自请求视图估算，读不到窗口时 used 为 null，文案写「未核」。
 */
data class PressureProfile(
    val used: Int?,
    val window: Int?,
    val headroom: Int?,
    val growthPerTurn: Int?,
    val soft: Int?,
    val advise: Int?,
    val hard: Int?
) {
    val ratio: Float?
        get() {
            val w = window ?: return null
            val u = used ?: return null
            if (w <= 0) return null
            return u.toFloat() / w.toFloat()
        }
}

/**
 * `dsh-handover` 1.4.0 的文本与产物机制：压力行、到线提示、原文窗口、锚点与微快照。
 *
 * 纯函数集中在此，方便直接断言字节与过滤规则；写入与注入由调用方负责。
 */
object HandoverMechanism {

    const val KEEP_TURNS_MAX_CHARS = 4000
    const val MECHANISM_CAPSULE_MAX_CHARS = 4600
    const val ANCHOR_MAX_TOKENS = 1500
    const val CONSTRAINT_MAX = 8
    const val FACT_MAX = 12
    const val DECISION_MAX = 12
    const val SNAPSHOT_GENERATIONS = 8
    const val ANCHOR_GENERATIONS = 3
    const val PRESSURE_EXCERPT_TURNS = 6

    /** 3 档线文本：soft/advise/hard。 */
    fun bandText(profile: PressureProfile): String =
        kText(profile.soft) + "/" + kText(profile.advise) + "/" + kText(profile.hard)

    /** 每轮轮首追加的压力画像行。 */
    fun pressureLine(profile: PressureProfile): String {
        val head = if (profile.used != null && profile.window != null) {
            "上下文 " + kText(profile.used) + "/" + kText(profile.window) +
                "（" + pct(profile.ratio) + "）"
        } else {
            "上下文 未核"
        }
        val headroom = if (profile.headroom != null) "余 " + kText(profile.headroom) else "余 未核"
        val growth = if (profile.growthPerTurn != null) {
            "近3轮 " + (if (profile.growthPerTurn > 0) "+" else "") + kText(profile.growthPerTurn) + "/轮"
        } else {
            "近3轮 未核"
        }
        val bands = if (profile.window != null) "档线 " + bandText(profile) else "档线 未核/未核/未核"
        return listOf(head, headroom, growth, bands).joinToString("，") + "。"
    }

    /** 强制线提示：压缩前注入，含实际用量与档线。 */
    fun hardPrompt(profile: PressureProfile): String =
        "上下文 " + kText(profile.used) + "/" + kText(profile.window) + "（" + pct(profile.ratio) + "），" +
            "已到强制线 " + kText(profile.hard) + "。将立即执行压缩。"

    /** 近 3 轮增速：相邻两次水位的平均增量，样本不足返回 0。 */
    fun growthPerTurn(history: List<Int>): Int {
        if (history.size < 2) return 0
        val recent = history.takeLast(4)
        var total = 0
        for (i in 1 until recent.size) total += recent[i] - recent[i - 1]
        return total / (recent.size - 1)
    }

    /**
     * 渲染最近 N 轮原文窗口。
     *
     * 只取 role 为 user 与 assistant 的 content 文本；工具调用、工具结果、推理与宿主代发消息剔除。
     * 从最新轮向前整轮选取，超字数上限从最旧轮丢弃；只剩一轮仍超限时截断并标注。
     */
    fun keepTurnsText(
        messages: List<ChatMessage>,
        requestedTurns: Int,
        maxChars: Int = KEEP_TURNS_MAX_CHARS
    ): String {
        val turns = turnsOf(messages)
        if (turns.isEmpty() || requestedTurns <= 0 || maxChars <= 0) return ""
        var selected = turns.takeLast(requestedTurns)
        var dropped = 0
        fun header(n: Int) = "最近 " + n + " 轮对话原文（只作脉络参考，结论以胶囊与交接为准）"
        fun body(list: List<List<Pair<String, String>>>): String =
            list.joinToString("\n\n") { turn ->
                turn.joinToString("\n") { (role, text) ->
                    (if (role == "user") "用户：" else "助手：") + text
                }
            }
        fun render(list: List<List<Pair<String, String>>>, truncated: Boolean): String {
            val notes = ArrayList<String>()
            if (dropped > 0) notes.add("（已按 " + maxChars + " 字上限丢弃更早 " + dropped + " 轮）")
            if (truncated) notes.add("（剩余一轮原文超上限，已截断，仅保留开头）")
            return (listOf(header(list.size)) + notes + listOf(body(list))).joinToString("\n")
        }
        while (selected.size > 1) {
            val text = render(selected, false)
            if (text.length <= maxChars) return text
            selected = selected.drop(1)
            dropped += 1
        }
        val full = render(selected, false)
        if (full.length <= maxChars) return full
        val notes = listOf(
            if (dropped > 0) "（已按 " + maxChars + " 字上限丢弃更早 " + dropped + " 轮）" else "",
            "（剩余一轮原文超上限，已截断，仅保留开头）"
        ).filter { it.isNotEmpty() }
        val prefix = header(selected.size) + "\n" + notes.joinToString("\n") + "\n"
        val room = maxChars - prefix.length
        if (room <= 0) return ""
        val rawBody = body(selected)
        val clipped = if (rawBody.length > room) rawBody.take((room - 1).coerceAtLeast(0)) + "…" else rawBody
        return prefix + clipped
    }

    /** 把消息切成轮：user 开一轮，后续 assistant 归入该轮；只保留文本，剔除宿主代发。 */
    fun turnsOf(messages: List<ChatMessage>): List<List<Pair<String, String>>> {
        val turns = ArrayList<MutableList<Pair<String, String>>>()
        var current: MutableList<Pair<String, String>>? = null
        for (m in messages) {
            if (m.role != "user" && m.role != "assistant") continue
            if (m.role == "user" && m.programmatic) continue
            val text = m.content.trim()
            if (m.role == "user") {
                current = ArrayList()
                turns.add(current)
            }
            if (text.isEmpty()) continue
            val target = current ?: continue
            target.add(m.role to text)
        }
        return turns.filter { it.isNotEmpty() }
    }

    /** 机制兜底胶囊正文：锚点 + 最近 6 轮关键词摘录。 */
    fun mechanismCapsuleBody(anchorText: String, messages: List<ChatMessage>): String {
        val excerpts = keywordExcerpts(messages, PRESSURE_EXCERPT_TURNS)
        val tail = if (excerpts.isEmpty()) "（无）" else excerpts.joinToString("\n")
        return anchorText.trimEnd() + "\n\n## 最近 " + PRESSURE_EXCERPT_TURNS + " 轮关键词摘录\n\n" + tail
    }

    /** 最近 N 轮文字中抽取含关键词的句子；绝对内容由调用方提供，缺失时写（无）。 */
    fun keywordExcerpts(messages: List<ChatMessage>, turns: Int): List<String> {
        val keywords = listOf(
            "下一步", "待办", "未完成", "待确认", "待修", "错误", "失败", "异常", "路径"
        )
        val selected = turnsOf(messages).takeLast(turns)
        val out = ArrayList<String>()
        for (turn in selected) {
            for ((role, text) in turn) {
                val sentence = text.split(Regex("[。！？\\n]")).firstOrNull { s ->
                    keywords.any { s.contains(it) }
                }?.trim().orEmpty()
                if (sentence.isNotEmpty()) out.add((if (role == "user") "用户：" else "助手：") + sentence.take(120))
            }
        }
        return out.distinct().take(12)
    }

    /** 会话锚点：4 类，条目按上限裁剪，缺项写「未核，待确认」。 */
    fun renderAnchor(
        goal: String,
        constraints: List<String>,
        facts: List<String>,
        decisions: List<String>,
        pending: List<String>,
        pointers: List<String>
    ): String {
        val lines = ArrayList<String>()
        lines.add("# 会话锚点")
        lines.add("")
        lines.add("## 目标")
        lines.add(goal.ifBlank { "未核，待确认" })
        lines.add("")
        lines.add("## 必须遵守的约束原文")
        if (constraints.isEmpty()) lines.add("未核，待确认")
        else constraints.take(CONSTRAINT_MAX).forEach { lines.add("- " + it) }
        lines.add("")
        lines.add("## 已确认事实与决策")
        if (facts.isEmpty() && decisions.isEmpty()) lines.add("未核，待确认")
        else {
            facts.take(FACT_MAX).forEach { lines.add("- 事实：" + it) }
            decisions.take(DECISION_MAX).forEach { lines.add("- 决策：" + it) }
        }
        lines.add("")
        lines.add("## 未完成与下一步")
        if (pending.isEmpty()) lines.add("未核，待确认")
        else pending.take(12).forEach { lines.add("- " + it) }
        if (pointers.isNotEmpty()) {
            lines.add("")
            lines.add("## 关键路径")
            pointers.take(12).forEach { lines.add("- " + it) }
        }
        return lines.joinToString("\n")
    }

    /** 微快照：6 项，压缩前写一次。 */
    fun renderSnapshot(
        goal: String,
        facts: List<String>,
        pending: List<String>,
        nextStep: String,
        pointers: List<String>,
        nowText: String
    ): String {
        val lines = ArrayList<String>()
        lines.add("# 上下文微快照")
        lines.add("")
        lines.add("- 目标：" + goal.ifBlank { "未核，待确认" })
        lines.add("- 已确认事实：" + (facts.take(6).joinToString("；").ifBlank { "未核，待确认" }))
        lines.add("- 未决：" + (pending.take(6).joinToString("；").ifBlank { "未核，待确认" }))
        lines.add("- 下一步：" + nextStep.ifBlank { "未核，待确认" })
        lines.add("- 指针：" + (pointers.take(6).joinToString("；").ifBlank { "未核，待确认" }))
        lines.add("- 时刻：" + nowText.ifBlank { "未核，待确认" })
        return lines.joinToString("\n")
    }

    /** 从胶囊或摘要中取第一行作为目标，供锚点与快照退化使用。 */
    fun firstMeaningfulLine(text: String, fallback: String = "未核，待确认"): String =
        text.lineSequence().map { it.trim().removePrefix("-").trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: fallback

    /** 抓取约束类原文句子，供锚点逐条保留。 */
    fun constraintLines(text: String): List<String> {
        val needles = listOf("约束", "禁止", "不得", "必须", "一律", "只能", "不要")
        return text.lineSequence().map { it.trim().removePrefix("-").trim() }
            .filter { it.isNotEmpty() && needles.any { n -> it.contains(n) } }
            .distinct()
            .take(CONSTRAINT_MAX)
            .toList()
    }

    private fun kText(value: Int?): String {
        if (value == null) return "未核"
        return Math.round(value / 1000.0).toString() + "K"
    }

    private fun pct(ratio: Float?): String {
        if (ratio == null || ratio.isNaN()) return "未核"
        val n = Math.round(ratio * 1000.0) / 10.0
        return if (n == Math.floor(n)) n.toInt().toString() + "%" else n.toString() + "%"
    }
}
