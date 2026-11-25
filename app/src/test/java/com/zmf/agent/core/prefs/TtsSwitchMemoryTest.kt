package com.zmf.agent.core.prefs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 朗读总开关与两个子开关的联动。
 *
 * 读写走 `SharedPreferences`，需要 Android 运行时；此处只测纯函数 [TtsPrefs.resolveMasterSwitch]，
 * 覆盖「关→记→开→恢复」与「未记忆回默认」两条口径。
 */
class TtsSwitchMemoryTest {

    private val on = TtsPrefs.ChildSwitches(writeForSpeech = true, autoSpeak = true)
    private val off = TtsPrefs.ChildSwitches(writeForSpeech = false, autoSpeak = false)

    /** 关闭总开关：两个子开关置 false，当前值进入记忆。 */
    @Test
    fun disablingMasterClearsChildrenAndRemembersThem() {
        val result = TtsPrefs.resolveMasterSwitch(enable = false, current = on, remembered = null)
        assertEquals(off, result.children)
        assertEquals(on, result.memory)
    }

    /** 再开启总开关：按记忆恢复两个子开关。 */
    @Test
    fun enablingMasterRestoresRememberedChildren() {
        val remembered = TtsPrefs.ChildSwitches(writeForSpeech = true, autoSpeak = false)
        val result = TtsPrefs.resolveMasterSwitch(enable = true, current = off, remembered = remembered)
        assertEquals(remembered, result.children)
        // 开启不重写记忆：下次关闭仍以当时的实际取值为准
        assertEquals(remembered, result.memory)
    }

    /** 从未关闭过总开关（旧数据）：按各自缺省值恢复，不出现空状态。 */
    @Test
    fun enablingMasterWithoutMemoryFallsBackToDefaults() {
        val result = TtsPrefs.resolveMasterSwitch(enable = true, current = off, remembered = null)
        assertEquals(TtsPrefs.ChildSwitches.DEFAULTS, result.children)
        assertFalse(result.children.writeForSpeech)
        assertFalse(result.children.autoSpeak)
        assertNull(result.memory)
    }

    /** 关→记→开：一轮往返后子开关回到关闭前的取值。 */
    @Test
    fun offThenOnRoundTripRestoresPreviousState() {
        val before = TtsPrefs.ChildSwitches(writeForSpeech = false, autoSpeak = true)
        val closed = TtsPrefs.resolveMasterSwitch(enable = false, current = before, remembered = null)
        val reopened = TtsPrefs.resolveMasterSwitch(
            enable = true,
            current = closed.children,
            remembered = closed.memory
        )
        assertEquals(before, reopened.children)
    }
}
