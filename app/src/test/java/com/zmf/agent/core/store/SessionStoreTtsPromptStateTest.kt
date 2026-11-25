package com.zmf.agent.core.store

import com.zmf.agent.core.model.SessionPreference
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 语音朗读提示状态字段的落盘兼容（第十四批）：
 * 旧数据缺键按 `none` 读；不认识的值同样归 `none`；非缺省值才写入 JSON。
 */
class SessionStoreTtsPromptStateTest {

    /** 构造一份仅含 id 的字段 JSON（等同旧版本落盘：没有 ttsPromptState 键）。 */
    private fun legacyFields(): JSONObject = JSONObject().put("id", "1")

    /** 旧数据缺键：读取为 `none`，从未注入过的会话在关闭后不会误报恢复语。 */
    @Test
    fun legacyFieldWithoutKeyReadsAsNone() {
        val session = SessionStore.sessionFromFields(legacyFields(), emptyList())
        assertEquals(SessionPreference.TTS_PROMPT_NONE, session?.ttsPromptState)
    }

    /** 三种合法取值都能读回；`on` 与 `off-pending` 是注入过的证据。 */
    @Test
    fun knownStatesRoundTrip() {
        for (state in listOf(
            SessionPreference.TTS_PROMPT_NONE,
            SessionPreference.TTS_PROMPT_ON,
            SessionPreference.TTS_PROMPT_OFF_PENDING
        )) {
            val fields = legacyFields().put("ttsPromptState", state)
            assertEquals(state, SessionStore.sessionFromFields(fields, emptyList())?.ttsPromptState)
        }
    }

    /** 不认识的落盘值按 `none` 处理，与缺键同口径。 */
    @Test
    fun unknownValueFallsBackToNone() {
        val fields = legacyFields().put("ttsPromptState", "garbage")
        assertEquals(SessionPreference.TTS_PROMPT_NONE, SessionStore.sessionFromFields(fields, emptyList())?.ttsPromptState)
    }

    /** 消息级 ttsNotice 字段：有值才写、读回一致（与 runtimeSnapshot 同款「有值才写」）。 */
    @Test
    fun messageTtsNoticeRoundTrip() {
        val plain = com.zmf.agent.core.model.ChatMessage(role = "user", content = "发送前先确认目录存在")
        val plainJson = SessionStore.messageToJson(plain)
        assertFalse(plainJson.has("ttsNotice"))
        val carried = plain.copy(ttsNotice = "语音朗读已开启")
        val carriedJson = SessionStore.messageToJson(carried)
        assertEquals("语音朗读已开启", carriedJson.optString("ttsNotice"))
        val back = SessionStore.messageFromJson(carriedJson)
        assertEquals("语音朗读已开启", back?.ttsNotice)
    }

    /** 缺省值不写键（旧文件不因升级增大）；非缺省值写入。 */
    @Test
    fun serializationOmitsDefaultAndWritesNonDefault() {
        val none = SessionStore.sessionFromFields(legacyFields(), emptyList())!!
        val noneJson = SessionStore.sessionFieldsToJson(none)
        assertFalse(noneJson.has("ttsPromptState"))

        val on = none.copy(ttsPromptState = SessionPreference.TTS_PROMPT_ON)
        val onJson = SessionStore.sessionFieldsToJson(on)
        assertEquals(SessionPreference.TTS_PROMPT_ON, onJson.optString("ttsPromptState"))

        // 回到缺省值的变化也要落盘（差分按缺省值补齐后比较）
        assertTrue(SessionStore.DEFAULT_FIELDS.containsKey("ttsPromptState"))
        assertEquals(SessionPreference.TTS_PROMPT_NONE, SessionStore.DEFAULT_FIELDS["ttsPromptState"])
    }
}
