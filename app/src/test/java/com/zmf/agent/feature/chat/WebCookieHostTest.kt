package com.zmf.agent.feature.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 内部管理页地址不进入站点数据统计。 */
class WebCookieHostTest {

    @Test
    fun `internal manage hosts are excluded`() {
        assertTrue(isInternalCookieHost("webmanage"))
        assertTrue(isInternalCookieHost("\u0000webmanage"))
        assertTrue(isInternalCookieHost(""))
    }

    @Test
    fun `real website hosts are kept`() {
        assertFalse(isInternalCookieHost("example.com"))
        assertFalse(isInternalCookieHost("www.bing.com"))
    }
}
