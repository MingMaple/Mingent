package com.zmf.agent.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 搜索引擎判据：网址/搜索分流、查询编码、未知引擎回落默认。 */
class WebSearchTest {

    private val baidu = WebSearchEngines.byId("baidu")
    private val bing = WebSearchEngines.byId("bing")

    @Test
    fun emptyInputReturnsNull() {
        assertNull(WebSearchEngines.resolve("   ", baidu))
    }

    @Test
    fun wordsGoToSelectedEngineWithEncodedQuery() {
        val url = WebSearchEngines.resolve("深色 模式", baidu)!!
        assertTrue(url.startsWith("https://www.baidu.com/s?wd="))
        // 空格编码为 +，中文按 UTF-8 百分号编码（%E6%B7%B1... 开头）
        assertTrue(url.contains("+"))
        assertTrue(url.contains("%E6%B7%B1"))
    }

    @Test
    fun httpAndHttpsInputsAreKeptAsIs() {
        assertEquals("https://example.com/a?b=1", WebSearchEngines.resolve("https://example.com/a?b=1", bing))
        assertEquals("http://example.com", WebSearchEngines.resolve("http://example.com", bing))
    }

    @Test
    fun bareDomainsGetHttps() {
        assertEquals("https://example.com", WebSearchEngines.resolve("example.com", bing))
        assertEquals("https://www.bing.com/search?q=x", WebSearchEngines.resolve("x", bing))
    }

    @Test
    fun localHostsGetHttp() {
        assertEquals("http://localhost:8123/a", WebSearchEngines.resolve("localhost:8123/a", bing))
        assertEquals("http://127.0.0.1:8123/a", WebSearchEngines.resolve("127.0.0.1:8123/a", bing))
    }

    @Test
    fun unknownEngineIdFallsBackToDefault() {
        assertEquals(WebSearchEngines.builtins.first().id, WebSearchEngines.byId("missing").id)
    }

    @Test
    fun templateWithoutPlaceholderStillAppendsQuery() {
        val odd = WebSearchEngine("odd", "奇怪", "https://example.com/search?")
        assertEquals("https://example.com/search?abc", WebSearchEngines.searchUrl(odd, "abc"))
    }

    @Test
    fun customTemplateValidationRejectsBadInput() {
        assertNull(WebSearchEngines.validateTemplate("https://example.com/s?q=%s"))
        assertTrue(WebSearchEngines.validateTemplate("") != null)
        assertTrue(WebSearchEngines.validateTemplate("example.com/s?q=%s") != null)
        assertTrue(WebSearchEngines.validateTemplate("https://example.com/s") != null)
        assertTrue(WebSearchEngines.validateTemplate("https://example.com/s?q= %s") != null)
        assertTrue(WebSearchEngines.validateCustomName("  ") != null)
        assertNull(WebSearchEngines.validateCustomName("示例搜索"))
        assertTrue(WebSearchEngines.validateCustomName("一二三四五六七八九十一二三四五六七") != null)
    }

    @Test
    fun customEngineCodecRoundTripAndDropsBadEntries() {
        val list = listOf(WebSearchEngine("custom-1", "示例", "https://example.com/s?q=%s"))
        assertEquals(list, CustomEngineCodec.decode(CustomEngineCodec.encode(list)))
        val raw = """[{"id":"custom-1","name":"示例","template":"https://a/?q=%s"},""" +
            """{"id":"other","name":"坏","template":"https://b/?q=%s"},""" +
            """{"id":"custom-2","name":"","template":"https://c/?q=%s"}]"""
        val decoded = CustomEngineCodec.decode(raw)
        assertEquals(1, decoded.size)
        assertEquals("custom-1", decoded.first().id)
        assertTrue(CustomEngineCodec.decode(null).isEmpty())
        assertTrue(CustomEngineCodec.decode("not json").isEmpty())
    }

}
