package com.zmf.agent.core.store

import com.zmf.agent.core.model.ChatMessage
import com.zmf.agent.core.text.TokenEstimate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 侧车索引与分页读取。
 *
 * 断言焦点是四条会毁数据的边界：
 * 1. **计数正确**：帧内 `msg` 累加、`trunc` 拉回，按 `mno` 口径给出总量；
 * 2. **分页边界**：≥50 条且 ≥2 轮、落在帧边界、`hasMore` 与 `startOrdinal` 自洽；
 * 3. **区间读取**：跨帧取 `[from, to)`，序号与内容一一对应；
 * 4. **索引可弃**：损坏、缺失、trunc、变长都不得少给消息——要么增量补，要么整份重建。
 */
class SessionPagingTest {

    private val id = "s1"

    private fun newFile(): File {
        val dir = Files.createTempDirectory("session-paging").toFile()
        return File(dir, id + ".jsonl")
    }

    /** 事件序号：header 不占号，从 0 起连续。 */
    private var seq = 0L

    private fun writeHeader(file: File) {
        val header = JSONObject().put("t", "h").put("v", 1).put("id", id).put("at", 1L)
        writeFrame(file, listOf(header))
    }

    private fun writeFrame(file: File, events: List<JSONObject>) {
        val payload = events.joinToString("\n", postfix = "\n") { it.toString() }
        assertTrue(ZstdFrames.appendFrame(file, payload.toByteArray(Charsets.UTF_8)))
    }

    /** 追加 [count] 条消息，每帧最多 [perFrame] 条；返回结束时的消息条数。 */
    private fun appendMessages(file: File, from: Int, count: Int, perFrame: Int = 30): Int {
        var written = 0
        while (written < count) {
            val batch = minOf(perFrame, count - written)
            val events = ArrayList<JSONObject>(batch)
            for (i in 0 until batch) {
                val ordinal = from + written + i
                val role = if (ordinal % 2 == 0) "user" else "assistant"
                val message = ChatMessage(role = role, content = "u" + ordinal)
                events.add(SessionLog.msgEvent(seq++, 1L, ordinal, SessionStore.messageToJson(message)))
            }
            writeFrame(file, events)
            written += batch
        }
        return from + count
    }

    @Test
    fun `index counts messages and turns per frame`() {
        val file = newFile()
        writeHeader(file)
        appendMessages(file, 0, 60, perFrame = 20)

        val index = SessionPaging.sync(file)
        assertNotNull(index)
        index!!
        assertEquals(4, index.frames.size) // header + 3 帧
        assertEquals(60, index.totalMessages)
        assertEquals(30, index.totalTurns)
        // 末帧偏移就是最后一帧起点，且其结尾正好等于文件长度
        assertEquals(index.frames.last().offset, index.lastFrameOffset)
        assertEquals(file.length(), index.frames.last().end)
    }

    @Test
    fun `tail page is at least one page and aligned to a frame`() {
        val file = newFile()
        writeHeader(file)
        val total = appendMessages(file, 0, 140, perFrame = 25)

        val page = SessionPaging.readTail(file)
        assertNotNull(page)
        page!!
        assertEquals(total, page.totalMessages)
        assertTrue("至少一整页", page.messages.size >= SessionPaging.PAGE_MESSAGES)
        assertTrue("更早还有内容", page.hasMore)
        // 页首序号与内容对得上：第 page.startOrdinal 条就是这一页的第一条
        assertEquals("u" + page.startOrdinal, page.messages.first().content)
    }

    @Test
    fun `range read returns exact ordinals across frames`() {
        val file = newFile()
        writeHeader(file)
        appendMessages(file, 0, 120, perFrame = 20)

        val page = SessionPaging.readRange(file, 45, 57)
        assertNotNull(page)
        page!!
        assertEquals(45, page.startOrdinal)
        assertEquals(12, page.messages.size)
        assertEquals(120, page.totalMessages)
        assertEquals("u45", page.messages.first().content)
        assertEquals("u56", page.messages.last().content)
    }

    @Test
    fun `appending extends the index without a full rebuild`() {
        val file = newFile()
        writeHeader(file)
        appendMessages(file, 0, 40, perFrame = 20)
        val first = SessionPaging.sync(file)!!
        assertEquals(3, first.frames.size) // header + 2 帧

        appendMessages(file, 40, 15, perFrame = 15)
        val second = SessionPaging.sync(file)!!
        assertEquals(4, second.frames.size)
        assertEquals(55, second.totalMessages)
        assertEquals(file.length(), second.frames.last().end)
    }

