package com.zmf.agent.core.store

import com.zmf.agent.core.model.ChatMessage
import com.zmf.agent.core.model.FigureRef
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `ChatMessage.figures` 的落盘兼容：
 * 旧会话缺键读为空列表；非空才写键；写入后读回保持路径与标题；空列表不落盘。
 */
class SessionStoreFigureTest {

    @Test
    fun `legacy message without figures reads as empty list`() {
        val legacy = JSONObject()
            .put("role", "assistant")
            .put("content", "旧回复")
        val message = SessionStore.messageFromJson(legacy)!!
        assertTrue(message.figures.isEmpty())
    }

    @Test
    fun `figures round trip keeps source image and optional title`() {
        val figures = listOf(
            FigureRef("figures/a.figure.json", "figures/a.png", "分数除法"),
            FigureRef("figures/b.figure.json", "figures/b.png")
        )
        val message = ChatMessage(role = "assistant", content = "见图示", figures = figures)
        val json = SessionStore.messageToJson(message)
        assertTrue(json.has("figures"))
        val array = json.getJSONArray("figures")
        assertEquals(2, array.length())
        assertFalse(array.getJSONObject(1).has("title"))

        val back = SessionStore.messageFromJson(json)!!
        assertEquals(figures, back.figures)
    }

    @Test
    fun `empty figures are not written and old keys stay untouched`() {
        val plain = ChatMessage(role = "assistant", content = "普通回复")
        val json = SessionStore.messageToJson(plain)
        assertFalse(json.has("figures"))
        assertEquals("assistant", json.getString("role"))
        assertEquals("普通回复", json.getString("content"))
        assertNull(json.opt("figures"))
    }

    @Test
    fun `malformed figure entries are skipped without dropping valid ones`() {
        val raw = JSONObject()
            .put("role", "assistant")
            .put("content", "混合")
            .put(
                "figures",
                org.json.JSONArray()
                    .put(JSONObject().put("source", "figures/a.figure.json").put("image", "figures/a.png"))
                    .put(JSONObject().put("source", "").put("image", "figures/b.png"))
                    .put(JSONObject().put("source", "figures/c.figure.json").put("image", ""))
                    .put("not-an-object")
            )
        val message = SessionStore.messageFromJson(raw)!!
        assertEquals(1, message.figures.size)
        assertEquals("figures/a.png", message.figures[0].image)
    }
}
