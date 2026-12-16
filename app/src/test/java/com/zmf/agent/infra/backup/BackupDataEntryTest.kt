package com.zmf.agent.infra.backup

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 备份导入的数据段白名单。
 *
 * 缺陷背景：导入此前只校验「`.json` 后缀且不含 `/`」，任何 `data/<任意名>.json` 都会被写进
 * appdata。导出侧本来只枚举白名单，导入侧不比对等于给了一个「用备份包写应用数据」的入口。
 */
class BackupDataEntryTest {

    /** 白名单内的条目：导出侧会写、导入侧必须认。 */
    @Test
    fun whitelistedEntriesAreAccepted() {
        listOf(
            "sessions.json", "workspaces.json", "drafts.json", "queues.json", "stats.json",
            "schedules.json", "mcp.json", "goals.json", "plans.json", "todos.json",
            "context_events.json", "subagents.json"
        ).forEach { name ->
            assertTrue("应接受：" + name, BackupArchive.dataEntryAllowed(name))
        }
    }

    /** 白名单外：会话索引、任意新名字、非 JSON 一律拒绝。 */
    @Test
    fun unknownEntriesAreRejected() {
        listOf(
            "sessions.idx.json",  // 索引可重建，不进备份
            "evil.json",
            "sub/dir.json",
            "todos.json.bak",
            "todos",
            ""
        ).forEach { name ->
            assertFalse("应拒绝：" + name, BackupArchive.dataEntryAllowed(name))
        }
    }
}
