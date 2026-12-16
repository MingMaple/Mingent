package com.zmf.agent.capability.loop

import com.zmf.agent.capability.prompt.AgentInstructions
import com.zmf.agent.capability.prompt.PromptBuilder
import com.zmf.agent.core.model.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * 请求装配的字节稳定性：同一份历史配不同的尾部，历史段必须逐字节相同。
 *
 * 断言打在 [RequestAssembly.buildRequestMessages] 上——这是 [AgentLoop] 真正发出去的消息序列的
 * 唯一拼装点。`PromptStabilityTest` 只覆盖 `PromptBuilder` 的两个纯函数，验证不到
 * 「检查点插在哪、快照跟在谁后面、朗读口径行放在哪」，因此另开本测试。
 *
 * 覆盖四条不变量：
 * 1. 只有尾部快照变化时，「快照之前」的部分逐字节相同（有检查点、无检查点两种情形）；
 * 2. 快照的位置固定在**所属 user 消息之后**，不是列表末尾；
 * 3. 朗读口径（`ttsNotice`）展开为紧跟所属 user 的 system 消息；没有口径时不产生任何附加条；
 * 4. 换检查点正文只改那一条，其位置与前缀不动，其后的序列不变。
 */
class RequestAssemblyTest {

    private val system = "稳定层：身份 / 环境 / 权限事实"

    private val instructions = AgentInstructions.Payload(
        text = "一律用中文回答",
        displayPath = "AGENTS.md",
        hash = "hash-1"
    )

    private fun user(
        content: String,
        snapshot: String = "",
        ttsNotice: String = ""
    ) = ChatMessage(
        role = "user",
        content = content,
        runtimeSnapshot = snapshot,
        ttsNotice = ttsNotice
    )

    private fun assistant(content: String) = ChatMessage(role = "assistant", content = content)

    /** 两轮之间只多了一条新 user：这是真实的「相邻两轮」形状。 */
    private val history = listOf(
        user("第一问"),
        assistant("第一答"),
        user("第二问")
    )

    /** 把消息序列压成一个可逐字节比较的串；角色与正文都要比，只看正文会漏掉角色漂移。 */
    private fun seq(messages: List<ChatMessage>): String =
        messages.joinToString("\u0000") { it.role + "\u0001" + it.content }

    private fun snapshot(text: String) = PromptBuilder.SNAPSHOT_MARKER + "（以此为准）：" + text

    @Test
    fun `history segment stays byte identical when only the tail snapshot changes`() {
        val a = RequestAssembly.buildRequestMessages(
            system, instructions, "旧的摘要正文", history, snapshot("A"), null
        )
        val b = RequestAssembly.buildRequestMessages(
            system, instructions, "旧的摘要正文", history, snapshot("B"), null
        )
        assertEquals(a.size, b.size)
        // 除末尾那条追加快照外，全部逐字节相同：前缀缓存可完整复用
        assertEquals(seq(a.dropLast(1)), seq(b.dropLast(1)))
        assertEquals(snapshot("A"), a.last().content)
        assertEquals(snapshot("B"), b.last().content)
        assertNotEquals(a.last().content, b.last().content)
    }

    /** 无检查点的情形同样要成立：阶段 3 清空会把检查点拿掉，这条基线不能随之失效。 */
    @Test
    fun `history segment stays byte identical without a checkpoint`() {
        val a = RequestAssembly.buildRequestMessages(
            system, instructions, null, history, snapshot("A"), null
        )
        val b = RequestAssembly.buildRequestMessages(
            system, instructions, null, history, snapshot("B"), null
        )
        assertEquals(a.size, b.size)
        assertEquals(seq(a.dropLast(1)), seq(b.dropLast(1)))
        assertNotEquals(a.last().content, b.last().content)
        // 无检查点时不得凭空出现一条检查点消息
        assertEquals(false, a.any { it.content.contains(PromptBuilder.CHECKPOINT_OPEN) })
    }

    @Test
    fun `tail snapshot never reorders the history before it`() {
        val noTail = RequestAssembly.buildRequestMessages(
            system, instructions, "摘要", history, null, null
        )
        val withTail = RequestAssembly.buildRequestMessages(
            system, instructions, "摘要", history, snapshot("X"), null
        )
        // 加尾巴只追加一条，前面的序列一字不动
        assertEquals(noTail.size + 1, withTail.size)
        assertEquals(seq(noTail), seq(withTail.dropLast(1)))
    }

    @Test
    fun `runtime snapshot stays right after its owning user message`() {
        val mounted = listOf(
            user("第一问", snapshot = snapshot("已挂载")),
            assistant("第一答"),
            user("第二问")
        )
        val built = RequestAssembly.buildRequestMessages(system, null, null, mounted, null, null)
        // system → 第一问 → 快照 → 第一答 → 第二问
        assertEquals(5, built.size)
        assertEquals("system", built[0].role)
        assertEquals("第一问", built[1].content)
        assertEquals(snapshot("已挂载"), built[2].content)
        assertEquals("user", built[2].role)
        assertEquals("第一答", built[3].content)
        assertEquals("第二问", built[4].content)
    }

    @Test
    fun `trailing appended snapshot goes to the end and not before history`() {
        val built = RequestAssembly.buildRequestMessages(
            system, null, null, history, snapshot("末尾"), null
        )
        assertEquals(snapshot("末尾"), built.last().content)
        assertEquals("第二问", built[built.size - 2].content)
    }

