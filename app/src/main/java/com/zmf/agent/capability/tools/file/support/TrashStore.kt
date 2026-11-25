package com.zmf.agent.capability.tools.file.support

import android.content.Context
import android.system.Os
import com.zmf.agent.capability.tools.HighRiskGate
import com.zmf.agent.core.log.FileLog
import com.zmf.agent.core.fs.PathGate
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom

/**
 * 回收站：删除先落进这里，「撤销」与「清空」都由用户自己发起。
 *
 * 为什么按「卷」建池：回收站的价值建立在 `rename` 的 O(1) 原子上；跨卷 rename 会退化为
 * 「复制 + 删除」，既慢又可能在中途断电，并占用双倍空间。因此池必须与目标位于同一 `st_dev`，
 * 通过比较设备号选择，而非比较路径前缀（前缀比较会被绑定或软链接误导）。
 *
 * 池位于 `Android/data/<pkg>/files/.trash`：
 * - SAF 与 MediaStore 均不展示该目录，不进入相册或文件选择器；
 * - 模型默认不可见（回收站属于 Agent 的禁入区域，见 [com.zmf.agent.capability.tools.HighRiskGate] 的禁区判定）。
 *
 * 目录结构：
 * ```
 * .trash/.nomedia
 * .trash/<sessionId>/<时间戳>-<随机6位>/payload   原目标整体 rename/复制至此
 * .trash/<sessionId>/<时间戳>-<随机6位>/meta.json 原路径 / 统计 / 时间 / 来源
 * ```
 *
 * 淘汰：7 天或单池 512 MB，按 FIFO 删除最旧记录。运行于 App 启动与后台流程，不经过工具层，因此无需令牌：
 * 该操作的主体为 App 自身，而非 Agent。
 */
object TrashStore {

    /** 回收站目录名：各卷的 `<externalFilesDir>/.trash`。 */
    const val DIR_NAME = ".trash"

    private const val META_NAME = "meta.json"

    private const val PAYLOAD_NAME = "payload"

    private const val TAG = "trash"

    /** 保留期：普通条目 7 天。超期条目由 [sweep] 自动清掉。 */
    const val RETENTION_MS = 7L * 24L * 60L * 60L * 1000L

    /** 保留期：内置工作区目录 30 天。目录一旦被删，其中的附件与产出物不可再生，给更长的反悔窗口。 */
    const val WORKSPACE_RETENTION_MS = 30L * 24L * 60L * 60L * 1000L

    /** 普通条目：由文件工具删除的文件或目录。旧记录没有该字段，读取时按此值处理。 */
    const val KIND_FILE = "file"

    /** 内置工作区目录：由引用归零触发的整目录回收，恢复时同时重建工作区。 */
    const val KIND_WORKSPACE = "workspace"

    /** 内置目录条目在池内的分桶名与工具名：与普通条目分开，便于排查时区分来源。 */
    private const val WORKSPACE_BUCKET = "workspaces"
    private const val WORKSPACE_TOOL = "workspace"

    /** 单池上限：512 MB。超限按时间 FIFO 淘汰。 */
    const val POOL_LIMIT_BYTES = 512L * 1024L * 1024L

    /** 统计/搬运的条目上限：仅为 meta 中的一个数字，不宜对完整目录树重复遍历三次。 */
    private const val MAX_SCAN_ENTRIES = 200_000

    private val random = SecureRandom()

    private val lock = Any()

    /** 一次删除的规模：字节 / 文件数 / 目录数。truncated = 触到了扫描上限，数字只是下限。 */
    data class Stats(
        val bytes: Long,
        val files: Int,
        val dirs: Int,
        val truncated: Boolean = false
    ) {
        val total: Int get() = files + dirs
    }

