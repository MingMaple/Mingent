package com.zmf.agent.capability.tools.media.draw_figure

import com.zmf.agent.capability.port.FigureRender
import com.zmf.agent.capability.tools.ToolResult
import com.zmf.agent.core.model.FigureKind
import com.zmf.agent.core.model.FigureRendered
import com.zmf.agent.core.model.FigureScene
import com.zmf.agent.core.model.MindmapNode
import com.zmf.agent.core.model.MindmapSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/**
 * `draw_figure` 的两文件写入事务与并发闸门：
 * 源 JSON 先写成功后 PNG 写入失败时必须回滚源文件与临时文件；
 * 渲染异常与超限结果不得留下任何产物；并发渲染不得超过进程级上限。
 */
class DrawFigureWriteTest {

    private val tool = DrawFigureTool()
    private val scene = FigureScene(FigureKind.MINDMAP, null, MindmapSpec(MindmapNode("root")))
    private val spec = JSONObject().put("root", JSONObject().put("text", "root"))

    private fun fakeRenderer(png: ByteArray = byteArrayOf(1, 2, 3)): FigureRender =
        object : FigureRender {
            override suspend fun render(scene: FigureScene): FigureRendered =
                FigureRendered(640, 640, png)
        }

    private fun pathsOf(name: String): FigurePathResult.Ok =
        FigurePathResult.Ok("figures/$name.png", "figures/$name.figure.json")

    private fun tempRoot(): File = Files.createTempDirectory("draw-figure-test").toFile()

    private fun partFiles(root: File): List<String> =
        root.walkTopDown().filter { it.isFile && it.name.endsWith(".part") }.map { it.name }.toList()

    @Test
    fun `existing png target fails png write and rolls back source json and parts`() = runBlocking {
        val root = tempRoot()
        val dir = File(root, "figures").apply { mkdirs() }
        val png = File(dir, "existing.png").apply { writeBytes(byteArrayOf(9, 9)) }
        val source = File(dir, "existing.figure.json")
        val result = tool.renderAndWrite(scene, spec, fakeRenderer(), pathsOf("existing"), png, source)

        assertTrue(result is ToolResult.Error)
        assertTrue((result as ToolResult.Error).text.startsWith("[E_INVALID_ARGUMENT]"))
        assertFalse("源 JSON 应被回滚删除", source.exists())
        assertTrue("既有 PNG 不得被删除或改写", png.readBytes().contentEquals(byteArrayOf(9, 9)))
        assertTrue("失败后不得留下 .part 文件", partFiles(root).isEmpty())
    }

    @Test
    fun `renderer failure leaves no png json or part files`() = runBlocking {
        val root = tempRoot()
        val dir = File(root, "figures").apply { mkdirs() }
        val png = File(dir, "boom.png")
        val source = File(dir, "boom.figure.json")
        val failing = object : FigureRender {
            override suspend fun render(scene: FigureScene): FigureRendered =
                throw IllegalStateException("boom")
        }
        val result = tool.renderAndWrite(scene, spec, failing, pathsOf("boom"), png, source)

        assertTrue(result is ToolResult.Error)
        assertTrue((result as ToolResult.Error).text.startsWith("[E_WORKSPACE_WRITE_FAILED]"))
        assertFalse(png.exists())
        assertFalse(source.exists())
        assertTrue(partFiles(root).isEmpty())
    }

    @Test
    fun `oversized renderer result leaves no files`() = runBlocking {
        val root = tempRoot()
        val dir = File(root, "figures").apply { mkdirs() }
        val png = File(dir, "big.png")
        val source = File(dir, "big.figure.json")
        val big = object : FigureRender {
            override suspend fun render(scene: FigureScene): FigureRendered =
                FigureRendered(3000, 640, byteArrayOf(1))
        }
        val result = tool.renderAndWrite(scene, spec, big, pathsOf("big"), png, source)

        assertTrue(result is ToolResult.Error)
        assertTrue((result as ToolResult.Error).text.startsWith("[E_WORKSPACE_WRITE_FAILED]"))
        assertFalse(png.exists())
        assertFalse(source.exists())
        assertTrue(partFiles(root).isEmpty())
    }

    @Test
    fun `successful write creates both files and reports png path`() = runBlocking {
        val root = tempRoot()
        val dir = File(root, "figures").apply { mkdirs() }
        val png = File(dir, "ok.png")
        val source = File(dir, "ok.figure.json")
        val result = tool.renderAndWrite(scene, spec, fakeRenderer(byteArrayOf(4, 5)), pathsOf("ok"), png, source)

        assertTrue(result is ToolResult.Ok)
        assertTrue(png.isFile)
        assertTrue(png.readBytes().contentEquals(byteArrayOf(4, 5)))
        assertTrue(source.isFile)
        assertEquals(listOf("figures/ok.png"), (result as ToolResult.Ok).imagePaths)
        assertTrue(partFiles(root).isEmpty())
    }

    @Test
    fun `concurrent renders never exceed the process limit`() = runBlocking {
        val root = tempRoot()
        val dir = File(root, "figures").apply { mkdirs() }
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val fake = object : FigureRender {
            override suspend fun render(scene: FigureScene): FigureRendered {
                val now = active.incrementAndGet()
                peak.updateAndGet { maxOf(it, now) }
                delay(120)
                active.decrementAndGet()
                return FigureRendered(640, 640, byteArrayOf(1))
            }
        }
        val results = (1..6).map { index ->
            async(Dispatchers.Default) {
                tool.renderAndWrite(
                    scene = scene,
                    spec = spec,
                    renderer = fake,
                    paths = pathsOf("c$index"),
                    pngFile = File(dir, "c$index.png"),
                    sourceFile = File(dir, "c$index.figure.json")
                )
            }
        }.awaitAll()

        assertTrue(results.all { it is ToolResult.Ok })
        assertTrue("峰值并发 " + peak.get() + " 超过上限", peak.get() <= DrawFigureTool.MAX_CONCURRENT_RENDERS)
        assertEquals(DrawFigureTool.MAX_CONCURRENT_RENDERS, peak.get())
        assertTrue(partFiles(root).isEmpty())
    }
}
