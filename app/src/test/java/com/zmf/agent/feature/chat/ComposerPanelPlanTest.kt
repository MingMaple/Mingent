package com.zmf.agent.feature.chat

import com.zmf.agent.feature.chat.PanelEntry.Command
import com.zmf.agent.feature.chat.PanelEntry.Skill
import com.zmf.agent.feature.chat.PanelEntry.Title
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 加号面板的行计划与恒定高度判据（源码级验证，装机取证另行执行）：
 *
 * 1. 默认态（无过滤、无 SKILL）恰为 2 段标题 + 6 个子项，且「控制台」紧跟「计划」；
 * 2. SKILL 指令进入「指令」段尾部，顺序＝注册序；「上下文」段在其下方，上滑可见；
 * 3. 面板正文高度只由常量决定，两种不同内容条数下相等（差值 0）。
 */
class ComposerPanelPlanTest {

    private fun plan(skills: List<String> = emptyList(), filter: String = "") =
        buildPanelEntries(skills = skills, slashMode = false, filter = filter)

    private fun titles(entries: List<PanelEntry>) =
        entries.filterIsInstance<Title>().map { it.text }

    private fun commands(entries: List<PanelEntry>) =
        entries.filterIsInstance<Command>().map { it.entry.title }

    @Test
    fun defaultViewportIsTwoTitlesPlusSixRows() {
        val entries = plan()
        // 视口内前 8 个条目：添加标题 + 4 行，指令标题 + 2 行
        val visible = entries.take(8)
        assertEquals(
            listOf(
                Title(PANEL_SECTION_ADD).text,
                "文件", "目标", "计划", "控制台",
                Title(PANEL_SECTION_DIRECTIVE).text,
                "压缩", "下载日志"
            ),
            visible.map {
                when (it) {
                    is Title -> it.text
                    is Command -> it.entry.title
                    else -> "unexpected"
                }
            }
        )
        assertEquals(listOf(PANEL_SECTION_ADD, PANEL_SECTION_DIRECTIVE), titles(visible))
    }

    @Test
    fun addSectionNoLongerReadsAttachment() {
        assertTrue(titles(plan()).contains(PANEL_SECTION_ADD))
        // 旧字样「附件」不得再出现在任何段标题里
        assertTrue(titles(plan()).none { it == "附件" })
    }

    @Test
    fun consoleRowFollowsPlanRow() {
        val rows = commands(plan())
        val planIndex = rows.indexOf("计划")
        assertEquals("控制台", rows[planIndex + 1])
    }

    @Test
    fun contextSectionSitsBelowDefaultViewport() {
        val entries = plan()
        // 默认视口为前 8 个条目；「上下文」标题与行必须落在其后，上滑才出现
        val contextTitleIndex = entries.indexOfFirst { it is Title && it.text == PANEL_SECTION_CONTEXT }
        assertTrue(contextTitleIndex >= 8)
        assertEquals(Title(PANEL_SECTION_CONTEXT), entries[contextTitleIndex])
        assertEquals("上下文", commands(entries.drop(contextTitleIndex)).single())
    }

    @Test
    fun skillDirectivesKeepRegistrationOrderInsideDirectiveSection() {
        val skills = listOf("zeta-flow", "alpha-note", "midway")
        val entries = plan(skills)
        // SKILL 指令接在「压缩」「下载日志」之后、按注册序，再往后才是「上下文」段
        val afterDirectives = entries.dropWhile { !(it is Command && it.entry.title == "下载日志") }
            .drop(1)
            .take(3)
        assertEquals(
            skills,
            afterDirectives.map { (it as Skill).name }
        )
        assertTrue(entries[11] is Title && (entries[11] as Title).text == PANEL_SECTION_CONTEXT)
    }

    @Test
    fun skilllessPanelHasNoSkillRows() {
        assertTrue(plan().none { it is Skill })
    }

    @Test
    fun bodyHeightConstantFitsTwoTitlesAndSixRows() {
        assertEquals(
            PANEL_TITLE_H.value * 2 + PANEL_ROW_H.value * 6,
            PANEL_BODY_H.value,
            0f
        )
    }

    @Test
    fun bodyHeightIdenticalForTwoDifferentContentCounts() {
        // 判据 1：0 个 SKILL 指令 vs 5 个，面板正文实测高度必须相等（差值 0）
        val withNone = composerPanelBodyHeight(contentRowCount = 7)
        val withFiveSkills = composerPanelBodyHeight(contentRowCount = 12)
        assertEquals(withNone.value, withFiveSkills.value, 0f)
        assertEquals(PANEL_BODY_H.value, withNone.value, 0f)
    }

    @Test
    fun slashFilterStillPrunesSections() {
        val entries = plan(filter = "compact")
        assertEquals(listOf(PANEL_SECTION_DIRECTIVE), titles(entries))
        assertEquals(listOf("压缩"), commands(entries))
    }
}
