package com.zmf.agent.core.store

import com.zmf.agent.core.log.FileLog
import com.zmf.agent.core.model.ChatMessage
import com.zmf.agent.core.text.TokenEstimate
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile

/**
 * 会话分页：侧车索引 + 按需读取（阶段 3 数据层）。
 *
 * 为什么需要它：会话文件是「zstd 帧序列 + 帧内 JSONL」，帧头在帧首，无法从文件尾部反推上一帧边界；
 * 现有 [ZstdFrames.scan] 只能整份读入再全帧解码。要「打开只解首屏所需帧」，就必须先知道每帧的
 * 偏移与它累积到多少条消息。
 *
 * 索引是**派生数据**：删掉不影响任何正文，读取端发现缺失/不一致就重建。
 *
 * ```text
 * sessions/<id>.jsonl      正文（唯一真值）
 * sessions/<id>.idx.json   侧车索引（可删、可重建、不进备份白名单）
 * ```
 *
 * 三条硬约束（在任 2026-11-26 00:54 裁定）：
 * 1. **trunc 不做增量猜测**：新追加的字节里出现 `trunc` 就整份重建——回滚会把此前的 `mno` 与条数作废，
 *    增量拼接只会得到看似合理实则错位的数字；
 * 2. **索引键是「文件长度 + 末帧偏移」**：只看 mtime 会被「同长度重写」骗过；
 * 3. **索引不可用不得影响正确性**：读失败、损坏、缺文件一律回退全量读，绝不因为索引缺失少给消息。
 *
 * 消息的绝对序号就是事件里的 `mno`（`msg` 要求 `mno == 当前条数`，见 [SessionLog]），
 * 因此分页边界与 `summaryUpTo` 共用一套序号，不需要第二套映射。
 */
object SessionPaging {

    private const val TAG = "session"

    /**
     * 索引文件格式版本：字段一变就整份重建，不做向下兼容。
     *
     * 2（2026-12-01）：`users` 由「role == user 的条数」改为 `countsAsRound` 口径——
     * 后台任务结算、peer 投递、计划按钮那类 App 代发的 user 消息不算用户问过一次。
     * 旧索引里存的是多算过的数，必须整份重建，否则状态行会多报。
     */
    private const val INDEX_VERSION = 3

    /** 侧车索引里保存的逐条估算：token 数、角色归并，以及写路径的增量操作。 */
    sealed interface TokenOp {
        /** 追加一条消息（`msg`）。 */
        data class Add(val tokens: Int, val role: Char) : TokenOp

        /** 替换一条消息的估算（`msg.upd`）。 */
        data class Update(val mno: Int, val tokens: Int, val role: Char) : TokenOp

        /** 截断到 [keep] 条（`trunc`）。 */
        data class Truncate(val keep: Int) : TokenOp
    }

    /** 一段消息的估算汇总：user / assistant / tool 三类分别计数，合计为三者之和。 */
    data class RoleTokens(val user: Int, val assistant: Int, val tool: Int) {
        val total: Int get() = user + assistant + tool
    }

    /**
     * 自上次重置以来解压了多少帧（只给测试与诊断用）。
     *
     * 「打开 1000 轮会话，首屏只解压首屏所需帧」这条判据必须有可核对的数字，
     * 否则只能靠耗时猜；计时在 CI 上不稳，数帧才是确定的。
     */
    @Volatile
    internal var framesDecoded: Int = 0
        private set

    /** 清零计数（测试与诊断入口）。 */
    internal fun resetFrameCounter() {
        framesDecoded = 0
    }

    /** 一页至少多少条消息（对齐 DSH `PAGE_MESSAGES`）。 */
    const val PAGE_MESSAGES = 50

    /** 一页至少跨多少轮（对齐 DSH `turnWindow.minTurns`）。 */
    const val MIN_TURNS = 2

    /** 单页硬上限（对齐 DSH `HISTORY_PAGE_OPTIONS.maxMessages`）。 */
    const val MAX_MESSAGES = 500

    /** 定位页（搜索/跳转）每页条数（对齐 DSH `JUMP_PAGE_MESSAGES`）。 */
    const val JUMP_PAGE_MESSAGES = 200

