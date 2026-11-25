package com.zmf.agent.core.store

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 上下文产物落盘层的纯文件逻辑测试。
 *
 * 全部用例只驱动接收 [File] 的内部重载，不依赖 Android Context：轮转阈值改成 3 条即可在
 * 毫秒级验证「先到者轮转、只留两代」，不必真写两万条。
 */
class ContextArchiveStoreTest {

    private lateinit var root: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("ctx-archive").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun draft(preview: String, kind: String = "compress", at: Long = 1_000L) =
        ContextFlowDraft(at = at, kind = kind, role = "assistant", ok = true, from = 0, to = 2, chars = 9, preview = preview, ref = 1)

    @Test
    fun `append assigns increasing seq and reads back in order`() {
        val first = ContextArchiveStore.appendTo(root, "1001", draft("第一段"))
        val second = ContextArchiveStore.appendTo(root, "1001", draft("第二段"))
        val third = ContextArchiveStore.appendTo(root, "1001", draft("第三段", kind = "clear"))

        assertEquals(1L, first)
        assertEquals(2L, second)
        assertEquals(3L, third)
        val events = ContextArchiveStore.readFrom(root, "1001")
        assertEquals(3, events.size)
        assertEquals(listOf(1L, 2L, 3L), events.map { it.seq })
        assertEquals("第三段", events[2].preview)
        assertEquals("clear", events[2].kind)
        // 另一条会话互不影响
        assertEquals(1L, ContextArchiveStore.appendTo(root, "1002", draft("独立会话")))
    }

    @Test
    fun `rotation keeps two generations and seq keeps increasing`() {
        // 阈值 3 条：写满 3 条后第 4 次追加触发轮转
        repeat(3) { index ->
            ContextArchiveStore.appendTo(root, "1001", draft("第" + (index + 1) + "段"), maxEvents = 3)
        }
        assertEquals(1, File(root, "events").listFiles()?.size)

        ContextArchiveStore.appendTo(root, "1001", draft("第4段"), maxEvents = 3)
        val files = File(root, "events").listFiles()?.map { it.name }?.sorted() ?: emptyList()
        assertEquals(listOf("1001.1.jsonl", "1001.jsonl"), files)

        // 再写满一轮：上一代被覆盖，事件总数仍是「活文件 + 上一代」
        repeat(3) { index ->
            ContextArchiveStore.appendTo(root, "1001", draft("第" + (index + 5) + "段"), maxEvents = 3)
        }
        ContextArchiveStore.appendTo(root, "1001", draft("第8段"), maxEvents = 3)
        assertEquals(2, File(root, "events").listFiles()?.size)
        val seqs = ContextArchiveStore.readFrom(root, "1001").map { it.seq }
        assertEquals(listOf(4L, 5L, 6L, 7L, 8L), seqs)
    }

    @Test
    fun `rotation triggers on byte limit as well`() {
        assertFalse(ContextArchiveStore.needsRotation(lines = 1, bytes = 10, maxEvents = 3, maxBytes = 100))
        assertTrue(ContextArchiveStore.needsRotation(lines = 3, bytes = 10, maxEvents = 3, maxBytes = 100))
        assertTrue(ContextArchiveStore.needsRotation(lines = 1, bytes = 100, maxEvents = 3, maxBytes = 100))
    }

    @Test
    fun `clear removes all four kinds of artifacts`() {
        ContextArchiveStore.appendTo(root, "1001", draft("流水"))
        val capsule = File(File(root, "capsule"), "1001.md").apply { parentFile?.mkdirs(); writeText("胶囊") }
        val handover = File(File(root, "handover"), "1001.md").apply { parentFile?.mkdirs(); writeText("交接") }
        val archive = File(File(root, "archive"), "1001").apply { mkdirs() }
        File(archive, "1795561088000.jsonl").writeText("{}")
        val other = File(File(root, "capsule"), "1002.md").apply { parentFile?.mkdirs(); writeText("别人的") }

        ContextArchiveStore.clearIn(root, "1001")

        assertFalse(File(File(root, "events"), "1001.jsonl").exists())
        assertFalse(capsule.exists())
        assertFalse(handover.exists())
        assertFalse(archive.exists())
        // 只删本条会话的产物
        assertTrue(other.exists())
        assertTrue(ContextArchiveStore.readFrom(root, "1001").isEmpty())

        // 幂等：再删一次不抛
        ContextArchiveStore.clearIn(root, "1001")
    }

