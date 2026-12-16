package com.zmf.agent.feature.chat

import com.zmf.agent.core.model.ChatMessage
import com.zmf.agent.core.model.ORIGIN_JOB
import com.zmf.agent.core.model.ORIGIN_SUBAGENT
import com.zmf.agent.core.model.ORIGIN_TOOL_IMAGE
import com.zmf.agent.core.model.TOOL_IMAGE_NOTICE_PREFIX
import com.zmf.agent.core.model.isToolImageCarrier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 列表分段口径：每条真实提问都要独立成一个用户气泡，只有系统转交通知才并入相邻助手回合。
 *
 * 回归背景：通知判定由 Boolean 改成文案后，助手下标收集的终止条件被写反，
 * 普通用户消息被吞进上一轮，界面上除首条提问外全部气泡消失。
 */
class ChatItemsTest {

    private fun user(text: String) = ChatMessage(role = "user", content = text)

    private fun notice(text: String, origin: String) =
        ChatMessage(role = "user", content = text, programmatic = true, origin = origin)

    private fun assistant(text: String) = ChatMessage(role = "assistant", content = text)

    @Test
    fun everyUserMessageGetsItsOwnBubble() {
        val items = buildChatItems(
            listOf(
                user("第一问"),
                assistant("第一答"),
                user("第二问"),
                assistant("第二答")
            )
        )

        assertEquals(4, items.size)
        assertEquals(listOf("第一问", "第二问"), items.filterIsInstance<ChatItem.UserItem>().map { it.message.content })
        assertEquals(listOf(listOf(1), listOf(3)), items.filterIsInstance<ChatItem.AssistantItem>().map { it.indices })
    }

    @Test
    fun jobNoticeStaysInOneRoundWithoutBubble() {
        val items = buildChatItems(
            listOf(
                user("提问"),
                assistant("调用工具"),
                notice("后台任务已结算", ORIGIN_JOB),
                assistant("最终答复")
            )
        )

        assertEquals(2, items.size)
        assertEquals("提问", items.filterIsInstance<ChatItem.UserItem>().single().message.content)
        val round = items.filterIsInstance<ChatItem.AssistantItem>().single()
        assertEquals(listOf(1, 3), round.indices)
        assertEquals("后台任务状态更新", round.trigger)
    }

    @Test
    fun subAgentNoticeIsLabelledAndStillDoesNotHideNextQuestion() {
        val items = buildChatItems(
            listOf(
                user("提问"),
                notice("子智能体结论", ORIGIN_SUBAGENT),
                assistant("答复"),
                user("追问"),
                assistant("再答")
            )
        )

        val users = items.filterIsInstance<ChatItem.UserItem>()
        assertEquals(listOf("提问", "追问"), users.map { it.message.content })
        val rounds = items.filterIsInstance<ChatItem.AssistantItem>()
        assertEquals(2, rounds.size)
        assertEquals("子智能体结论回传", rounds.first().trigger)
        assertTrue(rounds.last().trigger == null)
    }

    /**
     * 工具图片回填（`read_image` 一类）不是用户发言。
     *
     * 回归背景：这条消息在会话里作为图片载体存在（OpenAI 兼容端点的 tool 消息只能放文本），
     * 界面却按 role=user 画成了用户气泡——用户看到「工具结果变成了一条用户消息」。
     * 图片属于该工具的输出（工具卡内的附件行），这条消息必须零呈现，且不得把一回合拆分为两段。
     */
    @Test
    fun toolImageCarrierDrawsNothingAndKeepsOneRound() {
        val carrier = ChatMessage(
            role = "user",
            content = TOOL_IMAGE_NOTICE_PREFIX + "read_image 返回的图片",
            programmatic = true,
            origin = ORIGIN_TOOL_IMAGE,
            images = listOf("sheet_check.jpg")
        )
        val items = buildChatItems(
            listOf(
                user("把照片做成 PDF"),
                assistant("调用工具"),
                ChatMessage(role = "tool", content = "<path>sheet_check.jpg</path>", toolCallId = "c1", toolName = "read_image", toolOk = true),
                carrier,
                assistant("最终答复")
            )
        )

        assertEquals(2, items.size)
        assertEquals("把照片做成 PDF", items.filterIsInstance<ChatItem.UserItem>().single().message.content)
        val round = items.filterIsInstance<ChatItem.AssistantItem>().single()
        assertEquals(listOf(1, 4), round.indices)
        assertTrue(round.trigger == null)
    }