    /** 一帧的索引条目。 */
    data class FrameInfo(
        /** 帧起点（含 8 字节头）。 */
        val offset: Long,
        /** 压缩后字节数（不含 8 字节头）。 */
        val compressedLen: Int,
        /** 解压后字节数。 */
        val rawLen: Int,
        /** 事件行数（不含空行）。 */
        val lines: Int,
        /** 本帧新增消息条数（`msg` 事件数）。 */
        val msgs: Int,
        /** 本帧新增的 user 消息条数（一轮 = 一条 user）。 */
        val users: Int,
        /** 应用完本帧后，全文件的累计消息条数（`trunc` 会把它拉回去）。 */
        val msgsAfter: Int,
        val firstMno: Int,
        val lastMno: Int,
        /** 本帧含 `trunc`：范围读取一律回退全量。 */
        val hasTrunc: Boolean,
        /** 本帧含 `msg.upd`：若替换的是更早的消息，范围折叠需回退全量。 */
        val hasUpd: Boolean,
        /** 本帧 `msg.upd` 目标的最小与最大序号；没有更新时为 -1。 */
        val updMinMno: Int = -1,
        val updMaxMno: Int = -1
    ) {
        val end: Long get() = offset + ZstdFrames.HEADER_BYTES + compressedLen
    }

    /** 一份索引快照。 */
    data class Index(
        val fileLen: Long,
        val lastFrameOffset: Long,
        val frames: List<FrameInfo>,
        val totalMessages: Int,
        val totalTurns: Int,
        /** 逐条消息的估算 token（下标即绝对序号）；索引升到 3 后与正文同源更新。 */
        val messageTokens: IntArray = IntArray(0),
        /** 逐条消息的角色归并（u / a / t / o）。 */
        val roleCodes: CharArray = CharArray(0)
    )

    /** 一次分页读取的结果。 */
    data class Page(
        /** 这一段正文（按序号升序）。 */
        val messages: List<ChatMessage>,
        /** 第一条消息的绝对序号（= `mno`）。 */
        val startOrdinal: Int,
        /** 全量条数（含未载入）。 */
        val totalMessages: Int,
        /** 更早是否还有内容。 */
        val hasMore: Boolean
    )

    // ================= 索引读取与维护 =================

    /**
     * 进程内索引：键是正文文件绝对路径，值是最后一次与磁盘对齐过的索引。
     *
     * 为什么要它：写路径每次 append 都会把新帧写透（见 [recordAppend]），读路径若还要
     * 重新解析 `.idx.json` 就白读一次；会话打开时 `readTail` 与 `roundTotal` 又各同步一次。
     * 命中条件是「文件长度等于索引末长」——正文只追加，长度相同即内容相同。
     */
    private val memory = java.util.concurrent.ConcurrentHashMap<String, Index>()

    private fun keyOf(sessionFile: File): String = sessionFile.absolutePath

    /** 索引文件路径：与正文同目录、同名换后缀。 */
    fun indexFile(sessionFile: File): File =
        File(sessionFile.parentFile, sessionFile.name.removeSuffix(".jsonl") + ".idx.json")

    /**
     * 取一份可用索引：命中就用、长了就增量补、其余一律重建。
     *
     * 索引本身坏了也在这里自愈：读不出就当没有，重建后覆盖。
     */
    fun sync(sessionFile: File): Index? {
        if (!sessionFile.isFile) {
            memory.remove(keyOf(sessionFile))
            return null
        }
        val len = sessionFile.length()
        memory[keyOf(sessionFile)]?.let { if (it.fileLen == len) return it }
        val cached = readIndex(sessionFile)
        if (cached != null) {
            val lastOffset = cached.frames.lastOrNull()?.offset ?: -1L
            if (cached.fileLen == len && cached.lastFrameOffset == lastOffset) {
                memory[keyOf(sessionFile)] = cached
                return cached
            }
            val appendable = cached.frames.isNotEmpty() &&
                cached.frames.last().end == cached.fileLen &&
                len > cached.fileLen
            if (appendable) {
                val grown = tryAppend(sessionFile, cached, len)
                if (grown != null) {
                    val persisted = persist(sessionFile, grown)
                    memory[keyOf(sessionFile)] = persisted
                    return persisted
                }
                // 增量不可信（trunc / 帧损坏）：落到下面整份重建
            }
        }
        val rebuilt = buildAll(sessionFile) ?: return null
        val persisted = persist(sessionFile, rebuilt)
        memory[keyOf(sessionFile)] = persisted
        return persisted
    }

