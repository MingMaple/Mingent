package com.zmf.agent.capability.tools

import com.zmf.agent.capability.tools.agent.subagent_archive.SubAgentArchiveTool
import com.zmf.agent.capability.tools.session.session_send.SessionSendTool
import org.json.JSONObject
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** 新增与拆分工具的纯参数校验：不依赖 Android Context。 */
class NewToolValidationTest {

    @Test
    fun `session_send requires session_id and message`() {
        assertNotNull(SessionSendTool.validationError(JSONObject().put("message", "hello")))
        assertNotNull(SessionSendTool.validationError(JSONObject().put("session_id", "s1")))
        assertNull(SessionSendTool.validationError(JSONObject().put("session_id", "s1").put("message", "hello")))
    }

    @Test
    fun `subagent_archive requires agent_id and boolean archived`() {
        assertNotNull(SubAgentArchiveTool.validationError(JSONObject().put("archived", true)))
        assertNotNull(SubAgentArchiveTool.validationError(JSONObject().put("agent_id", "sa-1")))
        assertNotNull(SubAgentArchiveTool.validationError(JSONObject().put("agent_id", "sa-1").put("archived", "true")))
        assertNull(SubAgentArchiveTool.validationError(JSONObject().put("agent_id", "sa-1").put("archived", false)))
    }
}
