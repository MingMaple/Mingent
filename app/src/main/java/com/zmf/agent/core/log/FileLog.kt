package com.zmf.agent.core.log

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 文件日志。
 *
 * 真机 adb logcat 无输出，调试依赖文件日志：写入外部私有目录 files/logs/agent.log，
 * 可用 adb pull 取回；超过 256KB 自动轮转，保留 3 代（agent.log / .1 / .2，合计 768KB）。
 *
 * 三把锁（对齐 journald「单文件 + 代数 + 总量」，调研 4.4）：单文件 256KB、代数 3、总量 768KB。
 * 有意不压缩：文本压缩后不可 grep（logrotate 实践），而日志页与排障入口都是 grep。
 *
 * 级别与门控（第四十一批）：行首带级别标（裁定 C，紧跟时间戳，旧格式 `[tag]` 前插一级别词，
 * 历史日志与新日志不可同构 grep 属已裁定代价）；调用点优先用 lambda 形式
 * `log(Lvl.INFO, tag) { "…" }`——级别判定先于字符串拼接（调研 §2.4）；
 * 旧字符串签名保留为增量迁移入口，级别取 [tagLevels] 缺省表。
 * 同模板限速与单会话预算在 [LogGate]。
 *
 * 采用「长驻句柄 + 每行一次 write」而不是队列 + 写线程：卡顿根因是每行 open/close，而不是 write；
 * open/close 在外部存储（sdcardfs/FUSE）上需几十至上百微秒，写入内核页缓存仅微秒级。
 * 该方案也保证进程被强杀时不丢失已写入字节：数据已在内核页缓存，进程终止仍会刷盘，
 * 仅断电或内核崩溃会丢失；BufferedOutputStream 会将已写数据转为用户态缓冲，进程被杀即丢失，故不使用。
 *
 * 代价：常驻一个 fd；轮转按 close → rename → reopen 执行（见 rotateLocked）。
 * 写操作在同一对象锁内串行化，锁内不执行 fsync；fsync 仅出现在 [flush]（崩溃处理器、onStop 与日志页使用）。
 */
object FileLog {

    /** 单文件上限：256KB（调研 4.4，journald「单文件大小」锁）。 */
    private const val MAX_BYTES = 256L * 1024L

    private const val FILE_NAME = "agent.log"

    /** 轮转链：agent.log → agent.log.1 → agent.log.2；连同当前文件共 3 代（总量 768KB）。 */
    private const val ROTATED_NAME_1 = "agent.log.1"

    private const val ROTATED_NAME_2 = "agent.log.2"

    /** 崩溃日志文件名；写入在 MainActivity 崩溃处理器，裁剪见 [trimCrashLog]。 */
    const val CRASH_NAME = "crash.log"

    /** crash.log 保留窗口：崩溃现场保留 7 天（裁定 B）。 */
    const val CRASH_KEEP_MS = 7L * 24L * 60L * 60L * 1000L

    /** crash.log 硬上限（调研 4.4：crash.log 256KB）。 */
    private const val CRASH_MAX_BYTES = 256 * 1024

    /** 级别开关的持久化键（SharedPreferences，不新增 appdata 下的 JSON，避免与备份白名单交互）。 */
    private const val PREFS_NAME = "log_settings"
    private const val PREF_MIN_LEVEL = "min_level"

    private val timeFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    /** 旧字符串签名的缺省级别表（调研 4.1）：这些 tag 的低价值行在 release 下默认关闭。 */
    private val tagLevels = mapOf(
        "mem" to Lvl.DEBUG,
        "cache" to Lvl.DEBUG,
        "snapshot" to Lvl.DEBUG,
        "float" to Lvl.DEBUG,
        "ui" to Lvl.DEBUG
    )

    /** 同模板限速、级别闸与单会话预算共用一个门（串行调用，无并发问题）。 */
    private val gate = LogGate()

    @Volatile
    private var logFile: File? = null

    /** 长驻追加流；null 表示尚未打开，或上次写入失败后已关闭（下次 log 时惰性重开）。 */
    private var stream: FileOutputStream? = null

    /**
     * 当前文件已写入的字节数（自行累加，不逐行 stat）。
     *
     * 仅在打开或轮转时用 file.length() 对齐一次，之后纯加法；stat 同样进入内核，
     * 与省去的 open/close 属于同类成本。
     */
    private var writtenBytes = 0L

