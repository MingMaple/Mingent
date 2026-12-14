package com.zmf.agent.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 发送前缺件校验的**范围**：只有用户真实附件才拦，系统代发消息里的图失效时静默摘掉。
 *
 * 回归背景（2026-12-13，`sid=1797089701458`）：`read_image` 的图片载体是一条 `role=user` 消息，
 * 图片随后被 `delete_file` 删掉；旧口径按「所有 user 消息的 images」做存在性校验，
 * 于是该会话此后每次发送（含从别的 App 分享进来的新图）都被「图片不可用」弹窗挡住。
 * 判据落在 core：会话页、发送路径必须用同一口径。
 */
class MessageImagePrecheckTest {

    private fun carrier(vararg paths: String, offload: List<String> = emptyList()) =
        ChatMessage(
            role = "user",
            content = TOOL_IMAGE_NOTICE_PREFIX + "read_image 返回的图片",
            programmatic = true,
            origin = ORIGIN_TOOL_IMAGE,
            images = paths.toList(),
            imageOffload = offload
        )

    private fun user(vararg paths: String) =
        ChatMessage(role = "user", content = "看这几张", images = paths.toList())

    @Test
    fun toolImageCarrierNeverBlocksSending() {
        val message = carrier("uploads/sheet_check.jpg")

        // 不是用户附件：不进「这一张不发、其余继续」的拦截
        assertFalse(message.imageNeedsPrecheck())
        assertTrue(message.isSystemNotice())

        // 它的失效引用要被认出来（由发送路径静默摘除，不弹窗）
        val stale = message.staleNoticeImages { it == "uploads/其它.jpg" }
        assertEquals(listOf("uploads/sheet_check.jpg"), stale)
    }

    @Test
    fun legacyCarrierWithoutOriginStillRecognized() {
        // 旧数据没有 origin，只有固定抬头：同样不算用户附件
        val legacy = ChatMessage(
            role = "user",
            content = TOOL_IMAGE_NOTICE_PREFIX + "read_image 返回的图片",
            programmatic = true,
            images = listOf("uploads/old.jpg")
        )

        assertFalse(legacy.imageNeedsPrecheck())
        assertEquals(listOf("uploads/old.jpg"), legacy.staleNoticeImages { false })
    }

    @Test
    fun realUserAttachmentStillPrechecked() {
        val message = user("uploads/photo.jpg")

        assertTrue(message.imageNeedsPrecheck())
        // 用户真实附件的缺失必须走弹窗，不能在这里被静默摘掉
        assertEquals(emptyList<String>(), message.staleNoticeImages { false })
    }

    @Test
    fun offloadedNoticeImageIsNotRepeated() {
        val message = carrier("uploads/a.jpg", offload = listOf("uploads/a.jpg"))

        // 已卸载＝永不读盘发送，摘要校验与摘除都不再碰它
        assertEquals(emptyList<String>(), message.staleNoticeImages { false })
    }

    @Test
    fun nonUserMessagesNeverPrechecked() {
        assertFalse(ChatMessage(role = "assistant", content = "", images = listOf("uploads/a.jpg")).imageNeedsPrecheck())
        assertFalse(ChatMessage(role = "tool", content = "ok", images = listOf("uploads/a.jpg")).imageNeedsPrecheck())
        // 系统通知里的图同样不拦（后台结算、子智能体结论、恢复标记与载体同型）
        assertFalse(
            ChatMessage(
                role = "user",
                content = "后台任务结算",
                programmatic = true,
                origin = ORIGIN_JOB,
                images = listOf("uploads/b.jpg")
            ).imageNeedsPrecheck()
        )
    }

    @Test
    fun existedFilesAreNotReported() {
        val message = carrier("uploads/keep.jpg", "uploads/gone.jpg")
        val stale = message.staleNoticeImages { it == "uploads/keep.jpg" }

        assertEquals(listOf("uploads/gone.jpg"), stale)
    }
}
