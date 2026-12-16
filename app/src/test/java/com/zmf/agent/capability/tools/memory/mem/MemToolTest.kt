package com.zmf.agent.capability.tools.memory.mem

import com.zmf.agent.capability.tools.ToolRegistry
import com.zmf.agent.core.model.ToolCall
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** mem 工具按子命令区分读写：写命令触发检查点，并在只读档按写操作拦截。 */
class MemToolTest {

    private fun args(command: String) = JSONObject().put("command", command)

    @Test
    fun `write commands are marked as mutations and read commands are not`() {
        val tool = MemTool()
        assertTrue("写命令须声明可能产生副作用", tool.mutates)
        assertTrue("写命令须受只读档闸门约束", tool.sandboxSensitive)
        for (command in listOf("add", "correct", "cycle", "consolidate")) {
            assertTrue(command + " 应标记为写命令", tool.mutatesWith(args(command)))
        }
        for (command in listOf("recall", "search", "status", "export", "doctor")) {
            assertFalse(command + " 不应标记为写命令", tool.mutatesWith(args(command)))
        }
    }

    @Test
    fun `registry triggers checkpoint only for mem write commands`() {
        val registry = ToolRegistry(listOf(MemTool()))
        assertTrue(
            "mem add 应触发落盘检查点",
            registry.mutates(ToolCall("c1", "mem", "{\"command\":\"add\"}"))
        )
        assertFalse(
            "mem recall 不应触发落盘检查点",
            registry.mutates(ToolCall("c2", "mem", "{\"command\":\"recall\"}"))
        )
    }
}
