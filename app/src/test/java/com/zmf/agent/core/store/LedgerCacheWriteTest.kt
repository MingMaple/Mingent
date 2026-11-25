package com.zmf.agent.core.store

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * cacheWrite / auxCacheWrite 两个键的落盘与运算口径（纯逻辑，不依赖 Android 框架）。
 *
 * 约定：旧账缺键按 0 读、不回填；非 0 才写盘；merge / minusFloor / legacy 差额行
 * 对两个字段的处理与相邻的 cacheHit / cacheMiss 完全同款。
 */
class LedgerCacheWriteTest {

    @Test
    fun legacyJsonMissingCacheWriteKeysReadsZero() {
        // 旧账本只有 cacheHit / cacheMiss：缺的两个新键一律按 0 读，不回填历史
        val old = JSONObject()
            .put("prompt", 100)
            .put("cacheHit", 30)
            .put("cacheMiss", 70)
        val usage = UsageLedger.usageFromJson(old)
        assertEquals(0, usage.cacheWrite)
        assertEquals(0, usage.auxCacheWrite)
        assertEquals(30, usage.cacheHit)
        assertEquals(70, usage.cacheMiss)
    }

    @Test
    fun zeroCacheWriteIsNotWrittenToJson() {
        // 与 auxCacheHit / auxCacheMiss 同款：非 0 才写，避免旧文件膨胀
        val json = UsageLedger.usageToJson(LedgerUsage(prompt = 5))
        assertEquals(false, json.has("cacheWrite"))
        assertEquals(false, json.has("auxCacheWrite"))
        val written = UsageLedger.usageToJson(
            LedgerUsage(prompt = 5, cacheWrite = 12, auxCacheWrite = 34)
        )
        assertEquals(12, written.getInt("cacheWrite"))
        assertEquals(34, written.getInt("auxCacheWrite"))
        assertEquals(12, UsageLedger.usageFromJson(written).cacheWrite)
        assertEquals(34, UsageLedger.usageFromJson(written).auxCacheWrite)
    }

    @Test
    fun mergeAndMinusFloorHandleCacheWrite() {
        val a = LedgerUsage(cacheHit = 10, cacheMiss = 20, cacheWrite = 5, auxCacheHit = 1, auxCacheWrite = 2)
        val b = LedgerUsage(cacheHit = 100, cacheMiss = 200, cacheWrite = 50, auxCacheHit = 10, auxCacheWrite = 20)
        val sum = a.merge(b)
        assertEquals(110, sum.cacheHit)
        assertEquals(220, sum.cacheMiss)
        assertEquals(55, sum.cacheWrite)
        assertEquals(22, sum.auxCacheWrite)
        // 差额夹 0：被减字段更小时写 0 而不是负数
        val floor = sum.minusFloor(b)
        assertEquals(10, floor.cacheHit)
        assertEquals(5, floor.cacheWrite)
        assertEquals(2, floor.auxCacheWrite)
        val clamped = a.minusFloor(b)
        assertEquals(0, clamped.cacheWrite)
        assertEquals(0, clamped.auxCacheWrite)
    }

    @Test
    fun legacyRowIncludesCacheWriteFields() {
        // v1 累计值进了 total、没进按天桶：差额行（legacy）必须把两字段也算进来，
        // 否则「全部」与「近 30 天」的命中率分母会互相矛盾
        val total = LedgerUsage(prompt = 500, cacheHit = 50, cacheMiss = 50, cacheWrite = 25, auxCacheWrite = 7)
        val day = LedgerUsage(prompt = 100, cacheHit = 10, cacheMiss = 10, cacheWrite = 5, auxCacheWrite = 2)
        val snapshot = LedgerSnapshot(
            total = total,
            days = mapOf("2026-11-20" to day)
        )
        val legacy = snapshot.legacy
        assertEquals(20, legacy.cacheWrite)
        assertEquals(5, legacy.auxCacheWrite)
    }
}
