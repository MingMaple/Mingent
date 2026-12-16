package com.zmf.agent.core.store

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SessionStoreWaterFieldsTest {

    private fun legacyFields(): JSONObject = JSONObject().put("id", "1")

    @Test
    fun `legacy file reads water defaults`() {
        val session = SessionStore.sessionFromFields(legacyFields(), emptyList())!!
        assertEquals(0, session.waterPromptTokens)
        assertEquals(-1, session.waterAnchorIndex)
        assertEquals("", session.waterRoute)
    }

    @Test
    fun `water fields round trip and defaults stay absent`() {
        val plain = SessionStore.sessionFromFields(legacyFields(), emptyList())!!
        val plainJson = SessionStore.sessionFieldsToJson(plain)
        assertFalse(plainJson.has("waterPromptTokens"))
        assertFalse(plainJson.has("waterAnchorIndex"))
        assertFalse(plainJson.has("waterRoute"))

        val used = plain.copy(waterPromptTokens = 1200, waterAnchorIndex = 7, waterRoute = "deepseek|deepseek-flash")
        val json = SessionStore.sessionFieldsToJson(used)
        assertEquals(1200, json.optInt("waterPromptTokens"))
        assertEquals(7, json.optInt("waterAnchorIndex"))
        assertEquals("deepseek|deepseek-flash", json.optString("waterRoute"))
        val back = SessionStore.sessionFromFields(json, emptyList())!!
        assertEquals(used.waterPromptTokens, back.waterPromptTokens)
        assertEquals(used.waterAnchorIndex, back.waterAnchorIndex)
        assertEquals(used.waterRoute, back.waterRoute)
    }

    @Test
    fun `water defaults are registered for diff patches`() {
        assertEquals(0, SessionStore.DEFAULT_FIELDS["waterPromptTokens"])
        assertEquals(-1, SessionStore.DEFAULT_FIELDS["waterAnchorIndex"])
        assertEquals("", SessionStore.DEFAULT_FIELDS["waterRoute"])
    }
}
