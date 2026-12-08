package com.zmf.agent.capability.prompt

import android.content.Context
import com.zmf.agent.core.log.FileLog
import com.zmf.agent.core.model.SessionPreference
import com.zmf.agent.core.prefs.TtsPrefs
import com.zmf.agent.core.store.SessionStore

/**
 * 朗读口径的按需注入：**只在切换时注入一次**，两种状态各给一份完整的书写策略。
 *
 * 为什么是「一次」而不是「每轮」：提示一旦写进某条消息就随历史被缓存命中，此后每轮零成本；
 * 每轮在尾部重发一份会按轮次线性多付 miss 的 token。两份都写全（2026-11-27 用户裁定）：
 * 撤销语永远打不过历史里那份完整策略——模型默认「早前上下文仍然有效」，只写「此前的朗读要求作废」
 * 等于让两条指令互相拉扯；两份都是完整口径，模型只需执行当前这一份。
 *
 * 位置：挂在**切换那一轮**的用户消息上（`ttsNotice` 字段），请求组装时紧随该消息展开成一条
 * system 消息（见 [com.zmf.agent.capability.loop.RequestAssembly]），此后由历史原样携带。
 * 不写进稳定层：位置 0 一改，整段前缀缓存作废；追加在历史尾部只付一次。
 *
 * 状态表就是会话字段：
 * - `ttsPromptState`：历史里当前生效的是哪一份（`on` / `none`）；
 * - `ttsPromptAt`：那份提示的绝对序号（`-1` = 没有）。
 *
 * 每轮只做两次整数比较（[effectiveState]），不扫全文：`at >= 消息总数` 说明被回滚裁掉、
 * `at < summaryUpTo` 说明被摘要覆盖——两种都当作「历史里已经没有这份策略」，下次运行重新注入一次。
 */
object TtsPromptInjection {

    /** 提示种类：朗读友好。写进消息的 `ttsNoticeKind`。 */
    const val KIND_SPEAK = "speak"

    /** 提示种类：普通写作。 */
    const val KIND_PLAIN = "plain"

    /**
     * 朗读友好的完整策略。
     *
     * 三段：正向写法（口语短段落、先给结论）／按读音念（数字约整、缩写说全称）／
     * 听众看不到的内容怎么办（先说用途，再放末尾）＋分点的合法形式（口语顺序词）。
     * 依据：Anthropic 的 TTS 范例把「会被朗读」当作理由写进提示，模型能自行泛化；
     * 只给否定（不要列表）会逼模型把步骤硬压成一段，所以必须同时给替代形式。
     */
    const val SPEAK_STYLE_LINE =
        "当前写作口径：朗读友好（本会话生效，直到出现「普通写作」的口径为止）。回复会被语音朗读，" +
            "按「听一遍就懂」来写：用口语短段落，一句一个意思，句子短，先给结论再解释；" +
            "数字约整后用口语念，缩写与术语首次出现时说中文全称；听众看不到屏幕，" +
            "代码块、表格、命令、路径与链接朗读时会被跳过，需要给出时先用一句话说明它是什么、" +
            "解决什么问题，再放到回复末尾；需要分点时用「第一、第二」这类口语顺序词连成段落。"

    /** 普通写作的完整策略：与朗读口径逐项对照，写清「现在可以用什么」，而不是只说「作废」。 */
    const val PLAIN_STYLE_LINE =
        "当前写作口径：普通书面语（本会话生效，此前「朗读友好」的口径作废，以本条为准）。" +
            "按内容需要组织回复：可以用标题、列表、表格、代码块与链接，句子长短随内容而定，" +
            "不必为耳朵改写；数字、单位与缩写按常规写法即可；代码、命令、路径与链接照常给出，" +
            "不必先口头说明用途。"

    /**
     * 一次判定：[text] 为本轮要写入消息的提示（null = 不写），[kind] 为种类，
     * [newState]/[newAt] 为要落到会话字段的新值。
     */
    data class Decision(val text: String?, val kind: String, val newState: String, val newAt: Int)

