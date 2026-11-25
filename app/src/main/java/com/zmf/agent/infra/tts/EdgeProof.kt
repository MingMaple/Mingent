package com.zmf.agent.infra.tts

/**
 * Edge 在线朗读的时间证明（`Sec-MS-GEC`）。
 *
 * 端点每次握手都要求一个由本地时钟算出的证明串，服务端按自身时间窗校验；算法为微软 Edge
 * 「大声朗读」的线协议约定，2026 年的 v2 版由两段组成：`<64 位校验和>-<摘要>`，均为大写十六进制。
 *
 * 实现要点（照协议事实重写，不引用任何参考代码文本）：
 * - 时间：UTC 秒 + 11644473600 得 Windows 文件时间秒，向下取整到 300 秒窗，再乘 10^7 转为 100 纳秒刻度；
 * - 摘要：输入为 ASCII(`刻度` + [CLIENT_ID])，走一套把首个虚拟块的中间态固化为常量的 SHA-256 变体；
 * - 校验和：以摘要前 8 字节为密钥的 64 位线性组合，输出小端 8 字节前置。
 *
 * 常量与算法随端点版本绑定（[VERSION]）。端点校验规则一旦变化，只需替换本文件，
 * 调用方（[EdgeTtsClient]）不感知；失败一律由上层降级到系统引擎。
 */
internal object EdgeProof {

    /** 握手用的客户端标识，与 [VERSION] 同属一次协议变更，成对替换。 */
    const val CLIENT_ID = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"

    /** `Sec-MS-GEC-Version` 请求值。 */
    const val VERSION = "2-143.0.3650.75"

    private const val WINDOW_SECONDS = 300L
    private const val FILETIME_OFFSET = 11644473600L
    private const val MASK = 0xFFFFFFFFL

    private val INITIAL = longArrayOf(
        0x6A09E667L, 0xBB67AE85L, 0x3C6EF372L, 0xA54FF53AL,
        0x510E527FL, 0x9B05688CL, 0x1F83D9ABL, 0x5BE0CD19L
    )

    /** 首个虚拟块处理完后的中间态（协议常量，非运行期计算值）。 */
    private val WORKING = longArrayOf(
        0xFD9FBEA2L, 0x91243CE7L, 0xBE499094L, 0xCD2E1E0AL,
        0x6C006F49L, 0x04BD35ABL, 0xFEB0A7E4L, 0x03EFFBD2L
    )

    /** 首个虚拟块扩展出的 14 个字（协议常量）。 */
    private val SCHEDULE = longArrayOf(
        0xEB24BF9EL, 0x1558691FL, 0xA0C09EE2L, 0x0CFA32BAL,
        0xA622EE8CL, 0xD1DD9491L, 0xC0DD25A0L, 0xF9E70AB6L,
        0xF0C31573L, 0x7058CE4EL, 0x7188E606L, 0x00E5AB33L,
        0xD258B060L, 0x72766564L
    )

    /** SHA-256 轮常量表的现行副本。 */
    private val ROUND_CONSTANTS = longArrayOf(
        0x428A2F98L, 0x71374491L, 0xB5C0FBCFL, 0xE9B5DBA5L,
        0x3956C25BL, 0x59F111F1L, 0x923F82A4L, 0xAB1C5ED5L,
        0xD807AA98L, 0x12835B01L, 0x243185BEL, 0x550C7DC3L,
        0x72BE5D74L, 0x80DEB1FEL, 0x9BDC06A7L, 0xC19BF174L,
        0xE49B69C1L, 0xEFBE4786L, 0x0FC19DC6L, 0x240CA1CCL,
        0x2DE92C6FL, 0x4A7484AAL, 0x5CB0A9DCL, 0x76F988DAL,
        0x983E5152L, 0xA831C66DL, 0xB00327C8L, 0xBF597FC7L,
        0xC6E00BF3L, 0xD5A79147L, 0x06CA6351L, 0x14292967L,
        0x27B70A85L, 0x2E1B2138L, 0x4D2C6DFCL, 0x53380D13L,
        0x650A7354L, 0x766A0ABBL, 0x81C2C92EL, 0x92722C85L,
        0xA2BFE8A1L, 0xA81A664BL, 0xC24B8B70L, 0xC76C51A3L,
        0xD192E819L, 0xD6990624L, 0xF40E3585L, 0x106AA070L,
        0x19A4C116L, 0x1E376C08L, 0x2748774CL, 0x34B0BCB5L,
        0x391C0CB3L, 0x4ED8AA4AL, 0x5B9CCA4FL, 0x682E6FF3L,
        0x748F82EEL, 0x78A5636FL, 0x84C87814L, 0x8CC70208L,
        0x90BEFFFAL, 0xA4506CEBL, 0xBEF9A3F7L, 0xC67178F2L
    )

