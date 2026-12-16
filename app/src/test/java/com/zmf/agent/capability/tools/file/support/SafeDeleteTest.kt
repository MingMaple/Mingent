package com.zmf.agent.capability.tools.file.support

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 递归删除的执行层：目录树、软链接、缺失目标与深度上限。
 *
 * 这几条此前只在真机启动自检里跑（`SandboxRegression.collectFsCases`），其中软链接一条
 * 在创建失败时会被跳过。单元测试用临时目录跑同一套行为，把「不跟随软链接」与
 * 「软链接不计入释放字节」固定下来，避免以后改实现时静默退化。
 */
class SafeDeleteTest {

    private fun tempDir(): File = Files.createTempDirectory("safedelete").toFile()

    /** 整棵树删干净，统计按实际删除的条目计。 */
    @Test
    fun deletesNestedTreeAndCountsEntries() {
        val root = tempDir()
        val tree = File(root, "tree")
        File(tree, "sub/deeper").mkdirs()
        File(tree, "a.txt").writeText("aaa")
        File(tree, "sub/b.txt").writeText("bbb")

        val result = SafeDelete.delete(tree)

        assertTrue(result.existed)
        assertTrue("应当完整删除", result.complete)
        assertFalse(tree.exists())
        assertEquals(2, result.stats.files)
        assertTrue("目录数应覆盖三层", result.stats.dirs >= 3)
        assertEquals(6L, result.stats.bytes)
        assertEquals(0, result.stats.failed)
        root.deleteRecursively()
    }

    /** 软链接只删链接本身：链接指向的文件必须存活。 */
    @Test
    fun removesSymlinkWithoutFollowingIt() {
        val root = tempDir()
        val tree = File(root, "tree").apply { mkdirs() }
        val victim = File(root, "victim.txt").apply { writeText("keep") }
        val link = File(tree, "link")
        val linkOk = runCatching { Files.createSymbolicLink(link.toPath(), victim.toPath()) }.isSuccess
        assumeTrue("当前文件系统不支持创建软链接，跳过", linkOk)

        val result = SafeDelete.delete(tree)

        assertTrue(result.complete)
        assertFalse("链接本身应被删除", link.exists())
        assertTrue("链接目标不能被跟随删除", victim.exists())
        assertEquals("keep", victim.readText())
        root.deleteRecursively()
    }

    /** 软链接的长度按目标算，不能计入「本次释放字节」。 */
    @Test
    fun symlinkContributesNoBytes() {
        val root = tempDir()
        val tree = File(root, "tree").apply { mkdirs() }
        val victim = File(root, "victim.bin").apply { writeBytes(ByteArray(64 * 1024)) }
        val linkOk = runCatching { Files.createSymbolicLink(File(tree, "link").toPath(), victim.toPath()) }.isSuccess
        assumeTrue("当前文件系统不支持创建软链接，跳过", linkOk)

        val result = SafeDelete.delete(tree)

        assertEquals("软链接不应把目标大小算成释放字节", 0L, result.stats.bytes)
        assertTrue(victim.exists())
        root.deleteRecursively()
    }

    /** 目标本来不存在：existed=false，且 complete 也是 false（调用方不能把它读成成功）。 */
    @Test
    fun missingTargetReportsNotExisted() {
        val root = tempDir()
        val result = SafeDelete.delete(File(root, "missing"))
        assertFalse(result.existed)
        assertFalse(result.complete)
        root.deleteRecursively()
    }

    /**
     * 超过深度上限的子树按「删不掉」上报，不静默跳过。
     *
     * 目的在于让极端结构下不出现「回执说删完、实际留着」的状态，不鼓励删除超深目录。
     */
    @Test
    fun tooDeepTreeIsReportedAsFailure() {
        val root = tempDir()
        var cursor = root
        repeat(70) { cursor = File(cursor, "d") .apply { mkdirs() } }
        File(cursor, "deep.txt").writeText("x")

        val result = SafeDelete.delete(File(root, "d"))

        assertTrue("部分删除", result.stats.failed > 0)
        assertFalse("不应报完整删除", result.complete)
        assertTrue("最深处的文件应当留下", File(cursor, "deep.txt").exists())
        root.deleteRecursively()
    }
}
