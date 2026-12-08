package com.zmf.agent.capability.tools.context.context_clear

import com.zmf.agent.capability.context.clear.ClearConsent
import com.zmf.agent.capability.context.clear.PendingClear
import com.zmf.agent.capability.tools.ToolCategory
import com.zmf.agent.capability.tools.plugin.ToolPlugins
import com.zmf.agent.capability.tools.toolCategoryOf
import com.zmf.agent.capability.tools.toolHeadline
import com.zmf.agent.core.model.PermissionLevel
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * `context_clear` 的三道关口。
 *
 * 1. **授权**：没有 `/clear` 产生的授权一律拒绝，且拒绝文案必须指向 `/clear`（模型无从自行取得）；
 * 2. **一次性**：消费之后第二次调用被拒——否则一轮里可以反复清，授权的「一次」形同虚设；
 * 3. **受理而非执行**：通过授权后只登记，执行留给回合收口（见 [PendingClear]）。
 *
 * 断言打在纯函数上，不构造 `ToolContext`：这三条与界面的排版无关，只与判定有关。
 */
class ContextClearToolTest {

    private val id = "session-1"

    @Before
    fun setUp() {
        ClearConsent.reset()
        PendingClear.reset()
    }

    @After
    fun tearDown() {
        ClearConsent.reset()
        PendingClear.reset()
    }

    private fun args(reason: String?): JSONObject {
        val obj = JSONObject()
        if (reason != null) obj.put("reason", reason)
        return obj
    }

    @Test
    fun `missing reason is rejected`() {
        val error = ContextClearTool.validationError(args(null))
        assertNotNull("缺理由必须拒绝", error)
        assertTrue(error!!.startsWith("[E_INVALID_ARGUMENT]"))
        assertTrue(error.contains("reason"))
    }

    @Test
    fun `blank reason is rejected`() {
        assertNotNull(ContextClearTool.validationError(args("  \n ")))
    }

    @Test
    fun `reason over the cap is rejected rather than truncated`() {
        val tooLong = "字".repeat(ContextClearTool.MAX_REASON_CHARS + 1)
        val error = ContextClearTool.validationError(args(tooLong))
        assertNotNull(error)
        assertTrue(error!!.contains(ContextClearTool.MAX_REASON_CHARS.toString()))
        assertTrue("必须说明是精简而不是截断", error.contains("精简"))
        assertNull(ContextClearTool.validationError(args("字".repeat(ContextClearTool.MAX_REASON_CHARS))))
    }

    @Test
    fun `without consent the call is refused and points at the slash command`() {
        val denied = ContextClearTool.authorize(id)
        assertNotNull(denied)
        assertTrue(denied!!.startsWith("[E_UNAUTHORIZED]"))
        assertTrue("处置必须指向 /clear", denied.contains("/clear"))
    }

    @Test
    fun `consent is consumed by the first call and the second one is refused`() {
        ClearConsent.grant(id, now = 1_000L)

        assertNull("有授权应放行", ContextClearTool.authorize(id, now = 2_000L))
        assertFalse("用后即失效", ClearConsent.peek(id, now = 2_000L))
        assertNotNull("第二次调用必须被拒", ContextClearTool.authorize(id, now = 2_000L))
    }

    @Test
    fun `expired consent is refused`() {
        val grant = ClearConsent.grant(id, now = 1_000L)
        // 伪造过期：有效期终点之后再调
        assertNotNull(ContextClearTool.authorize(id, now = grant.until))
    }

    @Test
    fun `accepted request is registered once and taken once`() {
        ClearConsent.grant(id)
        assertNull(ContextClearTool.authorize(id))

        PendingClear.register(id, "本批已验收")
        val taken = PendingClear.take(id)
        assertEquals("本批已验收", taken?.reason)
        assertNull("同一请求不会被取第二次", PendingClear.take(id))
    }

    /** 工具声明：破坏性动作、不进计划模式、只读档拒绝、不被推荐段收录。 */
    @Test
    fun `tool declares itself as a destructive workspace level action`() {
        val tool = ContextClearTool()
        assertEquals("context_clear", tool.name)
        assertEquals(PermissionLevel.WORKSPACE, tool.minPermission)
        assertTrue("改变会话状态属于持久副作用", tool.mutates)
        assertFalse("计划模式只调研，不放行清空", tool.planModeAllowed(JSONObject()))
        assertTrue(tool.parametersJson.contains("\"reason\""))
        assertTrue(tool.parametersJson.contains("\"required\""))
    }

    /** 三处注册：分类、标题、插件清单；清单里不带 prompt（不进推荐段）。 */
    @Test
    fun `tool is registered in category headline and plugin list without a prompt`() {
        assertEquals(ToolCategory.CONTEXT, toolCategoryOf("context_clear"))
        assertEquals("清空上下文", toolHeadline("context_clear", "{}"))
        val plugin = ToolPlugins.all.first { it.id == "context_clear" }
        assertTrue("清空不是推荐动作，不写 prompt", plugin.prompt.isEmpty())
        assertNull("没有 prompt 就不产出提示词片段", plugin.promptSection(0))
    }
}
