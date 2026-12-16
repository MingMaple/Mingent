package com.zmf.agent.capability.context.clear

import com.zmf.agent.core.log.FileLog
import com.zmf.agent.core.model.ChatMessage
import com.zmf.agent.core.store.ChatSession
import com.zmf.agent.core.store.ContextArchiveStore
import java.io.File

/**
 * 清空上下文的触发来源。写进交接件抬头与 `CLEAR` 事件的 note，事后据此区分「谁清的」。
 *
 * 只有一种来源：助手在本回合内调用 `context_clear`。授权仍只由用户在输入框发 `/clear` 产生
 * （用户 2026-11-26 01:32 裁定：`/clear` 只表示允许，不执行清空），执行者始终是助手——
 * `/clear` 自身不执行清空，因此不再有「用户指令」「自动」两种来源。
 */
enum class ClearTrigger(val label: String) {
    /** 助手在授权有效期内调用 `context_clear`，清空落在回合结束。 */
    ASSISTANT_TOOL("助手执行")
}

/**
 * 一次清空所需的全部输入：会话字段、清空前的正文快照、触发来源。
 *
 * [messages] 是清空前的正文快照，交接件的六节都从它取材；清空**不改动**它，正文一条不删。
 *
 * @param total 清空后摘要覆盖的正文总条数，即落盘的 `summaryUpTo`。
 *   默认取快照条数；窗口化之后正文可能只载入了一部分，那时由调用方按索引给出全量条数，
 *   不能再用 `messages.size` 顶替——两者在未载满时不等。
 * @param reason 助手在 `context_clear` 里写的理由（1–200 字）：进交接件抬头与 `CLEAR` 事件，
 *   用来回答「为什么现在清」。
 */
data class ClearInput(
    val session: ChatSession,
    val messages: List<ChatMessage>,
    val trigger: ClearTrigger,
    val at: Long = System.currentTimeMillis(),
    val reason: String = "",
    val total: Int = messages.size
)

/** 失败码：与工具面同形，便于原样回给界面与模型。 */
enum class ClearCode {
    E_NO_CONTENT,
    E_SESSION_NOT_FOUND,
    E_HANDOVER,
    E_PRODUCTS,
    E_BODY,
    E_BUSY
}

/** 失败发生在哪一步：交接件、检索产物、字段落盘。 */
enum class ClearStage { HANDOVER, PRODUCTS, BODY }

sealed interface ClearResult {

    /**
     * 成功。[session] 是**已经落盘**的会话（摘要与字段到位，正文未动），调用方据此同步内存与界面。
     *
     * @param coveredMessages 摘要覆盖的正文条数（= 落盘的 `summaryUpTo`）
     */
    data class Done(
        val session: ChatSession,
        val handoverText: String,
        val handoverPath: String,
        val coveredMessages: Int
    ) : ClearResult

    data class Failed(val code: ClearCode, val stage: ClearStage, val reason: String) : ClearResult

    /** 没有可清内容：不写交接件、不记事件。 */
    data object Nothing : ClearResult
}

/** 给界面的一句话结果；失败码取 [ClearCode] 的名字。 */
fun ClearResult.outcome(): ClearOutcome = when (this) {
    is ClearResult.Done -> ClearOutcome(true, "", "上下文已清空，覆盖 " + coveredMessages + " 条正文（正文保留）")
    is ClearResult.Failed -> ClearOutcome(false, code.name, reason)
    ClearResult.Nothing -> ClearOutcome(false, ClearCode.E_NO_CONTENT.name, "本会话没有可清空的正文")
}

/**
 * 一次清空要记进事件的内容。
 *
 * 由本类算好再交给调用方：事件要记「覆盖了多大一段」，而不是让调用方回头去数——
 * 清空之后口径已经变了，回读只会算错。
 *
 * @param affected 本次覆盖的正文条数
 * @param chars 区间内正文字数合计
 * @param preview 定位用原文：区间末条非空正文的前 200 字
 */
data class ClearReport(
    val ok: Boolean,
    val note: String,
    val affected: Int,
    val chars: Int,
    val preview: String
)

/** 清空的对外结果（给界面）：成败 + 稳定码 + 一句话。 */
data class ClearOutcome(val ok: Boolean, val code: String = "", val message: String = "")