    /** 旧格式快照（不带新抬头）一律跳过：拼回请求等于把过期状态重新喂给模型。 */
    @Test
    fun `legacy snapshot text is not expanded`() {
        val legacy = listOf(user("第一问", snapshot = "本轮状态（旧格式）：权限档 完全"))
        val built = RequestAssembly.buildRequestMessages(system, null, null, legacy, null, null)
        assertEquals(2, built.size)
        assertEquals("第一问", built[1].content)
    }

    @Test
    fun `tts notice expands as a system message right after its owning user message`() {
        val opened = listOf(
            user("开始朗读", ttsNotice = "当前写作口径：朗读友好。"),
            assistant("好")
        )
        val built = RequestAssembly.buildRequestMessages(system, null, null, opened, null, null)
        // system → 提示所属 user → 提示 system → 回复
        assertEquals(4, built.size)
        assertEquals("system", built[2].role)
        assertEquals("当前写作口径：朗读友好。", built[2].content)
        assertEquals("好", built[3].content)
        assertEquals(1, built.count { it.content.startsWith("当前写作口径") })
    }

    @Test
    fun `tts notice precedes the snapshot of the same user message`() {
        val both = listOf(user("开始朗读", snapshot = snapshot("首次"), ttsNotice = "当前写作口径：普通书面语。"))
        val built = RequestAssembly.buildRequestMessages(system, null, null, both, null, null)
        // system → user → 提示 system → snapshot user
        assertEquals(4, built.size)
        assertEquals("system", built[2].role)
        assertEquals("当前写作口径：普通书面语。", built[2].content)
        assertEquals(snapshot("首次"), built[3].content)
    }

    @Test
    fun `changing the checkpoint keeps its position and everything after it`() {
        val a = RequestAssembly.buildRequestMessages(
            system, instructions, "摘要旧", history, snapshot("A"), null
        )
        val b = RequestAssembly.buildRequestMessages(
            system, instructions, "摘要新", history, snapshot("A"), null
        )
        val idxA = a.indexOfFirst { it.content.contains(PromptBuilder.CHECKPOINT_OPEN) }
        val idxB = b.indexOfFirst { it.content.contains(PromptBuilder.CHECKPOINT_OPEN) }
        // 位置固定在 system 与工作区指令之后
        assertEquals(2, idxA)
        assertEquals(idxA, idxB)
        assertEquals(seq(a.take(idxA)), seq(b.take(idxA)))
        assertNotEquals(a[idxA].content, b[idxA].content)
        assertEquals(seq(a.drop(idxA + 1)), seq(b.drop(idxA + 1)))
    }

    /**
     * 清空后的第一次请求：检查点就是交接件，正文只剩本轮新追加的那一条 user。
     *
     * 断言「只出现一次」是必须的：交接件若被重复拼进请求，既白付一份 token，
     * 也会让模型以为同一段交接发生了两次。
     */
    @Test
    fun `handover checkpoint appears once and only the new user message follows`() {
        val handover = "# 交接件 · 增量同步\n## 一、目标\n把同步改成增量"
        val only = listOf(user("按这个做"))
        val built = RequestAssembly.buildRequestMessages(
            system, null, handover, only, null, null
        )

        assertEquals(3, built.size)
        assertEquals(1, built.count { it.content.contains("交接件") })
        // 检查点紧跟 system，正文只有那一条 user
        assertEquals(1, built.indexOfFirst { it.content.contains("交接件") })
        assertEquals(listOf("按这个做"), built.drop(2).map { it.content })
    }

    @Test
    fun `appended system inserts before the trailing snapshot`() {        val built = RequestAssembly.buildRequestMessages(
            system, null, null, history, snapshot("X"), "新的稳定层"
        )
        // 请求仍以 user 收尾，追加的 system 落在快照之前
        assertEquals("user", built.last().role)
        assertEquals(snapshot("X"), built.last().content)
        assertEquals("新的稳定层", built[built.size - 2].content)
        assertEquals("system", built[built.size - 2].role)
    }

    @Test
    fun `no appended system still ends with the snapshot`() {
        val built = RequestAssembly.buildRequestMessages(
            system, null, null, history, snapshot("X"), null
        )
        assertEquals(snapshot("X"), built.last().content)
        assertEquals(1, built.count { it.role == "system" })
    }

    /**
     * 摘要前缀与主请求从 system 到待压区间末尾必须逐字节一致：
     * 朗读口径展开（ttsNotice）与运行时快照都走同一套装配规则，不能各拼一份。
     */
    @Test
    fun `summary prefix expands tts notice and snapshot like the main request`() {
        val range = listOf(
            user("开始朗读", snapshot = snapshot("本轮"), ttsNotice = "当前写作口径：朗读友好。"),
            assistant("好")
        )
        val prefix = RequestAssembly.buildSummaryPrefix(
            system = system,
            instructions = instructions,
            previousSummary = "旧摘要",
            rangeView = range
        )
        // system → 指令 → 检查点 → 开始朗读 → 朗读提示 → 快照 → 好
        assertEquals(7, prefix.size)
        assertEquals("system", prefix[0].role)
        assertEquals("当前写作口径：朗读友好。", prefix[4].content)
        assertEquals("system", prefix[4].role)
        assertEquals(snapshot("本轮"), prefix[5].content)
        assertEquals("好", prefix[6].content)
    }

    @Test
    fun `summary prefix is byte identical to the main request head`() {
        val range = listOf(
            user("开始朗读", ttsNotice = "当前写作口径：普通书面语。"),
            assistant("收到")
        )
        val main = RequestAssembly.buildRequestMessages(
            system, instructions, "旧摘要", range, snapshot("尾部"), "新稳定层"
        )
        val prefix = RequestAssembly.buildSummaryPrefix(system, instructions, "旧摘要", range)
        assertEquals(seq(prefix), seq(main.take(prefix.size)))
    }
}
