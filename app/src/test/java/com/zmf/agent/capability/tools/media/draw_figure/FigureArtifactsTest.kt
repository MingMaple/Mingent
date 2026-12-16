package com.zmf.agent.capability.tools.media.draw_figure

import com.zmf.agent.core.model.ChatMessage
import com.zmf.agent.core.model.FigureRef
import com.zmf.agent.core.model.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 图示路径规则与回合挂载判定的纯逻辑单测。
 *
 * 覆盖：新建路径校验（后缀、越界、不覆盖）、挂载前文件校验、只认成功调用、
 * 按 PNG 路径去重、无 assistant 消息不挂载，以及已有图示保留在先。
 */
class FigureArtifactsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun root(): File = tmp.newFolder("ws")

    private fun writeFigure(root: File, rel: String, title: String = "图") {
        val png = File(root, rel)
        png.parentFile.mkdirs()
        png.writeBytes(byteArrayOf(1, 2, 3))
        File(root, FigurePaths.sourcePathOf(rel)).writeText("{\"kind\":\"mindmap\"}", Charsets.UTF_8)
        assertTrue(png.isFile)
        assertNotNull(title)
    }

    private fun assistantCall(id: String, path: String, title: String? = null): ChatMessage {
        val args = org.json.JSONObject()
            .put("kind", "mindmap")
            .put("output_path", path)
        title?.let { args.put("title", it) }
        return ChatMessage(
            role = "assistant",
            content = "",
            toolCalls = listOf(ToolCall(id = id, name = FigurePaths.TOOL, arguments = args.toString()))
        )
    }

    private fun toolResult(id: String, ok: Boolean): ChatMessage =
        ChatMessage(role = "tool", content = "", toolCallId = id, toolName = FigurePaths.TOOL, toolOk = ok)

    // ------------------------------------------------------------ 路径

    @Test
    fun `resolveNew derives source path and rejects existing targets`() {
        val root = root()
        val ok = FigurePaths.resolveNew(root, "figures/fraction.png")
        assertTrue(ok is FigurePathResult.Ok)
        ok as FigurePathResult.Ok
        assertEquals("figures/fraction.png", ok.png)
        assertEquals("figures/fraction.figure.json", ok.source)

        File(root, "figures").mkdirs()
        File(root, "figures/fraction.png").writeBytes(byteArrayOf(1))
        val pngExists = FigurePaths.resolveNew(root, "figures/fraction.png")
        assertTrue(pngExists is FigurePathResult.Failed)
        assertEquals("E_INVALID_ARGUMENT", (pngExists as FigurePathResult.Failed).code)

        File(root, "figures/fraction.png").delete()
        File(root, "figures/fraction.figure.json").writeText("{}", Charsets.UTF_8)
        val sourceExists = FigurePaths.resolveNew(root, "figures/fraction.png")
        assertTrue(sourceExists is FigurePathResult.Failed)
        assertEquals("E_INVALID_ARGUMENT", (sourceExists as FigurePathResult.Failed).code)
    }

    @Test
    fun `resolveNew rejects non png directory and paths outside workspace`() {
        val root = root()
        fun code(raw: String): String = (FigurePaths.resolveNew(root, raw) as FigurePathResult.Failed).code
        assertEquals("E_INVALID_ARGUMENT", code(""))
        assertEquals("E_INVALID_ARGUMENT", code("figures/a.jpg"))
        assertEquals("E_INVALID_ARGUMENT", code("figures/"))
        assertEquals("E_PATH_OUTSIDE", code("../escape.png"))
        assertEquals("E_PATH_OUTSIDE", code("/tmp/outside.png"))
    }

    @Test
    fun `mountRef requires both files inside workspace`() {
        val root = root()
        writeFigure(root, "figures/a.png")
        val ref = FigurePaths.mountRef(root, "figures/a.png", " 标题 ")
        assertNotNull(ref)
        assertEquals("figures/a.png", ref!!.image)
        assertEquals("figures/a.figure.json", ref.source)
        assertEquals("标题", ref.title)

        File(root, "figures/a.figure.json").delete()
        assertNull(FigurePaths.mountRef(root, "figures/a.png", "标题"))
        assertNull(FigurePaths.mountRef(root, "figures/missing.png", null))
    }

    // ------------------------------------------------------------ 收集

    @Test
    fun `collect only accepts successful draw calls with existing files`() {
        val root = root()
        writeFigure(root, "figures/a.png")
        val messages = listOf(
            assistantCall("c1", "figures/a.png", "A"),
            toolResult("c1", ok = true),
            assistantCall("c2", "figures/missing.png"),
            toolResult("c2", ok = true),
            assistantCall("c3", "figures/b.png"),
            toolResult("c3", ok = false)
        )
        val refs = FigureArtifacts.collect(messages, root)
        assertEquals(1, refs.size)
        assertEquals("figures/a.png", refs[0].image)
        assertEquals("A", refs[0].title)
    }

    @Test
    fun `collect dedups same png path and tolerates malformed arguments`() {
        val root = root()
        writeFigure(root, "figures/a.png")
        val badArgs = ChatMessage(
            role = "assistant",
            content = "",
            toolCalls = listOf(ToolCall("bad", FigurePaths.TOOL, "{not json"))
        )
        val messages = listOf(
            assistantCall("c1", "figures/a.png", "第一次"),
            toolResult("c1", ok = true),
            assistantCall("c2", "figures/a.png", "第二次"),
            toolResult("c2", ok = true),
            badArgs,
            toolResult("bad", ok = true)
        )
        val refs = FigureArtifacts.collect(messages, root)
        assertEquals(1, refs.size)
        assertEquals("第一次", refs[0].title)
    }

    @Test
    fun `collect returns empty when no successful call`() {
        val root = root()
        writeFigure(root, "figures/a.png")
        val messages = listOf(assistantCall("c1", "figures/a.png"), toolResult("c1", ok = false))
        assertTrue(FigureArtifacts.collect(messages, root).isEmpty())
    }

    // ------------------------------------------------------------ 挂载

    @Test
    fun `mount picks last assistant and merges without dropping existing figures`() {
        val existing = FigureRef("old.figure.json", "old.png", "旧")
        val added = FigureRef("new.figure.json", "new.png", "新")
        val messages = listOf(
            ChatMessage(role = "user", content = "问"),
            ChatMessage(role = "assistant", content = "", toolCalls = listOf(ToolCall("c1", "x", "{}")), figures = listOf(existing)),
            ChatMessage(role = "assistant", content = "答", figures = listOf(existing))
        )
        val mount = FigureArtifacts.mount(messages, listOf(existing, added), turnStart = 1)
        assertNotNull(mount)
        assertEquals(2, mount!!.index)
        assertEquals(listOf(existing, added), mount.figures)
    }

    @Test
    fun `mount returns null when there is no assistant in turn or nothing new`() {
        val added = FigureRef("new.figure.json", "new.png", "新")
        val userOnly = listOf(
            ChatMessage(role = "assistant", content = "上一轮"),
            ChatMessage(role = "user", content = "本轮只有用户")
        )
        assertNull(FigureArtifacts.mount(userOnly, listOf(added), turnStart = 1))

        val already = listOf(
            ChatMessage(role = "assistant", content = "答", figures = listOf(added))
        )
        assertNull(FigureArtifacts.mount(already, listOf(added), turnStart = 0))
        assertNull(FigureArtifacts.mount(already, emptyList(), turnStart = 0))
    }

    @Test
    fun `mount ignores failed turn calls and keeps successful ones only`() {
        val root = root()
        writeFigure(root, "figures/ok.png")
        val messages = listOf(
            ChatMessage(role = "user", content = "画"),
            assistantCall("c1", "figures/ok.png"),
            toolResult("c1", ok = true),
            assistantCall("c2", "figures/fail.png"),
            toolResult("c2", ok = false),
            ChatMessage(role = "assistant", content = "完成")
        )
        val figures = FigureArtifacts.collect(messages.drop(1), root)
        val mount = FigureArtifacts.mount(messages, figures, turnStart = 1)
        assertNotNull(mount)
        assertEquals(5, mount!!.index)
        assertEquals(1, mount.figures.size)
        assertEquals("figures/ok.png", mount.figures[0].image)
    }
}
