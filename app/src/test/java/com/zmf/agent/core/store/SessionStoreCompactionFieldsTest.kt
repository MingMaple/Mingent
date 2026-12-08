package com.zmf.agent.core.store

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 阶段 2 三个会话字段的落盘兼容：压缩计数、已提示档位、压缩开合标记。
 *
 * 口径与 `ttsPromptState` 同款——旧数据缺键读缺省值、缺省值不写键、非缺省值可往返。
 * 三个字段都是「进程被杀后仍然有效」的那一类判定依据，因此必须真正落盘而不是只在内存里数。
 */
class SessionStoreCompactionFieldsTest {

    /** 等同旧版本落盘：只有 id，没有这三个键。 */
    private fun legacyFields(): JSONObject = JSONObject().put("id", "1")

    @Test
    fun `legacy file reads defaults`() {
        val session = SessionStore.sessionFromFields(legacyFields(), emptyList())!!
        assertEquals(0, session.compactionCount)
        assertEquals("", session.notifiedTier)
        assertFalse(session.compactOpen)
    }

    @Test
    fun `fields round trip`() {
        val fields = legacyFields()
            .put("compactionCount", 3)
            .put("notifiedTier", "advise")
            .put("compactOpen", true)
        val session = SessionStore.sessionFromFields(fields, emptyList())!!
        assertEquals(3, session.compactionCount)
        assertEquals("advise", session.notifiedTier)
        assertTrue(session.compactOpen)

        val back = SessionStore.sessionFromFields(
            SessionStore.sessionFieldsToJson(session), emptyList()
        )!!
        assertEquals(3, back.compactionCount)
        assertEquals("advise", back.notifiedTier)
        assertTrue(back.compactOpen)
    }

    /** 缺省值不写键（旧文件不因升级增大）；非缺省值写入。 */
    @Test
    fun `defaults are not written and non defaults are`() {
        val plain = SessionStore.sessionFromFields(legacyFields(), emptyList())!!
        val plainJson = SessionStore.sessionFieldsToJson(plain)
        assertFalse(plainJson.has("compactionCount"))
        assertFalse(plainJson.has("notifiedTier"))
        assertFalse(plainJson.has("compactOpen"))

        val used = plain.copy(compactionCount = 2, notifiedTier = "soft", compactOpen = true)
        val usedJson = SessionStore.sessionFieldsToJson(used)
        assertEquals(2, usedJson.optInt("compactionCount"))
        assertEquals("soft", usedJson.optString("notifiedTier"))
        assertTrue(usedJson.optBoolean("compactOpen"))
    }

    /**
     * 缺省值必须登记在 `DEFAULT_FIELDS`：差分补丁按该表补齐后比较，
     * 漏登记时「计数归零」「标记翻回 false」这两类变化永远不会落盘。
     */
    @Test
    fun `defaults are registered for diff patches`() {
        assertEquals(0, SessionStore.DEFAULT_FIELDS["compactionCount"])
        assertEquals("", SessionStore.DEFAULT_FIELDS["notifiedTier"])
        assertEquals(false, SessionStore.DEFAULT_FIELDS["compactOpen"])
    }
}