    /**
     * 下次允许尝试轮转的字节阈值（初始为 MAX_BYTES）。
     *
     * rename 失败（目录只读或被占用）时文件不会变小，后续每行仍会满足超限条件，
     * 导致逐行执行无意义的 close/rename/open。失败后将阈值后移一个 MAX_BYTES，
     * 最坏每 256KB 重试一次。
     */
    private var rotateLimit = MAX_BYTES

    /** 绑定日志文件（files/logs/agent.log），并读回级别开关；重复调用无副作用，未 init 时 [log] 静默丢弃。 */
    fun init(context: Context) {
        if (logFile == null) logFile = File(logDir(context), FILE_NAME)
        // 级别缺省：debug 构建放开 DEBUG，release 只留 INFO 以上；设置页开关（若已设）覆盖缺省
        val prefs = runCatching {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }.getOrNull()
        val saved = prefs?.getString(PREF_MIN_LEVEL, null)
        gate.minLevel = when {
            saved != null -> runCatching { Lvl.valueOf(saved) }.getOrDefault(defaultMinLevel())
            else -> defaultMinLevel()
        }
    }

    /** 级别开关（下一批接设置页 UI）：持久化到 SharedPreferences，进程内立即生效。 */
    fun setMinLevel(context: Context?, level: Lvl) {
        gate.minLevel = level
        if (context != null) {
            runCatching {
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putString(PREF_MIN_LEVEL, level.name).apply()
            }
        }
    }

    private fun defaultMinLevel(): Lvl =
        if (com.zmf.agent.BuildConfig.DEBUG) Lvl.DEBUG else Lvl.INFO

    /** 门控查询：调用点可先判一次再自行拼接（等价于 lambda 形式的显式写法）。 */
    fun enabled(level: Lvl, sessionId: String = ""): Boolean = gate.passesLevel(level, sessionId)

