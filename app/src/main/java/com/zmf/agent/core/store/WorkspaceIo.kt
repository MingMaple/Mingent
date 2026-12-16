package com.zmf.agent.core.store

import android.content.Context
import java.io.BufferedReader
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap

/**
 * 工作区里的一个条目（列目录用）。
 *
 * size 未知时为 -1：SAF 的 provider 不一定提供 COLUMN_SIZE，不应将「未知」按 0 处理。
 */
data class WorkspaceEntry(
    val name: String,
    val isDirectory: Boolean,
    val size: Long
)

/** 复制到回收站时统计的规模；null 由调用方当作「复制不了」。 */
data class CopyStats(
    val files: Int,
    val dirs: Int,
    val bytes: Long
)

/**
 * 工作区读写抽象：把「文件工具」和「工作区的根到底是普通目录还是 SAF 授权目录」解耦。
 *
 * 两种实现：
 * - [FileWorkspaceIo]：根是 File（默认工作区、自建工作区、以及用户选的绝对路径）；
 * - [SafWorkspaceIo]：根是 SAF 授权目录（ACTION_OPEN_DOCUMENT_TREE 选来的），全部操作走
 *   [TreeRoot]（框架 DocumentsContract），File 表示不了这种目录。
 *
 * 约定：
 * 1. 所有路径都是**工作区相对路径**（用 / 分隔，空串 = 根本身），绝对路径只在
 *    [relativePathOf] 里出现一次，负责把工具解析出来的 File 翻成相对路径；
 * 2. 读写失败统一抛异常（FileNotFound / IOException），工具层用 runCatching 转换为面向模型的错误信息；
 * 3. 目录不存在不算错误：[list] 返回空列表，[exists] 返回 false。
 */
interface WorkspaceIo {

    /** 展示用根路径：File 版为绝对路径，SAF 版尽量提供本地可读路径。 */
    val displayRoot: String

    /** 根是不是 SAF 授权目录（File 表示不了它）。 */
    val isSaf: Boolean

    /** 这个工作区当前用不了的原因（授权失效 / 用户目录被删）；能用就是 null。 */
    val problem: String?

    /** 路径是否存在；不存在按约定返回 false 而不是抛异常（[list] 同理返回空列表）。 */
    fun exists(rel: String): Boolean

    /** 是否目录；不存在同样返回 false，调用方不必先 [exists]。 */
    fun isDirectory(rel: String): Boolean

    /** 字节数；未知返回 -1。 */
    fun size(rel: String): Long

    /** 列目录（不递归）；不是目录返回空列表。 */
    fun list(rel: String): List<WorkspaceEntry>

    /** 读整个文本（UTF-8）；不存在或读不了抛异常。 */
    fun readText(rel: String): String

    /** 流式读（按行截断的大文件用这个）；不存在或打不开抛异常。 */
    fun openReader(rel: String): BufferedReader

    /** 原始字节流（预览 PDF / 图片 / docx 用）；不存在或打不开抛异常。 */
    fun openStream(rel: String): InputStream

    /** 整篇写文本（UTF-8），父目录不存在自动创建。 */
    fun writeText(rel: String, text: String)

    /** 建目录（含中间层）；成功 true。 */
    fun mkdirs(rel: String): Boolean

    /** 删除文件或子目录（子目录递归）；成功 true。根目录不会被删。 */
    fun delete(rel: String): Boolean

    /** 绝对路径 → 工作区相对路径；不在这个工作区里返回 null。 */
    fun relativePathOf(file: File): String?

    /** 相对路径 → 回给模型看的那串路径。 */
    fun displayPath(rel: String): String

    /**
     * 回收站选卷用的本地根（普通目录就是根本身；SAF 尽量给本地路径，推不出来是 null）。
     * null 表示这个工作区没有可用的同卷回收站，删除必须升为「不可恢复」的确认档。
     */
    val localRootFile: File? get() = null

    /**
     * 把 [rel] 指向的整棵条目复制到本地 [dest]（SAF 工作区进回收站用）。
     *
     * 普通目录使用 rename，无需该方法；不支持、超限或失败时返回 null，调用方按不可恢复处理。
     */
    fun copyTo(dest: File, rel: String, maxEntries: Int, maxBytes: Long): CopyStats? = null
}

/** 普通目录实现：根为一个 File，行为与 java.io.File 一致。 */
class FileWorkspaceIo(val root: File) : WorkspaceIo {

    override val displayRoot: String get() = root.absolutePath
    override val isSaf: Boolean get() = false
    override val problem: String? get() = null

    private fun target(rel: String): File {
        val clean = cleanRel(rel)
        return if (clean.isEmpty()) root else File(root, clean)
    }

    override fun exists(rel: String): Boolean = target(rel).exists()

    override fun isDirectory(rel: String): Boolean = target(rel).isDirectory

