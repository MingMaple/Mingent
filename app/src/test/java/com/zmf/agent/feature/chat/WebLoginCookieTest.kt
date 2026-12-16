package com.zmf.agent.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 登录（HttpOnly）Cookie 名称记录的纯逻辑：
 * 请求头解析、不可读名称差集、路径候选、合并上限与 JSON 编解码。
 */
class WebLoginCookieTest {

    @Test
    fun `cookie header lookup is case insensitive`() {
        assertEquals("a=1; b=2", cookieHeaderOf(mapOf("cookie" to "a=1; b=2")))
        assertEquals("sid=abc", cookieHeaderOf(mapOf("Accept" to "*/*", "Cookie" to "sid=abc")))
        assertNull(cookieHeaderOf(mapOf("Accept" to "*/*")))
        assertNull(cookieHeaderOf(null))
        assertNull(cookieHeaderOf(emptyMap()))
    }

    @Test
    fun `request cookie names are parsed in order and deduplicated`() {
        assertEquals(listOf("a", "b"), cookieNamesInHeader("a=1; b=2; a=3"))
        assertEquals(listOf("sid"), cookieNamesInHeader("sid=abc"))
        assertTrue(cookieNamesInHeader("\$Version=1; sid=abc").none { it.startsWith("$") })
        assertTrue(cookieNamesInHeader(null).isEmpty())
        assertTrue(cookieNamesInHeader("").isEmpty())
        assertTrue(cookieNamesInHeader("broken; =x; ;").isEmpty())
    }

    @Test
    fun `unreadable names are request names minus readable names`() {
        assertEquals(listOf("sid", "csrf"), unreadableCookieNames(listOf("sid", "theme", "csrf"), listOf("theme")))
        assertEquals(listOf("sid"), unreadableCookieNames(listOf("sid", "sid"), emptyList()))
        assertTrue(unreadableCookieNames(listOf("theme"), listOf("theme")).isEmpty())
        assertTrue(unreadableCookieNames(emptyList(), listOf("theme")).isEmpty())
    }

    @Test
    fun `javascript string result is unescaped and null safe`() {
        assertEquals("a=1; b=2", decodeJavascriptString("\"a=1; b=2\""))
        assertEquals("sid=abc", decodeJavascriptString("\"\\u0073id=abc\""))
        assertEquals("", decodeJavascriptString("\"\""))
        assertEquals("", decodeJavascriptString(null))
        assertEquals("", decodeJavascriptString(""))
        assertEquals("", decodeJavascriptString("null"))
        assertEquals("", decodeJavascriptString("undefined"))
        assertEquals("a=1", decodeJavascriptString("a=1"))
    }

    @Test
    fun `login names are manager plus request minus script readable`() {
        val names = loginCookieNames(
            managerNames = listOf("sid", "theme"),
            requestNames = listOf("sid", "csrf"),
            scriptReadableNames = listOf("theme")
        )
        assertEquals(listOf("sid", "csrf"), names)
        assertTrue(loginCookieNames(listOf("a"), listOf("a"), listOf("a")).isEmpty())
        assertTrue(loginCookieNames(emptyList(), emptyList(), emptyList()).isEmpty())
    }

    @Test
    fun `login names filter dollar items and invalid names`() {
        val names = loginCookieNames(
            managerNames = listOf("\$Version", "good", "bad name", "", "x".repeat(MAX_LOGIN_COOKIE_NAME_LENGTH + 1)),
            requestNames = listOf("good", "\$Path"),
            scriptReadableNames = emptyList()
        )
        assertEquals(listOf("good"), names)
    }

    @Test
    fun `document cookie result feeds login detection`() {
        val jsNames = cookieNamesInHeader(decodeJavascriptString("\"theme=dark; a=1\""))
        assertEquals(listOf("theme", "a"), jsNames)
        val login = loginCookieNames(listOf("theme", "a", "sid"), listOf("sid"), jsNames)
        assertEquals(listOf("sid"), login)
    }

    @Test
    fun `script cookie probe only accepts html and falls back safely`() {
        val html = parseScriptCookieProbe("\"{\\\"c\\\":\\\"theme=dark; a=1\\\",\\\"t\\\":\\\"text/html\\\"}\"")
        assertEquals(ScriptCookieProbe("text/html", listOf("theme", "a")), html)

        val json = parseScriptCookieProbe("\"{\\\"c\\\":\\\"session=abc123\\\",\\\"t\\\":\\\"application/json\\\"}\"")
        assertNull(json)
        assertNull(parseScriptCookieProbe("null"))
        assertNull(parseScriptCookieProbe("\"\""))
        assertNull(parseScriptCookieProbe(null))
        assertNull(parseScriptCookieProbe("not json"))

        val plain = parseScriptCookieProbe("\"{\\\"c\\\":\\\"\\\",\\\"t\\\":\\\"text/html\\\"}\"")
        assertEquals(ScriptCookieProbe("text/html", emptyList()), plain)
    }