    /**
     * 写透：一次 append 成功后把新帧并入索引（内存 + `.idx.json`）。
     *
     * 没有可并入的索引（这条会话还没被读过、也没有侧车文件）时什么都不做——
     * 首读时 [sync] 会建一份，代价只落在第一次，不随写入次数放大。
     * 含 `trunc` 的追加一律作废索引：截断会让此前帧的累计条数与轮数失真。
     */
    fun recordAppend(sessionFile: File, result: SessionLog.AppendResult) {
        if (result.frames.isEmpty()) return
        if (result.hasTrunc) {
            invalidate(sessionFile)
            return
        }
        val key = keyOf(sessionFile)
        val base = memory[key] ?: readIndex(sessionFile)
        if (base == null) return
        val firstOffset = result.frames.first().offset
        if (base.fileLen != firstOffset) {
            // 索引落后或超前：不猜，等下一次 [sync] 决定走增量还是整份重建
            memory.remove(key)
            return
        }
        val frames = ArrayList<FrameInfo>(base.frames.size + result.frames.size)
        frames.addAll(base.frames)
        var turns = base.totalTurns
        if (base.messageTokens.size != base.totalMessages || base.roleCodes.size != base.totalMessages) {
            invalidate(sessionFile)
            return
        }
        val tokens = base.messageTokens.toMutableList()
        val roles = StringBuilder(String(base.roleCodes))
        for (frame in result.frames) {
            frames.add(
                FrameInfo(
                    offset = frame.offset,
                    compressedLen = frame.compressedLen,
                    rawLen = frame.rawLen,
                    lines = frame.lines,
                    msgs = frame.msgs,
                    users = frame.users,
                    msgsAfter = frame.msgsAfter,
                    firstMno = frame.firstMno,
                    lastMno = frame.lastMno,
                    hasTrunc = frame.hasTrunc,
                    hasUpd = frame.hasUpd,
                    updMinMno = frame.updMinMno,
                    updMaxMno = frame.updMaxMno
                )
            )
            applyOps(tokens, roles, frame.tokenOps)
            turns += frame.users
        }
        if (tokens.size != result.totalMessages || roles.length != result.totalMessages) {
            invalidate(sessionFile)
            return
        }
        val next = Index(
            fileLen = result.fileLen,
            lastFrameOffset = frames.last().offset,
            frames = frames,
            totalMessages = result.totalMessages,
            totalTurns = turns,
            messageTokens = tokens.toIntArray(),
            roleCodes = roles.toString().toCharArray()
        )
        memory[key] = persist(sessionFile, next)
    }

    /**
     * 全文件轮数：索引里的 `totalTurns`，含窗口外与已被摘要覆盖的轮次。
     *
     * 状态行的「N 轮」用它补齐分页之后的窗口外部分；索引不可用（读不出、重建失败）时返回 0，
     * 调用方据此退回会话字段与窗口计数——读不到不影响正确性，只是拿不到更准的那个数。
     *
     * 与 [readTail] 同一次打开会话里调用时不会重复解码：索引第一次同步后已落盘，
     * 这里只再读一次 `.idx.json`。
     */
    fun roundTotal(sessionFile: File): Int = sync(sessionFile)?.totalTurns ?: 0

    /**
     * 从侧车索引读取 `[from, to)` 的估算 token 汇总。
     *
     * 只用于请求视图已经落在盘上的那部分：调用方负责把窗口内未落盘或已更新的部分从内存里算，
     * 索引只补窗口之前的历史。索引缺失、损坏或数组与条数不一致时返回 null，调用方回退旧的全量补读。
     */
    fun tokenTotals(sessionFile: File, from: Int, to: Int): RoleTokens? {
        val index = sync(sessionFile) ?: return null
        if (!tokensConsistent(index)) return null
        val begin = from.coerceIn(0, index.totalMessages)
        val end = to.coerceIn(begin, index.totalMessages)
        if (begin >= end) return RoleTokens(0, 0, 0)
        var user = 0
        var assistant = 0
        var tool = 0
        for (i in begin until end) {
            when (index.roleCodes[i]) {
                'u' -> user += index.messageTokens[i]
                'a' -> assistant += index.messageTokens[i]
                't' -> tool += index.messageTokens[i]
            }
        }
        return RoleTokens(user, assistant, tool)
    }

    /** 从侧车索引读第 [ordinal] 条消息的角色；索引不可用或越界返回 null。 */
    fun roleAt(sessionFile: File, ordinal: Int): Char? {
        val index = sync(sessionFile) ?: return null
        if (!tokensConsistent(index) || ordinal < 0 || ordinal >= index.totalMessages) return null
        return index.roleCodes[ordinal]
    }