/**
 * 清空需要的外部依赖：产物根目录、字段落盘函数。
 *
 * 抽成数据类是为了能脱离 Android 单测——临时目录 + 一个假 persist 就能跑完整流程。
 */
class ClearEnv(
    /** `appdata/context` 根目录。 */
    val root: File,
    /** 摘要与字段落盘并**校验**，返回是否确实落到盘上。 */
    val persist: (ChatSession) -> Boolean
)

/**
 * 清空上下文：只清助手侧，正文一条不删。
 *
 * 顺序写死（委派件 §5）：
 * ① 生成交接件 → ② 写交接件 → ③ 清检索产物（流水两代、胶囊、检索索引）→ ④ 摘要与字段落盘 → ⑤ 记唯一一条 `CLEAR`。
 * ①～④ 任何一步失败都**不清空**，只记一条 `CLEAR(ok=false)` 并返回失败。
 *
 * 为什么先落交接件再清检索产物：交接件是清空后唯一的「过去」凭据，而它取材于流水与胶囊；
 * 顺序一颠倒，交接件的「下一步」「易错点」两节就永远只能写「待补」。
 *
 * 为什么事件最后写：台账记的是结果不是意图。「预期未命中」只有真清空之后才有意义。
 */
object ContextClear {

    private const val TAG = "context"

    /** 交接件单份行数上限（论文 §4.1）。 */
    const val MAX_HANDOVER_LINES = 500

    /** 失败事件 note 的固定前缀：界面与检索据此判「没清成」。 */
    const val FAIL_PREFIX = "清空未执行·"

    /** 成功事件 note 的公共尾句：清空必然换掉请求前缀，缓存全量未命中属预期。 */
    const val CACHE_NOTE = "预期未命中：清空后请求前缀全变，下一次请求必然全量未命中"

    /** 交接件里「搬不到」的段落写法：宁可留待补，也不代写一句像样的假交接。 */
    private const val TODO = "（无自动记录，待补）"

    /**
     * 执行清空。成功时返回 [ClearResult.Done]，失败时什么都不改。
     *
     * @param recordEvent 唯一的事件写入点，由调用方传入（内部转发到 `ContextState.recordContextEvent`）；
     *   本类不自己写台账/流水，避免出现第二个写入口。
     */
    fun clear(
        env: ClearEnv,
        input: ClearInput,
        recordEvent: (ClearReport) -> Unit
    ): ClearResult {
        if (input.messages.isEmpty()) return ClearResult.Nothing
        val sessionId = input.session.id
        if (sessionId.isBlank()) {
            return ClearResult.Failed(ClearCode.E_SESSION_NOT_FOUND, ClearStage.HANDOVER, "会话 id 为空")
        }
        val stat = statsOf(input.messages)
        val handover = buildHandover(env, input)
        if (!ContextArchiveStore.writeHandoverTo(env.root, sessionId, handover)) {
            recordEvent(ClearReport(false, FAIL_PREFIX + "交接件写入失败：" + sessionId, input.messages.size, stat.first, stat.second))
            return ClearResult.Failed(ClearCode.E_HANDOVER, ClearStage.HANDOVER, "交接件写入失败")
        }
          // 只清「供助手检索的内容」：流水两代、胶囊、检索索引的内存条目。
        // 交接件与 APP 运行日志都不在此列——交接件是凭据，日志是排障材料。
        if (!ContextArchiveStore.clearRetrievalProductsIn(env.root, sessionId)) {
            recordEvent(ClearReport(false, FAIL_PREFIX + "检索产物清除失败：" + sessionId, input.messages.size, stat.first, stat.second))
            return ClearResult.Failed(ClearCode.E_PRODUCTS, ClearStage.PRODUCTS, "检索产物清除失败")
        }
        val covered = input.total.coerceAtLeast(0)
        val cleared = input.session.copy(
              // 正文原样留在这份快照里，只替换助手下一轮看到的版本。
            // 必须用 input.messages 而不是 session.messages：会话表里那份可能不含正文。
            messages = input.messages,
            contextSummary = handover,
            // 覆盖到「清空这一刻的全部正文」：仍走 summaryUpTo > 0 的普通口径，不需要任何特判
            summaryUpTo = covered,
            // 清空不是摘要，时刻另记 lastClearAt；这一项只表示「摘要最近一次生效」
            lastSummaryAt = input.at,
            // 计数与清空评估新一轮：压缩次数只记流水，评估状态随本轮清空重置
            compactionCount = 0,
            notifiedTier = "",
            rotationState = "",
            waterPromptTokens = 0,
            waterAnchorIndex = -1,
            waterRoute = "",
            compactOpen = false,
            lastClearAt = input.at
        )
        if (!env.persist(cleared)) {
            recordEvent(ClearReport(false, FAIL_PREFIX + "字段落盘失败：" + sessionId, input.messages.size, stat.first, stat.second))
            return ClearResult.Failed(ClearCode.E_BODY, ClearStage.BODY, "字段落盘失败")
        }
        // 事件在落盘成功之后写：台账记的是结果，不是意图
        recordEvent(ClearReport(true, clearNote(sessionId, input.reason), covered, stat.first, stat.second))
        FileLog.log(
            TAG,
            "已清空上下文（" + input.trigger.label + "）：" + sessionId +
                "，覆盖 " + covered + " 条正文，正文保留，检索产物已清" +
                (input.reason.takeIf { it.isNotBlank() }?.let { "；理由：" + it } ?: "")
        )
        return ClearResult.Done(
            session = cleared,
            handoverText = handover,
            handoverPath = File(File(env.root, ContextArchiveStore.HANDOVER_DIR), sessionId + ".md").absolutePath,
            coveredMessages = covered
        )
    }

