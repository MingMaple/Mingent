package com.zmf.agent.capability.prompt

import com.zmf.agent.core.model.SessionPreference
import com.zmf.agent.core.prefs.TtsPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 语音朗读提示的状态机判定（第十四批，DSH retained-diff 语义）：
 * 开启态只在状态变化时写入一次开启语（此后由历史携带，不重复写入）；
 * 关闭后仅对注入过的会话写入一次恢复语；从未注入过的会话不误报；
 * 最后一次开启语被摘要覆盖时在本轮重新写入一次（rearm）。
 */
class TtsPromptInjectionTest {

    /** 开关开 + 未注入（`none`）：写入开启语并记 `on`。 */
    @Test
    fun switchOnFromNoneInjectsEnable() {
        val decision = TtsPromptInjection.decide(
            switchOn = true,
            state = SessionPreference.TTS_PROMPT_NONE
        )
        assertEquals(TtsPromptInjection.ENABLE_TEXT, decision.text)
        assertEquals(SessionPreference.TTS_PROMPT_ON, decision.newState)
    }

    /** 开关开 + 已是 `on`：不再写入（历史里已带开启语，retained-diff 语义）。 */
    @Test
    fun switchOnAlreadyArmedWritesNothing() {
        val decision = TtsPromptInjection.decide(
            switchOn = true,
            state = SessionPreference.TTS_PROMPT_ON
        )
        assertNull(decision.text)
        assertEquals(SessionPreference.TTS_PROMPT_ON, decision.newState)
    }

    /** 开关开 + `on` + 最后一次开启语已被摘要覆盖：重新写入一次开启语（rearm）。 */
    @Test
    fun switchOnRearmsAfterSummaryCoversNotice() {
        val decision = TtsPromptInjection.decide(
            switchOn = true,
            state = SessionPreference.TTS_PROMPT_ON,
            rearmNeeded = true
        )
        assertEquals(TtsPromptInjection.ENABLE_TEXT, decision.text)
        assertEquals(SessionPreference.TTS_PROMPT_ON, decision.newState)
    }

    /** 开关开 + `off-pending`（关闭后又重新开启）：写入开启语并记 `on`。 */
    @Test
    fun switchOnFromPendingReinjectsEnable() {
        val decision = TtsPromptInjection.decide(
            switchOn = true,
            state = SessionPreference.TTS_PROMPT_OFF_PENDING
        )
        assertEquals(TtsPromptInjection.ENABLE_TEXT, decision.text)
        assertEquals(SessionPreference.TTS_PROMPT_ON, decision.newState)
    }

    /** 开关关 + `on`：写入一次恢复语，状态记 `off-pending`。 */
    @Test
    fun switchOffAfterOnWritesRestoreOnce() {
        val decision = TtsPromptInjection.decide(switchOn = false, state = SessionPreference.TTS_PROMPT_ON)
        assertEquals(TtsPromptInjection.RESTORE_TEXT, decision.text)
        assertEquals(SessionPreference.TTS_PROMPT_OFF_PENDING, decision.newState)
    }

    /** 开关关 + `off-pending`：恢复语已写入过，本回合不写，状态归位 `none`。 */
    @Test
    fun switchOffPendingSettlesToNoneWithoutNotice() {
        val decision = TtsPromptInjection.decide(
            switchOn = false,
            state = SessionPreference.TTS_PROMPT_OFF_PENDING
        )
        assertNull(decision.text)
        assertEquals(SessionPreference.TTS_PROMPT_NONE, decision.newState)
    }

    /** 开关关 + `none`：什么都不做（老会话不误报），状态保持 `none` 不产生写入。 */
    @Test
    fun switchOffNeverInjectedStaysSilent() {
        val decision = TtsPromptInjection.decide(switchOn = false, state = SessionPreference.TTS_PROMPT_NONE)
        assertNull(decision.text)
        assertEquals(SessionPreference.TTS_PROMPT_NONE, decision.newState)
    }

    /** 开关关 + 不认识的旧值：按 `none` 处理，不写入、归位 `none`。 */
    @Test
    fun unknownLegacyStateFallsBackToNone() {
        val decision = TtsPromptInjection.decide(switchOn = false, state = "legacy-value")
        assertNull(decision.text)
        assertEquals(SessionPreference.TTS_PROMPT_NONE, decision.newState)
    }

    /**
     * 偏好缺省值直接喂进状态机：新会话（`none`）在缺省值下不产生任何提示。
     *
     * 这条测的是「新会话零干扰」的代码侧前提——缺省值一旦被改成开启，
     * 所有未主动开启的会话都会凭空多出一条开启语，本条立即失败。
     */
    @Test
    fun defaultPreferenceKeepsFreshSessionSilent() {
        val decision = TtsPromptInjection.decide(
            switchOn = TtsPrefs.DEFAULT_WRITE_FOR_SPEECH,
            state = SessionPreference.TTS_PROMPT_NONE
        )
        assertNull(decision.text)
        assertEquals(SessionPreference.TTS_PROMPT_NONE, decision.newState)
    }

    /** 文案长度上限：开启语 ≤120 字、恢复语 ≤80 字（与委派口径一致）。 */
    @Test
    fun textsStayWithinLengthBudget() {
        assertTrue(TtsPromptInjection.ENABLE_TEXT.length <= 120)
        assertTrue(TtsPromptInjection.RESTORE_TEXT.length <= 80)
    }

    /** 全流程演练：开启写一次 → 连续开启轮不再写 → 关闭轮写一次恢复 → 再下一轮无。 */
    @Test
    fun fullCycleWritesExactlyOncePerTransition() {
        var state = SessionPreference.TTS_PROMPT_NONE
        // 开启：写一次开启语
        val on = TtsPromptInjection.decide(switchOn = true, state = state)
        assertEquals(TtsPromptInjection.ENABLE_TEXT, on.text)
        state = on.newState
        // 后续开启轮：历史已携带，不再写
        repeat(2) {
            val keep = TtsPromptInjection.decide(switchOn = true, state = state)
            assertNull(keep.text)
            state = keep.newState
        }
        assertEquals(SessionPreference.TTS_PROMPT_ON, state)
        // 关闭后的下一轮：恰一次恢复语
        val restore = TtsPromptInjection.decide(switchOn = false, state = state)
        assertEquals(TtsPromptInjection.RESTORE_TEXT, restore.text)
        state = restore.newState
        // 再下一轮：无任何写入
        val after = TtsPromptInjection.decide(switchOn = false, state = state)
        assertNull(after.text)
        assertEquals(SessionPreference.TTS_PROMPT_NONE, after.newState)
    }
}