    /** 校验和的查表系数：每项为「乘数、偏移」一对。 */
    private val COEFFICIENTS = arrayOf(
        longArrayOf(0xE82E91B1L, 0xB32700D0L),
        longArrayOf(0x44DE24C6L, 0x88DFF51DL),
        longArrayOf(0x3BEB65BCL, 0x29514038L),
        longArrayOf(0xC89C5933L, 0xB328CBDFL),
        longArrayOf(0x8D1EC211L, 0xD405B4D5L),
        longArrayOf(0x314EF5D5L, 0x26E55F3CL),
        longArrayOf(0xE92491B1L, 0x607801C6L),
        longArrayOf(0xF0A5B9D5L, 0x82B2C1FBL),
        longArrayOf(0x06064CF3L, 0xFA51A3DAL),
        longArrayOf(0xDA79FA60L, 0x207CC464L),
        longArrayOf(0xBED20560L, 0x3C3C74F3L),
        longArrayOf(0x89F9C9F8L, 0xD2D14B61L),
        longArrayOf(0x35FA38C6L, 0xBB04A2C1L),
        longArrayOf(0xCB49E3C6L, 0xC5626167L)
    )

    /**
     * 计算某一时刻的证明串。
     *
     * [nowUtcMillis] 取 UTC 毫秒；同一 300 秒窗内结果恒定，调用方可按窗缓存。
     */
    fun timeProof(nowUtcMillis: Long): String {
        val seconds = nowUtcMillis / 1000L + FILETIME_OFFSET
        val window = seconds - seconds % WINDOW_SECONDS
        val input = (window * 10_000_000L).toString().plus(CLIENT_ID)
        val data = input.toByteArray(Charsets.US_ASCII)
        val digest = digest(data)
        val (first, second) = checksum64(data, digest)
        val prefix = ByteArray(8)
        writeLittleEndianInt(prefix, 0, first)
        writeLittleEndianInt(prefix, 4, second)
        return hex(prefix) + "-" + hex(digest)
    }

    /** 本文件自用的摘要（协议固定的 SHA-256 变体）。 */
    internal fun digest(data: ByteArray): ByteArray {
        val words = LongArray(64)
        // 前 14 个字固定为零，第 15、16 个字取输入的前 7 字节
        words[14] = ((data[0].toLong() and 0xFF) shl 16) or
            ((data[1].toLong() and 0xFF) shl 8) or
            (data[2].toLong() and 0xFF)
        words[15] = readBigEndianInt(data, 3).toLong() and MASK
        for (i in 16..29) {
            var value = SCHEDULE[i - 16]
            if (i - 2 >= 14) value += sigma1(words[i - 2]) xor (if (i == 16) 0x000B92C0L else 0L)
            if (i - 7 >= 14) value += words[i - 7]
            if (i - 15 >= 14) value += sigma0(words[i - 15]) xor (if (i == 29) 0x059C0B80L else 0L)
            words[i] = value and MASK
        }
        words[30] = (sigma1(words[28]) + words[23] + sigma0(words[15]) + words[14] +
            0xC9DC06A7L - ROUND_CONSTANTS[14]) and MASK
        expand(words, 31)

        var state = rounds(WORKING, words, 14)
        for (i in 0..7) state[i] = (INITIAL[i] + state[i]) and MASK

        // 输入的前 7 字节已并入首个虚拟块，尾部从第 8 字节起，长度按整体计
        val length = 57L + data.size
        val padding = Math.floorMod(55L - length, 64L).toInt()
        val tailLength = data.size - 7 + 1 + padding + 8
        val tail = ByteArray(tailLength)
        System.arraycopy(data, 7, tail, 0, data.size - 7)
        tail[data.size - 7] = 0x80.toByte()
        writeBigEndianLong(tail, tailLength - 8, length * 8)

        var offset = 0
        while (offset < tailLength) {
            val block = LongArray(64)
            for (i in 0 until 16) block[i] = readBigEndianInt(tail, offset + i * 4).toLong() and MASK
            expand(block, 16)
            val result = rounds(state, block, 0)
            for (i in 0..7) state[i] = (state[i] + result[i]) and MASK
            offset += 64
        }
        val out = ByteArray(32)
        for (i in 0..7) writeBigEndianInt(out, i * 4, state[i])
        return out
    }