    /** 旧数据没有 origin：按固定抬头识别，历史里已经落盘的那几条同样不画成用户气泡。 */
    @Test
    fun legacyToolImageCarrierIsRecognizedByPrefix() {
        val legacy = ChatMessage(
            role = "user",
            content = TOOL_IMAGE_NOTICE_PREFIX + "read_image 返回的图片",
            programmatic = true,
            images = listOf("a.jpg")
        )
        val items = buildChatItems(
            listOf(user("提问"), assistant("调用工具"), legacy, assistant("答复"))
        )

        assertEquals(2, items.size)
        assertEquals("提问", items.filterIsInstance<ChatItem.UserItem>().single().message.content)
        assertEquals(listOf(1, 3), items.filterIsInstance<ChatItem.AssistantItem>().single().indices)
    }

    /** 回填消息不计一轮：它后面那条真实提问仍然是最新一轮（轮次差 0）。 */
    @Test
    fun toolImageCarrierDoesNotConsumeARound() {
        val carrier = ChatMessage(
            role = "user",
            content = TOOL_IMAGE_NOTICE_PREFIX + "read_image 返回的图片",
            programmatic = true,
            origin = ORIGIN_TOOL_IMAGE,
            images = listOf("a.jpg")
        )
        val items = buildChatItems(
            listOf(
                user("第一问"),
                assistant("调用工具"),
                carrier,
                assistant("第一答"),
                user("第二问"),
                assistant("第二答")
            )
        )

        val users = items.filterIsInstance<ChatItem.UserItem>()
        assertEquals(listOf("第一问", "第二问"), users.map { it.message.content })
        assertEquals(listOf(1, 0), users.map { it.roundsFromEnd })
    }

    /** 判据本身：新数据认 origin，旧数据认抬头，非 user 与非代发一律不算。 */
    @Test
    fun toolImageCarrierPredicateCoversNewAndLegacyData() {
        val byOrigin = ChatMessage(
            role = "user", content = "任意正文", programmatic = true, origin = ORIGIN_TOOL_IMAGE
        )
        val byPrefix = ChatMessage(
            role = "user", content = TOOL_IMAGE_NOTICE_PREFIX + "read_image 返回的图片", programmatic = true
        )
        val ordinary = ChatMessage(role = "user", content = "[图片] 工具 这是用户自己打的字")
        val assistant = ChatMessage(role = "assistant", content = "答复")

        assertTrue(isToolImageCarrier(byOrigin))
        assertTrue(isToolImageCarrier(byPrefix))
        // 非代发消息即使正文撞上抬头也不算：真实用户输入永远要画成气泡
        assertTrue(!isToolImageCarrier(ordinary))
        assertTrue(!isToolImageCarrier(assistant))
    }

    /** 会话切换的加载态与真空白会话态必须区分：加载中显示 DSH 同款「载入历史…」。 */
    @Test
    fun emptyHintDistinguishesLoadingFromBlankSession() {
        assertEquals("载入历史…", chatEmptyHint(loading = true, startupReady = true))
        assertEquals("载入历史…", chatEmptyHint(loading = true, startupReady = false))
        assertEquals("输入消息开始对话", chatEmptyHint(loading = false, startupReady = true))
        assertEquals(null, chatEmptyHint(loading = false, startupReady = false))
    }
}
