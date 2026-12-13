package com.zmf.agent.core.store

import com.zmf.agent.capability.context.capsule.CapsuleWriter
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 胶囊落盘：只留最新一份、旧份进归档、写失败不留半份、正文超长截断。
 *
 * 只驱动接收 [File] 的内部重载，不依赖 Android Context。胶囊是压缩后的交接件，
 * 它「悄悄丢了」不会被任何界面报错，因此这些边界必须由测试守住。
 */
class ContextArchiveStoreCapsuleTest {

    private lateinit var root: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("ctx-capsule").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun capsule(sessionId: String = "1001") =
        File(File(root, ContextArchiveStore.CAPSULE_DIR), sessionId + ".md")

    private fun archived(sessionId: String = "1001"): List<File> =
        File(File(root, ContextArchiveStore.ARCHIVE_DIR), sessionId)
            .listFiles { f -> f.isFile }
            ?.sortedBy { it.name }
            ?: emptyList()

    @Test
    fun `first write creates the capsule and leaves no temp file`() {
        val ok = ContextArchiveStore.writeCapsuleTo(root, "1001", "# 胶囊\n正文", 1_000L)
        assertTrue(ok)
        assertTrue(capsule().isFile)
        assertEquals("# 胶囊\n正文", capsule().readText(Charsets.UTF_8))
        assertFalse("半份临时文件必须清掉", File(File(root, ContextArchiveStore.CAPSULE_DIR), "1001.md.tmp").exists())
        assertTrue("首次写入没有旧份可归档", archived().isEmpty())
    }

    /** 第二次写入：活文件换成新内容，旧份进归档（时间戳不重名）。 */
    @Test
    fun `second write archives the previous capsule`() {
        ContextArchiveStore.writeCapsuleTo(root, "1001", "旧胶囊", 1_000L)
        ContextArchiveStore.writeCapsuleTo(root, "1001", "新胶囊", 2_000L)
        assertEquals("新胶囊", capsule().readText(Charsets.UTF_8))
        val old = archived()
        assertEquals(1, old.size)
        assertEquals("旧胶囊", old[0].readText(Charsets.UTF_8))
    }

    /** 同一毫秒连写两次：归档文件名顺延，不覆盖上一份。 */
    @Test
    fun `archive never overwrites on timestamp collision`() {
        ContextArchiveStore.writeCapsuleTo(root, "1001", "一", 5_000L)
        ContextArchiveStore.writeCapsuleTo(root, "1001", "二", 5_000L)
        ContextArchiveStore.writeCapsuleTo(root, "1001", "三", 5_000L)
        assertEquals("三", capsule().readText(Charsets.UTF_8))
        assertEquals(2, archived().size)
        assertEquals(setOf("一", "二"), archived().map { it.readText(Charsets.UTF_8) }.toSet())
    }

    /** 空内容与空 id 都不写：没有正文的胶囊比没有胶囊更糟（会让下一轮以为已有交接件）。 */
    @Test
    fun `blank content or blank id writes nothing`() {
        assertFalse(ContextArchiveStore.writeCapsuleTo(root, "1001", "", 1_000L))
        assertFalse(ContextArchiveStore.writeCapsuleTo(root, "", "正文", 1_000L))
        assertNull(capsuleFileOrNull())
    }

    private fun capsuleFileOrNull(): File? = capsule().takeIf { it.isFile }

    /** 清除时胶囊一并消失：purge 与界面删除都走 clearIn，胶囊不能成为「删不掉的残留」。 */
    @Test
    fun `clear removes capsule and its archive`() {
        ContextArchiveStore.writeCapsuleTo(root, "1001", "一", 1_000L)
        ContextArchiveStore.writeCapsuleTo(root, "1001", "二", 2_000L)
        assertNotNull(capsuleFileOrNull())
        ContextArchiveStore.clearIn(root, "1001")
        assertNull(capsuleFileOrNull())
        assertTrue(archived().isEmpty())
    }

    /** 正文超 4000 字截断：渲染层截，抬头与召回行不受影响。 */
    @Test
    fun `over long body is truncated to the limit`() {
        val body = "字".repeat(CapsuleWriter.MAX_BODY_CHARS + 500)
        val text = CapsuleWriter.render("1001", body, CapsuleWriter.TRIGGER_GATE, 1_000L)
        assertTrue(text.contains(body.take(CapsuleWriter.MAX_BODY_CHARS)))
        assertFalse("超出部分必须截掉", text.contains("字".repeat(CapsuleWriter.MAX_BODY_CHARS + 1)))
        assertTrue("抬头保留", text.startsWith("# 上下文胶囊 · 会话 1001"))
        assertTrue("召回行保留", text.contains("## 召回"))
        assertTrue(text.contains(CapsuleWriter.TRIGGER_GATE))
    }

    @Test
    fun `rendered capsule names the session event flow`() {
        val text = CapsuleWriter.render("1795302021436", "正文", CapsuleWriter.TRIGGER_MANUAL, 1_000L)
        assertTrue(text.contains("appdata/context/events/1795302021436.jsonl"))
        assertTrue(text.contains(CapsuleWriter.TRIGGER_MANUAL))
    }

    /** 归档只留 3 代：连写 5 份后归档剩 3 份，且是最近三份（dsh-handover 1.1.5「锚点保留 3 代」）。 */
    @Test
    fun `archive keeps only the newest three generations`() {
        for (i in 1..5) ContextArchiveStore.writeCapsuleTo(root, "1001", "第" + i + "份", i * 1_000L)
        assertEquals("第5份", capsule().readText(Charsets.UTF_8))
        val old = archived()
        assertEquals(ContextArchiveStore.MAX_CAPSULE_GENERATIONS, old.size)
        assertEquals(listOf("第2份", "第3份", "第4份"), old.map { it.readText(Charsets.UTF_8) })
    }

    /** 有标题结构时按优先级裁剪：约束先留，其余先丢，末尾写明省略段数。 */
    @Test
    fun `structured over long body keeps constraints first and counts omissions`() {
        val body = listOf(
            "背景：" + "甲".repeat(1_200),
            "目标：" + "乙".repeat(1_200),
            "约束：" + "丙".repeat(1_200),
            "其余一：" + "丁".repeat(1_200),
            "其余二：" + "戊".repeat(1_200)
        ).joinToString("\n\n")
        val text = CapsuleWriter.render("1001", body, CapsuleWriter.TRIGGER_GATE, 1_000L)
        assertTrue("约束原文必须保留", text.contains("丙".repeat(1_200)))
        assertTrue("目标与状态必须保留", text.contains("乙".repeat(1_200)))
        assertFalse("优先级最低的段落先丢", text.contains("丁".repeat(1_200)))
        assertFalse(text.contains("戊".repeat(1_200)))
        assertTrue("末尾写明省略段数", text.contains("已省略 2 段"))
    }

    /** 约束本身即超上限：不裁约束，只注明已超上限。 */
    @Test
    fun `over long constraints are kept whole and marked`() {
        val body = "约束：" + "字".repeat(CapsuleWriter.MAX_BODY_CHARS + 500)
        val text = CapsuleWriter.render("1001", body, CapsuleWriter.TRIGGER_ASSISTANT, 1_000L)
        assertTrue("约束一个字都不能丢", text.contains("字".repeat(CapsuleWriter.MAX_BODY_CHARS + 500)))
        assertTrue(text.contains("已超过 " + CapsuleWriter.MAX_BODY_CHARS + " 字渲染上限"))
    }
}
