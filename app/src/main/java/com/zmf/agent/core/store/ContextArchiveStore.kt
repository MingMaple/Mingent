package com.zmf.agent.core.store

import android.content.Context
import com.zmf.agent.core.AppPaths
import com.zmf.agent.core.log.FileLog
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * 一条上下文流水事件。
 *
 * 与台账（[com.zmf.agent.capability.context.ContextEventStore]）的分工：台账每会话只留 50 条、
 * 供设置页展示；流水按会话完整留档、供检索与取证。两者由同一次调用产生，字段口径一致，
 * 但保留策略不同，不能互相顶替。
 *
 * @param seq 会话内单调递增的事件号，由落盘层分配；轮转后继续递增，不重号
 * @param at 事件发生时刻（毫秒）
 * @param kind 事件类型：`compress`／`clear`／`fallback`／`offload`；本阶段只写前三种
 * @param role 定位锚点消息的角色；没有锚点（如退兜底）时为空串
 * @param tool 锚点消息是工具结果时的工具名；其余为空串
 * @param ok 本次动作是否成功
 * @param from 本次涉及的消息区间起点（含）
 * @param to 本次涉及的消息区间终点（不含）；也是本次动作之后的新分界
 * @param chars 区间内的正文字符数合计，用于判断这次动作涉及多少原文
 * @param preview 定位用原文：取区间末条消息正文的前 200 字
 * @param ref 锚点消息在会话文件里的下标（`mno`）；无锚点为 -1
 * @param note 一句话说明；清空与恢复靠它区分场景（「预期未命中」等），其余事件为空串
 */
data class ContextFlowEvent(
    val seq: Long,
    val at: Long,
    val kind: String,
    val role: String = "",
    val tool: String = "",
    val ok: Boolean = true,
    val from: Int = 0,
    val to: Int = 0,
    val chars: Int = 0,
    val preview: String = "",
    val ref: Int = -1,
    val note: String = ""
)

/**
 * 待写入的流水事件：`seq` 由落盘层按会话递增分配，调用方不自行编号。
 *
 * 理由：编号必须在「同一份文件」内唯一且连续，只有落盘层知道当前文件的末尾事件号；
 * 让调用方（`ContextState`）自己维护计数器，轮转与进程重启后会重号，检索的 `around` 随之错位。
 */
data class ContextFlowDraft(
    val at: Long,
    val kind: String,
    val role: String = "",
    val tool: String = "",
    val ok: Boolean = true,
    val from: Int = 0,
    val to: Int = 0,
    val chars: Int = 0,
    val preview: String = "",
    val ref: Int = -1,
    /** 一句话说明；空串不写入键（与其余可选字段同规则）。 */
    val note: String = ""
)

/**
 * 上下文产物的落盘层：`appdata/context/` 下的四类文件。
 *
 * ```text
 * context/events/<会话 id>.jsonl        一行一事件
 * context/events/<会话 id>.1.jsonl      轮转出的上一代（只保留一代，见 [MAX_GENERATIONS]）
 * context/capsule/<会话 id>.md          压缩胶囊，阶段 2 写入；本阶段只提供删除
 * context/handover/<会话 id>.md         清空前的交接件，清空写入并**保留**
 * ```
 *
 * 三类文件的删除口径不同，必须分开：
 * 删除会话时四类全删（含交接件）；清空上下文时只删流水与胶囊，交接件保留——
 * 它是清空之后唯一的「过去」，删掉就再也找不回这次清空前的结论。
 *
 * 为什么把「路径、行解析、轮转判定」从 [android.content.Context] 里拆出来：这些是纯文件逻辑，
 * 抽出后可直接用临时目录做 JVM 单测（轮转要写两万条，用真实阈值跑一遍太慢）。
 * 带 `Context` 的函数只负责定位根目录，逻辑一律下沉到接收 `File` 的内部重载。
 *
 * 失败策略：写失败只记日志、返回 -1，不抛异常。流水是排查用的观察数据，
 * 磁盘满时拦住对话请求的代价远大于少一条事件。
 */