    override fun size(rel: String): Long = target(rel).length()

    override fun list(rel: String): List<WorkspaceEntry> {
        val dir = target(rel)
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles()?.map { child ->
            WorkspaceEntry(
                name = child.name,
                isDirectory = child.isDirectory,
                size = if (child.isDirectory) -1L else child.length()
            )
        }.orEmpty()
    }

    override fun readText(rel: String): String = target(rel).readText(Charsets.UTF_8)

    override fun openReader(rel: String): BufferedReader =
        target(rel).bufferedReader(Charsets.UTF_8)

    override fun openStream(rel: String): InputStream = target(rel).inputStream()

    override fun writeText(rel: String, text: String) {
        val file = target(rel)
        file.parentFile?.let { if (!it.exists()) it.mkdirs() }
        file.writeText(text, Charsets.UTF_8)
    }

    override fun mkdirs(rel: String): Boolean {
        val dir = target(rel)
        return if (dir.exists()) dir.isDirectory else dir.mkdirs()
    }

    override fun delete(rel: String): Boolean {
        val file = target(rel)
        // 根目录永不删除：delete("") 传入时按失败处理，避免删除整个工作区
        if (file == root) return false
        return deleteTreeSafely(file)
    }

    override fun relativePathOf(file: File): String? = relativeUnder(root, file)

    override fun displayPath(rel: String): String = target(rel).absolutePath

    override val localRootFile: File get() = root
}

/**
 * SAF 授权目录实现：所有读写都走 [TreeRoot]（框架 DocumentsContract）。
 *
 * 三条路径口径：
 * - 相对路径按 [fallbackRoot]（dirOf 给的私有兜底目录）反推，工具是拿它当根解析相对路径的；
 * - 绝对路径如果落在这棵树的本地可读路径（[localRoot]）下，也能反推成相对路径；
 * - 本地路径推不出来的（SD 卡等），只能用工具传来的相对路径，绝对路径一律判为「不在这个工作区」。
 */