    /** 区间统计：字数合计 + 末条非空正文的前 200 字（与流水 preview 同口径）。 */
    private fun statsOf(messages: List<ChatMessage>): Pair<Int, String> {
        val chars = messages.sumOf { it.content.length }
        val last = messages.lastOrNull { it.content.isNotBlank() }?.content.orEmpty()
        val preview = last.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ').trim()
            .take(ContextArchiveStore.PREVIEW_CHARS)
        return chars to preview
    }

    /**
     * 成功事件的 note：触发来源 + 理由 + 预期未命中 + 交接件指针。
     *
     * 末尾带相对路径是为了「事件自带指针」：设置页撤掉了交接件入口（在任 2026-11-26 00:54 裁定），
     * 排查时据 note 就能直接找到 `appdata/context/handover/<id>.md`，不必翻目录。
     *
     * @param reason 助手写的清空理由；为空时 note 不出现「理由」一段，避免留下一个空括号
     */
    internal fun clearNote(sessionId: String, reason: String = ""): String {
        val why = reason.trim().takeIf { it.isNotEmpty() }?.let { "（理由：" + it + "）" }.orEmpty()
        return "清空上下文·" + ClearTrigger.ASSISTANT_TOOL.label + why + "；正文保留；" + CACHE_NOTE +
            "；交接件 appdata/context/handover/" + sessionId + ".md"
    }

    // ================= 交接件 =================