    /**
     * 日志目录：外部私有目录 files/logs/（不存在时创建）。
     *
     * 目录按需创建：日志页可能随时打开，不能假设 init() 已执行。
     * getExternalFilesDir 在外部存储未挂载时返回 null，此时退回内部 filesDir，
     * 避免 File(null, "logs") 解析出相对路径。
     */
    fun logDir(context: Context): File {
        val app = context.applicationContext
        val dir = File(app.getExternalFilesDir(null) ?: app.filesDir, "logs")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /**
     * 记录一条日志（旧字符串签名，增量迁移入口）：级别取 [tagLevels] 缺省表，其余 INFO。
     *
     * 注意：本签名的字符串在调用点已拼完，级别判定只省写入、不省拼串；
     * 新调用点一律用 [log] 的 lambda 重载。
     */
    @Synchronized
    fun log(tag: String, message: String, sessionId: String = "", agentId: String = "") {
        log(tagLevels[tag] ?: Lvl.INFO, tag, sessionId, agentId) { message }
    }

    /**
     * 记录一条日志（lambda 重载）：级别判定先于 [message] 求值，DEBUG 被门控时拼串不发生。
     *
     * [message] 必须是最后一个参数：尾随 lambda 写法 `log(Lvl.INFO, "tag") { … }` 依赖这一点。
     *
     * P31：[sessionId] / [agentId] 是结构化归属字段（非空时写入 `[sid=…][sa=…]`）：
     * 给定会话 id 可一行 grep 筛出该会话全部日志；子智能体同理。
     */
    @Synchronized
    fun log(level: Lvl, tag: String, sessionId: String = "", agentId: String = "", message: () -> String) {
        // 未 init 时静默丢弃：日志失败不应影响调用方
        if (logFile == null) return
        // 第一级闸先于字符串拼接：被门控时 message() 不执行
        if (!gate.passesLevel(level, sessionId)) return
        val text = message()
        writeGated(level, tag, text, sessionId, agentId)
    }

    /**
     * 第二级闸（同模板限速）+ 实际写入。窗口内被省略的条数由下一窗口首条带出：
     * 「…（同模板 N 次已省略，窗口 60s）」。
     */
    private fun writeGated(level: Lvl, tag: String, text: String, sessionId: String, agentId: String) {
        val carried = gate.template(level, tag, text, sessionId)
        if (carried < 0) return
        val line = if (carried > 0) {
            text + "（同模板 " + carried + " 次已省略，窗口 " + LogGate.WINDOW_MS / 1000 + "s）"
        } else {
            text
        }
        write(level, tag, line, sessionId, agentId)
    }

    /** 拼行 → 编码 → 一次 write → 记账会话预算。要求调用方已持对象锁且已过两级门。 */
    private fun write(level: Lvl, tag: String, message: String, sessionId: String, agentId: String) {
        val bytes = (format(level, tag, message, sessionId, agentId) + '\n').toByteArray(Charsets.UTF_8)
        try {
            val file = logFile ?: return
            if (stream == null) openLocked(file)
            if (writtenBytes + bytes.size > rotateLimit) {
                rotateLocked(file)
                // 轮转后 writtenBytes 归零；未归零说明 rename 失败，将阈值后移，避免逐行重试
                if (writtenBytes + bytes.size > rotateLimit) rotateLimit = writtenBytes + MAX_BYTES
            }
            val out = stream ?: return
            out.write(bytes)
            writtenBytes += bytes.size
            gate.onWritten(sessionId, bytes.size)
        } catch (e: Exception) {
            // 磁盘满、文件被外部删除或挂载点卸载时关闭流，下次惰性重开。
            // 日志失败不得影响业务流程，故忽略异常且不重试（重试会演变为循环）
            closeLocked()
        }
    }

    /**
     * 把用户态缓冲推给内核，并做一次 fsync。
     *
     * 仅关键路径调用：崩溃处理器（崩溃前保底）、MainActivity.onStop（从最近任务移除）、日志页读取前。
     * fsync 为毫秒级真实等待，置于热路径等同于同步写盘。
     *
     * [timeoutMs] 仅为保持调用点不变而保留：目前没有队列可等待，它不参与任何逻辑。
     */
    @Synchronized
    fun flush(timeoutMs: Long = 500L) {
        runCatching {
            val out = stream ?: return
            out.flush()
            // 仅此步骤可保证断电不丢失；平时 write 的字节已在页缓存，进程终止后仍会写入磁盘
            out.fd.sync()
        }
    }

    /**
     * 读取日志：最新的在最前，最多 [maxLines] 行。
     *
     * 按时间正序拼接后整体倒序：agent.log.2 / .1 为轮转后的内容，排在当前 agent.log 之前。
     * 仅保留末尾 maxLines 行（三个文件合计 768KB），日志页只展示 maxLines 行，
     * 无需将整份日志构造为 String 对象放入内存。
     *
     * 读取前仅 flush 流、不执行 fsync：读取的是本进程刚写入的页缓存，无需承担落盘开销。
     */
    @Synchronized
    fun readLines(context: Context, maxLines: Int = 2000): List<String> {
        if (maxLines <= 0) return emptyList()
        runCatching { stream?.flush() }
        val dir = logDir(context)
        val kept = ArrayDeque<String>()
        for (name in listOf(ROTATED_NAME_2, ROTATED_NAME_1, FILE_NAME)) {
            val file = File(dir, name)
            if (!file.isFile) continue
            runCatching {
                file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEach { line ->
                        if (kept.size == maxLines) kept.removeFirst()
                        kept.addLast(line)
                    }
                }
            }
        }
        return kept.reversed()
    }

    /**
     * 裁剪 crash.log（裁定 B：崩溃现场保留 7 天）。
     *
     * 崩溃处理器每次写入后调用，两步：
     * 1. 按块（时间戳行起头的完整崩溃记录）裁掉 7 天前的旧现场；
     * 2. 剩余仍超过 [CRASH_MAX_BYTES] 时从最旧整块丢弃（保留最新现场）。
     *
     * 有意不做轮转备份：crash.log.1 会让「logs 目录总量」超出 768KB + crash 256KB 的封顶口径。
     * 解析失败的行（无时间戳或时间戳不合法）随其后最近的块保留，不因裁剪丢数据。
     */
    @Synchronized
    fun trimCrashLog(context: Context) {
        val file = File(logDir(context), CRASH_NAME)
        if (!file.isFile) return
        runCatching {
            val text = file.readText(Charsets.UTF_8)
            if (text.isEmpty()) return
            val stampFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
            val header = Regex("^\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3}")
            val blocks = ArrayList<Pair<Long?, String>>()
            var current: StringBuilder? = null
            var currentAt: Long? = null
            for (line in text.lineSequence()) {
                val matched = header.find(line)?.value
                if (matched != null) {
                    current?.let { blocks.add(currentAt to it.toString()) }
                    current = StringBuilder(line).append('\n')
                    currentAt =
                        runCatching { stampFormat.parse(matched).time }.getOrNull()
                } else if (current != null) {
                    current!!.append(line).append('\n')
                }
            }
            current?.let { blocks.add(currentAt to it.toString()) }
            val cutoff = System.currentTimeMillis() - CRASH_KEEP_MS
            var kept = blocks.filter { (blockAt, _) -> blockAt == null || blockAt >= cutoff }
            var out = kept.joinToString("") { it.second }
            // 硬上限：从最旧整块丢弃，直到 256KB 以内（至少保留最新一块）
            while (kept.size > 1 && out.toByteArray(Charsets.UTF_8).size > CRASH_MAX_BYTES) {
                kept = kept.drop(1)
                out = kept.joinToString("") { it.second }
            }
            if (out.isEmpty()) {
                file.delete()
            } else if (out != text) {
                file.writeText(out, Charsets.UTF_8)
            }
        }
    }

