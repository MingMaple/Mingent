package com.zmf.agent.feature.chat

import com.zmf.agent.core.store.DownloadCodec
import com.zmf.agent.core.store.DownloadRecord
import com.zmf.agent.infra.download.DownloadHub
import com.zmf.agent.infra.download.uniqueNameAgainst
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 下载与标签恢复的纯逻辑：编码兼容、重名规则、标签表编解码。 */
class WebDownloadLogicTest {

    @Test
    fun `download codec round trip keeps managed fields`() {
        val entry = DownloadRecord(
            id = 1_000_000_000_123L,
            name = "报告.pdf",
            url = "https://example.com/report.pdf",
            time = 42L,
            managed = true,
            localUri = "content://media/external/downloads/7",
            doneBytes = 1024L,
            totalBytes = 2048L,
            subDir = "Mingent",
            mimeType = "application/pdf",
            error = "",
            retryable = true,
            scope = "assistant",
            connections = 4,
            targetPath = "/storage/emulated/0/Documents/报告.pdf"
        )
        val decoded = DownloadCodec.decode(DownloadCodec.encode(listOf(entry)))
        assertEquals(listOf(entry), decoded)
    }

    @Test
    fun `old download json decodes with defaults`() {
        val decoded = DownloadCodec.decode("""[{"id":7,"name":"f","url":"https://e.com/f","time":9}]""")
        assertEquals(1, decoded.size)
        val entry = decoded.first()
        assertEquals(7L, entry.id)
        assertEquals(false, entry.managed)
        assertEquals("", entry.localUri)
        assertEquals(-1L, entry.totalBytes)
        assertEquals(0L, entry.doneBytes)
        assertTrue(entry.retryable)
    }

    @Test
    fun `download decode still drops zero id`() {
        val decoded = DownloadCodec.decode("""[{"id":0},{"id":-3},{"id":7,"name":"f"}]""")
        assertEquals(1, decoded.size)
        assertEquals(7L, decoded[0].id)
    }

    @Test
    fun `unique name appends index on conflict`() {
        assertEquals("a.txt", uniqueNameAgainst(emptySet(), "a.txt"))
        assertEquals("a (1).txt", uniqueNameAgainst(setOf("a.txt"), "a.txt"))
        assertEquals("a (2).txt", uniqueNameAgainst(setOf("a.txt", "a (1).txt"), "a.txt"))
        assertEquals("readme (1)", uniqueNameAgainst(setOf("readme"), "readme"))
        assertEquals("a_b.txt", uniqueNameAgainst(emptySet(), "a/b.txt"))
        assertEquals("download", uniqueNameAgainst(emptySet(), "   "))
    }

    @Test
    fun `tab codec round trip keeps urls and active index`() {
        val table = mapOf(
            "s1" to WebTabCodec.Saved(listOf("https://a.com", "https://b.com"), 1),
            "s2" to WebTabCodec.Saved(listOf("http://c.com"), 0)
        )
        assertEquals(table, WebTabCodec.decode(WebTabCodec.encode(table)))
    }

    @Test
    fun `tab codec drops non http urls and clamps active`() {
        val raw = """{"s1":{"urls":["https://a.com","javascript:alert(1)","https://b.com"],"active":9},"s2":{"urls":[]},"s3":{"urls":["file:///x"]}}"""
        val decoded = WebTabCodec.decode(raw)
        assertEquals(1, decoded.size)
        val saved = decoded.getValue("s1")
        assertEquals(listOf("https://a.com", "https://b.com"), saved.urls)
        assertEquals(1, saved.active)
        assertTrue(WebTabCodec.decode(null).isEmpty())
        assertTrue(WebTabCodec.decode("not json").isEmpty())
    }

    @Test
    fun `legacy fail reason maps known codes`() {
        assertEquals("设备空间不足", DownloadHub.downloadFailReason(android.app.DownloadManager.ERROR_INSUFFICIENT_SPACE))
        assertEquals("网络不可用", DownloadHub.downloadFailReason(123456))
    }

    @Test
    fun `site host is normalized and validated`() {
        assertEquals("example.com", normalizeSiteHost("  https://Example.com/a?b=1 "))
        assertEquals("www.baidu.com", normalizeSiteHost("http://www.baidu.com/"))
        assertTrue(isValidSiteHost("example.com"))
        assertTrue(isValidSiteHost("localhost"))
        assertTrue(isValidSiteHost("127.0.0.1"))
        assertTrue(!isValidSiteHost(""))
        assertTrue(!isValidSiteHost("exa mple.com"))
        assertTrue(!isValidSiteHost("a/b"))
    }

    @Test
    fun `cookie name and value validation`() {
        assertTrue(isValidCookieName("sid"))
        assertTrue(!isValidCookieName(""))
        assertTrue(!isValidCookieName("a=b"))
        assertTrue(!isValidCookieName("a;b"))
        assertTrue(!isValidCookieName("a b"))
        assertTrue(isValidCookieValue("abc123"))
        assertTrue(!isValidCookieValue("a;b"))
        assertTrue(!isValidCookieValue("a\nb"))
    }
}
