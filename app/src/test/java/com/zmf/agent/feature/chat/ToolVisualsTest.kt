package com.zmf.agent.feature.chat

import com.zmf.agent.capability.tools.ToolCategory
import com.zmf.agent.capability.tools.toolCategoryOf
import com.zmf.agent.uikit.icons.DshIcons
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 工具视觉分配：不同类别拿不同图标，提问条目用问号图标与固定标题做标志化。
 */
class ToolVisualsTest {

    @Test
    fun `question tool uses its own icon and title`() {
        assertSame(DshIcons.Question, toolIconOf("ask_user_question"))
        assertEquals("提问", toolCardHeadline("ask_user_question", "{}"))
        assertEquals(ToolCategory.QUESTION, toolCategoryOf("ask_user_question"))
        assertEquals(ToolCategory.INTERACTION, toolCategoryOf("notify_user"))
    }

    @Test
    fun `tool families use different icons and unknown tools fall back to sparkle`() {
        assertSame(DshIcons.Terminal, toolIconOf("terminal"))
        assertSame(DshIcons.File, toolIconOf("read_file"))
        assertSame(DshIcons.Edit, toolIconOf("write_file"))
        assertSame(DshIcons.Edit, toolIconOf("edit_file"))
        assertSame(DshIcons.Search, toolIconOf("grep"))
        assertSame(DshIcons.Browser, toolIconOf("browser_open"))
        assertSame(DshIcons.Sparkle, toolIconOf("some_unknown_tool"))
        assertNotSame(toolIconOf("terminal"), toolIconOf("read_file"))
        assertNotSame(toolIconOf("read_file"), toolIconOf("write_file"))
    }

    @Test
    fun `ordinary tools keep their derived headline`() {
        assertTrue(toolCardHeadline("read_file", "{\"path\":\"a.txt\"}").startsWith("读取"))
    }
}
