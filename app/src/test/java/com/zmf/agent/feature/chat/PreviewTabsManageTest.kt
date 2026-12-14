package com.zmf.agent.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 管理标签页与文件标签页的连带规则（委派件 §8.2，判据 4 的源码级验证）：
 * - 管理页用保留键，重复打开只聚焦不重复，不落盘；
 * - 无管理页时关掉最后一个文件标签页，自动打开管理页，不退回主页；
 * - 关掉管理页且再无文件标签页，标签清单变空（页面层据此回主页，图标消失）；
 * - 顶栏图标的判据 count 等于标签总数（文件与管理页合计）。
 */
class PreviewTabsManageTest {

    @Before
    fun resetTabs() {
        PreviewTabs.tabs.clear()
    }

    @Test
    fun openManageIsIdempotentAndFocuses() {
        PreviewTabs.openManage()
        PreviewTabs.openManage()
        assertEquals(1, PreviewTabs.tabs.size)
        assertTrue(PreviewTabs.manageOpen)
        assertTrue(PreviewTabs.active?.manage == true)
    }

    @Test
    fun closingLastFileTabWithoutManageOpensManage() {
        PreviewTabs.open("/w/report.md")
        assertEquals(1, PreviewTabs.count)
        PreviewTabs.close("/w/report.md")
        // 特例：不退回主页，而是直接打开管理标签页
        assertEquals(1, PreviewTabs.tabs.size)
        assertTrue(PreviewTabs.tabs.single().manage)
        assertTrue(PreviewTabs.manageOpen)
    }

    @Test
    fun closingFileTabWithManagePresentKeepsManage() {
        PreviewTabs.open("/w/a.md")
        PreviewTabs.open("/w/b.md")
        PreviewTabs.openManage()
        PreviewTabs.close("/w/b.md")
        assertEquals(2, PreviewTabs.tabs.size)
        assertTrue(PreviewTabs.manageOpen)
        PreviewTabs.close("/w/a.md")
        assertEquals(1, PreviewTabs.tabs.size)
        assertTrue(PreviewTabs.tabs.single().manage)
    }

    @Test
    fun closingManageWithNoFileTabsEmptiesList() {
        PreviewTabs.openManage()
        PreviewTabs.close(MANAGE_KEY)
        assertEquals(0, PreviewTabs.tabs.size)
        assertFalse(PreviewTabs.manageOpen)
        assertEquals(0, PreviewTabs.count)
    }

    @Test
    fun fileTabNeverCollidesWithReservedManageKey() {
        PreviewTabs.openManage()
        PreviewTabs.open("/w/notes.md")
        assertEquals(2, PreviewTabs.tabs.size)
        // 同一路径重复打开不产生第二条；管理键与任何文件路径都不会相等
        PreviewTabs.open("/w/notes.md")
        assertEquals(2, PreviewTabs.tabs.size)
        assertTrue(PreviewTabs.active?.path == "/w/notes.md")
    }

    @Test
    fun refreshDropsVersionSoBodyReReadsFile() {
        PreviewTabs.open("/w/a.md")
        // 页面组合后即对账版本（PreviewPage 的 observe），此后重读必然改变版本记录
        PreviewTabs.observe("/w/a.md", 100L)
        assertEquals(100L, PreviewTabs.versionOf("/w/a.md"))
        PreviewTabs.refresh("/w/a.md")
        assertTrue(PreviewTabs.versionOf("/w/a.md") != 100L)
        // 管理页没有文件正文，重读是空操作，不抛错
        PreviewTabs.refresh(MANAGE_KEY)
    }
}
