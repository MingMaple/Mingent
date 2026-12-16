package com.zmf.agent.capability.tools.plugin

import com.zmf.agent.capability.port.DeliveryResult
import com.zmf.agent.capability.port.DeliveryTarget
import com.zmf.agent.capability.port.SessionDelivery
import com.zmf.agent.capability.port.ToolEnv
import com.zmf.agent.capability.port.ToolServices
import com.zmf.agent.capability.tools.ToolCategory
import com.zmf.agent.capability.tools.toolCategoryOf
import com.zmf.agent.capability.tools.toolSummary
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 工具清单与元数据的一致性格闸。
 *
 * 守住 4 件事：最终数量为 61；旧工具名不再注册；分类、标题与提示片段齐全；
 * 提示片段只来自已装配工具，且序号仍由 `ToolPlugins.all` 的下标决定。
 */
class ToolCatalogTest {

    private val expectedNames = listOf(
        "apply_patch", "ask_user_question", "browser_bookmarks", "browser_click", "browser_cookies",
        "browser_downloads", "browser_extract", "browser_history", "browser_open", "browser_present",
        "browser_scroll", "browser_search", "browser_settings", "browser_snapshot", "browser_tabs",
        "browser_type", "browser_wait", "context_clear", "context_compact", "context_recall",
        "context_status", "delete_file", "download_file", "draw_figure", "edit_file", "generate_image", "glob",
        "goal", "grep", "job_kill", "job_list", "job_output", "job_start", "list_agents", "mem",
        "notify_user", "peer", "present", "read_file", "read_image", "scheduled_task_manage",
        "scheduled_task_view", "screenshot", "send_message", "session_list", "session_manage",
        "session_search", "session_send", "shizuku", "skill", "skill_save", "subagent",
        "subagent_archive", "terminal", "todo_write", "web_fetch", "web_search", "workspace_list",
        "workspace_manage", "write_file", "write_plan"
    ).sorted()

    private val removedNames = listOf(
        "subagent_fork", "session_create", "session_rename", "session_move", "session_archive",
        "session_delete", "session_update_settings", "workspace_create", "workspace_rename",
        "workspace_set_root", "workspace_delete", "scheduled_task_create", "scheduled_task_edit",
        "scheduled_task_delete"
    )

    @Test
    fun `final tool catalog has 61 sorted unique tools and no old names`() {
        val ids = ToolPlugins.all.map { it.id }
        assertEquals(61, ids.size)
        assertEquals(ids.sorted(), ids)
        assertEquals(ids.toSet().size, ids.size)
        assertEquals(expectedNames, ids)
        removedNames.forEach { old -> assertFalse("旧工具仍注册：" + old, old in ids) }
    }

    @Test
    fun `every tool has schema, category and headline verb`() {
        for (plugin in ToolPlugins.all) {
            val tool = plugin.tool
            assertEquals(plugin.id, tool.name)
            assertTrue(plugin.group.isNotBlank())
            assertTrue(tool.description.isNotBlank())
            val schema = JSONObject(tool.parametersJson)
            assertTrue(schema.has("type"))
            assertTrue(schema.has("properties"))
            val properties = schema.optJSONObject("properties")!!
            val required = schema.optJSONArray("required")
            if (required != null) {
                for (i in 0 until required.length()) {
                    val name = required.optString(i)
                    assertTrue("必填参数不在 properties 中：" + tool.name + "." + name, properties.has(name))
                }
            }
            val keys = properties.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = properties.optJSONObject(key)
                assertTrue("参数缺少说明：" + tool.name + "." + key, value?.optString("description", "").orEmpty().isNotBlank())
            }
            assertTrue("缺少过程分类：" + tool.name, toolCategoryOf(tool.name) != ToolCategory.OTHER || tool.name in knownOtherTools)
            assertTrue("缺少工具卡动词：" + tool.name, toolSummary(tool.name, "{}") != tool.name)
        }
    }

    @Test
    fun `merged and new tools expose the agreed parameters`() {
        fun props(name: String): JSONObject =
            JSONObject(ToolPlugins.all.first { it.id == name }.tool.parametersJson).getJSONObject("properties")
        fun required(name: String): List<String> {
            val array = JSONObject(ToolPlugins.all.first { it.id == name }.tool.parametersJson).optJSONArray("required")
            return (0 until (array?.length() ?: 0)).map { array!!.optString(it) }
        }

        assertTrue(props("subagent").has("inherit"))
        assertTrue(props("subagent").has("recent_messages"))
        assertFalse(props("subagent").has("run_in_background"))
        assertFalse(props("send_message").has("session_id"))
        assertEquals(listOf("agent_id", "message"), required("send_message"))
        assertEquals(listOf("session_id", "message"), required("session_send"))
        assertEquals(listOf("agent_id", "archived"), required("subagent_archive"))
        assertEquals(listOf("action"), required("session_manage"))
        assertEquals(listOf("action"), required("workspace_manage"))
        assertEquals(listOf("action"), required("scheduled_task_manage"))
        assertEquals("none", JSONObject(ToolPlugins.all.first { it.id == "subagent" }.tool.parametersJson)
            .getJSONObject("properties").getJSONObject("inherit").getJSONArray("enum").optString(0))
        assertTrue(props("list_agents").has("agent_id"))
        assertTrue(props("list_agents").has("detail"))
        assertTrue(props("list_agents").has("include_archived"))
        assertTrue(props("context_compact").has("keepTurns"))
        assertTrue(props("session_list").has("workspace_id"))
        assertTrue(props("session_list").has("include_archived"))
        assertFalse(props("session_list").has("workspaceId"))
    }

    @Test
    fun `prompt sections only include available tools and keep all-index names`() {
        try {
            ToolEnv.reset()
            val withoutServices = ToolPlugins.promptSections()
            assertFalse(withoutServices.any { it.name == "tool/browser_open" })
            assertTrue(withoutServices.any { it.name == "tool/apply_patch" })
            assertTrue(withoutServices.map { it.order }.zipWithNext().all { (a, b) -> a < b })
            withoutServices.forEach { section ->
                val id = section.name.removePrefix("tool/")
                val plugin = ToolPlugins.all.firstOrNull { it.id == id }
                assertNotNull("片段没有对应条目：" + id, plugin)
                assertTrue(plugin!!.prompt.isNotBlank())
                assertTrue(plugin.requires.isEmpty())
            }

            ToolEnv.install(ToolServices(delivery = object : SessionDelivery {
                override fun deliver(target: DeliveryTarget, text: String, origin: String): DeliveryResult =
                    DeliveryResult.Failed("unused")
            }))
            val withDelivery = ToolPlugins.promptSections()
            assertTrue(withDelivery.any { it.name == "tool/session_send" })
            assertFalse("缺少 Web 服务时浏览器片段不应出现", withDelivery.any { it.name == "tool/browser_open" })
        } finally {
            ToolEnv.reset()
        }
    }

    private companion object {
        /** 现行映射为 OTHER 的控制类工具，保持原口径。 */
        val knownOtherTools = setOf("todo_write", "write_plan", "goal", "mem", "skill", "skill_save", "shizuku")
    }
}