    /** 索引条数与逐条估算数组必须等长，否则按不可用处理，回退旧路径。 */
    private fun tokensConsistent(index: Index): Boolean =
        index.messageTokens.size == index.totalMessages && index.roleCodes.size == index.totalMessages

    /**
     * 绝对序号 → 窗口内下标。
     *
     * 越界（窗口不覆盖该序号，例如本轮起点早于已载入区）时退让到窗口首条并返回 0，
     * 调用方据此记一行日志：宁可少扫一段，也不要读到窗口外的错位内容。
     */
    fun localIndex(ordinal: Int, windowStart: Int): Int =
        (ordinal - windowStart).coerceAtLeast(0)

    /** 删除索引（删会话时调用）。 */
    fun deleteIndex(sessionFile: File) {
        memory.remove(keyOf(sessionFile))
        runCatching { indexFile(sessionFile).delete() }
    }

    /**
     * 删除某会话的侧车索引（按目录 + id）。
     *
     * 单独留一个入口，是为了让「删会话要带走索引」有可单测的落点：
     * [SessionStore.removeSession] 只调它一行，正文的删除仍归 `SessionStore`。
     * 只删 `.idx.json`，绝不碰 `.jsonl`。
     */
    fun deleteIndexForSession(sessionsDir: File, sessionId: String) {
        if (sessionId.isBlank()) return
        deleteIndex(File(sessionsDir, sessionId + ".jsonl"))
    }

    /** 让索引失效（trunc/回滚落盘后调用）；下一次 [sync] 会整份重建。 */
    fun invalidate(sessionFile: File) {
        memory.remove(keyOf(sessionFile))
        runCatching { indexFile(sessionFile).delete() }
    }

    /** 丢弃全部进程内索引（备份导入、整目录替换后调用）：磁盘索引文件另行作废。 */
    fun forgetAll() {
        memory.clear()
    }

    /** 全量重建：逐帧解码、逐行计数。返回 null 表示文件不可读（调用方走全量读）。 */
    internal fun buildAll(sessionFile: File): Index? {
        val len = sessionFile.length()
        val raf = try {
            RandomAccessFile(sessionFile, "r")
        } catch (e: Exception) {
            FileLog.log(TAG, "索引重建打不开文件：" + sessionFile.name + "：" + describe(e))
            return null
        }
        val frames = ArrayList<FrameInfo>()
        var offset = 0L
        var count = 0
        var turns = 0
        val tokens = ArrayList<Int>()
        val roles = StringBuilder()
        try {
            while (offset + ZstdFrames.HEADER_BYTES <= len) {
                val frame = readFrame(raf, offset, len) ?: break
                val counted = countPayload(String(frame.payload, Charsets.UTF_8), count)
                frames.add(
                    FrameInfo(
                        offset = offset,
                        compressedLen = frame.compressedLen,
                        rawLen = counted.rawLen,
                        lines = counted.lines,
                        msgs = counted.msgs,
                        users = counted.users,
                        msgsAfter = counted.after,
                        firstMno = counted.firstMno,
                        lastMno = counted.lastMno,
                        hasTrunc = counted.hasTrunc,
                        hasUpd = counted.hasUpd,
                        updMinMno = counted.updMinMno,
                        updMaxMno = counted.updMaxMno
                    )
                )
                applyOps(tokens, roles, counted.ops)
                count = counted.after
                turns += counted.users
                offset += ZstdFrames.HEADER_BYTES + frame.compressedLen
            }
        } catch (e: Exception) {
            FileLog.log(TAG, "索引重建中断（已扫 " + frames.size + " 帧）：" + sessionFile.name + "：" + describe(e))
        } finally {
            raf.close()
        }
        if (frames.isEmpty()) return null
        return Index(
            fileLen = offset,
            lastFrameOffset = frames.last().offset,
            frames = frames,
            totalMessages = count,
            totalTurns = turns,
            messageTokens = tokens.toIntArray(),
            roleCodes = roles.toString().toCharArray()
        )
    }

