package com.zmf.agent.core.store

import com.zmf.agent.core.model.ChatMessage
import com.zmf.agent.core.model.FileKinds
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 会话清单索引：把设备上**全部会话**的元信息、轮次、消息构成与文件/图片引用导成一份 JSON。
 *
 * 为什么要有它：构建期需要回答「有没有满足某条件的会话」，而现有两条路都不行——
 * 抽屉一次只放 5 条、得进界面翻；`stats.json` 只有全局总账、没有会话维度。本对象只读，
 * 从 `appdata/sessions/` 下的每会话事件流直接折叠出来，不需要打开界面，也不需要 `ChatViewModel`。
 *
 * **只读是硬约束**（口径与理由）：
 * 1. 走 [SessionLog.read] 的 `readOnly = true` 分支：不截半帧、不把损坏文件搬进 `.corrupt/`；
 * 2. 不写 `appdata/` 下任何文件，不写 meta、不碰 `sessions.idx.json` / `<id>.idx.json`；
 * 3. 只读一遍 `workspaces.json`（[StorageStore] 的注册表）拿工作区名与运行根，不触发迁移、不 ensureDefault 落盘。
 *
 * **轮次口径**（三个都给，避免下游拿错）：
 * - [SessionStat.rounds] = `max(roundsField, roundsCountsAsRound)`，与界面状态行同源
 *   （`ContextState.resolveRounds(indexed, field, window)`；本对象读的是全量正文，
 *   `indexed` 与 `window` 相等，故只剩两项参与取大）；
 * - [SessionStat.roundsCountsAsRound] = 正文里 `countsAsRound` 的 user 条数，
 *   `ChatMessage.countsAsRound` 与洞察页会话行、侧车索引 `users` 同一判据
 *   （真人输入与定时唤醒算一轮，计划按钮／后台结算／peer／子智能体结论不算）；
 * - [SessionStat.roundsField] = `meta.turns`（回合收尾累加，进程被杀会漏记）。
 */
object SessionInventory {

    /** 输出格式版本：字段语义一变就 +1，消费端按此拒绝不认识的版本。 */
    const val SCHEMA = 1

    /** 抽屉一个分组默认放出多少条会话（`AppDrawer.SESSION_PREVIEW`）。 */
    const val DRAWER_PREVIEW = 5

    /** 一个存储单元到实际目录的映射；[dir] 为 null 表示无法用 File 表示（SAF 授权树）。 */
    data class StorageRoot(val id: String, val dir: File?)

    /** 工作区注册表里的一项（只取清单需要的三列）。 */
    data class WorkspaceRef(val id: String, val name: String, val storageId: String)

    /** 导出物自检用的应用身份（构建期判断「这份清单是哪个包给的」）。 */
    data class AppMeta(
        val versionName: String,
        val versionCode: Int,
        val buildType: String,
        val debuggable: Boolean
    )

    /** 导出参数。全部是 File/字符串，任何 Android 类型都不进本对象，方便桌面单测。 */
    data class Options(
        val sessionsDir: File,
        val storages: List<StorageRoot> = emptyList(),
        val workspaces: List<WorkspaceRef> = emptyList(),
        /** 抽屉里已归档会话的可见档位：`HIDE` / `SHOW` / `ONLY`（默认 HIDE）。 */
        val archivedFilter: String = "HIDE",
        /** `stats.json` 的 `total.rounds`，仅作与「轮次和」的对照，不参与任何计算。 */
        val ledgerRounds: Int? = null,
        val app: AppMeta? = null,
        val now: Long = System.currentTimeMillis()
    )

    /** 单条会话的统计结果。字段顺序即 JSON 里的顺序，便于人读。 */
    data class SessionStat(
        val id: String,
        val title: String,
        val workspaceId: String?,
        val workspaceName: String,
        val createdAt: Long,
        val updatedAt: Long,
        val lastMessageAt: Long,
        val archived: Boolean,
        val pinned: Boolean,
        val blank: Boolean,
        val listed: Boolean,
        val turnOpen: Boolean,
        val rounds: Int,
        val roundsCountsAsRound: Int,
        val roundsField: Int,
        val userRoleMessages: Int,
        val messages: Int,
        val roles: Map<String, Int>,
        val chars: Int,
        val toolCalls: Int,
        val toolFailures: Int,
        val lastPromptTokens: Int,
        val promptTokens: Int,
        val completionTokens: Int,
        val requests: Int,
        val steps: Int,
        val bytesOnDisk: Long,
        val files: List<FileRef>,
        val images: Int,
        val missingFiles: Int
    )

