package com.zmf.agent.core.prefs

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 朗读偏好的缺省值。
 *
 * 为什么测常量而不是直接读偏好：读写走 `SharedPreferences`，需要 Android 运行时，
 * 本工程没有引入 Robolectric，单元测试跑不了设备侧 API。缺省值因此以常量的形式公开，
 * 由状态机的用例把它喂进判定（见 `TtsPromptInjectionTest.defaultPreferenceKeepsFreshSessionSilent`），
 * 两条用例合起来固定「默认不改写、朗读照常」这一口径。
 */
class TtsPrefsTest {

    /** 「按朗读改写回复」默认关闭：用户没主动开启，助手不改变原本的书写方式。 */
    @Test
    fun writeForSpeechDefaultsToOff() {
        assertFalse(TtsPrefs.DEFAULT_WRITE_FOR_SPEECH)
    }

    /** 朗读总开关默认开启：注入开关拆分出去之后，朗读本身不受影响。 */
    @Test
    fun speechItselfDefaultsToOn() {
        assertTrue(TtsPrefs.DEFAULT_ENABLED)
    }

    /** 两个开关相互独立：缺省值不同，任何一方都不能代表另一方。 */
    @Test
    fun theTwoSwitchesDoNotShareADefault() {
        assertNotEquals(TtsPrefs.DEFAULT_ENABLED, TtsPrefs.DEFAULT_WRITE_FOR_SPEECH)
    }
}