    /** 一条回收站记录。 */
    data class Entry(
        val dir: File,
        val id: String,
        val sessionId: String,
        val originalPath: String,
        /** 可本地恢复的绝对路径；SAF 推不出本地路径时为 null（只能看，不能恢复）。 */
        val localPath: String?,
        val bytes: Long,
        val files: Int,
        val dirs: Int,
        val time: Long,
        val volume: String,
        val tool: String,
        /** [KIND_FILE] 或 [KIND_WORKSPACE]。 */
        val kind: String = KIND_FILE,
        /** 内置目录条目对应的原工作区名称；普通条目为空串。 */
        val name: String = ""
    ) {
        val payload: File get() = File(dir, PAYLOAD_NAME)
        val total: Int get() = files + dirs

        /** 内置目录条目。 */
        val isWorkspace: Boolean get() = kind == KIND_WORKSPACE

        /** 该条目适用的保留期。 */
        val retentionMs: Long get() = if (isWorkspace) WORKSPACE_RETENTION_MS else RETENTION_MS

        /** 剩余的保留天数（不足一天按 1 天计，已超期为 0）。 */
        fun remainingDays(now: Long = System.currentTimeMillis()): Int {
            val left = retentionMs - (now - time)
            if (left <= 0L) return 0
            return ((left + 24L * 60L * 60L * 1000L - 1) / (24L * 60L * 60L * 1000L)).toInt()
        }
    }

    /** 恢复/清空的结论：成功与否 + 给用户看的一句话。 */
    data class Outcome(val ok: Boolean, val message: String)

    /**
     * 一批文件整体入回收站的结果。
     *
     * [entry] 为 null 表示一条都没移入（池不可用或全部失败）；[failed] 是仍留在原处的文件数。
     */
    data class BatchOutcome(
        val entry: Entry?,
        val moved: Int,
        val failed: Int,
        val bytes: Long
    )

    // 卷池

    /** 全部可用的池根（`<externalFilesDir>/.trash`），按系统给的卷顺序。 */
    fun pools(context: Context): List<File> {
        val dirs = context.getExternalFilesDirs(null)?.filterNotNull().orEmpty()
        val out = ArrayList<File>(dirs.size)
        for (dir in dirs) {
            val root = File(dir, DIR_NAME)
            if (out.none { it.absolutePath == root.absolutePath }) out += root
        }
        return out
    }

    /**
     * 目标所在卷的池根；没有同卷池返回 null（调用方必须把这次删除升为「不可恢复」）。
     *
     * 用 `st_dev` 比较，而不是比较路径字符串：`/sdcard`、`/storage/self/primary`、
     * `/storage/emulated/0` 是同一个卷的不同写法，字符串前缀比较会把它们判成不同卷。
     */
    fun poolFor(context: Context, target: File): File? {
        val device = deviceOf(target) ?: return null
        val targetPath = canonicalPath(target)
        for (dir in context.getExternalFilesDirs(null).orEmpty().filterNotNull()) {
            if (deviceOf(dir) != device) continue
            val root = File(dir, DIR_NAME)
            // 目标包含池本身（删除 Android/data 这类父目录）时不能进池：rename 会把池移入其自身
            val rootPath = canonicalPath(root)
            if (targetPath == rootPath || rootPath.startsWith(targetPath.trimEnd('/') + "/")) {
                return null
            }
            return root
        }
        return null
    }

    /**
     * 解析软链接后的绝对路径。
     *
     * 为什么必须先归一：`/sdcard` 是 `/storage/self/primary` 的软链，再指到 `/storage/emulated/0`；
     * 真机实测同一卷上 `/sdcard/...` 的 `st_dev` 是 65029、`/storage/emulated/0/...` 是 83。
     * 不归一就直接 stat，会把「同一卷」误判成跨卷，于是 `/sdcard/...` 的删除永远进不了回收站。
     */
    private fun canonicalPath(file: File): String =
        runCatching { file.canonicalPath }.getOrElse { file.absolutePath }