    /**
     * 会话引用到的一个文件或图片。
     *
     * [refs] 说明「怎么被引用到的」：`image` / `imageMeta` / `imageOffload` / `present` /
     * `tool:read_file` 这类。同一路径被多处引用时合成一条，便于「这个文件在这个会话里出现过」。
     * [resolved] 为 false 表示无法判定存在性（存储单元是 SAF 授权树，或工作区根已不可用）。
     */
    data class FileRef(
        val path: String,
        val kind: String,
        val exists: Boolean,
        val bytes: Long,
        val resolved: Boolean,
        val offloaded: Boolean,
        val refs: List<String>
    )

    /** 导出结果：JSON 本体 + 现场统计（调用方负责落盘与打日志）。 */
    data class Result(val json: JSONObject, val summary: Summary)

    data class Summary(
        val sessions: Int,
        val damaged: Int,
        val rounds: Int,
        val messages: Int,
        val images: Int,
        val files: Int,
        val missingFiles: Int,
        val sessionsWithImages: Int,
        val workspaces: List<WorkspaceSummary>
    )

    data class WorkspaceSummary(
        val id: String?,
        val name: String,
        val sessions: Int,
        val drawerSessions: Int,
        val drawerPreview: Int,
        val expandButton: Boolean,
        val rounds: Int
    )

    /** 引用路径的工具参数白名单：值取 `file_path`（兼容 `path`）。 */
    private val PATH_ARG_TOOLS = setOf(
        "read_file", "write_file", "edit_file", "delete_file", "read_image"
    )

    // ---------------------------------------------------------------- 导出

    /** 生成清单并把 JSON 落到 [target]（先写 `.tmp` 再改名，失败不改动现有文件）。 */
    fun write(options: Options, target: File): Result {
        val result = build(options)
        val text = result.json.toString(1)
        runCatching {
            target.parentFile?.mkdirs()
            val temp = File(target.parentFile, target.name + ".tmp")
            temp.writeText(text, Charsets.UTF_8)
            if (!temp.renameTo(target)) {
                target.writeText(text, Charsets.UTF_8)
                temp.delete()
            }
        }
        return result
    }

    /** 生成清单，不落盘（单测与 logcat 输出用）。 */
    fun build(options: Options): Result {
        val files = options.sessionsDir.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }
            ?.sortedBy { it.name }
            .orEmpty()

        val roots = options.storages.associate { it.id to it.dir }
        val workspaceNames = options.workspaces.associate { it.id to it.name }
        val workspaceStorage = options.workspaces.associate { it.id to it.storageId }

        val stats = ArrayList<SessionStat>(files.size)
        val damaged = JSONArray()
        for (file in files) {
            val id = file.name.removeSuffix(".jsonl")
            val fold = SessionLog.read(file, readOnly = true)
            if (fold == null) {
                damaged.put(
                    JSONObject()
                        .put("id", id)
                        .put("file", file.name)
                        .put("bytes", file.length())
                        .put("reason", "读不出 header 或事件流损坏（只读模式，未做任何修复）")
                )
                continue
            }
            val session = SessionStore.sessionFromFields(fold.fields, fold.chatMessages) ?: continue
            val root = rootOf(session.storageId, session.workspaceId, workspaceStorage, roots)
            stats.add(
                statOf(
                    session = session,
                    createdAt = fold.header.createdAt,
                    root = root,
                    file = file,
                    workspaceName = session.workspaceId?.let { workspaceNames[it] } ?: "未分类"
                )
            )
        }