    /**
     * 历史里当前生效的口径：字段说 `on` 还不够，那份提示必须仍在请求会发送的范围内。
     *
     * [at] 是提示的绝对序号，[totalMessages] 是会话现有消息总数（回滚会减少它），
     * [summaryUpTo] 是摘要分界（分界之前不再发送）。三种情况一律视为 `none`。
     */
    fun effectiveState(state: String, at: Int, totalMessages: Int, summaryUpTo: Int): String {
        if (state != SessionPreference.TTS_PROMPT_ON) return SessionPreference.TTS_PROMPT_NONE
        if (at < 0) return SessionPreference.TTS_PROMPT_NONE
        if (at >= totalMessages) return SessionPreference.TTS_PROMPT_NONE
        if (at < summaryUpTo) return SessionPreference.TTS_PROMPT_NONE
        return SessionPreference.TTS_PROMPT_ON
    }

    /**
     * 两个开关的**与**，唯一出处：改写开关决定「要不要按朗读写」，朗读总开关决定「有没有朗读这件事」。
     * 任一关闭都算未开启——旧数据可能留下「子开=1、总开关=0」的组合。
     */
    fun active(writeForSpeech: Boolean, ttsEnabled: Boolean): Boolean = writeForSpeech && ttsEnabled

    /**
     * 每轮开局判定一次，只在**切换**时产生文本：
     *
     * - 开关开 + 历史里没有生效的朗读口径：写入朗读策略，记 `on` 与它的序号；
     * - 开关开 + 已生效：不写（它随历史携带，重复写只会膨胀）；
     * - 开关关 + 历史里有生效的朗读口径：写入普通写作策略，记 `none` 与它的序号；
     * - 开关关 + 无：什么都不写——没用过这个功能的会话零注入。
     *
     * @param openerOrdinal 本轮 opener 的绝对序号（提示会挂在这条消息上）
     */
    fun decide(
        switchOn: Boolean,
        state: String,
        at: Int,
        totalMessages: Int,
        summaryUpTo: Int,
        openerOrdinal: Int
    ): Decision {
        val effective = effectiveState(state, at, totalMessages, summaryUpTo)
        val text = when {
            switchOn && effective != SessionPreference.TTS_PROMPT_ON -> SPEAK_STYLE_LINE
            !switchOn && effective == SessionPreference.TTS_PROMPT_ON -> PLAIN_STYLE_LINE
            else -> null
        }
        return when {
            text == null -> Decision(
                null,
                "",
                effective,
                if (effective == SessionPreference.TTS_PROMPT_ON) at else -1
            )
            text == SPEAK_STYLE_LINE ->
                Decision(text, KIND_SPEAK, SessionPreference.TTS_PROMPT_ON, openerOrdinal)
            else ->
                Decision(text, KIND_PLAIN, SessionPreference.TTS_PROMPT_NONE, openerOrdinal)
        }
    }

    /**
     * 统一入口：读会话与偏好、判定、落状态表，返回本轮要写入消息的提示（没有则 [Decision.text] 为 null）。
     *
     * **聊天页与定时任务共用这一个函数**——定时任务与普通轮次的差别只在唤醒方式（定时器代投消息、
     * 要在前台／小窗／后台／进程冷启动下都能跑），状态判定与注入不该有第二套。它不碰界面、
     * 不依赖进程内缓存，冷启动时同样可用。
     *
     * @param openerOrdinal 本轮 opener 的绝对序号（提示挂在这条消息上，写入后据此校验是否还在发送范围内）
     */
    fun resolve(context: Context, sessionId: String, openerOrdinal: Int): Decision {
        val session = SessionStore.loadOne(context, sessionId)
            ?: return Decision(null, "", SessionPreference.TTS_PROMPT_NONE, -1)
        val total = session.messages.size
        val covered = session.summaryUpTo.coerceIn(0, total)
        val decision = decide(
            switchOn = active(TtsPrefs.loadWriteForSpeech(context), TtsPrefs.loadEnabled(context)),
            state = session.ttsPromptState,
            at = session.ttsPromptAt,
            totalMessages = total,
            summaryUpTo = covered,
            openerOrdinal = openerOrdinal
        )
        if (decision.newState != session.ttsPromptState || decision.newAt != session.ttsPromptAt) {
            SessionStore.setTtsPromptState(context, sessionId, decision.newState, decision.newAt)
        }
        if (decision.text != null) {
            FileLog.log(
                "tts",
                (if (decision.kind == KIND_SPEAK) "朗读口径：朗读友好（注入一次，此后随历史）"
                else "朗读口径：普通写作（注入一次，此后不再注入）") +
                    "（" + sessionId + "，序号 " + openerOrdinal + "）"
            )
        }
        return decision
    }
}
