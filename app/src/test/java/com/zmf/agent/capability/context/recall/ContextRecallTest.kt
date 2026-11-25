package com.zmf.agent.capability.context.recall

import com.zmf.agent.core.store.ContextArchiveStore
import com.zmf.agent.core.store.ContextFlowDraft
import com.zmf.agent.core.store.ContextFlowEvent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 上下文流水的检索逻辑测试。
 *
 * 覆盖四类：①写入→检索→删除后不可查；②结构化过滤与打分顺序；③正则与失败码；
 * ④索引只留两份。全部用例只驱动接收事件表的纯逻辑主体，不依赖 Android Context。
 *
 * 每个用例用各自的会话 id：索引按会话缓存，共用 id 会让上一个用例的事件表命中缓存，
 * 测出来的就不是本用例的数据。
 */
class ContextRecallTest {

    private lateinit var root: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("ctx-recall").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    /**
     * 每个用例一个会话 id。
     *
     * 计数器必须放在伴生对象里：JUnit 4 为每个用例新建一个测试实例，实例字段会归零，
     * 于是所有用例都用同一个 id，索引缓存随之串台。
     */
    private fun nextSession(): String = "s" + SESSION_COUNTER.incrementAndGet()

    private fun event(seq: Long, preview: String, kind: String = "compress", at: Long = 1_000L * seq) =
        ContextFlowEvent(seq = seq, at = at, kind = kind, role = "assistant", preview = preview)

    private fun draft(preview: String, kind: String = "compress", at: Long = 1_000L) =
        ContextFlowDraft(at = at, kind = kind, preview = preview)

    /** 成功用例的取值捷径：失败时断言信息比强转异常更清楚。 */
    private fun hits(outcome: RecallOutcome): RecallOutcome.Hits {
        assertTrue("期望命中，实际：" + outcome, outcome is RecallOutcome.Hits)
        return outcome as RecallOutcome.Hits
    }

    private fun failure(outcome: RecallOutcome): RecallOutcome.Failure {
        assertTrue("期望拒绝，实际：" + outcome, outcome is RecallOutcome.Failure)
        return outcome as RecallOutcome.Failure
    }

    private class FakeGate(private val sessions: Map<String, String?>) : ContextSessionGate {
        override fun exists(sessionId: String): Boolean = sessions.containsKey(sessionId)
        override fun workspaceOf(sessionId: String): String? = sessions[sessionId]
    }

    @Test
    fun `literal hit outranks token hit`() {
        val session = nextSession()
        val events = listOf(
            event(1, "部署脚本失败，重新运行终端命令"),
            event(2, "上下文压缩完成，保留最近八轮")
        )
        val literal = hits(ContextRecall.recall(session, RecallRequest(query = "部署脚本失败"), events))
        assertEquals(1, literal.total)
        assertEquals(1.0, literal.hits[0].score, 0.001)

        // 空格分词后整串不再字面命中，只能走双字组与整词，分数更低
        val token = hits(ContextRecall.recall(session, RecallRequest(query = "压缩 完成"), events))
        assertEquals(1, token.total)
        assertEquals(0.8, token.hits[0].score, 0.001)
    }

    @Test
    fun `keyword mode requires every term`() {
        val session = nextSession()
        val events = listOf(
            event(1, "压缩完成，保留最近八轮"),
            event(2, "压缩失败，退回兜底窗口")
        )
        val outcome = hits(
            ContextRecall.recall(session, RecallRequest(query = "压缩 兜底", mode = RecallMode.KEYWORD), events)
        )
        assertEquals(1, outcome.total)
        assertEquals(2L, outcome.hits[0].event.seq)
    }

    @Test
    fun `structure filter works without query`() {
        val session = nextSession()
        val events = listOf(
            event(1, "压缩完成"),
            event(2, "清除摘要", kind = "clear"),
            event(3, "压缩失败", kind = "fallback")
        )
        val outcome = hits(
            ContextRecall.recall(session, RecallRequest(filter = RecallFilter(kind = "clear")), events)
        )
        assertEquals(1, outcome.total)
        assertEquals(2L, outcome.hits[0].event.seq)
        assertEquals(0.3, outcome.hits[0].score, 0.001)
    }