        val missing = stats.sumOf { it.missingFiles }
        val images = stats.sumOf { it.images }
        val result = Result(
            json = toJson(options, stats, damaged, missing, images),
            summary = Summary(
                sessions = stats.size,
                damaged = damaged.length(),
                rounds = stats.sumOf { it.rounds },
                messages = stats.sumOf { it.messages },
                images = images,
                files = stats.sumOf { it.files.size },
                missingFiles = missing,
                sessionsWithImages = stats.count { it.images > 0 },
                workspaces = workspaceSummaries(options, stats)
            )
        )
        return result
    }

    // ---------------------------------------------------------------- 单条会话

    private fun statOf(
        session: ChatSession,
        createdAt: Long,
        root: File?,
        file: File,
        workspaceName: String
    ): SessionStat {
        val messages: List<ChatMessage> = session.messages
        val roles = LinkedHashMap<String, Int>()
        for (message in messages) roles[message.role] = (roles[message.role] ?: 0) + 1

        val roundsCountsAsRound = messages.count { it.countsAsRound }
        val rounds = maxOf(session.turns, roundsCountsAsRound)

        var toolCalls = 0
        var toolFailures = 0
        var chars = 0
        var lastPrompt = 0
        var lastMessageAt = 0L
        val refs = LinkedHashMap<String, LinkedHashSet<String>>()
        val offloaded = HashSet<String>()

        for (message in messages) {
            chars += message.content.length + (message.reasoningContent?.length ?: 0)
            if (message.createdAt > lastMessageAt) lastMessageAt = message.createdAt
            if (message.role == "tool" && message.toolOk == false) toolFailures++
            if (message.role == "assistant") {
                toolCalls += message.toolCalls.size
                // 末轮用量只写在最后一条 assistant 上；取最后一条有值的就是「末轮上下文体积」
                if (message.promptTokens > 0) lastPrompt = message.promptTokens
            }
            for (path in message.images) addRef(refs, path, "image")
            for (meta in message.imageMeta) addRef(refs, meta.path, "imageMeta")
            for (path in message.imageOffload) {
                offloaded.add(path)
                addRef(refs, path, "imageOffload")
            }
            for (artifact in message.produced) addRef(refs, artifact.path, "present")
            for (figure in message.figures) {
                addRef(refs, figure.source, "figureSource")
                addRef(refs, figure.image, "figureImage")
            }
            for (call in message.toolCalls) {
                if (call.name !in PATH_ARG_TOOLS) continue
                val args = runCatching { JSONObject(call.arguments) }.getOrNull() ?: continue
                val path = args.optString("file_path", "").trim()
                    .ifEmpty { args.optString("path", "").trim() }
                if (path.isNotEmpty()) addRef(refs, path, "tool:" + call.name)
            }
        }

        val files = ArrayList<FileRef>(refs.size)
        var missingFiles = 0
        var imageCount = 0
        for ((path, refKinds) in refs) {
            val target = resolve(root, path)
            val resolved = target != null
            val exists = target?.isFile == true
            if (resolved && !exists) missingFiles++
            val kind = FileKinds.of(path).name.lowercase()
            if (kind == "image" && exists) imageCount++
            files.add(
                FileRef(
                    path = path,
                    kind = kind,
                    exists = exists,
                    bytes = if (exists) target!!.length() else -1L,
                    resolved = resolved,
                    offloaded = path in offloaded,
                    refs = refKinds.toList()
                )
            )
        }

        return SessionStat(
            id = session.id,
            title = session.title,
            workspaceId = session.workspaceId,
            workspaceName = workspaceName,
            createdAt = createdAt,
            updatedAt = session.updatedAt,
            lastMessageAt = lastMessageAt,
            archived = session.archived,
            pinned = session.pinned,
            blank = session.blank,
            listed = session.listed,
            turnOpen = session.turnOpen,
            rounds = rounds,
            roundsCountsAsRound = roundsCountsAsRound,
            roundsField = session.turns,
            userRoleMessages = roles["user"] ?: 0,
            messages = messages.size,
            roles = roles,
            chars = chars,
            toolCalls = toolCalls,
            toolFailures = toolFailures,
            lastPromptTokens = lastPrompt,
            promptTokens = session.promptTokens,
            completionTokens = session.completionTokens,
            requests = session.requests,
            steps = session.steps,
            bytesOnDisk = file.length(),
            files = files,
            images = imageCount,
            missingFiles = missingFiles
        )
    }

    private fun addRef(
        refs: MutableMap<String, LinkedHashSet<String>>,
        rawPath: String,
        kind: String
    ) {
        val path = rawPath.trim()
        if (path.isEmpty()) return
        refs.getOrPut(path) { LinkedHashSet() }.add(kind)
    }

    /** 存储单元根 → 相对路径判存在性；绝对路径直接判。SAF 根（null）返回 null。 */
    private fun resolve(root: File?, path: String): File? {
        val absolute = path.startsWith("/") || path.matches(Regex("^[A-Za-z]:[\\\\/].*"))
        if (absolute) return File(path)
        if (root == null) return null
        return File(root, path)
    }

    /** 会话所属运行根：先看 `storageId`，再看所属工作区的存储单元，最后回落默认单元。 */
    private fun rootOf(
        storageId: String,
        workspaceId: String?,
        workspaceStorage: Map<String, String>,
        roots: Map<String, File?>
    ): File? {
        roots[storageId]?.let { return it }
        val viaWorkspace = workspaceId?.let { workspaceStorage[it] }?.let { roots[it] }
        if (viaWorkspace != null) return viaWorkspace
        return roots[StorageStore.DEFAULT_ID]
    }

    // ---------------------------------------------------------------- JSON

    private fun toJson(
        options: Options,
        stats: List<SessionStat>,
        damaged: JSONArray,
        missingFiles: Int,
        images: Int
    ): JSONObject {
        val root = JSONObject()
        root.put("schema", SCHEMA)
        root.put("generatedAt", options.now)
        root.put("generatedAtText", textTime(options.now))
        options.app?.let { app ->
            root.put(
                "app",
                JSONObject()
                    .put("versionName", app.versionName)
                    .put("versionCode", app.versionCode)
                    .put("buildType", app.buildType)
                    .put("debuggable", app.debuggable)
            )
        }
        root.put(
            "source",
            JSONObject()
                .put("sessionsDir", options.sessionsDir.absolutePath)
                .put("mode", if (stats.isEmpty() && damaged.length() == 0) "empty-or-legacy" else "jsonl")
                .put("files", options.sessionsDir.list()?.count { it.endsWith(".jsonl") } ?: 0)
                .put("archivedFilter", options.archivedFilter)
        )
        root.put(
            "totals",
            JSONObject()
                .put("sessions", stats.size)
                .put("damaged", damaged.length())
                .put("rounds", stats.sumOf { it.rounds })
                .put("roundsCountsAsRound", stats.sumOf { it.roundsCountsAsRound })
                .put("messages", stats.sumOf { it.messages })
                .put("sessionsWithImages", stats.count { it.images > 0 })
                .put("images", images)
                .put("files", stats.sumOf { it.files.size })
                .put("missingFiles", missingFiles)
                .put("toolCalls", stats.sumOf { it.toolCalls })
                .put("toolFailures", stats.sumOf { it.toolFailures })
                .put("ledgerRounds", options.ledgerRounds ?: -1)
        )

        val workspaces = JSONArray()
        for (space in workspaceSummaries(options, stats)) {
            workspaces.put(
                JSONObject()
                    .put("id", space.id ?: JSONObject.NULL)
                    .put("name", space.name)
                    .put("sessions", space.sessions)
                    .put("drawerSessions", space.drawerSessions)
                    .put("drawerPreview", space.drawerPreview)
                    .put("expandButton", space.expandButton)
                    .put("rounds", space.rounds)
            )
        }
        root.put("workspaces", workspaces)

        val sessions = JSONArray()
        for (stat in stats.sortedByDescending { it.updatedAt }) {
            sessions.put(sessionJson(stat))
        }
        root.put("sessions", sessions)
        root.put("damagedFiles", damaged)
        return root
    }

    private fun sessionJson(stat: SessionStat): JSONObject {
        val roles = JSONObject()
        for ((role, count) in stat.roles) roles.put(role, count)
        val files = JSONArray()
        for (ref in stat.files.sortedBy { it.path }) {
            val refs = JSONArray()
            for (kind in ref.refs) refs.put(kind)
            files.put(
                JSONObject()
                    .put("path", ref.path)
                    .put("kind", ref.kind)
                    .put("exists", ref.exists)
                    .put("resolved", ref.resolved)
                    .put("bytes", ref.bytes)
                    .put("offloaded", ref.offloaded)
                    .put("refs", refs)
            )
        }
        return JSONObject()
            .put("id", stat.id)
            .put("title", stat.title)
            .put("workspaceId", stat.workspaceId ?: JSONObject.NULL)
            .put("workspaceName", stat.workspaceName)
            .put("createdAt", stat.createdAt)
            .put("createdAtText", textTime(stat.createdAt))
            .put("updatedAt", stat.updatedAt)
            .put("updatedAtText", textTime(stat.updatedAt))
            .put("lastMessageAt", stat.lastMessageAt)
            .put("archived", stat.archived)
            .put("pinned", stat.pinned)
            .put("blank", stat.blank)
            .put("listed", stat.listed)
            .put("turnOpen", stat.turnOpen)
            .put("rounds", stat.rounds)
            .put("roundsCountsAsRound", stat.roundsCountsAsRound)
            .put("roundsField", stat.roundsField)
            .put("userRoleMessages", stat.userRoleMessages)
            .put("messages", stat.messages)
            .put("roles", roles)
            .put("chars", stat.chars)
            .put("toolCalls", stat.toolCalls)
            .put("toolFailures", stat.toolFailures)
            .put("lastPromptTokens", stat.lastPromptTokens)
            .put("promptTokens", stat.promptTokens)
            .put("completionTokens", stat.completionTokens)
            .put("requests", stat.requests)
            .put("steps", stat.steps)
            .put("bytesOnDisk", stat.bytesOnDisk)
            .put("images", stat.images)
            .put("missingFiles", stat.missingFiles)
            .put("files", files)
    }

    // ---------------------------------------------------------------- 分组

    /**
     * 按抽屉的分组口径统计每个工作区的会话数。
     *
     * [WorkspaceSummary.drawerSessions] 与 `AppDrawer.groups` 同一判据：`listed` 为真
     * （当前会话例外，本对象不知道「当前会话」，故只按 `listed`），再按归档档位过滤；
     * 未唤醒会话不占水位，[WorkspaceSummary.drawerPreview] 是默认水位下实际显示的行数，
     * [WorkspaceSummary.expandButton] 只在默认水位仍有隐藏的已唤醒会话时为真。
     */
    private fun workspaceSummaries(
        options: Options,
        stats: List<SessionStat>
    ): List<WorkspaceSummary> {
        val filter = options.archivedFilter.uppercase()
        fun visible(stat: SessionStat): Boolean = when (filter) {
            "ONLY" -> stat.archived
            "SHOW" -> true
            else -> !stat.archived
        }
        fun listedForDrawer(stat: SessionStat): Boolean = stat.listed && visible(stat)
        fun awakened(stat: SessionStat): Boolean =
            !stat.blank && (stat.messages > 0 || stat.requests > 0 ||
                stat.promptTokens > 0 || stat.completionTokens > 0)
        fun previewRows(drawer: List<SessionStat>): Int {
            var counted = 0
            var shown = 0
            for (stat in drawer) {
                if (!awakened(stat)) {
                    shown++
                } else if (counted < DRAWER_PREVIEW) {
                    shown++
                    counted++
                }
            }
            return shown
        }

        val out = ArrayList<WorkspaceSummary>(options.workspaces.size + 1)
        for (space in options.workspaces) {
            val own = stats.filter { it.workspaceId == space.id }
            val drawer = own.filter { listedForDrawer(it) }
            out.add(
                WorkspaceSummary(
                    id = space.id,
                    name = space.name,
                    sessions = own.size,
                    drawerSessions = drawer.size,
                    drawerPreview = previewRows(drawer),
                    expandButton = drawer.count { awakened(it) } > DRAWER_PREVIEW,
                    rounds = own.sumOf { it.rounds }
                )
            )
        }
        val stray = stats.filter { stat -> options.workspaces.none { it.id == stat.workspaceId } }
        if (stray.isNotEmpty()) {
            val drawer = stray.filter { listedForDrawer(it) }
            out.add(
                WorkspaceSummary(
                    id = null,
                    name = "未分类",
                    sessions = stray.size,
                    drawerSessions = drawer.size,
                    drawerPreview = previewRows(drawer),
                    expandButton = drawer.count { awakened(it) } > DRAWER_PREVIEW,
                    rounds = stray.sumOf { it.rounds }
                )
            )
        }
        return out
    }

    /** `yyyy-MM-dd HH:mm:ss`（本地时区）；0 返回空串，避免 1970 被当成真实时间读。 */
    private fun textTime(millis: Long): String {
        if (millis <= 0L) return ""
        val format = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
        return format.format(java.util.Date(millis))
    }
}