    /** 最近一个存在的祖先的 st_dev；目标不存在（刚被删/拼错）时也能判卷。 */
    private fun deviceOf(file: File): Long? {
        var cursor: File? = file.absoluteFile
        while (cursor != null && !cursor.exists()) cursor = cursor.parentFile
        val existing = cursor ?: return null
        val canonical = runCatching { Os.stat(canonicalPath(existing)).st_dev }.getOrNull()
        if (canonical != null) return canonical
        return runCatching { Os.stat(existing.absolutePath).st_dev }.getOrNull()
    }

    // 移入 / 复制

    /** 将 [target] 整体 rename 进同卷池；没有同卷池或 rename 失败时返回 null（原目标未被修改）。 */
    fun moveInto(context: Context, target: File, sessionId: String, tool: String): Entry? {
        val pool = poolFor(context, target) ?: return null
        return moveIntoPool(pool, target, sessionId, tool)
    }

    /**
     * 将一个内置工作区目录整体回收进回收站。
     *
     * 与文件删除的区别：条目带 [KIND_WORKSPACE] 标记、保留 30 天、不参与 512 MB 的 FIFO 淘汰，
     * 恢复时由上层据此重建工作区。没有同卷池或 rename 失败时返回 null，
     * 调用方必须保留原目录（不得改为「先删后记账」）。
     */
    fun moveWorkspaceInto(context: Context, dir: File, workspaceName: String): Entry? {
        val pool = poolFor(context, dir) ?: return null
        return moveIntoPool(pool, dir, WORKSPACE_BUCKET, WORKSPACE_TOOL, KIND_WORKSPACE, workspaceName)
    }

    /**
     * SAF 目录没有 rename 可用，只能「复制进池再删原物」。
     *
     * [copy] 负责把原条目写到池里的 payload 路径；返回 null 表示超限/失败（调用方按不可恢复处理）。
     * [probe] 是用于选卷的本地路径（SAF 的本地根；推不出来时上层会传 null，这里也返回 null）。
     */
    fun copyInto(
        context: Context,
        probe: File,
        originalPath: String,
        localPath: String?,
        sessionId: String,
        tool: String,
        copy: (File) -> Stats?
    ): Entry? = synchronized(lock) {
        val pool = poolFor(context, probe) ?: return null
        val entryDir = reserve(pool, sessionId) ?: return null
        val payload = File(entryDir, PAYLOAD_NAME)
        val stats = copy(payload)
        if (stats == null) {
            entryDir.deleteRecursively()
            return null
        }
        val meta = metaJson(originalPath, localPath, stats, sessionId, tool, pool)
        if (!writeMeta(entryDir, meta)) {
            entryDir.deleteRecursively()
            return null
        }
        entryOf(entryDir, meta)
    }

    /** 把 [target] rename 进指定池根；写不了 meta 或跨卷 rename 失败时返回 null，原目标不动。 */
    internal fun moveIntoPool(
        poolRoot: File,
        target: File,
        sessionId: String,
        tool: String,
        kind: String = KIND_FILE,
        name: String = ""
    ): Entry? =
        synchronized(lock) {
            val stats = scan(target)
            val entryDir = reserve(poolRoot, sessionId) ?: return null
            val payload = File(entryDir, PAYLOAD_NAME)
            // 先写元数据再移动：移动后若发现 meta 无法写入，就等于「已删除但未记账」，回收站会漏项
            val meta = metaJson(target.absolutePath, target.absolutePath, stats, sessionId, tool, poolRoot, kind, name)
            if (!writeMeta(entryDir, meta)) {
                entryDir.deleteRecursively()
                return null
            }
            if (!target.renameTo(payload)) {
                entryDir.deleteRecursively()
                return null
            }
            entryOf(entryDir, meta)
        }