class SafWorkspaceIo internal constructor(
    private val root: TreeRoot,
    /** 这棵树的本地可读绝对路径；推不出来就是 null。 */
    private val localRoot: String?,
    /** dirOf 给的私有兜底目录：相对路径是从它解析出来的，按它反推相对路径。 */
    private val fallbackRoot: File
) : WorkspaceIo {

    override val displayRoot: String
        get() {
            val local = localRoot
            if (local != null) return local
            return "系统授权目录（" + root.treeUri + "）"
        }

    override val isSaf: Boolean get() = true

    override val problem: String?
        get() = if (root.isAvailable) null else "这个工作区的系统授权目录已不可用，请到设置里重新选一次目录"

    // ---- 路径解析 ----

    /** 走到某个子目录（空串 = 根本身）；中间层不存在返回 null。 */
    private fun dirAt(rel: String): TreeRoot? {
        val clean = cleanRel(rel)
        if (clean.isEmpty()) return root
        var cursor = root
        for (segment in clean.split('/')) {
            if (segment.isEmpty()) continue
            cursor = cursor.childDir(segment) ?: return null
        }
        return cursor
    }

    /** 逐层建目录，返回最终目录；建不出来返回 null。 */
    private fun ensureDir(rel: String): TreeRoot? {
        val clean = cleanRel(rel)
        if (clean.isEmpty()) return root
        var cursor = root
        for (segment in clean.split('/')) {
            if (segment.isEmpty()) continue
            val existing = cursor.childDir(segment)
            if (existing != null) {
                cursor = existing
                continue
            }
            if (cursor.mkdir(segment) == null) return null
            cursor = cursor.childDir(segment) ?: return null
        }
        return cursor
    }

    /** 相对路径拆分为「父目录 + 名字」；上级目录不存在返回 null。 */
    private fun locate(rel: String): Pair<TreeRoot, String>? {
        val clean = cleanRel(rel)
        if (clean.isEmpty()) return null
        val name = clean.substringAfterLast('/')
        if (name.isEmpty()) return null
        val parent = dirAt(clean.substringBeforeLast('/', "")) ?: return null
        return parent to name
    }

    // ---- WorkspaceIo ----

    override fun exists(rel: String): Boolean {
        val clean = cleanRel(rel)
        if (clean.isEmpty()) return true
        val located = locate(clean) ?: return false
        return located.first.find(located.second) != null
    }

    override fun isDirectory(rel: String): Boolean {
        val clean = cleanRel(rel)
        if (clean.isEmpty()) return true
        val located = locate(clean) ?: return false
        return located.first.find(located.second)?.isDirectory == true
    }

    override fun size(rel: String): Long {
        val located = locate(rel) ?: return -1L
        return located.first.find(located.second)?.size ?: -1L
    }

    override fun list(rel: String): List<WorkspaceEntry> {
        val dir = dirAt(rel) ?: return emptyList()
        return dir.listChildren().map { item ->
            WorkspaceEntry(item.name, item.isDirectory, item.size)
        }
    }

    override fun readText(rel: String): String {
        val located = locate(rel) ?: throw FileNotFoundException("文件不存在：" + displayPath(rel))
        return located.first.readText(located.second)
            ?: throw IOException("读这个文件失败：" + displayPath(rel) + "；请确认文件存在且可读后重试")
    }

    override fun openReader(rel: String): BufferedReader {
        val located = locate(rel) ?: throw FileNotFoundException("文件不存在：" + displayPath(rel))
        val input = located.first.openInputStream(located.second)
            ?: throw IOException("打不开这个文件：" + displayPath(rel) + "；请确认文件存在且可读后重试")
        return input.bufferedReader(Charsets.UTF_8)
    }

    override fun openStream(rel: String): InputStream {
        val located = locate(rel) ?: throw FileNotFoundException("文件不存在：" + displayPath(rel))
        return located.first.openInputStream(located.second)
            ?: throw IOException("打不开这个文件：" + displayPath(rel) + "；请确认文件存在且可读后重试")
    }

    override fun writeText(rel: String, text: String) {
        val clean = cleanRel(rel)
        if (clean.isEmpty()) throw IOException("不能把内容写到工作区根目录上：请指定工作区内的文件路径后重试")
        val parentRel = clean.substringBeforeLast('/', "")
        val parent = ensureDir(parentRel)
            ?: throw IOException("无法创建上级目录：" + displayPath(parentRel) + "；请检查父目录路径与存储授权后重试")
        val name = clean.substringAfterLast('/')
        if (!parent.writeText(name, text)) {
            throw IOException("写这个文件失败：" + displayPath(clean) + "；请检查存储空间与目录授权后重试")
        }
    }

    override fun mkdirs(rel: String): Boolean = ensureDir(rel) != null

    override fun delete(rel: String): Boolean {
        val clean = cleanRel(rel)
        if (clean.isEmpty()) return false
        val located = locate(clean) ?: return false
        return located.first.delete(located.second)
    }

    override fun relativePathOf(file: File): String? {
        // 先按兜底目录匹配（工具的相对路径即由此解析）
        relativeUnder(fallbackRoot, file)?.let { return it }
        val local = localRoot ?: return null
        return relativeUnder(File(local), file)
    }

    override fun displayPath(rel: String): String {
        val clean = cleanRel(rel)
        val local = localRoot
        if (local != null) {
            if (clean.isEmpty()) return local
            return local.trimEnd('/') + "/" + clean
        }
        val uri = root.treeUri.toString()
        return if (clean.isEmpty()) uri else uri + "/" + clean
    }

    override val localRootFile: File?
        get() = localRoot?.let { File(it) }

    /**
     * 复制进回收站：SAF 没有 rename 可用（`DocumentsContract` 不提供跨父目录移动同卷的原子操作，
     * 而按 File 写又可能被分区存储拒绝），所以只能在可承受的规模内「复制再删原物」。
     *
     * 超限（条目数 / 字节数）或任何一步失败都返回 null，调用方会把这次删除升为确认档：
     * 宁可不做不可恢复的删除，也不静默丢数据。
     */
    override fun copyTo(dest: File, rel: String, maxEntries: Int, maxBytes: Long): CopyStats? {
        val clean = cleanRel(rel)
        if (clean.isEmpty()) return null
        val located = locate(clean) ?: return null
        val counter = CopyCounter(maxEntries, maxBytes)
        return runCatching {
            if (!copyNode(located.first, located.second, dest, counter)) null
            else CopyStats(counter.files, counter.dirs, counter.bytes)
        }.getOrNull()
    }

    private class CopyCounter(val maxEntries: Int, val maxBytes: Long) {
        var entries = 0
        var files = 0
        var dirs = 0
        var bytes = 0L
    }

    private fun copyNode(parent: TreeRoot, name: String, dest: File, counter: CopyCounter): Boolean {
        val item = parent.find(name) ?: return false
        if (++counter.entries > counter.maxEntries) return false
        if (item.isDirectory) {
            if (!dest.exists() && !dest.mkdirs()) return false
            counter.dirs++
            val child = parent.childDir(name) ?: return false
            for (sub in child.listChildren()) {
                if (!copyNode(child, sub.name, File(dest, sub.name), counter)) return false
            }
            return true
        }
        val input = parent.openInputStream(name) ?: return false
        return runCatching {
            input.use { source ->
                FileOutputStream(dest).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = source.read(buffer)
                        if (read < 0) break
                        counter.bytes += read
                        if (counter.bytes > counter.maxBytes) return false
                        out.write(buffer, 0, read)
                    }
                }
            }
            counter.files++
            true
        }.getOrElse { false }
    }
}

