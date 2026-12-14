package com.zmf.agent.infra.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

/** 多连接下载引擎的纯函数：分段计划、Content-Range 解析与错误映射。 */
class DownloadEngineTest {

    @Test
    fun `plan segments splits total into contiguous closed ranges`() {
        val segments = planSegments(total = 1000, connections = 4, minSegment = 100)
        assertEquals(4, segments.size)
        assertEquals(0L, segments.first().start)
        assertEquals(999L, segments.last().end)
        segments.forEach { assertEquals(it.start, it.pos) }
        for (i in 0 until segments.size - 1) {
            assertEquals(segments[i].end + 1, segments[i + 1].start)
        }
    }

    @Test
    fun `plan segments limits count by file size and returns empty when too small`() {
        assertEquals(4, planSegments(total = 450, connections = 8, minSegment = 100).size)
        assertTrue(planSegments(total = 500, connections = 2, minSegment = 256).isEmpty())
        assertTrue(planSegments(total = 0, connections = 4).isEmpty())
        assertTrue(planSegments(total = -1, connections = 4).isEmpty())
        assertTrue(planSegments(total = 1_000_000, connections = 1).isEmpty())
    }

    @Test
    fun `plan segments keeps exact total for nondivisible sizes`() {
        val segments = planSegments(total = 1001, connections = 3, minSegment = 100)
        assertEquals(3, segments.size)
        assertEquals(0L, segments.first().start)
        assertEquals(1000L, segments.last().end)
        assertEquals(segments.sumOf { it.end - it.start + 1 }, 1001L)
    }

    @Test
    fun `parse range total handles known unknown and malformed headers`() {
        assertEquals(12345L, parseRangeTotal("bytes 0-0/12345"))
        assertEquals(-1L, parseRangeTotal("bytes 0-0/*"))
        assertEquals(null, parseRangeTotal("bytes 0-0"))
        assertEquals(null, parseRangeTotal(null))
        assertEquals(null, parseRangeTotal("invalid"))
    }

    @Test
    fun `parse range start reads first byte`() {
        assertEquals(100L, parseRangeStart("bytes 100-199/1000"))
        assertEquals(0L, parseRangeStart("bytes 0-0/12345"))
        assertEquals(null, parseRangeStart("bytes */1000"))
        assertEquals(null, parseRangeStart(null))
    }

    @Test
    fun `describe error maps truncated body to retryable message`() {
        val (message, retryable) = describeDownloadError(IOException("Unexpected end of stream"))
        assertEquals("连接中断，文件未接收完整", message)
        assertTrue(retryable)
    }

    @Test
    fun `describe error maps timeout and connectivity failures`() {
        val timeout = describeDownloadError(SocketTimeoutException("timeout"))
        assertEquals("网络超时", timeout.first)
        assertTrue(timeout.second)
        val refused = describeDownloadError(IOException("failed to connect to example.com"))
        assertEquals("无法连接服务器", refused.first)
        assertTrue(refused.second)
        val host = describeDownloadError(IOException("Unable to resolve host"))
        assertEquals("无法解析域名", host.first)
        assertTrue(host.second)
    }

    @Test
    fun `describe error keeps http status and marks 4xx non retryable`() {
        val notFound = describeDownloadError(IOException("服务器返回 404"))
        assertEquals("服务器返回 404", notFound.first)
        assertFalse(notFound.second)
        val server = describeDownloadError(IOException("服务器返回 503"))
        assertEquals("服务器返回 503", server.first)
        assertTrue(server.second)
        val timeoutCode = describeDownloadError(IOException("服务器返回 408"))
        assertTrue(timeoutCode.second)
        val limited = describeDownloadError(IOException("服务器返回 429"))
        assertTrue(limited.second)
    }

    @Test
    fun `describe error maps storage and cleartext failures`() {
        val space = describeDownloadError(IOException("no space left on device"))
        assertEquals("设备空间不足", space.first)
        assertFalse(space.second)
        val cleartext = describeDownloadError(IOException("CLEARTEXT communication not permitted"))
        assertTrue(cleartext.first.contains("HTTPS"))
        assertFalse(cleartext.second)
    }
}
