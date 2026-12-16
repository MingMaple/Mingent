package com.zmf.agent.core.store

import org.junit.Assert.assertEquals
import org.junit.Test

/** 主会话读取在折叠前按摘要白名单筛文件，隐藏子会话不进入正文加载。 */
class SessionStoreLazyLoadTest {

    @Test
    fun `only main session files are selected for folding`() {
        val names = listOf("main-a.jsonl", "main-b.jsonl", "child-c.jsonl", "notes.txt")
        assertEquals(
            listOf("main-a.jsonl", "main-b.jsonl"),
            SessionStore.mainSessionFileNames(names, setOf("main-a", "main-b"))
        )
    }

    @Test
    fun `files outside the main whitelist are filtered out`() {
        assertEquals(
            emptyList<String>(),
            SessionStore.mainSessionFileNames(listOf("child-c.jsonl", "bad.json"), setOf("main-a"))
        )
    }
}
