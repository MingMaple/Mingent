package com.zmf.agent.capability.subagent

import com.zmf.agent.core.store.SubAgentContextSnapshot
import com.zmf.agent.core.store.SubAgentContentLoader
import com.zmf.agent.core.store.SubAgentStore
import com.zmf.agent.core.store.SubAgentSummary
import com.zmf.agent.core.store.SessionComposition
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** 子智能体上下文快照的摘要索引往返、旧数据缺省与无正文读取更新。 */
class SubAgentContextSnapshotTest {

    private val snapshot = SubAgentContextSnapshot(
        windowTokens = 128_000,
        estimatedTokens = 23_456,
        systemTokens = 1_000,
        skillsTokens = 0,
        summaryTokens = 2_000,
        toolsTokens = 3_000,
        userTokens = 4_000,
        assistantTokens = 5_000,
        toolResultsTokens = 8_456,
        snapshotAt = 1_700_000_000_000L
    )

    @Test
    fun `snapshot round trips through summary json`() {
        val summary = SubAgentSummary(id = "sa-roundtrip", contextSnapshot = snapshot)
        val json = SubAgentStore.summaryToJson(summary)
        assertTrue(json.has("contextSnapshot"))
        val back = SubAgentStore.summaryFromJson(json)
        assertEquals(snapshot, back.contextSnapshot)
    }

    @Test
    fun `old summary without snapshot defaults to null`() {
        val legacy = JSONObject().put("id", "sa-old")
        assertNull(SubAgentStore.summaryFromJson(legacy).contextSnapshot)

        val noSnapshot = SubAgentSummary(id = "sa-no-snapshot")
        assertNull(SubAgentStore.summaryFromJson(SubAgentStore.summaryToJson(noSnapshot)).contextSnapshot)
    }

    @Test
    fun `registry snapshot update is visible and does not touch content cache`() {
        val parent = "snapshot-test-" + System.nanoTime()
        try {
            val id = SubAgentRegistry.begin("snapshot member", multiTurn = false, sessionId = parent)
            val beforeVersion = SubAgentRegistry.version.value
            val beforeCache = SubAgentContentLoader.currentId()
            SubAgentRegistry.updateContextSnapshot(id, snapshot)

            assertTrue(SubAgentRegistry.version.value > beforeVersion)
            assertEquals(snapshot, SubAgentRegistry.find(id)?.contextSnapshot)
            assertEquals(snapshot, SubAgentRegistry.snapshot().firstOrNull { it.id == id }?.contextSnapshot)
            assertSame(beforeCache, SubAgentContentLoader.currentId())
        } finally {
            SubAgentRegistry.clearSession(parent)
        }
    }

    @Test
    fun `summary stats round trip keeps composition and timing detail`() {
        val composition = SessionComposition(
            system = 1,
            skills = 2,
            tools = 3,
            user = 4,
            inject = 5,
            assistant = 6,
            toolResults = 7,
            output = 8
        )
        val summary = SubAgentSummary(
            id = "sa-detail",
            composition = composition,
            ttftMillis = 11L,
            ttftCount = 2,
            genMillis = 13L,
            genTokens = 14,
            reasoningMillis = 15L,
            textMillis = 16L,
            toolArgMillis = 17L
        )
        val back = SubAgentStore.summaryFromJson(SubAgentStore.summaryToJson(summary))
        assertEquals(composition, back.composition)
        assertEquals(11L, back.ttftMillis)
        assertEquals(2, back.ttftCount)
        assertEquals(13L, back.genMillis)
        assertEquals(14, back.genTokens)
        assertEquals(15L, back.reasoningMillis)
        assertEquals(16L, back.textMillis)
        assertEquals(17L, back.toolArgMillis)
    }

    @Test
    fun `old summary without detail defaults to empty composition and zero timing`() {
        val legacy = JSONObject().put("id", "sa-old-detail")
        val back = SubAgentStore.summaryFromJson(legacy)
        assertTrue(back.composition.isEmpty)
        assertEquals(0L, back.ttftMillis)
        assertEquals(0, back.ttftCount)
        assertEquals(0L, back.genMillis)
        assertEquals(0, back.genTokens)
        assertEquals(0L, back.reasoningMillis)
        assertEquals(0L, back.textMillis)
        assertEquals(0L, back.toolArgMillis)
    }
}
