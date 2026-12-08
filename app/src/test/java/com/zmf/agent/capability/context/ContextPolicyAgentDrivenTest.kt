package com.zmf.agent.capability.context

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「由模型自主压缩」子开关的策略口径。
 *
 * 三件事必须同时成立，缺一个用户就会看到自相矛盾的开关：
 * 1. 父开关关着时机械式不生效（[ContextPolicy.mechanicalGates]），但子开关的记忆值不被改写；
 * 2. 子开关打开时机械式失效，关掉即恢复——它是开关，不是一次性的清空；
 * 3. 落盘往返不丢字段，旧用户缺 `context_agent_driven` 键按 false 读入。
 */
class ContextPolicyAgentDrivenTest {

    @Test
    fun `mechanical gates require parent on and child off`() {
        // 父开子关：机械式生效（今天的行为）
        assertTrue(ContextPolicy(enabled = true, agentDriven = false).mechanicalGates)
        // 父开子开：机械式失效，改走自动式
        assertFalse(ContextPolicy(enabled = true, agentDriven = true).mechanicalGates)
        // 父关：机械式不生效；子开关的记忆值保留，父开关重新打开后原样恢复
        val parentOff = ContextPolicy(enabled = false, agentDriven = true)
        assertFalse(parentOff.mechanicalGates)
        assertTrue("父开关关闭不得改写子开关的记忆值", parentOff.agentDriven)
    }

    @Test
    fun `normalize keeps agent flag`() {
        val raw = ContextPolicy(
            enabled = true,
            triggerRatio = 9f,
            triggerCount = 99,
            agentDriven = true
        )
        val normalized = ContextStore.normalize(raw)
        assertTrue(normalized.agentDriven)
        // 越界值仍按原口径夹住：子开关不该影响归一的任何一项
        assertEquals(ContextPolicy.MAX_RATIO, normalized.triggerRatio, 0f)
        assertEquals(ContextPolicy.MAX_TRIGGER_COUNT, normalized.triggerCount)
    }

    @Test
    fun `encode decode round trip keeps child switch`() {
        val saved = ContextPolicy(
            enabled = true,
            triggerRatio = 0.55f,
            triggerByCount = false,
            triggerCount = 9,
            fallbackKeepRounds = 5,
            retainRatio = 0.2f,
            retainTokens = 12_345,
            summaryModel = "p|m",
            agentDriven = true
        )
        val store = ContextStore.encode(saved).toMutableMap()
        val restored = ContextStore.decode { key, def -> store[key] ?: def }
        assertEquals(saved, restored)
    }

    @Test
    fun `missing child key reads as false`() {
        // 旧用户的 prefs 里没有 context_agent_driven：升级后必须仍是机械式
        val old = ContextStore.encode(ContextPolicy(enabled = true, agentDriven = true)).toMutableMap()
        old.remove("context_agent_driven")
        val restored = ContextStore.decode { key, def -> old[key] ?: def }
        assertFalse(restored.agentDriven)
        assertTrue(restored.mechanicalGates)
    }

    @Test
    fun `summary text distinguishes auto mode`() {
        assertEquals("由模型自主", ContextPolicy(agentDriven = true).summary)
        assertEquals("关闭", ContextPolicy(enabled = false, agentDriven = true).summary)
    }
}
