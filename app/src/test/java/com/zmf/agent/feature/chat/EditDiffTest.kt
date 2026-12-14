package com.zmf.agent.feature.chat

import com.zmf.agent.uikit.markdown.CHAT_DIFF_MAX_LINES
import com.zmf.agent.uikit.markdown.DiffHunk
import com.zmf.agent.uikit.markdown.DiffRowKind
import com.zmf.agent.uikit.markdown.DiffTotals
import com.zmf.agent.uikit.markdown.diffRows
import com.zmf.agent.uikit.markdown.diffStatLabel
import com.zmf.agent.uikit.markdown.diffStatParts
import com.zmf.agent.uikit.markdown.diffTotals
import com.zmf.agent.uikit.markdown.diffViewport
import com.zmf.agent.uikit.markdown.shouldShowDiffStat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 编辑类工具的「+N -M」与展开体逐行差异。
 *
 * 覆盖四类判据：统计口径（只算改动行）、展开体与统计同源、流式前缀单调不减、
 * 失败与中止省略；另固定折叠上限（九行，头五尾四）与标题行文字格式。
 */
class EditDiffTest {

    private fun totalsOf(tool: String, args: String): DiffTotals? =
        editDiffHunks(tool, args)?.let { diffTotals(it) }

    @Test
    fun `write_file 整篇计为新增，删除为 0`() {
        val args = """{"file_path":"notes/a.md","content":"a\nb\nc"}"""
        val totals = totalsOf(WRITE_FILE_TOOL_NAME, args)
        assertEquals(DiffTotals(added = 3, removed = 0), totals)
        // 折叠态标题行读到的就是这一串
        assertEquals("+3 -0", diffStatLabel(3, 0))
    }

    @Test
    fun `edit_file 只统计真正变化的行，上下文不计入`() {
        val args = """{"file_path":"a.kt","old_string":"a\nb\nc","new_string":"a\nB\nc"}"""
        val hunks = editDiffHunks(EDIT_FILE_TOOL_NAME, args)
        assertEquals(DiffTotals(added = 1, removed = 1), hunks?.let { diffTotals(it) })
        val rows = diffRows(hunks.orEmpty())
        assertEquals(2, rows.count { it.kind == DiffRowKind.CONTEXT })
        assertEquals(1, rows.count { it.kind == DiffRowKind.ADD })
        assertEquals(1, rows.count { it.kind == DiffRowKind.DEL })
    }

    @Test
    fun `一行换成三行时新增三删除一`() {
        val args = """{"file_path":"a.txt","old_string":"x","new_string":"1\n2\n3"}"""
        assertEquals(DiffTotals(3, 1), totalsOf(EDIT_FILE_TOOL_NAME, args))
        assertEquals("+3 -1", diffStatLabel(3, 1))
    }

    @Test
    fun `apply_patch 汇总全部文件，新增文件全部计为新增`() {
        val patch = listOf(
            "*** Begin Patch",
            "*** Update File: src/a.kt",
            "@@",
            " keep",
            "-old",
            "+new1",
            "+new2",
            "+new3",
            "*** Add File: notes/b.md",
            "+line1",
            "+line2",
            "*** End Patch"
        ).joinToString("\n")
        val args = org.json.JSONObject().put("input", patch).toString()
        val hunks = editDiffHunks(APPLY_PATCH_TOOL_NAME, args)
        assertEquals(DiffTotals(added = 5, removed = 1), hunks?.let { diffTotals(it) })
        val rows = diffRows(hunks.orEmpty())
        // 两个文件各一行路径头
        assertEquals(2, rows.count { it.kind == DiffRowKind.PATH })
        assertEquals("src/a.kt", rows.first { it.kind == DiffRowKind.PATH }.text)
    }

    @Test
    fun `同一文件的多个块之间插空档`() {
        val patch = listOf(
            "*** Begin Patch",
            "*** Update File: a.kt",
            "@@",
            " one",
            "-two",
            "+TWO",
            "@@",
            " nine",
            "-ten",
            "+TEN",
            "*** End Patch"
        ).joinToString("\n")
        val args = org.json.JSONObject().put("input", patch).toString()
        val rows = diffRows(editDiffHunks(APPLY_PATCH_TOOL_NAME, args).orEmpty())
        assertEquals(1, rows.count { it.kind == DiffRowKind.PATH })
        assertEquals(1, rows.count { it.kind == DiffRowKind.GAP })
        assertEquals("⋯", rows.first { it.kind == DiffRowKind.GAP }.text)
    }