    @Test
    fun `trunc forces a full rebuild and pulls the total back`() {
        val file = newFile()
        writeHeader(file)
        appendMessages(file, 0, 20, perFrame = 20)
        assertEquals(20, SessionPaging.sync(file)!!.totalMessages)

        // 回滚到第 8 条，再追加一条（mno 从 8 起）
        writeFrame(
            file,
            listOf(
                SessionLog.truncEvent(seq++, 2L, 8),
                SessionLog.msgEvent(seq++, 2L, 8, SessionStore.messageToJson(ChatMessage("user", "after-trunc")))
            )
        )
        val rebuilt = SessionPaging.sync(file)!!
        assertEquals("8 条保留 + 1 条新增", 9, rebuilt.totalMessages)
        assertEquals(3, rebuilt.frames.size) // header + 原帧 + 截断帧
        val page = SessionPaging.readRange(file, 8, 9)!!
        assertEquals("after-trunc", page.messages.single().content)
    }

    @Test
    fun `corrupt index is rebuilt instead of failing the read`() {
        val file = newFile()
        writeHeader(file)
        appendMessages(file, 0, 30, perFrame = 15)
        SessionPaging.sync(file)

        SessionPaging.indexFile(file).writeText("{not json")
        val index = SessionPaging.sync(file)
        assertNotNull(index)
        assertEquals(30, index!!.totalMessages)

        // 索引整个删掉也一样：读取端必须自愈
        SessionPaging.deleteIndex(file)
        val page = SessionPaging.readTail(file)
        assertNotNull(page)
        assertEquals(30, page!!.totalMessages)
    }

    /**
     * 判据：打开 1000 轮的会话，首屏只解压首屏所需帧。
     *
     * 2000 条消息、每帧 50 条 → 41 帧（含 header）。首屏一页（≥50 条且 ≥2 轮）应当只落在最后一两帧里，
     * 与总帧数无关；这条数字就是「不随总量线性膨胀」的证据。
     */
    @Test
    fun `tail page does not decode the whole file`() {
        val file = newFile()
        writeHeader(file)
        appendMessages(file, 0, 2000, perFrame = 50)
        val index = SessionPaging.sync(file)!!
        assertEquals(41, index.frames.size)
        assertEquals(2000, index.totalMessages)

        SessionPaging.resetFrameCounter()
        val page = SessionPaging.readTail(file)!!
        assertEquals(2000, page.totalMessages)
        assertTrue("至少一整页", page.messages.size >= SessionPaging.PAGE_MESSAGES)
        assertTrue(
            "首屏解压帧数应与总量无关（实际 " + SessionPaging.framesDecoded + " 帧）",
            SessionPaging.framesDecoded <= 3
        )
    }

    /**
     * 区间读取只解必要的帧：区间之后没有 `upd` 时，止于区间末帧，不解尾部。
     * 一旦尾部出现 `upd`（用量回填就写在收尾帧），必须折到末尾，否则会读到替换前的内容。
     */
    @Test
    fun `range read stops at the range end unless a later frame updates`() {
        val file = newFile()
        writeHeader(file)
        appendMessages(file, 0, 600, perFrame = 50) // header + 12 帧
        val index = SessionPaging.sync(file)!!
        assertEquals(13, index.frames.size)

        SessionPaging.resetFrameCounter()
        val page = SessionPaging.readRange(file, 0, 20)!!
        assertEquals("u0", page.messages.first().content)
        assertEquals(20, page.messages.size)
        val withoutUpd = SessionPaging.framesDecoded
        assertTrue("无晚到替换时应只解区间内那几帧（实际 $withoutUpd）", withoutUpd <= 2)

        // 尾部补一条原位替换（针对第 5 条）：此时区间读取必须折到末尾才能读到新内容
        val updated = ChatMessage("user", "u5-updated")
        writeFrame(file, listOf(SessionLog.updEvent(seq++, 3L, 5, SessionStore.messageToJson(updated))))
        SessionPaging.sync(file)
        SessionPaging.resetFrameCounter()
        val again = SessionPaging.readRange(file, 0, 20)!!
        assertEquals("u5-updated", again.messages[5].content)
        assertTrue("存在晚到替换时必须折到末尾（实际 ${SessionPaging.framesDecoded}）",
            SessionPaging.framesDecoded > withoutUpd)
    }

    @Test
    fun `range read skips later update frames that do not touch its ordinals`() {
        val file = newFile()
        writeHeader(file)
        appendMessages(file, 0, 600, perFrame = 50)
        SessionPaging.sync(file)
        val updated = ChatMessage("user", "u5-updated")
        writeFrame(file, listOf(SessionLog.updEvent(seq++, 3L, 5, SessionStore.messageToJson(updated))))
        SessionPaging.sync(file)

        SessionPaging.resetFrameCounter()
        val unrelated = SessionPaging.readRange(file, 200, 220)!!
        val unrelatedFrames = SessionPaging.framesDecoded
        assertEquals(20, unrelated.messages.size)
        assertTrue(
            "区间无关的更新帧不应被解压（实际 ${SessionPaging.framesDecoded}）",
            SessionPaging.framesDecoded <= 2
        )

        SessionPaging.resetFrameCounter()
        val hit = SessionPaging.readRange(file, 0, 20)!!
        assertEquals("u5-updated", hit.messages[5].content)
        assertTrue("命中区间的更新帧必须一起折（无关 ${unrelatedFrames}，命中 ${SessionPaging.framesDecoded}）",
            SessionPaging.framesDecoded > unrelatedFrames)
    }

