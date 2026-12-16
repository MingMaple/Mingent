package com.zmf.agent.capability.subagent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 子智能体归档/恢复能力：不删正文、不删统计，只改变活跃名额；运行中拒绝、
 * 跨会话拒绝、重复归档与重复恢复幂等、恢复受 32 个活跃成员上限约束。
 */
class SubAgentArchiveTest {

    private fun newParent(tag: String): String =
        "archive-test-" + tag + "-" + System.nanoTime()

    private fun finished(parent: String, description: String): String {
        val id = SubAgentRegistry.begin(description, multiTurn = false, sessionId = parent)
        SubAgentRegistry.finish(id, "done")
        return id
    }

    @Test
    fun `archive and restore are idempotent and keep stats`() {
        val parent = newParent("idem")
        try {
            val id = finished(parent, "member")
            SubAgentRegistry.attachChildSession(id, "9001")
            SubAgentRegistry.updateStats(id) { it.copy(promptTokens = 120, requests = 1) }
            assertEquals(SubAgentRegistry.ArchiveOutcome(true, "已归档「member」"),
                SubAgentRegistry.archive(id, archived = true, parentSessionId = parent))
            assertEquals(SubAgentRegistry.ArchiveOutcome(true, "已归档「member」"),
                SubAgentRegistry.archive(id, archived = true, parentSessionId = parent))
            val archived = SubAgentRegistry.find(id)!!
            assertTrue(archived.archived)
            assertEquals("9001", archived.childSessionId)
            assertEquals(120, archived.stats.promptTokens)
            assertEquals(1, archived.stats.requests)
            assertTrue(SubAgentRegistry.archive(id, archived = false, parentSessionId = parent).ok)
            assertFalse(SubAgentRegistry.find(id)!!.archived)
        } finally {
            SubAgentRegistry.clearSession(parent)
        }
    }

    @Test
    fun `running member cannot be archived`() {
        val parent = newParent("running")
        try {
            val id = SubAgentRegistry.begin("running", multiTurn = false, sessionId = parent)
            val outcome = SubAgentRegistry.archive(id, archived = true, parentSessionId = parent)
            assertFalse(outcome.ok)
            assertTrue(outcome.message.contains("运行中"))
            assertFalse(SubAgentRegistry.find(id)!!.archived)
        } finally {
            SubAgentRegistry.clearSession(parent)
        }
    }

    @Test
    fun `cross session archive is rejected`() {
        val parent = newParent("owner")
        val other = newParent("other")
        try {
            val id = finished(parent, "owned")
            val outcome = SubAgentRegistry.archive(id, archived = true, parentSessionId = other)
            assertFalse(outcome.ok)
            assertTrue(outcome.message.contains("不属于"))
            assertFalse(SubAgentRegistry.find(id)!!.archived)
        } finally {
            SubAgentRegistry.clearSession(parent)
            SubAgentRegistry.clearSession(other)
        }
    }

    @Test
    fun `restore is rejected when active members reach 32`() {
        val parent = newParent("limit")
        try {
            val ids = (1..33).map { finished(parent, "member-$it") }
            assertTrue(SubAgentRegistry.archive(ids.first(), archived = true, parentSessionId = parent).ok)
            assertEquals(32, SubAgentRegistry.activeCount(parent))
            val outcome = SubAgentRegistry.archive(ids.first(), archived = false, parentSessionId = parent)
            assertFalse(outcome.ok)
            assertTrue(outcome.message.contains("32"))
            assertTrue(SubAgentRegistry.find(ids.first())!!.archived)
        } finally {
            SubAgentRegistry.clearSession(parent)
        }
    }

    @Test
    fun `active count excludes archived but includes finished`() {
        val parent = newParent("count")
        try {
            val id = finished(parent, "member")
            assertEquals(1, SubAgentRegistry.activeCount(parent))
            assertTrue(SubAgentRegistry.archive(id, archived = true, parentSessionId = parent).ok)
            assertEquals(0, SubAgentRegistry.activeCount(parent))
            assertNotNull(SubAgentRegistry.find(id))
        } finally {
            SubAgentRegistry.clearSession(parent)
        }
    }
}
