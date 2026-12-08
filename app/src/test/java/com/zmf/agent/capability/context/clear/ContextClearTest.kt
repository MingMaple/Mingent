package com.zmf.agent.capability.context.clear

import com.zmf.agent.core.model.ChatMessage
import com.zmf.agent.core.store.ChatSession
import com.zmf.agent.core.store.ContextArchiveStore
import com.zmf.agent.core.store.ContextFlowDraft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 清空的语义与失败边界：只清助手侧，正文一条不删。
 *
 * 断言的焦点是四件会毁数据的事：
 * 1. **正文不动**：条数不变，`summaryUpTo` 覆盖到清空这一刻的全部正文；
 * 2. **失败一律不清空**：交接件写不成时，摘要、计数、正文逐条不动；
 * 3. **检索产物清干净、交接件保留**：流水两代与胶囊消失，`handover/<id>.md` 还在；
 * 4. **事件只有一条**：成功 note 以「预期未命中」收尾，失败 note 带固定前缀。
 */
class ContextClearTest {

    private val id = "42"

    private fun newRoot(): File = Files.createTempDirectory("ctx-clear").toFile()

    private fun messages(): List<ChatMessage> = listOf(
        ChatMessage(role = "user", content = "把同步改成增量"),
        ChatMessage(role = "assistant", content = "方案：先落盘再换口径"),
        ChatMessage(role = "user", content = "按这个做")
    )

    private fun session(): ChatSession = ChatSession(
        id = id,
        title = "增量同步",
        messages = messages(),
        contextSummary = "旧摘要：目标是把同步改成增量",
        summaryUpTo = 2,
        lastSummaryAt = 1_700_000_000_000L,
        compactionCount = 6,
        notifiedTier = "hard",
        compactOpen = true,
        turns = 3,
        workspaceId = "w1",
        storageId = "s1"
    )

    /** 摆好清空前的检索产物：一条流水、一份胶囊。 */
    private fun seedProducts(root: File) {
        ContextArchiveStore.appendTo(
            root,
            id,
            ContextFlowDraft(at = 1L, kind = "compress", from = 0, to = 2, chars = 40, note = "第 1 次压缩")
        )
        assertTrue(ContextArchiveStore.writeCapsuleTo(root, id, "# 胶囊\n## 下一步\n继续做增量同步", 1L))
    }

    private fun eventFile(root: File): File = File(File(root, "events"), id + ".jsonl")
    private fun capsuleFile(root: File): File = File(File(root, "capsule"), id + ".md")
    private fun handoverFile(root: File): File = File(File(root, "handover"), id + ".md")

    private class Recorder {
        val reports = ArrayList<ClearReport>()
        var persistCalls = 0
        var persisted: ChatSession? = null
        var productsGoneAtPersist = false
        var handoverThereAtPersist = false

        fun env(root: File) = ClearEnv(root = root) { session ->
            persistCalls++
            persisted = session
            productsGoneAtPersist =
                !File(File(root, "events"), session.id + ".jsonl").exists() &&
                    !File(File(root, "capsule"), session.id + ".md").exists()
            handoverThereAtPersist = File(File(root, "handover"), session.id + ".md").isFile
            true
        }
    }

    @Test
    fun `clear keeps every message and folds the handover into the summary`() {
        val root = newRoot()
        seedProducts(root)
        val recorder = Recorder()
        val at = 1_800_000_000_000L

        val result = ContextClear.clear(
            recorder.env(root),
            ClearInput(session(), messages(), ClearTrigger.ASSISTANT_TOOL, at)
        ) { recorder.reports.add(it) }

        assertTrue(result is ClearResult.Done)
        val done = result as ClearResult.Done
        // 正文一条不删
        assertEquals(3, done.session.messages.size)
        assertEquals(3, done.coveredMessages)
        // 覆盖到「清空这一刻的全部正文」，仍走 summaryUpTo > 0 的普通口径
        assertEquals(3, done.session.summaryUpTo)
        assertEquals(at, done.session.lastSummaryAt)
        assertEquals(0, done.session.compactionCount)
        assertEquals("", done.session.notifiedTier)
        assertFalse(done.session.compactOpen)
        assertEquals(at, done.session.lastClearAt)
        // 交接件正文回填进摘要：六节标题一个不少，否则清空后助手读不到任何上下文
        listOf("一、目标", "二、已定方案", "三、下一步", "四、易错点", "五、必须遵守的约束", "六、关键路径")
            .forEach { assertTrue("交接件缺「$it」", done.session.contextSummary.contains(it)) }
        assertTrue(handoverFile(root).isFile)
        assertEquals(1, recorder.reports.size)
        assertTrue(recorder.reports[0].ok)
        assertEquals(3, recorder.reports[0].affected)
        assertTrue(recorder.reports[0].note.contains(ContextClear.CACHE_NOTE))
    }

