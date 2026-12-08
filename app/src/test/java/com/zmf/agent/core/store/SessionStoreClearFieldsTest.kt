package com.zmf.agent.core.store

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 清空相关会话字段的落盘兼容。
 *
 * 口径与阶段 2 三个字段同款——旧数据缺键读缺省值、缺省值不写键、非缺省值可往返。
 *
 * 另一条职责是**反向守卫**：`handoverAt` 已随语义修正删除（清空改为写 `summaryUpTo = 总条数`）。
 * 旧文件里可能还留着这个键，读的时候忽略、写的时候不得再出现——
 * 它一旦长回来，就说明「摘要是否进请求」又有了第二个开关。
 */
class SessionStoreClearFieldsTest {

    private fun legacyFields(): JSONObject = JSONObject().put("id", "1")

    @Test
    fun `legacy file reads zero`() {
        val session = SessionStore.sessionFromFields(legacyFields(), emptyList())!!
        assertEquals(0L, session.lastClearAt)
    }

    @Test
    fun `fields round trip`() {
        val fields = legacyFields().put("lastClearAt", 1_800_000_000_000L)
        val session = SessionStore.sessionFromFields(fields, emptyList())!!
        assertEquals(1_800_000_000_000L, session.lastClearAt)

        val back = SessionStore.sessionFromFields(SessionStore.sessionFieldsToJson(session), emptyList())!!
        assertEquals(1_800_000_000_000L, back.lastClearAt)
    }

    /** 缺省值不写键：没清空过的会话不因升级多出一个字节。 */
    @Test
    fun `defaults are not written`() {
        val json = SessionStore.sessionFieldsToJson(SessionStore.sessionFromFields(legacyFields(), emptyList())!!)
        assertFalse(json.has("lastClearAt"))
        assertFalse("handoverAt 已删除，不得再写出", json.has("handoverAt"))
    }

    /** 旧文件带着 `handoverAt` 也能读：忽略该键，且重写后它消失。 */
    @Test
    fun `legacy handoverAt is ignored and dropped on rewrite`() {
        val session = SessionStore.sessionFromFields(
            legacyFields()
                .put("handoverAt", 1_800_000_000_000L)
                .put("summaryUpTo", 3)
                .put("contextSummary", "交接件正文"),
            emptyList()
        )!!
        assertEquals(3, session.summaryUpTo)
        assertEquals("交接件正文", session.contextSummary)
        assertFalse(SessionStore.sessionFieldsToJson(session).has("handoverAt"))
    }

    /**
     * 缺省值必须登记在 `DEFAULT_FIELDS`：差分补丁按该表补齐后比较，
     * 漏登记时「清空后归零」永远写不进补丁，重启后旧计数又冒出来。
     */
    @Test
    fun `defaults are registered for diff patches`() {
        assertEquals(0L, SessionStore.DEFAULT_FIELDS["lastClearAt"])
        assertFalse("handoverAt 不该再登记", SessionStore.DEFAULT_FIELDS.containsKey("handoverAt"))
        // 顺手补上的历史遗漏项：有读写却没有登记，导致「缓存写入归零」写不进去
        assertEquals(0, SessionStore.DEFAULT_FIELDS["cacheWriteTokens"])
    }

    @Test
    fun `cacheWriteTokens now survives a diff patch`() {
        val old = JSONObject().put("id", "1").put("cacheWriteTokens", 900)
        val fresh = JSONObject().put("id", "1").put("cacheWriteTokens", 0)
        val patch = SessionStore.metaPatch(old, fresh)
        assertTrue("归零必须写进补丁", patch.has("cacheWriteTokens"))
        assertEquals(0, patch.optInt("cacheWriteTokens"))
    }
}
