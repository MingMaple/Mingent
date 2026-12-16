package com.zmf.agent.capability.tools.media.draw_figure

import com.zmf.agent.capability.port.FigureRender
import com.zmf.agent.capability.port.ToolEnv
import com.zmf.agent.capability.port.ToolServices
import com.zmf.agent.capability.tools.ToolCategory
import com.zmf.agent.capability.tools.plugin.ToolPlugins
import com.zmf.agent.capability.tools.toolCategoryOf
import com.zmf.agent.capability.tools.toolSummary
import com.zmf.agent.core.model.FigureRendered
import com.zmf.agent.core.model.FigureScene
import com.zmf.agent.core.model.PermissionLevel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `draw_figure` 的注册与声明检查：
 * 唯一一条条目、归入 media、只依赖 `FigureRender`；权限档与副作用标记；
 * schema 必填项与说明文案；缺服务时被跳过、装配后提示片段按 all 下标编号。
 */
class DrawFigureCatalogTest {

    @Test
    fun `registered once as media tool requiring only FigureRender`() {
        val plugins = ToolPlugins.all.filter { it.id == "draw_figure" }
        assertEquals(1, plugins.size)
        val plugin = plugins[0]
        assertEquals("media", plugin.group)
        assertEquals(setOf(FigureRender::class), plugin.requires)
        assertTrue(plugin.prompt.isNotBlank())
        assertEquals(ToolCategory.MEDIA, toolCategoryOf("draw_figure"))
        assertEquals("绘制图示", toolSummary("draw_figure", "{}"))
    }

    @Test
    fun `tool declares workspace permission mutation and required schema`() {
        val tool = ToolPlugins.all.first { it.id == "draw_figure" }.tool
        assertEquals("draw_figure", tool.name)
        assertEquals(PermissionLevel.WORKSPACE, tool.minPermission)
        assertTrue(tool.mutates)
        assertTrue(tool.description.contains("自动显示"))
        assertTrue(tool.description.contains(".png"))
        assertTrue(tool.description.contains("2*x"))
        assertTrue(tool.description.contains("sin(x)"))
        assertTrue(!tool.description.contains("改用 generate_image"))
        val schema = JSONObject(tool.parametersJson)
        val required = schema.getJSONArray("required")
        val names = (0 until required.length()).map { required.getString(it) }
        assertEquals(listOf("kind", "spec", "output_path"), names)
        assertTrue(schema.getJSONObject("properties").has("title"))
        val specDescription = schema.getJSONObject("properties").getJSONObject("spec").getString("description")
        assertTrue(specDescription.contains("不能写 2x"))
        assertTrue(specDescription.contains("不能写 sin x"))
    }

    @Test
    fun `tool is skipped without renderer and appears with one`() {
        try {
            ToolEnv.reset()
            assertFalse(ToolPlugins.available().any { it.id == "draw_figure" })
            assertFalse(ToolPlugins.promptSections().any { it.name == "tool/draw_figure" })

            val fake = object : FigureRender {
                override suspend fun render(scene: FigureScene): FigureRendered =
                    FigureRendered(640, 640, ByteArray(0))
            }
            ToolEnv.install(ToolServices(figureRender = fake))
            assertTrue(ToolPlugins.available().any { it.id == "draw_figure" })
            val section = ToolPlugins.promptSections().first { it.name == "tool/draw_figure" }
            val index = ToolPlugins.all.indexOfFirst { it.id == "draw_figure" }
            assertEquals(2000 + index, section.order)
        } finally {
            ToolEnv.reset()
        }
    }
}