    @Test
    fun `token index follows appends updates and truncation`() {
        val file = newFile()
        writeHeader(file)
        appendMessages(file, 0, 40, perFrame = 20)
        val first = SessionPaging.sync(file)!!
        assertEquals(40, first.messageTokens.size)
        assertEquals(40, first.roleCodes.size)
        var expectedUser = 0
        var expectedAssistant = 0
        for (i in 0 until 40) {
            val message = ChatMessage(if (i % 2 == 0) "user" else "assistant", "u$i")
            if (i % 2 == 0) expectedUser += TokenEstimate.message(message)
            else expectedAssistant += TokenEstimate.message(message)
        }
        val before = SessionPaging.tokenTotals(file, 0, 40)!!
        assertEquals(expectedUser, before.user)
        assertEquals(expectedAssistant, before.assistant)

        val longer = ChatMessage("user", "u4-" + "x".repeat(80))
        writeFrame(file, listOf(SessionLog.updEvent(seq++, 2L, 4, SessionStore.messageToJson(longer))))
        SessionPaging.sync(file)
        val afterUpdate = SessionPaging.tokenTotals(file, 0, 40)!!
        assertEquals(before.user - TokenEstimate.message(ChatMessage("user", "u4")) +
            TokenEstimate.message(longer), afterUpdate.user)
        assertEquals('u', SessionPaging.roleAt(file, 4))

        writeFrame(
            file,
            listOf(
                SessionLog.truncEvent(seq++, 3L, 10),
                SessionLog.msgEvent(seq++, 3L, 10, SessionStore.messageToJson(ChatMessage("tool", "after-trunc")))
            )
        )
        val rebuilt = SessionPaging.sync(file)!!
        assertEquals(11, rebuilt.totalMessages)
        assertEquals(11, rebuilt.messageTokens.size)
        val all = SessionPaging.tokenTotals(file, 0, 11)!!
        assertEquals(TokenEstimate.message(ChatMessage("tool", "after-trunc")), all.tool)
    }

    /**
     * 回滚的安全前提：界面只载入尾部时，`readRange(0, total)` 仍能拿到全量正文。
     *
     * 这是「回滚/删除不许只按窗口截断」在数据层的兜底证据——补读不依赖窗口内容。
     */
    @Test
    fun `full range stays readable when only the tail is loaded`() {
        val file = newFile()
        writeHeader(file)
        appendMessages(file, 0, 600, perFrame = 50)
        val tail = SessionPaging.readTail(file)!!
        assertTrue("首屏只载入尾部", tail.startOrdinal > 0)

        val all = SessionPaging.readRange(file, 0, tail.totalMessages)!!
        assertEquals(600, all.messages.size)
        assertEquals("u0", all.messages.first().content)
        assertEquals("u599", all.messages.last().content)
    }

    @Test
    fun `ordinal before the window falls back to the first loaded item`() {
        // 本轮起点早于已载入区：退让到窗口首条（0），不得读成负数或读错位
        assertEquals(0, SessionPaging.localIndex(950, 960))
        assertEquals(10, SessionPaging.localIndex(970, 960))
    }

    @Test
    fun `deleting a session also drops its index file`() {
        val file = newFile()
        writeHeader(file)
        appendMessages(file, 0, 30, perFrame = 15)
        SessionPaging.sync(file)
        assertTrue(SessionPaging.indexFile(file).isFile)

        SessionPaging.deleteIndexForSession(file.parentFile, id)
        assertTrue("索引必须删掉，否则正文没了索引还在", !SessionPaging.indexFile(file).exists())
        assertTrue("正文不能动", file.isFile)
    }

    @Test
    fun `shorter file is detected by length and rebuilt`() {
        val file = newFile()
        writeHeader(file)
        appendMessages(file, 0, 40, perFrame = 20)
        assertEquals(40, SessionPaging.sync(file)!!.totalMessages)

        // 同路径变短（模拟回滚后被重写）：长度不同，必须重建而不是沿用旧索引
        file.delete()
        seq = 0L
        writeHeader(file)
        appendMessages(file, 0, 20, perFrame = 20)
        val index = SessionPaging.sync(file)!!
        assertEquals(20, index.totalMessages)
        // 越界请求被夹到空页，不会把已不存在的 40 条读回来
        val page = SessionPaging.readRange(file, 20, 41)!!
        assertTrue(page.messages.isEmpty())
        assertEquals(20, page.totalMessages)
    }
}
