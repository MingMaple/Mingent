package com.zmf.agent.infra.backup

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Xml
import com.zmf.agent.core.AppPaths
import com.zmf.agent.core.log.FileLog
import com.zmf.agent.core.store.ContextArchiveStore
import com.zmf.agent.core.store.SessionStore
import com.zmf.agent.core.store.ZstdFrames
import com.zmf.agent.infra.terminal.TerminalEnv
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.StringReader
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** 导出选项。 */
data class BackupOptions(
    val includeTerminal: Boolean = false,
    val includeLogs: Boolean = false,
    val includeMemory: Boolean = false
)

/** 备份清单（zip 里的 backup-manifest.json）。 */
data class BackupManifest(
    val format: Int,
    val applicationId: String,
    val versionName: String,
    val exportedAt: Long,
    val sections: List<String>
)

/** 导入结果：每段一行说明。 */
data class ImportReport(
    val restored: List<String>,
    val skipped: List<String>,
    val failed: List<String>
)

/**
 * 用户数据备份（导出 / 预览清单 / 导入）。
 *
 * 只依赖 JDK 自带的 java.util.zip、org.json 和 android.util.Xml，不引新依赖。
 * zip 内的包结构：
 *
 *   backup-manifest.json   清单：format / applicationId / versionName / exportedAt / sections
 *   data/<name>.json       应用自己的 JSON（sessions.json / queues.json / workspaces.json / stats.json 等）
 *   data/sessions/<id>.jsonl  每会话事件流（原样字节，导入端逐文件校验）
 *   prefs/<name>.xml       SharedPreferences（app_prefs.xml 导出前已删掉 api_key 那一条）
 *   workspace/             默认工作区文件（externalFilesDir/workspace，递归全部子目录）
 *   workspaces/            自建工作区文件（externalFilesDir/workspaces，递归全部子目录）
 *   logs/                  文件日志（externalFilesDir/logs，递归全部子目录）
 *   memory/                记忆数据（filesDir/mingmem/_Data，不含内核程序）
 *   terminal/              终端环境（filesDir/usr 递归全部子目录、common.sh、setup_fake_sysdata.sh）
 *
 * 原则：
 * - 耗时操作全部在 [Dispatchers.IO] 上执行，执行过程中回调进度（百分比与阶段文案）；
 * - 导入**每段独立成败**：某段损坏不影响其他段，结果逐条进入 [ImportReport]；
 * - 不抛给界面：只有整个包根本读不了才返回 Result.failure。
 */
object BackupArchive {

    /** 当前程序能认的最高格式号。 */
    const val FORMAT = 1

    private const val TAG = "backup"

    /** zip 里的清单文件名。 */
    private const val MANIFEST_NAME = "backup-manifest.json"

    private const val PREFIX_DATA = "data/"
    private const val PREFIX_PREFS = "prefs/"
    private const val PREFIX_WORKSPACE = "workspace/"
    private const val PREFIX_WORKSPACES = "workspaces/"
    private const val PREFIX_LOGS = "logs/"
    private const val PREFIX_TERMINAL = "terminal/"
    private const val PREFIX_SKILLS = "skills/"
    private const val PREFIX_MEMORY = "memory/"

    /** 记忆数据根：与 MemoryKernel 的 `filesDir/mingmem/_Data` 保持一致，只备份数据不备份程序。 */
    private const val MEMORY_DATA_PATH = "mingmem/_Data"
    private const val TEMP_MEMORY_DATA = "mingmem/_Data.importing"

    /** 应用自身的 JSON：均位于 [AppPaths] 管理的 appdata 目录。mcp.json 为 MCP 服务配置。 */
    private val DATA_FILES =
        listOf(
            "sessions.json",
            // 工作区与存储单元同在一份文件里；缺它则换机后所有会话失去运行根
            "workspaces.json",
            // 未发送的输入内容：不随会话文件走，需单独打包
            "drafts.json",
            // P33：繁忙时排队的待发消息，按会话分键
            "queues.json",
            "stats.json",
            // 定时任务：缺它则换机/恢复后所有任务（含目标会话绑定）一起消失
            "schedules.json",
            "mcp.json",
            "goals.json",
            // 计划正文：与 goals 同属用户数据，缺它则换机后已确认的计划全丢
            "plans.json",
            // 待办清单：按会话分键，缺它则换机后清单消失
            "todos.json",
            // 摘要/压缩事件：只读记录，用于换机后排查上下文被压缩的原因
            "context_events.json",
            // 子智能体成员摘要索引：含归档状态与统计摘要，正文在隐藏子会话文件中
            "subagents.json"
        )

    /**
     * D1.3-G：会话事件流目录段。导出按目录遍历（`data/sessions/<file>`），原样拷贝字节——
     * 不解包、不重压缩；导入端按 [SESSION_FILE_REGEX] 逐文件校验。
     */
    private val DATA_DIRS = listOf("sessions")

    /**
     * `data/<name>.json` 是否属于备份清单。
     *
     * 导出侧只枚举 [DATA_FILES]，导入侧必须用同一份清单校验：此前只检查「`.json` 后缀且不含 `/`」，
     * 于是备份包里的任意 `data/xxx.json` 都能落进 appdata，等于留了一个「用备份包写应用数据」的入口。
     * 判定为纯函数，便于单测覆盖。
     */
    internal fun dataEntryAllowed(fileName: String): Boolean =
        fileName.isNotEmpty() && !fileName.contains('/') &&
            fileName.endsWith(".json") && fileName in DATA_FILES

    /** 会话文件名白名单：纯数字 id + `.jsonl`。`.part`/`.migrated`/`.corrupt` 一律不进包。 */
    private val SESSION_FILE_REGEX = Regex("^[0-9]+\\.jsonl$")

    private const val SESSIONS_DIR_NAME = "sessions"

    /**
     * 上下文产物目录段（`data/context/`）：胶囊、交接件与事件流水。
     *
     * 与 `data/sessions/` 同构但多一层子目录校验（见 [ContextArchiveStore.importTarget]）：
     * `event/` 只收 `.jsonl`，`capsule/` 与 `handover/` 只收 `.md`；`archive/` 只导出、不导入。
     */
    private const val CONTEXT_DIR_NAME = "context"

    /** 终端模块除 usr/ 之外还要带上的脚本。 */
    private val TERMINAL_ROOT_FILES = listOf("common.sh", "setup_fake_sysdata.sh")

    /**
     * 终端环境在 zip 里的条目名：**一整段 tar**，不是逐文件。
     *
     * 使用 tar 的原因：zip 无法保存软链接与权限位，而 Ubuntu 根文件系统依赖这两项。若将 usr/ 下
     * 每个文件单独写入 zip，导入后 /bin → usr/bin 会变为普通目录、可执行位全部丢失，
     * 表现为终端黑屏、进程短暂出现后消失、记忆内核报告 shell 无法启动。
     * tar 可保存这两类信息，代价仅为多一层解包。
     */
    private const val TERMINAL_TAR_ENTRY = PREFIX_TERMINAL + "usr.tar"

    /** 备份里可能固定的包名：正式版与共存版互为来源，导入时按当前包名改写。 */
    private const val BASE_PACKAGE_ID = "io.github.mingmaple.mingent"

    /** SharedPreferences 目录名。 */
    private const val PREFS_DIR = "shared_prefs"

    /** 存 API Key 的那份偏好文件：导出时删掉这个键，导入时永远不覆盖本机的 Key。 */
    private const val SENSITIVE_PREFS_XML = "app_prefs.xml"
    private const val SENSITIVE_KEY = "api_key"

    /** 工作区目录中不纳入备份的名称与后缀。 */
    private const val TRASH_DIR = ".trash"
    private const val CACHE_DIR = "cache"
    private const val PART_SUFFIX = ".part"
    private const val TAR_XZ_SUFFIX = ".tar.xz"

    /** 解压用的临时目录（整体替换前的中转站）。 */
    private const val TEMP_USR = "usr.importing"
    private const val TEMP_WORKSPACE = ".import-workspace"
    private const val TEMP_WORKSPACES = ".import-workspaces"
    private const val TEMP_OLD_SUFFIX = ".import-old"

    /** 导入数据文件的临时后缀（有意与 store 自身的 .tmp 区分，避免相互覆盖）。 */
    private const val IMPORT_TMP_SUFFIX = ".import.tmp"

    private const val COPY_BUFFER = 64 * 1024

    /** 单个条目的读取上限：防止异常备份（压缩炸弹）把整份内容读进内存。 */
    private const val MAX_DATA_ENTRY_BYTES = 64 * 1024 * 1024
    private const val MAX_PREFS_ENTRY_BYTES = 8 * 1024 * 1024
    private const val MAX_MANIFEST_BYTES = 1024 * 1024

    /** 进度权重的最小单位：每 64KB 算一格，小文件至少 1 格。 */
    private const val UNIT_BYTES = 64L * 1024L

    // ================= 导出 =================