    /** 增量补索引：只扫 [Index.fileLen, len) 这段新字节；一旦出现 trunc 就放弃增量。 */
    private fun tryAppend(sessionFile: File, cached: Index, len: Long): Index? {
        val raf = try {
            RandomAccessFile(sessionFile, "r")
        } catch (e: Exception) {
            return null
        }
        val frames = ArrayList(cached.frames)
        var offset = cached.fileLen
        var count = cached.totalMessages
        var turns = cached.totalTurns
        val tokens = cached.messageTokens.toMutableList()
        val roles = StringBuilder(String(cached.roleCodes))
        try {
            while (offset + ZstdFrames.HEADER_BYTES <= len) {
                val frame = readFrame(raf, offset, len) ?: return null
                val counted = countPayload(String(frame.payload, Charsets.UTF_8), count)
                // trunc 让此前的 mno 与条数作废：不做增量拼接，整份重建
                if (counted.hasTrunc) return null
                frames.add(
                    FrameInfo(
                        offset = offset,
                        compressedLen = frame.compressedLen,
                        rawLen = counted.rawLen,
                        lines = counted.lines,
                        msgs = counted.msgs,
                        users = counted.users,
                        msgsAfter = counted.after,
                        firstMno = counted.firstMno,
                        lastMno = counted.lastMno,
                        hasTrunc = false,
                        hasUpd = counted.hasUpd,
                        updMinMno = counted.updMinMno,
                        updMaxMno = counted.updMaxMno
                    )
                )
                applyOps(tokens, roles, counted.ops)
                count = counted.after
                turns += counted.users
                offset += ZstdFrames.HEADER_BYTES + frame.compressedLen
            }
        } catch (e: Exception) {
            return null
        } finally {
            raf.close()
        }
        if (frames.size == cached.frames.size) return null
        return Index(
            offset,
            frames.last().offset,
            frames,
            count,
            turns,
            tokens.toIntArray(),
            roles.toString().toCharArray()
        )
    }

    // ================= 分页读取 =================

    /**
     * 读尾部一页：≥[page] 条且 ≥[minTurns] 轮，单页不超过 [max] 条。
     *
     * 规则照 DSH：从最后一帧往前数，凑够条数与轮数就在帧边界切；不再按「N 轮」猜。
     * 索引不可用时回退全量读，绝不返回少了消息的页。
     */
    fun readTail(
        sessionFile: File,
        page: Int = PAGE_MESSAGES,
        minTurns: Int = MIN_TURNS,
        max: Int = MAX_MESSAGES
    ): Page? {
        val index = sync(sessionFile)
        if (index == null || index.frames.isEmpty()) return null
        if (index.totalMessages == 0) return Page(emptyList(), 0, 0, false)
        var start = index.frames.size - 1
        var msgs = index.frames[start].msgs
        var users = index.frames[start].users
        while (start > 0 && msgs < max) {
            if (msgs >= page && users >= minTurns) break
            start--
            msgs += index.frames[start].msgs
            users += index.frames[start].users
        }
        // 单页硬上限：帧内可能一次带入远超 max 的条数时，仍从帧边界起（整帧不可分割），
        // 但若整帧本身就超过 max，截到尾部 max 条，保证不把首屏撑爆。
        val before = ordinalBefore(index, start)
        val indices = (start until index.frames.size).toList()
        return foldPage(sessionFile, index, indices, before, index.totalMessages)
            ?: fullPage(sessionFile, max)
    }

    /**
     * 读指定区间 `[from, to)`：定位到覆盖 `from` 的帧，向后折到覆盖 `to` 为止。
     *
     * 用于「点击加载更早」与「定位到未加载轮次」。越界自动夹取；区间不合法返回空页。
     */
    fun readRange(sessionFile: File, from: Int, to: Int): Page? {
        val index = sync(sessionFile) ?: return null
        val total = index.totalMessages
        val start = from.coerceIn(0, total)
        val end = to.coerceIn(start, total)
        if (start == end) return Page(emptyList(), start, total, start > 0)
        val firstFrame = frameOf(index, start)
        val rangeEnd = frameOf(index, end - 1)
        // 先取区间自身覆盖的帧；之后的帧里只有确实更新了区间内序号的那些才需要一起折，
        // 不再因为文件末尾存在任意一条 `msg.upd` 就把整段尾部重解一遍。
        val indices = ArrayList<Int>(rangeEnd - firstFrame + 1)
        for (i in firstFrame..rangeEnd) indices.add(i)
        for (i in rangeEnd + 1 until index.frames.size) {
            val info = index.frames[i]
            if (!info.hasUpd) continue
            if (info.updMinMno < 0 || info.updMaxMno < 0 ||
                (info.updMinMno < end && info.updMaxMno >= start)
            ) {
                indices.add(i)
            }
        }
        return foldPage(sessionFile, index, indices, start, end)
            ?: fullPage(sessionFile, total).let { page ->
                // 全量兜底：按序号切片，位置口径与分页一致
                val list = page?.messages.orEmpty()
                if (list.size < end) null else Page(list.subList(start, end), start, total, start > 0)
            }
    }

