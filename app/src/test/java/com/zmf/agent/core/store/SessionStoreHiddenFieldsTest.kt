package com.zmf.agent.core.store

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 隐藏子会话字段的本机格式兼容：旧数据缺省主会话、子会话字段往返、缺省不写键。 */
class SessionStoreHiddenFieldsTest {

    private fun legacyFields(): JSONObject = JSONObject().put("id", "1")

    @Test
    fun `legacy file defaults to main session`() {
        val session = SessionStore.sessionFromFields(legacyFields(), emptyList())!!
        assertEquals(SESSION_KIND_MAIN, session.kind)
        assertEquals("", session.parentSessionId)
        assertEquals("", session.subagentId)
        assertFalse(session.isSubagentSession())
    }

    @Test
    fun `subagent fields round trip`() {
        val fields = legacyFields()
            .put("kind", SESSION_KIND_SUBAGENT)
            .put("parentSessionId", "100")
            .put("subagentId", "sa-1-abcd")
        val session = SessionStore.sessionFromFields(fields, emptyList())!!
        assertTrue(session.isSubagentSession())
        assertEquals("100", session.parentSessionId)
        assertEquals("sa-1-abcd", session.subagentId)

        val back = SessionStore.sessionFromFields(
            SessionStore.sessionFieldsToJson(session), emptyList()
        )!!
        assertTrue(back.isSubagentSession())
        assertEquals("100", back.parentSessionId)
        assertEquals("sa-1-abcd", back.subagentId)
    }

    @Test
    fun `main defaults are not written and subagent fields are`() {
        val plain = SessionStore.sessionFromFields(legacyFields(), emptyList())!!
        val plainJson = SessionStore.sessionFieldsToJson(plain)
        assertFalse(plainJson.has("kind"))
        assertFalse(plainJson.has("parentSessionId"))
        assertFalse(plainJson.has("subagentId"))

        val child = plain.copy(
            kind = SESSION_KIND_SUBAGENT,
            parentSessionId = "100",
            subagentId = "sa-1-abcd"
        )
        val childJson = SessionStore.sessionFieldsToJson(child)
        assertEquals(SESSION_KIND_SUBAGENT, childJson.optString("kind"))
        assertEquals("100", childJson.optString("parentSessionId"))
        assertEquals("sa-1-abcd", childJson.optString("subagentId"))
    }

    @Test
    fun `defaults are registered for diff patches`() {
        assertEquals(SESSION_KIND_MAIN, SessionStore.DEFAULT_FIELDS["kind"])
        assertEquals("", SessionStore.DEFAULT_FIELDS["parentSessionId"])
        assertEquals("", SessionStore.DEFAULT_FIELDS["subagentId"])
    }
}
