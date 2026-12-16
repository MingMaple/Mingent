package com.zmf.agent.capability.tools.context.context_compact

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `context_compact` 的参数校验。
 *
 * 守两条不能让步的规则：
 * 1. **胶囊必填、不代写**——工具替模型编一份胶囊，等于把「下一步」交给一个没参与工作的角色；
 * 2. **超长硬拒绝、不截断**——截断会把结尾的「下一步」切掉，而结尾正是胶囊最要紧的部分。
 */
class ContextCompactToolTest {

    private fun args(capsule: String?, mode: String? = null, keepTurns: Int? = null): JSONObject {
        val obj = JSONObject()
        if (capsule != null) obj.put("capsule", capsule)
        if (mode != null) obj.put("mode", mode)
        if (keepTurns != null) obj.put("keepTurns", keepTurns)
        return obj
    }

    @Test
    fun `missing capsule is rejected`() {
        val error = ContextCompactTool.validationError(args(null))
        assertNotNull("缺胶囊必须拒绝", error)
        assertTrue(error!!.startsWith("[E_INVALID_ARGUMENT]"))
        assertTrue(error.contains("capsule"))
    }

    @Test
    fun `blank capsule is rejected`() {
        val error = ContextCompactTool.validationError(args("   \n  "))
        assertNotNull(error)
        assertTrue(error!!.startsWith("[E_INVALID_ARGUMENT]"))
    }

    @Test
    fun `capsule over 4000 chars is rejected rather than truncated`() {
        val tooLong = "字".repeat(ContextCompactTool.MAX_CAPSULE_CHARS + 1)
        val error = ContextCompactTool.validationError(args(tooLong))
        assertNotNull(error)
        assertTrue(error!!.contains("4000"))
        assertTrue("必须明确拒绝而不是截断", error.contains("精简"))
    }

    @Test
    fun `capsule at the limit passes`() {
        val exact = "字".repeat(ContextCompactTool.MAX_CAPSULE_CHARS)
        assertNull(ContextCompactTool.validationError(args(exact)))
    }

    /** 子智能体的普通压缩不写胶囊：调用方显式关闭 capsule 必填时，空胶囊可以通过校验。 */
    @Test
    fun `subagent compaction does not require capsule`() {
        assertNull(ContextCompactTool.validationError(args(null), requireCapsule = false))
        assertNull(ContextCompactTool.validationError(args("   "), requireCapsule = false))
        assertNotNull(ContextCompactTool.validationError(args(null), requireCapsule = true))
    }

    @Test
    fun `unknown mode is rejected`() {
        val error = ContextCompactTool.validationError(args("正文", mode = "turbo"))
        assertNotNull(error)
        assertTrue(error!!.contains("turbo"))
    }

    @Test
    fun `keepTurns accepts non negative integer and rejects negative`() {
        assertNull(ContextCompactTool.validationError(args("正文", keepTurns = 0)))
        assertNull(ContextCompactTool.validationError(args("正文", keepTurns = 3)))
        val error = ContextCompactTool.validationError(args("正文", keepTurns = -1))
        assertNotNull(error)
        assertTrue(error!!.contains("keepTurns"))
        assertTrue(ContextCompactTool().parametersJson.contains("\"keepTurns\""))
    }

    @Test
    fun `all four modes pass and default is auto`() {
        for (mode in listOf("auto", "aggressive", "minimal", "full", "AUTO", " Minimal ")) {
            assertNull("应接受 mode=" + mode, ContextCompactTool.validationError(args("正文", mode = mode)))
        }
        assertNull(ContextCompactTool.validationError(args("正文")))
        assertEquals("auto", ContextCompactTool.MODE_AUTO)
    }

    /** 工具声明本身要一致：只在只读档可用、不写工作区文件。 */
    @Test
    fun `tool is read only and allowed in plan mode`() {
        val tool = ContextCompactTool()
        assertEquals("context_compact", tool.name)
        assertEquals(com.zmf.agent.core.model.PermissionLevel.READ_ONLY, tool.minPermission)
        assertEquals(false, tool.mutates)
        assertTrue(tool.planModeAllowed(JSONObject()))
        assertTrue(tool.parametersJson.contains("\"capsule\""))
        assertTrue(tool.parametersJson.contains("\"required\""))
    }
}
