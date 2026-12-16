package com.zmf.agent.capability.tools.browser.support

import org.junit.Assert.assertEquals
import org.junit.Test

/** 标签归属会话 id 的解析：主会话原样，子智能体取隐藏子会话，未绑定时回退。 */
class WebSessionTest {

    @Test
    fun `main session keeps raw tag session id`() {
        assertEquals("main", resolveWebTagSessionId("main", isSubAgent = false, agentId = ""))
    }

    @Test
    fun `sub agent uses its child session id`() {
        assertEquals(
            "child-1",
            resolveWebTagSessionId("main", isSubAgent = true, agentId = "sa-1") { "child-1" }
        )
    }

    @Test
    fun `sub agent falls back when child session is missing`() {
        assertEquals(
            "main",
            resolveWebTagSessionId("main", isSubAgent = true, agentId = "sa-1") { "" }
        )
    }

    @Test
    fun `different sub agents resolve to their own child sessions`() {
        val children = mapOf("sa-1" to "child-1", "sa-2" to "child-2")
        assertEquals(
            "child-1",
            resolveWebTagSessionId("main", isSubAgent = true, agentId = "sa-1") { children[it].orEmpty() }
        )
        assertEquals(
            "child-2",
            resolveWebTagSessionId("main", isSubAgent = true, agentId = "sa-2") { children[it].orEmpty() }
        )
    }
}