object ContextArchiveStore {

    private const val TAG = "ctx-archive"

    /** 四类产物所在的子目录名。 */
    internal const val EVENTS_DIR = "events"
    internal const val CAPSULE_DIR = "capsule"
    internal const val HANDOVER_DIR = "handover"

    /** 旧胶囊的归档目录（按会话分子目录）。与已撤除的「清空前全文副本」无关，两者曾共用这个名字。 */
    internal const val ARCHIVE_DIR = "archive"

    /** 单会话流水的条数上限：先到者轮转。 */
    internal const val MAX_EVENTS = 20_000L

    /** 单会话流水的字节上限（8 MB）：先到者轮转。 */
    internal const val MAX_BYTES = 8L * 1024L * 1024L

    /** 除活文件外保留几代：1 代，即 `events/` 下最多 2 份文件。 */
    private const val MAX_GENERATIONS = 1

    /** 交接件上一份的备份后缀：`<会话 id>.md.bak`。 */
    internal const val HANDOVER_BAK_SUFFIX = ".bak"

    /**
     * 旧胶囊归档保留几代：3 代。
     *
     * 口径与 `dsh-handover` 1.1.5 的「锚点备份保留 3 代」对齐：胶囊是压缩后的锚点，
     * 留 3 代即可回看「最近三次压缩各自留下了什么」，再往前的内容已可由流水重建。
     * 只裁归档份，活文件与正文上限不受影响。
     */
    internal const val MAX_CAPSULE_GENERATIONS = 3

    /** 预览的字数上限：与论文 §5.3 一致，再长对定位没有帮助。 */
    internal const val PREVIEW_CHARS = 200

    /** 读文件首尾各取多少字节；单条事件不超过 1 KB，这个窗口足够取到完整行。 */
    private const val TAIL_WINDOW = 64 * 1024

    /**
     * 文件名白名单：纯数字 id + `.md` / `.jsonl`。
     *
     * 备份导出与导入共用这一条判据：导出只收它，导入只认它。放宽成任意名字等于
     * 让备份包可以往 `appdata/context/` 写任意文件。
     */
    private val FILE_NAME_REGEX = Regex("^[0-9]+\\.(md|jsonl)$")

    /** 各子目录允许的扩展名：流水只收 `.jsonl`，胶囊与交接件只收 `.md`。 */
    private val SUBDIR_SUFFIX = mapOf(
        EVENTS_DIR to ".jsonl",
        CAPSULE_DIR to ".md",
        HANDOVER_DIR to ".md",
        HandoverArtifactStore.ANCHOR_DIR to ".md",
        HandoverArtifactStore.SNAPSHOT_DIR to ".md"
    )

    /** 每个活文件的统计缓存：键为文件绝对路径，清除与轮转时作废。 */
    private val statsCache = HashMap<String, FileStats>()

    /**
     * 全局改写代号：任何一次写入、清除或外部改写（备份导入）都会推进。
     *
     * 检索索引按它判断缓存是否过期：只比对事件表本身无法发现「同条数、同首尾号但内容已换」的
     * 外部改写，而备份导入正是这种情形。取值是进程内的，不落盘——重启后索引本来就要重建。
     */
    @Volatile
    private var generation = 0L

    /** 一份活文件的统计：用于判断是否需要轮转，不必每次全量扫描。 */
    private class FileStats(val firstSeq: Long, val lastSeq: Long, val lines: Long, val bytes: Long)