    /**
     * 将一批文件整体移入回收站的**一条**目录型条目，条目内保留原文件名。
     *
     * 与 [moveInto] 的差别：多份文件共用一条记录，便于用户一次性导出；
     * `localPath` 留空（这批文件没有单一可恢复的原路径），界面据此只提供导出与永久删除。
     *
     * 失败语义：池不可用或全部 rename 失败时返回 `entry = null`；部分失败时返回已移入的条目，
     * 并由 [BatchOutcome.failed] 报告仍留在原处的文件数——**任何失败都不删除原文件**。
     */
    fun moveBatchInto(context: Context, files: List<File>, sessionId: String, tool: String): BatchOutcome {
        val targets = files.filter { it.isFile }
        if (targets.isEmpty()) return BatchOutcome(null, 0, files.size - targets.size, 0L)
        val pool = poolFor(context, targets.first()) ?: return BatchOutcome(null, 0, targets.size, 0L)
        synchronized(lock) {
            val entryDir = reserve(pool, sessionId) ?: return BatchOutcome(null, 0, targets.size, 0L)
            val payload = File(entryDir, PAYLOAD_NAME)
            if (!payload.mkdirs()) {
                entryDir.deleteRecursively()
                return BatchOutcome(null, 0, targets.size, 0L)
            }
            val moved = ArrayList<Pair<File, File>>(targets.size)
            var bytes = 0L
            var failed = 0
            for (file in targets) {
                val dest = File(payload, file.name)
                if (dest.exists()) {
                    failed++
                    continue
                }
                if (file.renameTo(dest)) {
                    moved += file to dest
                    bytes += runCatching { dest.length() }.getOrDefault(0L)
                } else {
                    failed++
                }
            }
            if (moved.isEmpty()) {
                entryDir.deleteRecursively()
                return BatchOutcome(null, 0, targets.size, 0L)
            }
            val meta = metaJson(
                originalPath = targets.first().parentFile?.absolutePath.orEmpty(),
                localPath = null,
                stats = Stats(bytes, moved.size, 0),
                sessionId = sessionId,
                tool = tool,
                poolRoot = pool
            )
            if (!writeMeta(entryDir, meta)) {
                // 记账失败就把已移入的文件全部放回原处，宁可整批不作数，也不留下无记录的删除
                var restored = 0
                for ((source, dest) in moved) {
                    if (dest.renameTo(source)) restored++
                }
                entryDir.deleteRecursively()
                val kept = files.size - restored
                return BatchOutcome(null, 0, kept, 0L)
            }
            return BatchOutcome(entryOf(entryDir, meta), moved.size, failed, bytes)
        }
    }

    private fun reserve(poolRoot: File, sessionId: String): File? {
        if (!poolRoot.exists() && !poolRoot.mkdirs()) return null
        val marker = File(poolRoot, ".nomedia")
        if (!marker.exists()) runCatching { marker.createNewFile() }
        val bucket = File(poolRoot, sanitize(sessionId.ifBlank { "default" }))
        if (!bucket.exists() && !bucket.mkdirs()) return null
        val id = System.currentTimeMillis().toString() + "-" + randomHex(6)
        val entry = File(bucket, id)
        return if (entry.mkdirs()) entry else null
    }

    private fun metaJson(
        originalPath: String,
        localPath: String?,
        stats: Stats,
        sessionId: String,
        tool: String,
        poolRoot: File,
        kind: String = KIND_FILE,
        name: String = ""
    ): JSONObject = JSONObject().apply {
        put("version", 1)
        put("originalPath", originalPath)
        put("localPath", localPath ?: JSONObject.NULL)
        put("bytes", stats.bytes)
        put("files", stats.files)
        put("dirs", stats.dirs)
        put("truncated", stats.truncated)
        put("time", System.currentTimeMillis())
        put("sessionId", sessionId)
        put("tool", tool)
        put("volume", poolRoot.parentFile?.absolutePath ?: poolRoot.absolutePath)
        // 旧条目没有这两项：读取时分别回落为普通条目与空名称，不影响既有恢复流程
        if (kind != KIND_FILE) put("kind", kind)
        if (name.isNotEmpty()) put("name", name)
    }

    private fun writeMeta(entryDir: File, meta: JSONObject): Boolean =
        runCatching { File(entryDir, META_NAME).writeText(meta.toString(), Charsets.UTF_8) }.isSuccess

