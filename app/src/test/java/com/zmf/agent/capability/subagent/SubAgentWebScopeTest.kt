package com.zmf.agent.capability.subagent

import org.junit.Assert.assertEquals
import org.junit.Test

/** Web 作用域解析：子会话归入父会话，主会话、空串与未知 id 原样返回。 */
class SubAgentWebScopeTest {

    private fun newParent(tag: String): String = "webscope-test-" + tag + "-" + System.nanoTime()

    private fun child(parent: String, tag: String): String {
        val id = SubAgentRegistry.begin("member", multiTurn = false, sessionId = parent)
        SubAgentRegistry.finish(id, "done")
        val childId = "child-" + tag + "-" + parent
        SubAgentRegistry.attachChildSession(id, childId)
        return childId
    }

    @Test
    fun `child session resolves to its parent scope`() {
        val parent = newParent("child")
        try {
            val childId = child(parent, "a")
            assertEquals(parent, SubAgentRegistry.webScopeOf(childId))
            assertEquals(listOf(childId), SubAgentRegistry.childSessionIdsOf(parent))
        } finally {
            SubAgentRegistry.clearSession(parent)
        }
    }

    @Test
    fun `parent and unknown ids stay as is`() {
        val parent = newParent("raw")
        try {
            assertEquals(parent, SubAgentRegistry.webScopeOf(parent))
            assertEquals("", SubAgentRegistry.webScopeOf(""))
            assertEquals("ghost-child", SubAgentRegistry.webScopeOf("ghost-child"))
            assertEquals(emptyList<String>(), SubAgentRegistry.childSessionIdsOf(parent))
        } finally {
            SubAgentRegistry.clearSession(parent)
        }
    }

    @Test
    fun `different parents keep different scopes`() {
        val parentA = newParent("a")
        val parentB = newParent("b")
        try {
            val childA = child(parentA, "a")
            val childB = child(parentB, "b")
            assertEquals(parentA, SubAgentRegistry.webScopeOf(childA))
            assertEquals(parentB, SubAgentRegistry.webScopeOf(childB))
            assertEquals(listOf(childA), SubAgentRegistry.childSessionIdsOf(parentA))
            assertEquals(listOf(childB), SubAgentRegistry.childSessionIdsOf(parentB))
            assertEquals(true, parentA != parentB)
        } finally {
            SubAgentRegistry.clearSession(parentA)
            SubAgentRegistry.clearSession(parentB)
        }
    }
}
