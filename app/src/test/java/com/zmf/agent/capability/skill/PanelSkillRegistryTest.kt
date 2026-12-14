package com.zmf.agent.capability.skill

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 面板 SKILL 注册通道的注册序判据：
 * 面板「指令」区按注册先后展示技能指令，不做名字排序；重复注册不改变既有位置。
 */
class PanelSkillRegistryTest {

    @Test
    fun registrationOrderIsPreserved() {
        PanelSkillRegistry.clear()
        // 故意按非字母序注册：面板若按名字排序，此断言即失败
        PanelSkillRegistry.register("zeta-flow")
        PanelSkillRegistry.register("alpha-note")
        PanelSkillRegistry.register("midway")

        assertEquals(
            listOf("zeta-flow", "alpha-note", "midway"),
            PanelSkillRegistry.registered
        )
    }

    @Test
    fun duplicateRegisterKeepsOriginalPosition() {
        PanelSkillRegistry.clear()
        PanelSkillRegistry.register("first")
        PanelSkillRegistry.register("second")
        PanelSkillRegistry.register("first")

        assertEquals(listOf("first", "second"), PanelSkillRegistry.registered)
    }

    @Test
    fun unregisterRemovesOnlyNamedEntry() {
        PanelSkillRegistry.clear()
        PanelSkillRegistry.register("a")
        PanelSkillRegistry.register("b")
        PanelSkillRegistry.unregister("a")
        PanelSkillRegistry.unregister("missing")

        assertEquals(listOf("b"), PanelSkillRegistry.registered)
    }

    @Test
    fun replaceAllRebuildsInGivenOrder() {
        PanelSkillRegistry.clear()
        PanelSkillRegistry.register("stale")
        PanelSkillRegistry.replaceAll(listOf("x", "y", "z"))

        assertEquals(listOf("x", "y", "z"), PanelSkillRegistry.registered)
    }
}
