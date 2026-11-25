package com.zmf.agent.capability.prompt

import com.zmf.agent.core.model.SessionPreference

/**
 * 语音朗读提示的按需注入：文案与回合开局的状态机判定。
 *
 * 「按朗读改写回复」开关开启时，本轮 opener 消息携带开启语（[ENABLE_TEXT]），随消息持久化并在
 * 每轮请求中展开为一条独立 system 消息（DSH `RuntimeContextProjection` 的 retained-diff
 * 语义——文本不变就不重复写入，此后由历史原样携带）；开关关闭后，对确实被注入过的会话
 * 只在下一轮 opener 携带一次恢复语（[RESTORE_TEXT]，等价 DSH 的 CLEARED 哨兵），从
 * 未注入过的会话（状态 `none`）不得出现任何相关提示。
 *
 * 开关源是独立的偏好 `tts_write_for_speech`（默认关闭），与朗读总开关 `tts_enabled` 无关：
 * 关闭注入不影响朗读，回复保持平常写法。
 *
 * 缓存不变量：提示写入 opener 即进入历史，位置随历史固定——跨回合请求前缀不因它移动，
 * 服务端前缀缓存零损失；被摘要覆盖后由 [decide] 的 [rearmNeeded] 在下一轮重新落位一次。
 */
object TtsPromptInjection {

    /** 开启语：状态进入开启时写入一次，随消息持久化，此后由历史携带（措辞依据「语音提示调研.md」§4 定稿）。 */
    const val ENABLE_TEXT =
        "语音朗读已开启，此后回复会被朗读。请按听感书写：用口语短句，一句一个意思；" +
            "不用列表、表格、代码块、加粗和表情符号；数字、单位与缩写按读音写全；" +
            "如需给网址或出处，先用一句话说明其内容，再放在回复最末尾。"

    /** 恢复语：仅对注入过的会话在关闭后的下一轮写入一次，之后不再提。 */
    const val RESTORE_TEXT =
        "语音朗读已关闭，此前的朗读书写要求作废。此后按普通书面语回复即可，不必再考虑朗读。"

    /** 一轮的注入判定：[text] 为本轮 opener 应写入的提示文本（null = 不写入），[newState] 为落盘的新状态。 */
    data class Decision(val text: String?, val newState: String)

    /**
     * 状态机判定（回合开局、opener 已在正文时调用一次）：
     *
     * - 开关开 + 状态非 `on`：写入开启语，状态记 `on`；
     * - 开关开 + 状态 `on`：不再写入（历史里已带开启语，重复写入只会膨胀）；
     * - 开关开 + 状态 `on` 且 [rearmNeeded]（最后一次开启语已被摘要覆盖）：重新写入一次开启语；
     * - 开关关 + `on`：写入一次恢复语，状态记 `off-pending`（回合内中途关闭也归入下一轮提示）；
     * - 开关关 + `off-pending`：不再写入，状态归位 `none`；
     * - 开关关 + `none`：什么都不做——老会话不误报。
     *
     * 不认识的旧值按 `none` 处理，与旧数据缺键同口径。
     */
    fun decide(switchOn: Boolean, state: String, rearmNeeded: Boolean = false): Decision {
        if (switchOn) {
            val rearm = rearmNeeded && state == SessionPreference.TTS_PROMPT_ON
            return if (state != SessionPreference.TTS_PROMPT_ON || rearm) {
                Decision(ENABLE_TEXT, SessionPreference.TTS_PROMPT_ON)
            } else {
                Decision(null, SessionPreference.TTS_PROMPT_ON)
            }
        }
        return when (SessionPreference.ttsPromptStateOrNull(state)) {
            SessionPreference.TTS_PROMPT_ON -> Decision(RESTORE_TEXT, SessionPreference.TTS_PROMPT_OFF_PENDING)
            SessionPreference.TTS_PROMPT_OFF_PENDING -> Decision(null, SessionPreference.TTS_PROMPT_NONE)
            else -> Decision(null, SessionPreference.TTS_PROMPT_NONE)
        }
    }
}
