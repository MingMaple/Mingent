package com.zmf.agent.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Web 作用域与自动清理决策的纯逻辑：存储键按作用域解析、下载归属比较、删除会话的子/主分流。
 * 解析器由参数注入，测试不依赖子智能体登记表与 Android 运行时。
 */
class WebScopeLogicTest {

    /** 子会话 child 归入父会话 parent，另一个主会话 other 自成作用域。 */
    private val scopeOf: (String) -> String = { id -> if (id == "child") "parent" else id }

    @Test
    fun `storage keys resolve child session to parent scope`() {
        assertEquals("parent", scopedSessionKey("child", scopeOf))
        assertEquals("parent", cookieHostStoreKey("child", scopeOf))
        assertEquals("desktop_mode_parent", desktopModePrefKey("child", scopeOf))
        assertEquals("desktop_mode_parent", desktopModePrefKey("parent", scopeOf))
        assertEquals("desktop_mode_other", desktopModePrefKey("other", scopeOf))
    }

    @Test
    fun `downloads visible only inside the same web scope`() {
        assertTrue(belongsToWebScope("parent", "child", scopeOf))
        assertTrue(belongsToWebScope("child", "parent", scopeOf))
        assertTrue(belongsToWebScope("", "child", scopeOf))
        assertFalse(belongsToWebScope("other", "child", scopeOf))
        assertFalse(belongsToWebScope("parent", "other", scopeOf))
    }

    @Test
    fun `deleting a child session cleans only its own table`() {
        val decision = webScopeCleanup("child", scopeOf) { emptyList() }
        assertTrue(decision.isChild)
        assertEquals("parent", decision.scopeId)
        assertEquals(listOf("child"), decision.memberSessionIds)
    }

    @Test
    fun `deleting a parent session cleans the whole scope`() {
        val decision = webScopeCleanup("parent", scopeOf) { listOf("child", "child-2") }
        assertFalse(decision.isChild)
        assertEquals("parent", decision.scopeId)
        assertEquals(listOf("parent", "child", "child-2"), decision.memberSessionIds)
    }

    @Test
    fun `unresolvable id is treated as a scope root`() {
        val decision = webScopeCleanup("orphan", scopeOf) { emptyList() }
        assertFalse(decision.isChild)
        assertEquals("orphan", decision.scopeId)
        assertEquals(listOf("orphan"), decision.memberSessionIds)
    }

    @Test
    fun `empty id produces empty cleanup decision`() {
        val decision = webScopeCleanup("", scopeOf) { emptyList() }
        assertFalse(decision.isChild)
        assertEquals("", decision.scopeId)
        assertTrue(decision.memberSessionIds.isEmpty())
    }
}