    /**
     * 六节交接件正文：目标 / 已定方案 / 下一步 / 易错点 / 必须遵守的约束原文 / 关键路径。
     *
     * 全部**本地拼装**，不调模型：清空发生在用户发指令的那一刻，此时没有可用的摘要请求；
     * 等一次模型请求会让指令响应阻塞数十秒，失败即不清空。
     * 因此只搬原文（摘要、胶囊、事件 note），搬不到的写「待补」——绝不代拟。
     */
    fun buildHandover(env: ClearEnv, input: ClearInput): String {
        val session = input.session
        val at = formatTime(input.at)
        val capsule = readCapsule(env.root, session.id)
        val events = runCatching { ContextArchiveStore.readFrom(env.root, session.id) }.getOrDefault(emptyList())
        val lastUser = input.messages.lastOrNull { it.role == "user" && it.content.isNotBlank() }
        val lastAssistants = input.messages.filter { it.role == "assistant" && it.content.isNotBlank() }.takeLast(3)
        val summary = session.contextSummary.trim()
        val errorNote = events.lastOrNull { it.kind == "fallback" || (it.kind == "compress" && !it.ok) }
            ?.note?.trim().orEmpty()

        val goal = when {
            summary.isNotEmpty() -> clip(summary.substringBefore("\n## "), 40)
            lastUser != null -> "（据最后一条发言）" + clip(lastUser.content, 8)
            else -> TODO
        }
        val plan = when {
            summary.isNotEmpty() -> clip(summary, 200)
            lastAssistants.isNotEmpty() -> lastAssistants.joinToString("\n\n") { clip(it.content, 20) }
            else -> TODO
        }
        val next = sectionOf(capsule, "下一步") ?: "（待补：清空前没有可用的胶囊）"
        val pitfalls = if (errorNote.isEmpty()) TODO else clip(errorNote, 40)
        val constraints = sectionOf(capsule, "约束")
            ?: "本段需人工或助手补写，App 不代拟：把清空后仍然生效的硬约束原文抄在这里。"
        val paths = buildString {
            append("- 会话 id：").append(session.id).append('\n')
            append("- 会话文件：appdata/sessions/").append(session.id).append(".jsonl\n")
            append("- 交接件：appdata/context/handover/").append(session.id).append(".md\n")
            append("- 事件流水：appdata/context/events/").append(session.id).append(".jsonl（清空后重建，首条为 CLEAR）\n")
            append("- 胶囊：appdata/context/capsule/").append(session.id).append(".md（已清）\n")
            append("- 工作区：").append(session.workspaceId.orEmpty().ifBlank { "（未分组）" }).append('\n')
            append("- 存储单元：").append(session.storageId.ifBlank { "（默认）" }).append('\n')
            append("- 正文：保留，界面历史照旧可翻")
        }
        val body = buildString {
            append("# 交接件 · ").append(session.title.ifBlank { "未命名会话" }).append('\n').append('\n')
            append("- 会话：").append(session.id).append('\n')
            append("- 生成时间：").append(at).append('\n')
            append("- 触发：").append(input.trigger.label)
            input.reason.trim().takeIf { it.isNotEmpty() }?.let {
                append("（理由：").append(it).append('）')
            }
            append('\n')
            append("- 清空前规模：").append(input.messages.size).append(" 条消息 / ")
                .append(session.turns).append(" 轮 / 第 ")
                .append((session.compactionCount + 1)).append(" 次到线\n")
            append('\n')
            append("## 一、目标\n\n").append(goal).append("\n\n")
            append("## 二、已定方案\n\n").append(plan).append("\n\n")
            append("## 三、下一步\n\n").append(next).append("\n\n")
            append("## 四、易错点\n\n").append(pitfalls).append("\n\n")
            append("## 五、必须遵守的约束（原文）\n\n").append(constraints).append("\n\n")
            append("## 六、关键路径\n\n").append(paths).append('\n')
        }
        return enforceLineCap(body)
    }

    /** 胶囊里某一节：从含关键词的标题行取到下一个同级标题之前；没有则 null。 */
    private fun sectionOf(capsule: String, keyword: String): String? {
        if (capsule.isBlank()) return null
        val lines = capsule.lines()
        val start = lines.indexOfFirst { it.startsWith("#") && it.contains(keyword) }
        if (start < 0) return null
        val collected = ArrayList<String>()
        for (i in start + 1 until lines.size) {
            val line = lines[i]
            if (line.startsWith("## ")) break
            collected.add(line)
        }
        val text = collected.joinToString("\n").trim()
        return text.ifEmpty { null }
    }

    private fun readCapsule(root: File, sessionId: String): String {
        val file = File(File(root, ContextArchiveStore.CAPSULE_DIR), sessionId + ".md")
        if (!file.isFile) return ""
        return runCatching { file.readText(Charsets.UTF_8) }.getOrDefault("")
    }

    /** 单段行数截断：超出时留一行说明，不静默丢。 */
    private fun clip(text: String, maxLines: Int): String {
        val lines = text.trim().lines()
        if (lines.size <= maxLines) return lines.joinToString("\n")
        return lines.take(maxLines).joinToString("\n") + "\n（本段已截断，原文见会话正文）"
    }

    /** 全件行数上限：超出时末尾补一行说明（六节标题与关键路径优先保留，故只截尾）。 */
    private fun enforceLineCap(text: String): String {
        val lines = text.lines()
        if (lines.size <= MAX_HANDOVER_LINES) return text
        return lines.take(MAX_HANDOVER_LINES - 1).joinToString("\n") + "\n（已截断，全文见 appdata/sessions 正文）"
    }

    private fun formatTime(at: Long): String =
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
            .format(java.util.Date(at))
}