    @Test
    fun `filter combines since and until`() {
        val session = nextSession()
        val events = listOf(
            event(1, "甲", at = 1_000L),
            event(2, "乙", at = 2_000L),
            event(3, "丙", at = 3_000L)
        )
        val outcome = hits(
            ContextRecall.recall(
                session,
                RecallRequest(query = "", filter = RecallFilter(since = 1_500L, until = 2_500L)),
                events
            )
        )
        assertEquals(1, outcome.total)
        assertEquals(2L, outcome.hits[0].event.seq)
    }

    @Test
    fun `around returns three neighbours on each side`() {
        val session = nextSession()
        val events = (1L..10L).map { event(it, "第" + it + "段") }
        val outcome = hits(ContextRecall.recall(session, RecallRequest(around = 5L), events))
        assertEquals(listOf(2L, 3L, 4L, 5L, 6L, 7L, 8L), outcome.hits.map { it.event.seq })
        assertEquals(1.0, outcome.hits.first { it.event.seq == 5L }.score, 0.001)
        assertEquals(0.5, outcome.hits.first { it.event.seq == 4L }.score, 0.001)
    }

    @Test
    fun `order controls tie breaking and limit caps result`() {
        val session = nextSession()
        val events = (1L..5L).map { event(it, "压缩完成") }
        val desc = hits(ContextRecall.recall(session, RecallRequest(query = "压缩完成", limit = 2), events))
        assertEquals(listOf(5L, 4L), desc.hits.map { it.event.seq })
        assertEquals(5, desc.total)
        assertTrue(desc.truncated)

        val asc = hits(
            ContextRecall.recall(
                session,
                RecallRequest(query = "压缩完成", limit = 2, orderDescending = false),
                events
            )
        )
        assertEquals(listOf(1L, 2L), asc.hits.map { it.event.seq })
    }

    @Test
    fun `regex mode matches and rejects dangerous patterns`() {
        val session = nextSession()
        val events = listOf(event(1, "终端命令超时 30000ms"), event(2, "压缩完成"))
        val hit = hits(
            ContextRecall.recall(session, RecallRequest(query = "终端.*超时", mode = RecallMode.REGEX), events)
        )
        assertEquals(1, hit.total)

        assertEquals(
            ContextRecall.E_BAD_REGEX,
            failure(ContextRecall.recall(session, RecallRequest(query = "[", mode = RecallMode.REGEX), events)).code
        )
        assertEquals(
            ContextRecall.E_BAD_REGEX,
            failure(
                ContextRecall.recall(
                    session,
                    RecallRequest(query = "a".repeat(ContextRecall.MAX_REGEX_CHARS + 1), mode = RecallMode.REGEX),
                    events
                )
            ).code
        )
        assertEquals(
            ContextRecall.E_BAD_REGEX,
            failure(ContextRecall.recall(session, RecallRequest(query = "(a+)+b", mode = RecallMode.REGEX), events)).code
        )
        // 非嵌套分组照常受理
        assertEquals(false, ContextRecall.hasNestedQuantifier("(ab)+c"))
        assertEquals(true, ContextRecall.hasNestedQuantifier("(a{2,})*"))
    }

    @Test
    fun `invalid arguments are rejected before execution`() {
        val session = nextSession()
        val events = listOf(event(1, "压缩完成"))
        fun codeOf(request: RecallRequest): String = failure(ContextRecall.recall(session, request, events)).code

        assertEquals(ContextRecall.E_EMPTY_QUERY, codeOf(RecallRequest()))
        assertEquals(ContextRecall.E_INVALID_ARGUMENT, codeOf(RecallRequest(query = "压缩", limit = 0)))
        assertEquals(
            ContextRecall.E_INVALID_ARGUMENT,
            codeOf(RecallRequest(query = "压缩", limit = ContextRecall.MAX_LIMIT + 1))
        )
        assertEquals(ContextRecall.E_INVALID_ARGUMENT, codeOf(RecallRequest(around = 0L)))
        assertEquals(
            ContextRecall.E_INVALID_ARGUMENT,
            codeOf(RecallRequest(filter = RecallFilter(turn = 3)))
        )
        // around 本身就是定位查询，不要求 query 非空
        assertTrue(ContextRecall.recall(session, RecallRequest(around = 1L), events) is RecallOutcome.Hits)
        assertEquals(RecallMode.AUTO, RecallMode.of(""))
        assertNull(RecallMode.of("fuzzy"))
    }

