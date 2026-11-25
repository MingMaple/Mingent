package com.zmf.agent.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 下载文件名的重名处理：同名时追加序号，不覆盖已有文件。
 *
 * 只测纯函数 [BrowserHolder.uniqueDownloadName]；真正的下载由系统 DownloadManager 完成。
 */
class DownloadNameTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun keepsNameWhenNoConflict() {
        val dir = tmp.newFolder("downloads")
        assertEquals("报告.pdf", BrowserHolder.uniqueDownloadName(dir, "报告.pdf"))
    }

    @Test
    fun appendsIndexBeforeExtension() {
        val dir = tmp.newFolder("downloads2")
        File(dir, "报告.pdf").writeText("old")
        assertEquals("报告 (1).pdf", BrowserHolder.uniqueDownloadName(dir, "报告.pdf"))
    }

    @Test
    fun keepsIncreasingIndexUntilFree() {
        val dir = tmp.newFolder("downloads3")
        File(dir, "a.txt").writeText("1")
        File(dir, "a (1).txt").writeText("2")
        assertEquals("a (2).txt", BrowserHolder.uniqueDownloadName(dir, "a.txt"))
    }

    @Test
    fun handlesNameWithoutExtensionAndBlankInput() {
        val dir = tmp.newFolder("downloads4")
        File(dir, "plain").writeText("1")
        assertEquals("plain (1)", BrowserHolder.uniqueDownloadName(dir, "plain"))
        assertEquals("download", BrowserHolder.uniqueDownloadName(dir, "   "))
    }
}
