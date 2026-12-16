package com.zmf.agent.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 网页链接 scheme 分类：网页留在 WebView，外部应用 scheme 交给系统，本地与脚本类 scheme 阻断。
 *
 * 只测纯函数；真正的系统唤起由 Android 按隐式 Intent 完成。
 */
class BrowserExternalLinkTest {

    @Test
    fun httpAndHttpsStayInWebView() {
        assertEquals(BrowserLinkAction.LOAD_IN_WEBVIEW, browserLinkAction("http://example.com"))
        assertEquals(BrowserLinkAction.LOAD_IN_WEBVIEW, browserLinkAction("https://example.com/a?b=1#c"))
        assertEquals(BrowserLinkAction.LOAD_IN_WEBVIEW, browserLinkAction("HTTPS://example.com"))
    }

    @Test
    fun bilibiliSchemeOpensInstalledApp() {
        assertEquals(BrowserLinkAction.OPEN_EXTERNAL, browserLinkAction("bilibili://video/123"))
        assertEquals(BrowserLinkAction.OPEN_EXTERNAL, browserLinkAction("BiliBili://root"))
    }

    @Test
    fun intentUriOpensExternalApp() {
        val uri = "intent://video/123#Intent;scheme=bilibili;package=com.bilibili.app.in;end"
        assertEquals(BrowserLinkAction.OPEN_EXTERNAL, browserLinkAction(uri))
    }

    @Test
    fun knownExternalSchemesOpenExternal() {
        assertEquals(BrowserLinkAction.OPEN_EXTERNAL, browserLinkAction("mailto:test@example.com"))
        assertEquals(BrowserLinkAction.OPEN_EXTERNAL, browserLinkAction("tel:10010"))
        assertEquals(BrowserLinkAction.OPEN_EXTERNAL, browserLinkAction("market://details?id=com.bilibili.app.in"))
    }

    @Test
    fun localAndScriptSchemesStayBlocked() {
        listOf(
            "file:///data/data/io.github.mingmaple.mingent/files/secret",
            "content://com.example.provider/item/1",
            "javascript:alert(1)",
            "data:text/html,<h1>x</h1>",
            "blob:https://example.com/1",
            "about:blank",
            "view-source:https://example.com"
        ).forEach { url ->
            assertEquals(url, BrowserLinkAction.BLOCK, browserLinkAction(url))
        }
    }

    @Test
    fun invalidLinksAreBlocked() {
        assertEquals(BrowserLinkAction.BLOCK, browserLinkAction(null))
        assertEquals(BrowserLinkAction.BLOCK, browserLinkAction(""))
        assertEquals(BrowserLinkAction.BLOCK, browserLinkAction("   "))
        assertEquals(BrowserLinkAction.BLOCK, browserLinkAction("not a link"))
        assertEquals(BrowserLinkAction.BLOCK, browserLinkAction("1abc://host"))
        assertEquals(BrowserLinkAction.BLOCK, browserLinkAction(":missing-scheme"))
    }
}
