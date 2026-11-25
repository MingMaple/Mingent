package com.zmf.agent.infra.tts

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * v2 时间证明的固定向量测试。
 *
 * 向量由本轮探查的 Python 移植（`_Temp/Mingent/Scratch/语音朗读/probe/probe_v2.py`）生成，
 * 该移植已在 2026-11-22 通过真实握手校验；此处逐值比对，防止常量抄录或字节序在改写时出错。
 */
class EdgeProofTest {

    @Test
    fun `proof matches verified vectors`() {
        // 2026-11-22 05:40:00 UTC
        assertEquals(
            "5162DBCCABCEF3F0-4531D04B97954C0DB503868772016FB820AF391F0D8F8204D7ACFABF888770CF",
            EdgeProof.timeProof(1_795_326_000_000L)
        )
        // 2026-11-22 00:00:00 UTC
        assertEquals(
            "13E411AD112254EA-F19377EAD9BD00F13F9D3CBFEBCB967970E44D549BCE0E7230E792C38C5DAE27",
            EdgeProof.timeProof(1_795_305_600_000L)
        )
        // 2024-01-01 12:34:56 UTC
        assertEquals(
            "F98FB17FC7677909-864BEADE2EB155044026E7F20A3A83FB630B57DBD595C5000FD302729189BC09",
            EdgeProof.timeProof(1_704_112_496_000L)
        )
        // 2026-12-31 23:59:59 UTC
        assertEquals(
            "441A24E6CF9A87C8-6E5FEBB92726498EF0886C057132DBFFBF9DF198AB0B4B406B8DC6DCA5B5F945",
            EdgeProof.timeProof(1_798_761_599_000L)
        )
    }

    @Test
    fun `proof is stable within one window`() {
        // 同一 300 秒窗内的两个时刻必须得出同一证明
        val start = 1_795_326_000_000L
        assertEquals(EdgeProof.timeProof(start), EdgeProof.timeProof(start + 299_000L))
    }

    @Test
    fun `digest and checksum match reference values`() {
        val data = ("17700000000000000" + EdgeProof.CLIENT_ID).toByteArray(Charsets.US_ASCII)
        val digest = EdgeProof.digest(data)
        assertEquals(
            "086CBE62E23DC3A54B6A81020C17D672DEAF7ECB4076B1E15959D730D02C4CA9",
            digest.joinToString("") { "%02X".format(it) }
        )
        val (first, second) = EdgeProof.checksum64(data, digest)
        assertEquals(346_405_547L, first)
        assertEquals(1_657_269_465L, second)
    }

    @Test
    fun `version and client id are the 2026 pair`() {
        assertEquals("2-143.0.3650.75", EdgeProof.VERSION)
        assertEquals("6A5AA1D4EAFF4E9FB37E23D68491D6F4", EdgeProof.CLIENT_ID)
    }
}