    @Test
    fun `retrieval products are cleared before the fields are persisted`() {
        val root = newRoot()
        seedProducts(root)
        val recorder = Recorder()

        ContextClear.clear(
            recorder.env(root),
            ClearInput(session(), messages(), ClearTrigger.ASSISTANT_TOOL, 1_800_000_000_000L)
        ) { recorder.reports.add(it) }

        assertEquals(1, recorder.persistCalls)
        assertTrue("落盘时流水与胶囊应已清掉", recorder.productsGoneAtPersist)
        assertTrue("落盘时交接件必须已在盘上", recorder.handoverThereAtPersist)
        assertFalse(eventFile(root).exists())
        assertFalse(capsuleFile(root).exists())
    }

    @Test
    fun `covered total may exceed the loaded body`() {
        // 窗口化之后正文只载入了一部分，覆盖条数由索引给出：写进 summaryUpTo 的必须是总量
        val root = newRoot()
        val recorder = Recorder()

        val result = ContextClear.clear(
            recorder.env(root),
            ClearInput(session(), messages(), ClearTrigger.ASSISTANT_TOOL, 1L, total = 9)
        ) { recorder.reports.add(it) }

        assertEquals(9, (result as ClearResult.Done).session.summaryUpTo)
        // 快照本身不被改写
        assertEquals(3, result.session.messages.size)
    }

    @Test
    fun `handover failure leaves summary and counters untouched`() {
        val root = newRoot()
        seedProducts(root)
        // 让 handover 目录位置被一个普通文件占住：mkdirs 失败、临时文件写不进去
        File(root, "handover").writeText("not a dir")
        val recorder = Recorder()

        val result = ContextClear.clear(
            recorder.env(root),
            ClearInput(session(), messages(), ClearTrigger.ASSISTANT_TOOL, 1_800_000_000_000L)
        ) { recorder.reports.add(it) }

        assertTrue(result is ClearResult.Failed)
        assertEquals(ClearCode.E_HANDOVER, (result as ClearResult.Failed).code)
        assertEquals(0, recorder.persistCalls)
        val report = recorder.reports.single()
        assertFalse(report.ok)
        assertTrue(report.note.startsWith(ContextClear.FAIL_PREFIX))
        // 检索产物一条没动：失败不产生任何副作用
        assertTrue(eventFile(root).isFile)
        assertTrue(capsuleFile(root).isFile)
    }

    @Test
    fun `empty body is a no-op`() {
        val root = newRoot()
        val recorder = Recorder()

        val result = ContextClear.clear(
            recorder.env(root),
            ClearInput(session().copy(messages = emptyList()), emptyList(), ClearTrigger.ASSISTANT_TOOL, 1L)
        ) { recorder.reports.add(it) }

        assertTrue(result is ClearResult.Nothing)
        assertEquals(0, recorder.persistCalls)
        assertTrue(recorder.reports.isEmpty())
        assertFalse(handoverFile(root).exists())
    }

    @Test
    fun `assistant reason lands in the event note and the handover header`() {
        val root = newRoot()
        seedProducts(root)
        val recorder = Recorder()

        val result = ContextClear.clear(
            recorder.env(root),
            ClearInput(
                session(), messages(), ClearTrigger.ASSISTANT_TOOL, 1_800_000_000_000L,
                reason = "本批已验收，切下一批"
            )
        ) { recorder.reports.add(it) }

        assertTrue(result is ClearResult.Done)
        assertTrue("note 缺理由", recorder.reports[0].note.contains("（理由：本批已验收，切下一批）"))
        // 交接件抬头同口径：事后打开交接件就能看到为什么清
        val handover = (result as ClearResult.Done).handoverText
        assertTrue(handover.contains("- 触发：助手执行（理由：本批已验收，切下一批）"))
        // 理由为空时不留下空括号
        assertFalse(ContextClear.clearNote(id).contains("理由"))
    }

    @Test
    fun `second clear overwrites the handover and keeps a bak`() {
        val root = newRoot()
        val at = 1_800_000_000_000L
        ContextClear.clear(
            Recorder().env(root),
            ClearInput(session(), messages(), ClearTrigger.ASSISTANT_TOOL, at)
        ) { }
        val first = handoverFile(root).readText()

        ContextClear.clear(
            Recorder().env(root),
            ClearInput(session().copy(contextSummary = "第二版摘要"), messages(), ClearTrigger.ASSISTANT_TOOL, at + 1000L)
        ) { }

        assertTrue(handoverFile(root).isFile)
        assertTrue(File(handoverFile(root).absolutePath + ContextArchiveStore.HANDOVER_BAK_SUFFIX).isFile)
        assertTrue(first.isNotEmpty())
    }
}
