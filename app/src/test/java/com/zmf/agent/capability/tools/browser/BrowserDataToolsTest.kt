package com.zmf.agent.capability.tools.browser

import com.zmf.agent.capability.tools.ToolCategory
import com.zmf.agent.capability.tools.browser.support.parseKindsArg
import com.zmf.agent.capability.tools.plugin.ToolPlugins
import com.zmf.agent.capability.tools.toolCategoryOf
import com.zmf.agent.capability.tools.toolSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 浏览数据工具的登记与参数解析：只测纯逻辑，不构造 ToolContext。 */
class BrowserDataToolsTest {

    private val names = listOf(
        "browser_tabs",
        "browser_history",
        "browser_bookmarks",
        "browser_cookies",
        "browser_downloads",
        "browser_search",
        "browser_settings"
    )

    @Test
    fun `new browser data tools are registered in ToolPlugins`() {
        val ids = ToolPlugins.all.map { it.id }
        names.forEach { name -> assertTrue("缺少工具 " + name, name in ids) }
    }

    @Test
    fun `new browser data tools belong to browser category`() {
        names.forEach { name -> assertEquals(ToolCategory.BROWSER, toolCategoryOf(name)) }
        assertEquals(ToolCategory.BROWSER, toolCategoryOf("browser_present"))
    }

    @Test
    fun `new browser data tools have headline verbs`() {
        names.forEach { name ->
            val summary = toolSummary(name, "{}")
            assertNotEquals("未登记动词的 " + name, name, summary)
        }
    }

    @Test
    fun `kinds argument splits common separators and lowercases`() {
        assertEquals(listOf("cookies", "history"), parseKindsArg("cookies, history"))
        assertEquals(listOf("cookies", "storage"), parseKindsArg("Cookies、Storage"))
        assertEquals(listOf("all"), parseKindsArg(" all "))
        assertTrue(parseKindsArg(null).isEmpty())
        assertTrue(parseKindsArg(" , ").isEmpty())
    }
}