    @Test
    fun `request path directory follows default cookie path`() {
        assertEquals("/a/b", cookiePathDirectoryOf("https://example.com/a/b/c.html?x=1#frag"))
        assertEquals("/a", cookiePathDirectoryOf("https://example.com/a/"))
        assertEquals("/a", cookiePathDirectoryOf("https://example.com/a/b"))
        assertEquals("/", cookiePathDirectoryOf("https://example.com/a"))
        assertEquals("/", cookiePathDirectoryOf("https://example.com"))
        assertEquals("/", cookiePathDirectoryOf("https://example.com/"))
        assertEquals("/", cookiePathDirectoryOf("https://example.com/?q=1"))
    }

    @Test
    fun `path candidates put root first and deduplicate`() {
        assertEquals(listOf("/"), cookiePathCandidates(emptyList()))
        assertEquals(listOf("/", "/a"), cookiePathCandidates(listOf("/a")))
        assertEquals(listOf("/", "/a"), cookiePathCandidates(listOf("/a", "/a/", "/")))
        assertEquals(listOf("/", "/a/b"), cookiePathCandidates(listOf("a/b", "/a/b")))
        assertEquals("/a", normalizeCookiePath("/a/"))
        assertEquals("/", normalizeCookiePath(""))
    }

    @Test
    fun `merge entries adds paths and keeps newest within cap`() {
        val first = mergeLoginCookieEntries(emptyList(), listOf("sid", "csrf"), "/a", 100L)
        assertEquals(listOf("sid", "csrf"), first.map { it.name })
        assertEquals(listOf("/a"), first.first().paths)

        val again = mergeLoginCookieEntries(first, listOf("sid"), "/b", 200L)
        val sid = again.first { it.name == "sid" }
        assertEquals(listOf("/a", "/b"), sid.paths)
        assertEquals(200L, sid.capturedAt)

        val existing = (1..MAX_LOGIN_COOKIES_PER_HOST).map {
            LoginCookieEntry("n$it", listOf("/"), it.toLong())
        }
        val capped = mergeLoginCookieEntries(existing, listOf("new"), "/", 1_000L)
        assertEquals(MAX_LOGIN_COOKIES_PER_HOST, capped.size)
        assertTrue(capped.any { it.name == "new" })
        assertFalse(capped.any { it.name == "n1" })

        val invalid = mergeLoginCookieEntries(emptyList(), listOf("", "bad name", "x".repeat(MAX_LOGIN_COOKIE_NAME_LENGTH + 1)), "/", 1L)
        assertTrue(invalid.isEmpty())
    }

    @Test
    fun `merge hosts drops the oldest site beyond cap`() {
        val hosts = (1..MAX_LOGIN_COOKIE_HOSTS).associate { i ->
            "h$i.com" to listOf(LoginCookieEntry("sid", listOf("/"), i.toLong()))
        }
        val merged = mergeLoginCookieHost(hosts, "new.com", listOf(LoginCookieEntry("sid", listOf("/"), 1_000L)))
        assertEquals(MAX_LOGIN_COOKIE_HOSTS, merged.size)
        assertTrue(merged.containsKey("new.com"))
        assertFalse(merged.containsKey("h1.com"))
        assertEquals(MAX_LOGIN_COOKIE_HOSTS, mergeLoginCookieHost(hosts, "", emptyList()).size)
    }

    @Test
    fun `login cookie codec round trip keeps names paths and time only`() {
        val table = mapOf(
            "parent" to mapOf(
                "example.com" to listOf(
                    LoginCookieEntry("sid", listOf("/a", "/"), 123L),
                    LoginCookieEntry("csrf", listOf("/"), 456L)
                )
            ),
            "other" to mapOf("site.com" to listOf(LoginCookieEntry("token", emptyList(), 789L)))
        )
        val encoded = LoginCookieCodec.encode(table)
        assertFalse(encoded.contains("value"))
        assertEquals(table, LoginCookieCodec.decode(encoded))
        assertTrue(LoginCookieCodec.decode(null).isEmpty())
        assertTrue(LoginCookieCodec.decode("not json").isEmpty())
    }

    @Test
    fun `login cookie codec drops invalid names and blank hosts`() {
        val raw = """{
          "parent": {
            "example.com": [
              {"name":"sid","paths":["/a/","/a",""],"time":1},
              {"name":"bad name","paths":["/"],"time":2},
              {"name":"","paths":["/"],"time":3}
            ],
            "": [{"name":"sid","paths":["/"],"time":4}]
          }
        }"""
        val decoded = LoginCookieCodec.decode(raw)
        assertEquals(listOf("sid"), decoded.getValue("parent").getValue("example.com").map { it.name })
        assertEquals(listOf("/a"), decoded.getValue("parent").getValue("example.com").single().paths)
        assertFalse(decoded.getValue("parent").containsKey(""))
    }
}