    private fun entryOf(entryDir: File, meta: JSONObject): Entry = Entry(
        dir = entryDir,
        id = entryDir.name,
        sessionId = meta.optString("sessionId"),
        originalPath = meta.optString("originalPath"),
        localPath = meta.optString("localPath").takeIf { it.isNotEmpty() && it != "null" },
        // 负数与缺失都按 0 读：一个被改坏的 bytes 会让池容量统计反向抵消，连带挤掉别的条目
        bytes = meta.optLong("bytes", 0L).coerceAtLeast(0L),
        files = meta.optInt("files", 0).coerceAtLeast(0),
        dirs = meta.optInt("dirs", 0).coerceAtLeast(0),
        // 时间缺失或非正时用条目目录的修改时间兜底：按 0 读会让刚生成的条目立刻被判过期清掉
        time = meta.optLong("time", 0L).takeIf { it > 0L } ?: entryDir.lastModified(),
        volume = meta.optString("volume"),
        tool = meta.optString("tool"),
        // 旧条目没有 kind / name：按普通条目处理
        kind = meta.optString("kind", KIND_FILE).ifBlank { KIND_FILE },
        name = meta.optString("name", "")
    )

    /** 有界统计：不跟随软链接；达到上限时标记 truncated，不为获取精确数字而遍历完整目录树。 */
    fun scan(target: File): Stats {
        var files = 0
        var dirs = 0
        var bytes = 0L
        var seen = 0
        val stack = ArrayDeque<File>()
        stack.addLast(target)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            if (++seen > MAX_SCAN_ENTRIES) {
                return Stats(bytes, files, dirs, truncated = true)
            }
            if (PathGate.isSymlink(current)) {
                files++
                continue
            }
            if (current.isDirectory) {
                dirs++
                current.listFiles()?.let { children ->
                    for (child in children) {
                        if (child.isDirectory && !PathGate.isSymlink(child)) {
                            stack.addLast(child)
                        } else {
                            seen++
                            files++
                            bytes += runCatching { child.length() }.getOrDefault(0L)
                        }
                    }
                }
            } else {
                files++
                bytes += runCatching { current.length() }.getOrDefault(0L)
            }
        }
        return Stats(bytes, files, dirs)
    }

    // 列举 / 恢复 / 清空 / 淘汰

    /** 全部池里的条目，按时间倒序；界面读一次就够，不在调用方缓存。 */
    fun entries(context: Context): List<Entry> = synchronized(lock) {
        val out = ArrayList<Entry>()
        for (pool in pools(context)) out.addAll(entriesIn(pool))
        out.sortedByDescending { it.time }
    }

    /** 条数与占用；设置页的入口行用它。 */
    fun summary(context: Context): Pair<Int, Long> {
        val list = entries(context)
        return list.size to list.sumOf { it.bytes }
    }

    /** 撤销一次删除：把 payload rename 回原路径。原位置已有同名条目时拒绝覆盖。 */
    fun restore(context: Context, entry: Entry): Outcome = synchronized(lock) {
        val payload = entry.payload
        if (!payload.exists() && !PathGate.isSymlink(payload)) {
            return Outcome(false, "回收站里已经没有这条记录了")
        }
        val local = entry.localPath
        if (local.isNullOrBlank()) {
            return Outcome(false, "这条记录来自系统授权目录，推不出本地路径，无法自动恢复")
        }
        val target = File(local)
        // 落点校验：localPath 只是我们当初写下的记录，文件被改过就不可信。
        // App 私有数据目录（含 appdata、shared_prefs、logs）不接受回填，避免「恢复」变成一次越权写入
        if (HighRiskGate.protectedWriteReason(target) != null) {
            return Outcome(false, "原位置落在应用数据目录内，不自动恢复；可先导出，再自行放回原处")
        }
        if (target.exists() || PathGate.isSymlink(target)) {
            return Outcome(false, "原位置已经有同名条目，请先改名或删除它")
        }
        target.parentFile?.let { parent ->
            if (!parent.exists() && !parent.mkdirs()) {
                return Outcome(false, "建不了原目录：" + parent.absolutePath)
            }
        }
        if (!payload.renameTo(target)) {
            return Outcome(false, "恢复失败（目标所在卷可能已卸载或被改名）")
        }
        entry.dir.deleteRecursively()
        cleanEmptyBuckets(entry.dir.parentFile)
        Outcome(true, "已恢复到 " + target.absolutePath)
    }

    /**
     * 把条目内容原样搬到指定位置（内置目录恢复用）。
     *
     * 目标位置已存在同名条目时拒绝覆盖：恢复是用户可见的补救动作，
     * 静默覆盖会把已有数据一并毁掉。
     */
    fun restoreTo(entry: Entry, target: File): Outcome = synchronized(lock) {
        val payload = entry.payload
        if (!payload.exists() && !PathGate.isSymlink(payload)) {
            return Outcome(false, "回收站里已经没有这条记录了")
        }
        if (target.exists() || PathGate.isSymlink(target)) {
            return Outcome(false, "目标位置已经有同名条目，请先改名或删除它")
        }
        val parent = target.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            return Outcome(false, "建不了目标目录：" + parent.absolutePath)
        }
        if (!payload.renameTo(target)) {
            return Outcome(false, "恢复失败（目标所在卷可能已卸载或被改名）")
        }
        entry.dir.deleteRecursively()
        cleanEmptyBuckets(entry.dir.parentFile)
        Outcome(true, "已恢复到 " + target.absolutePath)
    }

    /**
     * 把条目内容复制到 [dest]（导出用）；源目录仍留在回收站。
     *
     * 目标已存在时拒绝：导出是补救动作，覆盖会毁掉用户已有的同名目录。
     */
    fun exportTo(entry: Entry, dest: File): Boolean = synchronized(lock) {
        val source = entry.payload
        if (!source.exists() || dest.exists()) return false
        runCatching {
            if (source.isDirectory) copyTree(source, dest) else {
                dest.parentFile?.let { if (!it.exists()) it.mkdirs() }
                source.copyTo(dest, overwrite = false)
                true
            }
        }.getOrDefault(false)
    }

    /** 递归复制目录树；任一步失败返回 false。 */
    private fun copyTree(source: File, dest: File): Boolean {
        if (source.isDirectory) {
            if (!dest.exists() && !dest.mkdirs()) return false
            val children = source.listFiles().orEmpty()
            for (child in children) {
                if (!copyTree(child, File(dest, child.name))) return false
            }
            return true
        }
        dest.parentFile?.let { if (!it.exists() && !it.mkdirs()) return false }
        return runCatching { source.copyTo(dest, overwrite = false) }.isSuccess
    }

    /** 永久删除一条记录（调用方是用户手势，不经 Agent）。阻塞调用，须在 IO 线程执行。 */
    fun deleteEntry(entry: Entry): Boolean = synchronized(lock) {
        SafeDelete.delete(entry.payload)
        entry.dir.deleteRecursively()
        cleanEmptyBuckets(entry.dir.parentFile)
        // 判据是条目目录有没有消失：payload 早已不存在时 SafeDelete 返回 existed=false，
        // 而条目确实被清掉了，界面不该因此报「删除失败」
        !entry.dir.exists()
    }

    /** 清空全部池；返回「清掉的条数 to 释放字节数」。 */
    fun purge(context: Context): Pair<Int, Long> = synchronized(lock) {
        var count = 0
        var bytes = 0L
        for (pool in pools(context)) {
            for (entry in entriesIn(pool)) {
                if (deleteEntryFiles(entry)) {
                    count++
                    bytes += entry.bytes
                }
            }
            cleanEmptyBuckets(pool)
        }
        count to bytes
    }

    /**
     * 启动/后台淘汰：先按条目各自的保留期清过期（普通 7 天、内置目录 30 天），
     * 再按单池 512 MB FIFO 清最旧——**内置目录不参与容量淘汰**，
     * 否则一个大目录会把同一池里的普通条目全部挤掉。
     *
     * 返回清掉的条数，调用方只用来写日志。
     */
    fun sweep(context: Context): Int = sweepPools(pools(context), System.currentTimeMillis())

    /** [sweep] 的实现：对给定池根按保留期与单池上限淘汰，返回清掉的条数。 */
    internal fun sweepPools(poolRoots: List<File>, now: Long): Int = synchronized(lock) {
        var removed = 0
        for (pool in poolRoots) {
            val list = entriesIn(pool).sortedBy { it.time }
            var total = 0L
            val survivors = ArrayList<Entry>(list.size)
            for (entry in list) {
                if (now - entry.time > entry.retentionMs) {
                    if (deleteEntryFiles(entry)) removed++
                } else {
                    survivors += entry
                    // 内置目录不参与容量统计，也就不可能因容量被淘汰
                    if (!entry.isWorkspace) total += entry.bytes
                }
            }
            var index = 0
            val candidates = survivors.filter { !it.isWorkspace }
            while (total > POOL_LIMIT_BYTES && index < candidates.size) {
                val entry = candidates[index++]
                if (deleteEntryFiles(entry)) {
                    total -= entry.bytes
                    removed++
                }
            }
            cleanEmptyBuckets(pool)
        }
        removed
    }

    /** 列出某个池根下的全部条目（meta 读不出的目录直接跳过）。 */
    internal fun entriesIn(poolRoot: File): List<Entry> {
        val buckets = poolRoot.listFiles() ?: return emptyList()
        val out = ArrayList<Entry>()
        for (bucket in buckets) {
            if (!bucket.isDirectory) continue
            val entryDirs = bucket.listFiles() ?: continue
            for (dir in entryDirs) {
                if (!dir.isDirectory) continue
                readEntry(dir)?.let { out += it }
            }
        }
        return out
    }

    private fun readEntry(dir: File): Entry? {
        val metaFile = File(dir, META_NAME)
        if (!metaFile.isFile) return null
        val meta = runCatching { JSONObject(metaFile.readText(Charsets.UTF_8)) }.getOrNull() ?: return null
        val payload = File(dir, PAYLOAD_NAME)
        if (!payload.exists() && !PathGate.isSymlink(payload)) return null
        return entryOf(dir, meta)
    }

    private fun deleteEntryFiles(entry: Entry): Boolean {
        val result = runCatching { SafeDelete.delete(entry.payload) }
            .onFailure { FileLog.log(TAG, "回收站条目删除异常：" + it.message) }
            .getOrNull()
        val removed = entry.dir.deleteRecursively()
        cleanEmptyBuckets(entry.dir.parentFile)
        return result?.existed != false || removed
    }

    private fun cleanEmptyBuckets(dir: File?) {
        var cursor = dir ?: return
        // 只清到池根为止，绝不动 `.trash` 的父目录
        if (cursor.name == DIR_NAME) return
        while (cursor.name != DIR_NAME) {
            val parent = cursor.parentFile ?: return
            if (cursor.listFiles()?.isEmpty() != true) return
            cursor.delete()
            cursor = parent
        }
    }

    private fun sanitize(raw: String): String {
        val cleaned = raw.map { ch ->
            if (ch.isLetterOrDigit() || ch == '_' || ch == '-' || ch == '.') ch else '_'
        }.joinToString("")
        return cleaned.take(64).ifBlank { "default" }
    }

    private fun randomHex(length: Int): String {
        val bytes = ByteArray((length + 1) / 2)
        random.nextBytes(bytes)
        val hex = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val value = b.toInt() and 0xFF
            hex.append("0123456789ABCDEF"[value shr 4]).append("0123456789ABCDEF"[value and 0x0F])
        }
        return hex.substring(0, length)
    }
}