    /** 64 位校验和：返回 (前置 4 字节, 后置 4 字节)，与协议的小端前置顺序一致。 */
    internal fun checksum64(data: ByteArray, digest: ByteArray): Pair<Long, Long> {
        val keys = longArrayOf(
            readLittleEndianInt(digest, 0).toLong() and MASK or 1L,
            readLittleEndianInt(digest, 4).toLong() and MASK or 1L
        )
        val factors = longArrayOf((keys[0] * 0x82893933L) and MASK, (keys[1] * 0x82893933L) and MASK)
        val terms = ArrayList<Long>(64)
        val offsets = ArrayList<Long>(64)
        for (i in COEFFICIENTS.indices) {
            terms.add((COEFFICIENTS[i][0] * factors[i % 2]) and MASK)
            offsets.add(COEFFICIENTS[i][1])
        }
        val padded = ByteArray(((data.size + 1 + 7) / 8) * 8)
        System.arraycopy(data, 0, padded, 1, data.size)
        for (i in 0 until padded.size / 4) {
            val word = readLittleEndianInt(padded, i * 4).toLong() and MASK
            var term = (word * keys[i % 2]) and MASK
            var offset = (swap16(word) * (if (i % 2 == 0) 0xEF0569FBL else 0xC31713DBL)) and MASK
            if (i == 0) {
                term = (term + 0xF2F90B1AL * factors[0]) and MASK
                offset = (offset + 0x0B1A0000L) and MASK
            }
            terms.add(term)
            offsets.add(offset)
        }
        var swapAcc = 0L
        var swapLast = 0L
        var state = 0L
        var acc = 0L
        var i = 0
        while (i < terms.size) {
            val x = terms[i]
            val y = terms[i + 1]
            var q = (swap16((offsets[i] + x) and MASK) * 0x76F50F34L) and MASK
            swapAcc = (swapAcc + ((swap16(q) * 0xC3EFEA97L + q) and MASK)) and MASK
            q = (swap16((offsets[i + 1] + y) and MASK) * 0x1881CE3CL) and MASK
            swapLast = (swap16(q) * 0x35BD1EC9L + q) and MASK
            swapAcc = (swapAcc + swapLast) and MASK
            state = (state * keys[0] + x) and MASK
            for (factor in longArrayOf(0xCF98B111L, 0x87085B9FL, 0x12CEB96DL, 0x257E1D83L)) {
                state = (swap16(state) * factor) and MASK
            }
            acc = (acc + state) and MASK
            var t = (state * keys[1] + y) and MASK
            for (factor in longArrayOf(0xA27416F5L, 0xD38396FFL, 0x7C932B89L, 0xBFA49F69L)) {
                t = (swap16(t) * factor) and MASK
            }
            state = t
            acc = (acc + state) and MASK
            i += 2
        }
        return (swapLast xor state) to (swapAcc xor acc)
    }

    private fun rounds(state: LongArray, words: LongArray, start: Int): LongArray {
        var a = state[0]
        var b = state[1]
        var c = state[2]
        var d = state[3]
        var e = state[4]
        var f = state[5]
        var g = state[6]
        var h = state[7]
        var i = start
        while (i < 64) {
            val constant = if (start == 14 && i == 14) 0xC9DC06A7L else ROUND_CONSTANTS[i]
            val t1 = (h + (rotl(e, 6) xor rotl(e, 11) xor rotl(e, 25)) +
                (g xor (e and (f xor g))) + constant + words[i]) and MASK
            val t2 = ((rotl(a, 2) xor rotl(a, 13) xor rotl(a, 22)) +
                ((a and b) or (c and (a or b)))) and MASK
            val next = (t1 + t2) and MASK
            h = g
            g = f
            f = e
            e = (d + t1) and MASK
            d = c
            c = b
            b = a
            a = next
            i++
        }
        return longArrayOf(a, b, c, d, e, f, g, h)
    }

    private fun expand(words: LongArray, from: Int) {
        var i = from
        while (i < 64) {
            words[i] = (sigma1(words[i - 2]) + words[i - 7] + sigma0(words[i - 15]) + words[i - 16]) and MASK
            i++
        }
    }

    private fun rotl(x: Long, n: Int): Long = ((x ushr n) or (x shl (32 - n))) and MASK

    private fun swap16(x: Long): Long = (((x shl 16) or (x ushr 16)) and MASK)

    private fun sigma0(x: Long): Long = rotl(x, 7) xor rotl(x, 18) xor (x ushr 3)

    private fun sigma1(x: Long): Long = rotl(x, 17) xor rotl(x, 19) xor (x ushr 10)

    private fun readBigEndianInt(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)

    private fun readLittleEndianInt(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16) or
            ((data[offset + 3].toInt() and 0xFF) shl 24)

    private fun writeBigEndianInt(target: ByteArray, offset: Int, value: Long) {
        target[offset] = (value ushr 24).toByte()
        target[offset + 1] = (value ushr 16).toByte()
        target[offset + 2] = (value ushr 8).toByte()
        target[offset + 3] = value.toByte()
    }

    private fun writeLittleEndianInt(target: ByteArray, offset: Int, value: Long) {
        target[offset] = value.toByte()
        target[offset + 1] = (value ushr 8).toByte()
        target[offset + 2] = (value ushr 16).toByte()
        target[offset + 3] = (value ushr 24).toByte()
    }

    private fun writeBigEndianLong(target: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) {
            target[offset + i] = (value ushr (56 - i * 8)).toByte()
        }
    }

    private fun hex(bytes: ByteArray): String {
        val digits = "0123456789ABCDEF"
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(digits[v ushr 4]).append(digits[v and 0x0F])
        }
        return sb.toString()
    }
}
