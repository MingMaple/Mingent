package com.zmf.agent.core.store

import com.zmf.agent.core.model.ChatMessage
import com.zmf.agent.core.model.FigureRef
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 会话清单对图示引用的收集：一次会话里的图示源 JSON 与 PNG 都进入 files，
 * 分别带 figureSource 与 figureImage 标记；缺件被计入 missingFiles。
 */
class SessionInventoryFigureTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun export(sessionsDir: File, root: File): Map<String, JSONObject> {
        val result = SessionInventory.build(
            SessionInventory.Options(
                sessionsDir = sessionsDir,
                storages = listOf(SessionInventory.StorageRoot(StorageStore.DEFAULT_ID, root)),
                workspaces = emptyList(),
                now = 1_800_000_000_000L
            )
        )
        val out = LinkedHashMap<String, JSONObject>()
        val sessions = result.json.getJSONArray("sessions")
        for (i in 0 until sessions.length()) {
            val obj = sessions.getJSONObject(i)
            out[obj.getString("id")] = obj
        }
        return out
    }

    @Test
    fun `inventory collects both figure paths with their ref kinds`() {
        val dir = tmp.newFolder("sessions")
        val root = tmp.newFolder("ws")
        File(root, "figures").mkdirs()
        File(root, "figures/a.png").writeBytes(byteArrayOf(1, 2, 3))
        File(root, "figures/a.figure.json").writeText("{\"kind\":\"mindmap\"}", Charsets.UTF_8)
        val session = ChatSession(
            id = "fig",
            title = "图示会话",
            messages = listOf(
                ChatMessage(
                    role = "assistant",
                    content = "见图",
                    figures = listOf(FigureRef("figures/a.figure.json", "figures/a.png", "图"))
                )
            ),
            updatedAt = 1_700_000_000_000L
        )
        assertTrue(SessionLog.writeFull(File(dir, "fig.jsonl"), session))

        val json = export(dir, root).getValue("fig")
        val files = json.getJSONArray("files")
        val byPath = LinkedHashMap<String, JSONObject>()
        for (i in 0 until files.length()) {
            val item = files.getJSONObject(i)
            byPath[item.getString("path")] = item
        }
        val png = byPath.getValue("figures/a.png")
        val source = byPath.getValue("figures/a.figure.json")
        assertTrue(png.getBoolean("exists"))
        assertTrue(source.getBoolean("exists"))
        assertEquals(3L, png.getLong("bytes"))
        assertEquals(listOf("figureImage"), png.getJSONArray("refs").let { arr ->
            (0 until arr.length()).map { arr.getString(it) }
        })
        assertEquals(listOf("figureSource"), source.getJSONArray("refs").let { arr ->
            (0 until arr.length()).map { arr.getString(it) }
        })
        assertEquals(0, json.getInt("missingFiles"))
    }

    @Test
    fun `missing figure files are reported as missing`() {
        val dir = tmp.newFolder("sessions2")
        val root = tmp.newFolder("ws2")
        val session = ChatSession(
            id = "gone",
            title = "缺件",
            messages = listOf(
                ChatMessage(
                    role = "assistant",
                    content = "见图",
                    figures = listOf(FigureRef("figures/gone.figure.json", "figures/gone.png"))
                )
            ),
            updatedAt = 1_700_000_000_000L
        )
        assertTrue(SessionLog.writeFull(File(dir, "gone.jsonl"), session))
        val json = export(dir, root).getValue("gone")
        assertEquals(2, json.getInt("missingFiles"))
    }
}