    /** 上下文产物根目录：`appdata/context`（按需创建）。 */
    fun rootDir(context: Context): File {
        val dir = File(AppPaths.dataDir(context), "context")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /** 当前改写代号；检索索引把它并入缓存指纹。 */
    fun generation(): Long = generation

    /**
     * 推进改写代号。供绕过本层直接写文件的调用方使用（目前只有备份导入）：
     * 不推进则本进程内的旧索引会继续命中，检索到导入前的内容。
     */
    fun bumpGeneration() {
        generation++
    }

    // ================= 写入 =================

    /**
     * 追加一条流水事件，返回分配的事件号；写失败返回 -1。
     *
     * 台账与流水由 `ContextState.recordContextEvent` 同一次调用写入，本函数只负责流水一半。
     */
    fun append(context: Context, sessionId: String, draft: ContextFlowDraft): Long =
        appendTo(rootDir(context), sessionId, draft)

    /** [File] 版本，供单测驱动临时目录。 */
    @Synchronized
    internal fun appendTo(
        root: File,
        sessionId: String,
        draft: ContextFlowDraft,
        maxEvents: Long = MAX_EVENTS,
        maxBytes: Long = MAX_BYTES
    ): Long {
        if (sessionId.isBlank()) return -1L
        val dir = File(root, EVENTS_DIR)
        val file = File(dir, sessionId + ".jsonl")
        return try {
            if (!dir.exists()) dir.mkdirs()
            var stats = statsOf(file)
            if (needsRotation(stats.lines, stats.bytes, maxEvents, maxBytes)) {
                // 轮转后事件号必须接着上一代继续：重置为 0 会让新文件从 1 开始，两代重号，
                // 检索的 around 与排序随即错位。因此只清条数与字节，保留末号作基数。
                val base = stats.lastSeq
                rotate(file)
                stats = FileStats(0L, base, 0L, 0L)
            }
            val seq = stats.lastSeq + 1L
            val line = toLine(draft, seq) + "\n"
            val bytes = line.toByteArray(Charsets.UTF_8)
            FileOutputStream(file, true).use { out ->
                out.write(bytes)
                out.flush()
                // 事件稀少（只在压缩、清空、兜底时写），逐条落盘换「重启后仍可检索」
                out.fd.sync()
            }
            val first = if (stats.firstSeq == 0L) seq else stats.firstSeq
            statsCache[file.absolutePath] = FileStats(first, seq, stats.lines + 1L, stats.bytes + bytes.size)
            generation++
            seq
        } catch (e: Exception) {
            FileLog.log(TAG, "写入上下文流水失败（" + sessionId + "）：" + describe(e))
            -1L
        }
    }

    // ================= 读取 =================

    /** 读某会话的流水（含轮转出的上一代），按事件号升序；文件不存在时返回空列表。 */
    fun read(context: Context, sessionId: String): List<ContextFlowEvent> =
        readFrom(rootDir(context), sessionId)

    /** [File] 版本，供单测驱动临时目录。 */
    internal fun readFrom(root: File, sessionId: String): List<ContextFlowEvent> {
        if (sessionId.isBlank()) return emptyList()
        val dir = File(root, EVENTS_DIR)
        val events = ArrayList<ContextFlowEvent>()
        var bad = 0
        // 先读旧一代再读活文件：两代事件号连续，合并后统一排序即可
        for (name in generationNames(sessionId).asReversed()) {
            val file = File(dir, name)
            if (!file.isFile) continue
            try {
                file.forEachLine(Charsets.UTF_8) { line ->
                    if (line.isBlank()) return@forEachLine
                    val event = parseLine(line)
                    if (event == null) bad++ else events.add(event)
                }
            } catch (e: Exception) {
                FileLog.log(TAG, "读取上下文流水失败（" + name + "）：" + describe(e))
            }
        }
        if (bad > 0) FileLog.log(TAG, "上下文流水有 " + bad + " 行无法解析，已跳过（" + sessionId + "）")
        events.sortBy { it.seq }
        return events
    }

    // ================= 胶囊 =================

    /**
     * 写一份胶囊：只留最新一份，旧份挪进 `archive/<会话 id>/<时间戳>.md`。
     *
     * 先写 `.tmp` 再改名：磁盘满或进程被杀时不会留下半份，上一份可用胶囊仍然完好。
     * 写失败只记日志并返回 false——胶囊是交接件，写不成也不该拦住本轮对话。
     *
     * 正文由 `CapsuleWriter.render` 拼好；本层只负责落盘与归档，不解释内容。
     */
    fun writeCapsule(
        context: Context,
        sessionId: String,
        content: String,
        at: Long = System.currentTimeMillis()
    ): Boolean = writeCapsuleTo(rootDir(context), sessionId, content, at)

    /** [File] 版本，供单测驱动临时目录。 */
    @Synchronized
    internal fun writeCapsuleTo(root: File, sessionId: String, content: String, at: Long): Boolean {
        if (sessionId.isBlank() || content.isEmpty()) return false
        val dir = File(root, CAPSULE_DIR)
        val file = File(dir, sessionId + ".md")
        val tmp = File(dir, sessionId + ".md.tmp")
        return try {
            if (!dir.exists()) dir.mkdirs()
            // 上一轮中断留下的半份（.tmp）先清掉，避免它被当作「待完成的写入」
            if (tmp.isFile) deleteFile(tmp)
            tmp.writeText(content, Charsets.UTF_8)
            if (file.isFile) archiveCapsule(root, sessionId, file, at)
            if (!tmp.renameTo(file)) {
                // 个别卷上 rename 不覆盖已存在目标：删掉目标再试一次，仍失败即放弃
                deleteFile(file)
                if (!tmp.renameTo(file)) {
                    deleteFile(tmp)
                    FileLog.log(TAG, "胶囊改名失败，已撤回半份：" + sessionId)
                    return false
                }
            }
            generation++
            true
        } catch (e: Exception) {
            deleteFile(tmp)
            FileLog.log(TAG, "写入胶囊失败（" + sessionId + "）：" + describe(e))
            false
        }
    }

    /**
     * 旧胶囊进 `archive/<会话 id>/`：时间戳重名时顺延 1 毫秒，宁可多一份也不覆盖。
     *
     * 归档后按 [MAX_CAPSULE_GENERATIONS] 裁掉更早的份：只在「这一次确实归档成功」之后裁，
     * 复制失败时不动既有归档，避免一次失败连带删掉历史。
     */
    private fun archiveCapsule(root: File, sessionId: String, file: File, at: Long) {
        try {
            val dir = File(File(root, ARCHIVE_DIR), sessionId)
            if (!dir.exists()) dir.mkdirs()
            var stamp = at
            var target = File(dir, stamp.toString() + ".md")
            while (target.exists()) {
                stamp++
                target = File(dir, stamp.toString() + ".md")
            }
            file.copyTo(target, overwrite = false)
            pruneCapsuleArchive(dir)
        } catch (e: Exception) {
            FileLog.log(TAG, "胶囊旧份归档失败（" + sessionId + "）：" + describe(e))
        }
    }

    /**
     * 只留最新的 [MAX_CAPSULE_GENERATIONS] 份归档，更早的删掉。
     *
     * 文件名是归档时刻的毫秒时间戳（重名时顺延），按名字里的数值降序即为「新→旧」。
     * 只认 `.md`：本目录只存胶囊归档，`.jsonl` 即便同名格式也不属于这里，删它属于越界操作。
     */
    private fun pruneCapsuleArchive(dir: File) {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".md") && FILE_NAME_REGEX.matches(f.name) } ?: return
        val ordered = files.sortedByDescending { it.name.substringBefore('.').toLongOrNull() ?: 0L }
        if (ordered.size <= MAX_CAPSULE_GENERATIONS) return
        for (old in ordered.drop(MAX_CAPSULE_GENERATIONS)) deleteFile(old)
        FileLog.log(TAG, "胶囊归档只保留 " + MAX_CAPSULE_GENERATIONS + " 代，已裁掉 " + (ordered.size - MAX_CAPSULE_GENERATIONS) + " 份")
    }

    /** 胶囊文件（只读定位；不存在返回 null）。 */
    fun capsuleFile(context: Context, sessionId: String): File? {
        if (sessionId.isBlank()) return null
        val file = File(File(rootDir(context), CAPSULE_DIR), sessionId + ".md")
        return if (file.isFile) file else null
    }

    // ================= 交接件与归档副本 =================

    /**
     * 写一份交接件：`context/handover/<会话 id>.md`。
     *
     * 与胶囊同款的写入方式（先写 `.tmp` 再改名），差别只有一处：改名之前把上一份复制成
     * `<会话 id>.md.bak`。交接件是破坏性动作的唯一凭据，写坏一份不该连上一份一起丢。
     *
     * 失败只记日志并返回 false——调用方据此中止清空（清空的前置条件就是本函数返回 true）。
     */
    fun writeHandover(context: Context, sessionId: String, content: String): Boolean =
        writeHandoverTo(rootDir(context), sessionId, content)

    /** [File] 版本，供单测驱动临时目录。 */
    @Synchronized
    internal fun writeHandoverTo(root: File, sessionId: String, content: String): Boolean {
        if (sessionId.isBlank() || content.isBlank()) return false
        val dir = File(root, HANDOVER_DIR)
        val file = File(dir, sessionId + ".md")
        val tmp = File(dir, sessionId + ".md.tmp")
        return try {
            if (!dir.exists()) dir.mkdirs()
            // 上一轮中断留下的半份先清掉，避免它被当成「待完成的写入」
            if (tmp.isFile) deleteFile(tmp)
            tmp.writeText(content, Charsets.UTF_8)
            if (file.isFile) {
                file.copyTo(File(dir, sessionId + ".md" + HANDOVER_BAK_SUFFIX), overwrite = true)
            }
            if (!tmp.renameTo(file)) {
                deleteFile(file)
                if (!tmp.renameTo(file)) {
                    deleteFile(tmp)
                    FileLog.log(TAG, "交接件改名失败，已撤回半份：" + sessionId)
                    return false
                }
            }
            generation++
            true
        } catch (e: Exception) {
            deleteFile(tmp)
            FileLog.log(TAG, "写入交接件失败（" + sessionId + "）：" + describe(e))
            false
        }
    }

    /** 交接件（只读定位；不存在返回 null）。清空完成后的提示条按它跳预览。 */
    fun handoverFile(context: Context, sessionId: String): File? {
        if (sessionId.isBlank()) return null
        val file = File(File(rootDir(context), HANDOVER_DIR), sessionId + ".md")
        return if (file.isFile) file else null
    }

    /**
     * 清空上下文时清除「供助手检索的内容」：流水两代 + 胶囊。
     *
     * 与 [clear] 的区别只在交接件：清空保留交接件（它是清空后唯一的凭据），
     * 删除会话才连交接件一起删。两处若合并成一个方法，早晚会有一边删错。
     *
     * 失败返回 false：清空流程据此中止，正文与字段保持原样——宁可这次不清，
     * 也不要留下「流水已清、摘要没换」的半截状态。
     */
    fun clearRetrievalProducts(context: Context, sessionId: String): Boolean =
        clearRetrievalProductsIn(rootDir(context), sessionId)

    /** [File] 版本，供单测驱动临时目录。 */
    @Synchronized
    internal fun clearRetrievalProductsIn(root: File, sessionId: String): Boolean {
        if (sessionId.isBlank()) return false
        return try {
            val eventsDir = File(root, EVENTS_DIR)
            for (name in generationNames(sessionId)) {
                deleteFile(File(eventsDir, name))
            }
            statsCache.remove(File(eventsDir, sessionId + ".jsonl").absolutePath)
            deleteFile(File(File(root, CAPSULE_DIR), sessionId + ".md"))
            // 代际自增：检索层据此丢弃内存里的旧条目，否则清完仍能命中已删的流水
            generation++
            true
        } catch (e: Exception) {
            FileLog.log(TAG, "清除检索产物失败（" + sessionId + "）：" + describe(e))
            false
        }
    }

    // ================= 删除 =================

    /**
     * 删除该会话的三类上下文产物：流水两代、胶囊、交接件。
     *
     * 幂等：文件不存在直接跳过；失败只记日志。`SessionRecords.purge` 与界面删除路径都必须调用它，
     * 漏一处即「会话已删、流水仍可检索」，这也是检索端把「会话不存在」判成
     * `E_SESSION_NOT_FOUND` 而不是空结果的原因。
     */
    fun clear(context: Context, sessionId: String) {
        clearIn(rootDir(context), sessionId)
    }

    /** [File] 版本，供单测驱动临时目录。 */
    @Synchronized
    internal fun clearIn(root: File, sessionId: String) {
        if (sessionId.isBlank()) return
        if (!clearRetrievalProductsIn(root, sessionId)) return
        try {
            deleteFile(File(File(root, HANDOVER_DIR), sessionId + ".md"))
            // 旧胶囊归档按会话成目录，删会话时一并清掉；它不含正文副本
            deleteTree(File(File(root, ARCHIVE_DIR), sessionId), 0)
            // 锚点与微快照是压缩派生物，删会话时一并清掉
            for (dir in listOf(HandoverArtifactStore.ANCHOR_DIR, HandoverArtifactStore.SNAPSHOT_DIR)) {
                deleteFile(File(File(root, dir), sessionId + ".md"))
                deleteTree(File(File(File(root, dir), "archive"), sessionId), 0)
            }
            generation++
        } catch (e: Exception) {
            FileLog.log(TAG, "清除交接件失败（" + sessionId + "）：" + describe(e))
        }
    }

    // ================= 轮转与纯逻辑 =================

    /** 是否该轮转：条数或字节先到者为准。 */
    internal fun needsRotation(lines: Long, bytes: Long, maxEvents: Long, maxBytes: Long): Boolean =
        lines >= maxEvents || bytes >= maxBytes

    /**
     * 轮转：活文件改名为 `<id>.1.jsonl`，覆盖上一代。
     *
     * 只保留一代（活文件 + 上一代共 2 份）：更早的内容已无检索价值，留着只是让备份变大。
     * 上一代不参与备份（备份白名单只认 `<数字>.jsonl`），所以它是「本机留档」而不是可迁移数据。
     */
    @Synchronized
    internal fun rotate(file: File): Boolean {
        val dir = file.parentFile ?: return false
        val base = file.name.removeSuffix(".jsonl")
        val target = File(dir, base + ".1.jsonl")
        statsCache.remove(file.absolutePath)
        return try {
            if (target.exists()) target.delete()
            if (file.renameTo(target)) {
                true
            } else {
                // 个别文件系统的 rename 不覆盖已有文件：复制成功后清空原文件，避免两份都留着
                file.copyTo(target, overwrite = true)
                file.delete()
                true
            }
        } catch (e: Exception) {
            FileLog.log(TAG, "上下文流水轮转失败（" + file.name + "）：" + describe(e))
            false
        }
    }

    /** 该会话在 `events/` 下的全部代次文件名：活文件在前，旧一代在后。 */
    private fun generationNames(sessionId: String): List<String> {
        val names = ArrayList<String>(MAX_GENERATIONS + 1)
        names.add(sessionId + ".jsonl")
        for (generation in 1..MAX_GENERATIONS) names.add(sessionId + "." + generation + ".jsonl")
        return names
    }

    /** 单行 JSON 解析；缺事件号或类型视为损坏行，返回 null。 */
    internal fun parseLine(line: String): ContextFlowEvent? {
        val obj = runCatching { JSONObject(line) }.getOrNull() ?: return null
        val seq = obj.optLong("seq", 0L)
        val kind = obj.optString("kind", "")
        if (seq <= 0L || kind.isEmpty()) return null
        return ContextFlowEvent(
            seq = seq,
            at = obj.optLong("at", 0L),
            kind = kind,
            role = obj.optString("role", ""),
            tool = obj.optString("tool", ""),
            ok = obj.optBoolean("ok", true),
            from = obj.optInt("from", 0),
            to = obj.optInt("to", 0),
            chars = obj.optInt("chars", 0),
            preview = obj.optString("preview", ""),
            ref = obj.optInt("ref", -1),
            note = obj.optString("note", "")
        )
    }

    /**
     * 一行事件的 JSON 文本。空字段不写入：绝大多数事件没有工具名与说明，
     * 逐行写空串会让流水体积翻倍，而缺键按空值读回，语义不变。
     */
    internal fun toLine(draft: ContextFlowDraft, seq: Long): String {
        val obj = JSONObject()
        obj.put("seq", seq)
        obj.put("at", draft.at)
        obj.put("kind", draft.kind)
        if (draft.role.isNotEmpty()) obj.put("role", draft.role)
        if (draft.tool.isNotEmpty()) obj.put("tool", draft.tool)
        obj.put("ok", draft.ok)
        obj.put("from", draft.from)
        obj.put("to", draft.to)
        obj.put("chars", draft.chars)
        if (draft.preview.isNotEmpty()) obj.put("preview", draft.preview)
        if (draft.ref >= 0) obj.put("ref", draft.ref)
        if (draft.note.isNotEmpty()) obj.put("note", draft.note)
        return obj.toString()
    }

    /** 文件名是否在备份白名单内（导出与导入共用）。 */
    internal fun fileNameAllowed(name: String): Boolean = FILE_NAME_REGEX.matches(name)

    /**
     * 备份导出清单：zip 内相对路径 → 源文件。
     *
     * `events`／`capsule`／`handover` 三类按白名单收集；`archive/` 整棵带上（只导出、不导入）。
     */
    internal fun backupEntries(root: File): List<Pair<String, File>> {
        val out = ArrayList<Pair<String, File>>()
        for ((sub, suffix) in SUBDIR_SUFFIX) {
            val files = File(root, sub).listFiles { f -> f.isFile && f.name.endsWith(suffix) && fileNameAllowed(f.name) }
                ?.sortedBy { it.name }
                ?: emptyList()
            for (file in files) out.add((sub + "/" + file.name) to file)
        }
        val archive = File(root, ARCHIVE_DIR)
        val sessionDirs = archive.listFiles { f -> f.isDirectory }?.sortedBy { it.name } ?: emptyList()
        for (dir in sessionDirs) {
            if (!fileNameAllowed(dir.name + ".jsonl")) continue
            val files = dir.listFiles { f -> f.isFile && fileNameAllowed(f.name) }?.sortedBy { it.name }
                ?: emptyList()
            for (file in files) out.add((ARCHIVE_DIR + "/" + dir.name + "/" + file.name) to file)
        }
        return out
    }

    /**
     * 备份导入的落点解析：通过校验返回目标文件，否则返回 null（由调用方计入跳过）。
     *
     * 只接受 `<子目录>/<白名单文件名>` 两段，子目录必须是三类之一，扩展名与该类匹配。
     * 这是「带 `/` 即拒绝」在 `data/context/` 段的唯一放宽点，比 `data/sessions/` 多一层
     * 子目录校验，不得再放宽成任意路径。
     */
    internal fun importTarget(root: File, relative: String): File? {
        val parts = relative.split('/')
        if (parts.size != 2) return null
        val suffix = SUBDIR_SUFFIX[parts[0]] ?: return null
        val name = parts[1]
        if (!fileNameAllowed(name) || !name.endsWith(suffix)) return null
        return File(File(root, parts[0]), name)
    }

    /**
     * 导入流水前逐行校验：坏行丢弃、好行保留。
     *
     * 全部行都合法时返回原字节（不为校验而重组文件）；有坏行时返回过滤后的字节；
     * 一行都不剩返回 null，由调用方按「该文件损坏」跳过，不落一个空文件。
     */
    internal fun sanitizeEvents(bytes: ByteArray): ByteArray? {
        val text = String(bytes, Charsets.UTF_8)
        val lines = text.split('\n')
        var bad = 0
        val kept = ArrayList<String>(lines.size)
        for (line in lines) {
            if (line.isBlank()) continue
            if (parseLine(line) == null) bad++ else kept.add(line)
        }
        if (kept.isEmpty()) return null
        if (bad == 0) return bytes
        return (kept.joinToString("\n") + "\n").toByteArray(Charsets.UTF_8)
    }

    // ================= 文件辅助 =================

    /** 读文件统计；缓存命中直接返回。首尾行解析失败（损坏或超长行）时退回全量扫描。 */
    private fun statsOf(file: File): FileStats {
        if (!file.isFile || file.length() == 0L) return FileStats(0L, 0L, 0L, 0L)
        statsCache[file.absolutePath]?.let { return it }
        val bytes = file.length()
        val first = firstLine(file)?.let { parseLine(it)?.seq }
        val last = lastLine(file)?.let { parseLine(it)?.seq }
        val stats = if (first != null && last != null && last >= first) {
            FileStats(first, last, last - first + 1L, bytes)
        } else {
            // 首尾不可解析说明文件被外部改动过：按行全量数一遍，宁可慢一次也不让上限失效
            var count = 0L
            var min = Long.MAX_VALUE
            var max = 0L
            runCatching {
                file.forEachLine(Charsets.UTF_8) { line ->
                    val event = parseLine(line)
                    if (event != null) {
                        count++
                        if (event.seq < min) min = event.seq
                        if (event.seq > max) max = event.seq
                    }
                }
            }
            FileStats(if (count > 0L) min else 0L, max, count, bytes)
        }
        statsCache[file.absolutePath] = stats
        return stats
    }

    private fun firstLine(file: File): String? = try {
        RandomAccessFile(file, "r").use { raf ->
            val size = minOf(raf.length(), TAIL_WINDOW.toLong()).toInt()
            if (size <= 0) return null
            val buf = ByteArray(size)
            raf.readFully(buf)
            String(buf, Charsets.UTF_8).substringBefore('\n').takeIf { it.isNotBlank() }
        }
    } catch (e: Exception) {
        null
    }

    private fun lastLine(file: File): String? = try {
        RandomAccessFile(file, "r").use { raf ->
            val length = raf.length()
            if (length <= 0L) return null
            val size = minOf(length, TAIL_WINDOW.toLong()).toInt()
            val buf = ByteArray(size)
            raf.seek(length - size)
            raf.readFully(buf)
            val text = String(buf, Charsets.UTF_8).trimEnd('\n')
            if (text.isEmpty()) return null
            val cut = text.lastIndexOf('\n')
            when {
                cut >= 0 -> text.substring(cut + 1)
                // 窗口不足全文且没有换行：当前行开头被截断，交给调用方退回全量扫描
                size < length -> null
                else -> text
            }
        }
    } catch (e: Exception) {
        null
    }

    private fun deleteFile(file: File) {
        if (file.exists() && !file.delete()) {
            FileLog.log(TAG, "删除上下文产物失败：" + file.absolutePath)
        }
    }

    /**
     * 递归删除目录；[depth] 上限防止异常目录结构（软链接回环）导致无限递归。
     * 归档目录由本应用创建，正常层级只有两层。
     */
    private fun deleteTree(dir: File, depth: Int) {
        if (!dir.exists()) return
        if (depth > 8) {
            FileLog.log(TAG, "归档目录层级异常，停止递归删除：" + dir.absolutePath)
            return
        }
        val children = dir.listFiles()
        if (children != null) {
            for (child in children) {
                if (child.isDirectory) deleteTree(child, depth + 1) else deleteFile(child)
            }
        }
        if (!dir.delete()) FileLog.log(TAG, "删除归档目录失败：" + dir.absolutePath)
    }

    private fun describe(e: Throwable): String = e.message ?: e.javaClass.simpleName
}