    /**
     * 覆盖第 [ordinal] 条的帧下标。
     *
     * 不能用「`msgsAfter > ordinal` 的第一帧」：`trunc` 会把累计数拉回去，
     * 更早那些帧的 `msgsAfter` 就变成了偏大的陈旧值，会选中一帧实际已被丢弃的内容。
     * 按「帧内第一条消息的 `mno`」取最后一个不晚于目标的帧，才是准的。
     */
    private fun frameOf(index: Index, ordinal: Int): Int {
        var chosen = -1
        for (i in index.frames.indices) {
            val first = index.frames[i].firstMno
            if (first >= 0 && first <= ordinal) chosen = i
        }
        return if (chosen >= 0) chosen else 0
    }

    private fun ordinalBefore(index: Index, frame: Int): Int {
        val first = index.frames[frame].firstMno
        if (first >= 0) return first
        return if (frame <= 0) 0 else index.frames[frame - 1].msgsAfter
    }

    /**
     * 折叠 [frameIndices] 里序号落在 `[from, to)` 的消息；调用方保证帧集合已覆盖区间与命中它的更新帧。
     *
     * 区间外 `msg.upd` 不影响本段结果，直接略过；只有区间内出现 `trunc`、帧读不出来或序号断续时
     * 才返回 null，由调用方回退全量读取。
     */
    private fun foldPage(
        sessionFile: File,
        index: Index,
        frameIndices: List<Int>,
        from: Int,
        to: Int
    ): Page? {
        val raf = try {
            RandomAccessFile(sessionFile, "r")
        } catch (e: Exception) {
            return null
        }
        val out = ArrayList<ChatMessage>(to - from)
        try {
            for (i in frameIndices) {
                val info = index.frames[i]
                if (info.hasTrunc) return null
                val frame = readFrame(raf, info.offset, index.fileLen) ?: return null
                val text = String(frame.payload, Charsets.UTF_8)
                for (line in text.split('\n')) {
                    val trimmed = line.trim()
                    if (trimmed.isEmpty()) continue
                    val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
                    when (obj.optString("t", "")) {
                        "msg" -> {
                            val mno = obj.optInt("mno", -1)
                            if (mno < 0) return null
                            // 区间之前的跳过；区间之后的也跳过（后续帧还要继续扫，用于捡 upd）
                            if (mno < from || mno >= to) continue
                            val message = obj.optJSONObject("m") ?: return null
                            val decoded = SessionStore.messageFromJson(message) ?: return null
                            if (mno - from != out.size) return null
                            out.add(decoded)
                        }

                        "msg.upd" -> {
                            val mno = obj.optInt("mno", -1)
                            // 区间外的替换不影响本段：本函数只保证 [from, to) 正确
                            if (mno < from || mno >= to) continue
                            val message = obj.optJSONObject("m") ?: return null
                            val decoded = SessionStore.messageFromJson(message) ?: return null
                            val at = mno - from
                            if (at in out.indices) out[at] = decoded
                        }

                        "trunc" -> return null
                    }
                }
            }
        } catch (e: Exception) {
            return null
        } finally {
            raf.close()
        }
        if (out.size < to - from) return null
        return Page(out, from, index.totalMessages, from > 0)
    }

    /** 全量兜底：读完整份再取尾部 [max] 条（按 user 边界对齐，避免把一轮切半）。 */
    private fun fullPage(sessionFile: File, max: Int): Page? {
        val fold = SessionLog.read(sessionFile) ?: return null
        val all = fold.chatMessages
        if (all.isEmpty()) return Page(emptyList(), 0, 0, false)
        var start = (all.size - max).coerceAtLeast(0)
        while (start > 0 && all[start].role != "user") start--
        return Page(all.subList(start, all.size), start, all.size, start > 0)
    }

    // ================= 帧与计数 =================

    /** 一帧的解压结果：payload 是帧内 JSONL，[compressedLen] 是压缩体长度（不含 8 字节头）。 */
    private class FrameBytes(val payload: ByteArray, val compressedLen: Int)

