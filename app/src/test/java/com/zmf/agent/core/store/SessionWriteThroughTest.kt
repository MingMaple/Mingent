package com.zmf.agent.core.store

import com.zmf.agent.core.model.ChatMessage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 写路径与索引的「写透」口径。
 *
 * 这里守的是重构后的四条硬约束：
 * 1. 追加成功即把新帧并入侧车索引，读路径不必整份重建；
 * 2. 含 `trunc` 的追加必须让侧车索引失效（截断会让历史帧的累计条数失真）；
 * 3. 窗口差分按绝对 `mno` 写事件，且**永不截断**；
 * 4. 全局索引单条过期只修单条，不整表解压。
 */
class SessionWriteThroughTest {

    private fun newDir(): File = Files.createTempDirectory("session-write").toFile()

    private fun message(text: String, role: String = "user") =
        ChatMessage(role = role, content = text, createdAt = text.hashCode().toLong())

    private fun seed(file: File, id: String, count: Int): SessionLog.Fold {
        val session = ChatSession(
            id = id,
            title = id,
            messages = (0 until count).map { i ->
                if (i % 2 == 0) message("q$i") else message("a$i", "assistant")
            },
            updatedAt = 1L
        )
        assertTrue(SessionLog.writeFull(file, session))
        return SessionLog.read(file)!!
    }

    /** 追加成功 → `.idx.json` 与正文末长一致、帧数增加、不需要重建。 */
    @Test
    fun `append writes frame index through`() {
        val file = File(newDir(), "w1.jsonl")
        val fold = seed(file, "w1", 4)
        val before = SessionPaging.sync(file)
        assertNotNull(before)
        assertEquals(4, before!!.totalMessages)

        val result = SessionLog.appendEvents(
            file,
            fold,
            listOf(SessionLog.msgEvent(0, 0L, 4, SessionStore.messageToJson(message("q4"))))
        )
        assertNotNull(result)
        SessionPaging.recordAppend(file, result!!)

        val raw = JSONObject(SessionPaging.indexFile(file).readText(Charsets.UTF_8))
        assertEquals(file.length(), raw.optLong("len"))
        val after = SessionPaging.sync(file)!!
        assertEquals(5, after.totalMessages)
        assertEquals(after.frames.last().offset, after.lastFrameOffset)
        assertEquals(file.length(), after.frames.last().end)
    }

    /** 含截断的追加：侧车索引作废，下次同步重建出与正文一致的计数。 */
    @Test
    fun `trunc append invalidates sidecar index`() {
        val file = File(newDir(), "w2.jsonl")
        val fold = seed(file, "w2", 4)
        assertNotNull(SessionPaging.sync(file))
        assertTrue(SessionPaging.indexFile(file).isFile)

        val result = SessionLog.appendEvents(file, fold, listOf(SessionLog.truncEvent(0, 0L, 2)))
        assertNotNull(result)
        assertTrue("结果必须带上截断标记", result!!.hasTrunc)
        SessionPaging.recordAppend(file, result)
        assertFalse("截断后不得留下旧索引", SessionPaging.indexFile(file).isFile)

        val rebuilt = SessionPaging.sync(file)!!
        assertEquals(2, rebuilt.totalMessages)
    }

    /** 窗口差分：地址按绝对序号、只追加不改写；磁盘更长时整份放弃而不是截断。 */
    @Test
    fun `window diff uses absolute ordinal and never truncates`() {
        val disk = listOf(message("old0"), message("old1"))
        val target = disk + listOf(message("new2"), message("new3"))
        val events = SessionLog.diffEvents(disk, target, allowTruncate = false, mnoBase = 10)!!
        assertEquals(2, events.size)
        assertEquals(0, events[0].optInt("seq"))
        assertEquals("msg", events[0].optString("t"))
        assertEquals(12, events[0].optInt("mno"))
        assertEquals(13, events[1].optInt("mno"))

        // 磁盘更长（后台已写）→ 不允许截断时返回 null，调用方据此放弃本次写入
        assertNull(SessionLog.diffEvents(target, disk, allowTruncate = false, mnoBase = 0))
        // 允许截断时 keep 也是绝对序号
        val truncating = SessionLog.diffEvents(target, disk, allowTruncate = true, mnoBase = 10)!!
        assertEquals("trunc", truncating[0].optString("t"))
        assertEquals(12, truncating[0].optInt("keep"))
    }

    /** 落盘快照：只剔尾部未填字的 assistant（含只有思考的半条），带工具调用的必须留下。 */
    @Test
    fun `durable messages drop trailing placeholders only`() {
        val list = listOf(
            message("q"),
            message("a", "assistant"),
            ChatMessage(role = "assistant", content = "", reasoningContent = "半条思考", createdAt = 3L)
        )
        assertEquals(listOf("q", "a"), SessionLog.durableMessages(list).map { it.content })

        // 有正文的 assistant 不是占位，必须留下
        val answered = ChatMessage(role = "assistant", content = "答", createdAt = 4L)
        assertEquals(1, SessionLog.durableMessages(listOf(answered)).size)
        // 中间那条空占位不属于尾部：整体保留，由读侧按原样折叠
        assertEquals(4, SessionLog.durableMessages(list + listOf(message("tail"))).size)
    }

    /** 单条索引过期只重读那一条；文件缺失的条目被丢弃；其余条目原样保留。 */
    @Test
    fun `index repairs only stale entry`() {
        val dir = newDir()
        val idx = File(dir, "sessions.idx.json")
        val fileA = File(dir, "a.jsonl")
        val fileB = File(dir, "b.jsonl")
        seed(fileA, "a", 2)
        val foldB = seed(fileB, "b", 4)
        assertEquals(2, SessionIndex.summaries(dir, idx).size)
        val bLen = fileB.length()

        // A 长了两条：索引里 A 的长度过期，B 不受影响
        assertNotNull(
            SessionLog.appendEvents(
                fileA,
                SessionLog.read(fileA)!!,
                listOf(
                    SessionLog.msgEvent(0, 0L, 2, SessionStore.messageToJson(message("q2"))),
                    SessionLog.msgEvent(0, 0L, 3, SessionStore.messageToJson(message("a3", "assistant")))
                )
            )
        )
        val repaired = SessionIndex.summaries(dir, idx)
        assertEquals(2, repaired.size)
        val entryA = repaired.first { it.session.id == "a" }
        val entryB = repaired.first { it.session.id == "b" }
        assertEquals(fileA.length(), entryA.len)
        assertEquals(bLen, entryB.len)
        assertEquals("b", entryB.session.title)
        // 修完必须回写，下一次直接命中不再修
        val again = SessionIndex.summaries(dir, idx)
        assertEquals(fileA.length(), again.first { it.session.id == "a" }.len)

        // B 被删：条目丢弃，A 保留
        assertTrue(fileB.delete())
        val afterDelete = SessionIndex.summaries(dir, idx)
        assertEquals(1, afterDelete.size)
        assertEquals("a", afterDelete[0].session.id)
        assertTrue(foldB.seq > 0)
    }
}