    @Test
    fun `展开体的增删行数恒等于标题行统计`() {
        val cases = listOf(
            WRITE_FILE_TOOL_NAME to """{"file_path":"a.md","content":"a\nb\nc\nd"}""",
            EDIT_FILE_TOOL_NAME to """{"file_path":"a.md","old_string":"a\nb","new_string":"a\nb\nc"}""",
            EDIT_FILE_TOOL_NAME to """{"file_path":"a.md","old_string":"x\ny","new_string":"y"}"""
        )
        for ((tool, args) in cases) {
            val hunks = editDiffHunks(tool, args) ?: error("应当有差异：" + tool)
            val totals = diffTotals(hunks)
            val rows = diffRows(hunks)
            assertEquals("新增行数", totals.added, rows.count { it.kind == DiffRowKind.ADD })
            assertEquals("删除行数", totals.removed, rows.count { it.kind == DiffRowKind.DEL })
        }
    }

    @Test
    fun `展开体按九行折叠，头五尾四`() {
        val content = (1..20).joinToString("\\n")
        val args = """{"file_path":"a.md","content":"$content"}"""
        val rows = diffRows(editDiffHunks(WRITE_FILE_TOOL_NAME, args).orEmpty())
        assertEquals(21, rows.size)
        val folded = diffViewport(rows, CHAT_DIFF_MAX_LINES, expanded = false)
        assertEquals(5, folded.head.size)
        assertEquals(4, folded.tail.size)
        assertEquals(12, folded.hidden)
        val opened = diffViewport(rows, CHAT_DIFF_MAX_LINES, expanded = true)
        assertEquals(21, opened.head.size)
        assertEquals(0, opened.hidden)
    }

    @Test
    fun `失败与中止不显示统计`() {
        val totals = DiffTotals(added = 3, removed = 1)
        assertTrue(shouldShowDiffStat(totals, ok = null, aborted = false))
        assertTrue(shouldShowDiffStat(totals, ok = true, aborted = false))
        assertFalse(shouldShowDiffStat(totals, ok = false, aborted = false))
        assertFalse(shouldShowDiffStat(totals, ok = true, aborted = true))
        assertFalse(shouldShowDiffStat(DiffTotals(0, 0), ok = true, aborted = false))
        assertFalse(shouldShowDiffStat(null, ok = true, aborted = false))
    }

    @Test
    fun `参数未拼完时不显示，分片到达时单调不减`() {
        val args = """{"file_path":"notes/a.md","content":"1\n2\n3"}"""
        var previous = 0
        for (length in 0..args.length) {
            val prefix = args.substring(0, length)
            val added = totalsOf(WRITE_FILE_TOOL_NAME, prefix)?.added ?: 0
            if (length < args.length) {
                // 半截 JSON 解不出统计：「不显示」等价于 0
                assertEquals("前缀 " + length + " 不应给出统计", 0, added)
            }
            assertTrue("前缀 " + length + " 出现回退", added >= previous)
            previous = added
        }
        assertEquals(3, previous)
    }

    @Test
    fun `非编辑类工具没有差异`() {
        assertNull(editDiffHunks("read_file", """{"file_path":"a.md"}"""))
        assertNull(editDiffHunks("terminal", """{"command":"ls"}"""))
    }

    @Test
    fun `不可用的补丁不显示统计`() {
        val args = """{"input":"*** Begin Patch\n*** Update File: a.kt\n@@\n-oops"}"""
        assertNull(editDiffHunks(APPLY_PATCH_TOOL_NAME, args))
        // 半截补丁（流式中途）同样不显示
        assertNull(editDiffHunks(APPLY_PATCH_TOOL_NAME, """{"input":"*** Begin Patch\n*** Update Fi"""))
    }

    @Test
    fun `统计文字与两段配色文字同源`() {
        val parts = diffStatParts(12, 3)
        assertEquals("+12", parts.addedText)
        assertEquals("-3", parts.removedText)
        assertEquals("+12 -3", diffStatLabel(12, 3))
        assertEquals(parts.addedText + " " + parts.removedText, diffStatLabel(12, 3))
    }

    @Test
    fun `空行是行终止符而非多一行`() {
        val hunk = DiffHunk(path = "a.md", oldText = null, newText = "a\nb\n")
        assertEquals(DiffTotals(2, 0), diffTotals(listOf(hunk)))
    }
}