    /**
     * 读并解压一帧：校验外层长度与 CRC，再交给 [ZstdFrames.decompressFrame] 做帧内 checksum 校验。
     * 任何异常返回 null（调用方按「本帧不可信」处理）。
     */
    private fun readFrame(raf: RandomAccessFile, offset: Long, fileLen: Long): FrameBytes? {
        return try {
            if (offset + ZstdFrames.HEADER_BYTES > fileLen) return null
            raf.seek(offset)
            val head = ByteArray(ZstdFrames.HEADER_BYTES)
            raf.readFully(head)
            val declared = readUInt32(head, 0)
            if (declared <= 0 || offset + ZstdFrames.HEADER_BYTES + declared > fileLen) return null
            val body = ByteArray(declared.toInt())
            raf.readFully(body)
            val crc = java.util.zip.CRC32()
            crc.update(body)
            if (crc.value != readUInt32(head, 4)) return null
            val frame = ByteArray(ZstdFrames.HEADER_BYTES + body.size)
            System.arraycopy(head, 0, frame, 0, ZstdFrames.HEADER_BYTES)
            System.arraycopy(body, 0, frame, ZstdFrames.HEADER_BYTES, body.size)
            val payload = ZstdFrames.decompressFrame(frame)
            framesDecoded++
            FrameBytes(payload, body.size)
        } catch (e: Exception) {
            null
        }
    }

    private class Counted(
        val lines: Int,
        val msgs: Int,
        val users: Int,
        val after: Int,
        val firstMno: Int,
        val lastMno: Int,
        val hasTrunc: Boolean,
        val hasUpd: Boolean,
        val rawLen: Int,
        val ops: List<TokenOp>,
        val updMinMno: Int,
        val updMaxMno: Int
    )

