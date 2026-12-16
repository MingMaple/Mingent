package com.zmf.agent.core.store

import com.zmf.agent.core.model.ChatMessage
import com.zmf.agent.core.model.ORIGIN_JOB
import com.zmf.agent.core.model.ORIGIN_SCHEDULE
import com.zmf.agent.core.model.ProducedArtifact
import com.zmf.agent.core.model.ToolCall
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 会话清单索引的判据（只读导出）：
 *
 * 1. 轮次三口径——`rounds` 取「会话字段」与「countsAsRound 条数」的较大值（界面状态行同口径），
 *    系统代发的 user 消息不计轮；
 * 2. 文件/图片引用——同一路径被多处引用合成一条，能判存在与字节数，缺件要标出来；
 * 3. 只读——损坏文件不许被搬进 `.corrupt/`，尾部半帧不许被截断，文件长度必须原样；
 * 4. 分组——每工作区的「抽屉可见数」与 `AppDrawer` 同判据，`expandButton` 判「展开其余」是否出现。
 */
class SessionInventoryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun session(
        id: String,
        messages: List<ChatMessage>,
        turns: Int = 0,
        title: String = "会话 $id",
        workspaceId: String? = null,
        listed: Boolean = true,
        archived: Boolean = false,
        blank: Boolean = false
    ) = ChatSession(
        id = id,
        title = title,
        messages = messages,
        updatedAt = 1_700_000_000_000L,
        workspaceId = workspaceId,
        turns = turns,
        listed = listed,
        archived = archived,
        blank = blank
    )

    /** 跑一次导出：只给会话目录、一个工作区根与两个工作区。 */
    private fun export(
        sessionsDir: File,
        root: File?,
        archivedFilter: String = "HIDE",
        workspaces: List<SessionInventory.WorkspaceRef> = listOf(
            SessionInventory.WorkspaceRef("w1", "默认工作区", "default"),
            SessionInventory.WorkspaceRef("w2", "第二工作区", "default")
        ),
        now: Long = 1_800_000_000_000L
    ): SessionInventory.Result = SessionInventory.build(
        SessionInventory.Options(
            sessionsDir = sessionsDir,
            storages = listOf(SessionInventory.StorageRoot("default", root)),
            workspaces = workspaces,
            archivedFilter = archivedFilter,
            ledgerRounds = 7,
            now = now
        )
    )

    private fun sessionsOf(result: SessionInventory.Result): Map<String, JSONObject> {
        val array = result.json.getJSONArray("sessions")
        val out = LinkedHashMap<String, JSONObject>()
        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            out[obj.getString("id")] = obj
        }
        return out
    }

    // ------------------------------------------------------------ 轮次

    /**
     * `rounds` = max(会话字段, countsAsRound 条数)；系统代发的 user 消息不算一轮，定时唤醒算。
     *
     * 会话字段比正文大时取字段：进程被杀漏记的是字段，正文条数已经算全，两者取大与
     * `ContextState.resolveRounds(indexed, field, window)` 一致。
     */
    @Test
    fun roundsTakeMaxOfFieldAndCountsAsRound() {
        val dir = tmp.newFolder("sessions")
        val plain = listOf(
            ChatMessage(role = "user", content = "一", createdAt = 10L),
            ChatMessage(role = "assistant", content = "答一", createdAt = 11L),
            ChatMessage(role = "user", content = "二", createdAt = 12L),
            ChatMessage(role = "assistant", content = "答二", createdAt = 13L)
        )
        assertTrue(SessionLog.writeFull(File(dir, "a.jsonl"), session("a", plain, turns = 5)))

        val withProgrammatic = listOf(
            ChatMessage(role = "user", content = "问", createdAt = 20L),
            ChatMessage(role = "assistant", content = "答", createdAt = 21L),
            ChatMessage(
                role = "user", content = "后台结算", createdAt = 22L,
                programmatic = true, origin = ORIGIN_JOB
            ),
            ChatMessage(
                role = "user", content = "定时唤醒", createdAt = 23L,
                programmatic = true, origin = ORIGIN_SCHEDULE
            )
        )
        assertTrue(SessionLog.writeFull(File(dir, "b.jsonl"), session("b", withProgrammatic, turns = 0)))

        val result = export(dir, tmp.newFolder("ws"))
        val sessions = sessionsOf(result)

        val a = sessions.getValue("a")
        assertEquals(5, a.getInt("roundsField"))
        assertEquals(2, a.getInt("roundsCountsAsRound"))
        assertEquals("字段更大时取字段", 5, a.getInt("rounds"))
        assertEquals(4, a.getInt("messages"))

        val b = sessions.getValue("b")
        assertEquals("真人 + 定时唤醒各算一轮，后台结算不算", 2, b.getInt("roundsCountsAsRound"))
        assertEquals("两条 user 都计入 role 分布", 3, b.getInt("userRoleMessages"))
        assertEquals(2, b.getInt("rounds"))
        assertEquals(3, b.getJSONObject("roles").getInt("user"))
        assertEquals(1, b.getJSONObject("roles").getInt("assistant"))

        assertEquals(7, result.json.getJSONObject("totals").getInt("rounds"))
        assertEquals(7, result.json.getJSONObject("totals").getInt("ledgerRounds"))
    }

    // ------------------------------------------------------------ 文件与图片

    /** 图片、present 产物、工具参数三条引用都收进来；同路径合成一条，缺件单独计数。 */
    @Test
    fun filesAreCollectedFromImagesPresentAndToolArgs() {
        val dir = tmp.newFolder("sessions")
        val root = tmp.newFolder("ws")
        File(root, "uploads").mkdirs()
        val image = File(root, "uploads/run.png")
        image.writeBytes(ByteArray(12) { 7 })
        val present = File(root, "out/report.pdf")
        present.parentFile?.mkdirs()
        present.writeBytes(ByteArray(5) { 1 })

        val messages = listOf(
            ChatMessage(role = "user", content = "看图", createdAt = 30L, images = listOf("uploads/run.png")),
            ChatMessage(
                role = "assistant", content = "", createdAt = 31L,
                toolCalls = listOf(
                    ToolCall("c1", "read_file", "{\"file_path\":\"uploads/run.png\"}"),
                    ToolCall("c2", "write_file", "{\"file_path\":\"out/report.pdf\",\"content\":\"x\"}"),
                    ToolCall("c3", "read_file", "{\"file_path\":\"out/missing.txt\"}")
                )
            ),
            ChatMessage(
                role = "user", content = "", createdAt = 32L,
                produced = listOf(ProducedArtifact("out/report.pdf", "pdf", "present"))
            )
        )
        assertTrue(SessionLog.writeFull(File(dir, "c.jsonl"), session("c", messages)))

        val result = export(dir, root)
        val c = sessionsOf(result).getValue("c")
        val files = c.getJSONArray("files")
        assertEquals("三个不同路径", 3, files.length())

        val byPath = LinkedHashMap<String, JSONObject>()
        for (i in 0 until files.length()) {
            val obj = files.getJSONObject(i)
            byPath[obj.getString("path")] = obj
        }

        val img = byPath.getValue("uploads/run.png")
        assertTrue(img.getBoolean("exists"))
        assertTrue(img.getBoolean("resolved"))
        assertEquals(12L, img.getLong("bytes"))
        assertEquals("image", img.getString("kind"))
        assertEquals("图片与工具参数都指向它", 2, img.getJSONArray("refs").length())

        val pdf = byPath.getValue("out/report.pdf")
        assertTrue(pdf.getBoolean("exists"))
        assertEquals(5L, pdf.getLong("bytes"))

        val missing = byPath.getValue("out/missing.txt")
        assertFalse(missing.getBoolean("exists"))
        assertTrue(missing.getBoolean("resolved"))

        assertEquals(1, c.getInt("missingFiles"))
        assertEquals("只数存在的图片", 1, c.getInt("images"))
        assertEquals(1, result.json.getJSONObject("totals").getInt("missingFiles"))
    }

    /** 存储单元是 SAF 授权树（根为 null）时，判不了存在性——必须如实标 `resolved=false`，不能报缺件。 */
    @Test
    fun unresolvedRootMarksResolvedFalse() {
        val dir = tmp.newFolder("sessions")
        val messages = listOf(
            ChatMessage(role = "user", content = "看图", createdAt = 40L, images = listOf("uploads/a.jpg"))
        )
        assertTrue(SessionLog.writeFull(File(dir, "d.jsonl"), session("d", messages)))

        val result = export(dir, null)
        val d = sessionsOf(result).getValue("d")
        val ref = d.getJSONArray("files").getJSONObject(0)
        assertFalse(ref.getBoolean("resolved"))
        assertFalse(ref.getBoolean("exists"))
        assertEquals("判不了存在性就不算缺件", 0, d.getInt("missingFiles"))
    }

    // ------------------------------------------------------------ 只读

    /** 尾部半帧：只读读取不解压出错，也**绝不许截断**文件；损坏文件不许被搬走。 */
    @Test
    fun readOnlyNeverRepairsDisk() {
        val dir = tmp.newFolder("sessions")
        val good = File(dir, "e.jsonl")
        assertTrue(
            SessionLog.writeFull(
                good,
                session("e", listOf(ChatMessage(role = "user", content = "在", createdAt = 50L)))
            )
        )
        val intact = good.length()
        // 追加半帧：8 字节帧头声明一个远超剩余字节的长度
        good.appendBytes(byteArrayOf(0x10, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x02))
        val damagedLength = good.length()
        assertTrue(damagedLength > intact)

        val corrupt = File(dir, "f.jsonl")
        corrupt.writeBytes(ByteArray(20) { 9 })

        val result = export(dir, tmp.newFolder("ws"))
        assertEquals("半帧不截断", damagedLength, good.length())
        assertTrue("损坏文件仍在原处", corrupt.isFile)
        assertFalse("不许建 .corrupt 目录", File(dir, ".corrupt").exists())
        assertTrue(result.summary.damaged >= 1)

        val sessions = sessionsOf(result)
        assertTrue("前半截有效内容照样读出来", sessions.containsKey("e"))
        assertEquals(1, sessions.getValue("e").getInt("messages"))
        assertEquals(1, result.json.getJSONObject("totals").getInt("damaged"))
    }

    /** 正常路径下 `read()` 的修复行为不受影响（默认参数仍会截尾）。 */
    @Test
    fun defaultReadStillRepairs() {
        val dir = tmp.newFolder("sessions")
        val file = File(dir, "g.jsonl")
        assertTrue(
            SessionLog.writeFull(
                file,
                session("g", listOf(ChatMessage(role = "user", content = "在", createdAt = 60L)))
            )
        )
        val intact = file.length()
        file.appendBytes(byteArrayOf(0x10, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x02))
        assertNotNull(SessionLog.read(file))
        assertEquals("默认读取恢复原长度", intact, file.length())
    }

    // ------------------------------------------------------------ 分组

    /** 抽屉可见数 = listed 且未被归档档位滤掉；>5 才出「展开其余」。 */
    @Test
    fun drawerCountsDriveExpandButton() {
        val dir = tmp.newFolder("sessions")
        for (i in 0 until 6) {
            assertTrue(
                SessionLog.writeFull(
                    File(dir, "w1_$i.jsonl"),
                    session(
                        "w1_$i",
                        listOf(ChatMessage(role = "user", content = "问", createdAt = 100L + i)),
                        workspaceId = "w1"
                    )
                )
            )
        }
        assertTrue(
            SessionLog.writeFull(
                File(dir, "w1_hidden.jsonl"),
                session(
                    "w1_hidden",
                    listOf(ChatMessage(role = "user", content = "问", createdAt = 200L)),
                    workspaceId = "w1",
                    listed = false
                )
            )
        )
        assertTrue(
            SessionLog.writeFull(
                File(dir, "w1_archived.jsonl"),
                session(
                    "w1_archived",
                    listOf(ChatMessage(role = "user", content = "问", createdAt = 201L)),
                    workspaceId = "w1",
                    archived = true
                )
            )
        )
        assertTrue(
            SessionLog.writeFull(
                File(dir, "stray.jsonl"),
                session(
                    "stray",
                    listOf(ChatMessage(role = "user", content = "问", createdAt = 300L)),
                    workspaceId = null
                )
            )
        )

        val result = export(dir, tmp.newFolder("ws"))
        val spaces = result.json.getJSONArray("workspaces")
        val byName = LinkedHashMap<String, JSONObject>()
        for (i in 0 until spaces.length()) {
            val obj = spaces.getJSONObject(i)
            byName[obj.getString("name")] = obj
        }

        val w1 = byName.getValue("默认工作区")
        assertEquals("8 条全在 w1", 8, w1.getInt("sessions"))
        assertEquals("未列出与已归档(hide)都不进抽屉", 6, w1.getInt("drawerSessions"))
        assertTrue("6 > 5 才出现「展开其余」", w1.getBoolean("expandButton"))

        val w2 = byName.getValue("第二工作区")
        assertEquals(0, w2.getInt("drawerSessions"))
        assertFalse(w2.getBoolean("expandButton"))

        assertTrue("未分类单独成组", byName.containsKey("未分类"))
        assertEquals(5, byName.getValue("默认工作区").getInt("drawerPreview"))

        // 归档档位切到 ONLY 时，抽屉只看已归档
        val only = export(dir, tmp.newFolder("ws_only"), archivedFilter = "ONLY")
        val onlySpaces = only.json.getJSONArray("workspaces")
        val onlyW1 = (0 until onlySpaces.length())
            .map { onlySpaces.getJSONObject(it) }
            .first { it.getString("name") == "默认工作区" }
        assertEquals(1, onlyW1.getInt("drawerSessions"))
        assertFalse(onlyW1.getBoolean("expandButton"))
    }

    /** 未唤醒会话不占 5 条水位：5 条已唤醒加 1 条未唤醒显示 6 条，且不出现「展开其余」。 */
    @Test
    fun unawakenedSessionDoesNotCountTowardWatermark() {
        val dir = tmp.newFolder("sessions")
        for (i in 0 until 5) {
            assertTrue(
                SessionLog.writeFull(
                    File(dir, "w1_$i.jsonl"),
                    session(
                        "w1_$i",
                        listOf(ChatMessage(role = "user", content = "问", createdAt = 100L + i)),
                        workspaceId = "w1"
                    )
                )
            )
        }
        assertTrue(
            SessionLog.writeFull(
                File(dir, "w1_blank.jsonl"),
                session("w1_blank", emptyList(), workspaceId = "w1", blank = true)
            )
        )

        val result = export(dir, tmp.newFolder("ws"))
        val spaces = result.json.getJSONArray("workspaces")
        val w1 = (0 until spaces.length())
            .map { spaces.getJSONObject(it) }
            .first { it.getString("name") == "默认工作区" }

        assertEquals("6 条都进入抽屉可见计数", 6, w1.getInt("drawerSessions"))
        assertEquals("5 条已唤醒加 1 条未唤醒，默认显示 6 条", 6, w1.getInt("drawerPreview"))
        assertFalse("默认水位没有隐藏的已唤醒会话", w1.getBoolean("expandButton"))
    }

    // ------------------------------------------------------------ 落盘

    /** `write` 落一份可解析的 JSON，schema 与现场统计齐全。 */
    @Test
    fun writeProducesParsableJson() {
        val dir = tmp.newFolder("sessions")
        assertTrue(
            SessionLog.writeFull(
                File(dir, "h.jsonl"),
                session("h", listOf(ChatMessage(role = "user", content = "在", createdAt = 70L)))
            )
        )
        val out = File(tmp.newFolder("out"), "session_inventory.json")
        val result = SessionInventory.write(
            SessionInventory.Options(
                sessionsDir = dir,
                storages = listOf(SessionInventory.StorageRoot("default", tmp.newFolder("ws2"))),
                workspaces = listOf(SessionInventory.WorkspaceRef("w1", "默认工作区", "default")),
                app = SessionInventory.AppMeta("1.3.10-dev", 606, "coexist", false),
                now = 1_800_000_000_000L
            ),
            out
        )
        assertTrue(out.isFile)
        val parsed = JSONObject(out.readText(Charsets.UTF_8))
        assertEquals(SessionInventory.SCHEMA, parsed.getInt("schema"))
        assertEquals(1, parsed.getJSONObject("totals").getInt("sessions"))
        assertEquals("coexist", parsed.getJSONObject("app").getString("buildType"))
        assertEquals(1, result.summary.sessions)
        assertEquals("这条会话没有任何文件引用", 0, result.summary.files)
        assertTrue(parsed.has("damagedFiles"))
        // 写完不留 .tmp
        assertFalse(File(out.parentFile, out.name + ".tmp").exists())
    }
}