    @Test
    fun `parse rejects broken lines and round trips all fields`() {
        val line = ContextArchiveStore.toLine(draft("正文", kind = "fallback"), 7L)
        val parsed = ContextArchiveStore.parseLine(line)
        assertEquals(7L, parsed?.seq)
        assertEquals("fallback", parsed?.kind)
        assertEquals("assistant", parsed?.role)
        assertEquals(9, parsed?.chars)
        assertEquals(1, parsed?.ref)

        assertNull(ContextArchiveStore.parseLine(""))
        assertNull(ContextArchiveStore.parseLine("不是 JSON"))
        assertNull(ContextArchiveStore.parseLine("{\"at\":1,\"kind\":\"compress\"}"))
        assertNull(ContextArchiveStore.parseLine("{\"seq\":3}"))
    }

    @Test
    fun `backup whitelist accepts only numeric md and jsonl`() {
        listOf("1001.jsonl", "1001.md", "0.md").forEach {
            assertTrue("应接受：" + it, ContextArchiveStore.fileNameAllowed(it))
        }
        listOf("1001.1.jsonl", "abc.jsonl", "1001.txt", "", "../1001.jsonl").forEach {
            assertFalse("应拒绝：" + it, ContextArchiveStore.fileNameAllowed(it))
        }
    }

    @Test
    fun `backup entries cover three sections plus archive`() {
        ContextArchiveStore.appendTo(root, "1001", draft("流水"))
        File(File(root, "capsule"), "1001.md").apply { parentFile?.mkdirs(); writeText("胶囊") }
        File(File(root, "handover"), "1001.md").apply { parentFile?.mkdirs(); writeText("交接") }
        File(File(root, "archive"), "1001").mkdirs()
        File(File(root, "archive/1001"), "1795561088000.jsonl").writeText("{}")
        // 轮转出的上一代不在白名单内，导出时自然被排除
        File(File(root, "events"), "1001.1.jsonl").writeText("{}")

        val paths = ContextArchiveStore.backupEntries(root).map { it.first }.sorted()
        assertEquals(
            listOf(
                "archive/1001/1795561088000.jsonl",
                "capsule/1001.md",
                "events/1001.jsonl",
                "handover/1001.md"
            ),
            paths
        )
    }

    @Test
    fun `import target accepts only two segment whitelisted names`() {
        assertEquals(
            File(File(root, "events"), "1001.jsonl").path,
            ContextArchiveStore.importTarget(root, "events/1001.jsonl")?.path
        )
        assertEquals(
            File(File(root, "capsule"), "1001.md").path,
            ContextArchiveStore.importTarget(root, "capsule/1001.md")?.path
        )
        listOf(
            "archive/1001/1795561088000.jsonl", // 归档只导出不导入
            "events/1001.1.jsonl",              // 轮转份不进备份
            "events/1001.md",                   // 扩展名与子目录不匹配
            "capsule/1001.jsonl",
            "unknown/1001.jsonl",
            "events/../1001.jsonl",
            "events/1001.jsonl/extra",
            "1001.jsonl"
        ).forEach {
            assertNull("应拒绝：" + it, ContextArchiveStore.importTarget(root, it))
        }
    }

    @Test
    fun `sanitize keeps good lines and drops broken ones`() {
        val good = ContextArchiveStore.toLine(draft("甲"), 1L) + "\n" + ContextArchiveStore.toLine(draft("乙"), 2L) + "\n"
        val raw = good.toByteArray(Charsets.UTF_8)
        // 全好：原样返回（不重组字节）
        assertTrue(raw.contentEquals(ContextArchiveStore.sanitizeEvents(raw)))

        val mixed = (good + "坏行\n" + ContextArchiveStore.toLine(draft("丙"), 3L) + "\n").toByteArray(Charsets.UTF_8)
        val cleaned = ContextArchiveStore.sanitizeEvents(mixed)!!
        val lines = String(cleaned, Charsets.UTF_8).trim().split('\n')
        assertEquals(3, lines.size)
        assertTrue(lines.none { it == "坏行" })

        assertNull(ContextArchiveStore.sanitizeEvents("全是坏行\n".toByteArray(Charsets.UTF_8)))
    }
}
