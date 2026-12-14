package com.zmf.agent.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 管理标签页导航状态的判据（委派件 §8.2，判据 2、3 的源码级验证）：
 * - 逐级进入 3 层后按返回 3 次逐层退出，栈空后再返回交回页面层；
 * - 路径条跳转不换标签页、同样入栈；
 * - 编辑态输入的绝对路径按「尾部是文件则只打开其所在文件夹」归一。
 */
class FileBrowserNavTest {

    private fun nav() = DirNavState()

    // ---- 跳转栈 ----

    @Test
    fun threeLevelsDownAndThreeBacksReturnToStart() {
        val nav = nav()
        nav.enter("docs")
        nav.enter("docs/sub")
        nav.enter("docs/sub/deep")
        assertEquals(3, nav.backStack.size)
        assertEquals("docs/sub/deep", nav.currentDir)

        assertTrue(nav.back())
        assertEquals("docs/sub", nav.currentDir)
        assertTrue(nav.back())
        assertEquals("docs", nav.currentDir)
        assertTrue(nav.back())
        assertEquals("", nav.currentDir)
        assertEquals(0, nav.backStack.size)
        // 第 4 次返回栈已空：交给调用方退到页面之外
        assertFalse(nav.back())
    }

    @Test
    fun everyJumpIsRecordedIncludingPathBarJumps() {
        val nav = nav()
        nav.enter("docs")
        // 模拟点路径条跳到另一层：跳转同样入栈，返回回到出发层
        nav.jump("reports", null)
        assertEquals(2, nav.backStack.size)
        assertEquals("docs", nav.backStack[1])
        nav.back()
        assertEquals("docs", nav.currentDir)
        // 跳到当前所在层是空操作：不产生重复记录
        nav.jump("docs", null)
        assertEquals(1, nav.backStack.size)
    }

    @Test
    fun editJumpCarriesFilterAndBackClearsIt() {
        val nav = nav()
        nav.jump("docs", "报告")
        assertEquals("docs", nav.currentDir)
        assertEquals("报告", nav.filter)
        nav.back()
        assertNull(nav.filter)
    }

    @Test
    fun enteringSameDirectoryDoesNotDuplicateStackEntry() {
        val nav = nav()
        nav.enter("docs")
        nav.enter("docs")
        assertEquals(1, nav.backStack.size)
    }

    // ---- 编辑态路径归一 ----

    private val root = "/root"

    private fun isDirectory(rel: String) = rel == "" || rel == "docs" || rel == "docs/sub"

    private fun exists(rel: String) = isDirectory(rel) || rel == "docs/a.md"

    @Test
    fun tailThatIsAnExistingFileOpensItsParentDirectory() {
        val result = resolveEnteredPath(root, "/root/docs/a.md", ::exists, ::isDirectory)
        assertTrue(result.valid)
        assertEquals("docs", result.dirRel)
        assertNull(result.filter)
    }

    @Test
    fun tailThatDoesNotExistOpensParentWithFilter() {
        val result = resolveEnteredPath(root, "/root/docs/missing.md", ::exists, ::isDirectory)
        assertTrue(result.valid)
        assertEquals("docs", result.dirRel)
        assertEquals("missing.md", result.filter)
    }

    @Test
    fun tailThatIsADirectoryOpensThatDirectory() {
        val result = resolveEnteredPath(root, "/root/docs/sub/", ::exists, ::isDirectory)
        assertTrue(result.valid)
        assertEquals("docs/sub", result.dirRel)
        assertNull(result.filter)
    }

    @Test
    fun pathOutsideWorkspaceIsRejected() {
        assertFalse(resolveEnteredPath(root, "/elsewhere/a.md", ::exists, ::isDirectory).valid)
    }

    @Test
    fun missingParentDirectoryIsRejected() {
        val result = resolveEnteredPath(root, "/root/nope/a.md", ::exists, ::isDirectory)
        assertFalse(result.valid)
    }

    @Test
    fun backslashesAndRelativePathsAreAccepted() {
        val backslash = resolveEnteredPath(root, "\\root\\docs\\a.md", ::exists, ::isDirectory)
        assertTrue(backslash.valid)
        assertEquals("docs", backslash.dirRel)
        val relative = resolveEnteredPath(root, "docs/a.md", ::exists, ::isDirectory)
        assertTrue(relative.valid)
        assertEquals("docs", relative.dirRel)
    }

    // ---- 工作区以外的绝对路径 ----

    private fun externalIsDir(abs: String) =
        abs == "/sdcard" || abs == "/sdcard/Download" || abs == "/"

    private fun externalExists(abs: String) =
        externalIsDir(abs) || abs == "/sdcard/Download/note.txt"

    @Test
    fun externalDirectoryBecomesExternalRoot() {
        val result = resolveExternalPath("/sdcard/Download", ::externalExists, ::externalIsDir)
        assertTrue(result.valid)
        assertEquals("/sdcard/Download", result.externalRoot)
        assertEquals("", result.dirRel)
        assertNull(result.filter)
    }

    @Test
    fun externalFileOpensItsParentDirectory() {
        val result = resolveExternalPath("/sdcard/Download/note.txt", ::externalExists, ::externalIsDir)
        assertTrue(result.valid)
        assertEquals("/sdcard/Download", result.externalRoot)
        assertNull(result.filter)
    }

    @Test
    fun missingExternalTailBecomesFilterUnderExistingParent() {
        val result = resolveExternalPath("/sdcard/Download/missing.txt", ::externalExists, ::externalIsDir)
        assertTrue(result.valid)
        assertEquals("/sdcard/Download", result.externalRoot)
        assertEquals("missing.txt", result.filter)
    }

    @Test
    fun externalPathWithMissingParentIsRejected() {
        assertFalse(resolveExternalPath("/nope/x/y.txt", ::externalExists, ::externalIsDir).valid)
    }

    @Test
    fun externalNavRestoresWorkspaceOnBack() {
        val nav = nav()
        nav.enter("docs")
        nav.jumpExternal("/sdcard/Download", null)
        assertEquals("/sdcard/Download", nav.externalRoot)
        assertEquals("", nav.currentDir)
        nav.enter("sub")
        assertEquals("sub", nav.currentDir)
        assertTrue(nav.back())
        assertEquals("", nav.currentDir)
        assertEquals("/sdcard/Download", nav.externalRoot)
        assertTrue(nav.back())
        assertEquals("docs", nav.currentDir)
        assertNull(nav.externalRoot)
    }

    @Test
    fun jumpBackToWorkspaceRootClearsExternalRoot() {
        val nav = nav()
        nav.jumpExternal("/sdcard", null)
        nav.jumpWorkspace("docs", null)
        assertNull(nav.externalRoot)
        assertEquals("docs", nav.currentDir)
        assertTrue(nav.back())
        assertEquals("/sdcard", nav.externalRoot)
        assertEquals("", nav.currentDir)
    }
}
