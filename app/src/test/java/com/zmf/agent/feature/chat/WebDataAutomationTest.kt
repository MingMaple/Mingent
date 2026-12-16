package com.zmf.agent.feature.chat

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Web 数据端口载荷的纯逻辑：书签顺序/主页显示、上移计划与待处理下载。 */
class WebDataAutomationTest {

    private val bookmarks = listOf(
        WebBookmarkEntry("https://a.com", "A", 1, homeVisible = true),
        WebBookmarkEntry("https://b.com", "B", 2, homeVisible = false),
        WebBookmarkEntry("https://c.com", "C", 3, homeVisible = true)
    )

    @Test
    fun `bookmark list carries global order and home visibility`() {
        val all = bookmarkListJson(bookmarks, query = null, limit = 10)
        assertEquals(3, all.length())
        assertEquals(1, all.getJSONObject(0).getInt("order"))
        assertEquals(true, all.getJSONObject(0).getBoolean("home_visible"))
        assertEquals(2, all.getJSONObject(1).getInt("order"))
        assertEquals(false, all.getJSONObject(1).getBoolean("home_visible"))
    }

    @Test
    fun `filtered bookmark list keeps global order`() {
        val filtered = bookmarkListJson(bookmarks, query = "B", limit = 10)
        assertEquals(1, filtered.length())
        val item = filtered.getJSONObject(0)
        assertEquals("https://b.com", item.getString("url"))
        assertEquals(2, item.getInt("order"))
    }

    @Test
    fun `bookmark move plan handles first middle and missing`() {
        val first = planBookmarkMoveUp(bookmarks, "https://a.com")
        assertTrue(first.found)
        assertTrue(!first.moved)
        assertEquals(1, first.order)

        val middle = planBookmarkMoveUp(bookmarks, "https://b.com")
        assertTrue(middle.found)
        assertTrue(middle.moved)
        assertEquals(1, middle.order)

        val missing = planBookmarkMoveUp(bookmarks, "https://missing.com")
        assertTrue(!missing.found)
        assertEquals(0, missing.order)
        assertEquals(0, bookmarkOrderOf(bookmarks, "https://missing.com"))
    }

    @Test
    fun `pending downloads payload carries url name mime tab and time`() {
        val array = pendingDownloadsJson(
            listOf(
                PendingDownloadItem(
                    tabId = 42,
                    url = "https://e.com/a.pdf",
                    name = "a.pdf",
                    mime = "application/pdf",
                    time = 1234L
                )
            )
        )
        assertEquals(1, array.length())
        val item: JSONObject = array.getJSONObject(0)
        assertEquals("42", item.getString("tab_id"))
        assertEquals("https://e.com/a.pdf", item.getString("url"))
        assertEquals("a.pdf", item.getString("name"))
        assertEquals("application/pdf", item.getString("mime"))
        assertEquals(1234L, item.getLong("time"))
        assertTrue(pendingDownloadsJson(emptyList()).length() == 0)
    }
}
