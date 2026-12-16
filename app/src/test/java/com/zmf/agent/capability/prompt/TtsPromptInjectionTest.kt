package com.zmf.agent.capability.prompt

import com.zmf.agent.core.model.SessionPreference
import com.zmf.agent.core.prefs.TtsPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 朗读口径的注入判定（2026-11-27 定稿）：
 *
 * - 只在**切换**时写一次，写在当轮 opener 上，此后随历史携带（每轮零成本）；
 * - 开启写完整的朗读策略，关闭写完整的普通写作策略；两份都是完整口径，不采用「一份策略加一句撤销」；
 * - 没用过这个功能的会话零注入；
 * - 状态表两列：`state` 与 `at`（提示的绝对序号），每轮只做整数比较判断是否仍生效。
 */
class TtsPromptInjectionTest {

    private fun decide(
        switchOn: Boolean,
        state: String = SessionPreference.TTS_PROMPT_NONE,
        at: Int = -1,
        total: Int = 10,
        covered: Int = 0,
        opener: Int = 10
    ) = TtsPromptInjection.decide(switchOn, state, at, total, covered, opener)

    /** 开启且历史里没有生效的朗读口径：写一次，记 `on` 与序号。 */
    @Test
    fun switchOnWritesSpeakPolicyOnceAndRecordsOrdinal() {
        val d = decide(switchOn = true, opener = 10)
        assertEquals(TtsPromptInjection.SPEAK_STYLE_LINE, d.text)
        assertEquals(TtsPromptInjection.KIND_SPEAK, d.kind)
        assertEquals(SessionPreference.TTS_PROMPT_ON, d.newState)
        assertEquals(10, d.newAt)
    }

    /** 已生效（状态 `on` 且序号仍在发送范围内）：不再写，避免历史膨胀。 */
    @Test
    fun alreadyArmedWritesNothing() {
        val d = decide(switchOn = true, state = SessionPreference.TTS_PROMPT_ON, at = 3)
        assertNull(d.text)
        assertEquals(SessionPreference.TTS_PROMPT_ON, d.newState)
        assertEquals(3, d.newAt)
    }

    /** 关闭且历史里有生效的朗读口径：写一次完整的普通写作策略，状态归 `none`。 */
    @Test
    fun switchOffWritesFullPlainPolicyOnce() {
        val d = decide(switchOn = false, state = SessionPreference.TTS_PROMPT_ON, at = 3, opener = 12)
        assertEquals(TtsPromptInjection.PLAIN_STYLE_LINE, d.text)
        assertEquals(TtsPromptInjection.KIND_PLAIN, d.kind)
        assertEquals(SessionPreference.TTS_PROMPT_NONE, d.newState)
        assertEquals(12, d.newAt)
    }

    /** 关闭且没有生效的口径：零注入——关闭态对没用过该功能的会话不产生任何文本。 */
    @Test
    fun switchOffWithoutArmedPolicyInjectsNothing() {
        val d = decide(switchOn = false, state = SessionPreference.TTS_PROMPT_NONE, at = -1)
        assertNull(d.text)
        assertEquals(SessionPreference.TTS_PROMPT_NONE, d.newState)
        assertEquals(-1, d.newAt)
    }

    /** 缺省偏好（默认关闭）下新会话零注入。 */
    @Test
    fun defaultPreferenceLeavesFreshSessionUntouched() {
        val d = decide(switchOn = TtsPrefs.DEFAULT_WRITE_FOR_SPEECH)
        assertNull(d.text)
    }

    /** 提示被回滚裁掉（序号越界）：视为已无口径，开关还开着时重新注入。 */
    @Test
    fun rolledBackNoticeIsReinjected() {
        val d = decide(switchOn = true, state = SessionPreference.TTS_PROMPT_ON, at = 30, total = 12)
        assertEquals(TtsPromptInjection.SPEAK_STYLE_LINE, d.text)
        assertEquals(SessionPreference.TTS_PROMPT_ON, d.newState)
    }

    /** 提示被摘要覆盖（序号落在分界之前）：同上，重新注入。 */
    @Test
    fun compactedNoticeIsReinjected() {
        val d = decide(switchOn = true, state = SessionPreference.TTS_PROMPT_ON, at = 3, covered = 8)
        assertEquals(TtsPromptInjection.SPEAK_STYLE_LINE, d.text)
    }

    /**
     * 关闭态 + 提示已被摘要覆盖：不写。
     *
     * 摘要已把那条朗读口径挡在发送范围之外，模型本来就看到它了，没有需要撤销的内容；
     * 此时再写一份普通写作策略等于给「从没用过该功能」的会话也加一段口径。
     */
    @Test
    fun switchOffAfterCompactionWritesNothing() {
        val d = decide(switchOn = false, state = SessionPreference.TTS_PROMPT_ON, at = 3, covered = 8)
        assertNull(d.text)
        assertEquals(SessionPreference.TTS_PROMPT_NONE, d.newState)
        assertEquals(-1, d.newAt)
    }

    /** 旧数据状态 `off-pending`：按「历史里无生效口径」处理。 */
    @Test
    fun legacyPendingStateTreatedAsNoPolicy() {
        assertEquals(
            SessionPreference.TTS_PROMPT_NONE,
            TtsPromptInjection.effectiveState(SessionPreference.TTS_PROMPT_OFF_PENDING, 3, 10, 0)
        )
    }

    /** 开关的与：任一关闭都不算开启。 */
    @Test
    fun activeRequiresBothSwitches() {
        assertTrue(TtsPromptInjection.active(writeForSpeech = true, ttsEnabled = true))
        assertTrue(!TtsPromptInjection.active(writeForSpeech = true, ttsEnabled = false))
        assertTrue(!TtsPromptInjection.active(writeForSpeech = false, ttsEnabled = true))
    }

    /** 两份文案都要能长期挂在历史里：朗读 ≤200 字、普通 ≤140 字。 */
    @Test
    fun textsStayWithinLengthBudget() {
        assertTrue(TtsPromptInjection.SPEAK_STYLE_LINE.length <= 200)
        assertTrue(TtsPromptInjection.PLAIN_STYLE_LINE.length <= 140)
    }

    /** 普通写作策略必须是正向口径：写清现在**可以**用什么。 */
    @Test
    fun plainPolicyStatesWhatIsAllowed() {
        val text = TtsPromptInjection.PLAIN_STYLE_LINE
        assertTrue(text.contains("列表"))
        assertTrue(text.contains("表格"))
        assertTrue(text.contains("代码块"))
        assertTrue(!text.startsWith("语音朗读已关闭"))
    }

    /** 全流程：开（写一次）→ 继续开（不写）→ 关（写一次普通）→ 继续关（不写）。 */
    @Test
    fun fullCycleWritesExactlyOncePerTransition() {
        val on = decide(switchOn = true, opener = 4)
        assertEquals(TtsPromptInjection.SPEAK_STYLE_LINE, on.text)
        val keep = decide(switchOn = true, state = on.newState, at = on.newAt, total = 6)
        assertNull(keep.text)
        val off = decide(switchOn = false, state = keep.newState, at = keep.newAt, total = 8, opener = 8)
        assertEquals(TtsPromptInjection.PLAIN_STYLE_LINE, off.text)
        val after = decide(switchOn = false, state = off.newState, at = off.newAt, total = 10)
        assertNull(after.text)
    }
}
