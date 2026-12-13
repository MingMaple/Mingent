package com.zmf.agent.core.store

import com.zmf.agent.core.model.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 会话折叠结果的并发回归（第八批）。
 *
 * 现场：`SessionStore.sessionFromFields` 把 `fold.chatMessages` 原样交给 `ChatSession.messages`，
 * 读侧随后在锁外迭代这份列表；写侧 `SessionLog.appendEvents` 若就地 add，迭代中途就会命中
 * `ConcurrentModificationException`（日志「会话落盘失败」）。
 *
 * 两个用例分别守住「已交付引用不变」与「并发读写不抛异常」，同时核对消息不丢、不重、不乱序。
 */
class SessionStoreConcurrencyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun message(text: String): ChatMessage =
        ChatMessage(role = "user", content = text, createdAt = 1L)

    private fun seed(file: File, id: String, count: Int): SessionLog.Fold {
        val session = ChatSession(
            id = id,
            title = "并发",
            messages = (0 until count).map { message("seed-$it") },
            updatedAt = 123L
        )
        assertTrue(SessionLog.writeFull(file, session))
        return SessionLog.read(file)!!
    }

    /** 语义：append 之后，早先交给外部的列表引用内容不变（折叠结果按快照交付）。 */
    @Test
    fun appendEventsKeepsHandedOutSnapshotUnchanged() {
        val file = File(tmp.root, "3001.jsonl")
        val fold = seed(file, "3001", 2)
        val handedOutChat = fold.chatMessages
        val handedOutJson = fold.messages
        val before = handedOutChat.toList()

        assertTrue(
            SessionLog.appendEvents(
                file,
                fold,
                listOf(
                    SessionLog.msgEvent(0, 0L, 2, SessionStore.messageToJson(message("append-1"))),
                    SessionLog.msgEvent(0, 0L, 3, SessionStore.messageToJson(message("append-2")))
                )
            ) != null
        )

        assertEquals("已交付的 chatMessages 被就地改写", before.size, handedOutChat.size)
        assertEquals("已交付的 messages 被就地改写", 2, handedOutJson.size)
        assertEquals(listOf("seed-0", "seed-1"), handedOutChat.map { it.content })
        // 新折叠结果本身仍然完整（不可变交付不等于停止推进）
        assertEquals(
            listOf("seed-0", "seed-1", "append-1", "append-2"),
            fold.chatMessages.map { it.content }
        )
    }

    /**
     * 并发：1 线程循环追加 ≥2,000 次，3 线程循环遍历（1 个用早先取出的引用，2 个每轮重读字段），
     * 断言零异常；结束后内存折叠与磁盘重读的内容逐条一致。
     */
    @Test(timeout = 120_000)
    fun concurrentAppendAndIterateHasNoConcurrentModification() {
        val file = File(tmp.root, "3002.jsonl")
        val fold = seed(file, "3002", 200)
        val seedSize = fold.chatMessages.size
        val appends = 2_000

        val errors = ConcurrentLinkedQueue<Throwable>()
        val handedOut = fold.chatMessages
        val start = CountDownLatch(1)
        val done = AtomicBoolean(false)
        val iterations = AtomicInteger()

        val writer = Thread({
            start.await()
            try {
                repeat(appends) { i ->
                    val ok = SessionLog.appendEvents(
                        file,
                        fold,
                        listOf(
                            SessionLog.msgEvent(
                                0,
                                0L,
                                seedSize + i,
                                SessionStore.messageToJson(message("append-$i"))
                            )
                        )
                    )
                    if (ok == null) throw IllegalStateException("appendEvents 返回 null")
                }
            } catch (t: Throwable) {
                errors.add(t)
            } finally {
                done.set(true)
            }
        }, "session-log-writer")

        fun reader(name: String, useHandedOut: Boolean) = Thread({
            start.await()
            while (!done.get()) {
                try {
                    val list = if (useHandedOut) handedOut else fold.chatMessages
                    var chars = 0
                    for (m in list) chars += m.content.length
                    if (chars < 0) throw AssertionError("不可达")
                    iterations.incrementAndGet()
                } catch (t: Throwable) {
                    // 命中即记下并退出循环：一次就足以证明读侧被结构性破坏
                    errors.add(t)
                    return@Thread
                }
            }
        }, name)

        val readers = listOf(reader("session-reader-snapshot", true), reader("session-reader-field-1", false), reader("session-reader-field-2", false))
        readers.forEach { it.start() }
        writer.start()
        start.countDown()
        writer.join(60_000)
        readers.forEach { it.join(TimeUnit.SECONDS.toMillis(5)) }

        assertTrue("写入线程未在 60 秒内结束", !writer.isAlive)
        val firstError = errors.firstOrNull()
        val firstLine = firstError?.let { it.javaClass.name + ": " + it.message }
        val topFrame = firstError?.stackTrace?.firstOrNull()?.toString()
        assertEquals("并发读写出现异常（$firstLine / $topFrame）", 0, errors.size)
        assertTrue("读线程没有真正迭代", iterations.get() > 0)

        val contents = fold.chatMessages.map { it.content }
        assertEquals(seedSize + appends, contents.size)
        assertEquals("seed-0", contents.first())
        assertEquals("append-${appends - 1}", contents.last())
        assertEquals("消息出现重复", contents.size, contents.toSet().size)

        val reread = SessionLog.read(file)!!
        assertEquals("磁盘重读与内存折叠不一致", contents, reread.chatMessages.map { it.content })
    }
}