    /**
     * 清空日志：先关闭流再删除文件。
     *
     * 顺序不可颠倒：流打开时删除文件，后续 write 会写入已被 unlink 的 inode，
     * 文件系统中不可见但日志仍占用空间，形成「写入成功却无法打开」的问题。
     * 有意不重置 logFile：下次 log() 会惰性重开并重建 agent.log，无需重启进程。
     *
     * 第四十一批（裁定 B）：crash.log 一并纳入清理——一键清日志的用户意图是清现场；
     * 日常的崩溃现场保留由 [trimCrashLog] 的 7 天窗口保证，不依赖 clear() 不删它。
     */
    @Synchronized
    fun clear(context: Context) {
        closeLocked()
        writtenBytes = 0L
        val dir = logDir(context)
        for (name in listOf(FILE_NAME, ROTATED_NAME_1, ROTATED_NAME_2, CRASH_NAME)) {
            runCatching { File(dir, name).delete() }
        }
    }

    // ---- 内部：以下函数都要求调用方已持有对象锁 ----

    /** 惰性打开追加流，并把字节计数对齐到文件的真实长度。 */
    private fun openLocked(file: File) {
        runCatching {
            file.parentFile?.mkdirs()
            stream = FileOutputStream(file, true)
            writtenBytes = file.length()
            // 新文件（含轮转后重开）复位阈值：上次失败后移的阈值不应延续到新文件
            if (writtenBytes == 0L) rotateLimit = MAX_BYTES
        }.onFailure {
            // 无法打开（目录被删、权限异常）时保持 null，等待下次重试
            closeLocked()
        }
    }

    /**
     * 轮转：close → 链式 rename → reopen。
     *
     * 顺序不可颠倒：流打开时改名，写入会继续落到已改名的 inode，新文件始终为空，
     * 表现为日志停止输出，因此必须先关闭旧句柄再以新路径重新打开。
     */
    private fun rotateLocked(file: File) {
        closeLocked()
        val backup1 = File(file.parentFile, ROTATED_NAME_1)
        val backup2 = File(file.parentFile, ROTATED_NAME_2)
        runCatching { backup2.delete() }
        runCatching { if (backup1.exists()) backup1.renameTo(backup2) }
        runCatching { file.renameTo(backup1) }
        // reopen 会按真实长度重新对齐计数：rename 失败时文件仍在，从原文件末尾继续写入
        openLocked(file)
    }

    private fun closeLocked() {
        runCatching { stream?.close() }
        stream = null
    }

    /**
     * 拼一行：「MM-dd HH:mm:ss.SSS LEVEL [tag][sid=…][sa=…] message」。
     * 级别紧跟时间戳（裁定 C：级别落行首）；无归属时省略 sid/sa 段；不带换行，由调用方补。
     */
    private fun format(level: Lvl, tag: String, message: String, sessionId: String = "", agentId: String = ""): String {
        val stamp = synchronized(timeFormat) { timeFormat.format(Date()) }
        val line = StringBuilder(stamp).append(' ').append(level.name)
            .append(" [").append(tag).append(']')
        if (sessionId.isNotEmpty()) line.append("[sid=").append(sessionId).append(']')
        if (agentId.isNotEmpty()) line.append("[sa=").append(agentId).append(']')
        line.append(' ').append(message)
        return line.toString()
    }
}