    @Test
    fun `session gate reports deleted and cross workspace sessions`() {
        val gate = FakeGate(mapOf("1001" to "ws-a", "1002" to "ws-a", "2002" to "ws-b"))
        assertNull(ContextRecall.sessionFailure("1001", "1001", gate))
        assertNull(ContextRecall.sessionFailure("1002", "1001", gate))

        val deleted = ContextRecall.sessionFailure("1999", "1001", gate)
        assertNotNull(deleted)
        assertEquals(ContextRecall.E_SESSION_NOT_FOUND, deleted?.code)

        val crossWorkspace = ContextRecall.sessionFailure("2002", "1001", gate)
        assertEquals(ContextRecall.E_SESSION_NOT_FOUND, crossWorkspace?.code)

        assertEquals(ContextRecall.E_SESSION_NOT_FOUND, ContextRecall.sessionFailure("", "", gate)?.code)
    }

    /**
     * 第①项判据：写入 → 检索 → 删除后不可查。
     *
     * 「不可查」的判据是 `E_SESSION_NOT_FOUND` 而不是空结果：空结果会被读成
     * 「这条会话没有相关记录」，与「记录已随会话删除」是两回事。
     */
    @Test
    fun `write search then delete makes the session unqueryable`() {
        val session = nextSession()
        ContextArchiveStore.appendTo(root, session, draft("终端命令超时，已退回兜底"))
        ContextArchiveStore.appendTo(root, session, draft("清除摘要", kind = "clear"))
        ContextArchiveStore.appendTo(root, session, draft("压缩完成", kind = "compress"))

        val before = ContextArchiveStore.readFrom(root, session)
        assertEquals(3, before.size)
        val found = hits(ContextRecall.recall(session, RecallRequest(query = "终端命令"), before))
        assertEquals(1, found.total)
        assertEquals(1L, found.hits[0].event.seq)
        assertEquals(3, ContextRecallIndex.of(session, before).events.size)

        ContextArchiveStore.clearIn(root, session)
        ContextRecallIndex.forget(session)
        assertTrue(ContextArchiveStore.readFrom(root, session).isEmpty())

        // 会话记录已不在：即使磁盘上还残留事件，也必须按「不存在」拒绝
        val deleted = FakeGate(emptyMap())
        assertEquals(
            ContextRecall.E_SESSION_NOT_FOUND,
            ContextRecall.sessionFailure(session, session, deleted)?.code
        )
        // 未删除的同一工作区会话照常可达
        val alive = FakeGate(mapOf(session to "ws-a"))
        assertNull(ContextRecall.sessionFailure(session, session, alive))
        // 作废后重建的索引为空
        assertEquals(0, ContextRecallIndex.of(session, emptyList()).events.size)
    }

    @Test
    fun `index cache keeps only two sessions`() {
        ContextRecallIndex.forget("a")
        ContextRecallIndex.forget("b")
        ContextRecallIndex.forget("c")
        ContextRecallIndex.of("a", listOf(event(1, "甲")))
        ContextRecallIndex.of("b", listOf(event(1, "乙")))
        ContextRecallIndex.of("c", listOf(event(1, "丙")))
        assertEquals(2, ContextRecallIndex.cachedCount())
    }

    @Test
    fun `tokens split cjk into bigrams and keep latin whole`() {
        val tokens = ContextRecallIndex.tokensOf("Shell 超时 toolBar")
        assertTrue(tokens.contains("shell"))
        assertTrue(tokens.contains("toolbar"))
        assertTrue(tokens.contains("超时"))
        assertEquals(listOf("上下", "下文", "文压", "压缩"), ContextRecallIndex.tokensOf("上下文压缩"))
    }

    private companion object {
        /** 跨用例递增，保证每个用例的会话 id 各不相同。 */
        val SESSION_COUNTER = java.util.concurrent.atomic.AtomicInteger()
    }
}
