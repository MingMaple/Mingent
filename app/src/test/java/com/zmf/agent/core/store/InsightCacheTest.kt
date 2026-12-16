package com.zmf.agent.core.store

import com.zmf.agent.core.model.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * 洞察派生缓存的差异测试：缓存结果必须与旧全量算法逐项相等，
 * 且新建、追加、回滚、清空、分叉、模型与价目变化都能正确失效。
 */
class InsightCacheTest {

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int = 0): Long {
        val cal = Calendar.getInstance()
        cal.clear()
        cal.set(year, month - 1, day, hour, minute, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    private fun dayStart(millis: Long): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = millis
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    private fun shiftDays(millis: Long, days: Int): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = millis
        cal.add(Calendar.DAY_OF_YEAR, days)
        return cal.timeInMillis
    }

    private fun user(content: String, createdAt: Long) =
        ChatMessage(role = "user", content = content, createdAt = createdAt)

    private fun tool(content: String, createdAt: Long) =
        ChatMessage(role = "tool", content = content, createdAt = createdAt)

    private fun assistant(
        content: String,
        createdAt: Long,
        prompt: Int = 100,
        completion: Int = 20,
        model: String = "deepseek/deepseek-flash",
        cached: Int = 30,
        reported: Boolean = true,
        uncached: Int = 70,
        write: Int? = 4
    ) = ChatMessage(
        role = "assistant",
        content = content,
        createdAt = createdAt,
        promptTokens = prompt,
        completionTokens = completion,
        cachedTokens = cached,
        usageCacheReported = reported,
        uncachedInputTokens = uncached,
        cacheWriteTokens = write,
        usageModel = model
    )

    private data class LegacyRow(
        val rounds: Int,
        val tokens: Long,
        val hit: Int,
        val miss: Int,
        val write: Int,
        val ownCost: Double?,
        val priced: Int,
        val all: Int
    )

    /** 旧全量算法（改动前 globalRow 的自有部分）的独立实现。 */
    private fun legacyOwn(session: ChatSession, body: List<ChatMessage>, fromMs: Long, toMs: Long): LegacyRow {
        val own = body.drop(session.inheritedUsage.messages)
        var tokens = 0L
        var rounds = 0
        var hit = 0
        var miss = 0
        var write = 0
        for (message in own) {
            if (message.createdAt < fromMs || message.createdAt > toMs) continue
            when (message.role) {
                "user" -> if (message.countsAsRound) rounds++
                "assistant" -> {
                    tokens += message.promptTokens.toLong() + message.completionTokens
                    if (message.usageCacheReported) {
                        hit += message.cachedTokens
                        miss += message.uncachedInputTokens
                    }
                    write += message.cacheWriteTokens ?: 0
                }
            }
        }
        val cost = UsageCost.session(session.copy(messages = body), fromMs, toMs)
        return LegacyRow(
            rounds = rounds,
            tokens = tokens,
            hit = hit,
            miss = miss,
            write = write,
            ownCost = cost.takeIf { it.hasValue }?.cny,
            priced = cost.pricedTurns,
            all = cost.allTurns
        )
    }

    private fun assertTotalsEqual(legacy: LegacyRow, totals: InsightRowTotals) {
        assertEquals(legacy.rounds, totals.rounds)
        assertEquals(legacy.tokens, totals.tokens)
        assertEquals(legacy.hit, totals.cacheHit)
        assertEquals(legacy.miss, totals.cacheMiss)
        assertEquals(legacy.write, totals.cacheWrite)
        assertEquals(legacy.priced, totals.pricedTurns)
        assertEquals(legacy.all, totals.allTurns)
        val ownCost = totals.costCny.takeIf { totals.pricedTurns > 0 }
        assertEquals(legacy.ownCost, ownCost)
    }

    private fun cachedRow(
        cache: InsightCache,
        session: ChatSession,
        body: List<ChatMessage>,
        priceStamp: Long,
        fromMs: Long,
        toMs: Long,
        counter: IntArray
    ): InsightRowTotals {
        val key = InsightRowKey(insightRecordTag(session), insightBodyKey(body, session), priceStamp)
        val derived = cache.rowDerived(key) {
            counter[0]++
            computeRowDerived(session, body)
        }
        return rowRangeOf(derived, fromMs, toMs) ?: rowRangeDirect(session, body, fromMs, toMs)
    }

    private fun cachedSessionDerived(
        cache: InsightCache,
        session: ChatSession,
        body: List<ChatMessage>,
        requestFrom: Int,
        counter: IntArray
    ): InsightSessionDerived {
        val start = session.inheritedUsage.messages.coerceIn(0, body.size)
        val key = InsightSessionKey(insightRecordTag(session), insightBodyKey(body, session), start, requestFrom)
        return cache.sessionDerived(key) {
            counter[0]++
            computeSessionDerived(body, start, requestFrom)
        }
    }

    @Test
    fun rowDerivedMatchesLegacyAcrossRangesAndMutations() {
        val now = at(2026, 12, 16, 12)
        val old = at(2026, 11, 6, 9)
        val monthDay = at(2026, 12, 6, 10)
        val weekDay = at(2026, 12, 10, 11)
        val yesterday = at(2026, 12, 15, 8)
        val today = at(2026, 12, 16, 9)
        val body = ArrayList<ChatMessage>()
        body += user("四十天前的问题", old)
        body += assistant("较老的回复", old + 60_000, prompt = 50, completion = 10, cached = 10, uncached = 40, write = 1)
        body += user("十天前的问题", monthDay)
        body += tool("十天的工具结果", monthDay + 1000)
        body += assistant(
            "十天前的回复", monthDay + 2000, prompt = 200, completion = 50,
            model = "deepseek/deepseek-v4-pro", cached = 100, uncached = 100, write = 0
        )
        body += user("一周内的问题", weekDay)
        body += assistant("一周内的回复", weekDay + 60_000, prompt = 120, completion = 30)
        body += user("昨天的问题", yesterday)
        body += assistant(
            "昨天的回复", yesterday + 60_000, prompt = 80, completion = 15,
            model = "unknown-provider/model", cached = 0, uncached = 80, reported = false, write = null
        )
        body += user("今天的问题", today)
        body += assistant("今天的回复", today + 60_000, prompt = 300, completion = 60, cached = 200, uncached = 100, write = 7)

        fun sessionOf(
            messages: List<ChatMessage>,
            inherited: InheritedUsage = InheritedUsage(),
            archived: Boolean = false
        ): ChatSession {
            // 会话累计比消息合计略大：覆盖「消息之外那部分用量」只在全部范围补入的口径
            val sumPrompt = messages.sumOf { if (it.role == "assistant") it.promptTokens else 0 }
            val sumCompletion = messages.sumOf { if (it.role == "assistant") it.completionTokens else 0 }
            val sumCached = messages.sumOf { if (it.role == "assistant") it.cachedTokens else 0 }
            return ChatSession(
                id = "s1",
                messages = messages,
                updatedAt = now,
                promptTokens = sumPrompt + 25,
                completionTokens = sumCompletion + 5,
                requests = messages.size + 3,
                cacheHitTokens = sumCached + 7,
                archived = archived,
                inheritedUsage = inherited
            )
        }

        val cache = InsightCache { 7L }
        val counter = IntArray(1)
        val ranges = listOf(
            0L to now,
            dayStart(now) to now,
            shiftDays(dayStart(now), -6) to now,
            shiftDays(dayStart(now), -29) to now
        )
        var session = sessionOf(body.toList())
        for ((fromMs, toMs) in ranges) {
            val legacy = legacyOwn(session, body, fromMs, toMs)
            val totals = cachedRow(cache, session, body, 7L, fromMs, toMs, counter)
            assertTotalsEqual(legacy, totals)
        }
        // 同一份派生数据覆盖四个范围，只应全量计算一次
        assertEquals(1, counter[0])

        // 追加：新建提问与回复
        val appendedUser = user("追加的问题", today + 120_000)
        val appendedAssistant = assistant("追加的回复", today + 180_000, prompt = 400, completion = 90)
        body += appendedUser
        body += appendedAssistant
        session = sessionOf(body.toList())
        for ((fromMs, toMs) in ranges) {
            assertTotalsEqual(legacyOwn(session, body, fromMs, toMs), cachedRow(cache, session, body, 7L, fromMs, toMs, counter))
        }

        // 用量回写与模型变化：最后一条助手消息被整体替换
        val beforeWrite = counter[0]
        body[body.lastIndex] = body.last().copy(
            promptTokens = 500,
            completionTokens = 100,
            cachedTokens = 320,
            uncachedInputTokens = 180,
            usageModel = "deepseek/deepseek-v4-pro"
        )
        session = sessionOf(body.toList())
        for ((fromMs, toMs) in ranges) {
            assertTotalsEqual(legacyOwn(session, body, fromMs, toMs), cachedRow(cache, session, body, 7L, fromMs, toMs, counter))
        }
        assertTrue(counter[0] > beforeWrite)

        // 回滚：截掉尾部两条消息
        val rolled = body.subList(0, body.size - 2).toList()
        session = sessionOf(rolled)
        for ((fromMs, toMs) in ranges) {
            assertTotalsEqual(legacyOwn(session, rolled, fromMs, toMs), cachedRow(cache, session, rolled, 7L, fromMs, toMs, counter))
        }

        // 分叉：继承边界变化，克隆段不计入统计，消息之外的差额也不推断
        val forked = sessionOf(rolled, inherited = InheritedUsage(messages = 3, promptTokens = 10, completionTokens = 2))
        for ((fromMs, toMs) in ranges) {
            assertTotalsEqual(legacyOwn(forked, rolled, fromMs, toMs), cachedRow(cache, forked, rolled, 7L, fromMs, toMs, counter))
        }

        // 归档影响会话行标记但不改变用量口径
        val archived = forked.copy(archived = true, updatedAt = now + 1)
        for ((fromMs, toMs) in ranges) {
            assertTotalsEqual(legacyOwn(archived, rolled, fromMs, toMs), cachedRow(cache, archived, rolled, 7L, fromMs, toMs, counter))
        }
    }

    @Test
    fun priceStampAndClearInvalidateRowCache() {
        var priceVersion = 11L
        val cache = InsightCache { priceVersion }
        val now = at(2026, 12, 16, 12)
        val body = listOf(
            user("问题", at(2026, 12, 16, 9)),
            assistant("回复", at(2026, 12, 16, 9, 1), prompt = 1000, completion = 200)
        )
        val session = ChatSession(
            id = "s-price",
            messages = body,
            updatedAt = now,
            promptTokens = 1100,
            completionTokens = 210,
            requests = 2
        )
        val counter = IntArray(1)
        val stamp1 = cache.currentPriceStamp()
        assertEquals(11L, stamp1)
        val first = cachedRow(cache, session, body, stamp1, 0L, now, counter)
        assertEquals(1, counter[0])
        val again = cachedRow(cache, session, body, stamp1, 0L, now, counter)
        assertEquals(1, counter[0])
        assertEquals(first, again)

        // 价目变化：键中的价目签名变化，必须重新计算且仍与旧算法一致
        priceVersion = 12L
        val stamp2 = cache.currentPriceStamp()
        val repriced = cachedRow(cache, session, body, stamp2, 0L, now, counter)
        assertEquals(2, counter[0])
        assertTotalsEqual(legacyOwn(session, body, 0L, now), repriced)

        // 缓存清空后缺失回退全量重算
        cache.clear()
        val rebuilt = cachedRow(cache, session, body, stamp2, 0L, now, counter)
        assertEquals(3, counter[0])
        assertTotalsEqual(legacyOwn(session, body, 0L, now), rebuilt)
    }

    @Test
    fun rowRangeFallsBackForFutureMessageOnSameDay() {
        val now = at(2026, 12, 16, 12)
        val body = listOf(
            user("今天的问题", now - 3_600_000),
            assistant("今天的回复", now - 1_800_000, prompt = 200, completion = 40),
            assistant("时钟偏快写入的回复", now + 3_600_000, prompt = 300, completion = 70)
        )
        val session = ChatSession(id = "s-future", messages = body, updatedAt = now)
        val derived = computeRowDerived(session, body)
        assertNull(rowRangeOf(derived, dayStart(now), now))
        assertNull(rowRangeOf(derived, 0L, now))
        val direct = rowRangeDirect(session, body, dayStart(now), now)
        assertTotalsEqual(legacyOwn(session, body, dayStart(now), now), direct)
    }

    @Test
    fun sessionDerivedMatchesDirectAcrossClearForkAndMutations() {
        val t0 = at(2026, 12, 16, 9)
        val cache = InsightCache { 1L }
        val counter = IntArray(1)
        var body = ArrayList<ChatMessage>()
        var session = ChatSession(id = "s-session", messages = body.toList(), updatedAt = t0, blank = true)
        var requestFrom = 0

        // 新建空会话
        var derived = cachedSessionDerived(cache, session, body, requestFrom, counter)
        assertEquals(computeSessionDerived(body, 0, requestFrom), derived)
        assertEquals(0, derived.toolCalls)
        assertEquals(1, counter[0])
        assertSame(derived, cachedSessionDerived(cache, session, body, requestFrom, counter))
        assertEquals(1, counter[0])

        // 追加用户、助手与工具消息
        body += user("你好，世界", t0)
        body += assistant("回复正文 response", t0 + 1000, prompt = 100, completion = 20)
        body += tool("工具返回内容", t0 + 2000)
        session = session.copy(messages = body.toList(), blank = false, updatedAt = t0 + 2000)
        derived = cachedSessionDerived(cache, session, body, requestFrom, counter)
        assertEquals(computeSessionDerived(body, 0, requestFrom), derived)
        assertEquals(1, derived.toolCalls)
        assertEquals(2, counter[0])

        // 用量回写：最后一条助手消息被替换
        body[1] = body[1].copy(
            promptTokens = 300,
            completionTokens = 60,
            usageModel = "deepseek/deepseek-v4-pro",
            cachedTokens = 150,
            uncachedInputTokens = 150,
            cacheWriteTokens = 9
        )
        session = session.copy(messages = body.toList(), updatedAt = t0 + 2500)
        derived = cachedSessionDerived(cache, session, body, requestFrom, counter)
        assertEquals(computeSessionDerived(body, 0, requestFrom), derived)
        assertTrue(derived.hasOwnUsage)
        assertEquals(150, derived.cacheHit)
        assertEquals(150, derived.cacheMiss)
        assertTrue(derived.cacheWrite >= 9)
        assertEquals(3, counter[0])

        // 清空：正文不变，摘要与覆盖条数改变，请求区间从摘要边界之后开始
        requestFrom = body.size
        session = session.copy(
            contextSummary = "交接摘要",
            summaryUpTo = body.size,
            lastSummaryAt = t0 + 3000
        )
        derived = cachedSessionDerived(cache, session, body, requestFrom, counter)
        assertEquals(computeSessionDerived(body, 0, requestFrom), derived)
        assertEquals(0, derived.requestUserTokens)
        assertEquals(0, derived.requestAssistantTokens)
        assertEquals(0, derived.requestToolResultTokens)
        assertEquals(4, counter[0])

        // 分叉：继承边界之后重新计自身用量与请求区间
        val forked = session.copy(inheritedUsage = InheritedUsage(messages = 2, promptTokens = 100, requests = 1))
        derived = cachedSessionDerived(cache, forked, body, 0, counter)
        assertEquals(computeSessionDerived(body, 2, 0), derived)
        // 继承前两条之后只剩一条工具消息计入自身统计
        assertEquals(1, derived.toolCalls)

        // 回滚：截断尾部
        val rolled = body.subList(0, 2).toList()
        derived = cachedSessionDerived(cache, forked.copy(messages = rolled), rolled, 1, counter)
        assertEquals(computeSessionDerived(rolled, 2, 1), derived)

        // 缓存缺失回退：新实例首次读取必然全量计算
        val freshCounter = IntArray(1)
        val fresh = InsightCache { 1L }
        val v = cachedSessionDerived(fresh, forked, body, 0, freshCounter)
        assertEquals(1, freshCounter[0])
        assertEquals(computeSessionDerived(body, 2, 0), v)
    }

    @Test
    fun subAgentSnapshotReusedUntilStampChanges() {
        val cache = InsightCache { 1L }
        var loads = 0
        val a = SubAgentSummary(id = "sa-1", parentSessionId = "s1", description = "甲")
        val b = SubAgentSummary(id = "sa-2", parentSessionId = "s1", description = "乙")
        val first = cache.subAgents("rev=1|len=10|mtime=100") {
            loads++
            listOf(a)
        }
        assertEquals(1, loads)
        assertEquals(listOf(a), first)
        val again = cache.subAgents("rev=1|len=10|mtime=100") {
            loads++
            listOf(b)
        }
        assertEquals(1, loads)
        assertEquals(listOf(a), again)

        // 子智能体统计写入后版本变化，必须重新解析
        val updated = cache.subAgents("rev=2|len=12|mtime=101") {
            loads++
            listOf(a, b)
        }
        assertEquals(2, loads)
        assertEquals(listOf(a, b), updated)

        // 清空缓存后可重建
        cache.clear()
        val rebuilt = cache.subAgents("rev=2|len=12|mtime=101") {
            loads++
            listOf(a)
        }
        assertEquals(3, loads)
        assertEquals(listOf(a), rebuilt)
    }

    @Test
    fun trendCacheInvalidatesOnBodyChange() {
        val cache = InsightCache { 1L }
        val messages = ArrayList<ChatMessage>()
        messages += ChatMessage(role = "assistant", promptTokens = 10, createdAt = 1L)
        var computes = 0
        val key1 = InsightTrendKey(liveBodyKey(messages), 0)
        val first = cache.trend(key1) {
            computes++
            messages.map { it.promptTokens }
        }
        assertEquals(listOf(10), first)
        assertEquals(1, computes)
        cache.trend(InsightTrendKey(liveBodyKey(messages), 0)) {
            computes++
            messages.map { it.promptTokens }
        }
        assertEquals(1, computes)

        messages += ChatMessage(role = "assistant", promptTokens = 20, createdAt = 2L)
        val second = cache.trend(InsightTrendKey(liveBodyKey(messages), 0)) {
            computes++
            messages.map { it.promptTokens }
        }
        assertEquals(listOf(10, 20), second)
        assertEquals(2, computes)

        cache.trend(InsightTrendKey(liveBodyKey(messages), 1)) {
            computes++
            messages.drop(1).map { it.promptTokens }
        }
        assertEquals(3, computes)
    }

    @Test
    fun concurrentDerivationIsThreadSafe() {
        val body = listOf(
            user("并发问题", 1_000L),
            assistant("并发回复", 2_000L, prompt = 100, completion = 20)
        )
        val session = ChatSession(id = "s-concurrent", messages = body, updatedAt = 3_000L)
        val cache = InsightCache { 1L }
        val expected = computeSessionDerived(body, 0, 0)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = (0 until 32).map {
                pool.submit(Callable {
                    val key = InsightSessionKey(insightRecordTag(session), insightBodyKey(body, session), 0, 0)
                    cache.sessionDerived(key) { computeSessionDerived(body, 0, 0) }
                })
            }
            for (future in futures) {
                val value = future.get()
                assertNotNull(value)
                assertEquals(expected, value)
            }
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun priceStampIsStableWithinProcess() {
        assertEquals(InsightPricing.stamp(), InsightPricing.stamp())
    }
}
