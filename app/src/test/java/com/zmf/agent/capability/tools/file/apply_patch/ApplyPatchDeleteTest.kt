package com.zmf.agent.capability.tools.file.apply_patch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * apply_patch 删除的分支：能进回收站就进，进不了才直接删除。
 *
 * 为什么单独测这条：apply_patch 过去直接调用 File.delete()，工作区内的 SAFE 判定
 * 不会要求授权码，于是绕过回收站、删除后不可撤销；这两条分支固定「优先回收站」的口径。
 */
class ApplyPatchDeleteTest {

    private fun tempDir(): File = Files.createTempDirectory("patchdelete").toFile()

    @Test
    fun movesTargetIntoTrashWhenAvailable() {
        val root = tempDir()
        val target = File(root, "notes.md").apply { writeText("keep") }
        val trash = File(root, "trash").apply { mkdirs() }

        val outcome = deletePatchTarget(target) {
            target.renameTo(File(trash, "payload"))
        }

        assertEquals(PatchDeleteOutcome.TRASHED, outcome)
        assertFalse("原位置应消失", target.exists())
        assertTrue("回收站中应有内容", File(trash, "payload").exists())
        root.deleteRecursively()
    }

    @Test
    fun deletesDirectlyWhenTrashUnavailable() {
        val root = tempDir()
        val target = File(root, "notes.md").apply { writeText("keep") }

        val outcome = deletePatchTarget(target) { false }

        assertEquals(PatchDeleteOutcome.DELETED, outcome)
        assertFalse(target.exists())
        root.deleteRecursively()
    }

    @Test
    fun reportsFailureWhenNeitherPathSucceeds() {
        val root = tempDir()
        val target = File(root, "missing.md")

        val outcome = deletePatchTarget(target) { false }

        assertEquals(PatchDeleteOutcome.FAILED, outcome)
        root.deleteRecursively()
    }
}