    /**
     * 一次导出的结果。
     *
     * [bytes] 写入 zip 的总字节；[note] 需额外提示用户的信息
     * （例如「终端环境未导出：…」），无则为 null。
     */
    data class ExportOutcome(val bytes: Long, val note: String?)

    /** 写 zip 到 [uri]。onProgress(百分比 0..100, 阶段文案)。 */
    suspend fun export(
        context: Context,
        uri: Uri,
        options: BackupOptions,
        onProgress: (Int, String) -> Unit
    ): Result<ExportOutcome> = try {
        val outcome = withContext(Dispatchers.IO) {
            exportInternal(context.applicationContext, uri, options, onProgress)
        }
        Result.success(outcome)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        FileLog.log(TAG, "导出失败：" + e)
        val message = if (e is IllegalStateException) {
            describe(e)
        } else {
            "无法写入所选位置，请检查存储空间后重试。"
        }
        Result.failure(IllegalStateException(message, e))
    }

    /**
     * 打包主体。
     *
     * 先将要写入的内容列成清单（同时统计体积用于计算进度），再统一写入：
     * 清单必须为首个写入 zip 的条目，因此不能边写边确定 sections。
     */
    private suspend fun exportInternal(
        app: Context,
        uri: Uri,
        options: BackupOptions,
        onProgress: (Int, String) -> Unit
    ): ExportOutcome {
        val plan = ArrayList<PlanItem>()
        val sections = ArrayList<String>()
        val missing = ArrayList<String>()

        /** 把一段的条目并进总清单；一个条目都没有就记成「跳过」。 */
        fun addSection(section: String, items: List<PlanItem>) {
            if (items.isEmpty()) {
                missing.add(section + "/")
                return
            }
            plan.addAll(items)
            sections.add(section)
        }

        // ---- data/：appdata 白名单内的 JSON，缺哪个跳过哪个 ----
        val dataItems = ArrayList<PlanItem>()
        for (name in DATA_FILES) {
            val file = AppPaths.dataFile(app, name)
            if (file.isFile) {
                dataItems.add(PlanItem(PREFIX_DATA + name, file))
            } else {
                missing.add(PREFIX_DATA + name)
            }
        }
        addSection("data", dataItems)

        // ---- data/sessions/：每会话一个 JSONL 事件流（D1.3-G 目录段）。原样拷贝字节 ----
        val sessionItems = ArrayList<PlanItem>()
        for (dirName in DATA_DIRS) {
            val dir = File(AppPaths.dataDir(app), dirName)
            val files = dir.listFiles { f -> f.isFile && SESSION_FILE_REGEX.matches(f.name) }
                ?.sortedBy { it.name }
                ?: emptyList()
            for (file in files) {
                sessionItems.add(PlanItem(PREFIX_DATA + dirName + "/" + file.name, file))
            }
        }
        addSection("sessions", sessionItems)

        // ---- data/context/：上下文产物（流水／胶囊／交接件，归档副本只导出不导入）----
        val contextItems = ArrayList<PlanItem>()
        for ((relative, source) in ContextArchiveStore.backupEntries(ContextArchiveStore.rootDir(app))) {
            contextItems.add(PlanItem(PREFIX_DATA + CONTEXT_DIR_NAME + "/" + relative, source))
        }
        addSection("context", contextItems)

        // ---- skills/：appdata/skills 下的技能包（SKILL.md 与它带的脚本）----
        val skillItems = ArrayList<PlanItem>()
        collectFiles(File(AppPaths.dataDir(app), "skills"), PREFIX_SKILLS, true, false, skillItems)
        addSection("skills", skillItems)

        // ---- memory/：仅当用户勾选；只带事件流与投影，不带 mingmem 程序本体 ----
        if (options.includeMemory) {
            val memoryItems = ArrayList<PlanItem>()
            collectFiles(File(app.filesDir, MEMORY_DATA_PATH), PREFIX_MEMORY, false, false, memoryItems)
            addSection("memory", memoryItems)
        }

        // ---- prefs/：shared_prefs 下所有 xml（app_prefs.xml 去掉 api_key）----
        val prefsItems = ArrayList<PlanItem>()
        val prefsDir = File(app.applicationInfo.dataDir, PREFS_DIR)
        val prefsFiles = prefsDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".xml") }
            ?.sortedBy { it.name }
            .orEmpty()
        for (file in prefsFiles) {
            prefsItems.add(
                PlanItem(
                    zipName = PREFIX_PREFS + file.name,
                    source = file,
                    filterApiKey = file.name == SENSITIVE_PREFS_XML
                )
            )
        }
        addSection("prefs", prefsItems)

        // ---- workspace/ 与 workspaces/：外部私有目录里的两组文件 ----
        val external = app.getExternalFilesDir(null)
        if (external != null) {
            val workspaceItems = ArrayList<PlanItem>()
            collectFiles(File(external, "workspace"), PREFIX_WORKSPACE, true, false, workspaceItems)
            addSection("workspace", workspaceItems)

            val workspacesItems = ArrayList<PlanItem>()
            collectFiles(File(external, "workspaces"), PREFIX_WORKSPACES, true, false, workspacesItems)
            addSection("workspaces", workspacesItems)
        } else {
            // 极少数机型无法获取外部目录：这两段不导出
            missing.add(PREFIX_WORKSPACE)
            missing.add(PREFIX_WORKSPACES)
        }

        // ---- logs/：仅当用户勾了 ----
        if (options.includeLogs) {
            val logItems = ArrayList<PlanItem>()
            if (external != null) {
                collectFiles(File(external, "logs"), PREFIX_LOGS, true, false, logItems)
            }
            addSection("logs", logItems)
        }

        // ---- terminal/：仅当用户勾了；usr/ 整段打成 tar（见 TERMINAL_TAR_ENTRY 的注释）----
        // 先写入临时文件，成功后再写入 zip：根文件系统包含 PRoot 留下的不可读挂载点目录；
        // 若直接写入 zip，中途失败会使该条目被截断（曾出现导出至 40% 时提示消失的情况）。
        var terminalTar: File? = null
        var terminalNote: String? = null
        if (options.includeTerminal) {
            val terminalItems = ArrayList<PlanItem>()
            val usr = File(app.filesDir, "usr")
            if (usr.isDirectory) {
                // 打包可能耗时十几秒至一分钟：需先提示用户，否则进度条将持续停留在 0%
                onProgress(0, "打包终端环境…")
                val packed = packTerminalTar(app, usr)
                terminalTar = packed.first
                terminalNote = packed.second
                packed.first?.let { terminalItems.add(PlanItem(TERMINAL_TAR_ENTRY, it)) }
            }
            for (name in TERMINAL_ROOT_FILES) {
                val file = File(app.filesDir, name)
                if (file.isFile) terminalItems.add(PlanItem(PREFIX_TERMINAL + name, file))
            }
            addSection("terminal", terminalItems)
        }

        val manifestItem = PlanItem(
            zipName = MANIFEST_NAME,
            bytes = buildManifest(app, sections).toString().toByteArray(Charsets.UTF_8)
        )

        var totalUnits = manifestItem.units
        for (item in plan) totalUnits += item.units

        // 进度状态放在函数作用域里，方便内层 local fun 直接累加
        var doneUnits = 0L
        var written = 0L
        // 所有条目是否均写入完成：收尾异常能否视为成功取决于该标志
        var wroteEverything = false
        var lastPct = -2
        var label = "准备导出"
        /** 按已完成量算百分比，只有整数百分比变化时才回调一次。 */
        fun emit() {
            val pct = if (totalUnits <= 0L) 100 else ((doneUnits * 100L) / totalUnits).toInt().coerceIn(0, 100)
            if (pct != lastPct) {
                lastPct = pct
                onProgress(pct, label)
            }
        }

        onProgress(0, "准备导出")
        // 必须指定 "wt"：SAF 默认的 "w" 不截断文件，覆盖同名旧文件会残留尾部内容
        val output = app.contentResolver.openOutputStream(uri, "wt")
            ?: throw IllegalStateException("无法写入所选位置，请检查存储空间后重试。")
        try {
        output.use { raw ->
            ZipOutputStream(BufferedOutputStream(raw, COPY_BUFFER)).use { zos ->
                // 写一个条目（清单和普通文件共用同一套写法）
        /** 写一个 zip 条目并推进进度；条目顺序由调用方的计划列表决定。 */
                fun writeItem(item: PlanItem) {
                    label = "写入 " + item.zipName
                    val base = doneUnits
                    val planned = item.units
                    zos.putNextEntry(ZipEntry(item.zipName))
                    val source = item.source
                    if (source != null) {
                        if (item.filterApiKey) {
                            // app_prefs.xml：只删掉 name="api_key" 那一行（每个键一行，删一行文件仍然合法）
                            val text = source.readText(Charsets.UTF_8)
                            val filtered = text.lineSequence()
                                .filterNot { it.contains("name=\"" + SENSITIVE_KEY + "\"") }
                                .joinToString("\n")
                            val data = filtered.toByteArray(Charsets.UTF_8)
                            zos.write(data)
                            written += data.size
                        } else {
                            val length = source.length().coerceAtLeast(1L)
                            source.inputStream().use { input ->
                                val buffer = ByteArray(COPY_BUFFER)
                                var copied = 0L
                                while (true) {
                                    val n = input.read(buffer)
                                    if (n <= 0) break
                                    zos.write(buffer, 0, n)
                                    written += n
                                    copied += n
                                    doneUnits = base + copied * planned / length
                                    emit()
                                }
                            }
                        }
                    } else {
                        val data = item.bytes ?: ByteArray(0)
                        zos.write(data)
                        written += data.size
                    }
                    zos.closeEntry()
                    // 收尾时补满该进度单位：按体积折算的整数除法存在误差，需避免进度停留在 99
                    doneUnits = base + planned
                    emit()
                }

                // 清单必须第一个写：导入端只认第一个 backup-manifest.json
                writeItem(manifestItem)
                for (item in plan) {
                    coroutineContext.ensureActive()
                    writeItem(item)
                }
                // 所有条目都写完了：只有走到这里，收尾时的异常才可以按「写入已完整」处理
                wroteEverything = true
            }
        }
        } catch (e: Exception) {
            // 收尾异常（provider 侧 close/flush）**且**所有条目均已写完：数据确已落盘，按成功处理。
            // 写入中断时不可按成功处理：此时 zip 缺少目录区，报告成功与事实不符
            // （曾出现终端环境 tar 中途报错而界面提示「已导出」、文件实际无法打开的情况）。
            if (wroteEverything) {
                val size = contentLength(app, uri)
                if (size > 0L) {
                    FileLog.log(TAG, "导出收尾异常但条目已写完（" + size + " 字节），按成功处理：" + e)
                    onProgress(100, "导出完成")
                    return ExportOutcome(size, terminalNote)
                }
            }
            // 不完整文件：删除，避免在下载目录中残留无法打开的文件
            runCatching { app.contentResolver.delete(uri, null, null) }
            FileLog.log(TAG, "导出中断，已删除半截文件：" + e)
            throw e
        } finally {
            // 临时 tar 是打包用的中转：成不成功都不该留在手机上（几百 MB）
            terminalTar?.let { runCatching { it.delete() } }
        }

        // 向用户展示的必须是**磁盘上文件**的大小：written 为未压缩字节，
        // 终端环境中数 GB 的内容压缩后仅剩约三成，使用 written 显示会造成文件过大的误解
        val onDisk = contentLength(app, uri).takeIf { it > 0L } ?: written
        FileLog.log(
            TAG,
            "导出完成：写入 " + written + " 字节（压缩后 " + onDisk + " 字节），段=" + sections +
                (if (missing.isEmpty()) "" else "，跳过=" + missing) +
                (if (terminalNote == null) "" else "，终端：" + terminalNote)
        )
        onProgress(100, "导出完成")
        return ExportOutcome(onDisk, terminalNote)
    }

    // ================= 预览清单 =================

    /** 只读清单，导入前用来给用户看内容摘要。 */
    suspend fun peekManifest(context: Context, uri: Uri): Result<BackupManifest> = try {
        val manifest = withContext(Dispatchers.IO) {
            readManifest(context.applicationContext, uri)
        }
        Result.success(manifest)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val message = if (e is IllegalStateException) {
            describe(e)
        } else {
            "文件内容不是本应用的备份格式：请选择由本应用导出的备份文件。"
        }
        Result.failure(IllegalStateException(message, e))
    }

    // ================= 导入 =================

    /** 从 [uri] 还原。onProgress 同上。 */
    suspend fun import(
        context: Context,
        uri: Uri,
        onProgress: (Int, String) -> Unit
    ): Result<ImportReport> = try {
        val report = withContext(Dispatchers.IO) {
            importInternal(context.applicationContext, uri, onProgress)
        }
        Result.success(report)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        FileLog.log(TAG, "导入失败：" + e)
        val message = if (e is IllegalStateException) {
            describe(e)
        } else {
            "备份文件无法读取或内容不完整，请确认文件来自本应用后重试。"
        }
        Result.failure(IllegalStateException(message, e))
    }

    /**
     * 统计导入后磁盘上实际有多少会话、定时任务与计划，供数据页的摘要行使用。
     *
     * 只读已落盘的文件：导入成功那一刻，磁盘就是备份里的样子，统计它比解析 zip 更直接。
     * 任一文件缺失或解析失败按 0 计，统计失败不应影响导入结果的展示。
     */
    fun summaryOfInstalled(context: Context): String {
        // 导入的落点由 writeDataFile 决定，即 appdata 根；会话文件在其下的 sessions/
        val dir = AppPaths.dataDir(context)
        // 只统计主会话：隐藏子智能体随父会话保存，不单独计入用户的会话数
        val sessions = runCatching { SessionStore.loadSummaries(context).size }.getOrDefault(0)
        val schedules = runCatching {
            val file = File(dir, "schedules.json")
            if (!file.isFile) {
                0
            } else {
                JSONObject(file.readText(Charsets.UTF_8)).optJSONArray("tasks")?.length() ?: 0
            }
        }.getOrDefault(0)
        val plans = runCatching {
            val file = File(dir, "plans.json")
            if (!file.isFile) {
                0
            } else {
                // plans.json 以 sessionId 为键，每个键对应一份计划数组
                val root = JSONObject(file.readText(Charsets.UTF_8))
                var total = 0
                val keys = root.keys()
                while (keys.hasNext()) {
                    total += root.optJSONArray(keys.next())?.length() ?: 0
                }
                total
            }
        }.getOrDefault(0)
        return sessions.toString() + " 个会话、" + schedules + " 条定时任务、" + plans + " 条计划"
    }

    /**
     * 解包主体。
     *
     * 每一段（data / prefs / workspace / workspaces / logs / terminal）各自处理、各自记结果：
     * 某一段损坏时仅记录一条 failed，不影响其他段，也不向外抛出异常。
     */
    private suspend fun importInternal(
        app: Context,
        uri: Uri,
        onProgress: (Int, String) -> Unit
    ): ImportReport {
        val restored = ArrayList<String>()
        val skipped = ArrayList<String>()
        val failed = ArrayList<String>()

        // 先独立读一次清单并校验格式（peek 那边用同一套规则给用户看过摘要）
        val manifest = readManifest(app, uri)
        validateManifest(manifest)

        val external = app.getExternalFilesDir(null)
        val filesDir = app.filesDir
        val usrDir = File(filesDir, "usr")
        val usrTemp = File(filesDir, TEMP_USR)
        val memoryTemp = File(filesDir, TEMP_MEMORY_DATA)
        val workspaceTemp = if (external != null) File(external, TEMP_WORKSPACE) else null
        val workspacesTemp = if (external != null) File(external, TEMP_WORKSPACES) else null

        // 先清除上次中途失败残留的临时目录，避免将旧残留一并替换
        deleteTree(usrTemp)
        deleteTree(memoryTemp)
        if (workspaceTemp != null) deleteTree(workspaceTemp)
        if (workspacesTemp != null) deleteTree(workspacesTemp)

        var terminalFiles = 0
        var terminalUsrFiles = 0
        // 终端环境为整段 tar（软链接与权限位均包含其中）
        var terminalUsrFromTar = false
        var workspaceFiles = 0
        var workspacesFiles = 0
        var logFiles = 0
        var skillFiles = 0
        var memoryFiles = 0
        // D1.3-G：目录段导入的会话文件数；旧版 sessions.json 是否被导入
        var sessionFiles = 0
        var legacySessionsImported = false
        // 上下文产物：导入的文件数与只导出不导入的归档副本数
        var contextFiles = 0
        var contextArchiveFiles = 0

        // 进度：优先按「已读字节 / 包总大小」（zip 的压缩字节几乎线性推进）；
        // 无法获取总大小时退回按条目数估算（渐近至 95%，结束时补至 100），保证单调递增。
        val totalBytes = contentLength(app, uri)
        var readBytes = 0L
        var entries = 0
        var lastPct = -2
        var label = "读取备份"
        /** 按已读字节计算百分比（无法获取总大小时按条目数渐近至 95%），仅在变化时回调。 */
        fun emit() {
            val pct = if (totalBytes > 0L) {
                ((readBytes * 100L) / totalBytes).toInt().coerceIn(0, 99)
            } else {
                (entries * 100 / (entries + 25)).coerceIn(0, 95)
            }
            if (pct != lastPct) {
                lastPct = pct
                onProgress(pct, label)
            }
        }

        onProgress(0, "读取备份")
        try {
            val raw = app.contentResolver.openInputStream(uri)
            if (raw == null) {
                failed.add("无法打开备份文件，请确认文件仍存在并可访问")
            } else {
                raw.use { stream ->
                    val counting = CountingInputStream(BufferedInputStream(stream, COPY_BUFFER)) { n ->
                        readBytes += n
                        emit()
                    }
                    ZipInputStream(counting).use { zis ->
                        var entry = zis.nextEntry
                        while (entry != null) {
                            coroutineContext.ensureActive()
                            entries++
                            val name = entry.name
                            if (!entry.isDirectory) {
                                label = "还原 " + name
                                try {
                                    when {
                                        // 清单已读取，不重复落盘
                                        name == MANIFEST_NAME -> Unit

                                        // D1.3-G：data/sessions/<file> 目录段——放宽「带 / 即拒绝」的唯一例外
                                        name.startsWith(PREFIX_DATA + SESSIONS_DIR_NAME + "/") -> {
                                            val fileName = name.removePrefix(PREFIX_DATA + SESSIONS_DIR_NAME + "/")
                                            if (!SESSION_FILE_REGEX.matches(fileName)) {
                                                throw IllegalStateException("会话条目名不合法")
                                            }
                                            importSessionFile(app, fileName, readEntryCapped(zis, MAX_DATA_ENTRY_BYTES))
                                            sessionFiles++
                                            restored.add("会话数据 sessions/" + fileName)
                                        }

                                        // data/context/<子目录>/<文件>：与 sessions 段同为「带 / 即拒绝」的例外，
                                        // 但多一层子目录白名单（见 ContextArchiveStore.importTarget）
                                        name.startsWith(PREFIX_DATA + CONTEXT_DIR_NAME + "/") -> {
                                            val rel = name.removePrefix(PREFIX_DATA + CONTEXT_DIR_NAME + "/")
                                            if (rel.startsWith(ContextArchiveStore.ARCHIVE_DIR + "/")) {
                                                // 归档副本只作导出留档：导入会覆盖当前正文的取证依据，一律不收
                                                contextArchiveFiles++
                                            } else {
                                                val target = ContextArchiveStore.importTarget(
                                                    ContextArchiveStore.rootDir(app),
                                                    rel
                                                ) ?: throw IllegalStateException("上下文条目名不合法，已跳过")
                                                val bytes = readEntryCapped(zis, MAX_DATA_ENTRY_BYTES)
                                                // 流水逐行校验，坏行丢弃、好行保留；一行不剩按损坏跳过，不落空文件
                                                val payload = if (rel.endsWith(".jsonl")) {
                                                    ContextArchiveStore.sanitizeEvents(bytes)
                                                        ?: throw IllegalStateException("流水逐行解析后没有可用记录")
                                                } else {
                                                    if (bytes.isEmpty()) {
                                                        throw IllegalStateException("上下文文件内容为空")
                                                    }
                                                    bytes
                                                }
                                                writeFileAtomically(target, payload)
                                                contextFiles++
                                            }
                                        }

                                        name.startsWith(PREFIX_DATA) -> {
                                            val fileName = name.removePrefix(PREFIX_DATA)
                                            if (!dataEntryAllowed(fileName)) {
                                                throw IllegalStateException(
                                                    "备份里有不属于本应用数据清单的条目：" + fileName + "，已停止导入"
                                                )
                                            }
                                            if (fileName == "sessions.json") legacySessionsImported = true
                                            // 先改写包名：正式版与共存版互为来源时，
                                            // 文件中固定的工作区与附件绝对路径需同步改为当前包
                                            val text = rewritePackageIds(
                                                app,
                                                readEntryCapped(zis, MAX_DATA_ENTRY_BYTES)
                                                    .toString(Charsets.UTF_8)
                                            )
                                            // 必须先能解析为 JSON 才允许替换，损坏的备份不得覆盖有效文件
                                            try {
                                                JSONObject(text)
                                            } catch (e: Exception) {
                                                throw IllegalStateException("内容不是合法的 JSON，已保留本机文件")
                                            }
                                            writeDataFile(app, fileName, text.toByteArray(Charsets.UTF_8))
                                            restored.add(dataLabel(fileName))
                                        }

                                        name.startsWith(PREFIX_PREFS) -> {
                                            val fileName = name.removePrefix(PREFIX_PREFS)
                                            if (fileName.isEmpty() || fileName.contains('/') || !fileName.endsWith(".xml")) {
                                                throw IllegalStateException("设置条目名不合法")
                                            }
                                            val bytes = readEntryCapped(zis, MAX_PREFS_ENTRY_BYTES)
                                            val count = mergePrefs(
                                                app,
                                                fileName.removeSuffix(".xml"),
                                                bytes.toString(Charsets.UTF_8)
                                            )
                                            restored.add(
                                                "偏好设置 " + fileName + "：写入 " + count + " 项" +
                                                    (if (fileName == SENSITIVE_PREFS_XML) "，已跳过敏感字段 " + SENSITIVE_KEY else "")
                                            )
                                        }

                                        name.startsWith(PREFIX_WORKSPACES) -> {
                                            val rel = safeRelative(name.removePrefix(PREFIX_WORKSPACES))
                                                ?: throw IllegalStateException("备份中的路径不合法，已跳过该条目")
                                            val temp = workspacesTemp
                                                ?: throw IllegalStateException("外部存储不可用，该段内容未恢复")
                                            if (workspacesFiles == 0) deleteTree(temp)
                                            writeEntryTo(zis, File(temp, rel))
                                            workspacesFiles++
                                        }

                                        name.startsWith(PREFIX_WORKSPACE) -> {
                                            val rel = safeRelative(name.removePrefix(PREFIX_WORKSPACE))
                                                ?: throw IllegalStateException("备份中的路径不合法，已跳过该条目")
                                            val temp = workspaceTemp
                                                ?: throw IllegalStateException("外部存储不可用，该段内容未恢复")
                                            if (workspaceFiles == 0) deleteTree(temp)
                                            writeEntryTo(zis, File(temp, rel))
                                            workspaceFiles++
                                        }

                                        name.startsWith(PREFIX_LOGS) -> {
                                            val rel = safeRelative(name.removePrefix(PREFIX_LOGS))
                                                ?: throw IllegalStateException("备份中的路径不合法，已跳过该条目")
                                            val root = external
                                                ?: throw IllegalStateException("外部存储不可用，该段内容未恢复")
                                            // 日志直接覆盖写，即使损坏也不影响其他段
                                            writeEntryTo(zis, File(File(root, "logs"), rel))
                                            logFiles++
                                        }

                                        name.startsWith(PREFIX_SKILLS) -> {
                                            val rel = safeRelative(name.removePrefix(PREFIX_SKILLS))
                                                ?: throw IllegalStateException("备份中的路径不合法，已跳过该条目")
                                            // 技能直接解到 appdata/skills（合并语义：同名覆盖，不删旧的技能）
                                            writeEntryTo(zis, File(File(AppPaths.dataDir(app), "skills"), rel))
                                            skillFiles++
                                        }

                                        name.startsWith(PREFIX_MEMORY) -> {
                                            val rel = safeRelative(name.removePrefix(PREFIX_MEMORY))
                                                ?: throw IllegalStateException("备份中的路径不合法，已跳过该条目")
                                            if (memoryFiles == 0) deleteTree(memoryTemp)
                                            writeEntryTo(zis, File(memoryTemp, rel))
                                            memoryFiles++
                                        }

                                        name == TERMINAL_TAR_ENTRY -> {
                                            // 整段 tar：解到 usr.importing 下，收尾阶段再整体换上去
                                            if (terminalUsrFromTar) {
                                                throw IllegalStateException("终端环境条目重复")
                                            }
                                            extractTar(app, zis, usrTemp)
                                            terminalUsrFromTar = true
                                            terminalFiles++
                                        }

                                        name.startsWith(PREFIX_TERMINAL) -> {
                                            val rel = safeRelative(name.removePrefix(PREFIX_TERMINAL))
                                                ?: throw IllegalStateException("备份中的路径不合法，已跳过该条目")
                                            if (rel == "usr") throw IllegalStateException("终端条目名不合法")
                                            if (rel.startsWith("usr/")) {
                                                // usr/ 解到 usr.importing，全部写完再整体换上去
                                                val inner = safeRelative(rel.removePrefix("usr/"))
                                                    ?: throw IllegalStateException("备份中的路径不合法，已跳过该条目")
                                                writeEntryTo(zis, File(usrTemp, inner))
                                                terminalUsrFiles++
                                            } else {
                                                // common.sh / setup_fake_sysdata.sh 之类的：直接落到 filesDir 根
                                                writeEntryTo(zis, File(filesDir, rel))
                                            }
                                            terminalFiles++
                                        }

                                        else -> skipped.add("未知段：" + firstSegment(name))
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    // 单条失败只记一条，接着解下一条；系统异常的具体信息只写日志
                                    failed.add(name + "：" + userReason(e))
                                }
                            }
                            emit()
                            entry = zis.nextEntry
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 包读到一半坏了：已经落盘的段照旧算数，剩下的记一条失败
            failed.add("读取备份中断，其余内容未能恢复")
        }

        // ---- 收尾：把临时目录整体 rename 换成正式目录 ----

        // D1.3-G 接驳：旧包的 sessions.json 当场迁移（导入内容覆盖同名会话文件，迁移成功才生效）
        if (legacySessionsImported) {
            try {
                SessionStore.reimportLegacySessions(app)
                restored.add("会话数据 sessions.json：已当场迁移为每会话事件流")
            } catch (e: Exception) {
                failed.add("会话数据 sessions.json：迁移失败，保留本机现状（" + (e.message ?: e.javaClass.simpleName) + "）")
            }
        }
        // 新格式目录段导入完成：作废索引与缓存（导入的 JSONL 从此是权威数据）
        if (sessionFiles > 0) {
            try {
                SessionStore.onSessionsImported(app)
            } catch (e: Exception) {
                failed.add("会话索引重建失败：" + (e.message ?: e.javaClass.simpleName))
            }
        }

        if (workspaceFiles > 0 && external != null && workspaceTemp != null) {
            if (replaceDir(File(external, "workspace"), workspaceTemp)) {
                restored.add("工作区文件 workspace/：" + workspaceFiles + " 个文件")
            } else {
                failed.add("工作区文件（workspace/）：替换目录失败，原数据未改动")
            }
        } else if (workspaceTemp != null) {
            deleteTree(workspaceTemp)
        }

        if (workspacesFiles > 0 && external != null && workspacesTemp != null) {
            if (replaceDir(File(external, "workspaces"), workspacesTemp)) {
                restored.add("自建工作区文件 workspaces/：" + workspacesFiles + " 个文件")
            } else {
                failed.add("自建工作区文件（workspaces/）：替换目录失败，原数据未改动")
            }
        } else if (workspacesTemp != null) {
            deleteTree(workspacesTemp)
        }

        if (memoryFiles > 0) {
            if (replaceDir(File(filesDir, MEMORY_DATA_PATH), memoryTemp)) {
                restored.add("记忆数据 memory/：" + memoryFiles + " 个文件")
            } else {
                failed.add("记忆数据（memory/）：替换目录失败")
                deleteTree(memoryTemp)
            }
        } else {
            deleteTree(memoryTemp)
        }

        if (terminalUsrFromTar) {
            // tar 解出的结构为 usrTemp/usr，整体替换至 filesDir/usr
            if (replaceDir(usrDir, File(usrTemp, "usr"))) {
                restored.add("终端环境：软链接与权限位已保留，可直接使用")
            } else {
                failed.add("终端环境 terminal/usr.tar：替换 usr 目录失败")
                deleteTree(usrTemp)
            }
        } else if (terminalUsrFiles > 0) {
            if (replaceDir(usrDir, usrTemp)) {
                // 旧格式（逐文件写入 zip）还原的根文件系统必然缺少软链接与可执行位：
                // 与其让用户打开终端时遭遇黑屏，不如立即清除并由启动脚本依据内置镜像重建（约 1 分钟）
                TerminalEnv.reinstall(app)
                restored.add(
                    "终端环境（旧格式，" + terminalFiles + " 个文件）：文件已还原，" +
                        "但 Ubuntu 根文件系统已自动清空并重建（旧格式无法保存软链接与权限位）"
                )
            } else {
                failed.add("终端环境（旧格式）：替换 usr 目录失败")
            }
        } else if (terminalFiles > 0) {
            // 只有 common.sh 之类的脚本：没有根文件系统要换
            deleteTree(usrTemp)
            restored.add("终端环境脚本：" + terminalFiles + " 个文件")
        } else {
            deleteTree(usrTemp)
        }

        if (manifest.applicationId.isNotBlank() && manifest.applicationId != app.packageName) {
            restored.add(
                "包名：备份来源为 " + manifest.applicationId + "，其中写有旧包名的路径已改写为 " + app.packageName
            )
        }
        if (logFiles > 0) restored.add("日志 logs/：" + logFiles + " 个文件")
        if (skillFiles > 0) restored.add("技能 skills/：" + skillFiles + " 个文件")
        if (contextFiles > 0) {
            // 导入的文件绕过了落盘层，必须推进改写代号：否则本进程内的旧索引继续命中
            ContextArchiveStore.bumpGeneration()
            restored.add("上下文产物 context/：" + contextFiles + " 个文件")
        }
        if (contextArchiveFiles > 0) {
            skipped.add("上下文归档副本 archive/：" + contextArchiveFiles + " 个文件不导入（只作导出留档）")
        }

        onProgress(100, "导入完成")
        FileLog.log(
            TAG,
            "导入完成：格式=" + manifest.format + "，还原=" + restored.size +
                "，跳过=" + skipped.size + "，失败=" + failed.size
        )
        return ImportReport(restored = restored, skipped = skipped, failed = failed)
    }

    // ================= 清单 =================

    /** 组装清单；字段名就是 [BackupManifest] 里的名字。 */
    private fun buildManifest(app: Context, sections: List<String>): JSONObject {
        val obj = JSONObject()
        obj.put("format", FORMAT)
        obj.put("applicationId", app.packageName)
        obj.put("versionName", versionName(app))
        obj.put("exportedAt", System.currentTimeMillis())
        val array = JSONArray()
        for (section in sections) array.put(section)
        obj.put("sections", array)
        return obj
    }

    private fun versionName(app: Context): String = try {
        app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: ""
    } catch (e: Exception) {
        // 无法获取时返回空串，不影响备份本身
        ""
    }

    /** 打开一次包，只读到清单就停（不整包解压）。 */
    private fun readManifest(app: Context, uri: Uri): BackupManifest {
        val text = try {
            val stream = app.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("无法打开备份文件，请确认文件仍存在并可访问")
            stream.use { raw ->
                ZipInputStream(BufferedInputStream(raw, COPY_BUFFER)).use { zis ->
                    readManifestEntry(zis)
                }
            }
        } catch (e: IllegalStateException) {
            throw e
        } catch (e: Exception) {
            // 非 zip 文件或头部结构损坏
            throw IllegalStateException("这不是本应用的备份文件：请选择由本应用导出的备份文件", e)
        }
        // zip 能打开但没有清单条目：不是本应用导出的包
        val body = text ?: throw IllegalStateException("这不是本应用的备份文件：请选择由本应用导出的备份文件")
        return parseManifest(body)
    }

    private fun readManifestEntry(zis: ZipInputStream): String? {
        var entry = zis.nextEntry
        while (entry != null) {
            if (!entry.isDirectory && entry.name == MANIFEST_NAME) {
                // 按条目边界读到数据末尾（ZipInputStream 在条目边界返回 -1），不会读取后续条目
                return readEntryCapped(zis, MAX_MANIFEST_BYTES).toString(Charsets.UTF_8)
            }
            entry = zis.nextEntry
        }
        return null
    }

    private fun parseManifest(text: String): BackupManifest {
        val obj = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw IllegalStateException("备份清单损坏，无法识别：请重新导出备份后再导入", e)
        }
        val sections = ArrayList<String>()
        val array = obj.optJSONArray("sections")
        if (array != null) {
            for (i in 0 until array.length()) {
                val section = array.optString(i, "")
                if (section.isNotEmpty()) sections.add(section)
            }
        }
        return BackupManifest(
            format = obj.optInt("format", 0),
            applicationId = obj.optString("applicationId", ""),
            versionName = obj.optString("versionName", ""),
            exportedAt = obj.optLong("exportedAt", 0L),
            sections = sections
        )
    }

    /** 格式校验：高于本程序支持版本时直接提示；缺少 format 则不是本应用的备份文件。 */
    private fun validateManifest(manifest: BackupManifest) {
        if (manifest.format > FORMAT) {
            throw IllegalStateException("备份来自更新版本，请先升级 App")
        }
        if (manifest.format <= 0) {
            throw IllegalStateException("这不是本应用的备份文件：请选择由本应用导出的备份文件")
        }
    }

    // ================= 数据文件 =================

    /** 先写 .tmp 再 rename：损坏的备份不会将正在使用的文件写成不完整状态。 */
    private fun writeDataFile(app: Context, fileName: String, bytes: ByteArray) {
        writeFileAtomically(AppPaths.dataFile(app, fileName), bytes)
    }

    /**
     * 目标文件级的原子写：先写带 [IMPORT_TMP_SUFFIX] 的临时文件再改名。
     *
     * 上下文产物需要落进 `appdata/context/<子目录>/`，路径不由 [AppPaths.dataFile] 给出，
     * 因此抽出这一层；rename 失败时退化为「先删后改名」，最后退化为直接覆盖。
     */
    private fun writeFileAtomically(target: File, bytes: ByteArray) {
        val parent = target.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val temp = File(parent, target.name + IMPORT_TMP_SUFFIX)
        temp.writeBytes(bytes)
        if (!temp.renameTo(target)) {
            target.delete()
            if (!temp.renameTo(target)) {
                target.writeBytes(bytes)
                temp.delete()
            }
        }
    }

    /**
     * D1.3-G：导入一个会话事件流文件。三项校验（帧 0 可解压、外层 CRC 通过、
     * header.id 与文件名一致）全部通过才落位 `appdata/sessions/<file>`；
     * 任一失败抛出（由调用方计入 failed，不覆盖本机同名文件）。
     */
    private fun importSessionFile(app: Context, fileName: String, bytes: ByteArray) {
        val dir = AppPaths.sessionsDir(app)
        val temp = File(dir, fileName + IMPORT_TMP_SUFFIX)
        try {
            temp.parentFile?.mkdirs()
            temp.writeBytes(bytes)
            val header = ZstdFrames.firstFramePayload(temp)
                ?: throw IllegalStateException("帧 0 校验失败（半帧、CRC 不符或不可解压）")
            val headerId = try {
                JSONObject(String(header, Charsets.UTF_8)).optString("id", "")
            } catch (e: Exception) {
                ""
            }
            if (headerId.isEmpty() || headerId != fileName.removeSuffix(".jsonl")) {
                throw IllegalStateException("header.id 与文件名不一致")
            }
            val target = File(dir, fileName)
            if (!temp.renameTo(target)) {
                // 个别文件系统 rename 不覆盖已有文件：先删后试，最后退化为直接覆盖
                target.delete()
                if (!temp.renameTo(target)) {
                    temp.copyTo(target, overwrite = true)
                    temp.delete()
                }
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    /** 数据段在报告里显示的名字。 */
    private fun dataLabel(fileName: String): String = when (fileName) {
        "sessions.json" -> "会话数据 sessions.json"
        "queues.json" -> "待发队列 queues.json"
        "workspaces.json" -> "工作区与存储单元 workspaces.json"
        "drafts.json" -> "未发送的草稿 drafts.json"
        "stats.json" -> "用量统计 stats.json"
        "schedules.json" -> "定时任务 schedules.json"
        // 有意不打包：内含密钥，与 mergePrefs 跳过 api_key 同口径；标签保留供将来若改为可打包时复用
        "providers.json" -> "模型提供商与密钥 providers.json"
        "goals.json" -> "长期目标 goals.json"
        "plans.json" -> "计划 plans.json"
        "todos.json" -> "待办清单 todos.json"
        "context_events.json" -> "摘要与压缩事件 context_events.json"
        else -> "数据文件 " + fileName
    }

    // ================= 偏好设置 =================

    /**
     * 按 key 合并 SharedPreferences，**不整体覆盖文件**（其他键保持本机原值）。
     *
     * api_key 一律跳过：不使用备份中的 Key 覆盖本机 Key。
     * 返回实际写入的键数量。
     */
    private fun mergePrefs(app: Context, prefsName: String, xml: String): Int {
        val editor = app.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit()
        var applied = 0
        val parser = Xml.newPullParser()
        // 个别 XML 带 BOM，先移除，避免解析器在首个字符处报错
        parser.setInput(StringReader(xml.removePrefix("\uFEFF")))
        if (!seekStartTag(parser, "map")) {
            // 缺少 map 根节点：视为空文件，不写入任何内容
            return 0
        }
        while (true) {
            val event = parser.next()
            if (event == XmlPullParser.END_DOCUMENT) break
            if (event == XmlPullParser.END_TAG && parser.name == "map") break
            if (event != XmlPullParser.START_TAG) continue
            val type = parser.name
            val key = parser.getAttributeValue(null, "name")
            if (key.isNullOrEmpty() || key == SENSITIVE_KEY) {
                // 缺少 name 或属于始终跳过的 Key：整段跳过，不修改本机数据
                skipElement(parser)
                continue
            }
            when (type) {
                "string" -> {
                    // 工作区路径等值中包含固定的包名，在正式版与共存版之间导入时需同步改写
                    editor.putString(key, rewritePackageIds(app, readText(parser)))
                    applied++
                }
                "int" -> {
                    editor.putInt(key, parser.getAttributeValue(null, "value")?.toIntOrNull() ?: 0)
                    applied++
                }
                "long" -> {
                    editor.putLong(key, parser.getAttributeValue(null, "value")?.toLongOrNull() ?: 0L)
                    applied++
                }
                "float" -> {
                    editor.putFloat(key, parser.getAttributeValue(null, "value")?.toFloatOrNull() ?: 0f)
                    applied++
                }
                "boolean" -> {
                    editor.putBoolean(key, parser.getAttributeValue(null, "value") == "true")
                    applied++
                }
                "set" -> {
                    editor.putStringSet(
                        key,
                        readStringSet(parser).map { rewritePackageIds(app, it) }.toSet()
                    )
                    applied++
                }
                // 无法识别的类型（SharedPreferences 后续新增类型）：跳过，不作推测
                else -> skipElement(parser)
            }
        }
        // 导入为一次性操作：使用 commit() 保证返回前已落盘
        editor.commit()
        return applied
    }

    /** 把解析游标推到指定名字的 START_TAG；推不到返回 false。 */
    private fun seekStartTag(parser: XmlPullParser, name: String): Boolean {
        while (true) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == name) return true
                    parser.next()
                }
                XmlPullParser.END_DOCUMENT -> return false
                else -> parser.next()
            }
        }
    }

    /** 游标停在某个 START_TAG 上，跳过整个元素（含子元素）。 */
    private fun skipElement(parser: XmlPullParser) {
        if (parser.eventType != XmlPullParser.START_TAG) return
        var depth = 1
        while (depth > 0) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> return
                else -> Unit
            }
        }
    }

    /** 读当前元素的文本（空元素返回空串）。读完游标停在它的 END_TAG 上。 */
    private fun readText(parser: XmlPullParser): String {
        val builder = StringBuilder()
        while (true) {
            when (parser.next()) {
                XmlPullParser.TEXT, XmlPullParser.CDSECT, XmlPullParser.ENTITY_REF ->
                    builder.append(parser.text ?: "")
                XmlPullParser.END_TAG, XmlPullParser.END_DOCUMENT -> return builder.toString()
                else -> Unit
            }
        }
    }

    /** 读 set 里的字符串集合；读完游标停在 set 的 END_TAG 上。 */
    private fun readStringSet(parser: XmlPullParser): Set<String> {
        val values = LinkedHashSet<String>()
        while (true) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> values.add(readText(parser))
                XmlPullParser.END_TAG, XmlPullParser.END_DOCUMENT -> return values
                else -> Unit
            }
        }
    }

    // ================= 文件工具 =================

    /** 递归收集目录里的普通文件（迭代实现，避免目录过深导致栈溢出）。 */
    private fun collectFiles(
        root: File,
        prefix: String,
        skipDirs: Boolean,
        skipTarXz: Boolean,
        out: MutableList<PlanItem>
    ) {
        if (!root.isDirectory) return
        val stack = ArrayDeque<Pair<File, String>>()
        stack.addLast(root to "")
        while (stack.isNotEmpty()) {
            val (dir, base) = stack.removeLast()
            val children = dir.listFiles() ?: continue
            for (child in children) {
                val name = child.name
                val rel = if (base.isEmpty()) name else base + "/" + name
                if (child.isDirectory) {
                    if (skipDirs && shouldSkipDir(name)) continue
                    stack.addLast(child to rel)
                } else if (child.isFile) {
                    if (name.endsWith(PART_SUFFIX)) continue
                    if (skipTarXz && name.endsWith(TAR_XZ_SUFFIX)) continue
                    out.add(PlanItem(zipName = prefix + rel, source = child))
                }
            }
        }
    }

    /**
     * 将终端环境（filesDir/usr）打包为 tar，返回（临时文件，面向用户的提示信息）。
     *
     * 必须使用 tar 的原因：zip 不保存软链接与权限位，而 Ubuntu 根文件系统依赖这两项
     * （/bin → usr/bin 的链接与全部可执行位）。逐文件写入 zip 会导致导入后终端必然黑屏。
     *
     * 自行实现 tar 而不使用 busybox 的原因：busybox 按 argv[0] 分发 applet，App 中可直接执行的
     * 文件名为 libbusybox.so，运行时仅报告 "applet not found"（实测两次均在此失败）。
     * 自行实现的另一必要优势：PRoot 留下的挂载点目录不可读，可在此处跳过，不会因单个目录导致整包失败。
     *
     * 先写入临时文件再写入 zip 的原因：直接写入时若中途失败，zip 中该条目会被截断，
     * 整个备份随之作废（表现为「导出至 40% 时提示消失，文件无法打开」）。
     */
    private fun packTerminalTar(app: Context, dir: File): Pair<File?, String?> {
        val tarFile = File(app.cacheDir, "terminal-usr.tar")
        runCatching { tarFile.delete() }
        val base = dir.parentFile
            ?: return null to "终端环境未导出：目录不合法"
        val counter = intArrayOf(0)
        return try {
            val skipped: Int
            BufferedOutputStream(FileOutputStream(tarFile), COPY_BUFFER).use { out ->
                skipped = tarTree(out, base, dir, counter)
                // tar 结尾：两个全零块
                out.write(ByteArray(1024))
            }
            if (counter[0] <= 0) {
                runCatching { tarFile.delete() }
                null to "终端环境未导出：没有可打包的文件"
            } else {
                FileLog.log(
                    TAG,
                    "终端环境打包完成：" + tarFile.length() + " 字节，" + counter[0] + " 个条目，跳过 " + skipped
                )
                tarFile to if (skipped > 0) {
                    "终端环境已导出；其中 " + skipped + " 项因权限限制未能收录"
                } else {
                    null
                }
            }
        } catch (e: Exception) {
            runCatching { tarFile.delete() }
            FileLog.log(TAG, "终端环境打包失败：" + e)
            null to "终端环境未导出：打包过程出错，本次备份不含终端环境"
        }
    }

    /**
     * 递归把一个目录写成 tar 条目，返回被跳过的项数。
     *
     * 仅实现 ustar 中必要的三种：目录（5）、普通文件（0）、软链接（2）；
     * 名字或链接目标超过 100 字节时先写 GNU 的 L / K 扩展条目（busybox tar 解包认这两种）。
     */
    private fun tarTree(out: OutputStream, base: File, file: File, counter: IntArray): Int {
        val rel = try {
            file.relativeTo(base).path.replace('\\', '/')
        } catch (e: Exception) {
            return 1
        }
        if (rel.isEmpty() || rel == ".") return 0
        val path = file.toPath()
        val isLink = runCatching { Files.isSymbolicLink(path) }.getOrDefault(false)
        val mtime = file.lastModified() / 1000L
        if (isLink) {
            val target = runCatching { Files.readSymbolicLink(path).toString() }.getOrNull() ?: return 1
            writeTarHeader(out, rel, 0L, mtime, '2', target, 0x1FF)
            counter[0]++
            return 0
        }
        if (file.isDirectory) {
            // 目录不可读（PRoot 挂载点常见）：跳过整棵子树，避免中断打包
            val children = if (file.canRead()) file.listFiles() else null
            if (children == null) {
                FileLog.log(TAG, "打包跳过不可读目录：" + rel)
                return 1
            }
            writeTarHeader(out, rel + "/", 0L, mtime, '5', "", if (file.canExecute()) 0x1ED else 0x1C0)
            counter[0]++
            var skipped = 0
            for (child in children) skipped += tarTree(out, base, child, counter)
            return skipped
        }
        if (!file.isFile) return 1
        if (!file.canRead()) {
            FileLog.log(TAG, "打包跳过不可读文件：" + rel)
            return 1
        }
        val size = file.length()
        writeTarHeader(out, rel, size, mtime, '0', "", if (file.canExecute()) 0x1ED else 0x1A4)
        // 内容读失败属于真异常：已写入头部，该条目只能放弃并让整包失败（不写入不完整文件）
        file.inputStream().use { input ->
            val buffer = ByteArray(COPY_BUFFER)
            var copied = 0L
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                out.write(buffer, 0, n)
                copied += n
            }
            val pad = ((512 - (copied % 512)) % 512).toInt()
            if (pad > 0) out.write(ByteArray(pad))
        }
        counter[0]++
        return 0
    }

    /** 写一个 ustar 头；名字或链接目标过长时先补 GNU L / K 扩展条目。 */
    private fun writeTarHeader(
        out: OutputStream,
        name: String,
        size: Long,
        mtime: Long,
        type: Char,
        linkName: String,
        mode: Int
    ) {
        if (utf8Length(name) > 100) writeGnuLongLink(out, name, 'L', mtime)
        if (utf8Length(linkName) > 100) writeGnuLongLink(out, linkName, 'K', mtime)
        val header = ByteArray(512)
        putString(header, 0, 100, name)
        putOctal(header, 100, 8, mode.toLong())
        putOctal(header, 108, 8, 0L)
        putOctal(header, 116, 8, 0L)
        putOctal(header, 124, 12, size)
        putOctal(header, 136, 12, mtime)
        header[156] = type.code.toByte()
        putString(header, 157, 100, linkName)
        putString(header, 257, 6, "ustar")
        putString(header, 263, 2, "00")
        putString(header, 265, 32, "root")
        putString(header, 297, 32, "root")
        putChecksum(header)
        out.write(header)
    }

    /** GNU 长名条目：内容就是那个超长字符串，类型 L（名字）或 K（链接目标）。 */
    private fun writeGnuLongLink(out: OutputStream, value: String, type: Char, mtime: Long) {
        val bytes = (value + "\u0000").toByteArray(Charsets.UTF_8)
        val header = ByteArray(512)
        putString(header, 0, 100, "././@LongLink")
        putOctal(header, 100, 8, 0x1A4L)
        putOctal(header, 108, 8, 0L)
        putOctal(header, 116, 8, 0L)
        putOctal(header, 124, 12, bytes.size.toLong())
        putOctal(header, 136, 12, mtime)
        header[156] = type.code.toByte()
        putString(header, 257, 6, "ustar")
        putString(header, 263, 2, "00")
        putChecksum(header)
        out.write(header)
        out.write(bytes)
        val pad = (512 - (bytes.size % 512)) % 512
        if (pad > 0) out.write(ByteArray(pad))
    }

    /** 校验和字段：先按「八个空格」算无符号字节和，再写成六位八进制 + NUL + 空格。 */
    private fun putChecksum(header: ByteArray) {
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        var sum = 0
        for (b in header) sum += (b.toInt() and 0xFF)
        putString(header, 148, 8, String.format(java.util.Locale.US, "%06o", sum) + "\u0000 ")
    }

    /** 定长字段写八进制：宽度减一填数字（补零），最后一个字节留给 NUL。 */
    private fun putOctal(buf: ByteArray, offset: Int, length: Int, value: Long) {
        val digits = length - 1
        val text = java.lang.Long.toOctalString(value)
        val padded = if (text.length >= digits) text.substring(text.length - digits) else "0".repeat(digits - text.length) + text
        putString(buf, offset, digits, padded)
        buf[offset + length - 1] = 0
    }

    /** 定长字段写 UTF-8（超长截断），剩下的保持 0。 */
    private fun putString(buf: ByteArray, offset: Int, length: Int, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val count = minOf(bytes.size, length)
        System.arraycopy(bytes, 0, buf, offset, count)
    }

    private fun utf8Length(value: String): Int = value.toByteArray(Charsets.UTF_8).size
    /**
     * App 自带的 busybox 路径（**文件名必须为 busybox**）。
     *
     * busybox 按 argv[0] 派发 applet：以 libbusybox.so 的名字执行时，它会查找名为
     * "libbusybox.so" 的 applet，仅返回 applet not found，退出码 127。
     *
     * 优先使用 filesDir/usr/bin/busybox（终端启动时由 TerminalManager 创建的软链，文件名正确）；
     * 终端尚未启动或重装后被清除时该软链不存在，此时把 APK 内的 libbusybox.so
     * 复制到 cache/bin/busybox 再执行：直接使用 .so 会使导入报 EPIPE（实测）。
     */
    private fun busyboxBinary(app: Context): File? {
        val linked = File(File(app.filesDir, "usr/bin"), "busybox")
        if (linked.exists()) {
            if (!linked.canExecute()) linked.setExecutable(true, false)
            if (linked.canExecute()) return linked
        }
        val source = File(app.applicationInfo.nativeLibraryDir, "libbusybox.so")
        if (!source.exists()) return null
        return try {
            val target = File(File(app.cacheDir, "bin"), "busybox")
            if (!target.exists() || target.length() != source.length()) {
                target.parentFile?.mkdirs()
                source.inputStream().use { input ->
                    target.outputStream().use { output -> input.copyTo(output, COPY_BUFFER) }
                }
            }
            target.setExecutable(true, false)
            if (target.canExecute()) target else null
        } catch (e: Exception) {
            FileLog.log(TAG, "准备 busybox 失败：" + e)
            null
        }
    }

    /** 目录里所有文件的体积合计。仅用于估算进度，无法统计时按 0 计（进度按一格算）。 */
    private fun fileTreeSize(root: File): Long = try {
        var total = 0L
        var seen = 0
        // 设置上限作为保底：软链接指回祖辈目录会使 walk 循环，为估算进度不值得承担卡死风险
        for (file in root.walkTopDown()) {
            if (++seen > 200_000) break
            if (file.isFile) total += file.length()
        }
        total
    } catch (e: Exception) {
        0L
    }

    /**
     * 终端环境段导出的真实体积（字节）：filesDir/usr 递归 + 两个根脚本，和 [export] 进包的内容一致。
     *
     * 界面上的体积注释据此显示，不使用固定常量：用户通过 apt 安装的实际体积由此如实反映。
     */
    fun terminalSectionBytes(app: Context): Long {
        var total = fileTreeSize(File(app.filesDir, "usr"))
        TERMINAL_ROOT_FILES.forEach { name ->
            val file = File(app.filesDir, name)
            if (file.isFile) total += file.length()
        }
        return total
    }

    /**
     * 将备份中固定的包名替换为当前包名。
     *
     * 正式版（io.github.mingmaple.mingent）与共存版（…​.dev）互为来源时，偏好中保存的工作区绝对路径、
     * 会话中记录的附件路径均带有旧包名，原样导入会指向另一个 App 的目录（甚至根本不存在）。
     * 仅修改这两个已知包名，其他字符串保持不变。
     */
    private fun rewritePackageIds(app: Context, text: String): String {
        if (!text.contains(BASE_PACKAGE_ID)) return text
        val current = app.packageName
        // 先替换较长的名称（带 .dev 者）：…mingent 是 …mingent.dev 的前缀，顺序颠倒会生成 .dev.dev
        var out = text.replace(BASE_PACKAGE_ID + ".dev", current)
        out = out.replace(Regex(Regex.escape(BASE_PACKAGE_ID) + "(?!\\.dev)"), current)
        return out
    }

    /** 工作区目录里不备份的目录：回收站、缓存、以及所有以 . 开头的隐藏目录。 */
    private fun shouldSkipDir(name: String): Boolean =
        name == TRASH_DIR || name == CACHE_DIR || name.startsWith(".")

    /**
     * 把当前 zip 条目（tar 流）解开到 [usrTemp]。
     *
     * 解出的结构为 usrTemp/usr/…，收尾阶段再整体替换至 filesDir/usr。
     * 使用 busybox tar 的 -p 选项：软链接与权限位依赖该选项保留；App 自身的 zip 解压无法实现。
     */
    private fun extractTar(app: Context, zis: ZipInputStream, usrTemp: File) {
        val busybox = busyboxBinary(app)
            ?: throw IllegalStateException("终端组件尚未就绪，请先在侧边栏打开一次终端再导入")
        deleteTree(usrTemp)
        if (!usrTemp.mkdirs() && !usrTemp.isDirectory) {
            FileLog.log(TAG, "创建终端解包临时目录失败：" + usrTemp.absolutePath)
            throw IllegalStateException("临时目录创建失败，请检查存储空间后重试")
        }
        val process = ProcessBuilder(
            busybox.absolutePath,
            "tar", "-xpf", "-",
            "-C", usrTemp.absolutePath
        ).start()
        val errors = StringBuilder()
        val errorReader = Thread {
            runCatching {
                process.errorStream.bufferedReader().forEachLine { line ->
                    if (errors.length < 4000) errors.append(line).append('\n')
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
        try {
            // 管道可能在中途断掉（busybox 早退）：这不算「这条 zip 条目坏了」之外的另一种结果，
            // 统一在下方按退出码与 stderr 报告，避免将 EPIPE 等实现细节直接暴露给用户。
            var writeError: Exception? = null
            try {
                process.outputStream.use { out ->
                    val buffer = ByteArray(COPY_BUFFER)
                    while (true) {
                        val n = zis.read(buffer)
                        if (n <= 0) break
                        out.write(buffer, 0, n)
                    }
                }
            } catch (e: Exception) {
                writeError = e
            }
            val code = process.waitFor()
            if (code != 0 || writeError != null) {
                runCatching { errorReader.join(1000) }
                val reason = when {
                    errors.isNotEmpty() -> errors.toString().trim().take(300)
                    writeError != null -> writeError.message ?: writeError.javaClass.simpleName
                    else -> ""
                }
                FileLog.log(TAG, "终端环境解包失败：退出码 " + code + "，" + reason.take(1000))
                throw IllegalStateException("终端环境解包失败，备份中的终端数据无法还原；请重新导出备份后重试")
            }
        } finally {
            runCatching { process.destroy() }
            errorReader.interrupt()
        }
    }

    /** 把当前 zip 条目的内容写到 [target]，父目录自动建。 */
    private fun writeEntryTo(zis: ZipInputStream, target: File): Long {
        target.parentFile?.mkdirs()
        var total = 0L
        target.outputStream().use { out ->
            val buffer = ByteArray(COPY_BUFFER)
            while (true) {
                val n = zis.read(buffer)
                if (n <= 0) break
                out.write(buffer, 0, n)
                total += n
            }
        }
        return total
    }

    /**
     * 目录整体替换：临时目录 → 正式目录。
     *
     * 先把旧目录 rename 到 .import-old（不是直接删除），替换成功后再删除旧目录；
     * 替换失败则恢复旧目录，保证「导入失败不毁数据」。
     */
    private fun replaceDir(target: File, temp: File): Boolean {
        if (!temp.exists()) return false
        val parent = target.parentFile ?: return false
        if (!parent.exists() && !parent.mkdirs()) return false
        val old = File(parent, target.name + TEMP_OLD_SUFFIX)
        deleteTree(old)
        val hadOld = target.exists()
        if (hadOld && !target.renameTo(old)) {
            FileLog.log(TAG, "旧目录挪不开，放弃替换：" + target.absolutePath)
            return false
        }
        if (temp.renameTo(target)) {
            deleteTree(old)
            return true
        }
        // 替换失败：恢复旧目录，保持原样
        if (hadOld) old.renameTo(target)
        FileLog.log(TAG, "目录替换失败：" + target.absolutePath)
        return false
    }

    /**
     * 递归删除；失败只记日志（清临时目录用，删不掉不致命）。
     *
     * 不跟随软链接：备份包里的软链接可以指向任意路径，跟随删除会波及目录外数据。
     */
    private fun deleteTree(file: File) {
        try {
            if (!Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return
            Files.walkFileTree(file.toPath(), object : SimpleFileVisitor<Path>() {
                override fun visitFile(f: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(f)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(d: Path, exc: IOException?): FileVisitResult {
                    Files.deleteIfExists(d)
                    return FileVisitResult.CONTINUE
                }
            })
        } catch (e: Exception) {
            FileLog.log(TAG, "清理目录失败：" + file.absolutePath + "：" + e)
        }
    }

    /** 校验 zip 条目里的相对路径，挡掉 ../ 之类的越界写法；不合法返回 null。 */
    private fun safeRelative(raw: String): String? {
        val cleaned = raw.trim().replace('\\', '/')
        if (cleaned.isEmpty() || cleaned.startsWith("/")) return null
        val parts = cleaned.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
        return cleaned
    }

    /** zip 条目的第一段，用于「未知段：xxx」的说明。 */
    private fun firstSegment(name: String): String {
        val index = name.indexOf('/')
        return if (index <= 0) name else name.substring(0, index)
    }

    /** 目标文件的总字节数；SAF 无法获取时返回 -1（导入进度退回按条目数估算）。 */
    private fun contentLength(app: Context, uri: Uri): Long = try {
        app.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (index >= 0 && cursor.moveToFirst() && !cursor.isNull(index)) cursor.getLong(index) else -1L
        } ?: -1L
    } catch (e: Exception) {
        -1L
    }

    private fun describe(e: Throwable): String {
        val message = e.message
        return if (message.isNullOrBlank()) e.javaClass.simpleName else message
    }

    /** 单条失败的用户可见原因：本类给出的说明直接展示，系统异常只给通用描述并写日志。 */
    private fun userReason(e: Throwable): String {
        if (e is IllegalStateException) return describe(e)
        FileLog.log(TAG, "备份条目处理失败：" + describe(e))
        return "内容损坏或无法写入，已跳过"
    }

    /** 读取当前 zip 条目并限制大小；超限按条目损坏处理，避免异常备份撑爆内存。 */
    private fun readEntryCapped(zis: ZipInputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(COPY_BUFFER)
        while (true) {
            val read = zis.read(buffer)
            if (read <= 0) break
            out.write(buffer, 0, read)
            if (out.size() > maxBytes) throw IllegalStateException("条目内容过大，已跳过")
        }
        return out.toByteArray()
    }

    /** 导出计划里的一个 zip 条目。 */
    private class PlanItem(
        val zipName: String,
        val source: File? = null,
        val bytes: ByteArray? = null,
        /** app_prefs.xml 专用：写入前删除 name="api_key" 所在行。 */
        val filterApiKey: Boolean = false
    ) {
        /** 进度权重：按体积折算（每 64KB 一格），小文件至少一格。 */
        val units: Long
            get() = when {
                source != null -> maxOf(1L, source.length() / UNIT_BYTES)
                bytes != null -> maxOf(1L, bytes.size.toLong() / UNIT_BYTES)
                else -> 1L
            }
    }
}

/** 统计已读字节的包装流：导入时拿它算进度。 */
private class CountingInputStream(
    private val delegate: InputStream,
    private val onRead: (Long) -> Unit
) : InputStream() {

    override fun read(): Int {
        val b = delegate.read()
        if (b >= 0) onRead(1L)
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = delegate.read(b, off, len)
        if (n > 0) onRead(n.toLong())
        return n
    }

    override fun available(): Int = delegate.available()

    override fun close() {
        delegate.close()
    }
}
