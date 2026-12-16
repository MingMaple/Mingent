package com.zmf.agent.capability.tools.browser

import com.zmf.agent.capability.port.DomResult
import com.zmf.agent.capability.tools.browser.browser_bookmarks.runBookmarkAction
import com.zmf.agent.capability.tools.browser.browser_downloads.runDownloadAction
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 书签与下载工具的新动作分派：纯参数校验 + 端口回调，不依赖 Android WebView。 */
class BrowserWebActionsTest {

    @Test
    fun `bookmark set_home_visible forwards url and boolean`() = runBlocking {
        var gotUrl = ""
        var gotVisible = true
        val result = runBookmarkAction(
            args = JSONObject("""{"action":"set_home_visible","url":"https://a.com","home_visible":false}"""),
            onList = { _, _ -> error("不应调用 list") },
            onAdd = { _, _ -> error("不应调用 add") },
            onRename = { _, _ -> error("不应调用 rename") },
            onRemove = { _, _ -> error("不应调用 remove") },
            onSetHomeVisible = { url, visible ->
                gotUrl = url
                gotVisible = visible
                DomResult.Ok("""{"ok":true}""")
            },
            onMoveUp = { error("不应调用 move_up") }
        )
        assertTrue(result is DomResult.Ok)
        assertEquals("https://a.com", gotUrl)
        assertEquals(false, gotVisible)
    }

    @Test
    fun `bookmark set_home_visible requires boolean home_visible`() = runBlocking {
        val result = runBookmarkAction(
            args = JSONObject("""{"action":"set_home_visible","url":"https://a.com"}"""),
            onList = { _, _ -> error("不应调用") },
            onAdd = { _, _ -> error("不应调用") },
            onRename = { _, _ -> error("不应调用") },
            onRemove = { _, _ -> error("不应调用") },
            onSetHomeVisible = { _, _ -> error("不应调用") },
            onMoveUp = { error("不应调用") }
        )
        assertEquals("E_INVALID_ARGUMENT", (result as DomResult.Failure).code)
    }

    @Test
    fun `bookmark move_up forwards url and missing url is rejected`() = runBlocking {
        var gotUrl = ""
        val ok = runBookmarkAction(
            args = JSONObject("""{"action":"move_up","url":"https://b.com"}"""),
            onList = { _, _ -> error("不应调用") },
            onAdd = { _, _ -> error("不应调用") },
            onRename = { _, _ -> error("不应调用") },
            onRemove = { _, _ -> error("不应调用") },
            onSetHomeVisible = { _, _ -> error("不应调用") },
            onMoveUp = { url ->
                gotUrl = url
                DomResult.Ok("""{"ok":true,"moved":true}""")
            }
        )
        assertTrue(ok is DomResult.Ok)
        assertEquals("https://b.com", gotUrl)

        val missing = runBookmarkAction(
            args = JSONObject("""{"action":"move_up"}"""),
            onList = { _, _ -> error("不应调用") },
            onAdd = { _, _ -> error("不应调用") },
            onRename = { _, _ -> error("不应调用") },
            onRemove = { _, _ -> error("不应调用") },
            onSetHomeVisible = { _, _ -> error("不应调用") },
            onMoveUp = { error("不应调用") }
        )
        assertEquals("E_INVALID_ARGUMENT", (missing as DomResult.Failure).code)
    }

    @Test
    fun `download pending routes session without id`() = runBlocking {
        var gotSession = ""
        val result = runDownloadAction(
            args = JSONObject("""{"action":"pending"}"""),
            sessionId = "s1",
            onList = { _, _ -> error("不应调用") },
            onPending = { sid ->
                gotSession = sid
                DomResult.Ok("""{"pending":[],"consumed":false}""")
            },
            onClear = { _, _ -> error("不应调用") },
            onAction = { _, _, _, _ -> error("不应调用") }
        )
        assertTrue(result is DomResult.Ok)
        assertEquals("s1", gotSession)
    }

    @Test
    fun `download actions reject unknown action and missing id`() = runBlocking {
        val unknown = runDownloadAction(
            args = JSONObject("""{"action":"bogus"}"""),
            sessionId = "s1",
            onList = { _, _ -> error("不应调用") },
            onPending = { error("不应调用") },
            onClear = { _, _ -> error("不应调用") },
            onAction = { _, _, _, _ -> error("不应调用") }
        )
        assertEquals("E_INVALID_ARGUMENT", (unknown as DomResult.Failure).code)

        val noId = runDownloadAction(
            args = JSONObject("""{"action":"pause"}"""),
            sessionId = "s1",
            onList = { _, _ -> error("不应调用") },
            onPending = { error("不应调用") },
            onClear = { _, _ -> error("不应调用") },
            onAction = { _, _, _, _ -> error("不应调用") }
        )
        assertEquals("E_INVALID_ARGUMENT", (noId as DomResult.Failure).code)
    }
}
