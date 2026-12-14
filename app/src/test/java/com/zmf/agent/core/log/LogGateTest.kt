package com.zmf.agent.core.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 日志门控单测（纯 JVM，LogGate 不依赖 Android）。
 *
 * 覆盖：级别闸先于字符串求值、同模板 60s 限速与聚合计数、WARN/ERROR 0 采样、
 * 模板键上限整表清空、单会话预算降级（DEBUG 全关 / INFO 1/10 抽）与模板归一化。
 */
class LogGateTest {

    private fun gate(now: Long = 0L): LogGate = LogGate({ now })

    // ---- 级别闸 ----

    @Test
    fun minLevelGatesDebugButKeepsWarnAndError() {
        val g = gate()
        g.minLevel = Lvl.INFO
        assertFalse("DEBUG 低于 INFO 应被挡下", g.passesLevel(Lvl.DEBUG, ""))
        assertTrue(g.passesLevel(Lvl.INFO, ""))
        assertTrue("WARN 永远放行（S11 错误 0 采样）", g.passesLevel(Lvl.WARN, ""))
        assertTrue(g.passesLevel(Lvl.ERROR, ""))
        g.minLevel = Lvl.DEBUG
        assertTrue(g.passesLevel(Lvl.DEBUG, ""))
    }

    @Test
    fun levelGateRunsBeforeMessageBuild() {
        // 门控语义的直接验证：passesLevel=false 时调用方不拼接（等价于 lambda 不求值）。
        // 用一次副作用计数模拟「拼接成本」。
        val g = gate()
        g.minLevel = Lvl.INFO
        var built = 0
        fun build(): String {
            built++
            return "expensive=$built"
        }
        if (g.passesLevel(Lvl.DEBUG, "")) build()
        assertEquals("被门控时消息不得构建", 0, built)
        if (g.passesLevel(Lvl.INFO, "")) build()
        assertEquals("放行时消息构建一次", 1, built)
    }

    // ---- 同模板限速 ----

    @Test
    fun sameTemplateWithinWindowIsSuppressedAndCounted() {
        var now = 1_000L
        val g = LogGate({ now })
        g.minLevel = Lvl.DEBUG
        assertEquals(0, g.template(Lvl.INFO, "session", "忽略疑似过期快照（会话 12：内存 3 条）", ""))
        assertEquals(-1, g.template(Lvl.INFO, "session", "忽略疑似过期快照（会话 34：内存 5 条）", ""))
        assertEquals(-1, g.template(Lvl.INFO, "session", "忽略疑似过期快照（会话 56：内存 7 条）", ""))
        // 窗口到期后同模板首条带出聚合计数
        now = 61_500L
        assertEquals(2, g.template(Lvl.INFO, "session", "忽略疑似过期快照（会话 78：内存 9 条）", ""))
    }

    @Test
    fun differentTemplatesDoNotShareWindow() {
        val g = gate()
        assertEquals(0, g.template(Lvl.INFO, "tool", "web_search ok=true", ""))
        assertEquals(0, g.template(Lvl.INFO, "tool", "read_file ok=true", ""))
    }

    @Test
    fun sameTemplateDifferentTagsDoNotShareWindow() {
        val g = gate()
        assertEquals(0, g.template(Lvl.INFO, "tool", "done 1", ""))
        assertEquals(0, g.template(Lvl.INFO, "mem", "done 1", ""))
    }

    @Test
    fun warnAndErrorBypassTemplateGate() {
        val g = gate()
        assertEquals(0, g.template(Lvl.WARN, "retry", "超时重试", ""))
        assertEquals(0, g.template(Lvl.WARN, "retry", "超时重试", ""))
        assertEquals(0, g.template(Lvl.ERROR, "api", "E_SERVICE_UNAVAILABLE", ""))
    }

    @Test
    fun templateMapIsCappedAt256Keys() {
        val g = gate()
        // 注意：normalize 会把数字折叠成 #，不能用「模板 $i」区分键，
        // 改用纯字母（字母重复次数区分）保证 266 个模板归一化后互不相同。
        fun keyTemplate(i: Int): String =
            List(i / 26 + 1) { 'a' + (i % 26) }.joinToString("")
        for (i in 0 until LogGate.MAX_KEYS + 10) {
            assertEquals(0, g.template(Lvl.INFO, "t", "模板 ${keyTemplate(i)}", ""))
        }
        // 整表清空后旧键视为新窗口：重写第一条不携带聚合计数
        assertEquals(0, g.template(Lvl.INFO, "t", "模板 ${keyTemplate(0)}", ""))
    }

    // ---- 模板归一化 ----

    @Test
    fun normalizeCollapsesDigitsHexQuotesAndSid() {
        val a = LogGate.normalize("[sid=1796770620231] 会话 42：内存 3 条")
        val b = LogGate.normalize("[sid=123] 会话 99：内存 8 条")
        assertEquals(a, b)
        assertEquals("配置 \"abc\" 与 \"xyz\" 同模板", LogGate.normalize("配置 \"abc\""), LogGate.normalize("配置 \"xyz\""))
        assertEquals("0xDEAD 与 0xBEEF 同模板", LogGate.normalize("指纹 0xDEAD"), LogGate.normalize("指纹 0xBEEF"))
    }

    // ---- 单会话预算 ----

    @Test
    fun sidBudgetTurnsDebugOffAndSamplesInfo() {
        val g = gate()
        g.minLevel = Lvl.DEBUG
        g.onWritten("s1", LogGate.SID_BUDGET_BYTES.toInt())
        assertFalse("超预算后 DEBUG 全关", g.passesLevel(Lvl.DEBUG, "s1"))
        assertTrue("WARN 不受预算限制", g.passesLevel(Lvl.WARN, "s1"))
        var sampled = 0
        for (i in 0 until 100) {
            if (g.passesLevel(Lvl.INFO, "s1")) sampled++
        }
        assertEquals("INFO 按 1/10 抽样", 10, sampled)
        // 其他会话不受影响
        assertTrue(g.passesLevel(Lvl.INFO, "s2"))
    }

    @Test
    fun sidBudgetAccumulatesAcrossWrites() {
        val g = gate()
        g.minLevel = Lvl.DEBUG
        g.onWritten("s1", (LogGate.SID_BUDGET_BYTES / 2).toInt())
        assertTrue("未达预算仍放行", g.passesLevel(Lvl.DEBUG, "s1"))
        g.onWritten("s1", (LogGate.SID_BUDGET_BYTES / 2 + 1).toInt())
        assertFalse("累加越过预算后 DEBUG 关闭", g.passesLevel(Lvl.DEBUG, "s1"))
    }

    // ---- 门控组合行为（FileLog.writeGated 的口径）----

    @Test
    fun carriedSummaryOnlyCountsCurrentWindow() {
        var now = 0L
        val g = LogGate({ now })
        g.template(Lvl.INFO, "t", "心跳 1", "")
        now = 1L
        g.template(Lvl.INFO, "t", "心跳 2", "")
        now = 2L
        g.template(Lvl.INFO, "t", "心跳 3", "")
        now = LogGate.WINDOW_MS + 1
        assertEquals("第二窗口首条只带出上一窗口的省略数", 2, g.template(Lvl.INFO, "t", "心跳 4", ""))
        now = LogGate.WINDOW_MS + 2
        assertEquals("本窗口内的重复仍然省略", -1, g.template(Lvl.INFO, "t", "心跳 5", ""))
    }
}
