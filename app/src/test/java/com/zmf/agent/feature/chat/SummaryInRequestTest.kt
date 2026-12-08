package com.zmf.agent.feature.chat

import com.zmf.agent.core.store.ChatSession
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「摘要该不该进请求」的放行口径。
 *
 * 只有一条规则：摘要有内容、`summaryUpTo` 非零就进。清空不再是特例——
 * 它把 `summaryUpTo` 写成清空那一刻的总条数，「覆盖全部」天然满足 `> 0`。
 * 旧的 `handoverAt` 后门随语义修正一并删除，这里用回归把「别再长回来」钉住。
 */
class SummaryInRequestTest {

    @Test
    fun `clear covering every message is sent`() {
        // 清空后：正文 3 条全被覆盖，summaryUpTo = 3（不是 0）
        val session = ChatSession(
            id = "1",
            contextSummary = "交接件正文",
            summaryUpTo = 3,
            lastClearAt = 1_800_000_000_000L
        )
        assertTrue(summaryInRequest(session, 3))
    }

    @Test
    fun `ordinary summary needs a positive boundary`() {
        val session = ChatSession(id = "1", contextSummary = "摘要", summaryUpTo = 4)
        assertTrue(summaryInRequest(session, 4))
        // 分界失效（回滚/删消息后归一化成 0）时退回全量，不把过期摘要当检查点
        assertFalse(summaryInRequest(session, 0))
    }

    @Test
    fun `clear timestamp alone never authorises the summary`() {
        // 只有「清空过」这个事实（lastClearAt）不能作为放行条件：分界为 0 就是没有摘要可用
        val session = ChatSession(
            id = "1",
            contextSummary = "摘要",
            summaryUpTo = 0,
            lastClearAt = 1_800_000_000_000L
        )
        assertFalse(summaryInRequest(session, 0))
    }

    @Test
    fun `empty summary is never sent`() {
        val session = ChatSession(id = "1", contextSummary = "", summaryUpTo = 3, lastClearAt = 1L)
        assertFalse(summaryInRequest(session, 3))
    }
}
