package com.zmf.agent.feature.chat

import com.zmf.agent.core.store.DownloadCodec
import com.zmf.agent.core.store.DownloadRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** web 管理页两张清单的 JSON 编解码：纯逻辑，不依赖 Android 框架。 */
class WebManageStoresTest {

    @Test
    fun `history round trip keeps url title and time`() {
        val entries = listOf(
            WebHistoryEntry("https://example.com/a", "示例页", 1_700_000_000_000),
            WebHistoryEntry("https://example.com/b", "", 1_700_000_001_000)
        )
        val decoded = HistoryCodec.decode(HistoryCodec.encode(entries))
        assertEquals(entries, decoded)
    }

    @Test
    fun `history decode rejects malformed json and blank url`() {
        assertTrue(HistoryCodec.decode(null).isEmpty())
        assertTrue(HistoryCodec.decode("not json").isEmpty())
        val decoded = HistoryCodec.decode("""[{"url":"","title":"t","time":1}]""")
        assertTrue(decoded.isEmpty())
    }

    @Test
    fun `download round trip keeps id name url and time`() {
        val entries = listOf(
            DownloadRecord(101L, "报告.pdf", "https://example.com/report.pdf", 42L)
        )
        val decoded = DownloadCodec.decode(DownloadCodec.encode(entries))
        assertEquals(entries, decoded)
    }

    @Test
    fun `download decode drops entries without valid id`() {
        val decoded = DownloadCodec.decode("""[{"id":0},{"id":-3},{"id":7,"name":"f"}]""")
        assertEquals(1, decoded.size)
        assertEquals(7L, decoded[0].id)
        assertEquals("f", decoded[0].name)
    }
}