/**
 * 占位实现：SAF 工作区授权失效或用户目录被删除时使用，所有读写均失败。
 *
 * 不静默退回私有目录的原因：模型会误以为内容写入了用户选定目录，实际落在 App 私有沙盒，
 * 用户在目标文件夹中看不到内容；因此直接报错并由用户重新选择目录。
 */
class UnavailableWorkspaceIo(private val reason: String) : WorkspaceIo {

    override val displayRoot: String get() = "（目录不可用）"

    override val isSaf: Boolean get() = true

    override val problem: String get() = reason

    private fun fail(): Nothing = throw IllegalStateException(reason)

    override fun exists(rel: String): Boolean = false

    override fun isDirectory(rel: String): Boolean = false

    override fun size(rel: String): Long = -1L

    override fun list(rel: String): List<WorkspaceEntry> = emptyList()

    override fun readText(rel: String): String = fail()

    override fun openReader(rel: String): BufferedReader = fail()

    override fun openStream(rel: String): InputStream = fail()

    override fun writeText(rel: String, text: String) = fail()

    override fun mkdirs(rel: String): Boolean = false

    override fun delete(rel: String): Boolean = false

    override fun relativePathOf(file: File): String? = null

    override fun displayPath(rel: String): String = reason
}

// ---- 工厂与缓存 ----

/** 每个工作区根仅解析一次：工具调用频繁，不能每次解析 workspaces.json。 */
private val IO_CACHE = ConcurrentHashMap<String, WorkspaceIo>()

/**
 * 工具层入口：按 ToolContext 里那个「工作区根」反查存储单元，决定用哪种实现。
 *
 * 反查靠 [StorageStore.findByPath]（只做路径比较，没有 mkdirs 副作用）：
 * ChatViewModel 传进来的根就是该会话所属存储单元的根，所以能对上。
 */
fun workspaceIoForRoot(context: Context, root: File): WorkspaceIo {
    val key = runCatching { root.canonicalPath }.getOrNull() ?: root.absolutePath
    IO_CACHE[key]?.let { return it }
    val storage = runCatching { StorageStore.findByPath(context, root) }.getOrNull()
    val io = if (storage == null) {
        FileWorkspaceIo(root)
    } else {
        StorageStore.ioFor(context, storage) ?: UnavailableWorkspaceIo(
            "该会话的存储目录已经不可用（目录被移动或删除，或系统授权失效），请到设置里重新选择一次目录"
        )
    }
    IO_CACHE[key] = io
    return io
}

/** 清缓存：[root] 为 null 清全部；换目录 / 授权变化后调用。 */
fun clearWorkspaceIoCache(root: File? = null) {
    if (root == null) {
        IO_CACHE.clear()
        return
    }
    val key = runCatching { root.canonicalPath }.getOrNull() ?: root.absolutePath
    IO_CACHE.remove(key)
}

// ---- 路径工具 ----

/** 将路径规范化为「工作区相对路径」：去除开头的 /、合并重复斜杠、去除尾部斜杠；禁止 .. 越出工作区。 */
internal fun cleanRel(raw: String): String {
    var text = raw.trim().replace('\\', '/')
    while (text.startsWith("/")) text = text.substring(1)
    while (text.startsWith("./")) text = text.substring(2)
    while (text.contains("//")) text = text.replace("//", "/")
    if (text.endsWith("/")) text = text.dropLast(1)
    if (text == ".") text = ""
    if (text.split('/').any { it == ".." }) {
        throw IllegalArgumentException("相对路径不能含 ..（越出工作区）：请改用工作区内的相对路径")
    }
    return text
}

/**
 * 递归删除但不跟随软链接：工作区里可能存在指向外部目录的链接，
 * 跟随删除会波及工作区之外的数据，因此只删除链接本身。
 */
private fun deleteTreeSafely(file: File): Boolean {
    if (!Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
    return try {
        Files.walkFileTree(file.toPath(), object : SimpleFileVisitor<Path>() {
            override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.deleteIfExists(path)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                Files.deleteIfExists(dir)
                return FileVisitResult.CONTINUE
            }
        })
        !Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
    } catch (e: IOException) {
        false
    }
}

/** [file] 在 [root] 之下的相对路径（/ 分隔）；不在下面返回 null。 */
internal fun relativeUnder(root: File, file: File): String? {
    val rootPath = runCatching { root.canonicalPath }.getOrNull() ?: root.absolutePath
    val filePath = runCatching { file.canonicalPath }.getOrNull() ?: file.absolutePath
    val base = rootPath.trimEnd(File.separatorChar)
    if (filePath == base) return ""
    if (!filePath.startsWith(base + File.separatorChar)) return null
    return filePath.substring(base.length + 1).replace(File.separatorChar, '/')
}