    /** 数一帧：事件行数、新增消息、新增轮数，以及与 [before] 叠加后的累计条数。 */
    private fun countPayload(payload: String, before: Int): Counted {
        var lines = 0
        var msgs = 0
        var users = 0
        var count = before
        var firstMno = -1
        var lastMno = -1
        var hasTrunc = false
        var hasUpd = false
        var updMin = -1
        var updMax = -1
        val ops = ArrayList<TokenOp>()
        for (line in payload.split('\n')) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            lines++
            val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: continue
            when (obj.optString("t", "")) {
                "msg" -> {
                    val mno = obj.optInt("mno", -1)
                    if (mno < 0) continue
                    msgs++
                    count++
                    if (firstMno < 0) firstMno = mno
                    lastMno = mno
                    // 一轮 = 一条 countsAsRound 的 user 消息：与状态行、洞察页同一口径
                    // （定时唤醒算一轮，计划按钮 / 后台结算 / peer 投递不算）
                    val m = obj.optJSONObject("m")
                    val decoded = m?.let { SessionStore.messageFromJson(it) }
                    ops.add(
                        TokenOp.Add(
                            tokens = decoded?.let { TokenEstimate.message(it) } ?: 0,
                            role = TokenEstimate.roleCode(decoded?.role ?: (m?.optString("role", "") ?: ""))
                        )
                    )
                    if (m != null && m.optString("role", "") == "user") {
                        val programmatic = m.optBoolean("programmatic", false)
                        if (!programmatic || m.optString("origin", "") == "schedule") users++
                    }
                }

                "msg.upd" -> {
                    hasUpd = true
                    val mno = obj.optInt("mno", -1)
                    if (mno >= 0) {
                        if (updMin < 0 || mno < updMin) updMin = mno
                        if (mno > updMax) updMax = mno
                        val decoded = obj.optJSONObject("m")?.let { SessionStore.messageFromJson(it) }
                        if (decoded != null) {
                            ops.add(
                                TokenOp.Update(
                                    mno = mno,
                                    tokens = TokenEstimate.message(decoded),
                                    role = TokenEstimate.roleCode(decoded.role)
                                )
                            )
                        }
                    }
                }
                "trunc" -> {
                    hasTrunc = true
                    val keep = obj.optInt("keep", count)
                    count = keep
                    ops.add(TokenOp.Truncate(keep))
                }
            }
        }
        return Counted(lines, msgs, users, count, firstMno, lastMno, hasTrunc, hasUpd,
            payload.toByteArray(Charsets.UTF_8).size, ops, updMin, updMax)
    }

    /** 把一帧的增量操作应用到逐条估算数组；索引与正文使用同一组消息序号。 */
    private fun applyOps(tokens: MutableList<Int>, roles: StringBuilder, ops: List<TokenOp>) {
        for (op in ops) {
            when (op) {
                is TokenOp.Add -> {
                    tokens.add(op.tokens)
                    roles.append(op.role)
                }
                is TokenOp.Update -> {
                    if (op.mno in tokens.indices) {
                        tokens[op.mno] = op.tokens
                        roles.setCharAt(op.mno, op.role)
                    }
                }
                is TokenOp.Truncate -> {
                    val keep = op.keep.coerceIn(0, tokens.size)
                    while (tokens.size > keep) tokens.removeAt(tokens.lastIndex)
                    if (roles.length > keep) roles.setLength(keep)
                }
            }
        }
    }

    // ================= 索引落盘 =================

    private fun readIndex(sessionFile: File): Index? {
        val file = indexFile(sessionFile)
        if (!file.isFile) return null
        return try {
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            if (obj.optInt("v", 0) != INDEX_VERSION) return null
            val array = obj.optJSONArray("frames") ?: return null
            val frames = ArrayList<FrameInfo>(array.length())
            for (i in 0 until array.length()) {
                val f = array.getJSONObject(i)
                frames.add(
                    FrameInfo(
                        offset = f.getLong("o"),
                        compressedLen = f.getInt("c"),
                        rawLen = f.optInt("r", 0),
                        lines = f.optInt("n", 0),
                        msgs = f.optInt("m", 0),
                        users = f.optInt("u", 0),
                        msgsAfter = f.optInt("a", 0),
                        firstMno = f.optInt("fm", -1),
                        lastMno = f.optInt("lm", -1),
                        hasTrunc = f.optBoolean("tr", false),
                        hasUpd = f.optBoolean("up", false),
                        updMinMno = f.optInt("ud0", -1),
                        updMaxMno = f.optInt("ud1", -1)
                    )
                )
            }
            if (frames.isEmpty()) return null
            val total = obj.optInt("total", 0)
            val tokens = parseTokens(obj.optString("tk", ""))
            val roles = obj.optString("rl", "").toCharArray()
            if (tokens.size != total || roles.size != total) return null
            Index(
                fileLen = obj.getLong("len"),
                lastFrameOffset = obj.getLong("last"),
                frames = frames,
                totalMessages = total,
                totalTurns = obj.optInt("turns", 0),
                messageTokens = tokens,
                roleCodes = roles
            )
        } catch (e: Exception) {
            FileLog.log(TAG, "索引读取失败，按缺失处理：" + file.name + "：" + describe(e))
            null
        }
    }

    private fun persist(sessionFile: File, index: Index): Index {
        val file = indexFile(sessionFile)
        return try {
            val frames = JSONArray()
            for (f in index.frames) {
                frames.put(
                    JSONObject()
                        .put("o", f.offset)
                        .put("c", f.compressedLen)
                        .put("r", f.rawLen)
                        .put("n", f.lines)
                        .put("m", f.msgs)
                        .put("u", f.users)
                        .put("a", f.msgsAfter)
                        .put("fm", f.firstMno)
                        .put("lm", f.lastMno)
                        .put("tr", f.hasTrunc)
                        .put("up", f.hasUpd)
                        .put("ud0", f.updMinMno)
                        .put("ud1", f.updMaxMno)
                )
            }
            val obj = JSONObject()
                .put("v", INDEX_VERSION)
                .put("len", index.fileLen)
                .put("last", index.lastFrameOffset)
                .put("total", index.totalMessages)
                .put("turns", index.totalTurns)
                .put("tk", index.messageTokens.joinToString(","))
                .put("rl", String(index.roleCodes))
                .put("frames", frames)
            val tmp = File(file.parentFile, file.name + ".tmp")
            file.parentFile?.mkdirs()
            tmp.writeText(obj.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.delete()
                if (!tmp.renameTo(file)) tmp.delete()
            }
            index
        } catch (e: Exception) {
            // 索引写不进去不影响读取：本次用内存里这份，下次再重建
            FileLog.log(TAG, "索引落盘失败（不影响正文）：" + file.name + "：" + describe(e))
            index
        }
    }

    private fun readUInt32(source: ByteArray, offset: Int): Long {
        val a = source[offset].toInt() and 0xFF
        val b = source[offset + 1].toInt() and 0xFF
        val c = source[offset + 2].toInt() and 0xFF
        val d = source[offset + 3].toInt() and 0xFF
        return (a or (b shl 8) or (c shl 16) or (d shl 24)).toLong() and 0xFFFFFFFFL
    }

    private fun parseTokens(raw: String): IntArray {
        if (raw.isEmpty()) return IntArray(0)
        val parts = raw.split(',')
        return IntArray(parts.size) { parts[it].toIntOrNull() ?: 0 }
    }

    private fun describe(e: Throwable): String = e.message ?: e.javaClass.simpleName
}
